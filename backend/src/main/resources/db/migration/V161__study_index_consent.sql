CREATE TABLE study_index_consent (
    owner_id uuid NOT NULL,
    session_id uuid NOT NULL,
    session_revision bigint NOT NULL CHECK (session_revision > 0),
    consent_revision bigint NOT NULL CHECK (consent_revision > 0),
    approved boolean NOT NULL,
    checkpoint_revision bigint,
    decided_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, session_id),
    FOREIGN KEY (owner_id, session_id) REFERENCES study_learning_session(owner_id, id),
    CHECK (approved OR checkpoint_revision IS NULL)
);
