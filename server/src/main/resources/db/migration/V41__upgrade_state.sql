-- What the root-owned upgrade service told the server (docs/ARCHITECTURE.md §9 "Automatic upgrades"): the newer version
-- available on the channel and when it was last checked, an install announced and not yet finished, and the last failed
-- upgrade. One row (id = 1); everything in it is advisory and never decides what is installed.
CREATE TABLE upgrade_state (
    id INT PRIMARY KEY CHECK (id = 1),
    available_version TEXT,
    channel TEXT,
    checked_at TIMESTAMPTZ,
    installing_version TEXT,
    installing_since TIMESTAMPTZ,
    failed_version TEXT,
    failed_message TEXT,
    failed_at TIMESTAMPTZ
);
