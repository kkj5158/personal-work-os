CREATE TABLE attention_goal_events (
 user_id uuid NOT NULL, item_id uuid NOT NULL, origin varchar(24) NOT NULL,
 event_id uuid NOT NULL, fingerprint char(64) NOT NULL, stream varchar(180) NOT NULL,
 version integer NOT NULL, occurred_at timestamptz NOT NULL,
 received_at timestamptz NOT NULL DEFAULT clock_timestamp(), payload jsonb NOT NULL,
 PRIMARY KEY(user_id,origin,event_id),
 UNIQUE(user_id,origin,stream,version),
 FOREIGN KEY(item_id,user_id) REFERENCES attention_items(id,user_id) ON DELETE CASCADE
);
CREATE INDEX attention_goal_history ON attention_goal_events(user_id,item_id,occurred_at,version);
ALTER TABLE attention_items ADD COLUMN manual_rank bigint;
ALTER TABLE attention_items ADD COLUMN queue_deleted boolean NOT NULL DEFAULT false;
CREATE TABLE attention_cutovers (
 user_id uuid PRIMARY KEY REFERENCES attention_queues(user_id),
 boundary timestamptz NOT NULL, removed integer NOT NULL
);
CREATE TABLE attention_retired_keys (
 user_id uuid NOT NULL REFERENCES attention_queues(user_id), fingerprint text NOT NULL,
 PRIMARY KEY(user_id,fingerprint)
);
ALTER TABLE attention_goal_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE attention_retired_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE attention_cutovers ENABLE ROW LEVEL SECURITY;
ALTER TABLE attention_queues ADD COLUMN chat_goals boolean NOT NULL DEFAULT false;
