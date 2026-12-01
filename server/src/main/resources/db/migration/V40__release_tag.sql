-- Tag and GitHub release after a release is merged (docs/ARCHITECTURE.md §6 "Tag and GitHub release").
-- Per project: whether the merge commit is tagged, the tag pattern (`{name}` = the release's name) and who creates the
-- GitHub release (`off`, `agern` or `workflow`). Existing projects get the defaults.
ALTER TABLE project_settings
  ADD COLUMN release_tag BOOLEAN NOT NULL DEFAULT true,
  ADD COLUMN release_tag_pattern TEXT NOT NULL DEFAULT 'v{name}',
  ADD COLUMN github_release TEXT NOT NULL DEFAULT 'off';

-- Per release, decided when it becomes `released`: the tag (`pending`, `created`, `existed`, `conflict` or `failed`; for
-- `conflict` the sha of the other commit the tag is at) and the GitHub release (mode `agern` or `workflow`; state and URL
-- for `agern`). Releases released before this change keep nulls and are never tagged retroactively.
ALTER TABLE releases
  ADD COLUMN tag_name TEXT, ADD COLUMN tag_state TEXT, ADD COLUMN tag_sha TEXT, ADD COLUMN tag_detail TEXT,
  ADD COLUMN github_release_mode TEXT, ADD COLUMN github_release_state TEXT,
  ADD COLUMN github_release_url TEXT, ADD COLUMN github_release_detail TEXT;
