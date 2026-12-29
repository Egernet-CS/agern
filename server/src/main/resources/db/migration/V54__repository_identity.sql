-- Which GitHub repository a project name stands for (docs/ARCHITECTURE.md §4 "Repository identity"). Agern's data is
-- recorded under the name; the id says whose it is. A row appears at the first contact with the repository.
CREATE TABLE repositories (
    name          TEXT NOT NULL,             -- as GitHub spelled it at the first contact
    github_id     BIGINT,                    -- whose data Agern has; null while an admin has yet to say (blocked_id set)
    blocked_id    BIGINT,                    -- the other repository that has the name now; nobody can use it here
    blocked_since TIMESTAMPTZ,
    archived      BOOLEAN NOT NULL DEFAULT false,  -- data put aside under a name of its own; never on GitHub
    first_seen    TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK ((blocked_id IS NULL) = (blocked_since IS NULL)),
    CHECK (github_id IS NOT NULL OR blocked_id IS NOT NULL OR archived)
);
CREATE UNIQUE INDEX repositories_name ON repositories (lower(name));
