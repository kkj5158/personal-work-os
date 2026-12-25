CREATE TABLE study_map (
    owner_id uuid PRIMARY KEY REFERENCES auth.users(id),
    document jsonb NOT NULL DEFAULT '{"revision":0,"nodes":{},"positions":{},"references":{},"coach":[]}'::jsonb,
    CHECK (jsonb_typeof(document) = 'object')
);

CREATE TABLE study_map_draft (
    owner_id uuid NOT NULL REFERENCES study_map(owner_id),
    id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    state varchar(8) NOT NULL CHECK (state IN ('OPEN', 'HELD', 'APPLIED')),
    note text NOT NULL DEFAULT '',
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, id)
);

CREATE TABLE study_map_node_revision (
    owner_id uuid NOT NULL REFERENCES study_map(owner_id),
    node_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    document jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id,node_id,version)
);

CREATE TABLE study_map_draft_revision (
    owner_id uuid NOT NULL,
    draft_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    changes jsonb NOT NULL,
    actor varchar(8) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, draft_id, revision),
    FOREIGN KEY (owner_id, draft_id) REFERENCES study_map_draft(owner_id, id)
);

CREATE TABLE study_map_application (
    owner_id uuid NOT NULL,
    id uuid NOT NULL,
    draft_id uuid NOT NULL,
    draft_revision integer NOT NULL,
    map_revision bigint NOT NULL,
    previous_nodes jsonb NOT NULL,
    applied_at timestamptz NOT NULL DEFAULT now(),
    undone_at timestamptz,
    PRIMARY KEY (owner_id, id),
    FOREIGN KEY (owner_id, draft_id, draft_revision)
        REFERENCES study_map_draft_revision(owner_id, draft_id, revision)
);

CREATE TABLE study_map_operation (
    owner_id uuid NOT NULL REFERENCES study_map(owner_id),
    operation_key uuid NOT NULL,
    command text NOT NULL,
    result jsonb NOT NULL,
    PRIMARY KEY (owner_id, operation_key)
);

REVOKE ALL ON study_map, study_map_draft, study_map_node_revision, study_map_draft_revision,
    study_map_application, study_map_operation FROM PUBLIC, anon, authenticated;
