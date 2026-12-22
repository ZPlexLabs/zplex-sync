\set ON_ERROR_STOP on
\if :{?api_role}
\else
    \set api_role zplex_api
\endif

BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '10s';
SELECT pg_advisory_xact_lock(209151998);
SELECT set_config('zplex.api_role', :'api_role', true) AS api_role_setting \gset

DO $$
DECLARE
    role_name text;
    api_role text := current_setting('zplex.api_role');
BEGIN
    IF api_role IN ('zplex_admin', 'zplex_sync') THEN
        RAISE EXCEPTION 'The API must have a separate runtime login';
    END IF;
    FOREACH role_name IN ARRAY ARRAY['zplex_admin', 'zplex_sync', api_role]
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
        IF role_name <> 'zplex_admin' THEN
            IF EXISTS (SELECT FROM pg_roles WHERE rolname = role_name
                AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls))
                OR EXISTS (SELECT FROM pg_auth_members WHERE member = role_name::regrole)
            THEN
                RAISE EXCEPTION '% has elevated attributes or role memberships; review them before setup', role_name;
            END IF;
            IF (role_name = 'zplex_sync' AND has_schema_privilege(role_name, 'public', 'CREATE'))
                OR has_database_privilege(role_name, current_database(), 'CREATE')
            THEN
                RAISE EXCEPTION '% has effective schema/database CREATE; have the bootstrap administrator remove excess access first', role_name;
            END IF;
        END IF;
        EXECUTE format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), role_name);
        EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', role_name);
    END LOOP;
END;
$$;

GRANT CREATE ON SCHEMA public TO zplex_admin;
COMMIT;

\echo 'Login setup complete; existing passwords and role attributes were preserved.'
\echo 'Set passwords securely with interactive psql \password for each login, including the selected API role.'
\echo 'Next: reconcile catalog ownership, run first-time setup or catalog migrations as zplex_admin, then apply catalog grants.'
