-- Structured verdicts (docs/ARCHITECTURE.md §6 "Verdicts", "Escalation blockers").
-- stages.details: what a structured verdict says besides summary and findings (headline, checked items; the approver's
-- blockers, evidence and notes). runs.escalation: the approver's structured escalation with the owner's progress on its
-- blockers. Both nullable, no backfill: old stages and runs keep NULL.
ALTER TABLE stages ADD COLUMN details JSONB;
ALTER TABLE runs ADD COLUMN escalation JSONB;
