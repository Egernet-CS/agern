-- What a chat agent or a personal MCP token asked for and a person must confirm in the web UI before Agern does it
-- (docs/ARCHITECTURE.md §7 "Confirmations").
CREATE TABLE confirmations (
  id UUID PRIMARY KEY,
  kind TEXT NOT NULL,
  repo TEXT NOT NULL,
  -- The only user who can confirm it: the owner of the chat or token.
  owner_id UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  -- The chat it came from; null for a personal token, whose name is kept.
  session_id UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
  token_name TEXT,
  -- What exactly is confirmed: JSON of ConfirmationTarget.
  target JSONB NOT NULL,
  status TEXT NOT NULL DEFAULT 'pending'
    CHECK (status IN ('pending', 'running', 'done', 'failed', 'declined', 'expired', 'lapsed')),
  result TEXT,
  created_at TIMESTAMPTZ NOT NULL,
  expires_at TIMESTAMPTZ NOT NULL,
  decided_at TIMESTAMPTZ
);
CREATE INDEX confirmations_owner_idx ON confirmations(owner_id, created_at DESC);
