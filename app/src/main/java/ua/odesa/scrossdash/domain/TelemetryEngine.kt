package ua.odesa.scrossdash.domain

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ua.odesa.scrossdash.data.SettingsStore
import ua.odesa.scrossdash.data.db.AutoRefuelEvent
import ua.odesa.scrossdash.data.db.ExpenseStore
import ua.odesa.scrossdash.data.db.TripRecord
import ua.odesa.scrossdash.data.db.TripStore
import ua.odesa.scrossdash.data.log.CsvLogSink
import ua.odesa.scrossdash.model.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class TelemetryEngine(
    private val settingsRepo: SettingsStore,
    private val tripRepo: TripStore? = null,
    private val csvLogger: CsvLogSink? = null,
    private val onTripFinalized: ((TripRecord) -> Unit)? = null,
    private val expenseStore: ExpenseStore? = null,
    private val onAutoRefuelDetected: ((AutoRefuelEvent) -> Unit)? = null,
    private val onCarLocationSampleRequested: (() -> Unit)? = null,
    private val onHeadlightsAlertChanged: ((active: Boolean, reason: String) -> Unit)? = null,
    private val solarDarknessProvider: (Long) -> Boolean = { SolarTwilightHelper.isNightNow(it) },
    persistenceDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    companion object {
        // S-Cross OEM float sensor caps near ~94.9% even when filled completely to click-off
        const val FULL_TANK_SENSOR_CEILING_PCT = 93.0f
        // Real 5-second PID 0x2F samples only (~20-25s at standstill)
        const val MIN_STATIONARY_ANCHOR_SAMPLES = 4
        const val MIN_STATIONARY_REFUEL_SAMPLES = 5
        const val REFUEL_SENSOR_JUMP_PCT = 15.0f
        const val MIN_AVG_CONSUMPTION_DISTANCE_KM = 0.15f
        const val MIN_ARCHIVE_TRIP_DISTANCE_KM = 0.20f
        const val ECU_STANDBY_FINALIZE_SEC = 12.0f
        const val RPM_ZERO_FINALIZE_SEC = 180.0f
        const val ENGINE_STOPPED_HARD_CAP_MS = 180_000L
        const val OBD_DISCONNECT_TIMEOUT_MS = 60_000L
        const val HEADLIGHTS_ALERT_COOLDOWN_MS = 30L * 60L * 1000L
        const val HEADLIGHTS_AUTO_DISMISS_MS = 25_000L
        const val DEFAULT_HEADLIGHTS_REASON = "Сутінки • Слабке освітлення"

        fun computeEffectiveSensorLiters(medianPct: Float, tankCapacity: Float = 47.0f): Float {
            return if (medianPct >= FULL_TANK_SENSOR_CEILING_PCT) {
                tankCapacity
            } else {
                ((medianPct / 100f) * tankCapacity).coerceIn(0f, tankCapacity)
            }
        }
    }

    private val stateLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + persistenceDispatcher)
    private val dbMutex = Mutex()

    private var inMemoryRemainingLiters: Float = settingsRepo.calibratedTankLiters.value

    // Strict stationary-only buffer for PID 0x2F fuel level sensor
    private val stationaryFuelSamples = ArrayDeque<Float>(20)
    private var stationaryMedianPct: Float? = null
    private var lastDisplayedFuelPct: Float? = null
    private var tripStartTankAnchorChecked: Boolean = false

    private val _state = MutableStateFlow(
        DashboardState(
            eco = EcoScoreDetails(0, 0, 0, 0, "Початок поїздки — плавний старт, рух у потоці та накат додають бали."),
            care = CareScoreDetails(100, 100, "Прогрів у нормі", 100, "Безпечне навантаження на низьких обертах", 0, "Турбіна охолоджена, можна глушити одразу", 100, "Температура та заряд 12В в нормі"),
            fuelTank = buildFuelTankInfo(
                remainingLiters = inMemoryRemainingLiters,
                avg100Km = 7.0f
            )
        )
    )
    val state: StateFlow<DashboardState> = _state.asStateFlow()

    private var lastSnapshot: RawObdSnapshot? = null

    // Strict per-trip lifecycle state
    private var isTripActive: Boolean = false
    private var activeTripId: Long? = null
    private var activeTripStartTimeMs: Long = 0L
    private var activeCsvFileName: String? = null
    private var tripDistanceKm = 0f
    private var tripFuelBurnedLiters = 0f
    private var hybridSavedLiters = 0f

    // Auto-save, Tank stabilization, Odometer & Ignition-off detection
    private var lastAutoSaveTimeMs = 0L
    private var persistedFuelCounterLiters = 0f
    private var pendingOdometerDeltaKm = 0f
    private var lastAutoRefuelEmitMs = Long.MIN_VALUE
    private var stationarySec = 0f
    private var ecuSleepSec = 0f
    private var zeroRpmSec = 0f
    private var deadBusShutdownSec = 0f
    private var lastCarLocationSampleMs = 0L
    private var wasMovingLastTick = false
    private var isAaProjectionActive = false
    private var isEcuAwake = false
    private var obdDisconnectedSinceMs = 0L
    private var lastRunningEngineTimestampMs = 0L

    // Rolling score accumulators (Eco starts at 0f Toyota-style, Care starts at 100f protection index)
    private var ecoAccelScore = 0f
    private var ecoBrakeScore = 0f
    private var ecoCruiseScore = 0f

    private var careWarmupScore = 100f
    private var careLspiScore = 100f
    private var lastThermalScore = 100
    private var turboThermalEnergy = 0f // 0..100 heat buffer requiring cool-down

    // Retained valid coolant temperature across shutdown so ECU sleep/rpm=0 never resets coolant to 25°C
    private var lastValidCoolantTempC: Int = 25
    private var hasValidCoolantTemp: Boolean = false

    private val fuelHistoryBuffer = ArrayDeque<Float>(60)

    // Auto-Headlights opt-in check (solar twilight/night + carContext.isDarkMode)
    private var isCarContextDarkMode = false
    private var drivingInDarknessSec = 0f
    private var headlightsSuppressedForTrip = false
    private var headlightsDismissedAtMs = Long.MIN_VALUE
    private var headlightsAlertShownAtMs = 0L

    fun updateConnectionStatus(connected: Boolean, demo: Boolean, message: String) {
        synchronized(stateLock) {
            _state.value = _state.value.copy(
                isConnected = connected,
                isDemoMode = demo,
                statusMessage = message
            )
        }
    }

    fun updateDtcCodes(codes: List<String>) {
        synchronized(stateLock) {
            _state.value = _state.value.copy(dtcCodes = codes)
        }
        if (codes.isNotEmpty()) {
            csvLogger?.logEvent("DTC_READ:${codes.joinToString(";")}")
        }
    }

    fun updateCarContextDarkMode(isDarkMode: Boolean) {
        var notifyCleared = false
        synchronized(stateLock) {
            isCarContextDarkMode = isDarkMode
            if (isDarkMode) {
                if (_state.value.headlightsAlert) {
                    _state.value = _state.value.copy(headlightsAlert = false, headlightsAlertReason = "")
                    notifyCleared = true
                }
                drivingInDarknessSec = 0f
                headlightsAlertShownAtMs = 0L
            }
        }
        if (notifyCleared) {
            onHeadlightsAlertChanged?.invoke(false, "")
        }
    }

    fun dismissHeadlightsAlert(nowMs: Long = System.currentTimeMillis()) {
        var notifyCleared = false
        synchronized(stateLock) {
            headlightsSuppressedForTrip = true
            headlightsDismissedAtMs = nowMs
            headlightsAlertShownAtMs = 0L
            drivingInDarknessSec = 0f
            if (_state.value.headlightsAlert) {
                _state.value = _state.value.copy(headlightsAlert = false, headlightsAlertReason = "")
                notifyCleared = true
            }
        }
        if (notifyCleared) {
            onHeadlightsAlertChanged?.invoke(false, "")
        }
    }

    fun isHeadlightsAlertSuppressed(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(stateLock) {
        isHeadlightsSuppressedLocked(nowMs)
    }

    private fun isHeadlightsSuppressedLocked(nowMs: Long): Boolean {
        if (headlightsSuppressedForTrip) return true
        return headlightsDismissedAtMs != Long.MIN_VALUE &&
            (nowMs - headlightsDismissedAtMs) in 0L until HEADLIGHTS_ALERT_COOLDOWN_MS
    }

    fun setAndroidAutoProjectionActive(active: Boolean) {
        synchronized(stateLock) {
            isAaProjectionActive = active
        }
    }

    fun isTripActiveNow(): Boolean = synchronized(stateLock) { isTripActive }

    fun isObdConnectedAndAwake(): Boolean = synchronized(stateLock) {
        _state.value.isConnected && !_state.value.isDemoMode && isEcuAwake
    }

    fun checkDisconnectedTimeout(nowMs: Long = System.currentTimeMillis()): Boolean {
        var finalizedRecord: TripRecord? = null
        val didTimeout = synchronized(stateLock) {
            if (!_state.value.isConnected &&
                !isAaProjectionActive &&
                obdDisconnectedSinceMs > 0L &&
                (nowMs - obdDisconnectedSinceMs) > OBD_DISCONNECT_TIMEOUT_MS
            ) {
                finalizedRecord = finalizeAndArchiveTripLocked(
                    postSummaryNotification = true,
                    reason = "OBD_DISCONNECT_TIMEOUT"
                )
                obdDisconnectedSinceMs = 0L
                true
            } else {
                false
            }
        }
        finalizedRecord?.let { onTripFinalized?.invoke(it) }
        return didTimeout
    }

    fun onEcuSleepTick(dtSec: Float, nowMs: Long = System.currentTimeMillis()) {
        val finalizedRecord = synchronized(stateLock) {
            isEcuAwake = false
            ecuSleepSec += dtSec
            val hitHardCap = isTripActive &&
                lastRunningEngineTimestampMs > 0L &&
                (nowMs - lastRunningEngineTimestampMs) >= ENGINE_STOPPED_HARD_CAP_MS
            if ((isTripActive || activeCsvFileName != null) && (ecuSleepSec > ECU_STANDBY_FINALIZE_SEC || hitHardCap)) {
                val reason = if (hitHardCap) "ENGINE_STOPPED_HARD_CAP" else "ECU_STANDBY"
                finalizeAndArchiveTripLocked(postSummaryNotification = true, reason = reason)
            } else {
                null
            }
        }
        finalizedRecord?.let { onTripFinalized?.invoke(it) }
    }

    fun onEcuWake(nowMs: Long = System.currentTimeMillis()) {
        var finalizedRecord: TripRecord? = null
        val shouldLogWake = synchronized(stateLock) {
            val hitHardCap = isTripActive &&
                lastRunningEngineTimestampMs > 0L &&
                (nowMs - lastRunningEngineTimestampMs) >= ENGINE_STOPPED_HARD_CAP_MS
            if (hitHardCap) {
                finalizedRecord = finalizeAndArchiveTripLocked(
                    postSummaryNotification = true,
                    reason = "ECU_WAKE_HARD_CAP"
                )
                return@synchronized false
            }

            val wasAsleep = ecuSleepSec > 0f
            ecuSleepSec = 0f
            zeroRpmSec = 0f
            deadBusShutdownSec = 0f
            isEcuAwake = true
            obdDisconnectedSinceMs = 0L
            tripStartTankAnchorChecked = false
            stationaryFuelSamples.clear()
            stationaryMedianPct = null
            wasAsleep
        }
        finalizedRecord?.let { onTripFinalized?.invoke(it) }
        if (shouldLogWake) {
            csvLogger?.logEvent("ECU_WAKE")
        }
    }

    fun onDisconnect(nowMs: Long = System.currentTimeMillis()) {
        // Keep active trip & CSV alive across brief BT/AA glitches; finalize only after > 60s timeout
        synchronized(stateLock) {
            isEcuAwake = false
            if (obdDisconnectedSinceMs == 0L) {
                obdDisconnectedSinceMs = nowMs
            }
            _state.value = _state.value.copy(
                isConnected = false,
                statusMessage = "Очікування запалювання / адаптера",
                instantFuelValue = "0.0",
                instantFuelUnit = "л/г",
                boostBar = 0f,
                rpm = 0,
                speedKmh = 0
            )
        }
    }

    fun onIgnitionOff() {
        finalizeAndArchiveTrip(postSummaryNotification = true, reason = "IGNITION_OFF")
    }

    private fun resetTripScores() {
        ecoAccelScore = 0f
        ecoBrakeScore = 0f
        ecoCruiseScore = 0f
        careWarmupScore = 100f
        careLspiScore = 100f
        lastThermalScore = 100
        turboThermalEnergy = 0f
        hybridSavedLiters = 0f
        fuelHistoryBuffer.clear()
    }

    private fun resetInMemoryTripState(tipText: String) {
        isTripActive = false
        activeTripId = null
        activeTripStartTimeMs = 0L
        activeCsvFileName = null
        tripDistanceKm = 0f
        tripFuelBurnedLiters = 0f
        hybridSavedLiters = 0f
        lastAutoSaveTimeMs = 0L
        pendingOdometerDeltaKm = 0f
        ecuSleepSec = 0f
        zeroRpmSec = 0f
        deadBusShutdownSec = 0f
        lastRunningEngineTimestampMs = 0L
        lastCarLocationSampleMs = 0L
        wasMovingLastTick = false
        tripStartTankAnchorChecked = false
        stationaryFuelSamples.clear()
        stationaryMedianPct = null
        headlightsSuppressedForTrip = false
        headlightsAlertShownAtMs = 0L
        drivingInDarknessSec = 0f
        resetTripScores()

        _state.value = _state.value.copy(
            headlightsAlert = false,
            headlightsAlertReason = "",
            tripDistanceKm = 0f,
            tripFuelUsedLiters = 0f,
            tripFuelCostUah = 0f,
            hybridSavedLiters = 0f,
            hybridSavedUah = 0f,
            averageConsumption100Km = 0f,
            fuelHistory = emptyList(),
            fuelTank = buildFuelTankInfo(inMemoryRemainingLiters, 7.0f),
            eco = EcoScoreDetails(0, 0, 0, 0, tipText),
            care = CareScoreDetails(
                100,
                100,
                "Прогрів у нормі",
                100,
                "Безпечне навантаження на низьких обертах",
                0,
                "Турбіна охолоджена",
                100,
                "Температура та заряд 12В в нормі"
            )
        )
    }

    fun resetTrip() {
        synchronized(stateLock) {
            finalizeAndArchiveTripLocked(postSummaryNotification = false, reason = "MANUAL_RESET")
            resetInMemoryTripState("Нова поїздка — оцінка водіння розпочата з 0.")
        }
    }

    /**
     * Finalizes the active trip with a single final UPDATE in SQLite, flushes/closes its CSV file,
     * posts an optional silent arrival summary notification, and immediately resets all in-memory
     * trip metrics to zero so the next ignition cycle starts cleanly at 0.0 km.
     */
    fun finalizeAndArchiveTrip(
        postSummaryNotification: Boolean = true,
        reason: String = "IGNITION_OFF"
    ) {
        val recordToNotify = synchronized(stateLock) {
            finalizeAndArchiveTripLocked(postSummaryNotification, reason)
        }
        recordToNotify?.let { onTripFinalized?.invoke(it) }
    }

    private fun finalizeAndArchiveTripLocked(
        postSummaryNotification: Boolean = true,
        reason: String = "IGNITION_OFF"
    ): TripRecord? {
        if (!_state.value.isDemoMode && pendingOdometerDeltaKm >= 0.01f) {
            val remainingDelta = pendingOdometerDeltaKm
            pendingOdometerDeltaKm = 0f
            settingsRepo.incrementOdometerKm(remainingDelta)
            expenseStore?.addDistanceToMountedTire(remainingDelta)
        }
        if (!_state.value.isDemoMode && persistedFuelCounterLiters > 0.001f) {
            settingsRepo.saveRemainingTankLiters(inMemoryRemainingLiters)
            persistedFuelCounterLiters = 0f
        }

        if (!isTripActive && tripDistanceKm < MIN_ARCHIVE_TRIP_DISTANCE_KM) {
            val staleId = activeTripId
            if (staleId != null && staleId > 0L) {
                scope.launch {
                    dbMutex.withLock {
                        tripRepo?.deleteTripById(staleId)
                    }
                }
            }
            if (activeCsvFileName != null) {
                csvLogger?.discardSession()
                activeCsvFileName = null
            }
            tripStartTankAnchorChecked = false
            stationaryFuelSamples.clear()
            stationaryMedianPct = null
            return null
        }

        val isDemo = _state.value.isDemoMode
        val capturedId = activeTripId ?: 0L
        val capturedStart = if (activeTripStartTimeMs > 0L) activeTripStartTimeMs else System.currentTimeMillis()
        val capturedEnd = System.currentTimeMillis()
        val capturedDist = tripDistanceKm
        val capturedFuel = tripFuelBurnedLiters
        val capturedHybrid = hybridSavedLiters
        val capturedCsv = activeCsvFileName
        val capturedAvg = if (capturedDist >= MIN_AVG_CONSUMPTION_DISTANCE_KM) {
            ((capturedFuel / capturedDist) * 100f).coerceIn(3.5f, 45f)
        } else {
            _state.value.averageConsumption100Km
        }
        val capturedEco = _state.value.eco.totalScore
        val capturedCare = _state.value.care.totalScore
        val capturedTank = inMemoryRemainingLiters
        val settings = settingsRepo.settings.value
        var recordToNotify: TripRecord? = null

        if (!isDemo && capturedDist >= MIN_ARCHIVE_TRIP_DISTANCE_KM) {
            val record = TripRecord(
                id = capturedId,
                startTimeMs = capturedStart,
                endTimeMs = capturedEnd,
                distanceKm = capturedDist,
                fuelUsedLiters = capturedFuel,
                fuelCostUah = capturedFuel * settings.fuelPriceUah,
                avgConsumption100Km = capturedAvg,
                hybridSavedLiters = capturedHybrid,
                hybridSavedUah = capturedHybrid * settings.fuelPriceUah,
                ecoScore = capturedEco,
                careScore = capturedCare,
                remainingTankLiters = capturedTank,
                csvFileName = capturedCsv
            )
            csvLogger?.logEvent("TRIP_SAVED:dist=${String.format(Locale.US, "%.2f", capturedDist)}km;reason=$reason")
            csvLogger?.closeSession()

            scope.launch {
                dbMutex.withLock {
                    tripRepo?.upsertActiveTrip(record)
                }
            }

            if (postSummaryNotification) {
                recordToNotify = record
            }
        } else {
            if (!isDemo && capturedId > 0L) {
                scope.launch {
                    dbMutex.withLock {
                        tripRepo?.deleteTripById(capturedId)
                    }
                }
            }
            if (capturedDist < MIN_ARCHIVE_TRIP_DISTANCE_KM) {
                csvLogger?.discardSession()
            } else {
                csvLogger?.closeSession()
            }
        }

        // Immediately reset all in-memory trip metrics to zero for a clean next ignition cycle
        resetInMemoryTripState("Поїздку завершено та збережено. Готово до нової поїздки.")
        return recordToNotify
    }

    private fun autoSaveActiveTripLocked(now: Long) {
        if (_state.value.isDemoMode) return
        if (!isTripActive || tripDistanceKm < MIN_ARCHIVE_TRIP_DISTANCE_KM) return
        if (now - lastAutoSaveTimeMs < 10_000L) return

        lastAutoSaveTimeMs = now
        val settings = settingsRepo.settings.value
        val startMs = activeTripStartTimeMs
        val currentAvg = if (tripDistanceKm >= MIN_AVG_CONSUMPTION_DISTANCE_KM) {
            ((tripFuelBurnedLiters / tripDistanceKm) * 100f).coerceIn(3.5f, 45f)
        } else {
            0f
        }
        val snapshotRecord = TripRecord(
            id = activeTripId ?: 0L,
            startTimeMs = startMs,
            endTimeMs = now,
            distanceKm = tripDistanceKm,
            fuelUsedLiters = tripFuelBurnedLiters,
            fuelCostUah = tripFuelBurnedLiters * settings.fuelPriceUah,
            avgConsumption100Km = currentAvg,
            hybridSavedLiters = hybridSavedLiters,
            hybridSavedUah = hybridSavedLiters * settings.fuelPriceUah,
            ecoScore = _state.value.eco.totalScore,
            careScore = _state.value.care.totalScore,
            remainingTankLiters = inMemoryRemainingLiters,
            csvFileName = activeCsvFileName
        )

        scope.launch {
            dbMutex.withLock {
                // Re-attach activeTripId inside stateLock so concurrent saves update the exact same row
                val recordToSave = synchronized(stateLock) {
                    if (activeTripId != null && snapshotRecord.id == 0L && activeTripStartTimeMs == startMs) {
                        snapshotRecord.copy(id = activeTripId!!)
                    } else {
                        snapshotRecord
                    }
                }
                val persistedId = tripRepo?.upsertActiveTrip(recordToSave) ?: 0L
                if (persistedId > 0L) {
                    synchronized(stateLock) {
                        if (isTripActive && activeTripStartTimeMs == startMs) {
                            activeTripId = persistedId
                        }
                    }
                }
            }
        }
    }

    fun onRefueledToFull() {
        val full = synchronized(stateLock) {
            if (!_state.value.isDemoMode) {
                settingsRepo.markRefueledToFull()
            }
            persistedFuelCounterLiters = 0f
            val cap = settingsRepo.settings.value.tankCapacityLiters
            inMemoryRemainingLiters = cap
            _state.value = _state.value.copy(
                fuelTank = buildFuelTankInfo(cap, effectiveAvgForRange())
            )
            cap
        }
        csvLogger?.logEvent("REFUEL_FULL:${full}L")
    }

    /**
     * Manual fallback sync of remaining tank liters to the latest median PID 0x2F sensor value
     * (applying the >= 93% full-tank ceiling rule).
     */
    fun syncTankToSensor(): Boolean {
        val syncedLiters = synchronized(stateLock) {
            val sensorPct = stationaryMedianPct ?: lastDisplayedFuelPct ?: return@synchronized null
            val cap = settingsRepo.settings.value.tankCapacityLiters
            val sensorLiters = computeEffectiveSensorLiters(sensorPct, cap)
            inMemoryRemainingLiters = sensorLiters
            persistedFuelCounterLiters = 0f
            if (!_state.value.isDemoMode) {
                settingsRepo.anchorTankToSensor(sensorLiters)
                stationaryMedianPct?.let { settingsRepo.saveLastStationaryFuelPct(it) }
            }
            _state.value = _state.value.copy(
                fuelTank = buildFuelTankInfo(sensorLiters, effectiveAvgForRange())
            )
            sensorLiters
        } ?: return false
        csvLogger?.logEvent("TANK_SYNC_MANUAL:${String.format(Locale.US, "%.1f", syncedLiters)}L")
        return true
    }

    fun processSnapshot(snap: RawObdSnapshot) {
        var shouldRequestLocation = false
        var finalizedRecordToNotify: TripRecord? = null
        var autoRefuelToNotify: AutoRefuelEvent? = null
        var headlightsChangeToNotify: Pair<Boolean, String>? = null

        synchronized(stateLock) {
            val now = snap.timestampMs
            val settings = settingsRepo.settings.value
            val prev = lastSnapshot
            val dtSec = if (prev != null) {
                ((snap.timestampMs - prev.timestampMs).coerceIn(50L, 3000L)) / 1000f
            } else {
                0.25f
            }
            val deltaThrottlePct = if (prev != null) snap.throttlePct - prev.throttlePct else 0f
            lastSnapshot = snap
            ecuSleepSec = 0f
            isEcuAwake = true
            obdDisconnectedSinceMs = 0L

            // Preserve last valid coolant temperature when engine shuts down (rpm < 300)
            if (snap.rpm >= 300 || !hasValidCoolantTemp) {
                lastValidCoolantTempC = snap.coolantTempC
                hasValidCoolantTemp = true
            }
            val effectiveCoolantC = if (snap.rpm < 300 && hasValidCoolantTemp) {
                lastValidCoolantTempC
            } else {
                snap.coolantTempC
            }

            // 0. Strict Per-Trip Start Lifecycle immediately on engine start (RPM > 400), including warm-up idle
            if (!isTripActive && snap.rpm > 400) {
                isTripActive = true
                activeTripId = null
                activeTripStartTimeMs = now
                lastRunningEngineTimestampMs = now
                tripDistanceKm = 0f
                tripFuelBurnedLiters = 0f
                hybridSavedLiters = 0f
                lastAutoSaveTimeMs = 0L
                tripStartTankAnchorChecked = false
                stationaryFuelSamples.clear()
                stationaryMedianPct = null
                headlightsSuppressedForTrip = false
                headlightsAlertShownAtMs = 0L
                drivingInDarknessSec = 0f
                resetTripScores()
                activeCsvFileName = csvLogger?.startSession()
                csvLogger?.logEvent("TRIP_START")
            } else if (isTripActive && snap.rpm > 400) {
                lastRunningEngineTimestampMs = now
            }

            // Hard 180-second ceiling from last running engine (rpm > 400), immune to repeated ECU_WAKE pings
            if (isTripActive &&
                snap.rpm <= 400 &&
                lastRunningEngineTimestampMs > 0L &&
                (now - lastRunningEngineTimestampMs) >= ENGINE_STOPPED_HARD_CAP_MS
            ) {
                finalizedRecordToNotify = finalizeAndArchiveTripLocked(
                    postSummaryNotification = true,
                    reason = "ENGINE_STOPPED_HARD_CAP"
                )
                return@synchronized
            }

            // True ignition-off dead-bus guard on Suzuki K14D: ECU stops reporting live PIDs
            // (rpm=0, speed=0, maf<=0.05, throttle<=0.5%, load<=0.5%, map<=26 coerced from NO DATA),
            // whereas real Start-Stop keeps map=68..78 kPa & throttle>=11%.
            val isIgnitionOffDeadBus = snap.rpm == 0 &&
                snap.speedKmh == 0 &&
                snap.mafGramsPerSec <= 0.05f &&
                snap.throttlePct <= 0.5f &&
                snap.engineLoadPct <= 0.5f &&
                snap.mapKpa <= 26

            if (isIgnitionOffDeadBus) {
                if (isTripActive && !_state.value.isDemoMode && deadBusShutdownSec == 0f) {
                    lastCarLocationSampleMs = now
                    shouldRequestLocation = true
                }
                deadBusShutdownSec += dtSec
                if (isTripActive && deadBusShutdownSec > ECU_STANDBY_FINALIZE_SEC) {
                    finalizedRecordToNotify = finalizeAndArchiveTripLocked(
                        postSummaryNotification = true,
                        reason = "IGNITION_OFF_DEAD_BUS"
                    )
                    return@synchronized
                }
            } else {
                deadBusShutdownSec = 0f
            }

            // Fallback ignition-off guard when ECU stays alive on ACC: continuous RPM == 0 for > 180s
            if (snap.rpm == 0) {
                zeroRpmSec += dtSec
                if (isTripActive && zeroRpmSec > RPM_ZERO_FINALIZE_SEC) {
                    finalizedRecordToNotify = finalizeAndArchiveTripLocked(
                        postSummaryNotification = true,
                        reason = "RPM_ZERO_TIMEOUT"
                    )
                    return@synchronized
                }
            } else {
                zeroRpmSec = 0f
            }

            // Periodically cache car GPS while driving and immediately upon coming to a stop
            if (isTripActive && !_state.value.isDemoMode) {
                val justStopped = wasMovingLastTick && snap.speedKmh <= 3
                val periodicDue = (now - lastCarLocationSampleMs) >= 25_000L
                val minGapOk = (now - lastCarLocationSampleMs) >= 8_000L
                if ((justStopped && minGapOk) || periodicDue) {
                    lastCarLocationSampleMs = now
                    shouldRequestLocation = true
                }
            }
            wasMovingLastTick = snap.speedKmh > 5

        // 1. Instantaneous Fuel Consumption (MAF / Speed-Density + Lambda)
        val isEngineOff = snap.rpm < 250

        val effectiveMaf = if (snap.mafGramsPerSec > 0.1f) {
            snap.mafGramsPerSec
        } else if (snap.rpm > 300) {
            val iatK = (snap.intakeTempC + 273.15f).coerceAtLeast(240f)
            // 1.373L K14D BoosterJet, VE ~ 0.85, M_air = 28.97 g/mol, R = 8.314
            ((1.373f * snap.rpm * snap.mapKpa * 0.85f * 28.97f) / (2f * 8.314f * iatK * 60f))
        } else {
            0f
        }

        val rawLitersPerHour = if (isEngineOff || effectiveMaf <= 0.05f) {
            0f
        } else {
            val lambda = if (snap.lambdaRatio in 0.65f..1.5f) snap.lambdaRatio else 1.0f
            ((effectiveMaf * 3600f) / (14.7f * lambda * 745f)) * settings.mafCalibration
        }

        // Fuel cut during deceleration in gear
        val isCoastingFuelCut = !isEngineOff && snap.speedKmh > 15 && snap.throttlePct < 15.5f && effectiveMaf < 2.2f
        val effectiveLitersPerHour = if (isCoastingFuelCut) 0f else rawLitersPerHour

        val isHourlyMode = snap.speedKmh <= 3
        val instantValueStr: String
        val instantUnitStr: String
        val numericConsumptionForGraph: Float

        if (isHourlyMode) {
            instantValueStr = String.format(Locale.US, "%.1f", effectiveLitersPerHour)
            instantUnitStr = "л/г"
            numericConsumptionForGraph = effectiveLitersPerHour * 10f
        } else {
            val lPer100Km = ((effectiveLitersPerHour / snap.speedKmh) * 100f).coerceIn(0f, 45f)
            instantValueStr = String.format(Locale.US, "%.1f", lPer100Km)
            instantUnitStr = "л/100"
            numericConsumptionForGraph = lPer100Km
        }

        // Trip integration
        val deltaKm = (snap.speedKmh / 3600f) * dtSec
        val deltaFuelLiters = (effectiveLitersPerHour / 3600f) * dtSec
        if (isTripActive) {
            tripDistanceKm += deltaKm
            tripFuelBurnedLiters += deltaFuelLiters
            if (!_state.value.isDemoMode && deltaKm > 0f) {
                pendingOdometerDeltaKm += deltaKm
                if (pendingOdometerDeltaKm >= 0.5f) {
                    val flushed = pendingOdometerDeltaKm
                    pendingOdometerDeltaKm = 0f
                    settingsRepo.incrementOdometerKm(flushed)
                    expenseStore?.addDistanceToMountedTire(flushed)
                }
            }
        }

        // 2. 48V Mild Hybrid (ISG) Mode & Monotonic Savings Accumulation
        val accelKmhPerSec = if (prev != null) (snap.speedKmh - prev.speedKmh) / dtSec else 0f
        val hybridMode: HybridMode
        val savedRateLitersPerHour: Float

        when {
            isEngineOff && !isIgnitionOffDeadBus && _state.value.isConnected -> {
                hybridMode = HybridMode.START_STOP
                savedRateLitersPerHour = 0.70f
            }
            isCoastingFuelCut || (accelKmhPerSec < -1.0f && snap.speedKmh > 12) -> {
                hybridMode = HybridMode.REGEN_COASTING
                savedRateLitersPerHour = 0.35f
            }
            accelKmhPerSec > 0.4f && snap.rpm in 1200..3400 && snap.throttlePct in 18f..70f -> {
                hybridMode = HybridMode.TORQUE_ASSIST
                savedRateLitersPerHour = effectiveLitersPerHour * 0.15f
            }
            else -> {
                hybridMode = HybridMode.ICE_CRUISE
                savedRateLitersPerHour = 0f
            }
        }
        if (isTripActive && savedRateLitersPerHour > 0f) {
            hybridSavedLiters += (savedRateLitersPerHour / 3600f) * dtSec
        }

        // 3. Zero-Touch Fuel Tank Estimator (47 L)
        // Strict stationary-only anchoring (>= 4 fresh 5s samples at speed == 0) & refuel detection (>= 5 fresh 5s samples & >= +15% over stationary baseline).
        if (snap.rawFuelLevelPct != null && snap.rawFuelLevelPct > 0f) {
            lastDisplayedFuelPct = snap.rawFuelLevelPct
        }

        inMemoryRemainingLiters = (inMemoryRemainingLiters - deltaFuelLiters)
            .coerceIn(0f, settings.tankCapacityLiters)
        persistedFuelCounterLiters += deltaFuelLiters

        if (tripDistanceKm >= 0.05f) {
            tripStartTankAnchorChecked = true
        }

        if (snap.speedKmh > 0) {
            stationarySec = 0f
            stationaryFuelSamples.clear()
            stationaryMedianPct = null
        } else {
            stationarySec += dtSec
            if (snap.rawFuelLevelPct != null && snap.rawFuelLevelPct > 0f) {
                if (stationaryFuelSamples.size >= 20) stationaryFuelSamples.removeFirst()
                stationaryFuelSamples.addLast(snap.rawFuelLevelPct)
            }

            if (stationaryFuelSamples.size >= MIN_STATIONARY_ANCHOR_SAMPLES) {
                val statMed = computeMedian(stationaryFuelSamples)
                stationaryMedianPct = statMed
                val effectiveSensorLiters = computeEffectiveSensorLiters(statMed, settings.tankCapacityLiters)
                val isCalibrated = settingsRepo.isTankCalibrated.value
                val baselinePct = settingsRepo.lastStationaryFuelPct.value

                when {
                    // 1. Initial connection when tank was never calibrated yet (stationary only)
                    !isCalibrated -> {
                        inMemoryRemainingLiters = effectiveSensorLiters
                        tripStartTankAnchorChecked = true
                        persistedFuelCounterLiters = 0f
                        if (!_state.value.isDemoMode) {
                            settingsRepo.anchorTankToSensor(inMemoryRemainingLiters)
                            settingsRepo.saveLastStationaryFuelPct(statMed)
                        }
                        csvLogger?.logEvent("TANK_ANCHORED_INIT:${String.format(Locale.US, "%.1f", inMemoryRemainingLiters)}L")
                    }

                    // 2. Existing calibrated user without stationary baseline yet: initialize baseline quietly
                    // Never auto-anchor downward on sloped parking; only upward on verified refuels
                    baselinePct <= 0f -> {
                        if (!_state.value.isDemoMode) {
                            settingsRepo.saveLastStationaryFuelPct(statMed)
                        }
                        if (!tripStartTankAnchorChecked && tripDistanceKm < 0.05f) {
                            tripStartTankAnchorChecked = true
                            val isUpwardJump = (effectiveSensorLiters - inMemoryRemainingLiters) >= 7.0f ||
                                (statMed >= FULL_TANK_SENSOR_CEILING_PCT && effectiveSensorLiters > inMemoryRemainingLiters + 1.0f)
                            if (isUpwardJump) {
                                inMemoryRemainingLiters = effectiveSensorLiters
                                persistedFuelCounterLiters = 0f
                                if (!_state.value.isDemoMode) {
                                    settingsRepo.anchorTankToSensor(inMemoryRemainingLiters)
                                }
                                csvLogger?.logEvent("TANK_ANCHORED_START:${String.format(Locale.US, "%.1f", inMemoryRemainingLiters)}L")
                            }
                        }
                    }

                    // 3. Real refuel detection requires >= 5 fresh stationary samples and upward jump over lastStationaryFuelPct
                    stationaryFuelSamples.size >= MIN_STATIONARY_REFUEL_SAMPLES -> {
                        val recentSamples = stationaryFuelSamples.takeLast(MIN_STATIONARY_REFUEL_SAMPLES)
                        val refuelMedian = computeMedian(recentSamples)
                        val spread = (recentSamples.maxOrNull() ?: refuelMedian) - (recentSamples.minOrNull() ?: refuelMedian)
                        val pctJump = refuelMedian - baselinePct
                        val refuelNewLiters = computeEffectiveSensorLiters(refuelMedian, settings.tankCapacityLiters)
                        val prevBaselineLiters = computeEffectiveSensorLiters(baselinePct, settings.tankCapacityLiters)
                        val litersJumpOverBaseline = refuelNewLiters - prevBaselineLiters
                        val isFullTankTopUp = refuelMedian >= FULL_TANK_SENSOR_CEILING_PCT &&
                            refuelNewLiters > inMemoryRemainingLiters + 1.0f &&
                            pctJump > 0f

                        if ((pctJump >= REFUEL_SENSOR_JUMP_PCT || litersJumpOverBaseline >= 7.0f || isFullTankTopUp) &&
                            (spread <= 6.0f || stationarySec >= 30.0f)
                        ) {
                            inMemoryRemainingLiters = refuelNewLiters
                            tripStartTankAnchorChecked = true
                            persistedFuelCounterLiters = 0f
                            stationarySec = 0f
                            if (!_state.value.isDemoMode) {
                                settingsRepo.anchorTankToSensor(refuelNewLiters)
                                settingsRepo.saveLastStationaryFuelPct(refuelMedian)
                            }
                            csvLogger?.logEvent("TANK_REFUEL_DETECTED:${String.format(Locale.US, "%.1f", refuelNewLiters)}L")
                            autoRefuelToNotify = recordAutoRefuelIfEligibleLocked(
                                prevTank = prevBaselineLiters,
                                newTank = refuelNewLiters,
                                medPct = refuelMedian,
                                source = if (tripDistanceKm < 0.05f) "TRIP_START" else "ENGINE_ON",
                                now = now
                            )
                        } else {
                            if (!tripStartTankAnchorChecked && tripDistanceKm < 0.05f) {
                                tripStartTankAnchorChecked = true
                            }
                            if (!_state.value.isDemoMode && spread <= 6.0f && pctJump < REFUEL_SENSOR_JUMP_PCT) {
                                val mafPct = (inMemoryRemainingLiters / settings.tankCapacityLiters) * 100f
                                if (abs(refuelMedian - mafPct) <= 10.0f) {
                                    settingsRepo.saveLastStationaryFuelPct(refuelMedian)
                                }
                            }
                        }
                    }
                }
            }
        }

        if (persistedFuelCounterLiters >= 0.05f) {
            if (!_state.value.isDemoMode) {
                settingsRepo.saveRemainingTankLiters(inMemoryRemainingLiters)
            }
            persistedFuelCounterLiters = 0f
        }

        val avg100Km = if (tripDistanceKm >= MIN_AVG_CONSUMPTION_DISTANCE_KM) {
            ((tripFuelBurnedLiters / tripDistanceKm) * 100f).coerceIn(3.5f, 45f)
        } else {
            0f
        }
        val tankInfo = buildFuelTankInfo(
            remainingLiters = inMemoryRemainingLiters,
            avg100Km = if (avg100Km > 1f) avg100Km else 7.0f
        )

        // 4. Toyota Aqua / City Smooth-Flow Accumulative Eco Score (0-100)
        // Freeze all Eco sub-scores when stationary (speed <= 3 km/h); moderated ~35% on ecoCruiseScore
        val boostBar = ((snap.mapKpa - snap.baroKpa) / 100f).coerceAtLeast(0f)
        if (snap.speedKmh > 3) {
            // 1. Плавний старт (up to 30 pts / 100%)
            if (accelKmhPerSec > 0.4f) {
                when {
                    accelKmhPerSec in 0.4f..3.6f && boostBar <= 0.45f -> {
                        ecoAccelScore = (ecoAccelScore + dtSec * 3.5f).coerceAtMost(100f)
                    }
                    accelKmhPerSec in 3.6f..5.2f && boostBar <= 0.70f -> {
                        ecoAccelScore = (ecoAccelScore + dtSec * 1.0f).coerceAtMost(100f)
                    }
                    accelKmhPerSec > 5.2f || boostBar > 0.75f -> {
                        ecoAccelScore = (ecoAccelScore - dtSec * 3.0f).coerceAtLeast(0f)
                    }
                }
            } else if (snap.throttlePct in 8f..38f && boostBar <= 0.35f) {
                ecoAccelScore = (ecoAccelScore + dtSec * 0.5f).coerceAtMost(100f)
            }

            // 2. Рух у потоці (up to 40 pts / 100%): Calm city flow reaches 100% after ~5-6 km
            // Freeze ecoCruiseScore during braking/coasting; only deduct on aggressive throttle surging
            if (snap.speedKmh > 8) {
                val isBrakingOrCoasting = snap.throttlePct < 16f || accelKmhPerSec < -0.5f
                if (!isBrakingOrCoasting) {
                    val isCalmCityFlow = snap.throttlePct < 32f &&
                        abs(deltaThrottlePct) < 6f &&
                        snap.rpm < 2300

                    if (isCalmCityFlow) {
                        val deltaMeters = deltaKm * 1000f
                        val earnPer100m = when {
                            snap.speedKmh in 40..95 -> 3.8f
                            snap.speedKmh in 20..40 -> 3.2f
                            snap.speedKmh in 8..20 -> 2.6f
                            else -> 2.0f
                        }
                        ecoCruiseScore = (ecoCruiseScore + (deltaMeters / 100f) * earnPer100m).coerceIn(0f, 100f)
                    } else if (snap.throttlePct >= 42f || deltaThrottlePct >= 12f) {
                        ecoCruiseScore = (ecoCruiseScore - dtSec * 1.5f).coerceAtLeast(0f)
                    }
                }
            }

            // 3. Накат і рекуперація 48V (up to 30 pts / 100%)
            val isCoastingRegen = snap.speedKmh > 10 && (isCoastingFuelCut || snap.throttlePct < 16.0f)
            if (isCoastingRegen || accelKmhPerSec in -4.0f..-0.4f) {
                ecoBrakeScore = (ecoBrakeScore + dtSec * 4.0f).coerceAtMost(100f)
            } else if (accelKmhPerSec < -6.0f) {
                ecoBrakeScore = (ecoBrakeScore - dtSec * 3.5f).coerceAtLeast(0f)
            }
        }

        val totalEco = (ecoAccelScore * 0.30f + ecoCruiseScore * 0.40f + ecoBrakeScore * 0.30f)
            .roundToInt().coerceIn(0, 100)

        val ecoTip = when {
            totalEco == 0 && tripDistanceKm < 0.2f -> "Початок поїздки — плавний старт, рух у потоці та накат додають бали."
            ecoAccelScore < 40f -> "Натискайте газ плавніше — 48V гібрид ефективніше допомагає на старті."
            ecoBrakeScore < 40f -> "Відпускайте газ завчасно перед зупинкою для заряду батареї 48V."
            ecoCruiseScore < 40f -> "Тримайте спокійний газ (<32%) та рівний темп у міському потоці."
            totalEco >= 75 -> "Відмінний темп! Ви максимально використовуєте рух у потоці та 48V підхват."
            else -> "Добре водіння. Продовжуйте плавний рух накатом для досягнення 100 балів."
        }

        // 5. Engine & Turbo Care Score (0-100)
        // Freeze all Care scoring calculations whenever engine is off (snap.rpm < 300)
        val isCold = effectiveCoolantC < 65
        if (snap.rpm >= 300) {
            val isColdGentle = isCold && snap.rpm <= 2200 && boostBar <= 0.20f && snap.throttlePct <= 35f
            val isColdPushedHard = isCold && (snap.rpm > 2700 || boostBar > 0.40f || snap.throttlePct > 55f)
            val isColdPushed = isCold && (snap.rpm > 2200 || boostBar > 0.20f || snap.throttlePct > 38f)

            val targetWarmup = when {
                isColdPushedHard -> 30f
                isColdPushed -> 68f
                isColdGentle || !isCold -> 100f
                else -> careWarmupScore
            }
            // Ratcheting care penalty: fast downward deduction, ~12.5x slower recovery toward 100
            val warmupRate = if (targetWarmup < careWarmupScore) 0.25f else 0.02f
            careWarmupScore = blendRate(careWarmupScore, targetWarmup, warmupRate, dtSec)

            val isLspiZone = snap.rpm in 1300..1950 && (snap.engineLoadPct > 74f || boostBar > 0.65f)
            val targetLspi = if (isLspiZone) 35f else 99f
            // Ratcheting LSPI penalty: fast downward deduction, ~14x slower recovery toward 99
            val lspiRate = if (targetLspi < careLspiScore) 0.35f else 0.025f
            careLspiScore = blendRate(careLspiScore, targetLspi, lspiRate, dtSec)

            if (boostBar > 0.55f || snap.rpm > 3500) {
                turboThermalEnergy = (turboThermalEnergy + dtSec * 3.5f).coerceAtMost(100f)
            } else {
                turboThermalEnergy = (turboThermalEnergy - dtSec * 2.2f).coerceAtLeast(0f)
            }

            lastThermalScore = when {
                effectiveCoolantC > 104 -> 35
                effectiveCoolantC > 99 -> 72
                snap.intakeTempC > 58 -> 78
                snap.voltage12v < 12.1f -> 65
                else -> 98
            }
        }
        val cooldownSec = ((turboThermalEnergy / 100f) * 45f).roundToInt()
        val thermalScore = lastThermalScore

        val totalCare = (
            careWarmupScore * 0.35f +
                careLspiScore * 0.35f +
                thermalScore * 0.30f
            ).roundToInt().coerceIn(0, 100)

        val warmupText = if (isCold) {
            "Двигун ще гріється (${effectiveCoolantC}°C) — тримайте до 2500 об/хв"
        } else {
            "Робоча температура (${effectiveCoolantC}°C) — обмежень немає"
        }

        val lspiText = if (careLspiScore < 75f) {
            "Високий наддув на низьких обертах — дайте АКПП перемкнутися вниз"
        } else {
            "Турбіна та впорскування працюють у щадному режимі"
        }

        val turboText = if (cooldownSec > 5) {
            "Після активної їзди дайте попрацювати ~${cooldownSec} с перед зупинкою"
        } else {
            "Турбіна охолоджена, можна глушити одразу"
        }

        val thermalText = String.format(
            Locale.US,
            "Антифриз %d°C • Впуск %d°C • Мережа %.1f В",
            effectiveCoolantC,
            snap.intakeTempC,
            snap.voltage12v
        )

        if (fuelHistoryBuffer.size >= 60) fuelHistoryBuffer.removeFirst()
        fuelHistoryBuffer.addLast(numericConsumptionForGraph)

        // 6. Auto-Headlights Safety Alert (opt-in setting only; disabled by default)
        val prevHeadlightsAlert = _state.value.headlightsAlert
        val showHeadlightsWarning: Boolean
        val headlightsReason: String
        if (!settings.headlightsReminderEnabled || isCarContextDarkMode || isHeadlightsSuppressedLocked(now)) {
            drivingInDarknessSec = 0f
            headlightsAlertShownAtMs = 0L
            showHeadlightsWarning = false
            headlightsReason = ""
        } else {
            val isTwilightOrNight = solarDarknessProvider(now)
            if (isTwilightOrNight && snap.speedKmh > 8) {
                drivingInDarknessSec += dtSec
            } else {
                drivingInDarknessSec = 0f
            }

            if (drivingInDarknessSec > 5f) {
                if (headlightsAlertShownAtMs == 0L) {
                    headlightsAlertShownAtMs = now
                }
                if ((now - headlightsAlertShownAtMs) >= HEADLIGHTS_AUTO_DISMISS_MS) {
                    // Auto-dismiss after 25s and suppress for the rest of this trip
                    headlightsSuppressedForTrip = true
                    headlightsDismissedAtMs = now
                    headlightsAlertShownAtMs = 0L
                    drivingInDarknessSec = 0f
                    showHeadlightsWarning = false
                    headlightsReason = ""
                } else {
                    showHeadlightsWarning = true
                    headlightsReason = DEFAULT_HEADLIGHTS_REASON
                }
            } else {
                headlightsAlertShownAtMs = 0L
                showHeadlightsWarning = false
                headlightsReason = ""
            }
        }
        if (showHeadlightsWarning != prevHeadlightsAlert) {
            headlightsChangeToNotify = showHeadlightsWarning to headlightsReason
        }

        _state.value = _state.value.copy(
            instantFuelValue = instantValueStr,
            instantFuelUnit = instantUnitStr,
            hybridSavedLiters = hybridSavedLiters,
            hybridSavedUah = hybridSavedLiters * settings.fuelPriceUah,
            hybridMode = hybridMode,
            eco = EcoScoreDetails(
                totalScore = totalEco,
                accelSmoothness = ecoAccelScore.roundToInt(),
                brakingRegen = ecoBrakeScore.roundToInt(),
                speedSteadiness = ecoCruiseScore.roundToInt(),
                dynamicTip = ecoTip
            ),
            care = CareScoreDetails(
                totalScore = totalCare,
                warmupScore = careWarmupScore.roundToInt(),
                warmupStatus = warmupText,
                lspiScore = careLspiScore.roundToInt(),
                lspiStatus = lspiText,
                turboCooldownSec = cooldownSec,
                turboStatus = turboText,
                thermalBatteryScore = thermalScore,
                thermalBatteryStatus = thermalText
            ),
            fuelTank = tankInfo,
            tripDistanceKm = tripDistanceKm,
            tripFuelUsedLiters = tripFuelBurnedLiters,
            tripFuelCostUah = tripFuelBurnedLiters * settings.fuelPriceUah,
            averageConsumption100Km = avg100Km,
            coolantTempC = effectiveCoolantC,
            boostBar = boostBar,
            voltage12v = snap.voltage12v,
            rpm = snap.rpm,
            speedKmh = snap.speedKmh,
            fuelHistory = fuelHistoryBuffer.toList(),
            headlightsAlert = showHeadlightsWarning,
            headlightsAlertReason = headlightsReason
        )

            // Periodic 10-second single-row auto-save after state update (so scores are fresh)
            autoSaveActiveTripLocked(now)

            // 7. Telemetry CSV Logging Row
            val hybridSavedMl = (hybridSavedLiters * 1000f).roundToInt()
            csvLogger?.logRow(
                isDemo = _state.value.isDemoMode,
                connState = _state.value.statusMessage,
                rpm = snap.rpm,
                speedKmh = snap.speedKmh,
                accelKmhPerSec = accelKmhPerSec,
                coolantC = effectiveCoolantC,
                intakeC = snap.intakeTempC,
                mafGps = snap.mafGramsPerSec,
                mapKpa = snap.mapKpa,
                baroKpa = snap.baroKpa,
                boostBar = boostBar,
                throttlePct = snap.throttlePct,
                engineLoadPct = snap.engineLoadPct,
                voltage12v = snap.voltage12v,
                lambda = snap.lambdaRatio,
                rawFuelPct = snap.rawFuelLevelPct,
                isFuelCut = isCoastingFuelCut,
                instantFuelVal = instantValueStr,
                instantFuelUnit = instantUnitStr,
                tripDistKm = tripDistanceKm,
                tripFuelL = tripFuelBurnedLiters,
                avgL100km = avg100Km,
                tankRemL = inMemoryRemainingLiters,
                tankToFullL = tankInfo.litersToFullRounded,
                hybridMode = hybridMode.name,
                hybridSavedMl = hybridSavedMl,
                ecoTotal = totalEco,
                ecoAccel = ecoAccelScore.roundToInt(),
                ecoBrake = ecoBrakeScore.roundToInt(),
                ecoCruise = ecoCruiseScore.roundToInt(),
                careTotal = totalCare,
                careWarmup = careWarmupScore.roundToInt(),
                careLspi = careLspiScore.roundToInt(),
                careThermal = thermalScore,
                turboCooldownSec = cooldownSec,
                dtcCodes = _state.value.dtcCodes,
                eventNote = ""
            )
        }

        if (shouldRequestLocation) {
            onCarLocationSampleRequested?.invoke()
        }
        headlightsChangeToNotify?.let { (active, reason) ->
            onHeadlightsAlertChanged?.invoke(active, reason)
        }
        autoRefuelToNotify?.let { onAutoRefuelDetected?.invoke(it) }
        finalizedRecordToNotify?.let { onTripFinalized?.invoke(it) }
    }

    private fun effectiveAvgForRange(): Float {
        val avg = _state.value.averageConsumption100Km
        return if (tripDistanceKm >= MIN_AVG_CONSUMPTION_DISTANCE_KM && avg > 1f) {
            avg.coerceIn(4.0f, 18.0f)
        } else {
            7.0f
        }
    }

    private fun buildFuelTankInfo(remainingLiters: Float, avg100Km: Float): FuelTankInfo {
        val settings = settingsRepo.settings.value
        val cap = settings.tankCapacityLiters
        val rem = remainingLiters.coerceIn(0f, cap)
        val pct = ((rem / cap) * 100f).roundToInt().coerceIn(0, 100)
        val toFull = (cap - rem).coerceAtLeast(0f)
        val toFullRounded = ((toFull * 2f).roundToInt() / 2f)
        val costUah = (toFullRounded * settings.fuelPriceUah).roundToInt()
        val effectiveAvg = if (avg100Km > 1f) avg100Km else 7.0f
        val rangeKm = ((rem / effectiveAvg) * 100f).roundToInt()
        val medPct = stationaryMedianPct ?: settingsRepo.lastStationaryFuelPct.value.takeIf { it > 0f } ?: lastDisplayedFuelPct
        val sensorLiters = medPct?.let { computeEffectiveSensorLiters(it, cap) }

        return FuelTankInfo(
            tankCapacityLiters = cap,
            remainingLiters = rem,
            remainingPct = pct,
            litersToFull = toFull,
            litersToFullRounded = toFullRounded,
            estimatedRefuelCostUah = costUah,
            estimatedRangeKm = rangeKm,
            rawSensorPct = medPct,
            rawSensorLiters = sensorLiters,
            isTankCalibrated = settingsRepo.isTankCalibrated.value
        )
    }

    private fun recordAutoRefuelIfEligibleLocked(
        prevTank: Float,
        newTank: Float,
        medPct: Float,
        source: String,
        now: Long
    ): AutoRefuelEvent? {
        if (_state.value.isDemoMode) return null
        val added = ((newTank - prevTank) * 10f).roundToInt() / 10f
        if (added < 5.0f) return null
        if (lastAutoRefuelEmitMs != Long.MIN_VALUE && abs(now - lastAutoRefuelEmitMs) < 600_000L) {
            return null
        }

        val settings = settingsRepo.settings.value
        val event = AutoRefuelEvent(
            timestampMs = now,
            addedLiters = added,
            newTankLiters = newTank,
            pricePerLiterUah = settings.fuelPriceUah,
            estimatedCostUah = (added * settings.fuelPriceUah).roundToInt().toFloat(),
            isFullTank = medPct >= FULL_TANK_SENSOR_CEILING_PCT,
            odometerKm = settings.odometerKm,
            source = source
        )
        val saved = expenseStore?.recordAutoRefuel(event)
        return if (expenseStore == null || saved != null) {
            lastAutoRefuelEmitMs = now
            csvLogger?.logEvent("AUTO_REFUEL_EXPENSE:+${String.format(Locale.US, "%.1f", added)}L")
            event
        } else {
            null
        }
    }

    private fun computeMedian(samples: Collection<Float>): Float {
        val sorted = samples.sorted()
        val n = sorted.size
        if (n == 0) return 0f
        return if (n % 2 == 1) {
            sorted[n / 2]
        } else {
            (sorted[n / 2 - 1] + sorted[n / 2]) / 2f
        }
    }

    private fun blendRate(current: Float, target: Float, ratePerSec: Float, dtSec: Float): Float {
        val a = (dtSec * ratePerSec).coerceIn(0.0005f, 0.5f)
        return current + (target - current) * a
    }
}
