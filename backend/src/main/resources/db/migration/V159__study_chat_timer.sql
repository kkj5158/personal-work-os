ALTER TABLE study_learning_session
    ADD COLUMN time_mode text NOT NULL DEFAULT 'OBSERVATION'
    CHECK (time_mode IN ('OBSERVATION','CHAT_TIMER'));
