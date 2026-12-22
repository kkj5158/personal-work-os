ALTER TABLE public.log_profiles ADD COLUMN manual_rank integer CHECK (manual_rank >= 0);
ALTER TABLE public.log_workspaces ADD COLUMN profile_order_revision bigint NOT NULL DEFAULT 0;

ALTER TABLE public.log_drafts ADD COLUMN thread_parts text[] NOT NULL DEFAULT '{}';
ALTER TABLE diet_log.log_drafts ADD COLUMN thread_parts text[] NOT NULL DEFAULT '{}';

-- Scope is part of the request fingerprint. The receipt survives post deletion.
CREATE TABLE public.log_thread_publishes (
    owner_id uuid NOT NULL,
    profile_id uuid NOT NULL,
    request_id uuid NOT NULL,
    fingerprint char(64) NOT NULL,
    PRIMARY KEY (owner_id, profile_id, request_id),
    FOREIGN KEY (owner_id, profile_id) REFERENCES public.log_profiles(owner_id, id) ON DELETE CASCADE
);
ALTER TABLE public.log_thread_publishes ENABLE ROW LEVEL SECURITY;

CREATE INDEX log_visible_thread_members
    ON public.log_posts(owner_id, profile_id, (coalesce(thread_root_id,id)), (coalesce(thread_position,0)), id)
    WHERE NOT archived;
