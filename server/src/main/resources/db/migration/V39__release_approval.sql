-- Approved, waiting for checks (docs/ARCHITECTURE.md §6 "Releasing"): an approval of a release whose checks have not
-- passed yet is kept until Agern merges it (or withdraws it). `checks_info` holds what the checks add up to besides their
-- state ({"passed", "total", "items", "ruleBlockers"}, like runs.checks). `approved_key` is the head commit (or, for a
-- release of several repositories, the hash over their head commits) the approval holds for; `merge_blocked_key` /
-- `merge_blocked_at` the head GitHub last refused to merge because of its required checks, and when.
ALTER TABLE releases ADD COLUMN checks_info JSONB,
                     ADD COLUMN approved_by UUID REFERENCES users(id) ON DELETE SET NULL,
                     ADD COLUMN approved_at TIMESTAMPTZ,
                     ADD COLUMN approved_key TEXT,
                     ADD COLUMN merge_blocked_key TEXT,
                     ADD COLUMN merge_blocked_at TIMESTAMPTZ;

ALTER TABLE release_repos ADD COLUMN checks_info JSONB;

-- The approval history of a release: approvals, withdrawals, failed checks, refused merges and the release itself.
CREATE TABLE release_events (
    id         BIGSERIAL PRIMARY KEY,
    release_id UUID NOT NULL REFERENCES releases(id) ON DELETE CASCADE,
    at         TIMESTAMPTZ NOT NULL,
    kind       TEXT NOT NULL,
    actor      TEXT,
    text       TEXT NOT NULL
);
CREATE INDEX release_events_release ON release_events(release_id, id);
