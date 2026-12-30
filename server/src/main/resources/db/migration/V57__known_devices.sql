-- Computers a user proved with a code (docs/ARCHITECTURE.md §4 "Known computers"): the public half of a key the browser keeps.
CREATE TABLE known_devices (
  id UUID PRIMARY KEY,
  user_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  -- SHA-256 (hex) of public_key; one browser may be known to several users.
  key_id TEXT NOT NULL,
  public_key BYTEA NOT NULL,
  user_agent TEXT,
  remote TEXT,
  created_at TIMESTAMPTZ NOT NULL,
  proved_at TIMESTAMPTZ NOT NULL,
  last_used_at TIMESTAMPTZ NOT NULL,
  UNIQUE (user_id, key_id)
);
