# Fresh Laptop Setup Guide — Recovery Sentinel

Complete onboarding checklist for setting up **Recovery Sentinel** (`MOBILE-TRACKER`) on a new Windows 10/11 laptop (PowerShell + optional WSL2) without committing signing keys or secrets.

---

## 1. Prerequisites & Toolchain Installation

Install the required tools and verify them before opening the project:

1. **Git:** Install Git for Windows.
2. **Java Development Kit (JDK 17):** Required by Gradle (`JavaVersion.VERSION_17` in `android/app/build.gradle.kts`). Verify with `java -version`.
3. **Flutter SDK (`>= 3.12.2` Dart constraint in `pubspec.yaml`):**
   - Extract Flutter SDK (e.g. `C:\src\flutter`) and add `C:\src\flutter\bin` to `PATH`.
4. **Android Studio / Android SDK & `platform-tools` (`adb`, `apksigner`):**
   - Install Android SDK (`%LOCALAPPDATA%\Android\Sdk`), Android SDK Build-Tools, and Platform-Tools.
   - Add `%LOCALAPPDATA%\Android\Sdk\platform-tools` to `PATH` (or invoke `$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe`).
5. **Verify Environment:**
   ```powershell
   flutter doctor -v
   adb version
   ```
   Accept any pending Android licenses with `flutter doctor --android-licenses`.

*(Optional WSL2 note: If you run builds or Supabase CLI scripts from WSL2, install OpenJDK 17, Flutter Linux SDK, and Android SDK inside WSL2, or use Windows `adb.exe` directly for USB-attached phones since WSL2 does not expose USB ADB devices directly without `usbipd`.)*

---

## 2. Clone Repository & Privacy Docs Reference

```powershell
git clone https://github.com/lokeshwaranNagarajan-tech/MOBILE-TRACKER.git
cd MOBILE-TRACKER
```

- Live Privacy Policy URL configured in `lib/main.dart` (`kPrivacyPolicyUrl`):
  `https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html`
- Source HTML in this repo: [`docs/privacy-policy.html`](privacy-policy.html). Only clone or push `recovery-sentinel-privacy` if you plan to update the hosted GitHub Pages policy.

---

## 3. Restore Gitignored Local Config & Signing Files

`.gitignore` excludes `android/key.properties`, `android/local.properties`, `local.properties`, `*.jks`, `*.keystore`, `.env`, and `.env.*`. Recreate them locally on the new laptop:

### A. Android Local SDK Paths (`android/local.properties`)
Running `flutter pub get` / `flutter build` usually auto-generates `android/local.properties`, or create it manually:
```properties
sdk.dir=C:\\Users\\<YOUR_USER>\\AppData\\Local\\Android\\Sdk
flutter.sdk=C:\\src\\flutter
```

### B. Supabase Configuration (`BuildConfig.SUPABASE_URL` & `BuildConfig.SUPABASE_ANON_KEY`)
`android/app/build.gradle.kts` (`resolveConfigSecret`) reads `supabase.url` / `supabase.anonKey` (or env vars `SUPABASE_URL` / `SUPABASE_ANON_KEY`) in this precedence order:
1. Environment variables: `SUPABASE_URL`, `SUPABASE_ANON_KEY`
2. `android/key.properties`: `supabase.url`, `supabase.anonKey`
3. `android/local.properties`: `supabase.url`, `supabase.anonKey`

**PowerShell session example (recommended if not adding to `local.properties`):**
```powershell
$env:SUPABASE_URL = "https://<PROJECT_REF>.supabase.co"
$env:SUPABASE_ANON_KEY = "<YOUR_SUPABASE_ANON_KEY>"
```
Never store `SUPABASE_SERVICE_ROLE_KEY` in Android configs or `web_dashboard/index.html`.

### C. Release Keystore & `android/key.properties`
1. Copy the template:
   ```powershell
   Copy-Item android\key.properties.example android\key.properties
   ```
2. **If migrating the existing release identity:** Copy your backed-up `.jks` keystore securely into `android/app/` (e.g., `android/app/upload-keystore.jks`) so APK signatures match existing installs (`signingConfigs.release`).
3. **If creating a brand-new local keystore:**
   ```powershell
   keytool -genkey -v -keystore android\app\release-keystore.jks -keyalg RSA -keysize 2048 -validity 10000 -alias recovery_sentinel_key
   ```
4. Update `android/key.properties` (`storeFile` is resolved relative to `android/app/`, so use only the filename inside `android/app/`):
   ```properties
   storePassword=<YOUR_STORE_PASSWORD>
   keyPassword=<YOUR_KEY_PASSWORD>
   keyAlias=<YOUR_KEY_ALIAS>
   storeFile=<YOUR_KEYSTORE_FILENAME>.jks
   ```
5. Confirm secrets are ignored by Git:
   ```powershell
   git check-ignore -v android\key.properties android\local.properties android\app\*.jks
   ```

### D. Edge Function Secrets (`send-photo-alert`) — Optional Backend Step
If deploying `supabase/functions/send-photo-alert/index.ts` from this laptop:
```powershell
supabase secrets set RESEND_API_KEY=<YOUR_RESEND_KEY> MAIL_FROM="Recovery Sentinel <onboarding@resend.dev>" --project-ref <PROJECT_REF>
# Or Gmail SMTP:
# supabase secrets set SMTP_HOST=smtp.gmail.com SMTP_PORT=465 SMTP_USER=<EMAIL> SMTP_PASS=<APP_PASSWORD> --project-ref <PROJECT_REF>
supabase functions deploy send-photo-alert --project-ref <PROJECT_REF>
```

