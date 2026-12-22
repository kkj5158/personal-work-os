-- Expansion is safe on startup. An operator activates the journal only after the
-- bridge API is serving and its predecessor's cleanup worker has stopped.
ALTER TABLE public.log_posts ADD COLUMN diet_origin boolean NOT NULL DEFAULT false;

CREATE TABLE diet_log.log_cutover (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    activated_at timestamptz
);
INSERT INTO diet_log.log_cutover DEFAULT VALUES;
ALTER TABLE diet_log.log_cutover ENABLE ROW LEVEL SECURITY;

CREATE TABLE diet_log.log_origin_map (
    owner_id uuid NOT NULL,
    profile_id uuid NOT NULL,
    origin text NOT NULL CHECK (origin = 'DIET'),
    kind text NOT NULL CHECK (kind IN ('post', 'reply', 'image', 'avatar')),
    legacy_id uuid NOT NULL,
    canonical_id uuid NOT NULL,
    PRIMARY KEY (owner_id, profile_id, origin, kind, legacy_id)
);
ALTER TABLE diet_log.log_origin_map ENABLE ROW LEVEL SECURITY;

CREATE TABLE diet_log.log_deleted_entries (
    owner_id uuid NOT NULL,
    profile_id uuid NOT NULL,
    origin text NOT NULL CHECK (origin IN ('BLOG', 'DIET')),
    kind text NOT NULL CHECK (kind IN ('log_posts', 'log_replies')),
    id uuid NOT NULL,
    PRIMARY KEY (owner_id, profile_id, origin, kind, id)
);
ALTER TABLE diet_log.log_deleted_entries ENABLE ROW LEVEL SECURITY;

CREATE FUNCTION diet_log.remember_deleted_entry() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    INSERT INTO diet_log.log_deleted_entries(owner_id, profile_id, origin, kind, id)
    VALUES (OLD.owner_id, OLD.profile_id, CASE WHEN TG_TABLE_SCHEMA = 'public' THEN 'BLOG' ELSE 'DIET' END,
            TG_TABLE_NAME, OLD.id) ON CONFLICT DO NOTHING;
    RETURN OLD;
END;
$$;
CREATE TRIGGER log_remember_deletion AFTER DELETE ON public.log_posts
    FOR EACH ROW EXECUTE FUNCTION diet_log.remember_deleted_entry();
CREATE TRIGGER log_remember_deletion AFTER DELETE ON public.log_replies
    FOR EACH ROW EXECUTE FUNCTION diet_log.remember_deleted_entry();
CREATE TRIGGER log_remember_deletion AFTER DELETE ON diet_log.log_posts
    FOR EACH ROW EXECUTE FUNCTION diet_log.remember_deleted_entry();
CREATE TRIGGER log_remember_deletion AFTER DELETE ON diet_log.log_replies
    FOR EACH ROW EXECUTE FUNCTION diet_log.remember_deleted_entry();

