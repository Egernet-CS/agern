-- Several releases of a project may build at once (docs/ARCHITECTURE.md §6 "Releases", "Building slots"): the one-slot
-- unique index gives way to a per-project limit, checked under the repository's release lock. A release paused by a
-- person or for a missing credential ("held") occupies no slot.
DROP INDEX releases_one_building;

-- Per project: how many releases may occupy a building slot at once; existing projects keep today's one.
ALTER TABLE project_settings ADD COLUMN max_building_releases INT NOT NULL DEFAULT 1
  CHECK (max_building_releases BETWEEN 1 AND 10);
