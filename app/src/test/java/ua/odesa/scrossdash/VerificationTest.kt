package ua.odesa.scrossdash

import android.content.Intent
import androidx.car.app.CarContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.*
import org.junit.Test
import ua.odesa.scrossdash.auto.BentoCanvasRenderer
import ua.odesa.scrossdash.auto.SCrossSession
import ua.odesa.scrossdash.data.SettingsStore
import ua.odesa.scrossdash.data.db.*
import ua.odesa.scrossdash.data.log.BackupRestoreParser
import ua.odesa.scrossdash.data.log.CsvLogSink
import ua.odesa.scrossdash.domain.DtcDecoder
import ua.odesa.scrossdash.domain.DtcSeverity
import ua.odesa.scrossdash.domain.SolarCalculator
import ua.odesa.scrossdash.domain.SolarTwilightHelper
import ua.odesa.scrossdash.domain.TelemetryEngine
import ua.odesa.scrossdash.model.AppSettings
import ua.odesa.scrossdash.model.DashboardState
import ua.odesa.scrossdash.model.FuelTankInfo
import ua.odesa.scrossdash.model.HybridMode
import ua.odesa.scrossdash.model.RawObdSnapshot
import ua.odesa.scrossdash.ui.AnalyticsPeriod
import ua.odesa.scrossdash.ui.computePeriodKpi
import ua.odesa.scrossdash.ui.deduplicateTrips
import ua.odesa.scrossdash.ui.formatTripsCountUk
import java.util.Calendar
import java.util.TimeZone

class VerificationTest {

    // ──────── In-Memory Test Doubles ────────

    private class FakeSettingsStore(
        initialTankLiters: Float = 32.0f,
        initialCalibrated: Boolean = false,
        initialHeadlightsReminder: Boolean = false,
        initialOdometerKm: Float = 0f,
        initialStationaryFuelPct: Float = 0f
    ) : SettingsStore {
        private val _settings = MutableStateFlow(
            AppSettings(
                fuelPriceUah = 56.50f,
                mafCalibration = 1.00f,
                tankCapacityLiters = 47.0f,
                headlightsReminderEnabled = initialHeadlightsReminder,
                odometerKm = initialOdometerKm
            )
        )
        override val settings: StateFlow<AppSettings> = _settings

        private val _calibratedTankLiters = MutableStateFlow(initialTankLiters)
        override val calibratedTankLiters: StateFlow<Float> = _calibratedTankLiters

        private val _isTankCalibrated = MutableStateFlow(initialCalibrated)
        override val isTankCalibrated: StateFlow<Boolean> = _isTankCalibrated

        private val _lastStationaryFuelPct = MutableStateFlow(initialStationaryFuelPct)
        override val lastStationaryFuelPct: StateFlow<Float> = _lastStationaryFuelPct

        var anchorCallCount = 0

        fun setHeadlightsReminderEnabled(enabled: Boolean) {
            _settings.value = _settings.value.copy(headlightsReminderEnabled = enabled)
        }

        fun setDemoMode(enabled: Boolean) {
            _settings.value = _settings.value.copy(demoMode = enabled)
        }

        override fun saveRemainingTankLiters(liters: Float) {
            _calibratedTankLiters.value = liters.coerceIn(0f, _settings.value.tankCapacityLiters)
        }

        override fun anchorTankToSensor(liters: Float) {
            anchorCallCount++
            _calibratedTankLiters.value = liters.coerceIn(0f, _settings.value.tankCapacityLiters)
            _isTankCalibrated.value = true
        }

        override fun saveLastStationaryFuelPct(pct: Float) {
            _lastStationaryFuelPct.value = pct.coerceIn(0f, 100f)
        }

        override fun markRefueledToFull() {
            anchorTankToSensor(_settings.value.tankCapacityLiters)
            saveLastStationaryFuelPct(95.0f)
        }

        override fun updateOdometerKm(odometerKm: Float) {
            _settings.value = _settings.value.copy(odometerKm = odometerKm.coerceAtLeast(0f))
        }

        override fun incrementOdometerKm(deltaKm: Float) {
            if (deltaKm <= 0f) return
            _settings.value = _settings.value.copy(odometerKm = _settings.value.odometerKm + deltaKm)
        }
    }

    private class FakeExpenseStore : ExpenseStore {
        private var nextId = 1L
        private val expenseList = mutableListOf<ExpenseRecord>()
        private val _expenses = MutableStateFlow<List<ExpenseRecord>>(emptyList())
        override val expenses: StateFlow<List<ExpenseRecord>> = _expenses

        private val _pendingRefuel = MutableStateFlow<AutoRefuelEvent?>(null)
        override val pendingRefuel: StateFlow<AutoRefuelEvent?> = _pendingRefuel

        private val consumableList = defaultSCrossConsumables(isWinterSeason = true)
            .mapIndexed { idx, item -> item.copy(id = idx + 1L) }
            .toMutableList()
        private val _consumables = MutableStateFlow<List<ConsumableItem>>(consumableList.toList())
        override val consumables: StateFlow<List<ConsumableItem>> = _consumables

        private var lastAutoRefuelMs: Long = Long.MIN_VALUE

        override fun recordAutoRefuel(event: AutoRefuelEvent): AutoRefuelEvent? {
            val latest = listOfNotNull(
                lastAutoRefuelMs.takeIf { it != Long.MIN_VALUE },
                _pendingRefuel.value?.timestampMs
            ).maxOrNull()
            if (latest != null && kotlin.math.abs(event.timestampMs - latest) < ExpenseRepository.AUTO_REFUEL_DEBOUNCE_MS) {
                return null
            }
            lastAutoRefuelMs = event.timestampMs
            _pendingRefuel.value = event
            return event
        }

        override fun confirmPendingRefuel(overrideRecord: ExpenseRecord?) {
            val pending = _pendingRefuel.value
            if (pending == null && overrideRecord == null) return
            val saved = (overrideRecord ?: ExpenseRecord(
                timestampMs = pending!!.timestampMs,
                category = ExpenseCategory.FUEL,
                title = if (pending.isFullTank) "Авто-заправка (повний бак)" else "Авто-заправка",
                amountUah = pending.estimatedCostUah,
                odometerKm = pending.odometerKm,
                liters = pending.addedLiters,
                pricePerLiter = pending.pricePerLiterUah,
                isFullTank = pending.isFullTank,
                isAutoDetected = true,
                note = "Підтверджена авто-заправка (PID 0x2F)"
            )).copy(id = nextId++, isAutoDetected = true)
            _pendingRefuel.value = null
            expenseList.add(0, saved)
            _expenses.value = expenseList.toList()
        }

        override fun dismissPendingRefuel() {
            _pendingRefuel.value = null
        }

        override fun addDistanceToMountedTire(deltaKm: Float) {
            if (deltaKm <= 0f) return
            for (i in consumableList.indices) {
                if (consumableList[i].isTireSet && consumableList[i].isMounted) {
                    consumableList[i] = consumableList[i].copy(accumulatedKm = consumableList[i].accumulatedKm + deltaKm)
                }
            }
            _consumables.value = consumableList.toList()
        }
    }

    private class FakeTripStore : TripStore {
        private var nextId = 1L
        private val records = mutableListOf<TripRecord>()
        private val _trips = MutableStateFlow<List<TripRecord>>(emptyList())
        override val trips: StateFlow<List<TripRecord>> = _trips

        var upsertCalls = 0

        override suspend fun upsertActiveTrip(record: TripRecord): Long {
            if (record.distanceKm < 0.20f) return 0L
            upsertCalls++
            val existingIdx = if (record.id > 0) {
                records.indexOfFirst { it.id == record.id }
            } else {
                records.indexOfFirst { it.startTimeMs == record.startTimeMs }
            }
            return if (existingIdx >= 0) {
                val existingId = records[existingIdx].id
                records[existingIdx] = record.copy(id = existingId)
                _trips.value = records.toList()
                existingId
            } else {
                val assigned = nextId++
                records.add(record.copy(id = assigned))
                _trips.value = records.toList()
                assigned
            }
        }

        override suspend fun deleteTripById(id: Long) {
            if (id <= 0L) return
            records.removeAll { it.id == id }
            _trips.value = records.toList()
        }

        override suspend fun getLatestTrip(): TripRecord? = records.maxByOrNull { it.startTimeMs }
    }

    private class FakeCsvSink : CsvLogSink {
        private var seq = 0
        var activeFile: String? = null
        val events = mutableListOf<String>()
        var closeCount = 0
        var discardCount = 0

        override fun startSession(): String {
            seq++
            val name = "scross_telemetry_test_$seq.csv"
            activeFile = name
            return name
        }

        override fun closeSession() {
            closeCount++
            activeFile = null
        }

        override fun discardSession() {
            discardCount++
            activeFile = null
        }

        override fun flush() {}
        override fun getCurrentFileName(): String? = activeFile
        override fun logEvent(eventNote: String) {
            events.add(eventNote)
        }

        override fun logRow(
            isDemo: Boolean, connState: String, rpm: Int, speedKmh: Int, accelKmhPerSec: Float,
            coolantC: Int, intakeC: Int, mafGps: Float, mapKpa: Int, baroKpa: Int, boostBar: Float,
            throttlePct: Float, engineLoadPct: Float, voltage12v: Float, lambda: Float,
            rawFuelPct: Float?, isFuelCut: Boolean, instantFuelVal: String, instantFuelUnit: String,
            tripDistKm: Float, tripFuelL: Float, avgL100km: Float, tankRemL: Float, tankToFullL: Float,
            hybridMode: String, hybridSavedMl: Int, ecoTotal: Int, ecoAccel: Int, ecoBrake: Int,
            ecoCruise: Int, careTotal: Int, careWarmup: Int, careLspi: Int, careThermal: Int,
            turboCooldownSec: Int, dtcCodes: List<String>, eventNote: String
        ) {}
    }

    // ──────── Core & Night Audit Unit Tests ────────

