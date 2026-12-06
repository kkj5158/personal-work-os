-- Keep every existing identity, including same-handle identities from different LOG scopes.
INSERT INTO public.log_workspaces(owner_id)
SELECT owner_id FROM diet_log.log_workspaces
UNION
SELECT owner_id FROM diet_presentation
ON CONFLICT (owner_id) DO NOTHING;

DROP INDEX public.log_profile_handle;
CREATE INDEX log_profile_handle ON public.log_profiles(owner_id, lower(handle));
ALTER TABLE public.log_profiles
    ALTER COLUMN name TYPE varchar(100),
    ALTER COLUMN bio TYPE varchar(4000),
    ADD COLUMN diet_avatar_id uuid,
    ADD COLUMN journal_avatar_id uuid,
    ADD CONSTRAINT log_diet_avatar_scope FOREIGN KEY(owner_id,id,diet_avatar_id)
        REFERENCES diet_log.log_images(owner_id,profile_id,id),
    ADD CONSTRAINT log_one_avatar CHECK (num_nonnulls(avatar_id,diet_avatar_id,journal_avatar_id) <= 1);

CREATE UNIQUE INDEX journal_media_diet_owner_id_ref ON journal_media(diet_owner_id,id);
ALTER TABLE public.log_profiles ADD CONSTRAINT log_journal_avatar_scope
    FOREIGN KEY(owner_id,journal_avatar_id) REFERENCES journal_media(diet_owner_id,id);

INSERT INTO public.log_profiles(id,owner_id,name,handle,bio,diet_avatar_id,revision,created_at,deleted_at)
SELECT id,owner_id,name,handle,bio,avatar_id,revision,created_at,deleted_at
FROM diet_log.log_profiles;

ALTER TABLE diet_log.log_workspaces DROP CONSTRAINT log_active_profile;
ALTER TABLE diet_log.log_workspaces ADD CONSTRAINT log_active_profile
    FOREIGN KEY(owner_id,active_profile_id) REFERENCES public.log_profiles(owner_id,id);

-- Home used an owner-keyed identity with no profile ID. Give it a distinct ID even if
-- the existing DIET LOG profile has matching text. Keep any explicit DIET LOG selection.
WITH imported AS (
    SELECT gen_random_uuid() AS id, p.owner_id, p.name, p.bio, i.media_id
    FROM diet_presentation p
    LEFT JOIN diet_presentation_images i ON i.owner_id=p.owner_id AND i.slot=-1
    WHERE p.name <> '' OR p.bio <> '' OR i.media_id IS NOT NULL
), created AS (
    INSERT INTO public.log_profiles(id,owner_id,name,handle,bio,journal_avatar_id)
    SELECT id,owner_id,coalesce(nullif(name,''),'다이어트 프로필'),
        'diet.' || left(replace(id::text,'-',''),27),bio,media_id
    FROM imported
    RETURNING owner_id,id
)
INSERT INTO diet_log.log_workspaces(owner_id,active_profile_id)
SELECT owner_id,id FROM created
ON CONFLICT (owner_id) DO UPDATE
    SET active_profile_id=coalesce(diet_log.log_workspaces.active_profile_id,excluded.active_profile_id);

ALTER TABLE diet_log.log_images DROP CONSTRAINT log_images_owner_id_profile_id_fkey;
ALTER TABLE diet_log.log_images ADD CONSTRAINT log_images_owner_id_profile_id_fkey
    FOREIGN KEY(owner_id,profile_id) REFERENCES public.log_profiles(owner_id,id);
ALTER TABLE diet_log.log_posts DROP CONSTRAINT log_posts_owner_id_profile_id_fkey;
ALTER TABLE diet_log.log_posts ADD CONSTRAINT log_posts_owner_id_profile_id_fkey
    FOREIGN KEY(owner_id,profile_id) REFERENCES public.log_profiles(owner_id,id);
ALTER TABLE diet_log.log_drafts DROP CONSTRAINT log_drafts_owner_id_profile_id_fkey;
ALTER TABLE diet_log.log_drafts ADD CONSTRAINT log_drafts_owner_id_profile_id_fkey
    FOREIGN KEY(owner_id,profile_id) REFERENCES public.log_profiles(owner_id,id);

INSERT INTO public.log_drafts(owner_id,profile_id)
SELECT owner_id,id FROM public.log_profiles WHERE deleted_at IS NULL
ON CONFLICT (profile_id) DO NOTHING;
INSERT INTO diet_log.log_drafts(owner_id,profile_id)
SELECT owner_id,id FROM public.log_profiles WHERE deleted_at IS NULL
ON CONFLICT (profile_id) DO NOTHING;

-- Retire the old storage after the canonical insert and FK validation. Leave the
-- legacy structures fenced and empty so this release does not drop a relation or column.
DELETE FROM diet_log.log_profiles old
USING public.log_profiles shared
WHERE shared.id=old.id AND shared.owner_id=old.owner_id AND shared.name=old.name
  AND shared.handle=old.handle AND shared.bio=old.bio AND shared.revision=old.revision
  AND shared.created_at=old.created_at AND shared.deleted_at IS NOT DISTINCT FROM old.deleted_at
  AND shared.diet_avatar_id IS NOT DISTINCT FROM old.avatar_id;
ALTER TABLE diet_log.log_profiles ADD CONSTRAINT log_profiles_retired CHECK (false);
DELETE FROM diet_presentation_images old USING public.log_profiles shared
WHERE old.slot=-1 AND old.owner_id=shared.owner_id AND old.media_id=shared.journal_avatar_id;
ALTER TABLE diet_presentation_images ADD CONSTRAINT diet_presentation_gallery_only CHECK (slot>=0);
UPDATE diet_presentation old SET name='',bio=''
WHERE (old.name<>'' OR old.bio<>'') AND EXISTS (
    SELECT 1 FROM public.log_profiles shared
    WHERE shared.owner_id=old.owner_id AND shared.name=coalesce(nullif(old.name,''),'다이어트 프로필')
      AND shared.bio=old.bio
);
ALTER TABLE diet_presentation ADD CONSTRAINT diet_presentation_identity_retired CHECK (name='' AND bio='');
