package com.example.mobileapp

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class FakeShutdownActivity : ComponentActivity() {

    companion object {
        const val ACTION_FAKE_SHUTDOWN_OFF = "com.antitheft.tracker.FAKE_SHUTDOWN_OFF"
        const val EXTRA_DURATION_MS = "extra_duration_ms"
        const val DEFAULT_DURATION_MS = 5 * 60 * 1000L

        private const val EXTRA_RELOCK = "extra_relock"
        private const val EXIT_CORNER_SIZE_PX = 180f // Top-left hidden exit zone
        private const val TRIPLE_TAP_WINDOW_MS = 900L
        private const val REQUIRED_TAPS = 3

        @Volatile
        var isActive: Boolean = false
            private set

        fun start(context: Context, durationMs: Long = DEFAULT_DURATION_MS) {
            val intent = Intent(context, FakeShutdownActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
                putExtra(EXTRA_DURATION_MS, durationMs)
            }
            context.startActivity(intent)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var previousInterruptionFilter: Int? = null
    private var dndAppliedByUs = false
    private var isExiting = false
    private var durationMs = DEFAULT_DURATION_MS
    private var isExitReceiverRegistered = false

    private var tapCount = 0
    private var firstTapTimeMs = 0L

    private val offCommandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_FAKE_SHUTDOWN_OFF) {
                exitFakeShutdown("REMOTE_OR_UI_OFF")
            }
        }
    }

    private val autoRestoreRunnable = Runnable {
        exitFakeShutdown("AUTO_TIMEOUT")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        durationMs = intent.getLongExtra(EXTRA_DURATION_MS, DEFAULT_DURATION_MS)
        isActive = true
        MainActivity.setFakeShutdownOverlayRunning(applicationContext, true)
        MainActivity.setFakeShutdownUnlockRequired(applicationContext, true)

        configureLockScreenFlags()
        applyImmersiveBlackScreen()
        enableDoNotDisturb()

        val rootView = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
            isClickable = true
            isFocusable = true
            setOnTouchListener { _, event ->
                handleTouch(event)
                true
            }
        }
        setContentView(rootView)

        registerExitReceiver()
        scheduleAutoRestore()
        handler.post {
            SentinelDeviceAdminReceiver.lockNowIfActive(applicationContext)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val isRelock = intent.getBooleanExtra(EXTRA_RELOCK, false)
        if (!isRelock) {
            durationMs = intent.getLongExtra(EXTRA_DURATION_MS, DEFAULT_DURATION_MS)
            scheduleAutoRestore()
            MainActivity.setFakeShutdownUnlockRequired(applicationContext, true)
            handler.post {
                SentinelDeviceAdminReceiver.lockNowIfActive(applicationContext)
            }
        }
        isExiting = false
        isActive = true
        applyImmersiveBlackScreen()
        enableDoNotDisturb()
    }

    override fun onResume() {
        super.onResume()
        if (!isExiting) {
            isActive = true
            applyImmersiveBlackScreen()
            enableDoNotDisturb()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isExiting) {
            applyImmersiveBlackScreen()
        }
    }

    override fun onDestroy() {
        isExiting = true
        isActive = false
        MainActivity.setFakeShutdownOverlayRunning(applicationContext, false)
        handler.removeCallbacks(autoRestoreRunnable)
        restoreDoNotDisturb()
        unregisterExitReceiver()
        super.onDestroy()
    }

    private fun registerExitReceiver() {
        if (isExitReceiverRegistered) return
        val filter = IntentFilter(ACTION_FAKE_SHUTDOWN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(offCommandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(offCommandReceiver, filter)
        }
        isExitReceiverRegistered = true
    }

    private fun unregisterExitReceiver() {
        if (!isExitReceiverRegistered) return
        try {
            unregisterReceiver(offCommandReceiver)
        } catch (_: Exception) {
        } finally {
            isExitReceiverRegistered = false
        }
    }

    private fun configureLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        }
    }

    private fun applyImmersiveBlackScreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attrs = window.attributes
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun handleTouch(event: MotionEvent) {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return

        // Hidden exit: triple-tap inside the top-left corner within TRIPLE_TAP_WINDOW_MS
        val inTopLeftCorner = event.x <= EXIT_CORNER_SIZE_PX && event.y <= EXIT_CORNER_SIZE_PX
        if (!inTopLeftCorner) {
            tapCount = 0
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (tapCount == 0 || (now - firstTapTimeMs) > TRIPLE_TAP_WINDOW_MS) {
            tapCount = 1
            firstTapTimeMs = now
        } else {
            tapCount++
            if (tapCount >= REQUIRED_TAPS) {
                tapCount = 0
                exitFakeShutdown("HIDDEN_TRIPLE_TAP")
            }
        }
    }

    private fun scheduleAutoRestore() {
        handler.removeCallbacks(autoRestoreRunnable)
        handler.postDelayed(autoRestoreRunnable, durationMs)
    }

    private fun enableDoNotDisturb() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
            try {
                if (!dndAppliedByUs) {
                    previousInterruptionFilter = nm.currentInterruptionFilter
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
                    dndAppliedByUs = true
                }
            } catch (_: SecurityException) {
            }
        }
    }

    private fun restoreDoNotDisturb() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
            if (dndAppliedByUs) {
                try {
                    val targetFilter =
                        previousInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
                    nm.setInterruptionFilter(targetFilter)
                } catch (_: SecurityException) {
                } finally {
                    dndAppliedByUs = false
                    previousInterruptionFilter = null
                }
            }
        }
    }

    fun exitFakeShutdown(reason: String = "MANUAL_EXIT") {
        if (isExiting) return
        isExiting = true
        isActive = false
        val appContext = applicationContext
        MainActivity.setFakeShutdownOverlayRunning(appContext, false)
        MainActivity.setFakeShutdownUnlockRequired(appContext, true)
        val entry = "[${System.currentTimeMillis()}] Fake Shutdown ended ($reason)"
        MainActivity.appendPersistedLog(appContext, entry)
        MainActivity.emitEvent(entry, "FAKE_OFF")
        if (reason != "REMOTE_OR_UI_OFF") {
            LocationHelper.ioExecutor.execute {
                LocationHelper.recordAndSyncEvent(
                    appContext,
                    "FAKE_SHUTDOWN_OFF",
                    "Fake Shutdown ended ($reason)"
                )
            }
        }
        handler.removeCallbacks(autoRestoreRunnable)
        restoreDoNotDisturb()
        SentinelDeviceAdminReceiver.lockNowIfActive(appContext)
        finishAndRemoveTask()
    }
}   