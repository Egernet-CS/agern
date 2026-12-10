-- External pull requests in a release (docs/ARCHITECTURE.md §6 "Releases", "External pull requests"): a pull request a
-- person opened on GitHub against `release/<name>` can be an item of the release's order (`release_issues.pull`, keyed by
-- its number: issues and pull requests of one repository share one number sequence), and every external pull request
-- Agern saw against the release branch is kept in `release_pulls`, so merged and closed ones stay visible.
ALTER TABLE release_issues ADD COLUMN pull BOOLEAN NOT NULL DEFAULT false;
CREATE TABLE release_pulls (
    release_id    UUID NOT NULL REFERENCES releases(id) ON DELETE CASCADE,
    repo          TEXT NOT NULL,
    pr_number     INT  NOT NULL,
    title         TEXT NOT NULL,
    url           TEXT NOT NULL,
    author        TEXT NOT NULL,
    head_ref      TEXT NOT NULL,
    head_sha      TEXT,
    head_repo     TEXT,
    fork          BOOLEAN NOT NULL DEFAULT false,
    draft         BOOLEAN NOT NULL DEFAULT false,
    state         TEXT NOT NULL CHECK (state IN ('open', 'merged', 'closed')),
    checks_state  TEXT,
    checks_detail TEXT,
    checks_sha    TEXT,
    checks_at     TIMESTAMPTZ,
    first_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (release_id, repo, pr_number)
);
