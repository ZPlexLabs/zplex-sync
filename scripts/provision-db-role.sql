\set ON_ERROR_STOP on

BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '10s';
SELECT pg_advisory_xact_lock(209151998);

DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'zplex_sync') THEN
        CREATE ROLE zplex_sync LOGIN;
    ELSIF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'zplex_sync' AND rolcanlogin) THEN
        RAISE EXCEPTION 'zplex_sync already exists but cannot log in';
    END IF;
    EXECUTE format('GRANT CONNECT ON DATABASE %I TO zplex_sync', current_database());
END;
$$;

GRANT USAGE, CREATE ON SCHEMA public TO zplex_sync;

DO $$
DECLARE
    obj record;
BEGIN
    FOR obj IN
        SELECT c.relname, c.relkind
        FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace
          AND c.relowner <> 'zplex_sync'::regrole
          AND ((c.relkind IN ('r', 'p') AND c.relname IN (
                'zplex_schema_migrations', 'files', 'movies', 'movie_casts', 'movie_crews',
                'movie_external_links', 'genres', 'studios', 'shows', 'show_casts', 'show_crews',
                'show_external_links', 'seasons', 'episodes',
                'users', 'refresh_tokens', 'auth_sessions', 'auth_refresh_tokens',
                'user_blacklist', 'watch_progress', 'played', 'watchlist', 'playlist', 'playlist_item'
              )) OR (c.relkind = 'm' AND c.relname IN ('movie_details_mv', 'show_details_mv')))
    LOOP
        -- PostgreSQL transfers table-owned sequences and indexes with their table.
        EXECUTE format('ALTER %s public.%I OWNER TO zplex_sync',
            CASE obj.relkind WHEN 'm' THEN 'MATERIALIZED VIEW' ELSE 'TABLE' END, obj.relname);
    END LOOP;

    FOR obj IN
        SELECT p.oid::regprocedure AS signature
        FROM unnest(ARRAY[
            'public.delete_season_if_no_episodes()',
            'public.delete_show_if_no_seasons()',
            'public.delete_related_movie_data()',
            'public.delete_related_show_data()',
            'public.refresh_movie_details_mv()',
            'public.refresh_show_details_mv()',
            'public.fetch_titles_for_today(integer)',
            'public.fetch_titles_for_today(integer,boolean,boolean,text[],boolean,text[],integer[],integer[])',
            'public.search_media(text,integer[],text[],integer[],integer[],text,text,boolean,integer,integer)',
            'public.search_media(text,integer[],text[],integer[],integer[],text,text,boolean,integer,integer,text[],boolean,text[],integer[])',
            'public.count_media(text,integer[],text[],integer[],integer[],boolean)',
            'public.count_media(text,integer[],text[],integer[],integer[],boolean,text[],boolean,text[],integer[])',
            'public.count_media(text,integer[],text[],integer[],integer[],text,boolean,text[],boolean,text[],integer[])',
            'public.catalog_candidates(text,integer[],text[],integer[],integer[],text,boolean,text[],boolean,text[],integer[],text,text,text,uuid)',
            'public.search_catalog_media(text,integer[],text[],integer[],integer[],text,text,boolean,integer,integer,text[],boolean,text[],integer[],text,text,text,uuid)',
            'public.count_catalog_media(text,integer[],text[],integer[],integer[],text,boolean,text[],boolean,text[],integer[],text,text,text,uuid)'
        ]) AS known(signature)
        JOIN pg_proc p ON p.oid = to_regprocedure(known.signature)
        WHERE p.prokind = 'f' AND p.proowner <> 'zplex_sync'::regrole
    LOOP
        EXECUTE format('ALTER FUNCTION %s OWNER TO zplex_sync', obj.signature);
    END LOOP;
END;
$$;

\if :{?api_role}
-- Preserve a separate API login's runtime access when ownership changes.
SELECT set_config('zplex.api_role', :'api_role', true) AS api_role_setting \gset
SELECT format('GRANT CONNECT ON DATABASE %I TO %I', current_database(), :'api_role') \gexec
GRANT USAGE ON SCHEMA public TO :"api_role";
SET LOCAL ROLE zplex_sync;

DO $$
DECLARE
    api_role text := current_setting('zplex.api_role');
    rel text;
    seq record;
BEGIN
    FOREACH rel IN ARRAY ARRAY['files', 'movies', 'genres', 'studios', 'shows', 'seasons', 'episodes',
        'movie_casts', 'movie_crews', 'show_casts', 'show_crews', 'movie_details_mv', 'show_details_mv']
    LOOP
        IF to_regclass(format('public.%I', rel)) IS NOT NULL THEN
            EXECUTE format('GRANT SELECT ON public.%I TO %I', rel, api_role);
        END IF;
    END LOOP;

    FOR rel IN SELECT relname FROM pg_class
        WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'p')
          AND relname IN ('users', 'refresh_tokens', 'auth_sessions', 'auth_refresh_tokens',
                'user_blacklist', 'watch_progress', 'played', 'watchlist', 'playlist', 'playlist_item')
    LOOP
        EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON public.%I TO %I', rel, api_role);
        FOR seq IN
            SELECT s.oid::regclass AS name
            FROM pg_class s
            JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = s.oid
            WHERE s.relkind = 'S' AND d.refclassid = 'pg_class'::regclass
              AND d.refobjid = to_regclass(format('public.%I', rel)) AND d.deptype IN ('a', 'i')
        LOOP
            EXECUTE format('GRANT USAGE ON SEQUENCE %s TO %I', seq.name, api_role);
        END LOOP;
    END LOOP;

    FOR rel IN SELECT p.oid::regprocedure::text FROM pg_proc p
        WHERE p.pronamespace = 'public'::regnamespace AND p.proowner = 'zplex_sync'::regrole
          AND p.proname IN ('fetch_titles_for_today', 'search_media', 'count_media',
                'catalog_candidates', 'search_catalog_media', 'count_catalog_media')
    LOOP
        EXECUTE format('GRANT EXECUTE ON FUNCTION %s TO %I', rel, api_role);
    END LOOP;
END;
$$;
\endif

COMMIT;
