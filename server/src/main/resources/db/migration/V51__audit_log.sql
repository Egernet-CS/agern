-- The audit log (docs/ARCHITECTURE.md §4 "Audit log") takes rows only: no change and no removal. The reference to the user
-- goes, since clearing it would be a change; the name is in the row.
ALTER TABLE auth_audit DROP CONSTRAINT auth_audit_user_id_fkey;
ALTER TABLE auth_audit ADD COLUMN session_id UUID;  -- web_sessions.public_id, deliberately no reference

CREATE FUNCTION auth_audit_append_only() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'auth_audit is append-only';
END $$;
CREATE TRIGGER auth_audit_no_change BEFORE UPDATE OR DELETE ON auth_audit FOR EACH ROW EXECUTE FUNCTION auth_audit_append_only();
CREATE TRIGGER auth_audit_no_truncate BEFORE TRUNCATE ON auth_audit FOR EACH STATEMENT EXECUTE FUNCTION auth_audit_append_only();
