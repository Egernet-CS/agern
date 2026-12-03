-- Failed checks before a merge (docs/ARCHITECTURE.md §6 "Checks before a merge", "Automatic re-run", "Watching after a
-- failure"). Per run: the re-runs Agern requested (a JSON list of RunCheckRerunDto, newest 20; null: none) and the head
-- commit a needs_human run is watched (and pinned) for, until when.
ALTER TABLE runs
  ADD COLUMN check_reruns JSONB,
  ADD COLUMN checks_watch_sha TEXT,
  ADD COLUMN checks_watch_until TIMESTAMPTZ;

-- Per project: whether failed checks that look like cancellations, timeouts or infrastructure trouble are re-run once per
-- head commit. Existing projects get it on.
ALTER TABLE project_settings ADD COLUMN rerun_checks BOOLEAN NOT NULL DEFAULT true;