CREATE VIEW diet_log.log_cutover_check AS
WITH checks AS (
    SELECT d.owner_id, d.profile_id, 'post' AS kind, d.id,
        CASE WHEN p.id IS NULL THEN 'dangling'
             WHEN b.id IS NOT NULL OR k.id IS NOT NULL THEN 'conflict'
             ELSE 'distinct' END AS status
    FROM diet_log.log_posts d
    LEFT JOIN public.log_profiles p ON (p.owner_id, p.id) = (d.owner_id, d.profile_id)
    LEFT JOIN public.log_posts b ON b.id = d.id
    LEFT JOIN public.log_posts k
           ON (k.owner_id, k.profile_id, k.legacy_key) = (d.owner_id, d.profile_id, d.legacy_key)
    UNION ALL
    SELECT d.owner_id, d.profile_id, 'reply', d.id,
        CASE WHEN p.id IS NULL THEN 'dangling' WHEN b.id IS NOT NULL THEN 'conflict' ELSE 'distinct' END
    FROM diet_log.log_replies d
    LEFT JOIN diet_log.log_posts p
           ON (p.owner_id, p.profile_id, p.id) = (d.owner_id, d.profile_id, d.post_id)
    LEFT JOIN public.log_replies b ON b.id = d.id
    UNION ALL
    SELECT d.owner_id, d.profile_id, 'image', d.id,
        CASE WHEN p.id IS NULL THEN 'dangling' WHEN b.id IS NOT NULL THEN 'conflict' ELSE 'distinct' END
    FROM diet_log.log_images d
    LEFT JOIN public.log_profiles p ON (p.owner_id, p.id) = (d.owner_id, d.profile_id)
    LEFT JOIN public.log_images b ON b.id = d.id
    UNION ALL
    SELECT d.owner_id, d.profile_id, 'post_image', d.image_id,
        CASE WHEN i.id IS NULL OR p.id IS NULL THEN 'dangling' ELSE 'distinct' END
    FROM diet_log.log_post_images d
    LEFT JOIN diet_log.log_images i
           ON (i.owner_id, i.profile_id, i.id) = (d.owner_id, d.profile_id, d.image_id)
    LEFT JOIN diet_log.log_posts p
           ON (p.owner_id, p.profile_id, p.id) = (d.owner_id, d.profile_id, d.post_id)
    UNION ALL
    SELECT d.owner_id, d.profile_id, 'draft_image', d.image_id,
        CASE WHEN i.id IS NULL OR a.profile_id IS NULL THEN 'dangling' ELSE 'distinct' END
    FROM diet_log.log_draft_images d
    LEFT JOIN diet_log.log_images i
           ON (i.owner_id, i.profile_id, i.id) = (d.owner_id, d.profile_id, d.image_id)
    LEFT JOIN diet_log.log_drafts a ON (a.owner_id, a.profile_id) = (d.owner_id, d.profile_id)
    UNION ALL
    SELECT p.owner_id, p.id, 'avatar', p.diet_avatar_id,
        CASE WHEN i.id IS NULL THEN 'dangling' ELSE 'distinct' END
    FROM public.log_profiles p
    LEFT JOIN diet_log.log_images i
           ON (i.owner_id, i.profile_id, i.id) = (p.owner_id, p.id, p.diet_avatar_id)
    WHERE p.diet_avatar_id IS NOT NULL
)
SELECT c.owner_id, c.profile_id, c.kind,
       count(*) AS eligible,
       count(*) FILTER (WHERE m.legacy_id IS NOT NULL) AS matched,
       count(*) FILTER (WHERE m.legacy_id IS NULL AND c.status = 'distinct') AS distinct_rows,
       count(*) FILTER (WHERE m.legacy_id IS NULL AND c.status = 'conflict') AS unresolved,
       count(*) FILTER (WHERE m.legacy_id IS NULL AND c.status = 'dangling') AS dangling
FROM checks c
LEFT JOIN diet_log.log_origin_map m
       ON (m.owner_id, m.profile_id, m.origin, m.kind, m.legacy_id) =
          (c.owner_id, c.profile_id, 'DIET', c.kind, c.id)
GROUP BY c.owner_id, c.profile_id, c.kind;

CREATE FUNCTION diet_log.fence_retired_journal() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
BEGIN
    RAISE EXCEPTION 'Legacy DIET LOG journal is read-only after cutover' USING ERRCODE = '55000';
END;
$$;

CREATE FUNCTION diet_log.activate_shared_journal() RETURNS boolean
LANGUAGE plpgsql SET search_path = pg_catalog AS $$
DECLARE
    current_cutover timestamptz;
    source_table text;
