# Recovery Sentinel

**Recovery Sentinel** is an owner-consented Flutter + native Android (Kotlin) anti-theft and lost-device recovery system backed by Supabase (PostgreSQL + RLS, Auth Email OTP, Storage, Edge Functions) and a static Leaflet web dashboard.

---

## 1. Project Overview & Dual-Flavor Architecture

The Android application is split into two explicit Gradle product flavors (`flavorDimensions += "mode"` in [`android/app/build.gradle.kts`](android/app/build.gradle.kts)):

| Flavor | `applicationId` | `BuildConfig.IS_FULL_ADMIN` | Source Set | Capabilities |
| :--- | :--- | :--- | :--- | :--- |
| **`playSafe`** | `com.antitheft.tracker` | `false` | `android/app/src/playSafe/` | Consent-based location/telemetry, immutable Widevine Device ID binding, biometric gate, privacy policy disclosure. Zero SMS, Accessibility, NotificationListener, Device Admin, overlay, or background location permissions/components. |
| **`fullAdmin`** | `com.antitheft.tracker.admin` | `true` | `android/app/src/fullAdmin/` | Full anti-theft & offline recovery suite: authorized SMS/RCS triggers, remote web command polling (`device_commands`), 30s live tracking loop, front-camera capture (`device-captures` + email alert), SIM-change/boot/shutdown alerts, Device Admin lock, and Fake Shutdown blackout overlay. |

### Repository Directory Map

```text
mobileapp/
├── lib/
│   └── main.dart                                # Flutter UI, Login/OTP recovery, Features ON/OFF/TEST, Logs
├── android/
│   ├── key.properties.example                   # Template for release signing + optional Supabase props
│   └── app/
│       ├── build.gradle.kts                     # Flavors (playSafe / fullAdmin), BuildConfig, R8, release signing
│       ├── proguard-rules.pro                   # Shared R8 keep rules (WorkManager, Room, Biometric, OkHttp)
│       ├── proguard-rules-fulladmin.pro         # fullAdmin-scoped keep rules for privileged components
│       └── src/
│           ├── main/
│           │   ├── AndroidManifest.xml          # Shared manifest (MainActivity, FGS location/camera, HeartbeatAlarmReceiver)
│           │   └── kotlin/com/example/mobileapp/
│           │       ├── MainActivity.kt          # MethodChannel/EventChannel host, BiometricPrompt, prefs, permission gates
│           │       ├── LocationHelper.kt        # Widevine Device ID, Supabase REST/RPC client, telemetry, offline queue
│           │       ├── OfflineSyncWorker.kt     # WorkManager backoff drainer for queued events & photos
│           │       ├── ProtectionForegroundService.kt  # Foreground service for armed 30s HEARTBEAT
│           │       ├── FrontPhotoForegroundService.kt  # Camera2 single-frame front capture & upload FGS
│           │       └── HeartbeatAlarmReceiver.kt       # Exact 30s AlarmManager wake receiver
│           ├── fullAdmin/
│           │   ├── AndroidManifest.xml          # SMS, background location, overlay, Device Admin, Accessibility, Boot
│           │   ├── res/xml/                     # accessibility_service_config.xml, device_admin_policies.xml
│           │   └── kotlin/com/example/mobileapp/
│           │       ├── FlavorAdminBridge.kt             # fullAdmin bridge (FGS/FakeShutdown/live-track/SMS helpers)
│           │       ├── DeviceCommandPoller.kt           # Polls public.device_commands & routes remote commands
│           │       ├── DeviceCommandWorker.kt           # Periodic 15m WorkManager sync for device_commands
│           │       ├── SmsCommandReceiver.kt            # BROADCAST_SMS receiver gated by trusted contacts
│           │       ├── CommandNotificationListener.kt   # RCS NotificationListener for Google/Samsung Messages
│           │       ├── SimStateReceiver.kt              # SIM slot/state change detector + auto SMS/DB alert
│           │       ├── BootAndPowerReceiver.kt          # POWER_OFF_SMS / POWER_ON_SMS & alarm reset
│           │       ├── FakeShutdownActivity.kt          # 5-min DND blackout screen (triple-tap top-left exit)
│           │       ├── SentinelDeviceAdminReceiver.kt   # DevicePolicyManager.lockNow() admin receiver
│           │       └── StatusBarBlockAccessibilityService.kt # Scoped systemui status-bar guard
│           └── playSafe/
│               ├── AndroidManifest.xml          # Explicitly strips RECEIVE_BOOT_COMPLETED & WorkManager RescheduleReceiver
│               └── kotlin/com/example/mobileapp/
│                   └── FlavorAdminBridge.kt             # Safe no-op stub returning disabled/false for admin-only paths
├── supabase/
│   ├── config.toml                              # Edge Function config (`[functions.send-photo-alert] verify_jwt = false`)
│   └── functions/send-photo-alert/index.ts      # Verifies device_bindings owner and emails photo link via Resend/SMTP
├── supabase_device_bindings.sql                 # Schema, triggers, RPCs, RLS, & Storage policies
├── web_dashboard/
│   └── index.html                               # Static dark-mode OTP + Leaflet live map dashboard
└── docs/
    ├── privacy-policy.html                      # Source page hosted at recovery-sentinel-privacy
    ├── play-protect-appeal.md                   # Signed release verification & developer appeal dossier
    └── SETUP_NEW_LAPTOP.md                      # Fresh Windows 10/11 + WSL2/PowerShell onboarding guide
```

