BEGIN;

CREATE SCHEMA ft_snapshot_probe;

CREATE TABLE ft_snapshot_probe.workspace_generations (
    workspace_id text NOT NULL,
    ledger_seq text NOT NULL,
    epoch text NOT NULL,
    rules text NOT NULL,
    generation text NOT NULL,
    manifest text,
    PRIMARY KEY (workspace_id, epoch, ledger_seq, rules),
    UNIQUE (workspace_id, generation)
);

CREATE TABLE ft_snapshot_probe.section_blocks (
    workspace_id text NOT NULL,
    digest text NOT NULL,
    bytes integer NOT NULL CHECK (bytes BETWEEN 1 AND 131072),
    compressed bytea NOT NULL,
    PRIMARY KEY (workspace_id, digest)
);

CREATE TABLE ft_snapshot_probe.generation_sections (
    workspace_id text NOT NULL,
    generation text NOT NULL,
    section integer NOT NULL,
    ordinal integer NOT NULL,
    digest text NOT NULL,
    PRIMARY KEY (workspace_id, generation, section, ordinal),
    FOREIGN KEY (workspace_id, generation) REFERENCES ft_snapshot_probe.workspace_generations (workspace_id, generation) ON DELETE CASCADE,
    FOREIGN KEY (workspace_id, digest) REFERENCES ft_snapshot_probe.section_blocks (workspace_id, digest)
);

COMMIT;
