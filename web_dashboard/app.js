(function () {
  "use strict";

  const CFG = window.SENTINEL_CONFIG || {};
  const SUPABASE_URL = String(CFG.SUPABASE_URL || "").trim();
  const SUPABASE_ANON_KEY = String(CFG.SUPABASE_ANON_KEY || "").trim();
  const PRIVACY_POLICY_URL = String(
    CFG.PRIVACY_POLICY_URL ||
      "https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html"
  );
  const AUTO_REFRESH_MS = Number(CFG.AUTO_REFRESH_MS) || 15000;
  const PAGE_SIZE = Number(CFG.PAGE_SIZE) || 50;
  const COMMANDS_LIMIT = Number(CFG.COMMANDS_LIMIT) || 25;
  const OTP_RESEND_COOLDOWN_SEC = Number(CFG.OTP_RESEND_COOLDOWN_SEC) || 60;
  const STUCK_PENDING_MS = Number(CFG.STUCK_PENDING_MS) || 45000;
  const SMS_PHONE_STORAGE_KEY = "sentinel_sms_target_phone";

  const COMMAND_META = Object.freeze({
    GET_BEAT: {
      label: "GET_BEAT",
      title: "Get Location Beat",
      confirm: false,
    },
    START_LIVE_TRACK: {
      label: "START_LIVE_TRACK",
      title: "Start 30s Live Tracking",
      confirm: false,
    },
    STOP_LIVE_TRACK: {
      label: "STOP_LIVE_TRACK",
      title: "Stop Live Tracking",
      confirm: false,
    },
    CAPTURE_PHOTO: {
      label: "CAPTURE_PHOTO",
      title: "Capture Front Photo",
      confirm: false,
    },
    LOCK_DEVICE: {
      label: "LOCK_DEVICE",
      title: "Lock Device Screen",
      confirm: true,
      confirmTitle: "Lock Device Immediately?",
      confirmBody:
        "This sends LOCK_DEVICE to your phone and calls DevicePolicyManager.lockNow() (requires Device Admin enabled on the phone).",
      confirmBtn: "Lock Device",
    },
    FAKE_SHUTDOWN_ON: {
      label: "FAKE_SHUTDOWN_ON",
      title: "Enable Fake Shutdown",
      confirm: true,
      confirmTitle: "Trigger 5-Minute Fake Shutdown?",
      confirmBody:
        "This activates the full-screen black lock screen and temporarily enables Do Not Disturb for 5 minutes. You can exit by sending FAKE_SHUTDOWN_OFF, triple-tapping top-left corner, or waiting 5 minutes.",
      confirmBtn: "Enable Blackout",
    },
    FAKE_SHUTDOWN_OFF: {
      label: "FAKE_SHUTDOWN_OFF",
      title: "Disable Fake Shutdown",
      confirm: false,
    },
  });

  const SMS_TRIGGERS = Object.freeze([
    {
      cmd: "SEND YOUR BEAT",
      desc: "Starts 30s heartbeat tracking (GPS + carrier SMS alerts) and immediately replies with location.",
    },
    {
      cmd: "STOP THE BEAT",
      desc: "Stops the 30s heartbeat loop and foreground tracking service immediately.",
    },
    {
      cmd: "SEND THE PHOTOFRONT",
      desc: "Captures a front camera snapshot, uploads when online, or queues + optionally sends PF:i/N offline SMS.",
    },
    {
      cmd: "FAKESHUTDOWN ON",
      desc: "Opens the 5-minute DND blackout lock screen (requires Fake Shutdown armed ON in Features).",
    },
    {
      cmd: "FAKESHUTDOWN OFF",
      desc: "Dismisses the Fake Shutdown screen and engages device lock.",
    },
    {
      cmd: "SIM STATUS",
      desc: "Replies with battery %, active SIM slots, operator names, ICCID suffix, roaming state, and GPS link.",
    },
  ]);

  const MAP_LAYERS = Object.freeze({
    dark: {
      url: "https://{s}.basemaps.cartocdn.com/dark_all/{z}/{x}/{y}{r}.png",
      attribution: "&copy; OpenStreetMap &copy; CARTO",
      maxZoom: 20,
    },
    osm: {
      url: "https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png",
      attribution: "&copy; OpenStreetMap contributors",
      maxZoom: 19,
    },
    sat: {
      url: "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}",
      attribution: "Tiles &copy; Esri",
      maxZoom: 19,
    },
  });

  // -------- State --------
  const state = {
    sb: null,
    session: null,
    pendingEmail: "",
    resendTimer: null,
    resendRemaining: 0,

    boundDevices: [],
    selectedDeviceId: null,
    revealedIds: new Set(),

    locations: [],
    hasMoreLocations: false,
    loadingLocations: false,
    commands: [],
    loadingCommands: false,
    photos: [],

    activeTab: "overview",
    filterCategory: "all",
    filterDateRange: "all",
    searchQuery: "",

    map: null,
    activeLayerKey: "dark",
    tileLayer: null,
    trailPolyline: null,
    trailMarkersLayer: null,
    latestMarker: null,
    markersByRowId: new Map(),

    realtimeChannel: null,
    realtimeStatus: "CONNECTING",
    autoRefreshTimer: null,
    clockTicker: null,
    lastSyncAt: null,

    pendingConfirmCmd: null,
    lightboxIndex: -1,
    pfBlobUrl: null,
  };

  // -------- DOM Helper --------
  const $ = (id) => document.getElementById(id);

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function safeHttpUrl(url) {
    if (!url || typeof url !== "string") return "";
    const trimmed = url.trim();
    if (/^https?:\/\//i.test(trimmed)) return trimmed;
    return "";
  }

  function maskDeviceId(id) {
    if (!id) return "Unknown";
    if (id.length <= 8) return "••••••••";
    const prefix = id.startsWith("WD-") ? "WD-" : id.slice(0, 3);
    return prefix + "•••••••" + id.slice(-4);
  }

  function formatTime(iso) {
    if (!iso) return "Unknown time";
    const d = new Date(iso);
    return Number.isNaN(d.getTime()) ? String(iso) : d.toLocaleString();
  }

  function formatRelativeTime(iso) {
    if (!iso) return "—";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return String(iso);
    const diffSec = Math.max(0, Math.floor((Date.now() - d.getTime()) / 1000));
    if (diffSec < 10) return "Just now";
    if (diffSec < 60) return `${diffSec}s ago`;
    const diffMin = Math.floor(diffSec / 60);
    if (diffMin < 60) return `${diffMin}m ago`;
    const diffHr = Math.floor(diffMin / 60);
    if (diffHr < 24) return `${diffHr}h ago`;
    const diffDay = Math.floor(diffHr / 24);
    return `${diffDay}d ago`;
  }

  function getEventTag(row) {
    return String(row?.event_type || row?.tag || "EVENT").trim();
  }

  function extractPhotoUrl(row) {
    const direct = safeHttpUrl(row?.photo_url);
    if (direct) return direct;
    const reason = String(row?.event_reason || "");
    const m = reason.match(/View:\s*(https?:\/\/\S+)/i);
    return m ? safeHttpUrl(m[1]) : "";
  }

  function extractBatteryPct(row) {
    if (typeof row?.battery_pct === "number" && Number.isFinite(row.battery_pct)) {
      return `${row.battery_pct}%`;
    }
    const reason = String(row?.event_reason || "");
    const m = reason.match(/\bBat:(\d{1,3}%)/i);
    return m ? m[1] : "";
  }

  function eventCategory(row) {
    const upper = getEventTag(row).toUpperCase();
    if (extractPhotoUrl(row) || upper.includes("PHOTO")) return "photos";
    if (upper.includes("SIM") || upper.includes("POWER_") || upper.includes("PHONE_STATUS")) return "sim";
    if (upper.includes("FAKE") || upper.includes("LOCK")) return "lock";
    if (upper.includes("REMOTE_BEAT") || upper.includes("WEB_CMD") || String(row?.event_reason || "").includes("Remote web command")) {
      return "remote";
    }
    if (upper.includes("HEARTBEAT") || upper.includes("BEAT") || upper.includes("LOCATION")) return "gps";
    return "all";
  }

  function tagBadgeClass(tag) {
    const u = String(tag || "").toUpperCase();
    if (u.includes("POWER_OFF") || u.includes("SIM_CHANGE") || u.includes("LOCK_DEVICE") || u.includes("FAILED")) {
      return "pill-red";
    }
    if (u.includes("STOP") || u.includes("IGNORED") || u.includes("SENT")) return "pill-amber";
    if (u.includes("PHOTO")) return "pill-purple";
    if (u.includes("HEARTBEAT") || u.includes("POWER_ON") || u.includes("DONE") || u.includes("AUTH_LOGIN")) {
      return "pill-green";
    }
    return "pill-cyan";
  }

  function markerColor(tag) {
    const cls = tagBadgeClass(tag);
    if (cls === "pill-red") return "#ff5252";
    if (cls === "pill-amber") return "#ffab40";
    if (cls === "pill-purple") return "#b388ff";
    if (cls === "pill-green") return "#00e676";
    return "#00e5ff";
  }

  function mapsLinkForRow(row) {
    const explicit = safeHttpUrl(row?.maps_url);
    if (explicit) return explicit;
    if (typeof row?.lat === "number" && typeof row?.lon === "number") {
      return `https://maps.google.com/?q=${row.lat},${row.lon}`;
    }
    return "";
  }

  function showToast(msg, kind = "info") {
    const container = $("toast-container");
    const el = document.createElement("div");
    el.className = `toast ${kind === "ok" ? "toast-ok" : kind === "error" ? "toast-error" : kind === "warn" ? "toast-warn" : ""}`;
    el.textContent = msg;
    container.appendChild(el);
    setTimeout(() => {
      el.remove();
    }, 3400);
  }

  function showBanner(elId, msg, kind = "error") {
    const el = $(elId);
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    const base = elId === "auth-status" ? "status-banner" : "status-banner inline";
    el.className = `${base} status-${kind}`;
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  async function copyText(text, successMsg = "Copied to clipboard") {
    try {
      await navigator.clipboard.writeText(text);
      showToast(successMsg, "ok");
    } catch {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      try {
        document.execCommand("copy");
        showToast(successMsg, "ok");
      } catch {
        showToast("Unable to copy automatically", "warn");
      } finally {
        ta.remove();
      }
    }
  }

  // -------- Auth Flow --------
  function startResendCooldown() {
    clearInterval(state.resendTimer);
    state.resendRemaining = OTP_RESEND_COOLDOWN_SEC;
    const btn = $("btn-resend-otp");
    const tick = () => {
      if (state.resendRemaining <= 0) {
        clearInterval(state.resendTimer);
        state.resendTimer = null;
        btn.disabled = false;
        btn.textContent = "Resend OTP";
        return;
      }
      btn.disabled = true;
      btn.textContent = `Resend (${state.resendRemaining}s)`;
      state.resendRemaining -= 1;
    };
    tick();
    state.resendTimer = setInterval(tick, 1000);
  }

  async function sendOtp(isResend = false) {
    showBanner("auth-status", "");
    const email = isResend
      ? state.pendingEmail
      : $("login-email").value.trim().toLowerCase();

    if (!email || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
      showBanner("auth-status", "Enter a valid registered Google email address.", "error");
      return;
    }
    const btn = isResend ? $("btn-resend-otp") : $("btn-send-otp");
    const origText = btn.textContent;
    btn.disabled = true;
    btn.textContent = "Sending...";

    try {
      const { error } = await state.sb.auth.signInWithOtp({ email });
      if (error) {
        showBanner("auth-status", error.message || "Failed to send OTP.", "error");
        btn.disabled = false;
        btn.textContent = origText;
        return;
      }
      state.pendingEmail = email;
      $("form-email").classList.add("hidden");
      $("form-otp").classList.remove("hidden");
      $("otp-sent-hint").textContent = `Code sent to ${email}. Check spam/junk if it doesn't arrive within a minute.`;
      $("login-otp").value = "";
      $("login-otp").focus();
      startResendCooldown();
      showBanner("auth-status", `6-digit OTP sent to ${email}.`, "ok");
    } catch (e) {
      showBanner("auth-status", e.message || "Network error sending OTP.", "error");
      btn.disabled = false;
      btn.textContent = origText;
    }
  }

  async function verifyOtp() {
    showBanner("auth-status", "");
    const token = $("login-otp").value.replace(/\D/g, "").slice(0, 6);
    if (token.length !== 6) {
      showBanner("auth-status", "Enter the full 6-digit OTP code from your email.", "error");
      return;
    }
    const btn = $("btn-verify-otp");
    btn.disabled = true;
    btn.textContent = "Verifying...";

    try {
      const { data, error } = await state.sb.auth.verifyOtp({
        email: state.pendingEmail,
        token,
        type: "email",
      });
      if (error || !data?.session) {
        showBanner("auth-status", error?.message || "Invalid or expired OTP code.", "error");
        return;
      }
      clearInterval(state.resendTimer);
      await enterDashboard(data.session);
      showToast("Signed in securely", "ok");
    } catch (e) {
      showBanner("auth-status", e.message || "OTP verification failed.", "error");
    } finally {
      btn.disabled = false;
      btn.textContent = "Verify OTP & Open Dashboard";
    }
  }

  function resetOtpFlow() {
    clearInterval(state.resendTimer);
    showBanner("auth-status", "");
    $("login-otp").value = "";
    $("form-otp").classList.add("hidden");
    $("form-email").classList.remove("hidden");
    $("btn-resend-otp").disabled = true;
    $("btn-resend-otp").textContent = "Resend OTP";
    $("login-email").focus();
  }

  async function signOut() {
    stopAutoRefresh();
    stopClockTicker();
    teardownRealtime();
    try {
      await state.sb.auth.signOut();
    } catch {
      // Ignore network sign-out error and clear local state anyway
    }
    state.session = null;
    state.boundDevices = [];
    state.selectedDeviceId = null;
    state.revealedIds.clear();
    state.locations = [];
    state.commands = [];
    state.photos = [];
    $("dashboard-section").classList.add("hidden");
    $("auth-section").classList.remove("hidden");
    resetOtpFlow();
    showToast("Signed out", "info");
  }

  // -------- Dashboard Entry & Lifecycle --------
  async function enterDashboard(session) {
    state.session = session;
    $("auth-section").classList.add("hidden");
    $("dashboard-section").classList.remove("hidden");
    $("user-email-label").textContent = session.user?.email || "";
    ensureMap();
    setTimeout(() => state.map && state.map.invalidateSize(), 150);
    await refreshAll();
    setupRealtime();
    toggleAutoRefresh();
    startClockTicker();
  }

  function startClockTicker() {
    stopClockTicker();
    state.clockTicker = setInterval(() => {
      updateHealthStats();
      renderCommands();
      if (state.lastSyncAt) {
        $("last-sync-label").textContent = `Synced ${formatRelativeTime(state.lastSyncAt)}`;
      }
    }, 5000);
  }

  function stopClockTicker() {
    if (state.clockTicker) {
      clearInterval(state.clockTicker);
      state.clockTicker = null;
    }
  }

  function stopAutoRefresh() {
    if (state.autoRefreshTimer) {
      clearInterval(state.autoRefreshTimer);
      state.autoRefreshTimer = null;
    }
  }

  function toggleAutoRefresh() {
    stopAutoRefresh();
    if ($("auto-refresh-toggle").checked && state.session) {
      state.autoRefreshTimer = setInterval(() => {
        refreshAll({ silent: true });
      }, AUTO_REFRESH_MS);
    }
  }

  function setRealtimeBadge(mode) {
    state.realtimeStatus = mode;
    const badge = $("realtime-badge");
    const text = $("realtime-badge-text");
    const dot = badge.querySelector(".dot");
    if (mode === "LIVE") {
      badge.className = "pill pill-green";
      text.textContent = "LIVE";
      dot.classList.add("dot-pulse");
    } else if (mode === "CONNECTING") {
      badge.className = "pill pill-amber";
      text.textContent = "CONNECTING";
      dot.classList.add("dot-pulse");
    } else {
      badge.className = "pill pill-muted";
      text.textContent = "POLLING";
      dot.classList.remove("dot-pulse");
    }
  }

  function teardownRealtime() {
    if (state.realtimeChannel && state.sb) {
      try {
        state.sb.removeChannel(state.realtimeChannel);
      } catch {
        // Ignore teardown issues
      }
    }
    state.realtimeChannel = null;
  }

  function setupRealtime() {
    teardownRealtime();
    if (!state.session) return;
    setRealtimeBadge("CONNECTING");

    const channel = state.sb
      .channel("sentinel-dashboard-live")
      .on(
        "postgres_changes",
        { event: "*", schema: "public", table: "device_bindings" },
        () => {
          fetchBoundDevices();
        }
      )
      .on(
        "postgres_changes",
        { event: "INSERT", schema: "public", table: "device_locations" },
        (payload) => {
          const row = payload.new;
          if (!row || row.device_id !== state.selectedDeviceId) return;
          if (!state.locations.some((r) => r.id === row.id)) {
            state.locations.unshift(row);
            rebuildPhotos();
            renderAllDataViews();
            showToast(`New event: ${getEventTag(row)}`, "info");
          }
        }
      )
      .on(
        "postgres_changes",
        { event: "*", schema: "public", table: "device_commands" },
        (payload) => {
          const rec = payload.new || payload.old;
          if (!rec || (rec.device_id && rec.device_id !== state.selectedDeviceId)) return;
          if (payload.eventType === "DELETE") {
            state.commands = state.commands.filter((c) => c.id !== payload.old?.id);
            renderCommands();
            return;
          }
          const idx = state.commands.findIndex((c) => c.id === payload.new.id);
          if (idx >= 0) {
            state.commands[idx] = payload.new;
          } else {
            state.commands.unshift(payload.new);
          }
          state.commands.sort(
            (a, b) => new Date(b.created_at).getTime() - new Date(a.created_at).getTime()
          );
          if (state.commands.length > COMMANDS_LIMIT) {
            state.commands.length = COMMANDS_LIMIT;
          }
          renderCommands();
          updateHealthStats();
        }
      )
      .subscribe((status) => {
        if (status === "SUBSCRIBED") {
          setRealtimeBadge("LIVE");
        } else if (status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED") {
          setRealtimeBadge("POLLING");
        }
      });

    state.realtimeChannel = channel;
  }

  // -------- Data Fetching --------
  async function refreshAll(opts = {}) {
    if (!state.session) return;
    if (!opts.silent) {
      showBanner("global-error-banner", "");
    }
    await fetchBoundDevices();
    if (state.selectedDeviceId) {
      await Promise.all([
        fetchDeviceLocations(state.selectedDeviceId, { reset: true, merge: Boolean(opts.silent) }),
        fetchDeviceCommands(state.selectedDeviceId),
      ]);
    } else {
      state.locations = [];
      state.commands = [];
      state.photos = [];
      state.hasMoreLocations = false;
      renderAllDataViews();
      renderCommands();
    }
    state.lastSyncAt = new Date().toISOString();
    $("last-sync-label").textContent = "Synced just now";
  }

  async function fetchBoundDevices() {
    showBanner("devices-error", "");
    const { data, error } = await state.sb
      .from("device_bindings")
      .select("id, device_id, bound_email, device_model, is_active, bound_at, updated_at")
      .order("bound_at", { ascending: false });

    if (error) {
      showBanner("devices-error", `Could not load bound devices: ${error.message}`, "error");
      return;
    }

    state.boundDevices = data || [];
    $("device-count-pill").textContent = String(state.boundDevices.length);

    if (
      !state.selectedDeviceId ||
      !state.boundDevices.some((d) => d.device_id === state.selectedDeviceId)
    ) {
      state.selectedDeviceId = state.boundDevices[0]?.device_id || null;
    }

    renderDeviceSelector();
    renderDeviceCards();
  }

  async function fetchDeviceLocations(devId, { reset = false, merge = false } = {}) {
    if (!devId || state.loadingLocations) return;
    state.loadingLocations = true;
    const offset = reset ? 0 : state.locations.length;

    try {
      const { data, error } = await state.sb
        .from("device_locations")
        .select("*")
        .eq("device_id", devId)
        .order("id", { ascending: false })
        .range(offset, offset + PAGE_SIZE - 1);

      if (error) {
        showBanner("global-error-banner", `Location sync error: ${error.message}`, "error");
        return;
      }

      const rows = data || [];
      if (reset && merge && state.locations.length > PAGE_SIZE) {
        // Preserve older paginated rows during silent background refreshes
        const freshById = new Map(rows.map((r) => [r.id, r]));
        const merged = [...rows];
        for (const existing of state.locations) {
          if (!freshById.has(existing.id)) merged.push(existing);
        }
        merged.sort((a, b) => Number(b.id) - Number(a.id));
        state.locations = merged;
      } else if (reset) {
        state.locations = rows;
        state.hasMoreLocations = rows.length === PAGE_SIZE;
      } else {
        const seen = new Set(state.locations.map((r) => r.id));
        for (const r of rows) {
          if (!seen.has(r.id)) state.locations.push(r);
        }
        state.hasMoreLocations = rows.length === PAGE_SIZE;
      }
      rebuildPhotos();
      renderAllDataViews();
    } finally {
      state.loadingLocations = false;
    }
  }

  async function fetchDeviceCommands(devId) {
    if (!devId || state.loadingCommands) return;
    state.loadingCommands = true;
    try {
      const { data, error } = await state.sb
        .from("device_commands")
        .select("*")
        .eq("device_id", devId)
        .order("created_at", { ascending: false })
        .limit(COMMANDS_LIMIT);

      if (error) {
        showBanner(
          "commands-error",
          `Unable to read device_commands: ${error.message}. Ensure supabase_device_bindings.sql has been applied.`,
          "warn"
        );
        return;
      }
      showBanner("commands-error", "");
      state.commands = data || [];
      renderCommands();
      updateHealthStats();
    } finally {
      state.loadingCommands = false;
    }
  }

  function rebuildPhotos() {
    state.photos = state.locations
      .map((row) => ({ row, url: extractPhotoUrl(row) }))
      .filter((item) => Boolean(item.url));
  }

  // -------- Remote Commands --------
  function requestSendCommand(cmdName) {
    const meta = COMMAND_META[cmdName];
    if (!meta) return;
    if (!state.selectedDeviceId) {
      showToast("Select a bound device first", "warn");
      return;
    }
    if (meta.confirm) {
      state.pendingConfirmCmd = cmdName;
      $("confirm-title").textContent = meta.confirmTitle;
      $("confirm-message").textContent = meta.confirmBody;
      $("btn-confirm-ok").textContent = meta.confirmBtn;
      $("confirm-modal").classList.remove("hidden");
      return;
    }
    dispatchCommand(cmdName);
  }

  function closeConfirmModal() {
    state.pendingConfirmCmd = null;
    $("confirm-modal").classList.add("hidden");
  }

  async function dispatchCommand(cmdName) {
    const device = state.boundDevices.find((d) => d.device_id === state.selectedDeviceId);
    if (!device) {
      showToast("No active bound device selected", "warn");
      return;
    }
    const ownerEmail = String(state.session?.user?.email || device.bound_email || "")
      .trim()
      .toLowerCase();

    const insertPayload = {
      device_id: device.device_id,
      bound_email: ownerEmail,
      command: cmdName,
      status: "PENDING",
      payload: { source: "web_dashboard" },
    };
    if (state.session?.user?.id) {
      insertPayload.user_id = state.session.user.id;
    }

    const { data, error } = await state.sb
      .from("device_commands")
      .insert(insertPayload)
      .select("*")
      .single();

    if (error) {
      showBanner("commands-error", `Failed to queue ${cmdName}: ${error.message}`, "error");
      showToast(`Command failed: ${error.message}`, "error");
      return;
    }

    showBanner("commands-error", "");
    if (data && !state.commands.some((c) => c.id === data.id)) {
      state.commands.unshift(data);
    }
    renderCommands();
    showToast(`Queued ${cmdName} — waiting for device`, "ok");
  }

  async function clearFinishedCommands() {
    if (!state.selectedDeviceId) return;
    const { error } = await state.sb
      .from("device_commands")
      .delete()
      .eq("device_id", state.selectedDeviceId)
      .in("status", ["DONE", "FAILED"]);

    if (error) {
      showToast(`Could not clear commands: ${error.message}`, "error");
      return;
    }
    state.commands = state.commands.filter(
      (c) => c.status !== "DONE" && c.status !== "FAILED"
    );
    renderCommands();
    showToast("Cleared finished commands", "ok");
  }

  // -------- Rendering --------
  function renderAllDataViews() {
    updateHealthStats();
    updateMapAndTrail();
    renderRecentEvents();
    renderHistoryList();
    renderPhotosGallery();
    updateTabCounters();
  }

  function updateTabCounters() {
    const photosCount = state.photos.length;
    $("tab-photos-count").textContent = String(photosCount);
    $("tab-events-count").textContent = String(state.locations.length);
    const pendingCount = state.commands.filter(
      (c) => c.status === "PENDING" || c.status === "SENT"
    ).length;
    const pendingEl = $("tab-pending-count");
    pendingEl.textContent = String(pendingCount);
    pendingEl.classList.toggle("hidden", pendingCount === 0);
  }

  function inferLiveTrackingActive() {
    for (const row of state.locations) {
      const upper = getEventTag(row).toUpperCase();
      if (upper.includes("STOP_THE_BEAT") || upper.includes("STOP_YOUR_BEAT")) {
        return false;
      }
      if (upper.includes("HEARTBEAT") || upper.includes("SMS_BEAT") || upper.includes("START_LIVE_TRACK")) {
        return true;
      }
    }
    return false;
  }

  function updateHealthStats() {
    const latest = state.locations[0] || null;
    if (!latest) {
      $("stat-last-seen").textContent = "—";
      $("stat-last-seen-sub").textContent = "No telemetry yet";
      $("stat-tracking").textContent = "IDLE";
      $("stat-tracking-sub").textContent = "No beat events";
      $("stat-battery").textContent = "—";
      $("stat-battery-sub").textContent = "Reported on alerts";
      $("stat-carrier").textContent = "—";
      $("stat-sims-sub").textContent = "No SIM data yet";
      return;
    }

    const ts = latest.event_timestamp || latest.created_at;
    $("stat-last-seen").textContent = formatRelativeTime(ts);
    $("stat-last-seen-sub").textContent = `${getEventTag(latest)} • ${formatTime(ts)}`;

    const tracking = inferLiveTrackingActive();
    const ageMs = Date.now() - new Date(ts).getTime();
    const liveFresh = tracking && !Number.isNaN(ageMs) && ageMs < 5 * 60 * 1000;
    const trackEl = $("stat-tracking");
    trackEl.textContent = liveFresh ? "LIVE 30s" : tracking ? "ARMED" : "IDLE";
    trackEl.style.color = liveFresh ? "var(--green)" : tracking ? "var(--amber)" : "var(--text)";
    $("stat-tracking-sub").textContent = liveFresh
      ? "Receiving periodic beats"
      : tracking
      ? "Last beat >5m ago"
      : "Single checks only";

    const quickLiveBtn = $("quick-live-btn");
    if (liveFresh) {
      quickLiveBtn.dataset.cmd = "STOP_LIVE_TRACK";
      quickLiveBtn.className = "btn btn-amber";
      quickLiveBtn.textContent = "Stop 30s Track";
    } else {
      quickLiveBtn.dataset.cmd = "START_LIVE_TRACK";
      quickLiveBtn.className = "btn btn-success";
      quickLiveBtn.textContent = "Start 30s Track";
    }

    const batRow = state.locations.find((r) => extractBatteryPct(r));
    if (batRow) {
      $("stat-battery").textContent = extractBatteryPct(batRow);
      $("stat-battery-sub").textContent = `From ${getEventTag(batRow)} (${formatRelativeTime(batRow.event_timestamp || batRow.created_at)})`;
    } else {
      $("stat-battery").textContent = "N/A";
      $("stat-battery-sub").textContent = "Sent on photo/SIM alerts";
    }

    $("stat-carrier").textContent = latest.carrier_summary || "Unknown";
    const simCount = typeof latest.active_sim_count === "number" ? latest.active_sim_count : 0;
    $("stat-sims-sub").textContent = `${simCount} active SIM${simCount === 1 ? "" : "s"} • ${latest.sim_numbers_summary || "Hidden"}`;
  }

  function renderDeviceSelector() {
    const sel = $("device-select");
    sel.innerHTML = "";
    if (state.boundDevices.length === 0) {
      const opt = document.createElement("option");
      opt.value = "";
      opt.textContent = "No bound devices found";
      sel.appendChild(opt);
      return;
    }
    for (const dev of state.boundDevices) {
      const opt = document.createElement("option");
      opt.value = dev.device_id;
      opt.textContent = `${dev.device_model || "Android"} (${maskDeviceId(dev.device_id)})`;
      if (dev.device_id === state.selectedDeviceId) opt.selected = true;
      sel.appendChild(opt);
    }
  }

  function renderDeviceCards() {
    const container = $("device-cards");
    if (state.boundDevices.length === 0) {
      container.innerHTML = `<div class="empty-state"><strong>No devices bound yet</strong>Sign in on the Recovery Sentinel Android app using this email address.</div>`;
      return;
    }
    container.innerHTML = state.boundDevices
      .map((dev) => {
        const isSelected = dev.device_id === state.selectedDeviceId;
        const isRevealed = state.revealedIds.has(dev.device_id);
        const shownId = isRevealed ? dev.device_id : maskDeviceId(dev.device_id);
        const idAttr = escapeHtml(dev.device_id);
        return `
          <div class="device-card ${isSelected ? "active" : ""}" data-select-device="${idAttr}">
            <div class="device-top">
              <span class="device-model">${escapeHtml(dev.device_model || "Android Device")}</span>
              <span class="pill ${dev.is_active ? "pill-green" : "pill-amber"}">${dev.is_active ? "ACTIVE" : "INACTIVE"}</span>
            </div>
            <div class="mono-row">
              <span>${escapeHtml(shownId)}</span>
              <span class="mono-row-btns">
                <button type="button" class="btn btn-outline btn-xs" data-toggle-reveal="${idAttr}">${isRevealed ? "Hide" : "Show"}</button>
                <button type="button" class="btn btn-outline btn-xs" data-copy-id="${idAttr}">Copy</button>
              </span>
            </div>
            <div class="device-meta">Bound: ${escapeHtml(formatTime(dev.bound_at))}</div>
          </div>
        `;
      })
      .join("");
  }

  // -------- Map --------
  function ensureMap() {
    if (state.map) return;
    state.map = L.map("map", { zoomControl: true }).setView([20.5937, 78.9629], 4);
    applyMapLayer(state.activeLayerKey);
    state.trailMarkersLayer = L.layerGroup().addTo(state.map);
  }

  function applyMapLayer(layerKey) {
    if (!state.map) return;
    const spec = MAP_LAYERS[layerKey] || MAP_LAYERS.dark;
    state.activeLayerKey = layerKey;
    if (state.tileLayer) {
      state.map.removeLayer(state.tileLayer);
    }
    state.tileLayer = L.tileLayer(spec.url, {
      maxZoom: spec.maxZoom,
      attribution: spec.attribution,
    }).addTo(state.map);
    document.querySelectorAll("[data-layer]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.layer === layerKey);
    });
  }

  function getTrailFixes() {
    const gpsRows = state.locations.filter(
      (r) => typeof r.lat === "number" && typeof r.lon === "number"
    );
    const limitVal = $("trail-limit").value;
    if (limitVal === "all") return gpsRows;
    const n = Number(limitVal) || 25;
    return gpsRows.slice(0, n);
  }

  function updateMapAndTrail(opts = { autoPan: false }) {
    ensureMap();
    const tagPill = $("latest-tag-pill");
    const coordsText = $("latest-coords-text");
    const mapsLink = $("latest-maps-link");

    const latestEvent = state.locations[0] || null;
    if (latestEvent) {
      const label = getEventTag(latestEvent);
      tagPill.textContent = label;
      tagPill.className = "pill " + tagBadgeClass(label);
    } else {
      tagPill.textContent = "NO DATA";
      tagPill.className = "pill pill-cyan";
    }

    if (state.trailPolyline) {
      state.map.removeLayer(state.trailPolyline);
      state.trailPolyline = null;
    }
    state.trailMarkersLayer.clearLayers();
    state.markersByRowId.clear();

    const fixes = getTrailFixes();
    if (fixes.length === 0) {
      if (state.latestMarker) {
        state.map.removeLayer(state.latestMarker);
        state.latestMarker = null;
      }
      coordsText.textContent = "No GPS fix reported yet for this device.";
      mapsLink.classList.add("hidden");
      return;
    }

    const showTrail = $("trail-toggle").checked;
    if (showTrail && fixes.length > 1) {
      const latlngs = fixes.slice().reverse().map((r) => [r.lat, r.lon]);
      state.trailPolyline = L.polyline(latlngs, {
        color: "#00e5ff",
        weight: 3,
        opacity: 0.7,
        dashArray: "6 6",
      }).addTo(state.map);
    }

    if (showTrail) {
      fixes.slice(1).forEach((row) => {
        const tag = getEventTag(row);
        const ts = formatTime(row.event_timestamp || row.created_at);
        const url = mapsLinkForRow(row);
        const m = L.circleMarker([row.lat, row.lon], {
          radius: 5.5,
          color: "#060911",
          weight: 1.5,
          fillColor: markerColor(tag),
          fillOpacity: 0.9,
        }).bindPopup(
          `<strong>${escapeHtml(tag)}</strong><br/>${row.lat.toFixed(5)}, ${row.lon.toFixed(5)}<br/>${escapeHtml(ts)}${
            url ? `<br/><a href="${escapeHtml(url)}" target="_blank" rel="noopener noreferrer">Open in Google Maps</a>` : ""
          }`
        );
        m.addTo(state.trailMarkersLayer);
        state.markersByRowId.set(String(row.id), m);
      });
    }

    const latest = fixes[0];
    const latestTag = getEventTag(latest);
    const latestTs = formatTime(latest.event_timestamp || latest.created_at);
    const latestUrl = mapsLinkForRow(latest);
    const hadMarker = Boolean(state.latestMarker);

    if (state.latestMarker) {
      state.latestMarker.setLatLng([latest.lat, latest.lon]);
    } else {
      state.latestMarker = L.marker([latest.lat, latest.lon]).addTo(state.map);
    }
    state.latestMarker.bindPopup(
      `<strong>${escapeHtml(latestTag)} (Latest)</strong><br/>${latest.lat.toFixed(5)}, ${latest.lon.toFixed(5)}<br/>${escapeHtml(latestTs)}${
        latestUrl ? `<br/><a href="${escapeHtml(latestUrl)}" target="_blank" rel="noopener noreferrer">Open in Google Maps</a>` : ""
      }`
    );
    state.markersByRowId.set(String(latest.id), state.latestMarker);

    if (!hadMarker || opts.autoPan) {
      state.map.setView([latest.lat, latest.lon], 15);
    }

    coordsText.textContent = `Latest GPS (${latestTag}): ${latest.lat.toFixed(5)}, ${latest.lon.toFixed(5)} • ${latestTs}`;
    if (latestUrl) {
      mapsLink.href = latestUrl;
      mapsLink.classList.remove("hidden");
    } else {
      mapsLink.classList.add("hidden");
    }
  }

  function focusRowOnMap(rowId) {
    const row = state.locations.find((r) => String(r.id) === String(rowId));
    if (!row || typeof row.lat !== "number" || typeof row.lon !== "number") {
      showToast("This event has no GPS coordinates", "warn");
      return;
    }
    switchTab("overview");
    setTimeout(() => {
      ensureMap();
      state.map.invalidateSize();
      state.map.flyTo([row.lat, row.lon], 16, { duration: 0.6 });
      const marker = state.markersByRowId.get(String(row.id));
      if (marker) {
        marker.openPopup();
      }
    }, 100);
  }

  function fitTrailBounds() {
    const fixes = getTrailFixes();
    if (fixes.length === 0) return;
    ensureMap();
    if (fixes.length === 1) {
      state.map.flyTo([fixes[0].lat, fixes[0].lon], 15);
      return;
    }
    const bounds = L.latLngBounds(fixes.map((r) => [r.lat, r.lon]));
    state.map.fitBounds(bounds, { padding: [32, 32], maxZoom: 16 });
  }

  // -------- Events & Filters --------
  function getFilteredEvents() {
    const query = state.searchQuery.trim().toLowerCase();
    const now = Date.now();
    const cutoffMs =
      state.filterDateRange === "24h"
        ? now - 24 * 3600 * 1000
        : state.filterDateRange === "7d"
        ? now - 7 * 24 * 3600 * 1000
        : state.filterDateRange === "30d"
        ? now - 30 * 24 * 3600 * 1000
        : 0;

    return state.locations.filter((row) => {
      if (state.filterCategory !== "all" && eventCategory(row) !== state.filterCategory) {
        return false;
      }
      if (cutoffMs > 0) {
        const ts = new Date(row.event_timestamp || row.created_at).getTime();
        if (!Number.isNaN(ts) && ts < cutoffMs) return false;
      }
      if (query) {
        const hay = [
          getEventTag(row),
          row.event_reason,
          row.carrier_summary,
          row.sim_numbers_summary,
          row.lat,
          row.lon,
        ]
          .join(" ")
          .toLowerCase();
        if (!hay.includes(query)) return false;
      }
      return true;
    });
  }

  function renderEventCardHtml(row) {
    const tag = getEventTag(row);
    const tsIso = row.event_timestamp || row.created_at;
    const hasCoords = typeof row.lat === "number" && typeof row.lon === "number";
    const coordsText = hasCoords ? `${row.lat.toFixed(5)}, ${row.lon.toFixed(5)}` : "GPS Unavailable";
    const mapsUrl = mapsLinkForRow(row);
    const photoUrl = extractPhotoUrl(row);
    const battery = extractBatteryPct(row);
    const photoIdx = photoUrl ? state.photos.findIndex((p) => p.url === photoUrl) : -1;

    return `
      <div class="event-item">
        <div class="event-row-top">
          <span class="pill ${tagBadgeClass(tag)}">${escapeHtml(tag)}</span>
          <span class="event-time">${escapeHtml(formatTime(tsIso))} (${escapeHtml(formatRelativeTime(tsIso))})</span>
        </div>
        <div class="event-body">
          ${
            photoUrl
              ? `<img class="event-inline-thumb" src="${escapeHtml(photoUrl)}" alt="Captured thumbnail" loading="lazy" data-open-lightbox="${photoIdx}" />`
              : ""
          }
          <div class="event-details">
            <div><strong>Location:</strong> ${escapeHtml(coordsText)}${battery ? ` &bull; <strong>Battery:</strong> ${escapeHtml(battery)}` : ""}</div>
            ${row.event_reason ? `<div><strong>Reason:</strong> ${escapeHtml(row.event_reason)}</div>` : ""}
            <div><strong>Carrier:</strong> ${escapeHtml(row.carrier_summary || "Unknown")}</div>
            <div><strong>SIMs:</strong> ${escapeHtml(row.sim_numbers_summary || "Unavailable")}</div>
          </div>
        </div>
        <div class="event-actions">
          ${
            hasCoords
              ? `<button type="button" class="btn btn-ghost btn-xs" data-focus-map="${escapeHtml(row.id)}">Focus Map</button>`
              : ""
          }
          ${
            mapsUrl
              ? `<a class="maps-link" href="${escapeHtml(mapsUrl)}" target="_blank" rel="noopener noreferrer">Open in Google Maps &rarr;</a>`
              : ""
          }
        </div>
      </div>
    `;
  }

  function renderRecentEvents() {
    const el = $("recent-events-list");
    const slice = state.locations.slice(0, 5);
    if (slice.length === 0) {
      el.innerHTML = `<div class="empty-state"><strong>No events recorded yet</strong>Trigger a beat from the app or click Get Location above.</div>`;
      return;
    }
    el.innerHTML = slice.map(renderEventCardHtml).join("");
  }

  function renderHistoryList() {
    const filtered = getFilteredEvents();
    const listEl = $("events-list");
    $("events-count-pill").textContent = `${filtered.length} SHOWN`;
    $("events-summary-sub").textContent = `Showing ${filtered.length} of ${state.locations.length} loaded events`;
    $("btn-load-more").classList.toggle("hidden", !state.hasMoreLocations);

    if (filtered.length === 0) {
      listEl.innerHTML = `<div class="empty-state"><strong>No matching events</strong>Try clearing filters or loading older records.</div>`;
      return;
    }
    listEl.innerHTML = filtered.map(renderEventCardHtml).join("");
  }

  // -------- Commands Log --------
  function renderCommands() {
    updateTabCounters();
    const listEl = $("commands-list");
    if (state.commands.length === 0) {
      listEl.innerHTML = `<div class="empty-state"><strong>No remote commands yet</strong>Send an action above to queue your first command.</div>`;
      return;
    }

    listEl.innerHTML = state.commands
      .map((cmd) => {
        const status = String(cmd.status || "PENDING").toUpperCase();
        const ageMs = Date.now() - new Date(cmd.created_at).getTime();
        const isStuck = status === "PENDING" && !Number.isNaN(ageMs) && ageMs > STUCK_PENDING_MS;
        const resultText =
          cmd.result && Object.keys(cmd.result).length > 0
            ? JSON.stringify(cmd.result, null, 2)
            : "";

        return `
          <div class="cmd-item">
            <div class="cmd-item-top">
              <span class="cmd-name">${escapeHtml(cmd.command)}</span>
              <span class="pill ${tagBadgeClass(status)}">${escapeHtml(status)}</span>
            </div>
            <div class="device-meta">
              Created: ${escapeHtml(formatTime(cmd.created_at))} (${escapeHtml(formatRelativeTime(cmd.created_at))})
              ${cmd.executed_at ? ` &bull; Executed: ${escapeHtml(formatTime(cmd.executed_at))}` : ""}
            </div>
            ${
              isStuck
                ? `<div class="status-banner status-warn inline" style="margin:2px 0 0;font-size:11.5px;">Still pending after ${Math.round(ageMs / 1000)}s — check that the phone is online, running <code class="mono">fullAdmin</code>, and signed in via Email OTP (<code class="mono">JWT_AUTHENTICATED</code>).</div>`
                : ""
            }
            ${resultText ? `<pre class="cmd-result">${escapeHtml(resultText)}</pre>` : ""}
          </div>
        `;
      })
      .join("");
  }

  // -------- Photos Gallery & Lightbox --------
  function renderPhotosGallery() {
    const grid = $("photos-grid");
    if (state.photos.length === 0) {
      grid.innerHTML = `<div class="empty-state" style="grid-column:1 / -1;"><strong>No captured photos yet</strong>Use Capture New Photo or send <code class="mono">SEND THE PHOTOFRONT</code> via SMS.</div>`;
      return;
    }

    grid.innerHTML = state.photos
      .map(({ row, url }, idx) => {
        const tag = getEventTag(row);
        const ts = formatTime(row.event_timestamp || row.created_at);
        const battery = extractBatteryPct(row);
        const hasCoords = typeof row.lat === "number" && typeof row.lon === "number";
        return `
          <article class="photo-card">
            <div class="photo-thumb-wrap" data-open-lightbox="${idx}">
              <img class="photo-thumb" src="${escapeHtml(url)}" alt="Front capture ${escapeHtml(ts)}" loading="lazy" />
              <span class="pill ${tagBadgeClass(tag)} photo-badge-overlay">${escapeHtml(tag)}</span>
            </div>
            <div class="photo-meta">
              <div class="device-meta"><strong>${escapeHtml(ts)}</strong></div>
              <div class="device-meta">${escapeHtml(row.carrier_summary || "Unknown")}${battery ? ` &bull; ${escapeHtml(battery)}` : ""}</div>
              <div class="photo-actions">
                <button type="button" class="btn btn-primary btn-xs" data-open-lightbox="${idx}">Preview</button>
                <a class="btn btn-ghost btn-xs" href="${escapeHtml(url)}" target="_blank" rel="noopener noreferrer">Open</a>
                ${
                  hasCoords
                    ? `<button type="button" class="btn btn-outline btn-xs" data-focus-map="${escapeHtml(row.id)}">Map</button>`
                    : ""
                }
              </div>
            </div>
          </article>
        `;
      })
      .join("");
  }

  function openLightbox(idx) {
    if (idx < 0 || idx >= state.photos.length) return;
    state.lightboxIndex = idx;
    updateLightboxContent();
    $("lightbox-modal").classList.remove("hidden");
  }

  function updateLightboxContent() {
    const item = state.photos[state.lightboxIndex];
    if (!item) return;
    const { row, url } = item;
    $("lightbox-img").src = url;
    $("btn-lb-open").href = url;
    const battery = extractBatteryPct(row);
    $("lightbox-meta").textContent = `${getEventTag(row)} • ${formatTime(row.event_timestamp || row.created_at)}${battery ? ` • Battery: ${battery}` : ""} • ${row.carrier_summary || "Unknown"} (${state.lightboxIndex + 1}/${state.photos.length})`;
    $("btn-lb-prev").disabled = state.lightboxIndex <= 0;
    $("btn-lb-next").disabled = state.lightboxIndex >= state.photos.length - 1;
    $("btn-lb-map").disabled = !(typeof row.lat === "number" && typeof row.lon === "number");
  }

  function closeLightbox() {
    $("lightbox-modal").classList.add("hidden");
    $("lightbox-img").src = "";
    state.lightboxIndex = -1;
  }

  // -------- Export (CSV / JSON) --------
  function csvCell(val) {
    let s = String(val ?? "");
    // Prevent spreadsheet formula injection
    if (/^[=+\-@\t\r]/.test(s)) {
      s = "'" + s;
    }
    return `"${s.replace(/"/g, '""')}"`;
  }

  function triggerDownload(filename, content, mimeType) {
    const blob = new Blob([content], { type: mimeType });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function exportEvents(format) {
    const rows = getFilteredEvents();
    if (rows.length === 0) {
      showToast("No events to export", "warn");
      return;
    }
    const slug = (state.selectedDeviceId || "device").slice(-6);
    const stamp = new Date().toISOString().slice(0, 10);

    if (format === "json") {
      triggerDownload(
        `sentinel-${slug}-${stamp}.json`,
        JSON.stringify(rows, null, 2),
        "application/json"
      );
      showToast(`Exported ${rows.length} events (JSON)`, "ok");
      return;
    }

    const headers = [
      "id",
      "device_id",
      "event_type",
      "event_timestamp",
      "lat",
      "lon",
      "maps_url",
      "battery",
      "carrier_summary",
      "sim_numbers_summary",
      "active_sim_count",
      "event_reason",
      "photo_url",
    ];
    const lines = [headers.join(",")];
    for (const r of rows) {
      lines.push(
        [
          r.id,
          r.device_id,
          getEventTag(r),
          r.event_timestamp || r.created_at,
          r.lat ?? "",
          r.lon ?? "",
          mapsLinkForRow(r),
          extractBatteryPct(r),
          r.carrier_summary || "",
          r.sim_numbers_summary || "",
          r.active_sim_count ?? "",
          r.event_reason || "",
          extractPhotoUrl(r),
        ]
          .map(csvCell)
          .join(",")
      );
    }
    triggerDownload(`sentinel-${slug}-${stamp}.csv`, lines.join("\n"), "text/csv;charset=utf-8");
    showToast(`Exported ${rows.length} events (CSV)`, "ok");
  }

  // -------- SMS Helper --------
  function renderSmsTools() {
    const phone = $("sms-target-phone").value.trim().replace(/[^\d+]/g, "");
    const grid = $("sms-commands-grid");
    grid.innerHTML = SMS_TRIGGERS.map((item) => {
      const href = `sms:${encodeURIComponent(phone)}?body=${encodeURIComponent(item.cmd)}`;
      return `
        <div class="sms-card">
          <div class="sms-cmd-text">${escapeHtml(item.cmd)}</div>
          <div class="device-meta">${escapeHtml(item.desc)}</div>
          <div class="map-toolbar-group" style="margin-top:auto;">
            <button type="button" class="btn btn-outline btn-xs" data-copy-sms="${escapeHtml(item.cmd)}">Copy</button>
            <a class="btn btn-success btn-xs" href="${escapeHtml(href)}">Open SMS</a>
          </div>
        </div>
      `;
    }).join("");
  }

  // -------- PF:i/N Offline Photo SMS Decoder --------
  function sniffImageMime(bytes) {
    if (
      bytes.length >= 12 &&
      bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
      bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50
    ) {
      return { mime: "image/webp", ext: "webp" };
    }
    if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
      return { mime: "image/jpeg", ext: "jpg" };
    }
    if (bytes.length >= 4 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
      return { mime: "image/png", ext: "png" };
    }
    return { mime: "image/webp", ext: "webp" };
  }

  function decodePfChunks() {
    showBanner("pf-status", "");
    if (state.pfBlobUrl) {
      URL.revokeObjectURL(state.pfBlobUrl);
      state.pfBlobUrl = null;
    }
    const raw = $("pf-input").value || "";
    const regex = /PF:(\d+)\/(\d+):([A-Za-z0-9+/=_\-]+)/g;
    const chunks = new Map();
    const totals = new Set();
    let total = 0;
    let match;

    while ((match = regex.exec(raw)) !== null) {
      const idx = Number(match[1]);
      const tot = Number(match[2]);
      const data = match[3].replace(/[\s\r\n]/g, "");
      if (idx >= 1 && tot >= 1 && idx <= tot) {
        totals.add(tot);
        total = Math.max(total, tot);
        chunks.set(idx, data);
      }
    }

    if (chunks.size === 0 || total === 0) {
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      showBanner(
        "pf-status",
        "No valid PF:i/N:... chunks found. Paste SMS messages containing PF:1/N:<base64>.",
        "error"
      );
      return;
    }
    if (totals.size > 1) {
      showBanner(
        "pf-status",
        "Multiple chunk totals detected — paste chunks from a single photo capture only.",
        "error"
      );
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      return;
    }

    const missing = [];
    for (let i = 1; i <= total; i++) {
      if (!chunks.has(i)) missing.push(i);
    }

    const pct = Math.round((chunks.size / total) * 100);
    $("pf-progress-label").textContent = `${chunks.size} / ${total} Chunks Received (${pct}%)`;
    $("pf-progress-fill").style.width = `${pct}%`;
    $("pf-result").classList.remove("hidden");

    if (missing.length > 0) {
      $("pf-preview-img").removeAttribute("src");
      $("btn-download-pf").classList.add("hidden");
      $("pf-meta").textContent = `Missing chunk(s): ${missing.join(", ")}. Paste the remaining SMS parts and decode again.`;
      showBanner("pf-status", `Incomplete thumbnail — missing chunk(s): ${missing.join(", ")}.`, "warn");
      return;
    }

    let b64 = "";
    for (let i = 1; i <= total; i++) {
      b64 += chunks.get(i);
    }
    b64 = b64.replace(/-/g, "+").replace(/_/g, "/");
    while (b64.length % 4 !== 0) b64 += "=";

    try {
      const bin = atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      const { mime, ext } = sniffImageMime(bytes);
      const blob = new Blob([bytes], { type: mime });
      state.pfBlobUrl = URL.createObjectURL(blob);
      $("pf-preview-img").src = state.pfBlobUrl;
      const dl = $("btn-download-pf");
      dl.href = state.pfBlobUrl;
      dl.download = `sentinel-offline-thumb.${ext}`;
      dl.classList.remove("hidden");
      $("pf-meta").textContent = `Decoded ${bytes.length} bytes (${mime}) from ${total} SMS chunks. Displayed with crisp nearest-neighbor scaling.`;
      showBanner("pf-status", "Offline SMS thumbnail decoded successfully.", "ok");
    } catch (e) {
      $("btn-download-pf").classList.add("hidden");
      $("pf-meta").textContent = `Base64 decode failed: ${e.message}`;
      showBanner("pf-status", "Invalid Base64 data in chunks — check for truncated SMS text.", "error");
    }
  }

  // -------- Navigation --------
  function switchTab(tabName) {
    state.activeTab = tabName;
    document.querySelectorAll(".tab-btn").forEach((btn) => {
      const active = btn.dataset.tab === tabName;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-selected", active ? "true" : "false");
    });
    document.querySelectorAll(".tab-panel").forEach((panel) => {
      panel.classList.toggle("hidden", panel.id !== `tab-${tabName}`);
    });
    if (tabName === "overview" && state.map) {
      setTimeout(() => state.map.invalidateSize(), 100);
    }
  }

  async function selectDevice(devId) {
    if (!devId) return;
    if (state.selectedDeviceId !== devId) {
      state.locations = [];
      state.commands = [];
      state.photos = [];
      state.hasMoreLocations = false;
    }
    state.selectedDeviceId = devId;
    renderDeviceSelector();
    renderDeviceCards();
    await Promise.all([
      fetchDeviceLocations(devId, { reset: true }),
      fetchDeviceCommands(devId),
    ]);
    updateMapAndTrail({ autoPan: true });
  }

  // -------- Event Wiring --------
  function bindEvents() {
    // Privacy policy links from config
    $("auth-privacy-link").href = PRIVACY_POLICY_URL;
    $("dash-privacy-link").href = PRIVACY_POLICY_URL;

    // Auth forms
    $("form-email").addEventListener("submit", (e) => {
      e.preventDefault();
      sendOtp(false);
    });
    $("form-otp").addEventListener("submit", (e) => {
      e.preventDefault();
      verifyOtp();
    });
    $("login-otp").addEventListener("input", (e) => {
      e.target.value = e.target.value.replace(/\D/g, "").slice(0, 6);
    });
    $("btn-resend-otp").addEventListener("click", () => sendOtp(true));
    $("btn-reset-otp").addEventListener("click", resetOtpFlow);

    // Topbar
    $("auto-refresh-toggle").addEventListener("change", toggleAutoRefresh);
    $("btn-refresh").addEventListener("click", () => {
      refreshAll();
      showToast("Refreshed telemetry & commands", "ok");
    });
    $("btn-sign-out").addEventListener("click", signOut);

    // Device selector
    $("device-select").addEventListener("change", (e) => {
      if (e.target.value) selectDevice(e.target.value);
    });

    // Map toolbar
    document.querySelectorAll("[data-layer]").forEach((btn) => {
      btn.addEventListener("click", () => applyMapLayer(btn.dataset.layer));
    });
    $("trail-toggle").addEventListener("change", () => updateMapAndTrail({ autoPan: false }));
    $("trail-limit").addEventListener("change", () => updateMapAndTrail({ autoPan: false }));
    $("btn-center-latest").addEventListener("click", () => {
      const first = getTrailFixes()[0];
      if (first && state.map) {
        state.map.flyTo([first.lat, first.lon], 15);
        if (state.latestMarker) state.latestMarker.openPopup();
      }
    });
    $("btn-fit-trail").addEventListener("click", fitTrailBounds);

    // Commands toolbar
    $("btn-refresh-commands").addEventListener("click", () => {
      if (state.selectedDeviceId) fetchDeviceCommands(state.selectedDeviceId);
    });
    $("btn-clear-finished-cmds").addEventListener("click", clearFinishedCommands);

    // History filters & export
    $("history-search").addEventListener("input", (e) => {
      state.searchQuery = e.target.value;
      renderHistoryList();
    });
    $("history-date-range").addEventListener("change", (e) => {
      state.filterDateRange = e.target.value;
      renderHistoryList();
    });
    $("btn-export-csv").addEventListener("click", () => exportEvents("csv"));
    $("btn-export-json").addEventListener("click", () => exportEvents("json"));
    $("btn-load-more").addEventListener("click", () => {
      if (state.selectedDeviceId) {
        fetchDeviceLocations(state.selectedDeviceId, { reset: false });
      }
    });

    // SMS helper
    try {
      $("sms-target-phone").value = localStorage.getItem(SMS_PHONE_STORAGE_KEY) || "";
    } catch {
      // Ignore storage failures
    }
    $("sms-target-phone").addEventListener("input", (e) => {
      try {
        localStorage.setItem(SMS_PHONE_STORAGE_KEY, e.target.value.trim());
      } catch {
        // Ignore storage failures
      }
      renderSmsTools();
    });

    // PF:i/N Decoder
    $("btn-decode-pf").addEventListener("click", decodePfChunks);
    $("btn-clear-pf").addEventListener("click", () => {
      $("pf-input").value = "";
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      showBanner("pf-status", "");
      if (state.pfBlobUrl) {
        URL.revokeObjectURL(state.pfBlobUrl);
        state.pfBlobUrl = null;
      }
    });

    // Confirmation modal
    $("btn-confirm-cancel").addEventListener("click", closeConfirmModal);
    $("btn-confirm-ok").addEventListener("click", () => {
      const cmd = state.pendingConfirmCmd;
      closeConfirmModal();
      if (cmd) dispatchCommand(cmd);
    });
    $("confirm-modal").addEventListener("click", (e) => {
      if (e.target === $("confirm-modal")) closeConfirmModal();
    });

    // Lightbox modal
    $("btn-lb-close").addEventListener("click", closeLightbox);
    $("btn-lb-prev").addEventListener("click", () => {
      if (state.lightboxIndex > 0) {
        state.lightboxIndex -= 1;
        updateLightboxContent();
      }
    });
    $("btn-lb-next").addEventListener("click", () => {
      if (state.lightboxIndex < state.photos.length - 1) {
        state.lightboxIndex += 1;
        updateLightboxContent();
      }
    });
    $("btn-lb-map").addEventListener("click", () => {
      const item = state.photos[state.lightboxIndex];
      closeLightbox();
      if (item?.row) focusRowOnMap(item.row.id);
    });
    $("lightbox-modal").addEventListener("click", (e) => {
      if (e.target === $("lightbox-modal")) closeLightbox();
    });

    // Keyboard shortcuts for modals
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape") {
        if (!$("lightbox-modal").classList.contains("hidden")) closeLightbox();
        if (!$("confirm-modal").classList.contains("hidden")) closeConfirmModal();
      } else if (!$("lightbox-modal").classList.contains("hidden")) {
        if (e.key === "ArrowLeft" && state.lightboxIndex > 0) {
          state.lightboxIndex -= 1;
          updateLightboxContent();
        } else if (e.key === "ArrowRight" && state.lightboxIndex < state.photos.length - 1) {
          state.lightboxIndex += 1;
          updateLightboxContent();
        }
      }
    });

    // Delegated clicks across dynamic UI
    document.addEventListener("click", (e) => {
      const revealBtn = e.target.closest("[data-toggle-reveal]");
      if (revealBtn) {
        e.stopPropagation();
        const id = revealBtn.dataset.toggleReveal;
        if (state.revealedIds.has(id)) state.revealedIds.delete(id);
        else state.revealedIds.add(id);
        renderDeviceCards();
        return;
      }

      const copyBtn = e.target.closest("[data-copy-id]");
      if (copyBtn) {
        e.stopPropagation();
        copyText(copyBtn.dataset.copyId, "Device ID copied");
        return;
      }

      const devCard = e.target.closest("[data-select-device]");
      if (devCard) {
        selectDevice(devCard.dataset.selectDevice);
        return;
      }

      const tabBtn = e.target.closest("[data-tab]");
      if (tabBtn) {
        switchTab(tabBtn.dataset.tab);
        return;
      }

      const gotoBtn = e.target.closest("[data-goto-tab]");
      if (gotoBtn) {
        switchTab(gotoBtn.dataset.gotoTab);
        return;
      }

      const cmdBtn = e.target.closest("[data-cmd]");
      if (cmdBtn) {
        requestSendCommand(cmdBtn.dataset.cmd);
        return;
      }

      const catBtn = e.target.closest("[data-cat]");
      if (catBtn) {
        state.filterCategory = catBtn.dataset.cat;
        document.querySelectorAll("[data-cat]").forEach((b) => {
          b.classList.toggle("active", b.dataset.cat === state.filterCategory);
        });
        renderHistoryList();
        return;
      }

      const mapBtn = e.target.closest("[data-focus-map]");
      if (mapBtn) {
        focusRowOnMap(mapBtn.dataset.focusMap);
        return;
      }

      const lbBtn = e.target.closest("[data-open-lightbox]");
      if (lbBtn) {
        const idx = Number(lbBtn.dataset.openLightbox);
        if (idx >= 0) openLightbox(idx);
        return;
      }

      const smsBtn = e.target.closest("[data-copy-sms]");
      if (smsBtn) {
        copyText(smsBtn.dataset.copySms, `Copied: ${smsBtn.dataset.copySms}`);
      }
    });
  }

  // -------- Bootstrap --------
  async function init() {
    if (!window.supabase || !SUPABASE_URL || !SUPABASE_ANON_KEY) {
      showBanner("auth-status", "Dashboard configuration missing. Check web_dashboard/config.js.", "error");
      return;
    }

    state.sb = window.supabase.createClient(SUPABASE_URL, SUPABASE_ANON_KEY);
    bindEvents();
    renderSmsTools();

    state.sb.auth.onAuthStateChange((event, session) => {
      if (event === "SIGNED_OUT" && state.session) {
        signOut();
      } else if (event === "TOKEN_REFRESHED" && session) {
        state.session = session;
      }
    });

    try {
      const { data } = await state.sb.auth.getSession();
      if (data?.session) {
        await enterDashboard(data.session);
      }
    } catch {
      showBanner("auth-status", "Could not restore previous session. Please sign in again.", "warn");
    }
  }

  init();
})();