### Flutter <-> Kotlin Bridge

- **`MethodChannel("com.antitheft.tracker/native")`**: Auth (`loginWithSingleGoogleEmail`, `logoutSingleGoogleEmail`, `getBoundEmail`, `startBiometricAccountRecovery`, `verifyBiometricRecoveryOtp`), identity/lock (`getDeviceId`, `authenticateBiometric`), trusted numbers (`getCustomNumbers`, `addCustomNumber`, `removeCustomNumber`), permissions (`getPermissionStates`, `requestPermissionGroup`, `requestPermissionGroupAndWait`), feature state/tests (`getFeatureStates`, `setFakeShutdownEnabled`, `setLocationSharing30sEnabled`, `setPhoneStatusEnabled`, `setFrontCameraEnabled`, `setExtremeOfflinePhotoSmsEnabled`, `runFeatureTest`, `stopIdleTrackingServices`), logs (`getPersistedLogs`, `clearPersistedLogs`), and remote polling (`pollDeviceCommands`).
- **`EventChannel("com.antitheft.tracker/events")`**: Streams native diagnostic events (`APP`, `WEB_CMD`, `SENTINEL_CMD`, `SMS_CMD`, `RCS_CMD`, `SIM_RX`, `PWR_RX`, `BOOT_RX`, `FG_NOW`, `ALARM_30S`, `PHOTO_SYNC`, `FAKE_OFF`) to the Flutter Logs view in real time.

---

## 2. Supabase Database, Storage, RLS & Realtime Architecture

### Core Schema (`supabase_device_bindings.sql`)

