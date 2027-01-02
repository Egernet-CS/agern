-- Custom roles and flows (docs/ARCHITECTURE.md §6 "Flow definitions"). Roles are a library all projects share; a flow
-- belongs to the repository `repo`. The built-in roles and the flow `standard` come from the code and have no row here.
-- `status`: `proposed` waits for a person, who makes it `active` or `rejected`; a rejected key may be used again.
CREATE TABLE roles (
  id             UUID PRIMARY KEY,
  key            TEXT NOT NULL CHECK (key ~ '^[a-z][a-z0-9-]{0,40}$'),
  name           TEXT NOT NULL,
  description    TEXT NOT NULL DEFAULT '',
  instructions   TEXT NOT NULL,
  default_model  TEXT NOT NULL,
  access         TEXT NOT NULL CHECK (access IN ('read_only','write')),
  output         TEXT NOT NULL CHECK (output IN ('text','review','approval')),
  capabilities   JSONB NOT NULL,  -- RoleCapabilities
  owner_id       UUID NOT NULL REFERENCES users(id),
  status         TEXT NOT NULL CHECK (status IN ('active','proposed','rejected')),
  proposed_by_session_id UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
  decided_by     UUID REFERENCES users(id),
  decided_at     TIMESTAMPTZ,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX roles_key ON roles (key) WHERE status <> 'rejected';

CREATE TABLE flows (
  id               UUID PRIMARY KEY,
  repo             TEXT NOT NULL,
  key              TEXT NOT NULL CHECK (key ~ '^[a-z][a-z0-9-]{0,40}$'),
  name             TEXT NOT NULL,
  description      TEXT NOT NULL DEFAULT '',
  owner_id         UUID NOT NULL REFERENCES users(id),
  archived         BOOLEAN NOT NULL DEFAULT false,
  current_version  INT,  -- the version in use; null while the flow itself is only proposed
  status           TEXT NOT NULL CHECK (status IN ('active','proposed','rejected')),
  created_via      TEXT NOT NULL CHECK (created_via IN ('ui','api','import','mcp')),
  proposed_by_session_id UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
  decided_by       UUID REFERENCES users(id),
  decided_at       TIMESTAMPTZ,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX flows_repo_key ON flows (lower(repo), key) WHERE status <> 'rejected';

-- `status` says whether a version was accepted; which one is in use says flows.current_version.
CREATE TABLE flow_versions (
  flow_id     UUID NOT NULL REFERENCES flows(id),
  version     INT NOT NULL CHECK (version >= 1),
  definition  JSONB NOT NULL,  -- docs/FLOWS.md
  status      TEXT NOT NULL CHECK (status IN ('active','proposed','rejected')),
  created_by  UUID NOT NULL REFERENCES users(id),
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  proposed_by_session_id UUID REFERENCES agent_sessions(id) ON DELETE SET NULL,
  decided_by  UUID REFERENCES users(id),
  decided_at  TIMESTAMPTZ,
  PRIMARY KEY (flow_id, version)
);
CREATE UNIQUE INDEX flow_versions_one_proposed ON flow_versions (flow_id) WHERE status = 'proposed';
ALTER TABLE flows ADD CONSTRAINT flows_current_version_fkey FOREIGN KEY (id, current_version) REFERENCES flow_versions (flow_id, version);

-- Runs refer to versions, so a version stays as it was made. What may change: a proposal is decided once, and the
-- reference to the chat that proposed it goes when the chat is deleted.
CREATE FUNCTION flow_versions_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
  changeable TEXT[] := ARRAY['status', 'decided_by', 'decided_at', 'proposed_by_session_id'];
BEGIN
  IF TG_OP <> 'UPDATE' THEN
    RAISE EXCEPTION 'flow_versions: a version cannot be deleted';
  END IF;
  -- Compared as text: as jsonb, 1 and 1.0 are equal.
  IF (to_jsonb(NEW) - changeable)::text <> (to_jsonb(OLD) - changeable)::text THEN
    RAISE EXCEPTION 'flow_versions: a version cannot be changed';
  END IF;
  IF OLD.status <> 'proposed' AND (NEW.status, NEW.decided_by, NEW.decided_at) IS DISTINCT FROM (OLD.status, OLD.decided_by, OLD.decided_at) THEN
    RAISE EXCEPTION 'flow_versions: a version is decided once';
  END IF;
  IF NEW.proposed_by_session_id IS NOT NULL AND NEW.proposed_by_session_id IS DISTINCT FROM OLD.proposed_by_session_id THEN
    RAISE EXCEPTION 'flow_versions: who proposed a version cannot be changed';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER flow_versions_no_change BEFORE UPDATE OR DELETE ON flow_versions FOR EACH ROW EXECUTE FUNCTION flow_versions_immutable();
CREATE TRIGGER flow_versions_no_truncate BEFORE TRUNCATE ON flow_versions FOR EACH STATEMENT EXECUTE FUNCTION flow_versions_immutable();

ALTER TABLE project_settings ADD COLUMN default_flow_id UUID REFERENCES flows(id);  -- null: `standard`

-- The flow a run was started with; null: `standard`. The snapshot holds the definition and its roles as they were then
-- (FlowSnapshot), so later edits never change a run.
ALTER TABLE runs
  ADD COLUMN flow_id UUID,
  ADD COLUMN flow_version INT,
  ADD COLUMN flow_snapshot JSONB,
  ADD CONSTRAINT runs_flow_fkey FOREIGN KEY (flow_id, flow_version) REFERENCES flow_versions (flow_id, version),
  ADD CONSTRAINT runs_flow_check CHECK ((flow_id IS NULL) = (flow_version IS NULL));

ALTER TABLE stages ADD COLUMN step_id TEXT;  -- the flow's step; `role` stays the role key
