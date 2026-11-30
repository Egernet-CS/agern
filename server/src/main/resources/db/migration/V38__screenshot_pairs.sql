-- Before/after screenshot pairs (docs/ARCHITECTURE.md §6 "Screenshots"). A paired screenshot has a pair id (scoped to the
-- run and the stage's role) and a side; the server records where it was taken (ref name and commit). github_url: where
-- the image was uploaded for the pull request comment (branch agern-screenshots), null when it was not.
ALTER TABLE stage_screenshots
    ADD COLUMN pair TEXT,
    ADD COLUMN side TEXT,
    ADD COLUMN commit_sha TEXT,
    ADD COLUMN ref_name TEXT,
    ADD COLUMN github_url TEXT,
    ADD CONSTRAINT stage_screenshots_pair_side CHECK ((pair IS NULL) = (side IS NULL) AND (side IS NULL OR side IN ('before', 'after')));
CREATE UNIQUE INDEX stage_screenshots_pair ON stage_screenshots(stage_id, pair, side) WHERE pair IS NOT NULL;
-- The run's one "Agern: before/after screenshots" comment on its pull request, edited after later rounds.
ALTER TABLE runs ADD COLUMN screenshots_comment_id BIGINT;