| Object | Type | Purpose & Key Details |
| :--- | :--- | :--- |
| `public.device_bindings` | Table | Strict 1-email-to-1-device mapping: `id`, `device_id` (`UNIQUE`, non-empty `WD-...`), `bound_email` (non-empty), `device_model`, `is_active`, `bound_at`, `updated_at`. Unique index `idx_device_bindings_unique_email` on `lower(trim(bound_email))`. |
| `trg_prevent_device_id_mutation` | Trigger | `BEFORE UPDATE` trigger invoking `prevent_device_id_mutation()`; blocks any change to `device_id` and updates `updated_at`. |
| `bind_device_email(p_device_id, p_email, p_device_model)` | RPC (`SECURITY DEFINER`) | Binds `(device_id, bound_email)` or confirms matching owner; rejects conflicts with generic `"This device is already bound to another account."` / `"This email is already bound to another device."` without leaking stored emails. |
| `get_bound_email_for_device(p_device_id)` | RPC (`SECURITY DEFINER`) | Used by Biometric-first *Forgot Mail / Recover Account*; returns `bound_email` and `masked_email` (`ab****yz@domain`) for the device. |
| `public.device_locations` | Table | Telemetry & event log: `id`, `device_id`, `bound_email`, `device_email`, `tag`, `event_type`, `event_reason`, `event_timestamp`, `lat`, `lon`, `maps_url`, `carrier_summary`, `sim_numbers_summary`, `active_sim_count`, `photo_path`, `photo_url`, `created_at`. |
| `device-captures` | Storage Bucket | Public-read JPEG bucket (5 MB limit, `image/jpeg`, `image/jpg`) storing front-camera captures under `<device_id>/<timestamp>_<slug>.jpg`. |
| `send-photo-alert` | Edge Function | Receives `{ to/bound_email, device_id, photo_url, photo_path, maps_url, timestamp, carrier, battery }`, verifies `device_bindings` ownership via `SUPABASE_SERVICE_ROLE_KEY`, and emails the owner via `RESEND_API_KEY` or `SMTP_USER` + `SMTP_PASS`. |

### `public.device_commands` & Why `JWT_AUTHENTICATED` Matters

`DeviceCommandPoller.kt` (in `fullAdmin` only) queries and updates `public.device_commands` over PostgREST using `BuildConfig.SUPABASE_ANON_KEY` plus the device's stored Supabase Auth JWT (if present):

- **Expected Columns:** `id` (`uuid`/key), `device_id` (`text`), `bound_email` (`text`), `user_id` (`uuid`, nullable/optional), `command` (`text`), `payload` (`jsonb`), `status` (`PENDING` | `SENT` | `DONE` | `FAILED`), `created_at` (`timestamptz`), `executed_at` (`timestamptz`), `result` (`jsonb`).
- **Command Check Constraint (`device_commands_command_check`):** Must allow all 7 router commands: `GET_BEAT`, `CAPTURE_PHOTO`, `LOCK_DEVICE`, `FAKE_SHUTDOWN_ON`, `FAKE_SHUTDOWN_OFF`, `START_LIVE_TRACK`, `STOP_LIVE_TRACK`.
- **RLS (`owner_manage_commands_by_email`):** Policies scoped `TO authenticated` checking `lower(trim(bound_email)) = lower(trim(auth.jwt() ->> 'email'))` reject or return empty (`HTTP 200 []`) when the device sends `ANON_KEY_ONLY` (direct `bind_device_email` login without an Auth session). Signing in via **Forgot Mail / Recover Account** (Email OTP + Biometric) stores the 3-part Supabase JWT in `antitheft_device_auth_prefs` so polling runs as `auth=JWT_AUTHENTICATED`.

### Copy-Pasteable SQL Verification & Setup Commands

Run in the Supabase **SQL Editor**:

```sql
-- 1. Verify / create public.device_commands with all 7 supported commands
CREATE TABLE IF NOT EXISTS public.device_commands (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id TEXT NOT NULL,
  bound_email TEXT NOT NULL,
  user_id UUID NULL,
  command TEXT NOT NULL,
  payload JSONB NULL DEFAULT '{}'::jsonb,
  status TEXT NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'SENT', 'DONE', 'FAILED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  executed_at TIMESTAMPTZ NULL,
  result JSONB NULL
);

ALTER TABLE public.device_commands
  DROP CONSTRAINT IF EXISTS device_commands_command_check;

ALTER TABLE public.device_commands
  ADD CONSTRAINT device_commands_command_check
  CHECK (command IN (
    'GET_BEAT',
    'CAPTURE_PHOTO',
    'LOCK_DEVICE',
    'FAKE_SHUTDOWN_ON',
    'FAKE_SHUTDOWN_OFF',
    'START_LIVE_TRACK',
    'STOP_LIVE_TRACK'
  ));

-- Verify active constraints on public.device_commands
SELECT conname, pg_get_constraintdef(oid)
FROM pg_constraint
WHERE conrelid = 'public.device_commands'::regclass;
```

