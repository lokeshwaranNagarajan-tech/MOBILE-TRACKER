# Flutter & Manifest-Registered App Components
-keep class io.flutter.** { *; }
-keep class com.example.mobileapp.MainActivity { *; }
-keep class com.example.mobileapp.FakeShutdownActivity { *; }
-keep class com.example.mobileapp.ProtectionForegroundService { *; }
-keep class com.example.mobileapp.FrontPhotoForegroundService { *; }
-keep class com.example.mobileapp.CommandNotificationListener { *; }
-keep class com.example.mobileapp.StatusBarBlockAccessibilityService { *; }
-keep class com.example.mobileapp.BootAndPowerReceiver { *; }
-keep class com.example.mobileapp.HeartbeatAlarmReceiver { *; }
-keep class com.example.mobileapp.SentinelDeviceAdminReceiver { *; }
-keep class com.example.mobileapp.SimStateReceiver { *; }
-keep class com.example.mobileapp.SmsCommandReceiver { *; }
-keep class com.example.mobileapp.OfflineSyncWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-dontwarn com.google.android.play.core.splitcompat.**
-dontwarn com.google.android.play.core.splitinstall.**
-dontwarn com.google.android.play.core.tasks.**

# BiometricPrompt
-keep class androidx.biometric.** { *; }

# OkHttp / Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# WorkManager / Room / App Startup
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.work.Worker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class * extends androidx.room.RoomDatabase {
    <init>();
}
-keep class androidx.work.impl.WorkDatabase { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class * implements androidx.startup.Initializer {
    <init>();
}
-dontwarn androidx.room.paging.**
