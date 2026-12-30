-- An approval of a run's merge is bound to the commit and base branch it was given for (docs/ARCHITECTURE.md §6 "What an
-- approval covers"). gate_*: what the run's last review round looked at; approved_*: what the current approval covers;
-- merge_target: the target last shown to people (JSON of RunMergeTargetDto). Runs from before have none of them: they
-- need a new approval.
ALTER TABLE runs ADD COLUMN gate_sha TEXT;
ALTER TABLE runs ADD COLUMN gate_base TEXT;
ALTER TABLE runs ADD COLUMN gate_reviewed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE runs ADD COLUMN approved_sha TEXT;
ALTER TABLE runs ADD COLUMN approved_base TEXT;
ALTER TABLE runs ADD COLUMN approved_protected BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE runs ADD COLUMN merge_target JSONB;