```sql
-- 2. Verify owner RLS on device_commands (authenticated owner by bound_email)
ALTER TABLE public.device_commands ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS owner_manage_commands_by_email ON public.device_commands;
CREATE POLICY owner_manage_commands_by_email ON public.device_commands
  FOR ALL TO authenticated
  USING (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
  )
  WITH CHECK (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
  );
```

```sql
-- 3. Enable Supabase Realtime publication for dashboard/command tables
ALTER PUBLICATION supabase_realtime ADD TABLE public.device_locations;
ALTER PUBLICATION supabase_realtime ADD TABLE public.device_commands;
ALTER PUBLICATION supabase_realtime ADD TABLE public.device_bindings;

-- Confirm published tables
SELECT schemaname, tablename
FROM pg_publication_tables
WHERE pubname = 'supabase_realtime'
ORDER BY tablename;
```

```sql
-- 4. Queue test remote commands & inspect execution lifecycle
INSERT INTO public.device_commands (device_id, bound_email, command, status)
VALUES ('WD-YOUR_DEVICE_ID', 'owner@example.com', 'START_LIVE_TRACK', 'PENDING');

INSERT INTO public.device_commands (device_id, bound_email, command, status)
VALUES ('WD-YOUR_DEVICE_ID', 'owner@example.com', 'STOP_LIVE_TRACK', 'PENDING');

-- Inspect command transitions (PENDING -> SENT -> DONE / FAILED)
SELECT id, device_id, command, status, created_at, executed_at, result
FROM public.device_commands
ORDER BY created_at DESC
LIMIT 20;

-- Inspect recent telemetry & captured photo links
SELECT id, device_id, event_type, event_reason, lat, lon, maps_url,
       carrier_summary, photo_path, photo_url, event_timestamp, created_at
FROM public.device_locations
ORDER BY id DESC
LIMIT 25;

-- Cleanup test commands
DELETE FROM public.device_commands
WHERE device_id = 'WD-YOUR_DEVICE_ID'
  AND status IN ('DONE', 'FAILED');
```

---

## 3. Commands & Telemetry Reference

### Remote Web Commands (`public.device_commands`)

| Command | Handler (`fullAdmin`) | Behavior & `device_locations` Effect | Result Status |
| :--- | :--- | :--- | :--- |
| `GET_BEAT` | `DeviceCommandPoller` | Captures GPS/SIM telemetry and inserts `REMOTE_BEAT` into `device_locations`. | `DONE` / `FAILED` |
| `CAPTURE_PHOTO` | `FrontPhotoForegroundService` | Checks `CAMERA` permission, captures single JPEG, uploads to `device-captures`, inserts `PHOTO_FRONT` with `photo_path` + `photo_url`, calls `send-photo-alert`. | `DONE` (service started) / `FAILED` |
| `LOCK_DEVICE` | `SentinelDeviceAdminReceiver` | Calls `DevicePolicyManager.lockNow()` if Device Admin is active; logs `LOCK_DEVICE`. | `DONE` / `FAILED` (if admin inactive) |
| `FAKE_SHUTDOWN_ON` | `FakeShutdownActivity` | Arms fake shutdown prefs and launches 5-min DND blackout screen; logs `FAKESHUTDOWN_ON`. | `DONE` / `FAILED` |
| `FAKE_SHUTDOWN_OFF` | `FakeShutdownActivity` | Dismisses blackout screen, triggers `lockNow()` if active, logs `FAKE_SHUTDOWN_OFF`. | `DONE` / `FAILED` |
| `START_LIVE_TRACK` | `FlavorAdminBridge.startLiveTracking` | Enables `heartbeat_active` + `live_track_active`, schedules 30s exact alarm, starts `ProtectionForegroundService` (with `alarm_30s_only_*` fallback if backgrounded), records immediate `HEARTBEAT`. | `DONE` |
| `STOP_LIVE_TRACK` | `FlavorAdminBridge.stopLiveTracking` | Disables `heartbeat_active` + `live_track_active`, cancels 30s alarm & active GPS request, stops `ProtectionForegroundService`, records `STOP_THE_BEAT`. | `DONE` |

