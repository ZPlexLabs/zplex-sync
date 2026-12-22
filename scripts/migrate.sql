\set ON_ERROR_STOP on
SET lock_timeout = '10s';
SET statement_timeout = '10min';
SET search_path = public, pg_catalog;
SELECT pg_advisory_lock(209151998);
\ir catalog-state.sql
\if :catalog_complete
\else
    DO $$ BEGIN
        RAISE EXCEPTION 'A complete catalog baseline is required. Run first-time setup for an empty catalog; repair partial catalogs manually. No migrations were applied.';
    END $$;
\endif

CREATE TABLE IF NOT EXISTS zplex_schema_migrations (
    version text PRIMARY KEY,
    applied_at timestamptz NOT NULL DEFAULT now()
);

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:000') AS pending \gset
\if :pending
    \echo '[MIGRATE] Recording existing catalog baseline without rebuilding objects.'
    INSERT INTO zplex_schema_migrations VALUES ('catalog:000');
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:001') AS pending \gset
\if :pending
    \echo '[MIGRATE] catalog:001 - Preserve shared studios'
    BEGIN;
    \ir ../src/main/resources/migrations/001_preserve_shared_studios.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:001');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:002') AS pending \gset
\if :pending
    \echo '[MIGRATE] catalog:002 - Catalog count and sorting'
    BEGIN;
    \ir ../src/main/resources/migrations/002_catalog_count_and_sort.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:002');
    COMMIT;
\endif

SELECT NOT EXISTS (SELECT FROM zplex_schema_migrations WHERE version = 'catalog:003') AS pending \gset
\if :pending
    \echo '[MIGRATE] catalog:003 - Search, status and playstate (requires existing API schema)'
    BEGIN;
    \ir ../src/main/resources/migrations/003_catalog_search_status_playstate.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:003');
    COMMIT;
\else
    \echo '[SKIP] catalog:003 already applied.'
\endif

SELECT pg_advisory_unlock(209151998);
\echo '[READY] Catalog migrations are up to date. API schema was not modified.'
