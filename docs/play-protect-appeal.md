# Google Play Protect Developer Appeal & Review Package — Recovery Sentinel

## 1. Release Artifact Details
- **Application Name:** Recovery Sentinel
- **Package Name (`applicationId`):** `com.antitheft.tracker.admin`
- **Build Flavor / Variant:** `fullAdmin` (`fullAdminRelease`)
- **Version:** `0.1.0` (`versionCode: 1`, `minSdkVersion: 24`, `targetSdkVersion: 36`)
- **Release APK SHA-256:** `9DC718EC02F33D285B9AA1A6791E5623561FD406DE837ECD74234C4F468726A6` (`50,196,246` bytes)
- **Signing Scheme:** APK Signature Scheme v2 (`RSA 2048-bit`)
- **Signing Certificate Subject:** `CN=lokeshwaran, OU=student, O=student, L=vellore, ST=tamilnadu, C=IN`
- **Signing Certificate SHA-256:** `f7cac23a00badad14e15821b7e18dcb650577ac4ff9c41e2e686f3a4606f7569`
- **Signing Certificate SHA-1:** `63b34f11c6a437bfaa950133378d99ae510c1ac7`
- **Privacy Policy URL (Live HTTPS):** https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html *(source: `docs/privacy-policy.html`)*

---

## 2. Reported Play Protect Warning / Block Message
> **"App blocked to protect your device — risk of identity theft or financial fraud"**

*(Observed when sideloading the newly signed release certificate on test Android 13–16 devices outside Google Play.)*

---

## 3. Legitimate Anti-Theft Purpose
Recovery Sentinel (`com.antitheft.tracker.admin`) is a user-consented anti-theft and offline lost-device recovery tool installed and configured directly by the device owner on their own phones. It provides encrypted cloud telemetry plus trusted-contact SMS fallback when a lost or stolen device lacks internet access, has its SIM swapped, or is powered off/restarted.

*(A reduced-permission `playSafe` flavor — `com.antitheft.tracker` — without SMS, Notification Listener, Accessibility, Overlay, or Background Location is also maintained for standard Play Store tracks.)*

---

## 4. Security & Privacy Safeguards Verified in Code
1. **Zero Passive Data Collection & Zero Hardcoded Targets:**
   - All anti-theft features (`Fake Shutdown`, `30s Location Sharing`, `Front Camera Capture`, `SIM & Phone Status`, `Extreme Offline Photo SMS`) default to **OFF (`INACTIVE`)**.
   - There are **zero hardcoded developer phone numbers** in the app. Commands and alerts apply only to trusted contacts explicitly added by the authenticated device owner.
2. **Pre-Authorization Sender Filtering:**
   - `SmsCommandReceiver` (`RECEIVE_SMS`) and `CommandNotificationListener` (`NotificationListenerService`, restricted solely to `com.google.android.apps.messaging` and `com.samsung.android.messaging`) validate `LocationHelper.isCommandSender()` **before** logging or executing any action. Messages from unknown/non-trusted senders (including bank/OTP alerts) are discarded immediately and never logged or uploaded.
3. **Per-Capability Prominent Disclosures & Deferred Device ID:**
   - Hardware Device ID generation (`MediaDrm` + `Settings.Secure.ANDROID_ID`) is deferred on first run until the user reviews and accepts the Device Identifier disclosure.
   - Each sensitive permission group (`accessibility`, `overlay_dnd`, `device_admin`, `sms`, `notification_listener`, `background_location`, `camera`, `phone`) presents a blocking, capability-specific Prominent Disclosure (including the exact `"even when the app is closed or not in use"` language for background location and uninstall deactivation instructions for Device Admin) immediately before opening the system prompt or Settings screen.
4. **Non-Deceptive Device Lock Behavior:**
   - `FakeShutdownActivity` does not use `excludeFromRecents`, launcher-icon hiding (`setComponentEnabledSetting`), `HOME`/`BACK`/`APP_SWITCH` key hijacking, or background task-relaunch loops. Screen locking uses native `DevicePolicyManager.lockNow()` (`SentinelDeviceAdminReceiver`), and users can exit via a triple-tap in the top-left corner, authorized `FAKESHUTDOWN OFF` SMS, or toggling the feature `OFF`.
   - `StatusBarBlockAccessibilityService` has `canRetrieveWindowContent = false`, is scoped strictly to `com.android.systemui`, and performs zero screen/password/keystroke scraping.
5. **Clean Dependencies & Encrypted Transport:**
   - Zero dynamic code loading (`DexClassLoader`/`PathClassLoader`), zero shell/root execution (`Runtime.exec`/`ProcessBuilder`), zero ad SDKs, and zero analytics trackers.
   - All backend communication uses HTTPS TLS to Supabase (`device_bindings`, `device_locations`, `device-captures`, `/functions/v1/send-photo-alert`) enforced by PostgreSQL Row-Level Security (RLS) scoped to the authenticated owner's verified email.

---

## 5. Step-by-Step Reviewer Test Notes
1. **Launch & Disclosure:** Launch `Recovery Sentinel` (`com.antitheft.tracker.admin`). On first run, the login screen withholds hardware Device ID generation until you tap `CONSENT` or `CONTINUE` and review the *Device Identifier & Account Binding Disclosure*.
2. **Owner Authentication:** Enter a test email (verified via Supabase `bind_device_email` and local `BiometricPrompt` pattern/PIN/fingerprint).
3. **Trusted Contact Setup:** On the *Home* tab, add a controlled test phone number under *Custom Numbers*.
4. **Sequential Arming & Disclosures:** Open the *Features* tab and tap `ON` on any card (`Fake Shutdown`, `30s Location Sharing`, `Front Camera Capture`, `SIM & Phone Status`). Observe that each capability presents its prominent disclosure dialog prior to its Android runtime/settings prompt, and reverts cleanly to `INACTIVE` if declined.
5. **Controlled Feature Verification:**
   - Tap `TEST` on *Fake Shutdown* (or send `FAKESHUTDOWN ON` from the trusted number when armed) to observe the blackout lockscreen, then triple-tap the top-left corner (or send `FAKESHUTDOWN OFF`) to exit cleanly.
   - Send `SEND YOUR BEAT` from the trusted number to verify a location beat + Supabase insert, and `STOP THE BEAT` to stop immediately.
   - Send `SEND THE PHOTOFRONT` or `SIM STATUS` from the trusted number to verify authorized-only command execution.
6. **Clean Uninstall Check:** Toggle *Fake Shutdown* `OFF` (or deactivate *Recovery Sentinel Device Lock* in Android *Settings → Security → Device admin apps*) and uninstall cleanly.

---

## 6. Submission & Managed Distribution Checklist
- **Play Protect Appeal Form:** Submit the APK (`SHA-256: 9DC718EC02F33D285B9AA1A6791E5623561FD406DE837ECD74234C4F468726A6`), signing certificate SHA-256 (`f7cac23a00badad14e15821b7e18dcb650577ac4ff9c41e2e686f3a4606f7569`), live Privacy Policy URL (`https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html`), and the justification/test notes above.
- **Alternative Without Sideload Friction:** Distribute via **Google Play Internal App Sharing** / **Closed Testing** (`playSafe` for public Play Store tracks, or **Managed Google Play / EMM / MDM** private app publishing for controlled enterprise/demo fleets using `fullAdmin`).
