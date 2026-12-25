
CREATE SEQUENCE wq_display_number;
CREATE TABLE wq_registration (
    goal_id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    environment varchar(32) NOT NULL,
    display_id varchar(64) NOT NULL UNIQUE,
    project_id uuid,
    sequence bigint NOT NULL DEFAULT 1,
    projection_revision bigint NOT NULL DEFAULT 0,
    availability varchar(16) NOT NULL DEFAULT 'PENDING'
        CHECK (availability IN ('PENDING','ACTIVE','TRASH','DELETED')),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX wq_registration_owner ON wq_registration(owner_id, environment);
CREATE TABLE wq_source (
    owner_id uuid NOT NULL,
    environment varchar(32) NOT NULL,
    actor varchar(12) NOT NULL,
    source_key varchar(150) NOT NULL,
    goal_id uuid NOT NULL REFERENCES wq_registration(goal_id),
    PRIMARY KEY (owner_id, environment, actor, source_key)
);
CREATE TABLE wq_intake_event (
    event_id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    environment varchar(32) NOT NULL,
    actor varchar(12) NOT NULL,
    request_id uuid NOT NULL,
    goal_id uuid NOT NULL REFERENCES wq_registration(goal_id),
    sequence bigint NOT NULL,
    input_hash bytea NOT NULL,
    payload jsonb,
    created_at timestamptz NOT NULL DEFAULT now(),
    lease_until timestamptz,
    stored_at timestamptz,
    applied_at timestamptz,
    failure varchar(64),
    UNIQUE(owner_id, environment, actor, request_id),
    UNIQUE(goal_id, sequence)
);
CREATE INDEX wq_intake_delivery ON wq_intake_event(owner_id, environment, created_at, event_id)
    WHERE stored_at IS NULL;
CREATE TABLE wq_intake_alias (
    owner_id uuid NOT NULL,
    environment varchar(32) NOT NULL,
    actor varchar(12) NOT NULL,
    request_id uuid NOT NULL,
    input_hash bytea NOT NULL,
    event_id uuid NOT NULL REFERENCES wq_intake_event(event_id),
    PRIMARY KEY(owner_id,environment,actor,request_id)
);
