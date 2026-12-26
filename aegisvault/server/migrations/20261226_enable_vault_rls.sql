-- TELEVAULT: enable Row Level Security on all vault tables.
--
-- Why: Supabase Security Advisor flagged vault_tombstones, vault_accounts,
-- vault_key_backup, vault_items and vault_sessions as "RLS Disabled in
-- Public" — with RLS off, the `authenticated` PostgREST role held SELECT
-- grants on every one of them, so any Supabase-authenticated client could
-- read vault metadata, session-token hashes and the encrypted master-key
-- backup directly, bypassing the bridge entirely.
--
-- Design (preserves the Firebase-auth architecture):
--   * RLS is enabled with NO policies. Firebase UIDs are not Supabase
--     auth.uid() values, so auth-based policies would be both wrong and
--     an "Auth RLS Initialization Plan" performance trap; direct client
--     access is simply denied.
--   * Table privileges for anon/authenticated are revoked outright.
--   * The bridge connects directly as postgres (DATABASE_URL) or via the
--     service_role key (PostgREST fallback) — both roles carry BYPASSRLS,
--     so backend reads/writes are unaffected. service_role also gets an
--     explicit GRANT for clarity on PostgREST deployments.
--
-- Idempotent and safe to re-run: ALTER ... ENABLE is a no-op when already
-- enabled, REVOKE/GRANT are idempotent, missing tables/roles are skipped
-- (plain-PostgreSQL deployments have no anon/authenticated/service_role).

do $$
declare
  t text;
  vault_tables text[] := array[
    'vault_tombstones',
    'vault_accounts',
    'vault_key_backup',
    'vault_items',
    'vault_sessions'
  ];
begin
  foreach t in array vault_tables loop
    if to_regclass('public.' || t) is null then
      raise notice 'skipping %: table does not exist', t;
      continue;
    end if;

    execute format('alter table public.%I enable row level security', t);

    if exists (select 1 from pg_roles where rolname = 'anon') then
      execute format('revoke all on public.%I from anon', t);
    end if;
    if exists (select 1 from pg_roles where rolname = 'authenticated') then
      execute format('revoke all on public.%I from authenticated', t);
    end if;
    if exists (select 1 from pg_roles where rolname = 'service_role') then
      execute format('grant all on public.%I to service_role', t);
    end if;
  end loop;
end $$;
