-- Who may still use Agern (docs/ARCHITECTURE.md §4 "Removed users"), and the directory entry behind an account, so another
-- spelling or alias of a login name is the same account.
ALTER TABLE users
  ADD COLUMN disabled_at TIMESTAMPTZ,     -- an admin closed the account
  ADD COLUMN missing_since TIMESTAMPTZ,   -- the login provider says the account no longer exists
  ADD COLUMN directory_dn TEXT;           -- normalized DN of the LDAP entry
CREATE UNIQUE INDEX users_directory_dn ON users(directory_dn) WHERE directory_dn IS NOT NULL;
CREATE INDEX users_username_ci ON users(lower(username));
