-- Close the two public tables that shipped without RLS (Supabase CRITICAL
-- rls_disabled_in_public). Same pattern as 0001_accounts / notebook_logs:
-- enable RLS, revoke anon/authenticated, no policies — sync uses the
-- table-owner / service_role path and bypasses RLS.

DO $$
BEGIN
  IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
    EXECUTE 'ALTER TABLE page_links ENABLE ROW LEVEL SECURITY';
    EXECUTE 'ALTER TABLE account_migrations ENABLE ROW LEVEL SECURITY';
    EXECUTE 'REVOKE ALL ON TABLE page_links, account_migrations FROM anon, authenticated';
  END IF;
END $$;
