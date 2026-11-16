package app.raum.platform.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/**
 * Deutet die Rohwerte eines Näherungssensors. Die Sensoren sind uneinheitlich: manche melden Zentimeter,
 * viele nur zwei Stufen – und nicht immer 0 und maximumRange (das Rockchip-Panel meldet 0 und 1).
 * „Fern“ ist deshalb der größte bisher gesehene Wert, „nah“ alles darunter.
 */
class ProximityInterpreter(private val maxRange: Float) {
    private var far = 0f

    fun isNear(value: Float): Boolean {
        if (value > far) far = value
        return value < minOf(maxRange, 5f) && (value <= 0f || value < far)
    }
}

/** Helligkeits- und Näherungssensor des Panels (Spez. 3.1). Fehlende Sensoren liefern null. */
class AmbientSensors(context: Context) {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val lightSensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val proximitySensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    val hasLight: Boolean get() = lightSensor != null
    val hasProximity: Boolean get() = proximitySensor != null

    init {
        proximitySensor?.let { Log.i(TAG, "Näherungssensor „${it.name}“: maximumRange=${it.maximumRange}, resolution=${it.resolution}") }
    }

    /** Umgebungslicht in Lux. */
    val lux: Flow<Float?> = sensorFlow(lightSensor) { it.values[0] }

    /** true = Objekt nah (Person vor dem Panel). */
    val near: Flow<Boolean?> = run {
        val interpreter = ProximityInterpreter(proximitySensor?.maximumRange ?: 5f)
        sensorFlow(proximitySensor) { e ->
            val raw = e.values[0]
            interpreter.isNear(raw).also { Log.d(TAG, "Näherung: Rohwert $raw → ${if (it) "nah" else "frei"}") }
        }.distinctUntilChanged()
    }

    private fun <T> sensorFlow(sensor: Sensor?, map: (SensorEvent) -> T): Flow<T?> {
        if (sensor == null || manager == null) return flowOf(null)
        return callbackFlow {
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) { trySend(map(event)) }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            awaitClose { manager.unregisterListener(listener) }
        }
    }

    private companion object { const val TAG = "raum.sensors" }
}
