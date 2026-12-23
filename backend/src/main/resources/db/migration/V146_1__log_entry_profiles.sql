ALTER TABLE public.log_workspaces
    ADD COLUMN entry_profiles_revision bigint NOT NULL DEFAULT 0;

CREATE TABLE public.log_entry_profiles (
    owner_id uuid NOT NULL,
    entry_key text NOT NULL CHECK (entry_key IN ('BLOG', 'DIET', 'MONEY', 'STUDY', 'WORK', 'TRAINING')),
    profile_id uuid NOT NULL,
    PRIMARY KEY (owner_id, entry_key),
    FOREIGN KEY (owner_id, profile_id) REFERENCES public.log_profiles(owner_id, id) ON DELETE CASCADE
);

ALTER TABLE public.log_entry_profiles ENABLE ROW LEVEL SECURITY;

-- Clear preferences on soft deletion even if an earlier API version is restored.
CREATE FUNCTION public.log_clear_deleted_entry_profiles() RETURNS trigger
LANGUAGE plpgsql SET search_path = '' AS $$
BEGIN
    DELETE FROM public.log_entry_profiles WHERE owner_id = NEW.owner_id AND profile_id = NEW.id;
    IF FOUND THEN
        UPDATE public.log_workspaces SET entry_profiles_revision = entry_profiles_revision + 1
        WHERE owner_id = NEW.owner_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER log_clear_deleted_entry_profiles
    AFTER UPDATE OF deleted_at ON public.log_profiles
    FOR EACH ROW WHEN (OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL)
    EXECUTE FUNCTION public.log_clear_deleted_entry_profiles();
