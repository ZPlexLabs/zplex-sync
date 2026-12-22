-- Apply with the matching API update; no catalog data is rebuilt.
DO $migration$
BEGIN
SET LOCAL search_path = public, pg_catalog;
PERFORM pg_advisory_xact_lock(209151998);
DROP FUNCTION IF EXISTS count_media(text, int[], text[], int[], int[], boolean, text[], boolean, text[], int[]);

CREATE OR REPLACE FUNCTION search_media(
    p_table_name text,
    p_studios int[] DEFAULT NULL,
    p_parental_ratings text[] DEFAULT NULL,
    p_release_years int[] DEFAULT NULL,
    p_genres int[] DEFAULT NULL,
    p_order_by text DEFAULT 'title',
    p_order_dir text DEFAULT 'ASC',
    p_include_nulls boolean DEFAULT true,
    p_page int DEFAULT 1,
    p_page_size int DEFAULT 50,
    p_allowed_ratings text[] DEFAULT NULL,
    p_allow_unrated boolean DEFAULT true,
    p_unrated_ratings text[] DEFAULT NULL,
    p_blacklist_ids int[] DEFAULT NULL
)
RETURNS TABLE (tmdbId int, title text, posterPath text, imdbRating double precision, release text)
AS $$
DECLARE
    sql_query text;
    sql_release_expr text;
    sql_offset int;
    sql_order_expr text;
    sql_join_files text := '';
BEGIN
    IF p_table_name NOT IN ('movies', 'shows') THEN
        RAISE EXCEPTION 'Invalid table name: %', p_table_name;
    END IF;
    IF p_order_by NOT IN ('title', 'imdb_rating', 'release_year', 'release_date', 'date_added') THEN
        RAISE EXCEPTION 'Invalid order by column: %', p_order_by;
    END IF;
    IF UPPER(p_order_dir) NOT IN ('ASC', 'DESC') THEN
        RAISE EXCEPTION 'Invalid order direction: %', p_order_dir;
    END IF;
    IF p_page < 1 THEN
        RAISE EXCEPTION 'Page must be >= 1';
    END IF;
    IF p_page_size < 1 THEN
        RAISE EXCEPTION 'Page size must be >= 1';
    END IF;

    sql_offset := (p_page - 1) * p_page_size;
    IF p_table_name = 'movies' THEN
        sql_release_expr := 'release_year::TEXT AS release';
    ELSE
        sql_release_expr := 'CASE
                                WHEN release_year_to = 2147483647 THEN release_year::TEXT || '' - Present''
                                WHEN release_year_to IS NULL THEN release_year::TEXT
                                ELSE release_year::TEXT || '' - '' || release_year_to::TEXT
                             END AS release';
    END IF;

    IF p_order_by = 'date_added' THEN
        IF p_table_name = 'movies' THEN
            sql_order_expr := 'f.modified_time';
            sql_join_files := 'JOIN files f ON t.file_id = f.id';
        ELSE
            sql_order_expr := 't.modified_time';
        END IF;
    ELSE
        sql_order_expr := format('t.%I', p_order_by);
    END IF;

    sql_query := format(
            'SELECT t.id AS tmdbId, title, poster_path AS posterPath, imdb_rating AS imdbRating, %s
             FROM %I t
             %s
             WHERE ($1::int[] IS NULL OR studios && $1)
               AND ($2::text[] IS NULL OR parental_rating = ANY($2))
               AND ($3::int[] IS NULL OR release_year = ANY($3))
               AND ($4::int[] IS NULL OR genres && $4)
               AND ($5::text[] IS NULL
                    OR parental_rating = ANY($5)
                    OR ($6 AND (parental_rating IS NULL OR ($7::text[] IS NOT NULL AND parental_rating = ANY($7)))))
               AND ($8::int[] IS NULL OR t.id <> ALL($8))
               %s
             ORDER BY %s %s NULLS LAST, t.id ASC
             LIMIT %s OFFSET %s',
            sql_release_expr, p_table_name, sql_join_files,
            CASE WHEN NOT p_include_nulls THEN 'AND ' || sql_order_expr || ' IS NOT NULL' ELSE '' END,
            sql_order_expr, UPPER(p_order_dir), p_page_size, sql_offset
    );

    RETURN QUERY EXECUTE sql_query
        USING p_studios, p_parental_ratings, p_release_years, p_genres,
              p_allowed_ratings, p_allow_unrated, p_unrated_ratings, p_blacklist_ids;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION count_media(
    p_table_name text,
    p_studios int[] DEFAULT NULL,
    p_parental_ratings text[] DEFAULT NULL,
    p_release_years int[] DEFAULT NULL,
    p_genres int[] DEFAULT NULL,
    p_order_by text DEFAULT 'title',
    p_include_nulls boolean DEFAULT true,
    p_allowed_ratings text[] DEFAULT NULL,
    p_allow_unrated boolean DEFAULT true,
    p_unrated_ratings text[] DEFAULT NULL,
    p_blacklist_ids int[] DEFAULT NULL
)
RETURNS integer
AS $$
DECLARE
    sql_query text;
    total integer;
    sql_order_expr text;
    sql_join_files text := '';
BEGIN
    IF p_table_name NOT IN ('movies', 'shows') THEN
        RAISE EXCEPTION 'Invalid table name: %', p_table_name;
    END IF;
    IF p_order_by NOT IN ('title', 'imdb_rating', 'release_year', 'release_date', 'date_added') THEN
        RAISE EXCEPTION 'Invalid order by column: %', p_order_by;
    END IF;
    IF p_order_by = 'date_added' AND p_table_name = 'movies' THEN
        sql_order_expr := 'f.modified_time';
        sql_join_files := 'JOIN files f ON t.file_id = f.id';
    ELSIF p_order_by = 'date_added' THEN
        sql_order_expr := 't.modified_time';
    ELSE
        sql_order_expr := format('t.%I', p_order_by);
    END IF;

    sql_query := format(
            'SELECT count(*)::int
             FROM %I t
             %s
             WHERE ($1::int[] IS NULL OR studios && $1)
               AND ($2::text[] IS NULL OR parental_rating = ANY($2))
               AND ($3::int[] IS NULL OR release_year = ANY($3))
               AND ($4::int[] IS NULL OR genres && $4)
               AND ($5::text[] IS NULL
                    OR parental_rating = ANY($5)
                    OR ($6 AND (parental_rating IS NULL OR ($7::text[] IS NOT NULL AND parental_rating = ANY($7)))))
               AND ($8::int[] IS NULL OR t.id <> ALL($8))
               %s',
            p_table_name, sql_join_files,
            CASE WHEN NOT p_include_nulls THEN 'AND ' || sql_order_expr || ' IS NOT NULL' ELSE '' END
    );

    EXECUTE sql_query INTO total
        USING p_studios, p_parental_ratings, p_release_years, p_genres,
              p_allowed_ratings, p_allow_unrated, p_unrated_ratings, p_blacklist_ids;
    RETURN total;
END;
$$ LANGUAGE plpgsql;
END;
$migration$;
