-- Forward-only. Existing work-log entries retain their owner, date source and foreign key.
ALTER TABLE work_time_entries
    ADD COLUMN calendar_date DATE,
    ALTER COLUMN work_record_id DROP NOT NULL,
    ADD CONSTRAINT chk_work_time_entries_date_source
        CHECK ((work_record_id IS NULL) <> (calendar_date IS NULL));

ALTER TABLE supplemental_work_entries
    ADD COLUMN calendar_date DATE,
    ALTER COLUMN work_record_id DROP NOT NULL,
    ADD CONSTRAINT chk_supplemental_work_entries_date_source
        CHECK ((work_record_id IS NULL) <> (calendar_date IS NULL));

CREATE INDEX idx_work_time_entries_calendar_date
    ON work_time_entries (user_id, calendar_date) WHERE calendar_date IS NOT NULL;
CREATE INDEX idx_supplemental_work_entries_calendar_date
    ON supplemental_work_entries (user_id, calendar_date) WHERE calendar_date IS NOT NULL;
