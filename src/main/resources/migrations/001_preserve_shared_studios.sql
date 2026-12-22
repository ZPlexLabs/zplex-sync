DO $migration$
BEGIN
SET LOCAL search_path = public, pg_catalog;
PERFORM pg_advisory_xact_lock(209151998);

DROP TRIGGER IF EXISTS delete_related_movie_data_trigger ON movies;
DROP TRIGGER IF EXISTS delete_related_show_data_trigger ON shows;
DROP FUNCTION IF EXISTS delete_related_movie_data();
DROP FUNCTION IF EXISTS delete_related_show_data();

END;
$migration$;
