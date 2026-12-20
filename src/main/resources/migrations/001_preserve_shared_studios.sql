BEGIN;

DROP TRIGGER IF EXISTS delete_related_movie_data_trigger ON movies;
DROP TRIGGER IF EXISTS delete_related_show_data_trigger ON shows;
DROP FUNCTION IF EXISTS delete_related_movie_data();
DROP FUNCTION IF EXISTS delete_related_show_data();

COMMIT;
