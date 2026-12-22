\set ON_ERROR_STOP on
SET lock_timeout = '10s';
SET statement_timeout = '10min';
SET search_path = public, pg_catalog;
SELECT pg_advisory_lock(209151998);
\ir catalog-state.sql

\if :catalog_empty
    \echo '[SETUP] Creating catalog baseline; database, logins, and API tables are externally managed.'
    BEGIN;
    \ir ../src/main/resources/setup-db.sql
    CREATE TABLE zplex_schema_migrations (
        version text PRIMARY KEY,
        applied_at timestamptz NOT NULL DEFAULT now()
    );
    INSERT INTO zplex_schema_migrations VALUES ('catalog:000');
    \ir ../src/main/resources/migrations/001_preserve_shared_studios.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:001');
    \ir ../src/main/resources/migrations/002_catalog_count_and_sort.sql
    INSERT INTO zplex_schema_migrations VALUES ('catalog:002');
    \ir provision-db-role.sql
    COMMIT;
    \echo '[READY] Catalog baseline and catalog grants created. API tables were not changed.'
    \echo '[NEXT] Once API schema is prepared, run Database - 2. Migrate catalog to apply API-dependent catalog queries.'
    \set setup_result created
\elif :catalog_complete
    \echo '[SKIP] Catalog already exists. No schema, ledger, data, or permission changes were made.'
    \echo '[NEXT] Use Database - 2. Migrate catalog for upgrades.'
    \set setup_result skipped
\else
    DO $$ BEGIN
        RAISE EXCEPTION 'Partial catalog detected. Setup will not overwrite it. Review existing catalog objects and migration history before retrying.';
    END $$;
\endif
SELECT pg_advisory_unlock(209151998);
\echo CATALOG_SETUP_RESULT=:setup_result
