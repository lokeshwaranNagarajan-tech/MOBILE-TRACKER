-- Recovery Sentinel: Complete Supabase Schema, RPCs, Grants, RLS & Storage
-- Project: trckepqllgfzirlwmudc

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- 1. Device Bindings Table (1 Email = 1 Immutable Widevine Device ID)
CREATE TABLE IF NOT EXISTS public.device_bindings (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id TEXT NOT NULL UNIQUE CHECK (length(trim(device_id)) > 0),
  bound_email TEXT NOT NULL CHECK (length(trim(bound_email)) > 0),
  device_model TEXT DEFAULT 'Android',
  is_active BOOLEAN NOT NULL DEFAULT TRUE,
  bound_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_device_bindings_unique_email
  ON public.device_bindings (lower(trim(bound_email)));

-- Prevent mutation of immutable Widevine device_id
CREATE OR REPLACE FUNCTION public.prevent_device_id_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
  IF NEW.device_id IS DISTINCT FROM OLD.device_id THEN
    RAISE EXCEPTION 'device_id is immutable and cannot be modified';
  END IF;
  NEW.updated_at := NOW();
  RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_prevent_device_id_mutation ON public.device_bindings;
CREATE TRIGGER trg_prevent_device_id_mutation
BEFORE UPDATE ON public.device_bindings
FOR EACH ROW
EXECUTE FUNCTION public.prevent_device_id_mutation();

-- Drop legacy/conflicting signatures before recreating
DROP FUNCTION IF EXISTS public.bind_device_email(TEXT, TEXT, TEXT);
DROP FUNCTION IF EXISTS public.get_my_device_id();
DROP FUNCTION IF EXISTS public.verify_forgot_mail_binding(TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT, TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT, TEXT, TEXT);
DROP FUNCTION IF EXISTS public.get_bound_email_for_device(TEXT);

-- 2. Bind RPC (Strict 1-Email-to-1-Device, zero bound-email leak on conflict)
CREATE OR REPLACE FUNCTION public.bind_device_email(
  p_device_id TEXT,
  p_email TEXT,
  p_device_model TEXT DEFAULT 'Android'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_device_id TEXT := trim(COALESCE(p_device_id, ''));
  v_email TEXT := lower(trim(COALESCE(p_email, '')));
  v_existing RECORD;
BEGIN
  IF v_device_id = '' OR v_email = '' THEN
    RETURN jsonb_build_object(
      'ok', FALSE,
      'message', 'device_id and email are required'
    );
  END IF;

  -- Check if this device_id is already bound
  SELECT device_id, bound_email
    INTO v_existing
    FROM public.device_bindings
   WHERE device_id = v_device_id
   LIMIT 1;

  IF FOUND THEN
    IF lower(trim(v_existing.bound_email)) <> v_email THEN
      RETURN jsonb_build_object(
        'ok', FALSE,
        'device_id', v_existing.device_id,
        'message', 'This device is already bound to another account.'
      );
    END IF;

    UPDATE public.device_bindings
       SET device_model = COALESCE(NULLIF(trim(p_device_model), ''), device_model),
           is_active = TRUE
     WHERE device_id = v_device_id;

    RETURN jsonb_build_object(
      'ok', TRUE,
      'bound_email', v_existing.bound_email,
      'device_id', v_existing.device_id,
      'message', format('Logged in & bound to %s', v_existing.device_id)
    );
  END IF;

  -- Check if this email is already bound to another device
  SELECT device_id, bound_email
    INTO v_existing
    FROM public.device_bindings
   WHERE lower(trim(bound_email)) = v_email
   LIMIT 1;

  IF FOUND THEN
    RETURN jsonb_build_object(
      'ok', FALSE,
      'message', 'This email is already bound to another device.'
    );
  END IF;

  INSERT INTO public.device_bindings (device_id, bound_email, device_model)
  VALUES (v_device_id, v_email, COALESCE(NULLIF(trim(p_device_model), ''), 'Android'));

  RETURN jsonb_build_object(
    'ok', TRUE,
    'bound_email', v_email,
    'device_id', v_device_id,
    'message', format('Logged in & bound to %s', v_device_id)
  );
END;
$$;

-- 3. Recovery Lookup RPC (for Biometric-first Forgot Mail / Recover Account flow)
CREATE OR REPLACE FUNCTION public.get_bound_email_for_device(
  p_device_id TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_device_id TEXT := trim(COALESCE(p_device_id, ''));
  v_row RECORD;
  v_email TEXT;
  v_local TEXT;
  v_domain TEXT;
  v_masked TEXT;
BEGIN
  IF v_device_id = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Device ID is required.');
  END IF;

  SELECT device_id, bound_email, device_model, bound_at
    INTO v_row
    FROM public.device_bindings
   WHERE device_id = v_device_id
   LIMIT 1;

  IF NOT FOUND OR length(trim(COALESCE(v_row.bound_email, ''))) = 0 THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'No account is bound to this device yet.');
  END IF;

  v_email := lower(trim(v_row.bound_email));
  v_local := split_part(v_email, '@', 1);
  v_domain := split_part(v_email, '@', 2);

  IF length(v_local) >= 4 THEN
    v_masked := left(v_local, 2) || '****' || right(v_local, 2) || '@' || v_domain;
  ELSIF length(v_local) >= 2 THEN
    v_masked := left(v_local, 1) || '****' || right(v_local, 1) || '@' || v_domain;
  ELSE
    v_masked := left(v_local, 1) || '****@' || v_domain;
  END IF;

  RETURN jsonb_build_object(
    'ok', TRUE,
    'device_id', v_row.device_id,
    'bound_email', v_email,
    'masked_email', v_masked,
    'device_model', COALESCE(v_row.device_model, 'Android'),
    'bound_at', v_row.bound_at
  );
END;
$$;

-- 4. Device Locations & Telemetry Events Table
CREATE TABLE IF NOT EXISTS public.device_locations (
  id BIGSERIAL PRIMARY KEY,
  device_id TEXT,
  bound_email TEXT,
  device_email TEXT,
  tag TEXT,
  event_type TEXT,
  event_reason TEXT,
  event_timestamp TIMESTAMPTZ,
  lat DOUBLE PRECISION,
  lon DOUBLE PRECISION,
  maps_url TEXT,
  carrier_summary TEXT,
  sim_numbers_summary TEXT,
  active_sim_count INTEGER DEFAULT 0,
  photo_path TEXT,
  photo_url TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.device_locations
  ADD COLUMN IF NOT EXISTS device_id TEXT,
  ADD COLUMN IF NOT EXISTS bound_email TEXT,
  ADD COLUMN IF NOT EXISTS device_email TEXT,
  ADD COLUMN IF NOT EXISTS tag TEXT,
  ADD COLUMN IF NOT EXISTS event_type TEXT,
  ADD COLUMN IF NOT EXISTS event_reason TEXT,
  ADD COLUMN IF NOT EXISTS event_timestamp TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS photo_path TEXT,
  ADD COLUMN IF NOT EXISTS photo_url TEXT,
  ADD COLUMN IF NOT EXISTS battery_pct INTEGER,
  ADD COLUMN IF NOT EXISTS accuracy_m DOUBLE PRECISION,
  ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

-- 5. Strict Grants & RLS (No client unbind/delete/update)
REVOKE ALL ON public.device_bindings FROM anon;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON public.device_bindings FROM authenticated;
REVOKE ALL ON public.device_locations FROM anon;

GRANT USAGE ON SCHEMA public TO anon, authenticated;
GRANT SELECT ON public.device_bindings TO authenticated;
GRANT SELECT ON public.device_locations TO authenticated;
GRANT INSERT ON public.device_locations TO anon, authenticated;

REVOKE ALL ON FUNCTION public.bind_device_email(TEXT, TEXT, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.bind_device_email(TEXT, TEXT, TEXT) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.get_bound_email_for_device(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_bound_email_for_device(TEXT) TO anon, authenticated;

ALTER TABLE public.device_bindings ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS "Read own bindings only" ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_select_policy ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_select_own ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_insert_policy ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_update_policy ON public.device_bindings;

CREATE POLICY device_bindings_select_own ON public.device_bindings
  FOR SELECT TO authenticated
  USING (lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', ''))));

ALTER TABLE public.device_locations ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS "Read own device locations only" ON public.device_locations;
DROP POLICY IF EXISTS device_locations_insert_policy ON public.device_locations;
DROP POLICY IF EXISTS device_locations_insert_device ON public.device_locations;
DROP POLICY IF EXISTS device_locations_select_policy ON public.device_locations;
DROP POLICY IF EXISTS device_locations_select_own ON public.device_locations;

CREATE POLICY device_locations_insert_device ON public.device_locations
  FOR INSERT TO anon, authenticated
  WITH CHECK (
    length(trim(COALESCE(device_id, ''))) > 0
    OR length(trim(COALESCE(device_email, ''))) > 0
  );

CREATE POLICY device_locations_select_own ON public.device_locations
  FOR SELECT TO authenticated
  USING (
    EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_locations.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

-- 6. Storage Bucket & Policies for SEND THE PHOTOFRONT
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES ('device-captures', 'device-captures', TRUE, 5242880, ARRAY['image/jpeg', 'image/jpg'])
ON CONFLICT (id) DO NOTHING;

DROP POLICY IF EXISTS device_captures_insert_device ON storage.objects;
CREATE POLICY device_captures_insert_device ON storage.objects
  FOR INSERT TO anon, authenticated
  WITH CHECK (
    bucket_id = 'device-captures'
    AND (storage.foldername(name))[1] LIKE 'WD-%'
  );

DROP POLICY IF EXISTS device_captures_select_own ON storage.objects;
CREATE POLICY device_captures_select_own ON storage.objects
  FOR SELECT TO authenticated
  USING (
    bucket_id = 'device-captures'
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE (storage.foldername(name))[1] = b.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

-- 7. Remote Web Commands Table & Strict Owner RLS (fullAdmin DeviceCommandPoller + Web Dashboard)
CREATE TABLE IF NOT EXISTS public.device_commands (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id TEXT NOT NULL CHECK (length(trim(device_id)) > 0),
  bound_email TEXT NOT NULL CHECK (length(trim(bound_email)) > 0),
  user_id UUID NULL,
  command TEXT NOT NULL,
  payload JSONB NULL DEFAULT '{}'::jsonb,
  status TEXT NOT NULL DEFAULT 'PENDING',
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  executed_at TIMESTAMPTZ NULL,
  result JSONB NULL
);

ALTER TABLE public.device_commands
  DROP CONSTRAINT IF EXISTS device_commands_status_check;

ALTER TABLE public.device_commands
  ADD CONSTRAINT device_commands_status_check
  CHECK (status IN ('PENDING', 'SENT', 'DONE', 'FAILED'));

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

CREATE INDEX IF NOT EXISTS idx_device_commands_poll
  ON public.device_commands (device_id, bound_email, status, created_at);

CREATE INDEX IF NOT EXISTS idx_device_locations_device_id_desc
  ON public.device_locations (device_id, id DESC);

REVOKE ALL ON public.device_commands FROM anon;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.device_commands TO authenticated;

ALTER TABLE public.device_commands ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS owner_manage_commands_by_email ON public.device_commands;
CREATE POLICY owner_manage_commands_by_email ON public.device_commands
  FOR ALL TO authenticated
  USING (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_commands.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  )
  WITH CHECK (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_commands.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

-- 8. Supabase Realtime Publication (idempotent)
DO $$
DECLARE
  v_table TEXT;
BEGIN
  FOREACH v_table IN ARRAY ARRAY['device_locations', 'device_commands', 'device_bindings']
  LOOP
    IF NOT EXISTS (
      SELECT 1
      FROM pg_publication_tables
      WHERE pubname = 'supabase_realtime'
        AND schemaname = 'public'
        AND tablename = v_table
    ) THEN
      EXECUTE format('ALTER PUBLICATION supabase_realtime ADD TABLE public.%I', v_table);
    END IF;
  END LOOP;
END;
$$;