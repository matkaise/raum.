package app.raum.ui.energy

import android.content.Context
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.Texture
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.google.android.filament.utils.Utils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** Was das 3D-Auto zeigt: Kabel eingesteckt, Laden (Lichtstreifen läuft über den Lack, Kabel pulsiert). Der Lack bleibt weiß. */
data class CarLook(val plugged: Boolean, val charging: Boolean)

/**
 * Das Auto in 3D (Filament). Zum Drehen ziehen; gezeichnet wird nur, solange sich etwas bewegt – beim Laden pulsiert
 * das Kabel mit 30 Bildern pro Sekunde, sonst steht das Bild.
 */
@Composable
fun CarView(look: CarLook, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val stage = remember { CarStage.get(context.applicationContext) }
    LaunchedEffect(look) { stage.setLook(look) }
    DisposableEffect(stage) { onDispose { stage.detach() } }
    AndroidView(
        factory = { ctx -> TextureView(ctx).also { stage.attach(it) } },
        modifier = modifier.pointerInput(stage) {
            val tracker = VelocityTracker()
            detectDragGestures(
                onDragStart = { tracker.resetTracking(); stage.grab() },
                onDragEnd = { val v = tracker.calculateVelocity(); stage.release(v.x / size.width, v.y / size.height) },
                onDragCancel = { stage.release(0f, 0f) },
            ) { change, drag ->
                tracker.addPointerInputChange(change)
                stage.orbit(drag.x / size.width, drag.y / size.height)
            }
        },
    )
}

/**
 * Filament-Bühne, einmal je Prozess: Laden und Shader-Aufbau kosten auf dem Panel spürbar Zeit, deshalb bleibt sie
 * erhalten, wenn man die Seite wechselt. Nur die Zeichenfläche hängt an der jeweils sichtbaren Ansicht.
 */
internal class CarStage private constructor(private val context: Context) : Choreographer.FrameCallback {
    companion object {
        private const val TAG = "raum.car"
        private const val MODEL = "models/car_model_y.glb"
        @Volatile private var instance: CarStage? = null
        fun get(context: Context): CarStage = instance ?: synchronized(this) { instance ?: CarStage(context).also { instance = it } }

        // Ruhelage der Kamera: schräg von vorne links, leicht erhöht (wie im Entwurf)
        private const val HOME_YAW = 0.754f
        private const val HOME_PITCH = 0.115f
        private const val MIN_PITCH = 0.02f
        private const val MAX_PITCH = 0.42f
        private const val RADIUS = 7.6
        /** Lichtstreifen beim Laden: Sekunden je Durchlauf, Breite (kleiner = breiter) */
        private const val SWEEP_SECONDS = 3.2f
        private const val SWEEP_WIDTH = 0.12f
        /** Helligkeit des Streifens – der weiße Lack ist hell beleuchtet, schwächer sieht man ihn nicht */
        private const val SWEEP_GLOW = 5f
        private val TARGET = doubleArrayOf(0.0, 0.66, 0.0)
        private val STRIPS = doubleArrayOf(1.15, -1.95)
    }

    init { Utils.init() }

