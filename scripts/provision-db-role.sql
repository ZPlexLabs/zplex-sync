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
    runtime_role text;
    obj record;
    col record;
    privileges record;
    sequence_name regclass;
    api_role text := current_setting('zplex.api_role');
    admin_oid oid := 'zplex_admin'::regrole;
BEGIN
    IF api_role IN ('zplex_admin', 'zplex_sync') THEN
        RAISE EXCEPTION 'The API must have a separate runtime login';
    END IF;
    FOREACH runtime_role IN ARRAY ARRAY['zplex_sync', api_role]
    LOOP
        IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = runtime_role AND rolcanlogin
            AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole
            AND NOT rolreplication AND NOT rolbypassrls)
        THEN
            RAISE EXCEPTION '% must be an existing, unprivileged LOGIN role', runtime_role;
        END IF;
        IF EXISTS (SELECT FROM pg_auth_members WHERE member = runtime_role::regrole) THEN
            RAISE EXCEPTION '% must not have role memberships; review inherited and SET ROLE access', runtime_role;
        END IF;
        IF has_database_privilege(runtime_role, current_database(), 'CREATE') THEN
            RAISE EXCEPTION '% has database CREATE privileges; remove ownership or excess grants first', runtime_role;
        END IF;
        IF EXISTS (SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace
                AND relowner = runtime_role::regrole)
            OR EXISTS (SELECT FROM pg_proc WHERE pronamespace = 'public'::regnamespace
                AND proowner = runtime_role::regrole)
        THEN
            RAISE EXCEPTION '% owns public objects; transfer ZPlex objects to zplex_admin before provisioning', runtime_role;
        END IF;
    END LOOP;

    IF has_schema_privilege('zplex_sync', 'public', 'CREATE')
        OR has_schema_privilege(api_role, 'public', 'CREATE')
    THEN
        RAISE EXCEPTION 'Runtime roles have effective public schema CREATE; have the schema owner review direct/PUBLIC grants before retrying';
    END IF;

    FOR privileges IN SELECT * FROM (VALUES
        ('files', 'SELECT, INSERT, UPDATE, DELETE', 'SELECT'),
        ('movies', 'SELECT, INSERT, UPDATE', 'SELECT'),
        ('shows', 'SELECT, INSERT, UPDATE, DELETE', 'SELECT'),
        ('seasons', 'SELECT, INSERT, UPDATE, DELETE', 'SELECT'),
        ('episodes', 'SELECT, INSERT, UPDATE', 'SELECT'),
        ('genres', 'SELECT, INSERT', 'SELECT'),
        ('studios', 'SELECT, INSERT, UPDATE', 'SELECT'),
        ('movie_casts', 'SELECT, INSERT, DELETE', 'SELECT'),
        ('movie_crews', 'SELECT, INSERT, DELETE', 'SELECT'),
        ('show_casts', 'SELECT, INSERT, DELETE', 'SELECT'),
        ('show_crews', 'SELECT, INSERT, DELETE', 'SELECT'),
        ('movie_external_links', 'SELECT, INSERT, DELETE', NULL),
        ('show_external_links', 'SELECT, INSERT, DELETE', NULL),
        ('movie_details_mv', 'MAINTAIN', 'SELECT'),
        ('show_details_mv', 'MAINTAIN', 'SELECT'),
        ('users', NULL, 'SELECT, INSERT, UPDATE, DELETE'),
        ('auth_sessions', NULL, 'SELECT, INSERT, UPDATE, DELETE'),
        ('auth_refresh_tokens', NULL, 'SELECT, INSERT, UPDATE'),
        ('refresh_tokens', NULL, 'DELETE'),
        ('user_blacklist', NULL, 'SELECT, INSERT, DELETE'),
        ('watch_progress', NULL, 'SELECT, INSERT, UPDATE, DELETE'),
        ('played', NULL, 'SELECT, INSERT, DELETE'),
        ('watchlist', NULL, 'SELECT, INSERT, DELETE'),
        ('playlist', NULL, 'SELECT, INSERT, UPDATE, DELETE'),
        ('playlist_item', NULL, 'SELECT, INSERT, UPDATE, DELETE'),
        ('zplex_schema_migrations', NULL, NULL)
    ) AS permissions(relation, sync_grants, api_grants)
    LOOP
        SELECT c.oid, c.relowner INTO STRICT obj
        FROM pg_class c WHERE c.oid = format('public.%I', privileges.relation)::regclass;
        IF obj.relowner <> admin_oid THEN
            RAISE EXCEPTION 'public.% must be owned by zplex_admin', privileges.relation;
        END IF;
        EXECUTE format('REVOKE ALL ON TABLE public.%I FROM PUBLIC, zplex_sync, %I',
            privileges.relation, api_role);
        FOR col IN SELECT attname FROM pg_attribute
            WHERE attrelid = obj.oid AND attnum > 0 AND NOT attisdropped AND attacl IS NOT NULL
        LOOP
            EXECUTE format(
                'REVOKE SELECT (%1$I), INSERT (%1$I), UPDATE (%1$I), REFERENCES (%1$I) ON public.%2$I FROM PUBLIC, zplex_sync, %3$I',
                col.attname, privileges.relation, api_role);
        END LOOP;
        IF privileges.sync_grants IS NOT NULL THEN
            EXECUTE format('GRANT %s ON TABLE public.%I TO zplex_sync',
                privileges.sync_grants, privileges.relation);
        END IF;
        IF privileges.api_grants IS NOT NULL THEN
            EXECUTE format('GRANT %s ON TABLE public.%I TO %I',
                privileges.api_grants, privileges.relation, api_role);
        END IF;
    END LOOP;
    EXECUTE format('GRANT SELECT (user_id) ON public.refresh_tokens TO %I', api_role);

    FOR privileges IN SELECT * FROM (VALUES
        ('refresh_tokens', false), ('watch_progress', true), ('played', true),
        ('watchlist', true), ('playlist', true), ('playlist_item', true)
    ) AS identities(relation, api_usage)
    LOOP
        sequence_name := pg_get_serial_sequence(format('public.%I', privileges.relation), 'id')::regclass;
        IF sequence_name IS NULL THEN
            RAISE EXCEPTION 'public.% has no identity sequence', privileges.relation;
        END IF;
        IF (SELECT relowner FROM pg_class WHERE oid = sequence_name) <> admin_oid THEN
            RAISE EXCEPTION '% must be owned by zplex_admin', sequence_name;
        END IF;
        EXECUTE format('REVOKE ALL ON SEQUENCE %s FROM PUBLIC, zplex_sync, %I', sequence_name, api_role);
        IF privileges.api_usage THEN
            EXECUTE format('GRANT USAGE ON SEQUENCE %s TO %I', sequence_name, api_role);
        END IF;
    END LOOP;

    FOR privileges IN SELECT * FROM (VALUES
        ('refresh_movie_details_mv()', false),
        ('refresh_show_details_mv()', false),
        ('delete_season_if_no_episodes()', false),
        ('delete_show_if_no_seasons()', false),
        ('fetch_titles_for_today(integer,boolean,boolean,text[],boolean,text[],integer[],integer[])', true),
        ('catalog_candidates(text,integer[],text[],integer[],integer[],text,boolean,text[],boolean,text[],integer[],text,text,text,uuid)', true),
        ('search_catalog_media(text,integer[],text[],integer[],integer[],text,text,boolean,integer,integer,text[],boolean,text[],integer[],text,text,text,uuid)', true),
        ('count_catalog_media(text,integer[],text[],integer[],integer[],text,boolean,text[],boolean,text[],integer[],text,text,text,uuid)', true)
    ) AS functions(signature, api_execute)
    LOOP
        SELECT p.oid::regprocedure AS signature, p.proowner INTO STRICT obj
        FROM pg_proc p WHERE p.oid = ('public.' || privileges.signature)::regprocedure;
        IF obj.proowner <> admin_oid THEN
            RAISE EXCEPTION '% must be owned by zplex_admin', obj.signature;
        END IF;
        EXECUTE format('ALTER FUNCTION %s SECURITY INVOKER', obj.signature);
        EXECUTE format('ALTER FUNCTION %s SET search_path = pg_catalog, public, pg_temp', obj.signature);
        EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC, zplex_sync, %I', obj.signature, api_role);
        IF privileges.api_execute THEN
            EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I', obj.signature, api_role);
        END IF;
    END LOOP;
    GRANT EXECUTE ON FUNCTION public.refresh_movie_details_mv(), public.refresh_show_details_mv() TO zplex_sync;

    FOR obj IN SELECT p.oid::regprocedure AS signature, p.proowner
        FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
            AND p.proname IN ('search_media', 'count_media', 'fetch_titles_for_today',
                'delete_related_movie_data', 'delete_related_show_data')
    LOOP
        IF obj.proowner <> admin_oid THEN
            RAISE EXCEPTION '% must be owned by zplex_admin', obj.signature;
        END IF;
        IF obj.signature::oid <> 'public.fetch_titles_for_today(integer,boolean,boolean,text[],boolean,text[],integer[],integer[])'::regprocedure THEN
            EXECUTE format('REVOKE ALL ON FUNCTION %s FROM PUBLIC, zplex_sync, %I', obj.signature, api_role);
        END IF;
    END LOOP;

    FOREACH runtime_role IN ARRAY ARRAY['zplex_sync', api_role]
    LOOP
        IF NOT has_database_privilege(runtime_role, current_database(), 'CONNECT')
            OR NOT has_schema_privilege(runtime_role, 'public', 'USAGE')
        THEN
            RAISE EXCEPTION '% needs database CONNECT and schema USAGE; run create-db-users.sql first', runtime_role;
        END IF;
    END LOOP;
    FOR privileges IN SELECT * FROM (VALUES (''), (' IN SCHEMA public')) AS scopes(clause)
    LOOP
        EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE zplex_admin%s REVOKE ALL ON TABLES FROM PUBLIC, zplex_sync, %I',
            privileges.clause, api_role);
        EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE zplex_admin%s REVOKE ALL ON SEQUENCES FROM PUBLIC, zplex_sync, %I',
            privileges.clause, api_role);
        EXECUTE format('ALTER DEFAULT PRIVILEGES FOR ROLE zplex_admin%s REVOKE ALL ON FUNCTIONS FROM PUBLIC, zplex_sync, %I',
            privileges.clause, api_role);
    END LOOP;
END;
$$;
COMMIT;

\echo 'Compartmentalized runtime grants applied; no passwords or object ownership were changed.'
