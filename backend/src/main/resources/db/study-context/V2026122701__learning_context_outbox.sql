
-- Opt-in Flyway location for isolated POS DEV.
CREATE TABLE study_learning_context_outbox (
    owner_id uuid NOT NULL,
    session_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    approved boolean NOT NULL,
    selected jsonb NOT NULL,
    PRIMARY KEY (owner_id, session_id),
    FOREIGN KEY (owner_id, session_id) REFERENCES study_learning_session(owner_id,id)
);
