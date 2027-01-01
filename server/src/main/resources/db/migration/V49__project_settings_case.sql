-- GitHub does not distinguish letter case in repository names, so neither do a project's settings
-- (docs/ARCHITECTURE.md §6 "Merge policy"). Rows that differ only by case become one: the row with the strictest merge
-- policy stays (github, then owner_approves, then automatic; the latest of equals). The others are kept in the archive
-- table with all their columns.
CREATE TABLE project_settings_archive (
  repo        TEXT NOT NULL,
  settings    JSONB NOT NULL,
  archived_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

WITH ranked AS (
  SELECT repo, row_number() OVER (
    PARTITION BY lower(repo)
    ORDER BY CASE merge_policy WHEN 'github' THEN 0 WHEN 'owner_approves' THEN 1 ELSE 2 END, updated_at DESC, repo
  ) AS n
  FROM project_settings
), moved AS (
  DELETE FROM project_settings p USING ranked r WHERE p.repo = r.repo AND r.n > 1 RETURNING p.*
)
INSERT INTO project_settings_archive(repo, settings) SELECT repo, to_jsonb(moved) FROM moved;

CREATE UNIQUE INDEX project_settings_repo_ci ON project_settings (lower(repo));
