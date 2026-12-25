
-- Minimal substitutes for the authentication schema used by POS migrations.
-- Loaded only by the dedicated synthetic Compose project.
CREATE ROLE anon NOLOGIN;
CREATE ROLE authenticated NOLOGIN;
CREATE ROLE service_role NOLOGIN;
CREATE SCHEMA auth;
CREATE TABLE auth.users (id uuid PRIMARY KEY, email text, created_at timestamptz NOT NULL DEFAULT now());
INSERT INTO auth.users(id) VALUES ('a1100000-0000-4000-8000-000000000001');
