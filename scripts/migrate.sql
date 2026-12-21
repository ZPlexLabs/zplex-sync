\set ON_ERROR_STOP on
SET lock_timeout = '10s';
SET statement_timeout = '10min';
SET search_path = public;
SELECT pg_advisory_lock(209151998);

CREATE TABLE IF NOT EXISTS zplex_schema_migrations (
    version text PRIMARY KEY,
    applied_at timestamptz NOT NULL DEFAULT now()
);

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:000') AS pending \gset
\if :pending
    BEGIN;
    SELECT to_regclass('files') IS NULL AND to_regclass('movies') IS NULL
           AND to_regclass('shows') IS NULL AS fresh \gset
    \if :fresh
        \ir ../src/main/resources/setup-db.sql
    \endif
    SELECT 'files'::regclass, 'movies'::regclass, 'shows'::regclass, 'seasons'::regclass,
           'episodes'::regclass, 'movie_details_mv'::regclass, 'show_details_mv'::regclass;
    INSERT INTO zplex_schema_migrations VALUES ('catalog:000');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:001') AS pending \gset
\if :pending
    \ir ../src/main/resources/migrations/001_preserve_shared_studios.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:001');
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:002') AS pending \gset
\if :pending
    \ir ../src/main/resources/migrations/002_catalog_count_and_sort.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:002');
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'api:001') AS pending \gset
\if :pending
    BEGIN;
    \i :api_baseline
    INSERT INTO zplex_schema_migrations VALUES ('api:001');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'api:002') AS pending \gset
\if :pending
    BEGIN;
    \i :api_sessions
    INSERT INTO zplex_schema_migrations VALUES ('api:002');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'api:003') AS pending \gset
\if :pending
    BEGIN;
    \i :api_watch_state
    INSERT INTO zplex_schema_migrations VALUES ('api:003');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:003') AS pending \gset
\if :pending
    BEGIN;
    \ir ../src/main/resources/migrations/003_catalog_search_status_playstate.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:003');
    COMMIT;
\endif

SELECT pg_advisory_unlock(209151998);
