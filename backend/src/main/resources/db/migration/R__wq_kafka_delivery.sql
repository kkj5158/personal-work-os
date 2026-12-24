-- New inserts only. Existing cards and their source data stay untouched.
CREATE TABLE IF NOT EXISTS attention_kafka_delivery (
    seq bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    delivery_id uuid NOT NULL UNIQUE,
    user_id uuid NOT NULL,
    origin varchar(24) NOT NULL,
    event_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    next_attempt timestamptz NOT NULL DEFAULT clock_timestamp(),
    attempts integer NOT NULL DEFAULT 0,
    published_at timestamptz,
    consumed_at timestamptz,
    UNIQUE (user_id,origin,event_id),
    FOREIGN KEY (user_id,origin,event_id)
      REFERENCES attention_goal_events(user_id,origin,event_id) ON DELETE CASCADE
);
ALTER TABLE attention_kafka_delivery ENABLE ROW LEVEL SECURITY;
CREATE INDEX IF NOT EXISTS attention_kafka_delivery_waiting
    ON attention_kafka_delivery(seq) WHERE consumed_at IS NULL;
