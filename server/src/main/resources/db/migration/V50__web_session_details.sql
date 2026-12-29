-- Web sessions with an idle and an absolute limit, a list for their owner and a time for the last second factor
-- (docs/ARCHITECTURE.md §4 "Sessions"). Sessions from before have none of it and may have been used over plain HTTP: all end.
DELETE FROM web_sessions;
ALTER TABLE web_sessions
  -- Names the session in the list, the audit log and the server log; unlike `id` it says nothing about the cookie.
  ADD COLUMN public_id UUID NOT NULL UNIQUE,
  ADD COLUMN last_used_at TIMESTAMPTZ NOT NULL,
  ADD COLUMN remote TEXT,
  ADD COLUMN user_agent TEXT,
  ADD COLUMN second_factor_at TIMESTAMPTZ;
