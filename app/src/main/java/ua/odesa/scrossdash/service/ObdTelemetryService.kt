package ua.odesa.scrossdash.service

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.car.app.connection.CarConnection
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Observer
import kotlinx.coroutines.*
import ua.odesa.scrossdash.R
import ua.odesa.scrossdash.SCrossApplication

class ObdTelemetryService : Service() {

    companion object {
        const val NOTIFICATION_ID = 4801
        const val CHANNEL_ID = "scross_telemetry_channel"
        const val ACTION_CAR_BT_CONNECTED = "ua.odesa.scrossdash.action.CAR_BT_CONNECTED"
        const val ACTION_CAR_BT_DISCONNECTED = "ua.odesa.scrossdash.action.CAR_BT_DISCONNECTED"
        const val ECU_WAKEUP_SILENT_TIMEOUT_SEC = 45
        const val POST_TRIP_IDLE_SHUTDOWN_SEC = 15

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var carConnection: CarConnection? = null
    private var isProjectionActive = false
    private var watchdogJob: Job? = null
    private var sawActiveTripThisSession = false
    private var lastNotificationText: String = ""

    private val carConnectionObserver = Observer<Int> { connectionType ->
        when (connectionType) {
            CarConnection.CONNECTION_TYPE_PROJECTION -> {
                onProjectionStarted()
            }
            CarConnection.CONNECTION_TYPE_NOT_CONNECTED -> {
                if (isProjectionActive) {
                    onProjectionEnded()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()

        // Start in foreground immediately and start OBDII without waiting for Android Auto projection
        val initialText = "Підключення до OBDII..."
        lastNotificationText = initialText
        if (!startForegroundSafe(buildNotification(initialText))) {
            isRunning = false
            return
        }

        val app = application as SCrossApplication
        sawActiveTripThisSession = app.telemetryEngine.isTripActiveNow()
        app.obdManager.start()
        if (app.settingsRepository.settings.value.autoParkingEnabled) {
            ParkingLocationHelper.updateCachedCarLocation(this)
        }

        // Keep observing Android Auto connection state as a secondary backup trigger
        carConnection = CarConnection(applicationContext).apply {
            type.observeForever(carConnectionObserver)
        }

        startEcuObdWatchdog()
    }

    private fun startForegroundSafe(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val baseType = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val targetType = if (ParkingLocationHelper.hasLocationPermission(this)) {
                baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                baseType
            }
            return try {
                startForeground(NOTIFICATION_ID, notification, targetType)
                true
            } catch (_: SecurityException) {
                try {
                    startForeground(NOTIFICATION_ID, notification, baseType)
                    true
                } catch (_: SecurityException) {
                    stopSelf()
                    false
                } catch (e: IllegalStateException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        stopSelf()
                    } else {
                        stopSelf()
                    }
                    false
                }
            } catch (e: IllegalStateException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    stopSelf()
                } else {
                    stopSelf()
                }
                false
            }
        } else {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                true
            } catch (_: SecurityException) {
                stopSelf()
                false
            } catch (_: IllegalStateException) {
                stopSelf()
                false
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isRunning) {
            stopSelf()
            return START_NOT_STICKY
        }
        val app = application as SCrossApplication
        when (intent?.action) {
            ACTION_CAR_BT_CONNECTED, null -> {
                app.obdManager.start()
                sawActiveTripThisSession = app.telemetryEngine.isTripActiveNow()
                if (app.settingsRepository.settings.value.autoParkingEnabled) {
                    ParkingLocationHelper.updateCachedCarLocation(this)
                }
                startEcuObdWatchdog()
            }
            ACTION_CAR_BT_DISCONNECTED -> {
                if (app.settingsRepository.settings.value.autoParkingEnabled) {
                    ParkingLocationHelper.updateCachedCarLocation(this)
                }
                // Do NOT kill OBD immediately on BT disconnect (e.g., Suzuki CAR auto-unpair or before AAWireless takes over)
                if (watchdogJob?.isActive != true) {
                    startEcuObdWatchdog()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun onProjectionStarted() {
        isProjectionActive = true

        val app = application as SCrossApplication
        app.telemetryEngine.setAndroidAutoProjectionActive(true)
        app.obdManager.start()
        if (app.settingsRepository.settings.value.autoParkingEnabled) {
            ParkingLocationHelper.updateCachedCarLocation(this)
        }

        updateNotificationIfChanged("Запис телеметрії в Android Auto")
        if (watchdogJob?.isActive != true) {
            startEcuObdWatchdog()
        }
    }

    private fun onProjectionEnded() {
        isProjectionActive = false

        val app = application as SCrossApplication
        if (app.settingsRepository.settings.value.autoParkingEnabled) {
            ParkingLocationHelper.updateCachedCarLocation(this)
        }
        app.telemetryEngine.setAndroidAutoProjectionActive(false)

        if (app.telemetryEngine.isObdConnectedAndAwake() || app.telemetryEngine.isTripActiveNow()) {
            updateNotificationIfChanged("Фоновий запис поїздки (OBDII)")
            if (watchdogJob?.isActive != true) {
                startEcuObdWatchdog()
            }
        } else {
            shutdownServiceCleanly()
        }
    }

    private fun startEcuObdWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            val app = application as SCrossApplication
            val engine = app.telemetryEngine
            var silentNoTripSec = 0
            var postTripIdleSec = 0

            while (isActive) {
                delay(5_000L)

                val tripActive = engine.isTripActiveNow()
                val obdAwake = engine.isObdConnectedAndAwake()
                val rpm = engine.state.value.rpm

                if (tripActive) {
                    sawActiveTripThisSession = true
                    silentNoTripSec = 0
                    postTripIdleSec = 0
                    if (!isProjectionActive) {
                        updateNotificationIfChanged("Фоновий запис поїздки (OBDII)")
                    }
                }

                if (engine.checkDisconnectedTimeout()) {
                    shutdownServiceCleanly()
                    break
                }

                if (sawActiveTripThisSession && !tripActive) {
                    if (!isProjectionActive && (!obdAwake || rpm == 0)) {
                        postTripIdleSec += 5
                        if (postTripIdleSec >= POST_TRIP_IDLE_SHUTDOWN_SEC) {
                            shutdownServiceCleanly()
                            break
                        }
                    } else {
                        postTripIdleSec = 0
                    }
                } else if (!sawActiveTripThisSession && !tripActive) {
                    if (!isProjectionActive && (!obdAwake || rpm == 0)) {
                        silentNoTripSec += 5
                        if (silentNoTripSec >= ECU_WAKEUP_SILENT_TIMEOUT_SEC) {
                            shutdownServiceCleanly()
                            break
                        }
                    } else {
                        silentNoTripSec = 0
                    }
                }
            }
        }
    }

    private fun updateNotificationIfChanged(contentText: String) {
        if (lastNotificationText == contentText) return
        lastNotificationText = contentText
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager?.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun shutdownServiceCleanly() {
        watchdogJob?.cancel()
        watchdogJob = null

        val app = application as SCrossApplication
        app.csvLogger.flush()
        app.obdManager.stop()

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "S-Cross 48V Телеметрія",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Запис телеметрії та поїздок в Android Auto"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("S-Cross 48V: телеметрія")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_stat_scross)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        isRunning = false
        watchdogJob?.cancel()
        carConnection?.type?.removeObserver(carConnectionObserver)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