---

## 4. Build & Verify Both Flavors

```powershell
flutter pub get
flutter analyze

# Build fullAdmin (com.antitheft.tracker.admin)
flutter build apk --release --flavor fullAdmin

# Build playSafe (com.antitheft.tracker)
flutter build apk --release --flavor playSafe
```

### Verify Artifact SHA-256 & Release Signature

```powershell
Get-FileHash build\app\outputs\flutter-apk\app-fulladmin-release.apk -Algorithm SHA256
Get-FileHash build\app\outputs\flutter-apk\app-playsafe-release.apk -Algorithm SHA256

$apksigner = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools\*\apksigner.bat" |
  Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName
& $apksigner verify --print-certs build\app\outputs\flutter-apk\app-fulladmin-release.apk
& $apksigner verify --print-certs build\app\outputs\flutter-apk\app-playsafe-release.apk
```
Confirm the signer DN and SHA-256 digest match your release keystore (not `CN=Android Debug`).

---

## 5. Sideloading, Device Admin & OEM Setup (`fullAdmin`)

### Installing on an Attached Device
If an older debug build or differently signed APK is already installed, ADB raises `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Uninstall first (note: if Device Admin is enabled, deactivate *Recovery Sentinel Device Lock* in Android *Settings → Security → Device admin apps* before uninstalling):

```powershell
adb devices -l
# Uninstall only if changing signing certificates (debug <-> release):
# adb -s <DEVICE_SERIAL> uninstall com.antitheft.tracker.admin

adb -s <DEVICE_SERIAL> install -r --user 0 build\app\outputs\flutter-apk\app-fulladmin-release.apk
```

### Android 13+ Restricted Settings & OEM Checklist
When sideloading `fullAdmin` outside Google Play, Android 13–16 disables *Accessibility* and *Notification Listener* toggles until you allow restricted settings:
- **UI method (Samsung One UI / Pixel / generic):** Open **Settings → Apps → Recovery Sentinel → ⋮ (top-right menu) → Allow restricted settings** (confirm PIN/fingerprint).
- **Optional ADB grant for test lab phones:**
  ```powershell
  adb -s <DEVICE_SERIAL> shell appops set com.antitheft.tracker.admin ACCESS_RESTRICTED_SETTINGS allow
  ```
- **Post-install checklist on device:**
  1. Review first-run disclosure and sign in via Email OTP recovery (*Forgot Mail / Recover Account*) or account binding + `BiometricPrompt`.
  2. Add owner-trusted contact numbers under **Custom Numbers** on Home.
  3. Enable desired cards in **Features** (`ON` triggers sequential disclosures/permissions for SMS, Location/Background Location, Accessibility, Notification Listener, Overlay/DND, Device Admin, Battery Optimization exemption).
  4. Verify live command polling in PowerShell:
     ```powershell
     adb -s <DEVICE_SERIAL> logcat -s SENTINEL_CMD
     ```

---

## 6. Troubleshooting

| Symptom / Log | Cause | Resolution |
| :--- | :--- | :--- |
| `CMD_POLL_HTTP [status=200 \| pending=0 \| auth=ANON_KEY_ONLY]` or `CMD_AUTH_HINT` | App logged in via `bind_device_email` only; no 3-part Supabase JWT saved, so `owner_manage_commands_by_email` (`TO authenticated`) hides rows. | Sign out in app and sign back in via **Forgot Mail / Recover Account** (6-digit Email OTP + Biometric) so `auth=JWT_AUTHENTICATED` is active. |
| `CMD_POLL_SKIP [reason=UNBOUND_NO_EMAIL]` | App is signed out locally (`bound_email` empty). | Sign in on the device; polling starts automatically upon sign-in. |
| SQL error inserting into `device_commands` (`violates check constraint "device_commands_command_check"`) | Table constraint does not yet include `START_LIVE_TRACK` or `STOP_LIVE_TRACK`. | Run the `ALTER TABLE public.device_commands` constraint migration in `README.md` Section 2. |
| `CAPTURE_PHOTO` returns `FAILED` with `ForegroundServiceStartNotAllowedException` | Android 12–16 blocked camera FGS launch while app was backgrounded and Battery Optimization restricted the app. | Enable **Unrestricted** battery mode for Recovery Sentinel (`battery_optimization` permission prompt) or execute while foregrounded/SMS-triggered. |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | Existing APK on phone was signed with a different certificate (e.g., debug key vs `upload-keystore.jks`). | Deactivate Device Admin if active, run `adb -s <SERIAL> uninstall com.antitheft.tracker.admin`, then reinstall the release APK. |
| `EMAIL_SKIPPED(HTTP_500)` / email not delivered on `PHOTO_FRONT` | `send-photo-alert` Edge Function is missing `RESEND_API_KEY` or `SMTP_USER`/`SMTP_PASS`, or isn't deployed. | Set secrets and deploy `supabase/functions/send-photo-alert` as shown in Section 3D. |