    @Test
    fun testSingleRowTripUpsertAndIgnitionOffReset() {
        val settings = FakeSettingsStore(initialTankLiters = 30f, initialCalibrated = true)
        val tripStore = FakeTripStore()
        val csvSink = FakeCsvSink()
        val finalizedNotifications = mutableListOf<TripRecord>()

        val engine = TelemetryEngine(
            settingsRepo = settings,
            tripRepo = tripStore,
            csvLogger = csvSink,
            onTripFinalized = { finalizedNotifications.add(it) },
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        for (i in 0 until 40) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 54,
                    coolantTempC = 85,
                    mafGramsPerSec = 9.0f,
                    mapKpa = 105,
                    baroKpa = 101,
                    throttlePct = 22f,
                    voltage12v = 14.1f,
                    timestampMs = ts
                )
            )
        }

        assertTrue("Expected >= 2 auto-save upserts, got ${tripStore.upsertCalls}", tripStore.upsertCalls >= 2)
        assertEquals("Expected strictly 1 row for active trip", 1, tripStore.trips.value.size)
        assertTrue("Expected distance >= 0.5 km", engine.state.value.tripDistanceKm >= 0.5f)
        assertEquals("scross_telemetry_test_1.csv", tripStore.trips.value.first().csvFileName)

        // Traffic-light Start-Stop (RPM == 0, 48V DC-DC at 12.4V for 25s) must NOT finalize the trip!
        for (i in 0 until 25) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 85,
                    mafGramsPerSec = 0f,
                    voltage12v = 12.4f,
                    timestampMs = ts
                )
            )
        }
        assertTrue("Start-Stop at 12.4V must NOT finalize or reset trip", engine.state.value.tripDistanceKm >= 0.5f)
        assertTrue("No arrival notification during Start-Stop", finalizedNotifications.isEmpty())

        // Ignition-Off via ECU STANDBY > 12s
        repeat(5) {
            engine.onEcuSleepTick(3f)
        }

        assertEquals("Still strictly 1 row after finalization", 1, tripStore.trips.value.size)
        assertEquals("Expected 1 arrival summary notification", 1, finalizedNotifications.size)
        assertEquals("scross_telemetry_test_1.csv", finalizedNotifications.first().csvFileName)
        assertTrue("CSV session must be closed on finalization", csvSink.closeCount >= 1)
        assertNull("No active CSV file after finalization", csvSink.activeFile)

        assertEquals(0f, engine.state.value.tripDistanceKm, 0.001f)
        assertEquals(0f, engine.state.value.tripFuelUsedLiters, 0.001f)
        assertEquals(0f, engine.state.value.hybridSavedLiters, 0.001f)
        assertEquals(0, engine.state.value.eco.totalScore)
        assertEquals(100, engine.state.value.care.totalScore)
    }

    @Test
    fun testEcoCruiseCityFlowAccumulationAndStationaryFreeze() {
        val settings = FakeSettingsStore(initialTankLiters = 30f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        assertEquals(0, engine.state.value.eco.totalScore)
        assertEquals(0, engine.state.value.eco.speedSteadiness)

        // Stationary ticks must keep all Eco sub-scores frozen at 0
        var ts = 1_700_000_000_000L
        for (i in 0 until 10) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    throttlePct = 14f,
                    coolantTempC = 80,
                    timestampMs = ts
                )
            )
        }
        assertEquals(0, engine.state.value.eco.speedSteadiness)
        assertEquals(0, engine.state.value.eco.totalScore)

        // Calm city flow for 40s at 45 km/h (~0.5 km, moderated rate ~3.8 per 100m -> ~19 pts)
        for (i in 0 until 40) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1750,
                    speedKmh = 45,
                    throttlePct = 22f + (i % 2) * 1f,
                    mafGramsPerSec = 7.5f,
                    mapKpa = 104,
                    baroKpa = 101,
                    coolantTempC = 82,
                    timestampMs = ts
                )
            )
        }

        val cruiseAfterFlow = engine.state.value.eco.speedSteadiness
        val totalAfterFlow = engine.state.value.eco.totalScore
        assertTrue("Expected ecoCruiseScore > 12 in calm city flow, got $cruiseAfterFlow", cruiseAfterFlow > 12)
        assertTrue("Expected totalEco to increase, got $totalAfterFlow", totalAfterFlow > 0)

        // Stop at traffic light -> scores must remain completely frozen
        for (i in 0 until 15) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    throttlePct = 13f,
                    coolantTempC = 82,
                    timestampMs = ts
                )
            )
        }
        assertEquals("ecoCruiseScore must remain frozen when stationary", cruiseAfterFlow, engine.state.value.eco.speedSteadiness)
        assertEquals("totalEco must remain frozen when stationary", totalAfterFlow, engine.state.value.eco.totalScore)
    }

    @Test
    fun testStationaryPid2FFuelAnchoringAndMotionSloshRejection() {
        val settings = FakeSettingsStore(initialTankLiters = 32.0f, initialCalibrated = false)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        var ts = 1_700_000_000_000L

        // 1. While moving, even wildly sloshing PID 0x2F readings must NOT calibrate the tank
        val sloshSamples = listOf(35f, 55f, 38f, 40f, 36f)
        for (pct in sloshSamples) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 2000,
                    speedKmh = 50,
                    mafGramsPerSec = 8f,
                    rawFuelLevelPct = pct,
                    timestampMs = ts
                )
            )
        }
        assertFalse("Must NOT anchor tank while moving", settings.isTankCalibrated.value)
        assertTrue("Tank should remain near 32L via MAF only", engine.state.value.fuelTank.remainingLiters > 31.5f)

        // 2. Come to a stop and collect >= 12 stationary samples around median 37% (~17.39L on 47L tank)
        val stationaryPcts = listOf(36f, 37f, 60f, 38f, 37f, 37f, 37f, 37f, 37f, 37f, 37f, 37f)
        for (pct in stationaryPcts) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    mafGramsPerSec = 2.0f,
                    rawFuelLevelPct = pct,
                    timestampMs = ts
                )
            )
        }

        val expectedLiters = (37f / 100f) * 47.0f
        assertTrue("Tank must be calibrated when stationary >= 12 samples", settings.isTankCalibrated.value)
        assertEquals(expectedLiters, engine.state.value.fuelTank.remainingLiters, 0.25f)
        assertEquals(37f, engine.state.value.fuelTank.rawSensorPct ?: 0f, 0.5f)
        assertEquals(37f, settings.lastStationaryFuelPct.value, 0.5f)
    }

    @Test
    fun testFullTankSensorCeilingRounding() {
        // Direct ceiling helper verification: >= 93.0% rounds up to full 47.0 L
        assertEquals(47.0f, TelemetryEngine.computeEffectiveSensorLiters(93.0f, 47.0f), 0.001f)
        assertEquals(47.0f, TelemetryEngine.computeEffectiveSensorLiters(94.9f, 47.0f), 0.001f)
        assertEquals((92.5f / 100f) * 47.0f, TelemetryEngine.computeEffectiveSensorLiters(92.5f, 47.0f), 0.001f)

        // End-to-end check at trip start after refueling to click-off (~94.9% from S-Cross float)
        val settings = FakeSettingsStore(initialTankLiters = 32.0f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        var ts = 1_700_000_000_000L
        for (i in 0 until 12) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    mafGramsPerSec = 0f,
                    rawFuelLevelPct = 94.9f,
                    timestampMs = ts
                )
            )
        }

        assertEquals(47.0f, engine.state.value.fuelTank.remainingLiters, 0.05f)
        assertEquals(100, engine.state.value.fuelTank.remainingPct)
        assertEquals(1, settings.anchorCallCount)
    }

    @Test
    fun testNoMidTripTankReAnchoringOnSlopedTrafficLights() {
        val settings = FakeSettingsStore(
            initialTankLiters = 36.7f,
            initialCalibrated = true,
            initialStationaryFuelPct = 78.0f
        )
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        var ts = 1_700_000_000_000L
        // Start driving with matching sensor reading (~78.0% = 36.7L) past 0.05 km
        for (i in 0 until 20) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1900,
                    speedKmh = 45, // 20s @ 45 km/h = 0.25 km (> 0.05 km)
                    coolantTempC = 85,
                    mafGramsPerSec = 7.0f,
                    rawFuelLevelPct = 78.0f,
                    timestampMs = ts
                )
            )
        }
        assertEquals("No re-anchor at steady start", 0, settings.anchorCallCount)
        val fuelBeforeStop = engine.state.value.fuelTank.remainingLiters

        // Stop 15 seconds at sloped traffic lights with PID 0x2F swinging wildly between 75.3% and 87.5%
        val trafficLightSwings = listOf(
            75.3f, 75.3f, 76.0f, 87.5f, 87.5f,
            86.0f, 75.8f, 87.5f, 87.5f, 87.5f,
            75.3f, 76.0f, 85.0f, 87.5f, 87.5f
        )
        for (pct in trafficLightSwings) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 85,
                    mafGramsPerSec = 1.6f,
                    rawFuelLevelPct = pct,
                    timestampMs = ts
                )
            )
        }

        // Must NEVER jump/re-anchor mid-trip at sloped traffic lights!
        assertEquals("Traffic-light slopes must NOT re-anchor tank", 0, settings.anchorCallCount)
        assertTrue(
            "Remaining tank should decrease monotonically via MAF only (was $fuelBeforeStop, now ${engine.state.value.fuelTank.remainingLiters})",
            engine.state.value.fuelTank.remainingLiters <= fuelBeforeStop &&
                engine.state.value.fuelTank.remainingLiters > fuelBeforeStop - 0.1f
        )

        // Drive briefly to clear previous sloped stationary buffer, then stop at gas station after filling up to 94.9% (+16.9% over 78.0%)
        ts += 1000L
        engine.processSnapshot(
            RawObdSnapshot(rpm = 1800, speedKmh = 20, coolantTempC = 85, rawFuelLevelPct = 94.9f, timestampMs = ts)
        )
        for (i in 0 until 18) {
            ts += 2000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 85,
                    mafGramsPerSec = 0.5f,
                    rawFuelLevelPct = 94.9f,
                    timestampMs = ts
                )
            )
        }
        assertEquals("Stationary engine-on refuel >= 15 samples & >= +15% must re-anchor to 47L", 1, settings.anchorCallCount)
        assertEquals(47.0f, engine.state.value.fuelTank.remainingLiters, 0.05f)
    }

    @Test
    fun testEngineCareFrozenOnShutdownNoFalseWarmupPenalty() {
        val settings = FakeSettingsStore(initialTankLiters = 35.0f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        var ts = 1_700_000_000_000L
        // Warm driving at 88°C, 1800 rpm
        for (i in 0 until 20) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 50,
                    coolantTempC = 88,
                    intakeTempC = 30,
                    mafGramsPerSec = 7.5f,
                    mapKpa = 104,
                    baroKpa = 101,
                    throttlePct = 20f,
                    engineLoadPct = 35f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }

        val preShutdownCareTotal = engine.state.value.care.totalScore
        val preShutdownWarmup = engine.state.value.care.warmupScore
        assertEquals(100, preShutdownWarmup)
        assertEquals(88, engine.state.value.coolantTempC)
        assertTrue("Expected high Care score while warm, got $preShutdownCareTotal", preShutdownCareTotal >= 98)

        // Feed 6 engine shutdown snapshots where raw coolant resets to 25°C and rpm drops to 0
        for (i in 0 until 6) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 25,
                    intakeTempC = 25,
                    mafGramsPerSec = 0f,
                    voltage12v = 12.0f,
                    timestampMs = ts
                )
            )
        }

        assertEquals("care.warmupScore must stay 100 on engine shutdown", 100, engine.state.value.care.warmupScore)
        assertEquals("care.totalScore must stay unchanged when engine is off", preShutdownCareTotal, engine.state.value.care.totalScore)
        assertEquals("coolantTempC must preserve last valid 88°C on shutdown", 88, engine.state.value.coolantTempC)
    }

    @Test
    fun testAutoNightThemeViaSolarTwilightHelper() {
        val noonUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.NOVEMBER, 23, 10, 0, 0) // 12:00 EET daytime
        }.timeInMillis
        val nightUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.NOVEMBER, 23, 17, 0, 0) // 19:00 EET night in Nov
        }.timeInMillis

        assertFalse("SolarTwilightHelper.isNightNow at noon must be false", SolarTwilightHelper.isNightNow(noonUtc))
        assertTrue("SolarTwilightHelper.isNightNow at 19:00 Nov must be true", SolarTwilightHelper.isNightNow(nightUtc))

        // AUTO respects night solar time even when SLDA reports carContextDarkMode == false
        assertTrue(SolarTwilightHelper.resolveAutoDarkMode("AUTO", carContextDarkMode = false, epochMs = nightUtc))
        assertFalse(SolarTwilightHelper.resolveAutoDarkMode("AUTO", carContextDarkMode = false, epochMs = noonUtc))
        assertTrue(SolarTwilightHelper.resolveAutoDarkMode("AUTO", carContextDarkMode = true, epochMs = noonUtc))

        // Manual overrides always win
        assertFalse(SolarTwilightHelper.resolveAutoDarkMode("LIGHT", carContextDarkMode = true, epochMs = nightUtc))
        assertTrue(SolarTwilightHelper.resolveAutoDarkMode("DARK", carContextDarkMode = false, epochMs = noonUtc))
    }

    @Test
    fun testSolarSunsetCheckAndOptInHeadlightsAlert() {
        val noonUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.NOVEMBER, 23, 10, 0, 0)
        }.timeInMillis
        val nightUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            set(2026, Calendar.NOVEMBER, 23, 17, 0, 0)
        }.timeInMillis

        assertFalse("Odesa local noon must be daytime", SolarCalculator.isCivilTwilightOrNight(noonUtc))
        assertTrue("Odesa 19:00 EET in Nov must be twilight/night", SolarCalculator.isCivilTwilightOrNight(nightUtc))

        // Default disabled (headlightsReminderEnabled == false) -> never fires even at night
        val settings = FakeSettingsStore(initialHeadlightsReminder = false)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateCarContextDarkMode(false)

        var nightTs = nightUtc
        for (i in 0 until 8) {
            nightTs += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 1800, speedKmh = 50, timestampMs = nightTs))
        }
        assertFalse("Default disabled reminder must NOT fire alert", engine.state.value.headlightsAlert)

        // Enable opt-in toggle -> never fires in daytime, fires > 5s at night with isDarkMode == false
        settings.setHeadlightsReminderEnabled(true)
        var dayTs = noonUtc
        for (i in 0 until 8) {
            dayTs += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 1800, speedKmh = 50, timestampMs = dayTs))
        }
        assertFalse("Opt-in reminder must NOT fire in daytime", engine.state.value.headlightsAlert)

        for (i in 0 until 8) {
            nightTs += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 1800, speedKmh = 50, timestampMs = nightTs))
        }
        assertTrue("Opt-in reminder must fire at night when isDarkMode == false", engine.state.value.headlightsAlert)

        engine.updateCarContextDarkMode(true)
        assertFalse("Alert must clear when car enters dark mode", engine.state.value.headlightsAlert)
    }

    @Test
    fun testUkrainianTripPluralization() {
        assertEquals("0 поїздок", formatTripsCountUk(0))
        assertEquals("1 поїздка", formatTripsCountUk(1))
        assertEquals("2 поїздки", formatTripsCountUk(2))
        assertEquals("3 поїздки", formatTripsCountUk(3))
        assertEquals("4 поїздки", formatTripsCountUk(4))
        assertEquals("5 поїздок", formatTripsCountUk(5))
        assertEquals("11 поїздок", formatTripsCountUk(11))
        assertEquals("21 поїздка", formatTripsCountUk(21))
        assertEquals("23 поїздки", formatTripsCountUk(23))
    }

    @Test
    fun testPeriodAnalyticsKpiAndDeduplication() {
        val now = 1_700_000_000_000L
        val trips = listOf(
            TripRecord(id = 1, startTimeMs = now, endTimeMs = now + 60_000, distanceKm = 2.0f, fuelUsedLiters = 0.2f, fuelCostUah = 11.3f, avgConsumption100Km = 10.0f, hybridSavedLiters = 0.01f, hybridSavedUah = 0.56f, ecoScore = 60, careScore = 98, remainingTankLiters = 30f),
            TripRecord(id = 2, startTimeMs = now, endTimeMs = now + 300_000, distanceKm = 10.0f, fuelUsedLiters = 0.70f, fuelCostUah = 39.55f, avgConsumption100Km = 7.0f, hybridSavedLiters = 0.08f, hybridSavedUah = 4.52f, ecoScore = 84, careScore = 99, remainingTankLiters = 29.3f, csvFileName = "trip1.csv"),
            TripRecord(id = 3, startTimeMs = now + 3_600_000, endTimeMs = now + 4_200_000, distanceKm = 20.0f, fuelUsedLiters = 1.10f, fuelCostUah = 62.15f, avgConsumption100Km = 5.5f, hybridSavedLiters = 0.12f, hybridSavedUah = 6.78f, ecoScore = 92, careScore = 97, remainingTankLiters = 28.2f, csvFileName = "trip2.csv")
        )

        val unique = deduplicateTrips(trips)
        assertEquals(2, unique.size)

        val kpi = computePeriodKpi(unique)
        assertEquals(30.0f, kpi.totalDistanceKm, 0.01f)
        assertEquals(1.80f, kpi.totalFuelLiters, 0.01f)
        assertEquals(6.0f, kpi.weightedAvgL100Km, 0.05f)
        assertEquals(3.39f, kpi.costPerKmUah, 0.02f)
        assertEquals(88, kpi.avgEcoScore)
        assertEquals(98, kpi.avgCareScore)
        assertEquals(4, AnalyticsPeriod.entries.size)
    }

    // ──────── Existing Regression Tests ────────

    @Test
    fun testMultiEcuDtcParsingEliminatesFalseP0043() {
        val rawMultiEcu = "4300\n4300"
        val codes = mutableListOf<String>()
        for (line in rawMultiEcu.split('\n')) {
            val idx = line.indexOf("43")
            if (idx < 0) continue
            val after43 = line.substring(idx + 2).trim()
            if (after43.length < 2) continue
            val count = after43.substring(0, 2).toIntOrNull(16) ?: 0
            if (count == 0) continue
            val dtcHex = after43.substring(2)
            var i = 0
            var found = 0
            while (i + 3 < dtcHex.length && found < count) {
                val b1 = dtcHex.substring(i, i + 2).toIntOrNull(16) ?: break
                val b2 = dtcHex.substring(i + 2, i + 4).toIntOrNull(16) ?: break
                if (b1 != 0 || b2 != 0) {
                    val prefix = when ((b1 shr 6) and 0x03) {
                        0 -> "P"; 1 -> "C"; 2 -> "B"; else -> "U"
                    }
                    val d2 = (b1 shr 4) and 0x03
                    val d3 = b1 and 0x0F
                    val d4 = (b2 shr 4) and 0x0F
                    val d5 = b2 and 0x0F
                    codes.add("$prefix$d2${d3.toString(16).uppercase()}${d4.toString(16).uppercase()}${d5.toString(16).uppercase()}")
                    found++
                }
                i += 4
            }
        }
        assertTrue("Expected 0 DTCs from 4300\\n4300, but got: $codes", codes.isEmpty())
    }

    @Test
    fun testBentoCanvasRendererTapAnywhereDismissesOverlay() {
        val renderer = BentoCanvasRenderer()
        renderer.toggleFuelOverlay()
        assertEquals(BentoCanvasRenderer.ActiveOverlay.GAS_STATION_REFUEL, renderer.activeOverlay)

        var resetConfirmed = false
        var animStartedWithOpen: Boolean? = null

        renderer.handleTap(
            x = 50f,
            y = 50f,
            onResetTripConfirmed = { resetConfirmed = true },
            startAnimation = { open -> animStartedWithOpen = open }
        )
        assertFalse(resetConfirmed)
        assertEquals(false, animStartedWithOpen)

        renderer.onCloseAnimationFinished()
        assertEquals(BentoCanvasRenderer.ActiveOverlay.NONE, renderer.activeOverlay)
    }

    @Test
    fun testNavigationTemplateWithThemeAction() {
        val themeAction = androidx.car.app.model.Action.Builder()
            .setTitle("Авто")
            .setOnClickListener { }
            .build()
        val actionStrip = androidx.car.app.model.ActionStrip.Builder()
            .addAction(themeAction)
            .build()
        val template = androidx.car.app.navigation.model.NavigationTemplate.Builder()
            .setActionStrip(actionStrip)
            .build()
        assertNotNull(template)
    }

    @Test
    fun testObdTelemetryServiceConstants() {
        assertEquals("scross_telemetry_channel", ua.odesa.scrossdash.service.ObdTelemetryService.CHANNEL_ID)
        assertEquals(4801, ua.odesa.scrossdash.service.ObdTelemetryService.NOTIFICATION_ID)
        assertEquals("ua.odesa.scrossdash.action.CAR_BT_CONNECTED", ua.odesa.scrossdash.service.ObdTelemetryService.ACTION_CAR_BT_CONNECTED)
        assertEquals("ua.odesa.scrossdash.action.CAR_BT_DISCONNECTED", ua.odesa.scrossdash.service.ObdTelemetryService.ACTION_CAR_BT_DISCONNECTED)
    }

    @Test
    fun testCarBluetoothReceiverDeviceMatching() {
        val isTarget = { name: String, mac: String ->
            name.contains("Suzuki", ignoreCase = true) ||
                name.contains("AAWireless", ignoreCase = true) ||
                mac.equals("F8:96:FE:49:7C:42", ignoreCase = true)
        }
        assertTrue(isTarget("Suzuki CAR", "F8:96:FE:49:7C:42"))
        assertTrue(isTarget("AAWireless-1234", "AA:BB:CC:DD:EE:FF"))
        assertTrue(isTarget("Custom Name", "f8:96:fe:49:7c:42"))
        assertFalse(isTarget("Galaxy Buds", "11:22:33:44:55:66"))
        assertFalse(isTarget("OBDII", "AA:BB:CC:11:22:33"))
    }

    // ──────── Expenses, Maintenance & Odometer Tests ────────

    @Test
    fun testZeroTouchAutoRefuelDetectionAndDebounce() {
        val settings = FakeSettingsStore(
            initialTankLiters = 30.5f,
            initialCalibrated = true,
            initialOdometerKm = 14_250f,
            initialStationaryFuelPct = 74.5f // Real previous stationary baseline despite drifted 30.5L MAF estimate
        )
        val expenseStore = FakeExpenseStore()
        val emittedEvents = mutableListOf<AutoRefuelEvent>()

        val engine = TelemetryEngine(
            settingsRepo = settings,
            expenseStore = expenseStore,
            onAutoRefuelDetected = { emittedEvents.add(it) },
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // 1. Moving PID 0x2F fluctuations (even 85.1% -> 40.0L vs 30.5L drifted) MUST NOT trigger TANK_ANCHORED_START or auto-refuel
        for (i in 0 until 15) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1600,
                    speedKmh = 38,
                    coolantTempC = 65,
                    mafGramsPerSec = 6.5f,
                    voltage12v = 14.1f,
                    rawFuelLevelPct = 85.1f,
                    timestampMs = ts
                )
            )
        }
        assertEquals(0, settings.anchorCallCount)
        assertNull(expenseStore.pendingRefuel.value)
        assertTrue(expenseStore.expenses.value.isEmpty())
        assertEquals(0, emittedEvents.size)

        // 2. Come to a stop at real fuel level 75.5% (within +1% of 74.5% stationary baseline) -> anchors quietly, NO phantom refuel!
        engine.resetTrip()
        for (i in 0 until 16) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 75,
                    voltage12v = 14.1f,
                    rawFuelLevelPct = 75.5f,
                    timestampMs = ts
                )
            )
        }
        assertNull("Normal +-1% stationary reading must NOT trigger phantom refuel", expenseStore.pendingRefuel.value)
        assertEquals(0, emittedEvents.size)

        // 3. Real refuel: drop baseline to 50.0% cleanly, then fill to 94.9% (+44.9% >= +15%)
        settings.saveLastStationaryFuelPct(50.0f)
        settings.anchorTankToSensor(23.5f)
        engine.resetTrip()

        // Only (MIN_STATIONARY_REFUEL_SAMPLES - 1) fresh stationary samples must NOT emit auto-refuel yet
        for (i in 0 until TelemetryEngine.MIN_STATIONARY_REFUEL_SAMPLES - 1) {
            ts += 5000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 82,
                    voltage12v = 14.1f,
                    rawFuelLevelPct = 94.9f,
                    timestampMs = ts
                )
            )
        }
        assertNull("Must wait for >= ${TelemetryEngine.MIN_STATIONARY_REFUEL_SAMPLES} fresh stationary samples", expenseStore.pendingRefuel.value)
        assertEquals(0, emittedEvents.size)

        // MIN_STATIONARY_REFUEL_SAMPLES-th fresh stationary sample emits PENDING refuel — expenses table must remain untouched until user confirms!
        ts += 5000L
        engine.processSnapshot(
            RawObdSnapshot(
                rpm = 750,
                speedKmh = 0,
                coolantTempC = 82,
                voltage12v = 14.1f,
                rawFuelLevelPct = 94.9f,
                timestampMs = ts
            )
        )
        assertNotNull("Fresh stationary sample threshold with >= +15% jump creates pending refuel", expenseStore.pendingRefuel.value)
        assertEquals(1, emittedEvents.size)
        assertTrue(emittedEvents[0].isFullTank)
        assertTrue(emittedEvents[0].addedLiters > 20f)
        assertEquals("Auto-refuel must NOT silently pollute expenses", 0, expenseStore.expenses.value.size)

        // User confirms pending refuel -> now 1 confirmed expense exists in Витрати
        expenseStore.confirmPendingRefuel()
        assertNull(expenseStore.pendingRefuel.value)
        assertEquals(1, expenseStore.expenses.value.size)
        assertEquals(settings.settings.value.odometerKm, expenseStore.expenses.value[0].odometerKm, 0.05f)
        assertTrue(expenseStore.expenses.value[0].odometerKm >= 14_250f)
        assertTrue(expenseStore.expenses.value[0].isAutoDetected)

        // 4. Jump inside 10-minute debounce must be ignored
        settings.saveLastStationaryFuelPct(50.0f)
        settings.anchorTankToSensor(23.5f)
        engine.resetTrip()
        ts += 60_000L // within 10 min
        for (i in 0 until 16) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 85,
                    voltage12v = 14.1f,
                    rawFuelLevelPct = 94.9f,
                    timestampMs = ts
                )
            )
        }
        assertNull("Jump inside 10-minute debounce must be ignored", expenseStore.pendingRefuel.value)
        assertEquals(1, expenseStore.expenses.value.size)

        // 5. After > 10 minutes, refuel stages a new pending refuel; dismissing discards without saving
        settings.saveLastStationaryFuelPct(50.0f)
        settings.anchorTankToSensor(23.5f)
        engine.resetTrip()
        ts += 700_000L
        for (i in 0 until 16) {
            ts += 2000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 750,
                    speedKmh = 0,
                    coolantTempC = 85,
                    voltage12v = 14.1f,
                    rawFuelLevelPct = 94.9f,
                    timestampMs = ts
                )
            )
        }
        assertNotNull(expenseStore.pendingRefuel.value)
        assertEquals(2, emittedEvents.size)
        expenseStore.dismissPendingRefuel()
        assertNull(expenseStore.pendingRefuel.value)
        assertEquals("Dismissed pending refuel must NOT add to expenses", 1, expenseStore.expenses.value.size)

        // 6. Demo mode must never emit expenses or pending refuel
        settings.setDemoMode(true)
        settings.saveLastStationaryFuelPct(40.0f)
        engine.updateConnectionStatus(connected = true, demo = true, message = "Demo")
        engine.resetTrip()
        ts += 700_000L
        for (i in 0 until 16) {
            ts += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 750, speedKmh = 0, rawFuelLevelPct = 94.9f, timestampMs = ts))
        }
        assertNull(expenseStore.pendingRefuel.value)
        assertEquals(1, expenseStore.expenses.value.size)
    }

    @Test
    fun testOdometerAndMountedTireMileageAccumulation() {
        val settings = FakeSettingsStore(
            initialTankLiters = 35f,
            initialCalibrated = true,
            initialOdometerKm = 10_000f
        )
        val expenseStore = FakeExpenseStore()
        val engine = TelemetryEngine(
            settingsRepo = settings,
            expenseStore = expenseStore,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // 30 snapshots at 2s intervals at 72 km/h -> 60s = 1.2 km
        for (i in 0..30) {
            ts += 2000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 2000,
                    speedKmh = 72,
                    coolantTempC = 88,
                    mafGramsPerSec = 9.0f,
                    throttlePct = 24f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        engine.finalizeAndArchiveTrip(postSummaryNotification = false)

        assertTrue("Odometer should advance ~1.2 km, was ${settings.settings.value.odometerKm}", settings.settings.value.odometerKm > 10_001.1f)
        val mountedAfterReal = expenseStore.consumables.value.first { it.isTireSet && it.isMounted }
        val storedAfterReal = expenseStore.consumables.value.first { it.isTireSet && !it.isMounted }
        assertTrue("Mounted tire should accumulate km", mountedAfterReal.accumulatedKm > 1.1f)
        assertEquals("Stored tire set must stay at 0 km", 0f, storedAfterReal.accumulatedKm, 0.001f)

        // Demo mode must NOT pollute odometer or tire mileage
        val odoBeforeDemo = settings.settings.value.odometerKm
        val tireBeforeDemo = mountedAfterReal.accumulatedKm
        settings.setDemoMode(true)
        engine.updateConnectionStatus(connected = true, demo = true, message = "Demo")
        for (i in 0..20) {
            ts += 2000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 2200,
                    speedKmh = 80,
                    coolantTempC = 88,
                    mafGramsPerSec = 10f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        engine.finalizeAndArchiveTrip(postSummaryNotification = false)

        assertEquals(odoBeforeDemo, settings.settings.value.odometerKm, 0.001f)
        val mountedAfterDemo = expenseStore.consumables.value.first { it.isTireSet && it.isMounted }
        assertEquals(tireBeforeDemo, mountedAfterDemo.accumulatedKm, 0.001f)
    }

    @Test
    fun testConsumableStatusAndTireRemainingLife() {
        val now = 1_700_000_000_000L
        val tireOk = ConsumableItem(
            name = "Зимовий комплект",
            category = ExpenseCategory.TIRES,
            intervalKm = 45_000,
            intervalMonths = 72,
            lastDoneTimeMs = now,
            accumulatedKm = 10_000f,
            isTireSet = true,
            tireSeason = TireSeason.WINTER,
            isMounted = true
        )
        val statusOk = computeConsumableStatus(tireOk, currentOdometerKm = 25_000f, nowMs = now)
        assertEquals(ConsumableUrgency.OK, statusOk.urgency)
        assertEquals(35_000f, statusOk.remainingKm!!, 0.1f)

        val tireSoon = tireOk.copy(accumulatedKm = 41_000f)
        assertEquals(ConsumableUrgency.SOON, computeConsumableStatus(tireSoon, 60_000f, now).urgency)

        val tireOverdue = tireOk.copy(accumulatedKm = 46_000f)
        assertEquals(ConsumableUrgency.OVERDUE, computeConsumableStatus(tireOverdue, 65_000f, now).urgency)

        // Regular consumable: UNCONFIGURED when lastDoneTimeMs == 0L
        val oilUnconf = ConsumableItem(
            name = "Моторна олива",
            category = ExpenseCategory.MAINTENANCE,
            intervalKm = 10_000,
            intervalMonths = 12,
            lastDoneTimeMs = 0L
        )
        assertEquals(ConsumableUrgency.UNCONFIGURED, computeConsumableStatus(oilUnconf, 15_000f, now).urgency)

        // Regular consumable SOON and OVERDUE by km
        val oilDone = oilUnconf.copy(lastDoneKm = 10_000f, lastDoneTimeMs = now)
        assertEquals(ConsumableUrgency.OK, computeConsumableStatus(oilDone, 14_000f, now).urgency)
        assertEquals(ConsumableUrgency.SOON, computeConsumableStatus(oilDone, 19_000f, now).urgency)
        assertEquals(ConsumableUrgency.OVERDUE, computeConsumableStatus(oilDone, 20_500f, now).urgency)

        // Time-based insurance countdown
        val policy = ConsumableItem(
            name = "ОСЦПВ",
            category = ExpenseCategory.INSURANCE,
            intervalKm = null,
            intervalMonths = 12,
            lastDoneTimeMs = now
        )
        val plus345Days = now + 345L * 86_400_000L
        val plus380Days = now + 380L * 86_400_000L
        assertEquals(ConsumableUrgency.SOON, computeConsumableStatus(policy, 10_000f, plus345Days).urgency)
        assertEquals(ConsumableUrgency.OVERDUE, computeConsumableStatus(policy, 10_000f, plus380Days).urgency)
    }

    @Test
    fun testTcoExpenseSummaryFullToFullAndCsvExport() {
        val now = 1_700_000_000_000L
        val dayMs = 86_400_000L
        val expenses = listOf(
            ExpenseRecord(
                id = 1L,
                timestampMs = now - 5L * dayMs,
                category = ExpenseCategory.FUEL,
                title = "АЗС OKKO, Київ",
                amountUah = 2000f,
                odometerKm = 10_500f,
                liters = 35.0f,
                pricePerLiter = 57.14f,
                isFullTank = true,
                note = "Повний \"до відстрілу\""
            ),
            ExpenseRecord(
                id = 2L,
                timestampMs = now - 12L * dayMs,
                category = ExpenseCategory.WASH,
                title = "Мийка + поліровка",
                amountUah = 600f,
                odometerKm = 10_200f
            ),
            ExpenseRecord(
                id = 3L,
                timestampMs = now - 45L * dayMs,
                category = ExpenseCategory.FUEL,
                title = "Попередній повний бак",
                amountUah = 1800f,
                odometerKm = 10_000f,
                liters = 32.0f,
                pricePerLiter = 56.25f,
                isFullTank = true
            )
        )
        val trips = listOf(
            TripRecord(
                id = 1L,
                startTimeMs = now - 10L * dayMs,
                endTimeMs = now - 10L * dayMs + 3600_000L,
                distanceKm = 200f,
                fuelUsedLiters = 14f,
                fuelCostUah = 800f,
                avgConsumption100Km = 7.0f,
                hybridSavedLiters = 1f,
                hybridSavedUah = 56f,
                ecoScore = 80,
                careScore = 95,
                remainingTankLiters = 30f
            ),
            TripRecord(
                id = 2L,
                startTimeMs = now - 40L * dayMs,
                endTimeMs = now - 40L * dayMs + 3600_000L,
                distanceKm = 300f,
                fuelUsedLiters = 21f,
                fuelCostUah = 1200f,
                avgConsumption100Km = 7.0f,
                hybridSavedLiters = 1f,
                hybridSavedUah = 56f,
                ecoScore = 82,
                careScore = 96,
                remainingTankLiters = 28f
            )
        )

        val monthSummary = computeExpenseSummary(expenses, trips, ExpensePeriod.MONTH, now)
        assertEquals(2600f, monthSummary.totalSpendUah, 0.1f)
        assertEquals(2000f, monthSummary.fuelSpendUah, 0.1f)
        assertEquals(200f, monthSummary.totalDistanceKm, 0.1f)
        assertEquals(13.0f, monthSummary.totalCostPerKmUah!!, 0.05f)
        assertEquals(10.0f, monthSummary.fuelCostPerKmUah!!, 0.05f)

        val yearSummary = computeExpenseSummary(expenses, trips, ExpensePeriod.YEAR, now)
        assertEquals(4400f, yearSummary.totalSpendUah, 0.1f)
        assertEquals(500f, yearSummary.totalDistanceKm, 0.1f)

        val fullToFull = computeFullToFullConsumption(expenses)
        assertNotNull(fullToFull)
        assertEquals(7.0f, fullToFull!!, 0.05f) // 35.0 L / 500 km * 100

        assertEquals("1 запис", formatExpensesCountUk(1))
        assertEquals("2 записи", formatExpensesCountUk(2))
        assertEquals("5 записів", formatExpensesCountUk(5))

        val csv = buildExpensesCsv(expenses)
        assertTrue(csv.contains("\"АЗС OKKO, Київ\""))
        assertTrue(csv.contains("\"Повний \"\"до відстрілу\"\"\""))

        val consumablesCsv = buildConsumablesCsv(defaultSCrossConsumables(), 10_500f)
        assertTrue(consumablesCsv.contains("Моторна олива + фільтр (K14D)"))
    }

    // ──────── 2026-11-25 Road-Test Bugfix Verification Tests ────────

    @Test
    fun testAaDisconnectResilienceStartStopLowVoltAndMicroStubDiscard() {
        val settings = FakeSettingsStore(initialTankLiters = 38.0f, initialCalibrated = true)
        val tripStore = FakeTripStore()
        val csvSink = FakeCsvSink()
        val engine = TelemetryEngine(
            settingsRepo = settings,
            tripRepo = tripStore,
            csvLogger = csvSink,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")
        engine.setAndroidAutoProjectionActive(true)

        var ts = 1_700_000_000_000L
        // 1. Micro-stub < 0.20 km (0.14 km) finalized -> must NOT be saved to Archive and CSV must be discarded
        for (i in 0 until 10) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 1600, speedKmh = 50, mafGramsPerSec = 7.0f, voltage12v = 14.1f, timestampMs = ts)
            )
        }
        assertTrue(engine.state.value.tripDistanceKm in 0.10f..0.19f)
        repeat(5) { engine.onEcuSleepTick(3f) }
        assertTrue("Micro-trips < 0.20 km must NEVER enter Archive", tripStore.trips.value.isEmpty())
        assertTrue("Stub CSV must be discarded", csvSink.discardCount >= 1)

        // 2. Real drive (~0.6 km) + Start-Stop at 12.36V + brief AA projection drop while ECU awake
        for (i in 0 until 40) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 54, mafGramsPerSec = 8.0f, voltage12v = 14.1f, timestampMs = ts)
            )
        }
        val distBeforeGlitch = engine.state.value.tripDistanceKm
        assertTrue(distBeforeGlitch >= 0.55f)

        // Brief AA projection end while ECU is awake (e.g. AAWireless / phone switch)
        engine.setAndroidAutoProjectionActive(false)
        assertTrue("ECU must remain marked awake & trip active across AA drop", engine.isObdConnectedAndAwake())
        assertTrue(engine.isTripActiveNow())

        // Start-Stop / cruising at 12.36V with RPM == 0 for 30s -> must NOT trigger cutoff
        for (i in 0 until 30) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 0, speedKmh = 0, coolantTempC = 88, voltage12v = 12.36f, timestampMs = ts)
            )
        }
        assertTrue("Trip must survive 30s Start-Stop at 12.36V", engine.isTripActiveNow())
        assertEquals(distBeforeGlitch, engine.state.value.tripDistanceKm, 0.01f)

        // Resume driving seamlessly + AA reconnects -> same single trip continues
        engine.setAndroidAutoProjectionActive(true)
        for (i in 0 until 20) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 54, mafGramsPerSec = 8.0f, voltage12v = 12.56f, timestampMs = ts)
            )
        }
        assertTrue("Trip distance must continue seamlessly after AA reconnect", engine.state.value.tripDistanceKm > distBeforeGlitch + 0.25f)

        // 3. Real OBD disconnect timeout > 60s when AA is also disconnected finalizes cleanly into 1 row
        engine.setAndroidAutoProjectionActive(false)
        engine.onDisconnect(ts)
        assertFalse("Must NOT finalize immediately on disconnect (< 60s)", engine.checkDisconnectedTimeout(ts + 30_000L))
        assertTrue(engine.isTripActiveNow())
        assertTrue("Must finalize after > 60s OBD+AA disconnect", engine.checkDisconnectedTimeout(ts + 65_000L))
        assertEquals("Entire drive must stay 1 single row in Archive", 1, tripStore.trips.value.size)
        assertFalse(engine.isTripActiveNow())

        // 4. Continuous RPM == 0 for > 180s also finalizes cleanly
        for (i in 0 until 30) {
            ts += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 1800, speedKmh = 54, mafGramsPerSec = 8.0f, timestampMs = ts))
        }
        assertTrue(engine.isTripActiveNow())
        for (i in 0 until 190) {
            ts += 1000L
            engine.processSnapshot(RawObdSnapshot(rpm = 0, speedKmh = 0, coolantTempC = 88, voltage12v = 12.50f, timestampMs = ts))
        }
        assertFalse("Trip must finalize after > 180s continuous RPM == 0", engine.isTripActiveNow())
        assertEquals(2, tripStore.trips.value.size)
    }

    @Test
    fun testEcoCruiseFrozenDuringBrakingAndPenalizedOnlyOnAggressiveSurging() {
        val settings = FakeSettingsStore(initialTankLiters = 35f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )

        var ts = 1_700_000_000_000L
        // Build ecoCruiseScore in calm flow (45 km/h, throttle 22%, rpm 1800)
        for (i in 0 until 45) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 45,
                    throttlePct = 22f,
                    mafGramsPerSec = 7.5f,
                    coolantTempC = 85,
                    timestampMs = ts
                )
            )
        }
        val cruiseBeforeBrake = engine.state.value.eco.speedSteadiness
        assertTrue("Expected ecoCruiseScore > 12 in calm flow, got $cruiseBeforeBrake", cruiseBeforeBrake > 12)

        // Simulate realistic braking to traffic light: throttle 13%, speed dropping 5 km/h per second (accel = -5.0 km/h/s)
        var speed = 45
        for (i in 0 until 6) {
            ts += 1000L
            speed = (speed - 5).coerceAtLeast(10)
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1200,
                    speedKmh = speed,
                    throttlePct = 13f,
                    mafGramsPerSec = 1.5f,
                    coolantTempC = 85,
                    timestampMs = ts
                )
            )
        }
        assertEquals(
            "Normal braking/coasting must NEVER penalize ecoCruiseScore",
            cruiseBeforeBrake,
            engine.state.value.eco.speedSteadiness
        )

        // Aggressive throttle surging (>= 42%) DOES penalize ecoCruiseScore
        for (i in 0 until 6) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 3400,
                    speedKmh = 55,
                    throttlePct = 52f,
                    mafGramsPerSec = 25f,
                    coolantTempC = 85,
                    timestampMs = ts
                )
            )
        }
        assertTrue(
            "Aggressive throttle (>= 42%) should deduct from ecoCruiseScore",
            engine.state.value.eco.speedSteadiness < cruiseBeforeBrake
        )
    }

    @Test
    fun testNavigationIntentRedirectDetection() {
        assertTrue(SCrossSession.isNavigationRedirectIntent(CarContext.ACTION_NAVIGATE, "geo"))
        assertTrue(SCrossSession.isNavigationRedirectIntent(Intent.ACTION_VIEW, "geo"))
        assertTrue(SCrossSession.isNavigationRedirectIntent(Intent.ACTION_VIEW, "google.navigation"))
        assertFalse(SCrossSession.isNavigationRedirectIntent(Intent.ACTION_MAIN, null))
        assertFalse(SCrossSession.isNavigationRedirectIntent(Intent.ACTION_VIEW, "https"))
    }

    @Test
    fun testAutoCockpitExtrasWashAndServiceComputation() {
        val emptyExtras = computeAutoCockpitExtras(emptyList(), emptyList(), currentOdometerKm = 25_000f)
        assertNull(emptyExtras.daysSinceWash)
        assertNull(emptyExtras.nearestServiceKm)
        assertFalse(emptyExtras.isServiceUrgent)

        val nowMs = 1_700_000_000_000L
        val fiveDaysAgoMs = nowMs - 5L * 86_400_000L
        val expenses = listOf(
            ExpenseRecord(
                id = 1L,
                timestampMs = fiveDaysAgoMs,
                category = ExpenseCategory.WASH,
                title = "Мийка",
                amountUah = 350f,
                odometerKm = 24_100f
            )
        )
        val consumables = listOf(
            ConsumableItem(
                id = 1L,
                name = "Олива двигуна + фільтр",
                category = ExpenseCategory.MAINTENANCE,
                intervalKm = 10_000,
                intervalMonths = 12,
                lastDoneKm = 15_000f,
                lastDoneTimeMs = fiveDaysAgoMs
            )
        )
        val extras = computeAutoCockpitExtras(
            expenses = expenses,
            consumables = consumables,
            currentOdometerKm = 24_300f,
            nowMs = nowMs
        )
        assertEquals(5, extras.daysSinceWash)
        assertEquals(700, extras.nearestServiceKm)
        assertTrue(extras.isServiceUrgent)
    }

    @Test
    fun testBentoCanvasRendererFlowPhaseAndHub() {
        val renderer = BentoCanvasRenderer()
        assertFalse(renderer.isPointInCenterHub(400f, 240f))

        val p1 = renderer.advanceFlowPhase(0.5f, HybridMode.TORQUE_ASSIST, 2000)
        assertTrue("flowPhase should stay in [0, 1)", p1 in 0f..0.9999f)
        assertTrue("flowPhase should advance > 0", p1 > 0f)

        // Wrap around past 1.0f cleanly
        repeat(4) {
            renderer.advanceFlowPhase(0.5f, HybridMode.TORQUE_ASSIST, 2000)
        }
        assertTrue("Wrapped flowPhase must remain in [0, 1)", renderer.flowPhase in 0f..0.9999f)
    }

    @Test
    fun testDtcDecoderKnownSuzukiAndFallbackCodes() {
        val boost = DtcDecoder.decode("p0299")
        assertEquals("P0299", boost.code)
        assertEquals(DtcSeverity.WARNING, boost.severity)
        assertTrue(boost.titleUk.contains("турб", ignoreCase = true) || boost.detailsUk.contains("наддув", ignoreCase = true))

        val hybrid48v = DtcDecoder.decode("P0A80")
        assertEquals(DtcSeverity.CRITICAL, hybrid48v.severity)
        assertTrue(hybrid48v.titleUk.contains("48V") || hybrid48v.detailsUk.contains("48V"))

        val unknown = DtcDecoder.decode("P0399")
        assertEquals("P0399", unknown.code)
        assertEquals("Запалювання", unknown.subsystemUk)

        val searchTurbo = DtcDecoder.search("турб")
        assertTrue(searchTurbo.any { it.code == "P0299" })
        assertTrue(searchTurbo.any { it.code == "P0234" })
    }

    @Test
    fun testBackupCsvAndZipRoundTripParsing() {
        val now = 1_700_000_000_000L
        val trips = listOf(
            TripRecord(
                id = 10L,
                startTimeMs = now,
                endTimeMs = now + 900_000L,
                distanceKm = 12.5f,
                fuelUsedLiters = 0.85f,
                fuelCostUah = 48.0f,
                avgConsumption100Km = 6.8f,
                hybridSavedLiters = 0.08f,
                hybridSavedUah = 4.5f,
                ecoScore = 88,
                careScore = 99,
                remainingTankLiters = 38.9f,
                csvFileName = "trip_1.csv"
            )
        )
        val expenses = listOf(
            ExpenseRecord(
                id = 2L,
                timestampMs = now + 60_000L,
                category = ExpenseCategory.FUEL,
                title = "АЗС OKKO",
                amountUah = 1400f,
                odometerKm = 15_250f,
                liters = 24.5f,
                pricePerLiter = 57.14f,
                isFullTank = true,
                isAutoDetected = false,
                note = "АЗС OKKO, 95 Pulls"
            )
        )
        val consumables = listOf(
            ConsumableItem(
                id = 3L,
                name = "Зимовий комплект шин",
                category = ExpenseCategory.TIRES,
                intervalKm = 40_000,
                intervalMonths = 60,
                lastDoneKm = 10_000f,
                lastDoneTimeMs = now,
                accumulatedKm = 3_200f,
                isTireSet = true,
                tireSeason = TireSeason.WINTER,
                isMounted = true,
                purchasePriceUah = 18_000f,
                note = "Bridgestone"
            )
        )

        val baos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("trips.csv"))
            zos.write(buildTripsCsv(trips).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("expenses.csv"))
            zos.write(buildExpensesCsv(expenses).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(java.util.zip.ZipEntry("service_book.csv"))
            zos.write(buildConsumablesCsv(consumables, 15_250f).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        val parsed = BackupRestoreParser.readBackupZip(java.io.ByteArrayInputStream(baos.toByteArray()))
        assertEquals(1, parsed.trips.size)
        assertEquals(12.5f, parsed.trips[0].distanceKm, 0.01f)
        assertEquals("trip_1.csv", parsed.trips[0].csvFileName)

        assertEquals(1, parsed.expenses.size)
        assertEquals("АЗС OKKO, 95 Pulls", parsed.expenses[0].note)
        assertEquals(1400f, parsed.expenses[0].amountUah, 0.01f)
        assertTrue(parsed.expenses[0].isFullTank)

        assertEquals(1, parsed.consumables.size)
        assertEquals(TireSeason.WINTER, parsed.consumables[0].tireSeason)
        assertEquals(3_200f, parsed.consumables[0].accumulatedKm, 0.1f)
    }

    @Test
    fun testCarWashReminderDueComputation() {
        val now = 1_700_000_000_000L
        val nineDaysAgo = now - 9L * 86_400_000L
        val elevenDaysAgo = now - 11L * 86_400_000L

        val recentWash = listOf(
            ExpenseRecord(id = 1L, timestampMs = nineDaysAgo, category = ExpenseCategory.WASH, title = "Мийка", amountUah = 250f)
        )
        val notDue = computeAutoCockpitExtras(recentWash, emptyList(), 15_000f, nowMs = now, washReminderDays = 10)
        assertEquals(9, notDue.daysSinceWash)
        assertFalse(notDue.isWashDue)

        val olderWash = listOf(
            ExpenseRecord(id = 2L, timestampMs = elevenDaysAgo, category = ExpenseCategory.WASH, title = "Мийка", amountUah = 250f)
        )
        val due = computeAutoCockpitExtras(olderWash, emptyList(), 15_000f, nowMs = now, washReminderDays = 10)
        assertEquals(11, due.daysSinceWash)
        assertTrue(due.isWashDue)
    }

    @Test
    fun testIgnitionOffDeadBusNoPhantomSavingsAndFastFinalize() {
        val settings = FakeSettingsStore(initialTankLiters = 38.0f, initialCalibrated = true)
        val tripStore = FakeTripStore()
        var finalizedReasonCount = 0
        var locationSampleCalls = 0
        val engine = TelemetryEngine(
            settingsRepo = settings,
            tripRepo = tripStore,
            onTripFinalized = { finalizedReasonCount++ },
            onCarLocationSampleRequested = { locationSampleCalls++ },
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // 1. Drive 0.4 km so trip is real (>= 0.20 km)
        for (i in 0 until 28) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 54,
                    coolantTempC = 86,
                    mafGramsPerSec = 8.0f,
                    mapKpa = 95,
                    throttlePct = 22f,
                    engineLoadPct = 35f,
                    voltage12v = 14.1f,
                    timestampMs = ts
                )
            )
        }
        assertTrue(engine.isTripActiveNow())
        assertTrue("Expected location sample during trip", locationSampleCalls >= 1)

        // 2. Real traffic-light START_STOP on K14D: mapKpa=76, throttlePct=12f, maf=0.8f -> MUST still accumulate savings
        val savedBeforeStartStop = engine.state.value.hybridSavedLiters
        for (i in 0 until 10) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 86,
                    mafGramsPerSec = 0.8f,
                    mapKpa = 76,
                    throttlePct = 12f,
                    engineLoadPct = 0f,
                    voltage12v = 12.6f,
                    timestampMs = ts
                )
            )
        }
        assertEquals(HybridMode.START_STOP, engine.state.value.hybridMode)
        val savedAfterRealStartStop = engine.state.value.hybridSavedLiters
        assertTrue(
            "Real Start-Stop must still accumulate savings: $savedBeforeStartStop -> $savedAfterRealStartStop",
            savedAfterRealStartStop > savedBeforeStartStop + 0.001f
        )

        // 3. Turn ignition OFF -> Suzuki ECU dead-bus signature (rpm=0, speed=0, maf=0, throttle=0, load=0, mapKpa=25)
        for (i in 0 until 10) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 86,
                    mafGramsPerSec = 0f,
                    mapKpa = 25,
                    throttlePct = 0f,
                    engineLoadPct = 0f,
                    voltage12v = 12.5f,
                    timestampMs = ts
                )
            )
        }
        assertTrue("Trip still pending at 10s (< 12s guard)", engine.isTripActiveNow())
        assertNotEquals(
            "Dead-bus ignition OFF must NOT be classified as START_STOP",
            HybridMode.START_STOP,
            engine.state.value.hybridMode
        )
        assertEquals(
            "Dead-bus must add ZERO phantom hybrid savings",
            savedAfterRealStartStop,
            engine.state.value.hybridSavedLiters,
            0.0001f
        )

        // Cross > 12s ECU_STANDBY_FINALIZE_SEC -> immediate archive & finalization
        for (i in 0 until 4) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 86,
                    mafGramsPerSec = 0f,
                    mapKpa = 25,
                    throttlePct = 0f,
                    engineLoadPct = 0f,
                    voltage12v = 12.5f,
                    timestampMs = ts
                )
            )
        }
        assertFalse("Trip must finalize cleanly after > 12s ignition-off dead-bus", engine.isTripActiveNow())
        assertEquals(1, finalizedReasonCount)
        assertEquals(1, tripStore.trips.value.size)
        assertEquals(
            "Archived trip must NOT contain phantom post-parking ml",
            savedAfterRealStartStop,
            tripStore.trips.value[0].hybridSavedLiters,
            0.0005f
        )
    }

    @Test
    fun testParkingLocationCacheFallback() {
        ua.odesa.scrossdash.service.ParkingLocationHelper.clearCachedLocation()
        val now = 1_700_000_000_000L
        assertNull(ua.odesa.scrossdash.service.ParkingLocationHelper.getCachedCarLocation(nowMs = now))

        ua.odesa.scrossdash.service.ParkingLocationHelper.cacheLocationForTest(46.482526, 30.723309, now - 120_000L)
        val fresh = ua.odesa.scrossdash.service.ParkingLocationHelper.getCachedCarLocation(nowMs = now)
        assertNotNull(fresh)
        assertEquals(46.482526, fresh!!.first, 0.000001)
        assertEquals(30.723309, fresh.second, 0.000001)

        val expired = ua.odesa.scrossdash.service.ParkingLocationHelper.getCachedCarLocation(
            maxAgeMs = 600_000L,
            nowMs = now + 700_000L
        )
        assertNull("Expired cache must return null", expired)
        ua.odesa.scrossdash.service.ParkingLocationHelper.clearCachedLocation()
    }

    @Test
    fun testHomeAssistantPayloadSerialization() {
        val state = DashboardState(
            coolantTempC = 89,
            voltage12v = 12.62f,
            fuelTank = FuelTankInfo(
                remainingLiters = 38.8f,
                remainingPct = 83,
                estimatedRangeKm = 491
            ),
            dtcCodes = listOf("P0299")
        )
        val settingsNull = AppSettings(
            odometerKm = 15250.4f,
            parkingLat = null,
            parkingLng = null
        )
        val extrasEmpty = AutoCockpitExtras()
        val jsonNull = ua.odesa.scrossdash.service.HomeAssistantSyncClient.buildPayloadJson(
            state = state,
            settings = settingsNull,
            extras = extrasEmpty,
            lastTrip = null,
            nowMs = 1_700_000_000_000L
        )
        assertTrue(jsonNull.contains("\"fuel_liters\":38.8"))
        assertTrue(jsonNull.contains("\"range_km\":491"))
        assertTrue(jsonNull.contains("\"voltage_12v\":12.62"))
        assertTrue(jsonNull.contains("\"parking_lat\":null"))
        assertTrue(jsonNull.contains("\"days_since_wash\":null"))
        assertTrue(jsonNull.contains("\"dtc_count\":1"))

        val settingsWithPin = settingsNull.copy(parkingLat = 46.482526, parkingLng = 30.723309)
        val extrasFull = AutoCockpitExtras(
            daysSinceWash = 5,
            isWashDue = false,
            nearestServiceKm = 4200,
            isServiceUrgent = false
        )
        val lastTrip = TripRecord(
            id = 1L,
            startTimeMs = 1_699_999_000_000L,
            endTimeMs = 1_699_999_600_000L,
            distanceKm = 5.5f,
            fuelUsedLiters = 0.43f,
            fuelCostUah = 36f,
            avgConsumption100Km = 7.9f,
            hybridSavedLiters = 0.072f,
            hybridSavedUah = 6.0f,
            ecoScore = 77,
            careScore = 99,
            remainingTankLiters = 38.8f
        )
        val jsonFull = ua.odesa.scrossdash.service.HomeAssistantSyncClient.buildPayloadJson(
            state = state,
            settings = settingsWithPin,
            extras = extrasFull,
            lastTrip = lastTrip,
            nowMs = 1_700_000_000_000L
        )
        assertTrue(jsonFull.contains("\"parking_lat\":46.482526"))
        assertTrue(jsonFull.contains("\"parking_lng\":30.723309"))
        assertTrue(jsonFull.contains("\"last_trip_avg_l100\":7.9"))
        assertTrue(jsonFull.contains("\"last_trip_driving_score\":77"))
        assertTrue(jsonFull.contains("\"days_since_wash\":5"))
        assertTrue(jsonFull.contains("\"nearest_service_km\":4200"))
    }

    @Test
    fun testUaFuelPriceMinfinParsingWithUkrnafta() {
        val sampleChainsHtml = """
            <table>
              <tr><th>Оператор</th><th>А 95+</th><th>А 95</th><th>А 92</th><th>ДП</th><th>Газ</th></tr>
              <tr><td>SOCAR</td><td></td><td>88,90</td><td>85,90</td><td></td><td>101,00</td><td>63,50</td></tr>
              <tr><td>UKRNAFTA</td><td></td><td>82,90</td><td>79,90</td><td>77,90</td><td>95,90</td><td>61,05</td></tr>
              <tr><td>UPG</td><td></td><td>82,90</td><td>80,90</td><td></td><td>95,33</td><td>60,90</td></tr>
              <tr><td>WOG</td><td></td><td>87,90</td><td>84,90</td><td></td><td>99,99</td><td>62,90</td></tr>
              <tr><td>ОККО</td><td></td><td>87,90</td><td>84,90</td><td></td><td>99,90</td><td>62,90</td></tr>
            </table>
        """.trimIndent()

        val parsed = ua.odesa.scrossdash.data.network.UaFuelPriceClient.parseMinfinChainsHtml(sampleChainsHtml)
        assertEquals(84.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.OKKO]!!.a95!!, 0.01f)
        assertEquals(87.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.OKKO]!!.a95Plus!!, 0.01f)
        assertEquals(84.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.WOG]!!.a95!!, 0.01f)
        assertEquals(79.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.UKRNAFTA]!!.a95!!, 0.01f)
        assertEquals(82.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.UKRNAFTA]!!.a95Plus!!, 0.01f)
        assertEquals(80.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.UPG]!!.a95!!, 0.01f)
        assertEquals(85.90f, parsed[ua.odesa.scrossdash.data.network.FuelChain.SOCAR]!!.a95!!, 0.01f)
        assertNotNull(parsed[ua.odesa.scrossdash.data.network.FuelChain.AVG_UA]?.a95)

        val summaryHtml = """
            <table>
              <tr><td>Бензин А-95 преміум</td><td>85,09</td><td>-0.04</td></tr>
              <tr><td>Бензин А-95</td><td>81,49</td><td>-0.08</td></tr>
            </table>
        """.trimIndent()
        val summary = ua.odesa.scrossdash.data.network.UaFuelPriceClient.parseMinfinSummaryHtml(summaryHtml)
        assertNotNull(summary)
        assertEquals(81.49f, summary!!.a95!!, 0.01f)
        assertEquals(85.09f, summary.a95Plus!!, 0.01f)
    }

    @Test
    fun testSupabaseJsonRoundTripAndSessionParsing() {
        val userId = "11111111-2222-3333-4444-555555555555"
        val trips = listOf(
            TripRecord(
                id = 1L,
                startTimeMs = 1_700_000_000_000L,
                endTimeMs = 1_700_000_600_000L,
                distanceKm = 14.2f,
                fuelUsedLiters = 1.04f,
                fuelCostUah = 85.2f,
                avgConsumption100Km = 7.3f,
                hybridSavedLiters = 0.09f,
                hybridSavedUah = 7.4f,
                ecoScore = 85,
                careScore = 99,
                remainingTankLiters = 37.8f,
                csvFileName = "trip_1.csv"
            )
        )
        val tripsJson = ua.odesa.scrossdash.data.network.SupabaseSyncClient.buildTripsJsonArray(trips, userId)
        val parsedTrips = ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseTripsJsonArray(tripsJson)
        assertEquals(1, parsedTrips.size)
        assertEquals(1_700_000_000_000L, parsedTrips[0].startTimeMs)
        assertEquals(14.2f, parsedTrips[0].distanceKm, 0.01f)
        assertEquals("trip_1.csv", parsedTrips[0].csvFileName)

        val expenses = listOf(
            ExpenseRecord(
                id = 2L,
                timestampMs = 1_700_001_000_000L,
                category = ExpenseCategory.FUEL,
                title = "ОККО \"Pulls 95\"",
                amountUah = 1500.5f,
                odometerKm = 15300f,
                liters = 17.5f,
                pricePerLiter = 85.74f,
                isFullTank = true,
                isAutoDetected = true,
                linkedItemId = null,
                note = "Повний бак\nОдеса"
            )
        )
        val expJson = ua.odesa.scrossdash.data.network.SupabaseSyncClient.buildExpensesJsonArray(expenses, userId)
        assertTrue(expJson.contains("\"dedup_key\":"))
        val parsedExp = ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseExpensesJsonArray(expJson)
        assertEquals(1, parsedExp.size)
        assertEquals("ОККО \"Pulls 95\"", parsedExp[0].title)
        assertEquals("Повний бак\nОдеса", parsedExp[0].note)
        assertTrue(parsedExp[0].isFullTank)
        assertEquals(17.5f, parsedExp[0].liters!!, 0.01f)

        val consumables = listOf(
            ConsumableItem(
                id = 3L,
                name = "Зимовий комплект",
                category = ExpenseCategory.TIRES,
                intervalKm = 45_000,
                intervalMonths = 60,
                lastDoneKm = 10_000f,
                lastDoneTimeMs = 1_699_000_000_000L,
                accumulatedKm = 2_450.5f,
                isTireSet = true,
                tireSeason = TireSeason.WINTER,
                isMounted = true,
                purchasePriceUah = 18_500f,
                note = "Bridgestone"
            )
        )
        val consJson = ua.odesa.scrossdash.data.network.SupabaseSyncClient.buildConsumablesJsonArray(consumables, userId)
        val parsedCons = ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseConsumablesJsonArray(consJson)
        assertEquals(1, parsedCons.size)
        assertEquals(TireSeason.WINTER, parsedCons[0].tireSeason)
        assertTrue(parsedCons[0].isMounted)
        assertEquals(2_450.5f, parsedCons[0].accumulatedKm, 0.1f)

        val settingsObj = ua.odesa.scrossdash.data.network.SupabaseSyncClient.buildUserSettingsJsonObject(
            settings = AppSettings(
                odometerKm = 15_320f,
                fuelPriceUah = 79.9f,
                washReminderDays = 10,
                preferredFuelChain = "UKRNAFTA",
                parkingLat = 46.482526,
                parkingLng = 30.723309,
                parkingTimestampMs = 1_700_002_000_000L
            ),
            remainingTankLiters = 37.8f,
            isTankCalibrated = true,
            lastStationaryFuelPct = 80.5f,
            userId = userId
        )
        val parsedSettings = ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseUserSettingsJsonArray("[$settingsObj]")
        assertNotNull(parsedSettings)
        assertEquals("UKRNAFTA", parsedSettings!!.preferredFuelChain)
        assertEquals(46.482526, parsedSettings.parkingLat!!, 0.000001)
        assertTrue(parsedSettings.isTankCalibrated)

        // Session parsing: valid login vs email-confirmation pending
        val authJson = """
            {"access_token":"tok123","refresh_token":"ref456","expires_in":3600,"expires_at":1800000000,"user":{"id":"$userId","email":"roman@example.com"}}
        """.trimIndent()
        val parsedSession = ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseSessionJson(authJson)
        assertNotNull(parsedSession)
        assertEquals(userId, parsedSession!!.userId)
        assertEquals("roman@example.com", parsedSession.email)

        val unconfirmedSignupJson = """{"id":"$userId","email":"roman@example.com","confirmation_sent_at":"2026-11-27T12:00:00Z"}"""
        assertNull(
            "Unconfirmed signup without access_token must return null session",
            ua.odesa.scrossdash.data.network.SupabaseSyncClient.parseSessionJson(unconfirmedSignupJson)
        )
    }

    // ──────── Consolidated Update Verification Tests ────────

    @Test
    fun testWarmUpIdleStartsTripAccumulatesFuelAndCarriesIntoAvg() {
        val settings = FakeSettingsStore(initialTankLiters = 38.0f, initialCalibrated = true)
        val tripStore = FakeTripStore()
        val csvSink = FakeCsvSink()
        val engine = TelemetryEngine(
            settingsRepo = settings,
            tripRepo = tripStore,
            csvLogger = csvSink,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // 1. 120s stationary warm-up at 1200 RPM, MAF = 4.5 g/s
        for (i in 0 until 120) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1200,
                    speedKmh = 0,
                    coolantTempC = 32,
                    mafGramsPerSec = 4.5f,
                    mapKpa = 45,
                    baroKpa = 101,
                    throttlePct = 14f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }

        assertTrue("Engine running at idle (rpm > 400) must start trip immediately", engine.isTripActiveNow())
        assertTrue("TRIP_START must be logged at warm-up idle", csvSink.events.contains("TRIP_START"))
        val warmUpFuel = engine.state.value.tripFuelUsedLiters
        assertTrue("Warm-up fuel must accumulate (> 0.04 L), got $warmUpFuel", warmUpFuel > 0.04f)
        assertTrue(
            "Tank remaining must decrement by warm-up fuel",
            engine.state.value.fuelTank.remainingLiters < 38.0f - 0.04f
        )
        assertEquals(
            "Avg L/100km must stay guarded at 0f while distance < 0.15 km",
            0f,
            engine.state.value.averageConsumption100Km,
            0.001f
        )

        // 2. Drive 0.5 km (36s @ 50 km/h) -> warm-up fuel carries into avg_l_100km
        for (i in 0 until 36) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 50,
                    coolantTempC = 55,
                    mafGramsPerSec = 7.5f,
                    mapKpa = 104,
                    baroKpa = 101,
                    throttlePct = 22f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        assertTrue("Distance must be >= 0.45 km", engine.state.value.tripDistanceKm >= 0.45f)
        assertTrue(
            "Avg L/100km must include warm-up fuel (> 10.0), got ${engine.state.value.averageConsumption100Km}",
            engine.state.value.averageConsumption100Km > 10.0f
        )

        // 3. Stationary-only session (< 0.20 km) finalized via IGNITION_OFF_DEAD_BUS:
        //    must discard from Trip Archive while persisting decremented calibratedTankLiters
        val settings2 = FakeSettingsStore(initialTankLiters = 38.0f, initialCalibrated = true)
        val tripStore2 = FakeTripStore()
        val csvSink2 = FakeCsvSink()
        val engine2 = TelemetryEngine(
            settingsRepo = settings2,
            tripRepo = tripStore2,
            csvLogger = csvSink2,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine2.updateConnectionStatus(connected = true, demo = false, message = "Connected")
        for (i in 0 until 120) {
            ts += 1000L
            engine2.processSnapshot(
                RawObdSnapshot(
                    rpm = 1200,
                    speedKmh = 0,
                    coolantTempC = 30,
                    mafGramsPerSec = 4.5f,
                    mapKpa = 45,
                    baroKpa = 101,
                    throttlePct = 14f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        for (i in 0 until 15) {
            ts += 1000L
            engine2.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 35,
                    mafGramsPerSec = 0f,
                    mapKpa = 25,
                    throttlePct = 0f,
                    engineLoadPct = 0f,
                    voltage12v = 12.5f,
                    timestampMs = ts
                )
            )
        }
        assertFalse(engine2.isTripActiveNow())
        assertTrue("Stationary-only warm-up (< 0.20 km) must NOT enter Trip Archive", tripStore2.trips.value.isEmpty())
        assertTrue("Stub CSV must be discarded", csvSink2.discardCount >= 1)
        assertTrue(
            "Decremented calibratedTankLiters must still be persisted (< 37.96 L), was ${settings2.calibratedTankLiters.value}",
            settings2.calibratedTankLiters.value < 37.96f
        )
    }

    @Test
    fun testColdGentleCrawlingKeepsWarmupCare100AndHighRpmPenalizes() {
        val settings = FakeSettingsStore(initialTankLiters = 35f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // 30s cold idle / gentle low-RPM crawling: coolant 35C, 950 RPM, boost 0.0 bar, throttle 15%
        for (i in 0 until 30) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 950,
                    speedKmh = 5,
                    coolantTempC = 35,
                    mafGramsPerSec = 3.5f,
                    mapKpa = 101,
                    baroKpa = 101,
                    throttlePct = 15f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        assertEquals(
            "Cold gentle crawling (<= 2200 RPM, <= 0.20 bar, <= 35% throttle) must keep warmupScore at 100",
            100,
            engine.state.value.care.warmupScore
        )

        // Push cold engine at 2600 RPM -> must penalize careWarmupScore
        for (i in 0 until 10) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 2600,
                    speedKmh = 35,
                    coolantTempC = 35,
                    mafGramsPerSec = 14f,
                    mapKpa = 115,
                    baroKpa = 101,
                    throttlePct = 30f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        assertTrue(
            "High RPM (2600) on cold engine (< 65C) must penalize warmupScore (< 95), got ${engine.state.value.care.warmupScore}",
            engine.state.value.care.warmupScore < 95
        )
    }

    @Test
    fun testSlopeParkingLowPid2FDoesNotOverwriteCalibratedTankDownward() {
        // Case A: Existing stationary baseline (81.7% ~ 38.4 L) and low sloped PID 0x2F (61.2% ~ 28.76 L)
        val settingsWithBaseline = FakeSettingsStore(
            initialTankLiters = 38.4f,
            initialCalibrated = true,
            initialStationaryFuelPct = 81.7f
        )
        val engineA = TelemetryEngine(
            settingsRepo = settingsWithBaseline,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engineA.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        for (i in 0 until 18) {
            ts += 1000L
            engineA.processSnapshot(
                RawObdSnapshot(
                    rpm = 800,
                    speedKmh = 0,
                    coolantTempC = 45,
                    mafGramsPerSec = 0f,
                    rawFuelLevelPct = 61.2f,
                    timestampMs = ts
                )
            )
        }
        assertEquals("Slope parking must NOT trigger downward re-anchor (with baseline)", 0, settingsWithBaseline.anchorCallCount)
        assertEquals(38.4f, settingsWithBaseline.calibratedTankLiters.value, 0.05f)
        assertEquals(38.4f, engineA.state.value.fuelTank.remainingLiters, 0.05f)

        // Case B: Calibrated tank with empty stationary baseline (0f) and low sloped PID 0x2F (61.2%)
        val settingsNoBaseline = FakeSettingsStore(
            initialTankLiters = 38.4f,
            initialCalibrated = true,
            initialStationaryFuelPct = 0f
        )
        val engineB = TelemetryEngine(
            settingsRepo = settingsNoBaseline,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engineB.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        for (i in 0 until 18) {
            ts += 1000L
            engineB.processSnapshot(
                RawObdSnapshot(
                    rpm = 800,
                    speedKmh = 0,
                    coolantTempC = 45,
                    mafGramsPerSec = 0f,
                    rawFuelLevelPct = 61.2f,
                    timestampMs = ts
                )
            )
        }
        assertEquals("Slope parking must NOT trigger downward re-anchor (empty baseline)", 0, settingsNoBaseline.anchorCallCount)
        assertEquals(38.4f, settingsNoBaseline.calibratedTankLiters.value, 0.05f)
        assertEquals(38.4f, engineB.state.value.fuelTank.remainingLiters, 0.05f)
    }

    @Test
    fun testAutoUnpairCooldownPreventsDuplicatesWithin30s() {
        ua.odesa.scrossdash.receiver.CarBluetoothReceiver.resetUnpairCooldownForTest()
        val t0 = 1_700_000_000_000L

        assertTrue("First unpair attempt must acquire slot", ua.odesa.scrossdash.receiver.CarBluetoothReceiver.tryAcquireUnpairSlot(t0))
        assertFalse("Attempt at +1s must be blocked by 30s cooldown", ua.odesa.scrossdash.receiver.CarBluetoothReceiver.tryAcquireUnpairSlot(t0 + 1_000L))
        assertFalse("Attempt at +29.999s must be blocked by 30s cooldown", ua.odesa.scrossdash.receiver.CarBluetoothReceiver.tryAcquireUnpairSlot(t0 + 29_999L))
        assertTrue("Attempt at +30s must be allowed again", ua.odesa.scrossdash.receiver.CarBluetoothReceiver.tryAcquireUnpairSlot(t0 + 30_000L))

        assertTrue(ua.odesa.scrossdash.receiver.CarBluetoothReceiver.isSuzukiHeadUnit("Suzuki CAR", "00:11:22:33:44:55"))
        assertTrue(ua.odesa.scrossdash.receiver.CarBluetoothReceiver.isSuzukiHeadUnit("Other", "f8:96:fe:49:7c:42"))
        assertFalse(ua.odesa.scrossdash.receiver.CarBluetoothReceiver.isSuzukiHeadUnit("AAWireless-1234", "AA:BB:CC:DD:EE:FF"))

        ua.odesa.scrossdash.receiver.CarBluetoothReceiver.resetUnpairCooldownForTest()
    }

    // ──────── Stabilization Sprint Unit Tests ────────

    @Test
    fun testFreshOnlyPid2FBufferingIgnoresNullFastTicks() {
        val settings = FakeSettingsStore(initialTankLiters = 32.0f, initialCalibrated = false)
        val expenseStore = FakeExpenseStore()
        val emittedRefuels = mutableListOf<AutoRefuelEvent>()
        val engine = TelemetryEngine(
            settingsRepo = settings,
            expenseStore = expenseStore,
            onAutoRefuelDetected = { emittedRefuels.add(it) },
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L

        // Feed 3 fresh PID 0x2F readings interleaved with 20 fast null ticks (below MIN_STATIONARY_ANCHOR_SAMPLES = 4)
        for (freshIdx in 0 until TelemetryEngine.MIN_STATIONARY_ANCHOR_SAMPLES - 1) {
            ts += 250L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 80, rawFuelLevelPct = 50.0f, timestampMs = ts)
            )
            repeat(7) {
                ts += 250L
                engine.processSnapshot(
                    RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 80, rawFuelLevelPct = null, timestampMs = ts)
                )
            }
        }
        assertFalse("Null fast ticks must NOT inflate stationary fuel buffer", settings.isTankCalibrated.value)
        assertEquals(0, settings.anchorCallCount)

        // 4th fresh PID 0x2F reading triggers initial anchoring cleanly
        ts += 250L
        engine.processSnapshot(
            RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 80, rawFuelLevelPct = 50.0f, timestampMs = ts)
        )
        assertTrue("4th fresh 5s PID 0x2F reading must anchor tank", settings.isTankCalibrated.value)
        assertEquals(23.5f, engine.state.value.fuelTank.remainingLiters, 0.1f)
        assertEquals(1, settings.anchorCallCount)

        // Reset stationary buffer via brief motion, then refuel to 94.9%:
        // 4 fresh readings + 24 null fast ticks must NOT trigger refuel (requires MIN_STATIONARY_REFUEL_SAMPLES = 5)
        ts += 1000L
        engine.processSnapshot(
            RawObdSnapshot(rpm = 1600, speedKmh = 15, coolantTempC = 82, rawFuelLevelPct = null, timestampMs = ts)
        )
        for (freshIdx in 0 until TelemetryEngine.MIN_STATIONARY_REFUEL_SAMPLES - 1) {
            ts += 250L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 82, rawFuelLevelPct = 94.9f, timestampMs = ts)
            )
            repeat(6) {
                ts += 250L
                engine.processSnapshot(
                    RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 82, rawFuelLevelPct = null, timestampMs = ts)
                )
            }
        }
        assertTrue("Refuel must NOT trigger before 5 fresh readings even with many null fast ticks", emittedRefuels.isEmpty())

        // 5th fresh reading completes median window and detects refuel
        ts += 250L
        engine.processSnapshot(
            RawObdSnapshot(rpm = 750, speedKmh = 0, coolantTempC = 82, rawFuelLevelPct = 94.9f, timestampMs = ts)
        )
        assertEquals(1, emittedRefuels.size)
        assertEquals(47.0f, engine.state.value.fuelTank.remainingLiters, 0.05f)
    }

    @Test
    fun testEcoBarNormalizationDynamicTankLabelAndFlowAnimationGuard() {
        // Eco sub-scores are on a 0..100 scale (never divide by 30/40/30)
        assertEquals(0.0f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(0), 0.0001f)
        assertEquals(0.30f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(30), 0.0001f)
        assertEquals(0.40f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(40), 0.0001f)
        assertEquals(0.75f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(75), 0.0001f)
        assertEquals(1.0f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(100), 0.0001f)
        assertEquals(1.0f, BentoCanvasRenderer.normalizeEcoSubScoreFraction(120), 0.0001f)

        // Dynamic tank capacity formatting
        assertEquals("47 Л", BentoCanvasRenderer.formatTankCapacityLabel(47.0f))
        assertEquals("52.5 Л", BentoCanvasRenderer.formatTankCapacityLabel(52.5f))

        // AA 25fps animation loop guard pauses when disconnected, STANDBY, or parked
        assertFalse(
            ua.odesa.scrossdash.auto.SCrossDashboardScreen.shouldRunFlowAnimation(
                DashboardState(isConnected = false, speedKmh = 50)
            )
        )
        assertFalse(
            ua.odesa.scrossdash.auto.SCrossDashboardScreen.shouldRunFlowAnimation(
                DashboardState(isConnected = true, speedKmh = 0, statusMessage = "Підключено")
            )
        )
        assertFalse(
            ua.odesa.scrossdash.auto.SCrossDashboardScreen.shouldRunFlowAnimation(
                DashboardState(isConnected = true, speedKmh = 20, statusMessage = "Запалювання вимкнено (STANDBY)")
            )
        )
        assertTrue(
            ua.odesa.scrossdash.auto.SCrossDashboardScreen.shouldRunFlowAnimation(
                DashboardState(isConnected = true, speedKmh = 45, statusMessage = "Підключено до Suzuki S-Cross (CAN 500k)")
            )
        )

        // Fast PID NO DATA / timeout parser guards return null instead of 0
        assertNull(ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseSingleByteOrNull("NO DATA", "0D"))
        assertNull(ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseSingleByteOrNull("", "0B"))
        assertNull(ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseMafOrNull("NO DATA"))
        assertNull(ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseRpmOrNull("STOPPED"))
        assertEquals(1726, ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseRpmOrNull("410C1AF8"))
        assertEquals(50, ua.odesa.scrossdash.obd.Elm327BluetoothManager.parseSingleByteOrNull("410D32", "0D"))
    }

    @Test
    fun testCarePenaltyRatchetingPersistsAcross20Seconds() {
        val settings = FakeSettingsStore(initialTankLiters = 35f, initialCalibrated = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L

        // 1. Cold-engine hard revving (3000 RPM @ 35°C) for 8s -> sharp warmup penalty
        for (i in 0 until 8) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 3000,
                    speedKmh = 40,
                    coolantTempC = 35,
                    mafGramsPerSec = 18f,
                    mapKpa = 155,
                    baroKpa = 101,
                    throttlePct = 60f,
                    engineLoadPct = 70f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        val warmupAfterAbuse = engine.state.value.care.warmupScore
        assertTrue("Expected sharp cold-rev penalty (< 60), got $warmupAfterAbuse", warmupAfterAbuse < 60)

        // Drive gently for 20s at 250ms ticks (80 ticks) -> ratcheting recovery must NOT erase penalty!
        for (i in 0 until 80) {
            ts += 250L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1600,
                    speedKmh = 45,
                    coolantTempC = 75,
                    mafGramsPerSec = 6.5f,
                    mapKpa = 102,
                    baroKpa = 101,
                    throttlePct = 18f,
                    engineLoadPct = 30f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        val warmupAfter20s = engine.state.value.care.warmupScore
        assertTrue(
            "Cold-engine penalty must persist after 20s gentle driving (< 80), got $warmupAfter20s",
            warmupAfter20s < 80
        )

        // 2. Warm LSPI event (1600 RPM, load 85%, boost 0.74 bar) for 6s -> sharp LSPI penalty
        for (i in 0 until 6) {
            ts += 1000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1600,
                    speedKmh = 45,
                    coolantTempC = 86,
                    mafGramsPerSec = 20f,
                    mapKpa = 175,
                    baroKpa = 101,
                    throttlePct = 65f,
                    engineLoadPct = 85f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        val lspiAfterEvent = engine.state.value.care.lspiScore
        assertTrue("Expected sharp LSPI penalty (< 55), got $lspiAfterEvent", lspiAfterEvent < 55)

        // Drive gently for 20s at 250ms ticks -> LSPI penalty must persist!
        for (i in 0 until 80) {
            ts += 250L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1800,
                    speedKmh = 55,
                    coolantTempC = 86,
                    mafGramsPerSec = 7.0f,
                    mapKpa = 105,
                    baroKpa = 101,
                    throttlePct = 20f,
                    engineLoadPct = 35f,
                    voltage12v = 14.2f,
                    timestampMs = ts
                )
            )
        }
        val lspiAfter20s = engine.state.value.care.lspiScore
        assertTrue(
            "LSPI penalty must persist after 20s gentle driving (< 80), got $lspiAfter20s",
            lspiAfter20s < 80
        )
    }

    @Test
    fun testSingleHaPushGuardPreventsDuplicatePushes() {
        val pushCount = java.util.concurrent.atomic.AtomicInteger(0)
        val guard = SingleHaPushGuard { pushCount.incrementAndGet() }

        // Sequential calls (e.g. CACHED_DRIVE -> ACTIVE_FIX -> 1.5s timeout)
        assertTrue("First push must succeed", guard.tryPush())
        assertFalse("Second push (ACTIVE_FIX) must be blocked", guard.tryPush())
        assertFalse("Third push (1.5s timeout) must be blocked", guard.tryPush())
        assertEquals(1, pushCount.get())

        // Concurrent race across 16 threads
        val concurrentCount = java.util.concurrent.atomic.AtomicInteger(0)
        val concurrentGuard = SingleHaPushGuard { concurrentCount.incrementAndGet() }
        val startLatch = java.util.concurrent.CountDownLatch(1)
        val doneLatch = java.util.concurrent.CountDownLatch(16)
        val threads = (0 until 16).map {
            Thread {
                startLatch.await()
                concurrentGuard.tryPush()
                doneLatch.countDown()
            }.also { it.start() }
        }
        startLatch.countDown()
        doneLatch.await()
        threads.forEach { it.join() }

        assertEquals("Concurrent race must still emit strictly 1 HA webhook push", 1, concurrentCount.get())
    }

    @Test
    fun testCsvLogEventWithoutActiveTripWritesToSystemEventsLogAndCreatesZeroCsvFiles() {
        val tempDir = java.nio.file.Files.createTempDirectory("scross_csv_test_").toFile()
        try {
            val logger = ua.odesa.scrossdash.data.log.TelemetryCsvLogger(
                logDir = tempDir,
                ioDispatcher = Dispatchers.Unconfined
            )

            // Post-trip / idle system events with NO active trip session
            logger.logEvent("PARKING_PIN_SAVED:ACTIVE_FIX")
            logger.logEvent("HA_SYNC_OK")
            logger.logEvent("SUPABASE_BACKUP_OK:12t/8e")
            logger.logEvent("FUEL_PRICE_SYNC:OKKO_A95=56.5")

            val csvFilesBeforeTrip = tempDir.listFiles { _, name -> name.endsWith(".csv") } ?: emptyArray()
            assertEquals("logEvent() without active trip must create ZERO csv files", 0, csvFilesBeforeTrip.size)

            val sysLog = logger.getSystemEventsLogFile()
            assertTrue("system_events.log must be created for non-trip events", sysLog.exists())
            val sysText = sysLog.readText()
            assertTrue(sysText.contains("PARKING_PIN_SAVED:ACTIVE_FIX"))
            assertTrue(sysText.contains("HA_SYNC_OK"))
            assertTrue(sysText.contains("SUPABASE_BACKUP_OK:12t/8e"))
            assertTrue(sysText.contains("FUEL_PRICE_SYNC:OKKO_A95=56.5"))

            // Start a real trip -> creates exactly 1 CSV, then close -> post-trip events go to system_events.log
            val tripCsv = logger.startSession()
            assertNotNull(tripCsv)
            logger.logEvent("TRIP_START")
            logger.logEvent("TRIP_SAVED:dist=3.20km;reason=ECU_STANDBY")
            logger.closeSession()

            logger.logEvent("HA_SYNC_OK")
            logger.logEvent("SUPABASE_BACKUP_OK:13t/8e")

            val csvFilesAfterTrip = tempDir.listFiles { _, name -> name.endsWith(".csv") } ?: emptyArray()
            assertEquals("Must still have strictly 1 trip CSV file after post-trip callbacks", 1, csvFilesAfterTrip.size)
            assertEquals(tripCsv, csvFilesAfterTrip.first().name)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testRepeatedEcuWakeWithZeroRpmCannotDelayTripFinalizationPast180sCap() {
        val settings = FakeSettingsStore(initialTankLiters = 30f, initialCalibrated = true)
        val tripStore = FakeTripStore()
        val csvSink = FakeCsvSink()
        val finalizedNotifications = mutableListOf<TripRecord>()

        val engine = TelemetryEngine(
            settingsRepo = settings,
            tripRepo = tripStore,
            csvLogger = csvSink,
            onTripFinalized = { finalizedNotifications.add(it) },
            solarDarknessProvider = { false },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")

        var ts = 1_700_000_000_000L
        // Drive ~0.6 km so trip is active and archivable
        for (i in 0 until 40) {
            ts += 1_000L
            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 1900,
                    speedKmh = 54,
                    coolantTempC = 86,
                    mafGramsPerSec = 9.0f,
                    mapKpa = 105,
                    baroKpa = 101,
                    throttlePct = 22f,
                    voltage12v = 14.1f,
                    timestampMs = ts
                )
            )
        }
        assertTrue("Trip must be active after driving", engine.isTripActiveNow())

        // Engine stops (parked), CAN bus repeatedly sends sleep ticks + ECU_WAKE pings every 9s with rpm == 0
        for (cycle in 0 until 25) {
            // 9s of sleep (below 12s ECU_STANDBY_FINALIZE_SEC)
            ts += 9_000L
            engine.onEcuSleepTick(9f, nowMs = ts)
            if (!engine.isTripActiveNow()) break

            // ECU wakes up with rpm == 0 (e.g. body control module ping)
            ts += 1_000L
            engine.onEcuWake(nowMs = ts)
            if (!engine.isTripActiveNow()) break

            engine.processSnapshot(
                RawObdSnapshot(
                    rpm = 0,
                    speedKmh = 0,
                    coolantTempC = 86,
                    mafGramsPerSec = 0f,
                    mapKpa = 72,
                    throttlePct = 12f,
                    voltage12v = 12.5f,
                    timestampMs = ts
                )
            )
            if (!engine.isTripActiveNow()) break
        }

        assertFalse("Repeated ECU_WAKE with rpm==0 must finalize trip at or before 180s hard cap", engine.isTripActiveNow())
        assertEquals("Trip must be finalized exactly once", 1, finalizedNotifications.size)
        assertEquals("Trip must be saved in TripStore", 1, tripStore.trips.value.size)
    }

    @Test
    fun testExpLerpConvergesSmoothlyWithoutNaNOrOvershoot() {
        var value = 0f
        val target = 2400f
        val dt = 1f / 60f
        val speed = 9f

        var prev = value
        for (frame in 0 until 120) {
            value = BentoCanvasRenderer.expLerp(value, target, dt, speed)
            assertFalse("expLerp must never produce NaN", value.isNaN())
            assertFalse("expLerp must never produce Infinity", value.isInfinite())
            assertTrue("expLerp must converge monotonically upward", value >= prev)
            assertTrue("expLerp must never overshoot target", value <= target)
            prev = value
        }
        assertEquals("expLerp must converge to target within 2s at 60 FPS", target, value, 0.5f)

        // NaN / Infinity guard
        assertEquals(100f, BentoCanvasRenderer.expLerp(Float.NaN, 100f, dt, speed), 0.001f)
        assertEquals(50f, BentoCanvasRenderer.expLerp(50f, Float.NaN, dt, speed), 0.001f)
        assertEquals(0f, BentoCanvasRenderer.expLerp(Float.NaN, Float.POSITIVE_INFINITY, dt, speed), 0.001f)
    }

    @Test
    fun testHeadlightsAlertSuppressionAndAutoDismissInEngine() {
        val settings = FakeSettingsStore(initialTankLiters = 30f, initialCalibrated = true, initialHeadlightsReminder = true)
        val engine = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { true },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine.updateConnectionStatus(connected = true, demo = false, message = "Connected")
        engine.updateCarContextDarkMode(false)

        var ts = 1_700_000_000_000L
        // Drive 7s in darkness with isCarContextDarkMode == false -> triggers alert
        for (i in 0 until 7) {
            ts += 1_000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 45, coolantTempC = 85, timestampMs = ts)
            )
        }
        assertTrue("Headlights alert must activate after > 5s driving in darkness", engine.state.value.headlightsAlertActive)
        assertTrue("Reason must be populated", engine.state.value.headlightsAlertReason.isNotBlank())

        // Dismiss -> immediately clears and suppresses for rest of trip
        engine.dismissHeadlightsAlert(nowMs = ts)
        assertFalse("Dismissing must clear headlightsAlertActive", engine.state.value.headlightsAlertActive)
        assertTrue("Dismissing must set suppression flag", engine.isHeadlightsAlertSuppressed(nowMs = ts + 10_000L))

        // Continue driving 10s -> must NOT re-trigger during this trip
        for (i in 0 until 10) {
            ts += 1_000L
            engine.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 45, coolantTempC = 85, timestampMs = ts)
            )
        }
        assertFalse("Alert must stay suppressed for the rest of the trip", engine.state.value.headlightsAlertActive)

        // New engine instance to verify 25s auto-dismiss
        val engine2 = TelemetryEngine(
            settingsRepo = settings,
            solarDarknessProvider = { true },
            persistenceDispatcher = Dispatchers.Unconfined
        )
        engine2.updateConnectionStatus(connected = true, demo = false, message = "Connected")
        engine2.updateCarContextDarkMode(false)
        var ts2 = 1_700_010_000_000L
        for (i in 0 until 7) {
            ts2 += 1_000L
            engine2.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 45, coolantTempC = 85, timestampMs = ts2)
            )
        }
        assertTrue("Alert must be active before 25s timeout", engine2.state.value.headlightsAlertActive)

        // Advance 26s -> must auto-dismiss
        for (i in 0 until 26) {
            ts2 += 1_000L
            engine2.processSnapshot(
                RawObdSnapshot(rpm = 1800, speedKmh = 45, coolantTempC = 85, timestampMs = ts2)
            )
        }
        assertFalse("Alert must auto-dismiss after 25s", engine2.state.value.headlightsAlertActive)
    }
}
