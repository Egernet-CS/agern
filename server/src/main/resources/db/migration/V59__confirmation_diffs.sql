-- The change of every protected file of a chat's push, as the person reads it before confirming (docs/ARCHITECTURE.md §7
-- "Confirmations"). Apart from the request, whose list is read all the time; gone once the request is decided.
CREATE TABLE confirmation_diffs (
  confirmation_id UUID PRIMARY KEY REFERENCES confirmations(id) ON DELETE CASCADE,
  files JSONB NOT NULL
);
