package app.raum

import app.raum.automation.TestClock
import app.raum.platform.display.BrightnessCurve
import app.raum.platform.display.DisplayController
import app.raum.platform.sensors.ProximityInterpreter
import app.raum.platform.display.DisplayMode
import app.raum.platform.display.DisplaySettings
import app.raum.platform.display.SleepAction
import app.raum.security.AdminPinStore
import app.raum.security.AdminPinStore.VerifyResult
import app.raum.security.InMemoryKeyValueStore
import app.raum.security.MaintenanceSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.ZoneOffset
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class PlatformLogicTest {

    // --- PIN ------------------------------------------------------------------

    private val clock = TestClock(ZonedDateTime.of(2026, 9, 21, 12, 0, 0, 0, ZoneOffset.UTC))

    @Test
    fun `pin is stored as hash and verifies`() {
        val kv = InMemoryKeyValueStore()
        val pins = AdminPinStore(kv, clock)
        assertEquals(VerifyResult.NotSet, pins.verify("1234"))
        assertEquals(VerifyResult.Ok, pins.setPin("482915"))
        assertTrue(pins.isSet)
        assertEquals(VerifyResult.Ok, pins.verify("482915"))
        assertEquals(VerifyResult.Wrong(4), pins.verify("000000"))
        // PIN darf nirgends im Klartext liegen
        listOf("admin_pin_hash", "admin_pin_salt").forEach { assertFalse(kv.getString(it)!!.contains("482915")) }
    }

    @Test
    fun `changing pin requires current pin`() {
        val pins = AdminPinStore(InMemoryKeyValueStore(), clock)
        pins.setPin("1111")
        assertTrue(pins.setPin("2222", current = "9999") is VerifyResult.Wrong)
        assertEquals(VerifyResult.Ok, pins.verify("1111"))
        assertEquals(VerifyResult.Ok, pins.setPin("2222", current = "1111"))
        assertEquals(VerifyResult.Ok, pins.verify("2222"))
    }

    @Test
    fun `lockout after repeated failures, doubling, survives restart`() {
        val kv = InMemoryKeyValueStore()
        var pins = AdminPinStore(kv, clock)
        pins.setPin("1234")
        repeat(4) { pins.verify("0000") }
        val locked = pins.verify("0000") as VerifyResult.LockedOut
        assertEquals(clock.instant().plusSeconds(30), locked.until)
        // Auch die richtige PIN wird während der Sperre abgelehnt
        assertTrue(pins.verify("1234") is VerifyResult.LockedOut)
        // „Neustart“: neue Instanz, gleicher Speicher
        pins = AdminPinStore(kv, clock)
        assertTrue(pins.verify("1234") is VerifyResult.LockedOut)
        clock.now = clock.now.plusSeconds(31)
        val second = pins.verify("0000") as VerifyResult.LockedOut
        assertEquals(clock.instant().plusSeconds(60), second.until)
        clock.now = clock.now.plusSeconds(61)
        assertEquals(VerifyResult.Ok, pins.verify("1234"))
        assertEquals(VerifyResult.Wrong(4), pins.verify("0000")) // Zähler zurückgesetzt
    }

    @Test
    fun `pin format`() {
        val pins = AdminPinStore(InMemoryKeyValueStore(), clock)
        assertFalse(pins.isValidFormat("123"))
        assertFalse(pins.isValidFormat("12a4"))
        assertTrue(pins.isValidFormat("1234"))
        assertFalse(pins.isValidFormat("123456789"))
    }

    @Test
    fun `maintenance session locks after inactivity`() {
        val s = MaintenanceSession(clock, Duration.ofMinutes(5))
        s.unlock()
        clock.now = clock.now.plusMinutes(4); s.touch()
        clock.now = clock.now.plusMinutes(4)
        assertTrue(s.checkTimeout())
        clock.now = clock.now.plusMinutes(2)
        assertFalse(s.checkTimeout())
    }

    // --- Display -------------------------------------------------------------

    @Test
    fun `brightness curve is monotonic and bounded`() {
        assertEquals(0.1f, BrightnessCurve.target(0f, 0.1f, 1f), 0.001f)
        assertEquals(1f, BrightnessCurve.target(5000f, 0.1f, 1f), 0.001f)
        val values = listOf(0f, 5f, 50f, 200f, 800f).map { BrightnessCurve.target(it, 0.1f, 1f) }
        assertEquals(values.sorted(), values)
    }

    private class DisplayFixture(
        scope: TestScope, s: DisplaySettings, canTurnOff: Boolean = false,
        initialNear: Boolean? = null, restingNear: Boolean? = null,
    ) {
        val settings = MutableStateFlow(s)
        val lux = MutableStateFlow<Float?>(null)
        val near = MutableStateFlow<Boolean?>(initialNear)
        val learned = mutableListOf<Boolean>()
        val controller = DisplayController(
            settings, lux, near, scope.backgroundScope,
            nowMs = { scope.testScheduler.currentTime }, canTurnOff = { canTurnOff },
            restingNear = restingNear, onRestingLearned = { learned += it },
        ).also { it.start() }
    }

    @Test
    fun `turnOff from outside really turns off only where allowed`() = runTest {
        // Einstellung „Bildschirmschoner“ gilt nur für den Ruhezustand – „aus“ von außen meint aus
        val owner = DisplayFixture(this, DisplaySettings(sleepAction = SleepAction.SCREENSAVER), canTurnOff = true)
        runCurrent()
        owner.controller.turnOff(); runCurrent()
        assertEquals(DisplayMode.OFF, owner.controller.mode.value)
        owner.controller.wake(); runCurrent()
        assertEquals(DisplayMode.ACTIVE, owner.controller.mode.value)
        owner.controller.screensaver(); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, owner.controller.mode.value)

        val plain = DisplayFixture(this, DisplaySettings(), canTurnOff = false)
        runCurrent()
        plain.controller.turnOff(); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, plain.controller.mode.value)
    }

    @Test
    fun `display sleeps after timeout and wakes on proximity`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60))
        runCurrent()
        advanceTimeBy(59_000); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        f.near.value = true; runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
    }

    @Test
    fun `walking past is shorter than the dwell time and does not wake`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60, proximityDwellMs = 1000))
        advanceTimeBy(61_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        // Vorbeigehen mit Flackern: mehrmals kurz nah, nie eine Sekunde am Stück
        repeat(3) {
            f.near.value = true; runCurrent()
            advanceTimeBy(600); runCurrent()
            f.near.value = false; runCurrent()
            advanceTimeBy(200); runCurrent()
        }
        advanceTimeBy(5_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        // Davor stehen bleiben weckt
        f.near.value = true; runCurrent()
        advanceTimeBy(999); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        advanceTimeBy(2); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
    }

    @Test
    fun `sensor that rests on near learns its resting state and wakes on the opposite`() = runTest {
        // Rockchip-Panel an der Wand: in Ruhe dauerhaft „nah“, jemand davor → kurz „frei“
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60, proximityDwellMs = 1000), initialNear = true)
        advanceTimeBy(60_000 + DisplayController.RESTING_MIN_OBSERVED_MS + 1_000); runCurrent()
        assertEquals(listOf(true), f.learned)
        assertEquals(false, f.controller.currentNear.value)
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        // Vorbeigehen: kurz frei, zurück in Ruhe – die Rückkehr weckt nicht mehr
        f.near.value = false; runCurrent()
        assertEquals(true, f.controller.currentNear.value)
        advanceTimeBy(300); runCurrent()
        f.near.value = true; runCurrent()
        advanceTimeBy(5_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        // Davor bleiben weckt
        f.near.value = false; runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
    }

    @Test
    fun `real wall panel sequence wakes while standing in front, not when walking away`() = runTest {
        // Mitschnitt vom Tablet (12-07 11:50–11:53): kein Anfangswert, Ruhe = nah, davor stehen = frei
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 30, proximityDwellMs = 1000))
        advanceTimeBy(31_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        fun step(near: Boolean, holdMs: Long) { f.near.value = near; runCurrent(); advanceTimeBy(holdMs); runCurrent() }
        step(false, 3_400)   // frei – erstes Ereignis: weg von der Ruhe
        f.controller.sleepNow(); runCurrent()
        step(true, 450)
        step(false, 800)
        f.controller.sleepNow(); runCurrent()
        step(true, 94_000)   // Ruhe
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        assertEquals(listOf(true), f.learned)

        f.near.value = false; runCurrent()   // davor stehen
        advanceTimeBy(1_001); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
        advanceTimeBy(14_000); runCurrent()
        f.controller.sleepNow(); runCurrent()
        step(true, 5_000)    // weggehen weckt nicht
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        step(false, 200)     // kurzer Ausschlag
        step(true, 5_000)
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        assertEquals(listOf(true), f.learned)
    }

    @Test
    fun `using the panel for minutes after a restart does not flip the resting state`() = runTest {
        // Lampen einstellen: jemand steht minutenlang davor (Sensor „frei“), das Panel ist dabei aktiv
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 30, proximityDwellMs = 1000), restingNear = true)
        f.near.value = true; runCurrent()
        f.near.value = false; runCurrent()
        repeat(20) { advanceTimeBy(20_000); f.controller.userActivity(); runCurrent() }
        assertTrue(f.learned.isEmpty())

        // Weggehen, Panel schläft ein; Weggehen weckt nicht, wieder davor stehen schon
        f.near.value = true; runCurrent()
        advanceTimeBy(31_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        advanceTimeBy(5_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        f.near.value = false; runCurrent()
        advanceTimeBy(1_001); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
        assertTrue(f.learned.isEmpty())
    }

    @Test
    fun `a wrong remembered resting state is corrected after ten minutes of sleep`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 30, proximityDwellMs = 1000), restingNear = false)
        f.near.value = true; runCurrent()   // in Wahrheit Ruhe
        advanceTimeBy(30_000 + DisplayController.RESTING_RELEARN_MS + 1_000); runCurrent()
        assertEquals(listOf(true), f.learned)
        assertEquals(false, f.controller.currentNear.value)
    }

    @Test
    fun `remembered resting state applies right after a restart`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 10, proximityDwellMs = 1000), initialNear = true, restingNear = true)
        advanceTimeBy(11_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        f.near.value = false; runCurrent()
        advanceTimeBy(200); runCurrent()
        f.near.value = true; runCurrent()
        advanceTimeBy(3_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
        assertTrue(f.learned.isEmpty())
    }

    @Test
    fun `turning proximity wake off during the dwell time cancels the wake`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60, proximityDwellMs = 1000))
        advanceTimeBy(61_000); runCurrent()
        f.near.value = true; runCurrent()
        f.settings.value = f.settings.value.copy(proximityWake = false)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
    }

    @Test
    fun `without dwell time leaving the proximity sensor wakes as well`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60, proximityDwellMs = 0))
        f.near.value = true; runCurrent()
        advanceTimeBy(61_000); runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)

        f.near.value = false; runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
    }

    @Test
    fun `proximity changes are ignored when the setting is off`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60, proximityWake = false))
        runCurrent()
        advanceTimeBy(61_000); runCurrent()
        f.near.value = true; runCurrent()
        f.near.value = false; runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, f.controller.mode.value)
    }

    @Test
    fun `proximity raw values are read as near and far whatever the sensor reports`() {
        // Rockchip-Panel: 0 und 1, maximumRange 1 oder 9 – je nach HAL
        for (range in listOf(1f, 9f)) {
            val p = ProximityInterpreter(range)
            assertEquals(false, p.isNear(1f))
            assertEquals(true, p.isNear(0f))
            assertEquals(false, p.isNear(1f))
        }
        // Zweistufig 0 / maximumRange
        ProximityInterpreter(5f).let { assertEquals(false, it.isNear(5f)); assertEquals(true, it.isNear(0f)) }
        // Zentimeter
        ProximityInterpreter(10f).let { assertEquals(false, it.isNear(10f)); assertEquals(true, it.isNear(3f)); assertEquals(false, it.isNear(8f)) }
        // Start mit Hand davor
        assertEquals(true, ProximityInterpreter(1f).isNear(0f))
    }

    @Test
    fun `touch resets idle timer`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 60))
        runCurrent()
        advanceTimeBy(50_000); f.controller.userActivity()
        advanceTimeBy(50_000); runCurrent()
        assertEquals(DisplayMode.ACTIVE, f.controller.mode.value)
    }

    @Test
    fun `display off only when allowed, otherwise screensaver`() = runTest {
        val off = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 10, sleepAction = SleepAction.DISPLAY_OFF), canTurnOff = true)
        val fallback = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 10, sleepAction = SleepAction.DISPLAY_OFF), canTurnOff = false)
        advanceTimeBy(11_000); runCurrent()
        assertEquals(DisplayMode.OFF, off.controller.mode.value)
        assertEquals(DisplayMode.SCREENSAVER, fallback.controller.mode.value)
    }

    @Test
    fun `never sleeps when disabled and proximity wake can be turned off`() = runTest {
        val never = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = null))
        val noProx = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = 10, proximityWake = false))
        advanceTimeBy(3_600_000); runCurrent()
        assertEquals(DisplayMode.ACTIVE, never.controller.mode.value)
        assertEquals(DisplayMode.SCREENSAVER, noProx.controller.mode.value)
        noProx.near.value = true; runCurrent()
        assertEquals(DisplayMode.SCREENSAVER, noProx.controller.mode.value)
    }

    @Test
    fun `auto brightness follows ambient light smoothly`() = runTest {
        val f = DisplayFixture(this, DisplaySettings(sleepAfterSeconds = null, minBrightness = 0.1f, maxBrightness = 1f))
        f.lux.value = 1000f
        runCurrent()
        advanceTimeBy(500); runCurrent()
        val first = f.controller.brightness.value
        advanceTimeBy(10_000); runCurrent()
        val settled = f.controller.brightness.value
        assertNotEquals(first, settled) // nicht sprunghaft
        assertEquals(1f, settled, 0.02f)
        f.lux.value = 0f
        advanceTimeBy(10_000); runCurrent()
        assertEquals(0.1f, f.controller.brightness.value, 0.02f)

        f.settings.value = f.settings.value.copy(autoBrightness = false, manualBrightness = 0.5f)
        advanceTimeBy(10_000); runCurrent()
        assertEquals(0.5f, f.controller.brightness.value, 0.02f)
    }

    // --- Absturzprotokoll ---------------------------------------------------

    @Test
    fun `crash summary keeps root cause and survives restart once`() {
        val file = java.io.File.createTempFile("crash", ".txt").also { it.delete() }
        val rec = app.raum.platform.service.CrashRecorder(file)
        val error = RuntimeException("außen", IllegalStateException("Datenbank voll"))
        file.writeText(rec.summary("main", error))
        val text = rec.takeLastCrash()!!
        assertTrue(text, text.contains("IllegalStateException: Datenbank voll"))
        assertTrue(text.contains("Thread main"))
        assertEquals(null, rec.takeLastCrash()) // nur einmal gemeldet
    }
}
