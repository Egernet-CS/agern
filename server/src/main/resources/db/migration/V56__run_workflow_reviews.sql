-- Workflow and action files a run may not send to GitHub before its owner allowed them (docs/ARCHITECTURE.md §6 "Workflow
-- files"): the last set a push was stopped for, and the owner's approval of exactly that set.
CREATE TABLE run_workflow_reviews (
  run_id      UUID PRIMARY KEY REFERENCES runs(id) ON DELETE CASCADE,
  -- Identifies the set: every path with its mode and blob id.
  key         TEXT NOT NULL,
  head_sha    TEXT NOT NULL,
  base        TEXT NOT NULL,
  files       JSONB NOT NULL,
  -- From the base branch to the commit; null when it is too large to be shown (it cannot be approved then).
  diff        TEXT,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  approved_by TEXT,
  approved_at TIMESTAMPTZ
);
