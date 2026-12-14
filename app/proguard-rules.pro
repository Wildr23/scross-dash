# Preserve readable stack traces (file names & line numbers)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Support @Keep annotations
-keep class androidx.annotation.Keep
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep *;
}

# Android Auto Car App Library & entry points
-keep class androidx.car.app.** { *; }
-dontwarn androidx.car.app.**
-keep class ua.odesa.scrossdash.auto.** { *; }
-keep class ua.odesa.scrossdash.auto.SCrossCarAppService { *; }
-keep class ua.odesa.scrossdash.auto.SCrossSession { *; }
-keep class ua.odesa.scrossdash.auto.SCrossDashboardScreen { *; }

# Application, Services, and BroadcastReceivers
-keep class ua.odesa.scrossdash.SCrossApplication { *; }
-keep class ua.odesa.scrossdash.service.ObdTelemetryService { *; }
-keep class ua.odesa.scrossdash.receiver.CarBluetoothReceiver { *; }
-keep class ua.odesa.scrossdash.receiver.RefuelActionReceiver { *; }

# Keep hidden Bluetooth reflection target (Suzuki CAR auto-unpair)
-keepclassmembers class android.bluetooth.BluetoothDevice {
    public boolean removeBond();
}

# Keep all telemetry, DB, Supabase, Home Assistant, fuel price, and log data models / DTOs
-keep class ua.odesa.scrossdash.model.** { *; }
-keep class ua.odesa.scrossdash.data.db.** { *; }
-keep class ua.odesa.scrossdash.data.network.** { *; }
-keep class ua.odesa.scrossdash.data.log.** { *; }
-keep class ua.odesa.scrossdash.service.HaSyncResult { *; }
-keep class ua.odesa.scrossdash.service.HomeAssistantSyncClient { *; }

# Keep Kotlin metadata / coroutines essentials
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}
-dontwarn java.lang.invoke.StringConcatFactory
