-- Review runs (docs/ARCHITECTURE.md §6 "Review runs"): a run of kind 'review' takes a pull request a person opened on
-- GitHub through the reviewers, the approver and the merge gate. It keeps what it reviewed in `review` (author, head
-- ref, the reviewed commit, base ref, linked issue, commit authors for the squash commit), and is found by pull request.
ALTER TABLE runs DROP CONSTRAINT IF EXISTS runs_kind_check;
ALTER TABLE runs ADD CONSTRAINT runs_kind_check CHECK (kind IN ('issue', 'sync', 'review'));
ALTER TABLE runs ADD COLUMN review JSONB;
CREATE INDEX runs_pr_number_idx ON runs (pr_number) WHERE pr_number IS NOT NULL;
