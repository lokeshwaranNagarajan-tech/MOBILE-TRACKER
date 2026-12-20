package com.example.mobileapp

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class StatusBarBlockAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // System lock-screen and shade restriction are enforced natively via DevicePolicyManager.lockNow().
        // Do not intercept system windows or inject GLOBAL_ACTION_BACK / navigation actions.
    }

    override fun onInterrupt() {
        // No-op
    }
}