    private val engine: Engine = Engine.create()
    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val cameraEntity = EntityManager.get().create()
    private val camera: Camera = engine.createCamera(cameraEntity)
    private val materials = UbershaderProvider(engine)
    private val assetLoader = AssetLoader(engine, materials, EntityManager.get())
    private val resourceLoader = ResourceLoader(engine, true)
    private val sun = EntityManager.get().create()
    private var asset: FilamentAsset? = null
    private var paint: MaterialInstance? = null
    private var cable: MaterialInstance? = null
    private var cableEntities = IntArray(0)
    private var cableShown = true
    private var reflections: Texture? = null
    private var ibl: IndirectLight? = null

    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK).apply { isOpaque = false }
    private var displayHelper: DisplayHelper? = null
    private var textureView: TextureView? = null
    private var swapChain: SwapChain? = null
    private val choreographer = Choreographer.getInstance()
    private var posted = false
    private var framesLeft = 0
    private var frameToggle = false

    private var look = CarLook(plugged = true, charging = false)
    private var yaw = HOME_YAW
    private var pitch = HOME_PITCH
    private var velYaw = 0f
    private var velPitch = 0f
    private var dragging = false
    private var lastNanos = 0L
    private var idleSince = 0L

    init {
        view.scene = scene
        view.camera = camera
        view.blendMode = View.BlendMode.TRANSLUCENT
        view.antiAliasing = View.AntiAliasing.FXAA
        view.multiSampleAntiAliasingOptions = view.multiSampleAntiAliasingOptions.apply { enabled = true; sampleCount = 4 }
        view.setShadowingEnabled(true)
        renderer.clearOptions = renderer.clearOptions.apply { clear = true; clearColor = doubleArrayOf(0.0, 0.0, 0.0, 0.0) }
        camera.setExposure(16f, 1f / 125f, 100f)

        LightManager.Builder(LightManager.Type.SUN)
            .color(1f, 0.98f, 0.95f).intensity(70_000f).direction(-0.45f, -1f, -0.55f)
            .sunAngularRadius(1.6f).castShadows(true)
            .build(engine, sun)
        scene.addEntity(sun)
        buildEnvironment()
        loadModel()
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface, uiHelper.swapChainFlags)
                textureView?.display?.let { d -> (displayHelper ?: DisplayHelper(context).also { displayHelper = it }).attach(renderer, d) }
                invalidate(4)
            }
            override fun onDetachedFromSurface() {
                displayHelper?.detach()
                swapChain?.let { engine.destroySwapChain(it); engine.flushAndWait() }
                swapChain = null
            }
            override fun onResized(width: Int, height: Int) {
                view.viewport = Viewport(0, 0, width, height)
                camera.setProjection(24.0, width.toDouble() / height.coerceAtLeast(1), 0.1, 60.0, Camera.Fov.VERTICAL)
                invalidate(4)
            }
        }
    }

    /**
     * Studio-Umgebung, im Code erzeugt: helle Fläche oben, zwei schmale Lichtstreifen seitlich (Glanzlinien im Lack),
     * heller Horizont, dunklerer Boden. Spiegelungen als Cubemap mit vorgefilterten Stufen (je rauer, desto weicher),
     * diffuses Licht als Kugelflächenfunktionen. Ohne IBLPrefilterContext – der bricht auf dem Panel-GPU ab.
     */
    private fun environment(dx: Double, dy: Double, dz: Double, out: DoubleArray) {
        if (dy >= 0) { val k = dy; out[0] = 0.62 + 0.25 * k; out[1] = 0.66 + 0.25 * k; out[2] = 0.74 + 0.25 * k }
        else { val k = -dy; out[0] = 0.34 - 0.16 * k; out[1] = 0.33 - 0.16 * k; out[2] = 0.32 - 0.16 * k }
        // Softbox über dem Auto
        if (dy > 0.72 && abs(dx) < 0.38 && abs(dz) < 0.62) { out[0] += 5.5; out[1] += 5.5; out[2] += 5.6 }
        // zwei Lichtstreifen seitlich, knapp über dem Horizont
        if (dy in 0.04..0.48) {
            val phi = kotlin.math.atan2(dx, dz)
            for (az in STRIPS) {
                var d = phi - az; if (d > PI) d -= 2 * PI; if (d < -PI) d += 2 * PI
                if (abs(d) < 0.09) { out[0] += 3.6; out[1] += 3.6; out[2] += 3.7 }
            }
        }
    }

    private fun buildEnvironment() {
        val size = 64
        val levels = 7 // 64 … 1
        val cube = Texture.Builder().width(size).height(size).levels(levels).sampler(Texture.Sampler.SAMPLER_CUBEMAP)
            .format(Texture.InternalFormat.R11F_G11F_B10F).build(engine)
        val c = DoubleArray(3); val acc = DoubleArray(3)
        // Fibonacci-Punkte auf einer Kappe um +Z (für die Unschärfe je Stufe)
        val n = 40
        val cap = Array(n) { i -> val u = (i + 0.5) / n; val phi = i * 2.399963; doubleArrayOf(u, phi) }
        for (level in 0 until levels) {
            val s = size shr level
            val rough = level / (levels - 1.0)
            val alpha = rough * rough * 1.45 + rough * 0.25
            val buf = ByteBuffer.allocateDirect(s * s * 6 * 3 * 4).order(ByteOrder.nativeOrder())
            val fb = buf.asFloatBuffer()
            for (face in 0 until 6) for (y in 0 until s) for (x in 0 until s) {
                val sc = 2.0 * (x + 0.5) / s - 1.0; val tc = 2.0 * (y + 0.5) / s - 1.0
                var dx: Double; var dy: Double; var dz: Double
                when (face) {
                    0 -> { dx = 1.0; dy = -tc; dz = -sc }
                    1 -> { dx = -1.0; dy = -tc; dz = sc }
                    2 -> { dx = sc; dy = 1.0; dz = tc }
                    3 -> { dx = sc; dy = -1.0; dz = -tc }
                    4 -> { dx = sc; dy = -tc; dz = 1.0 }
                    else -> { dx = -sc; dy = -tc; dz = -1.0 }
                }
                val len = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz); dx /= len; dy /= len; dz /= len
                if (level == 0) { environment(dx, dy, dz, c); fb.put(c[0].toFloat()); fb.put(c[1].toFloat()); fb.put(c[2].toFloat()); continue }
                // Basis um die Richtung
                val ux: Double; val uy: Double; val uz: Double
                if (abs(dy) < 0.99) { val l = kotlin.math.sqrt(dz * dz + dx * dx); ux = dz / l; uy = 0.0; uz = -dx / l } else { ux = 1.0; uy = 0.0; uz = 0.0 }
                val vx = dy * uz - dz * uy; val vy = dz * ux - dx * uz; val vz = dx * uy - dy * ux
                acc[0] = 0.0; acc[1] = 0.0; acc[2] = 0.0
                for (p in cap) {
                    val ct = 1.0 - p[0] * (1.0 - cos(alpha)); val st = kotlin.math.sqrt(1.0 - ct * ct)
                    val a = st * cos(p[1]); val b = st * sin(p[1])
                    environment(dx * ct + ux * a + vx * b, dy * ct + uy * a + vy * b, dz * ct + uz * a + vz * b, c)
                    acc[0] += c[0]; acc[1] += c[1]; acc[2] += c[2]
                }
                fb.put((acc[0] / n).toFloat()); fb.put((acc[1] / n).toFloat()); fb.put((acc[2] / n).toFloat())
            }
            buf.rewind()
            cube.setImage(engine, level, 0, 0, 0, s, s, 6, Texture.PixelBufferDescriptor(buf, Texture.Format.RGB, Texture.Type.FLOAT))
        }
        // Diffuses Licht: Strahlung als Kugelflächenfunktionen (3 Bänder), numerisch über die Kugel integriert
        val sh = DoubleArray(27)
        val w = 96; val h = 48
        for (y in 0 until h) {
            val theta = (y + 0.5) / h * PI
            val dOmega = (PI / h) * (2 * PI / w) * sin(theta)
            for (x in 0 until w) {
                val phi = (x + 0.5) / w * 2 * PI - PI
                val dx = sin(theta) * sin(phi); val dy = cos(theta); val dz = sin(theta) * cos(phi)
                environment(dx, dy, dz, c)
                val basis = doubleArrayOf(
                    0.282095, 0.488603 * dy, 0.488603 * dz, 0.488603 * dx,
                    1.092548 * dx * dy, 1.092548 * dy * dz, 0.315392 * (3 * dz * dz - 1), 1.092548 * dx * dz, 0.546274 * (dx * dx - dy * dy),
                )
                for (i in 0 until 9) for (k in 0 until 3) sh[i * 3 + k] += c[k] * basis[i] * dOmega
            }
        }
        reflections = cube
        ibl = IndirectLight.Builder().reflections(cube).radiance(3, FloatArray(27) { sh[it].toFloat() }).intensity(28_000f).build(engine)
        scene.indirectLight = ibl
    }

    private fun loadModel() {
        val bytes = runCatching { context.assets.open(MODEL).use { it.readBytes() } }.getOrElse { Log.w(TAG, "model missing", it); return }
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.rewind() }
        val a = assetLoader.createAsset(buffer) ?: run { Log.w(TAG, "model could not be parsed"); return }
        resourceLoader.loadResources(a)
        a.releaseSourceData()
        scene.addEntities(a.entities)
        asset = a
        for (mi in a.instance.materialInstances) when (mi.name) {
            "Carro_Pintura" -> paint = mi
            "Cable" -> cable = mi
        }
        cableEntities = a.getEntitiesByName("Cable") + a.getEntitiesByName("Plug")
        paint?.let { p ->
            if (!p.material.hasParameter("emissiveUvMatrix")) Log.w(TAG, "paint has no uv matrix – no charging sweep")
        }
        applyLook(0f)
    }

    fun attach(tv: TextureView) {
        textureView = tv
        uiHelper.attachTo(tv)
    }

    fun detach() {
        choreographer.removeFrameCallback(this); posted = false
        uiHelper.detach()
        textureView = null
        // Beim nächsten Öffnen wieder aus der Ruhelage
        yaw = HOME_YAW; pitch = HOME_PITCH; velYaw = 0f; velPitch = 0f
    }

    fun setLook(l: CarLook) { look = l; applyLook(0f); invalidate(3) }

    fun grab() { dragging = true; velYaw = 0f; velPitch = 0f; invalidate(2) }

    fun orbit(dxFraction: Float, dyFraction: Float) {
        yaw -= dxFraction * 3.4f
        pitch = (pitch + dyFraction * 1.4f).coerceIn(MIN_PITCH, MAX_PITCH)
        invalidate(2)
    }

    fun release(vx: Float, vy: Float) {
        dragging = false
        velYaw = -vx * 3.4f
        velPitch = vy * 1.4f
        idleSince = 0L
        invalidate(2)
    }

    /** Lack und Leuchten setzen; [t] Sekunden für Lichtstreifen und Pulsieren beim Laden. */
    private fun applyLook(t: Float) {
        val pulse = if (look.charging) 0.55f + 0.45f * sin(t * 4f) else 0f
        paint?.let { p ->
            // gltfio rechnet uv' = vec3(uv, 1) · M – die Verschiebung in u steht deshalb an Stelle 2.
            // Lack ganz weiß: die Lack-Textur ist ab u = 0,5 weiß, u + 0,5 liegt überall dort.
            val white = floatArrayOf(1f, 0f, 0.5f, 0f, 1f, 0f, 0f, 0f, 1f)
            if (p.material.hasParameter("baseColorUvMatrix")) p.setParameter("baseColorUvMatrix", MaterialInstance.FloatElement.MAT3, white, 0, 1)
            // Das Leuchtband der Glow-Textur liegt bei u = 0,5. Beim Laden wandert es über die Länge des Autos,
            // gestreckt (SWEEP_WIDTH), damit es als breiter Lichtstreifen erscheint.
            val pos = if (look.charging) (t / SWEEP_SECONDS) % 1f * 1.3f - 0.15f else -1f
            val sweep = floatArrayOf(SWEEP_WIDTH, 0f, 0.5f - SWEEP_WIDTH * pos, 0f, 1f, 0f, 0f, 0f, 1f)
            if (p.material.hasParameter("emissiveUvMatrix")) p.setParameter("emissiveUvMatrix", MaterialInstance.FloatElement.MAT3, sweep, 0, 1)
            val glow = if (look.charging) SWEEP_GLOW else 0f
            if (p.material.hasParameter("emissiveFactor")) p.setParameter("emissiveFactor", 0.08f * glow, 1.0f * glow, 0.4f * glow)
        }
        cable?.let { c -> if (c.material.hasParameter("emissiveFactor")) c.setParameter("emissiveFactor", 0.18f * pulse, 0.85f * pulse, 0.45f * pulse) }
        if (look.plugged != cableShown) {
            cableShown = look.plugged
            if (cableShown) scene.addEntities(cableEntities) else scene.removeEntities(cableEntities)
        }
    }

    private fun invalidate(frames: Int) {
        framesLeft = maxOf(framesLeft, frames)
        if (!posted && textureView != null) { posted = true; choreographer.postFrameCallback(this) }
    }

    override fun doFrame(frameTimeNanos: Long) {
        posted = false
        val dt = if (lastNanos == 0L) 1f / 60f else ((frameTimeNanos - lastNanos) / 1e9f).coerceIn(0f, 0.1f)
        lastNanos = frameTimeNanos
        // Schwung nach dem Loslassen ausklingen lassen
        val spinning = !dragging && (abs(velYaw) > 0.002f || abs(velPitch) > 0.002f)
        if (spinning) {
            yaw += velYaw * dt; pitch = (pitch + velPitch * dt).coerceIn(MIN_PITCH, MAX_PITCH)
            val decay = exp(-dt * 3.2f); velYaw *= decay; velPitch *= decay
        }
        // Beim Laden mit halber Bildrate weiterzeichnen
        val animate = look.charging
        frameToggle = !frameToggle
        val draw = framesLeft > 0 || spinning || dragging || (animate && frameToggle)
        if (draw) {
            applyLook(frameTimeNanos / 1e9f)
            placeCamera()
            val sc = swapChain
            if (sc != null && uiHelper.isReadyToRender && renderer.beginFrame(sc, frameTimeNanos)) {
                renderer.render(view)
                renderer.endFrame()
            }
            if (framesLeft > 0) framesLeft--
        }
        if (framesLeft > 0 || spinning || dragging || animate) { posted = true; choreographer.postFrameCallback(this) } else lastNanos = 0L
    }

    private fun placeCamera() {
        val cp = cos(pitch.toDouble()); val sp = sin(pitch.toDouble())
        val ex = TARGET[0] + RADIUS * cp * sin(yaw.toDouble())
        val ey = TARGET[1] + RADIUS * sp
        val ez = TARGET[2] + RADIUS * cp * cos(yaw.toDouble())
        camera.lookAt(ex, ey, ez, TARGET[0], TARGET[1], TARGET[2], 0.0, 1.0, 0.0)
    }
}