### Authorized SMS & RCS Triggers (`SmsCommandReceiver` / `CommandNotificationListener`)

Only messages matching owner-added numbers in **Custom Numbers** (`LocationHelper.isCommandSender`) are processed; unknown senders are silently ignored before logging.

| Trigger Text (Case-Insensitive) | Action |
| :--- | :--- |
| `FAKESHUTDOWN ON` | If Fake Shutdown is armed (`fake_shutdown == true`), opens `FakeShutdownActivity` (5 min + DND) and logs `FAKESHUTDOWN_ON`. |
| `FAKESHUTDOWN OFF` | Closes `FakeShutdownActivity`, engages `lockNow()`, logs `FAKE_SHUTDOWN_OFF`. |
| `SEND YOUR BEAT` *(alias: `SEND YOU BEAT`)* | Arms 30s heartbeat alarm + foreground service, sends immediate beat (`SMS_BEAT` / `HEARTBEAT`). |
| `STOP YOUR BEAT` *(alias: `STOP THE BEAT`)* | Stops 30s alarm & foreground service, logs `STOP_THE_BEAT`. |
| `SEND THE PHOTOFRONT` *(alias: `SEND PHOTOFRONT`)* | Starts `FrontPhotoForegroundService`, uploads photo (or queues offline as `SMS_PHOTO` + sends offline SMS/optional `PF:i/N`). |
| `SIM STATUS` *(alias: `SEND SIM`)* | Sends SIM slot/carrier/ICCID/GPS summary SMS and logs `SIM_STATUS`. |

### `device_locations` Event Types

- **Remote & Tracking:** `REMOTE_BEAT`, `HEARTBEAT`, `STOP_THE_BEAT`
- **SMS / RCS Commands:** `SMS_BEAT`, `SMS_PHOTO`, `PHOTO_FRONT`, `FAKESHUTDOWN_ON`, `FAKESHUTDOWN_TEST`, `FAKE_SHUTDOWN_OFF`, `FAKESHUTDOWN_IGNORED`, `SIM_STATUS`, `LOCK_DEVICE`
- **Automatic Hardware Triggers:** `SIM_CHANGE`, `POWER_OFF_SMS` (pre-shutdown), `POWER_ON_SMS` (post-boot)
- **Session / Feature Audit:** `AUTH_LOGIN`, `LOCATION_30S_ARMED`, `FAKE_SHUTDOWN_ARM`, `FRONT_CAMERA_ARM`, `PHONE_STATUS`, `EXTREME_OFFLINE_PHOTO_SMS`

### `SENTINEL_CMD` Logcat Diagnostic Tags

Filter live command polling and offline sync execution via `adb logcat -s SENTINEL_CMD`:

- `CMD_POLLER_FOREGROUND_START` / `CMD_POLLER_FOREGROUND_STOP`: Foreground `MainActivity` 8s command-poll lifecycle.
- `CMD_POLL_START`: Pre-request check showing `device_id`, `bound_email`, and `auth=JWT_AUTHENTICATED` vs `auth=ANON_KEY_ONLY` (never logs raw tokens).
- `CMD_POLL_SKIP`: Early-return reason (`NO_INTERNET`, `UNBOUND_NO_EMAIL`, `EMPTY_DEVICE_ID`).
- `CMD_POLL_HTTP`: HTTP status and `pending=<count>` returned from `public.device_commands`.
- `CMD_AUTH_HINT`: One-time warning when polling runs with `ANON_KEY_ONLY`.
- `CMD_CLAIM_SENT` / `CMD_CLAIM_SKIP`: Atomic `PENDING -> SENT` claim result per command `id`.
- `CMD_EXEC_DONE` / `CMD_EXEC_FAILED`: Final `SENT -> DONE|FAILED` PATCH HTTP code (`patch_http=...`) and compact `result` JSON.
- `LIVE_TRACK_START` / `LIVE_TRACK_STOP`: `START_LIVE_TRACK` / `STOP_LIVE_TRACK` state transitions.
- `CMD_WORKER_RUN` / `CMD_WORKER_RETRY` / `CMD_WORKER_DONE`: Periodic 15m `DeviceCommandWorker` ticks.
- `OFFLINE_SYNC_START` / `OFFLINE_SYNC_RETRY` / `OFFLINE_SYNC_DONE`: `OfflineSyncWorker` queue drains (`KEY_PENDING_PHOTOS_JSON` -> `device-captures` + `KEY_PENDING_EVENTS_JSON` -> `device_locations`).

