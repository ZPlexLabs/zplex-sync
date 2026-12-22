\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '10s';
SELECT pg_advisory_xact_lock(209151998);

DO $$
DECLARE
    role_name text;
BEGIN
    FOREACH role_name IN ARRAY ARRAY['zplex_admin', 'zplex_sync', 'zplex_api']
    LOOP
        IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = role_name) THEN
            EXECUTE format(
                'CREATE ROLE %I LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS',
                role_name);
        ELSIF NOT EXISTS (
            SELECT FROM pg_roles WHERE rolname = role_name AND rolcanlogin
        ) THEN
            RAISE EXCEPTION '% already exists but cannot log in', role_name;
        END IF;
        EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), role_name);
    END LOOP;
END;
$$;

GRANT USAGE ON SCHEMA public TO zplex_admin, zplex_sync, zplex_api;
GRANT CREATE ON SCHEMA public TO zplex_admin;
COMMIT;

\echo 'Login setup complete; existing passwords and role attributes were preserved.'
\echo 'Set passwords securely with \password zplex_admin, \password zplex_sync, and \password zplex_api.'
\echo 'Next: reconcile existing object ownership, run migrations as zplex_admin, then apply the documented runtime grants.'
