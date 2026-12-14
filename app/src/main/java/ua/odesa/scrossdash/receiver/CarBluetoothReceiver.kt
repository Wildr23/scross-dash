package ua.odesa.scrossdash.receiver

import android.Manifest
import android.annotation.SuppressLint
import android.app.ForegroundServiceStartNotAllowedException
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import ua.odesa.scrossdash.SCrossApplication
import ua.odesa.scrossdash.service.ObdTelemetryService
import java.lang.reflect.InvocationTargetException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CarBluetoothReceiver : BroadcastReceiver() {

    companion object {
        const val SUZUKI_CAR_MAC = "F8:96:FE:49:7C:42"
        const val AUTO_UNPAIR_COOLDOWN_MS = 30_000L

        @Volatile
        private var lastAutoUnpairAttemptMs: Long = Long.MIN_VALUE

        fun isSuzukiHeadUnit(deviceName: String, deviceMac: String): Boolean {
            return deviceName.equals("Suzuki CAR", ignoreCase = true) ||
                deviceMac.equals(SUZUKI_CAR_MAC, ignoreCase = true)
        }

        fun isTargetCarDevice(deviceName: String, deviceMac: String): Boolean {
            return deviceName.contains("Suzuki", ignoreCase = true) ||
                deviceName.contains("AAWireless", ignoreCase = true) ||
                deviceMac.equals(SUZUKI_CAR_MAC, ignoreCase = true)
        }

        @Synchronized
        fun tryAcquireUnpairSlot(nowMs: Long = System.currentTimeMillis()): Boolean {
            if (lastAutoUnpairAttemptMs != Long.MIN_VALUE &&
                (nowMs - lastAutoUnpairAttemptMs) in 0L until AUTO_UNPAIR_COOLDOWN_MS
            ) {
                return false
            }
            lastAutoUnpairAttemptMs = nowMs
            return true
        }

        @Synchronized
        fun resetUnpairCooldownForTest() {
            lastAutoUnpairAttemptMs = Long.MIN_VALUE
        }

        private fun formatTime(nowMs: Long): String {
            return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))
        }

        private fun hasBluetoothConnectPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        @SuppressLint("MissingPermission")
        fun attemptRemoveBond(
            context: Context,
            device: BluetoothDevice,
            nowMs: Long = System.currentTimeMillis(),
            enforceCooldown: Boolean = true
        ): String? {
            if (enforceCooldown && !tryAcquireUnpairSlot(nowMs)) {
                return null
            }

            val timeStr = formatTime(nowMs)
            val status = if (!hasBluetoothConnectPermission(context)) {
                "$timeStr — Заблоковано системою (One UI)"
            } else {
                try {
                    val result = device.javaClass.getMethod("removeBond").invoke(device) as? Boolean
                    if (result == true) {
                        "$timeStr — Успішно відв'язано"
                    } else {
                        "$timeStr — Заблоковано системою (One UI)"
                    }
                } catch (e: InvocationTargetException) {
                    if (e.cause is SecurityException) {
                        "$timeStr — Заблоковано системою (One UI)"
                    } else {
                        "$timeStr — Заблоковано системою (One UI)"
                    }
                } catch (_: SecurityException) {
                    "$timeStr — Заблоковано системою (One UI)"
                } catch (_: Exception) {
                    "$timeStr — Заблоковано системою (One UI)"
                }
            }

            (context.applicationContext as? SCrossApplication)
                ?.settingsRepository
                ?.saveLastAutoUnpairStatus(status)
            return status
        }

        @SuppressLint("MissingPermission")
        fun testUnpairSuzukiCarNow(context: Context): String {
            val nowMs = System.currentTimeMillis()
            val timeStr = formatTime(nowMs)
            val app = context.applicationContext as? SCrossApplication

            if (!hasBluetoothConnectPermission(context)) {
                val status = "$timeStr — Немає дозволу BLUETOOTH_CONNECT"
                app?.settingsRepository?.saveLastAutoUnpairStatus(status)
                return status
            }

            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val bonded = try {
                bm?.adapter?.bondedDevices?.toList() ?: emptyList()
            } catch (_: SecurityException) {
                emptyList()
            }

            val target = bonded.firstOrNull { dev ->
                val name = try { dev.name ?: "" } catch (_: SecurityException) { "" }
                isSuzukiHeadUnit(name, dev.address ?: "")
            }

            if (target == null) {
                val status = "$timeStr — Suzuki CAR не знайдено у спарених"
                app?.settingsRepository?.saveLastAutoUnpairStatus(status)
                return status
            }

            return attemptRemoveBond(context, target, nowMs = nowMs, enforceCooldown = false)
                ?: "$timeStr — Заблоковано системою (One UI)"
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val deviceName = try { device?.name ?: "" } catch (_: SecurityException) { "" }
        val deviceMac = device?.address ?: ""

        if (!isTargetCarDevice(deviceName, deviceMac)) return

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (!hasBluetoothConnectPermission(context)) return
                val serviceIntent = Intent(context, ObdTelemetryService::class.java).apply {
                    this.action = ObdTelemetryService.ACTION_CAR_BT_CONNECTED
                }
                try {
                    ContextCompat.startForegroundService(context, serviceIntent)
                } catch (_: SecurityException) {
                    // Missing BLUETOOTH_CONNECT or FGS connectedDevice permission
                } catch (e: IllegalStateException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        // Android 12-15 background FGS launch restriction — skip cleanly
                    }
                } catch (_: Exception) {
                }
            }
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                val app = context.applicationContext as? SCrossApplication
                if (device != null &&
                    app?.settingsRepository?.settings?.value?.autoUnpairCarBtOnDisconnect == true &&
                    isSuzukiHeadUnit(deviceName, deviceMac)
                ) {
                    attemptRemoveBond(context, device, enforceCooldown = true)
                }

                if (!ObdTelemetryService.isRunning) return
                val serviceIntent = Intent(context, ObdTelemetryService::class.java).apply {
                    this.action = ObdTelemetryService.ACTION_CAR_BT_DISCONNECTED
                }
                try {
                    if (hasBluetoothConnectPermission(context)) {
                        ContextCompat.startForegroundService(context, serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                } catch (_: SecurityException) {
                } catch (e: IllegalStateException) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        try {
                            context.startService(serviceIntent)
                        } catch (_: Exception) {}
                    }
                } catch (_: Exception) {
                    try {
                        context.startService(serviceIntent)
                    } catch (_: Exception) {}
                }
            }
        }
    }
}
