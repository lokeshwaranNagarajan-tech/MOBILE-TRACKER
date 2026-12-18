import { createClient } from "https://esm.sh/@supabase/supabase-js@2";
import nodemailer from "npm:nodemailer@6.9.13";

interface PhotoAlertPayload {
  to?: string;
  bound_email?: string;
  subject?: string;
  device_id?: string;
  photo_url?: string;
  photo_path?: string;
  storage_path?: string;
  maps_url?: string;
  timestamp?: string;
  carrier?: string;
  battery?: string;
  battery_pct?: string;
  message?: string;
}

const corsHeaders = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Headers": "authorization, x-client-info, apikey, content-type",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
};

function escapeHtml(input: string): string {
  return input
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }

  if (req.method !== "POST") {
    return new Response(
      JSON.stringify({ ok: false, error: "Method not allowed" }),
      { status: 405, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  let body: PhotoAlertPayload;
  try {
    body = await req.json();
  } catch {
    return new Response(
      JSON.stringify({ ok: false, error: "Invalid JSON payload" }),
      { status: 400, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  const recipient = (body.to || body.bound_email || "").trim().toLowerCase();
  const deviceId = (body.device_id || "").trim();
  const photoUrl = (body.photo_url || "").trim();
  const photoPath = (body.photo_path || body.storage_path || "").trim();
  const mapsUrl = (body.maps_url || "GPS:Unavailable").trim();
  const timestamp = (body.timestamp || new Date().toISOString()).trim();
  const carrier = (body.carrier || "Unknown").trim();
  const battery = (body.battery || body.battery_pct || "N/A").trim();
  const subject = (body.subject || `Recovery Sentinel Front Photo [${deviceId}]`).trim();

  if (!recipient || !deviceId || !photoUrl) {
    return new Response(
      JSON.stringify({ ok: false, error: "Missing recipient, device_id, or photo_url" }),
      { status: 400, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  // Verify the recipient matches this device_id in public.device_bindings
  const supabaseUrl = Deno.env.get("SUPABASE_URL") || "";
  const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") || "";
  if (!supabaseUrl || !serviceRoleKey) {
    return new Response(
      JSON.stringify({ ok: false, error: "Supabase service environment not configured" }),
      { status: 500, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  const admin = createClient(supabaseUrl, serviceRoleKey);
  const { data: binding, error: bindErr } = await admin
    .from("device_bindings")
    .select("device_id, bound_email")
    .eq("device_id", deviceId)
    .limit(1)
    .maybeSingle();

  if (bindErr) {
    return new Response(
      JSON.stringify({ ok: false, error: `Binding check failed: ${bindErr.message}` }),
      { status: 500, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  if (!binding || binding.bound_email.trim().toLowerCase() !== recipient) {
    return new Response(
      JSON.stringify({ ok: false, error: "Recipient does not match bound device owner" }),
      { status: 403, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  const textBody = [
    `Recovery Sentinel Front Photo Alert`,
    `Device ID: ${deviceId}`,
    `Captured At: ${timestamp}`,
    `Battery: ${battery}`,
    `Carrier: ${carrier}`,
    `Location: ${mapsUrl}`,
    `Storage Path: ${photoPath || "N/A"}`,
    `View Photo: ${photoUrl}`,
  ].join("\n");

  const htmlBody = `
    <div style="font-family:system-ui,-apple-system,sans-serif;background:#070c17;color:#e2e8f0;padding:20px;border-radius:12px;">
      <h2 style="margin:0 0 12px;color:#00e5ff;">Recovery Sentinel Front Photo</h2>
      <p style="margin:4px 0;"><strong>Device ID:</strong> <code>${escapeHtml(deviceId)}</code></p>
      <p style="margin:4px 0;"><strong>Captured At:</strong> ${escapeHtml(timestamp)}</p>
      <p style="margin:4px 0;"><strong>Battery:</strong> ${escapeHtml(battery)}</p>
      <p style="margin:4px 0;"><strong>Carrier:</strong> ${escapeHtml(carrier)}</p>
      <p style="margin:4px 0;"><strong>Location:</strong> <a href="${escapeHtml(mapsUrl)}" style="color:#00e676;">${escapeHtml(mapsUrl)}</a></p>
      ${photoPath ? `<p style="margin:4px 0;"><strong>Storage Path:</strong> <code>${escapeHtml(photoPath)}</code></p>` : ""}
      <p style="margin:14px 0;">
        <a href="${escapeHtml(photoUrl)}" style="display:inline-block;background:#00e5ff;color:#060911;padding:10px 16px;border-radius:8px;text-decoration:none;font-weight:700;">
          Open Captured Photo
        </a>
      </p>
      <img src="${escapeHtml(photoUrl)}" alt="Front Capture" style="max-width:100%;border-radius:10px;border:1px solid #1e293b;" />
    </div>
  `;

  // Option 1: Resend API (recommended; zero SMTP port issues)
  const resendApiKey = Deno.env.get("RESEND_API_KEY") || "";
  const mailFrom = Deno.env.get("MAIL_FROM") || "Recovery Sentinel <onboarding@resend.dev>";

  if (resendApiKey) {
    const resendResp = await fetch("https://api.resend.com/emails", {
      method: "POST",
      headers: {
        Authorization: `Bearer ${resendApiKey}`,
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        from: mailFrom,
        to: [recipient],
        subject,
        text: textBody,
        html: htmlBody,
      }),
    });

    const resendText = await resendResp.text();
    if (!resendResp.ok) {
      return new Response(
        JSON.stringify({ ok: false, error: `Resend HTTP ${resendResp.status}: ${resendText.slice(0, 180)}` }),
        { status: 502, headers: { ...corsHeaders, "Content-Type": "application/json" } },
      );
    }

    return new Response(
      JSON.stringify({ ok: true, provider: "resend", detail: resendText.slice(0, 180) }),
      { status: 200, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  // Option 2: SMTP (e.g. Gmail App Password via SMTP_HOST=smtp.gmail.com, SMTP_PORT=465)
  const smtpHost = Deno.env.get("SMTP_HOST") || "smtp.gmail.com";
  const smtpPort = Number(Deno.env.get("SMTP_PORT") || "465");
  const smtpUser = Deno.env.get("SMTP_USER") || "";
  const smtpPass = Deno.env.get("SMTP_PASS") || "";

  if (smtpUser && smtpPass) {
    const transporter = nodemailer.createTransport({
      host: smtpHost,
      port: smtpPort,
      secure: smtpPort === 465,
      auth: { user: smtpUser, pass: smtpPass },
    });

    const info = await transporter.sendMail({
      from: Deno.env.get("MAIL_FROM") || smtpUser,
      to: recipient,
      subject,
      text: textBody,
      html: htmlBody,
    });

    return new Response(
      JSON.stringify({ ok: true, provider: "smtp", messageId: info.messageId }),
      { status: 200, headers: { ...corsHeaders, "Content-Type": "application/json" } },
    );
  }

  return new Response(
    JSON.stringify({
      ok: false,
      error: "Email provider not configured. Set RESEND_API_KEY or SMTP_USER + SMTP_PASS secrets.",
    }),
    { status: 500, headers: { ...corsHeaders, "Content-Type": "application/json" } },
  );
});
