-- A release approval holds for the commits and target branches it was given for, and an automatic release merges only
-- commits Agern itself put on the release branches (docs/ARCHITECTURE.md §6 "What an approval covers"). A pending approval
-- from before has no target recorded and must be given again.
ALTER TABLE releases ADD COLUMN approved_base TEXT;
-- JSON of ReleaseHeadReviewDto: what the current head commits contain that a person must look at.
ALTER TABLE releases ADD COLUMN head_review JSONB;

-- The commits Agern put on a release's branches: merged runs, "Bring up to date" and moved submodule pointers.
CREATE TABLE release_commits (
  release_id UUID NOT NULL REFERENCES releases(id) ON DELETE CASCADE,
  repo TEXT NOT NULL,
  sha TEXT NOT NULL,
  added_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (release_id, repo, sha)
);
