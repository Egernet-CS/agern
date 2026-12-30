-- The branches Agern pushed for chats (docs/ARCHITECTURE.md §7 "Branches of a chat"): a chat's agent can only have a branch
-- pushed that was made this way, by a chat of the same user.
CREATE TABLE chat_branches (
  repo       TEXT NOT NULL,
  branch     TEXT NOT NULL,
  owner_id   UUID NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  -- The chat that pushed it first.
  session_id UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX chat_branches_name ON chat_branches (lower(repo), branch);
