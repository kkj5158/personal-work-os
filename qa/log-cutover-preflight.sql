-- Compatible with the deployed V141+ schemas. Emit counts and migration metadata only.
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';

SELECT json_build_object(
    'read_only', current_setting('transaction_read_only'),
    'flyway', (SELECT json_agg(recent ORDER BY "installed_rank") FROM (
        SELECT installed_rank, version, script, checksum, success
        FROM public.flyway_schema_history WHERE version IS NOT NULL
        ORDER BY installed_rank DESC LIMIT 6) recent),
    'blog_posts', (SELECT count(*) FROM public.log_posts),
    'diet_posts', (SELECT count(*) FROM diet_log.log_posts),
    'diet_replies', (SELECT count(*) FROM diet_log.log_replies),
    'diet_images', (SELECT count(*) FROM diet_log.log_images),
    'diet_post_images', (SELECT count(*) FROM diet_log.log_post_images),
    'diet_draft_images', (SELECT count(*) FROM diet_log.log_draft_images),
    'diet_avatars', (SELECT count(*) FROM public.log_profiles WHERE diet_avatar_id IS NOT NULL),
    'post_id_collisions', (SELECT count(*) FROM diet_log.log_posts d JOIN public.log_posts b USING (id)),
    'reply_id_collisions', (SELECT count(*) FROM diet_log.log_replies d JOIN public.log_replies b USING (id)),
    'image_id_collisions', (SELECT count(*) FROM diet_log.log_images d JOIN public.log_images b USING (id)),
    'legacy_key_collisions', (SELECT count(*) FROM diet_log.log_posts d JOIN public.log_posts b
        USING (owner_id, profile_id, legacy_key)),
    'dangling_post_profiles', (SELECT count(*) FROM diet_log.log_posts d WHERE NOT EXISTS (
        SELECT 1 FROM public.log_profiles p WHERE (p.owner_id, p.id) = (d.owner_id, d.profile_id))),
    'dangling_reply_posts', (SELECT count(*) FROM diet_log.log_replies d WHERE NOT EXISTS (
        SELECT 1 FROM diet_log.log_posts p WHERE (p.owner_id,p.profile_id,p.id) =
            (d.owner_id,d.profile_id,d.post_id))),
    'dangling_post_media', (SELECT count(*) FROM diet_log.log_post_images d WHERE NOT EXISTS (
        SELECT 1 FROM diet_log.log_images i WHERE (i.owner_id,i.profile_id,i.id) =
            (d.owner_id,d.profile_id,d.image_id)) OR NOT EXISTS (
        SELECT 1 FROM diet_log.log_posts p WHERE (p.owner_id,p.profile_id,p.id) =
            (d.owner_id,d.profile_id,d.post_id))),
    'dangling_draft_media', (SELECT count(*) FROM diet_log.log_draft_images d WHERE NOT EXISTS (
        SELECT 1 FROM diet_log.log_images i WHERE (i.owner_id,i.profile_id,i.id) =
            (d.owner_id,d.profile_id,d.image_id)) OR NOT EXISTS (
        SELECT 1 FROM diet_log.log_drafts a WHERE (a.owner_id,a.profile_id)=(d.owner_id,d.profile_id))),
    'in_flight_external_actions', (SELECT count(*) FROM diet_log.threads_publications
        WHERE status IN ('PREPARING','SUBMITTING'))
);

COMMIT;