BEGIN
    PERFORM set_config('lock_timeout', '5s', true);
    SELECT activated_at INTO STRICT current_cutover FROM diet_log.log_cutover FOR UPDATE;
    IF current_cutover IS NOT NULL THEN
        RETURN false;
    END IF;

    -- All existing LOG mutations take the public workspace lock. Also fence
    -- direct maintenance writes and hold draft references during validation.
    LOCK TABLE public.log_workspaces, public.log_profiles,
        public.log_images, public.log_posts, public.log_replies, public.log_post_images,
        diet_log.log_images, diet_log.log_posts, diet_log.log_replies, diet_log.log_post_images,
        diet_log.log_drafts, diet_log.log_draft_images, diet_log.threads_publications
        IN SHARE ROW EXCLUSIVE MODE;
    IF EXISTS (SELECT 1 FROM diet_log.log_cutover_check WHERE unresolved > 0 OR dangling > 0) THEN
        RAISE EXCEPTION 'LOG cutover rejected unresolved identities or dangling references';
    END IF;
    IF EXISTS (SELECT 1 FROM diet_log.threads_publications WHERE status IN ('PREPARING', 'SUBMITTING')) THEN
        RAISE EXCEPTION 'LOG cutover requires in-flight Threads actions to settle';
    END IF;

    INSERT INTO public.log_images
        (id, owner_id, profile_id, display_name, size_bytes, sha256, mime, staging_key, final_key,
         state, created_at, staging_cleaned)
    SELECT id, owner_id, profile_id, display_name, size_bytes, sha256, mime, staging_key, final_key,
           state, created_at, staging_cleaned FROM diet_log.log_images;

    INSERT INTO public.log_posts
        (id, owner_id, profile_id, text, revision, liked, saved, pinned, archived, reposted_at,
         created_at, updated_at, legacy_key, diet_origin)
    SELECT id, owner_id, profile_id, text, revision, liked, saved, pinned, archived, reposted_at,
           created_at, updated_at, legacy_key, true FROM diet_log.log_posts;

    INSERT INTO public.log_replies
        (id, owner_id, profile_id, post_id, text, revision, created_at, updated_at)
    SELECT id, owner_id, profile_id, post_id, text, revision, created_at, updated_at
    FROM diet_log.log_replies;

    INSERT INTO public.log_post_images(owner_id, profile_id, post_id, image_id, position)
    SELECT owner_id, profile_id, post_id, image_id, position FROM diet_log.log_post_images;

    INSERT INTO diet_log.log_origin_map(owner_id, profile_id, origin, kind, legacy_id, canonical_id)
    SELECT owner_id, profile_id, 'DIET', 'post', id, id FROM diet_log.log_posts
    UNION ALL SELECT owner_id, profile_id, 'DIET', 'reply', id, id FROM diet_log.log_replies
    UNION ALL SELECT owner_id, profile_id, 'DIET', 'image', id, id FROM diet_log.log_images
    UNION ALL SELECT owner_id, id, 'DIET', 'avatar', diet_avatar_id, diet_avatar_id
        FROM public.log_profiles WHERE diet_avatar_id IS NOT NULL;

    UPDATE public.log_profiles SET avatar_id = diet_avatar_id, diet_avatar_id = NULL
    WHERE diet_avatar_id IS NOT NULL;

    -- Retain separate draft bodies and revisions for pre-cutover clients.
    ALTER TABLE diet_log.log_draft_images
        DROP CONSTRAINT log_draft_images_owner_id_profile_id_image_id_fkey,
        ADD CONSTRAINT log_draft_images_shared_image_fkey
            FOREIGN KEY (owner_id, profile_id, image_id) REFERENCES public.log_images(owner_id, profile_id, id);

    FOREACH source_table IN ARRAY ARRAY['log_post_images', 'log_replies', 'log_posts', 'log_images'] LOOP
        EXECUTE format('CREATE TRIGGER log_retired_write_fence
            BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON diet_log.%I
            FOR EACH STATEMENT EXECUTE FUNCTION diet_log.fence_retired_journal()', source_table);
    END LOOP;
    UPDATE diet_log.log_cutover SET activated_at = clock_timestamp();
    RETURN true;
END;
$$;

REVOKE ALL ON diet_log.log_cutover, diet_log.log_origin_map,
    diet_log.log_deleted_entries, diet_log.log_cutover_check FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION diet_log.activate_shared_journal(), diet_log.fence_retired_journal(),
    diet_log.remember_deleted_entry() FROM PUBLIC;
