CREATE TABLE diet_log.threads_oauth_states (
    owner_id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    digest VARCHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE diet_log.threads_accounts (
    owner_id UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    account_id VARCHAR(32) NOT NULL,
    username VARCHAR(100) NOT NULL,
    token_ciphertext TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE TABLE diet_log.threads_publications (
    owner_id UUID NOT NULL REFERENCES auth.users(id) ON DELETE CASCADE,
    profile_id UUID NOT NULL,
    post_id UUID NOT NULL,
    account_id VARCHAR(32) NOT NULL,
    username VARCHAR(100) NOT NULL,
    text TEXT NOT NULL,
    images UUID[] NOT NULL,
    status VARCHAR(12) NOT NULL CHECK (status IN ('PREPARING','READY','SUBMITTING','UNCERTAIN','PUBLISHED','FAILED')),
    container_id VARCHAR(32),
    external_id VARCHAR(32),
    permalink TEXT,
    published_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (owner_id, profile_id, post_id)
);
ALTER TABLE diet_log.threads_oauth_states ENABLE ROW LEVEL SECURITY;
ALTER TABLE diet_log.threads_accounts ENABLE ROW LEVEL SECURITY;
ALTER TABLE diet_log.threads_publications ENABLE ROW LEVEL SECURITY;
