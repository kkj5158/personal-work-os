ALTER TABLE study_map_draft ADD COLUMN source_session_id uuid;

ALTER TABLE study_map_draft ADD CONSTRAINT study_map_draft_source_session_fk
    FOREIGN KEY (owner_id, source_session_id) REFERENCES study_learning_session(owner_id, id);

CREATE UNIQUE INDEX study_map_draft_source_session
    ON study_map_draft (owner_id, source_session_id) WHERE source_session_id IS NOT NULL;
