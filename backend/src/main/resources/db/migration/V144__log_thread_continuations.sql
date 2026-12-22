-- Legacy posts keep their implicit position zero. A deleted root leaves surviving parts linked.
ALTER TABLE public.log_posts
    ADD COLUMN thread_root_id uuid,
    ADD COLUMN thread_position bigint,
    ADD CONSTRAINT log_thread_position_check CHECK (
        (thread_root_id IS NULL AND thread_position IS NULL)
        OR (thread_root_id IS NOT NULL AND thread_root_id <> id
            AND thread_position IS NOT NULL AND thread_position > 0)
    );

CREATE UNIQUE INDEX log_thread_order
    ON public.log_posts(owner_id, profile_id, thread_root_id, thread_position)
    WHERE thread_root_id IS NOT NULL;

-- Keep acknowledgements independent of post edits or deletions. This stores no plaintext.
CREATE TABLE public.log_thread_appends (
    owner_id uuid NOT NULL,
    profile_id uuid NOT NULL,
    root_id uuid NOT NULL,
    request_id uuid NOT NULL,
    fingerprint char(64) NOT NULL,
    PRIMARY KEY (owner_id, profile_id, root_id, request_id),
    FOREIGN KEY (owner_id, profile_id) REFERENCES public.log_profiles(owner_id, id) ON DELETE CASCADE
);

ALTER TABLE public.log_thread_appends ENABLE ROW LEVEL SECURITY;
