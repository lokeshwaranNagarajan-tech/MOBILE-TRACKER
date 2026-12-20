# fullAdmin-Only Manifest & Privileged Components
-keep class com.example.mobileapp.FakeShutdownActivity { *; }
-keep class com.example.mobileapp.CommandNotificationListener { *; }
-keep class com.example.mobileapp.StatusBarBlockAccessibilityService { *; }
-keep class com.example.mobileapp.BootAndPowerReceiver { *; }
-keep class com.example.mobileapp.SentinelDeviceAdminReceiver { *; }
-keep class com.example.mobileapp.SimStateReceiver { *; }
-keep class com.example.mobileapp.SmsCommandReceiver { *; }
-keep class com.example.mobileapp.DeviceCommandWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