---

## 4. Web Dashboard Setup (`web_dashboard/`)

[`web_dashboard/index.html`](web_dashboard/index.html) is a zero-build static HTML/JS dashboard powered by `@supabase/supabase-js@2` and Leaflet `1.9.4`:

1. **Configure Credentials:** In `web_dashboard/index.html`, verify `SUPABASE_URL` and `SUPABASE_ANON_KEY` (public publishable anon key only — **never** use `service_role` in client code):
   ```js
   const SUPABASE_URL = "https://<PROJECT_REF>.supabase.co";
   const SUPABASE_ANON_KEY = "<YOUR_SUPABASE_ANON_KEY>";
   ```
2. **Authentication & RLS:** Users sign in with their bound email via 6-digit Supabase Email OTP (`sb.auth.signInWithOtp` -> `sb.auth.verifyOtp`). Row-Level Security restricts `device_bindings` and `device_locations` reads strictly to the authenticated JWT's email.
3. **Live Map, Auto-Refresh & Realtime:** Renders bound devices (with masked `WD-•••••••XXXX` IDs + Show/Copy toggle), interactive OpenStreetMap/Leaflet marker + Google Maps deep links, event history tags, and a 15s auto-refresh loop (and works with `supabase_realtime` if extending the channel listener or dispatching `device_commands` rows from an authenticated session).
4. **Serve Locally or Host Statically:**
   ```powershell
   # Option A: Python static server
   python -m http.server 8080 --directory web_dashboard

   # Option B: Node static server
   npx serve web_dashboard -l 8080
   ```
   Open `http://localhost:8080` in Chrome/Edge, or deploy `web_dashboard/` directly to GitHub Pages, Vercel, or Netlify.

---

## 5. Fresh Setup Summary (Another Laptop)

For the full Windows 10/11 + WSL2/PowerShell step-by-step runbook (including OEM battery/restricted-settings steps), see [`docs/SETUP_NEW_LAPTOP.md`](docs/SETUP_NEW_LAPTOP.md).

```powershell
# 1. Clone repository
git clone https://github.com/lokeshwaranNagarajan-tech/MOBILE-TRACKER.git
cd MOBILE-TRACKER

# 2. Restore gitignored release signing config from template (never commit real passwords or .jks)
Copy-Item android\key.properties.example android\key.properties
# Edit android\key.properties with storeFile, storePassword, keyAlias, keyPassword
# (Optional) Provide SUPABASE_URL / SUPABASE_ANON_KEY via env vars or supabase.url / supabase.anonKey in android\local.properties

# 3. Install packages, analyze, and build both flavors
flutter doctor
flutter pub get
flutter analyze
flutter build apk --release --flavor fullAdmin
flutter build apk --release --flavor playSafe

# 4. Verify signing certificate & SHA-256
Get-FileHash build\app\outputs\flutter-apk\app-fulladmin-release.apk -Algorithm SHA256
apksigner verify --print-certs build\app\outputs\flutter-apk\app-fulladmin-release.apk

# 5. Install on test device (uninstall first if switching debug <-> release signing)
adb -s <DEVICE_SERIAL> install -r --user 0 build\app\outputs\flutter-apk\app-fulladmin-release.apk
adb -s <DEVICE_SERIAL> logcat -s SENTINEL_CMD
```
