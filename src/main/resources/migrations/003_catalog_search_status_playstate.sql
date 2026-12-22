DO $migration$
BEGIN
SET LOCAL search_path = public, pg_catalog;
PERFORM pg_advisory_xact_lock(209151998);
IF EXISTS (
    SELECT FROM (VALUES ('users', 'account_id'), ('users', 'username'),
        ('played', 'id'), ('played', 'username'), ('played', 'media_type'), ('played', 'tmdb_id'),
        ('played', 'season_number'), ('played', 'episode_number')) AS required(relation, column_name)
    WHERE NOT EXISTS (SELECT FROM pg_attribute
        WHERE attrelid = to_regclass(format('public.%I', required.relation))
            AND attname = required.column_name AND NOT attisdropped)
)
THEN
    RAISE EXCEPTION 'API schema is not ready: users/account_id and played columns are required. Prepare API schema separately, then retry catalog migration 003. Sync does not create or alter API tables.';
END IF;
ALTER TABLE shows ADD COLUMN IF NOT EXISTS catalog_status text;
IF NOT EXISTS (SELECT FROM pg_constraint
    WHERE conrelid = 'public.shows'::regclass AND conname = 'shows_catalog_status_check')
THEN
    ALTER TABLE shows ADD CONSTRAINT shows_catalog_status_check CHECK (catalog_status IN ('continuing', 'ended'));
END IF;
ALTER TABLE shows VALIDATE CONSTRAINT shows_catalog_status_check;

CREATE OR REPLACE FUNCTION catalog_candidates(
    p_table text, p_studios int[], p_ratings text[], p_years int[], p_genres int[],
    p_sort text, p_include_nulls boolean, p_allowed_ratings text[],
    p_allow_unrated boolean, p_unrated_ratings text[], p_blacklist int[],
    p_query text, p_status text, p_playstate text, p_account_id uuid
)
RETURNS TABLE (
    id int, title text, poster_path text, imdb_rating double precision, release text,
    release_year int, release_date bigint, date_added bigint
)
LANGUAGE sql STABLE
AS $$
    WITH titles AS (
        SELECT m.id, m.title, m.poster_path, m.imdb_rating, m.release_year::text AS release,
               m.release_year, m.release_date, f.modified_time AS date_added,
               m.studios, m.genres, m.parental_rating, NULL::text AS status
        FROM movies m JOIN files f ON f.id = m.file_id WHERE p_table = 'movies'
        UNION ALL
        SELECT s.id, s.title, s.poster_path, s.imdb_rating,
               CASE WHEN s.release_year_to = 2147483647 THEN s.release_year::text || ' - Present'
                    WHEN s.release_year_to IS NULL THEN s.release_year::text
                    ELSE s.release_year::text || ' - ' || s.release_year_to::text END,
               s.release_year, s.release_date, s.modified_time, s.studios, s.genres,
               s.parental_rating, s.catalog_status
        FROM shows s WHERE p_table = 'shows'
    )
    SELECT t.id, t.title, t.poster_path, t.imdb_rating, t.release, t.release_year,
           t.release_date, t.date_added
    FROM titles t CROSS JOIN users u
    WHERE u.account_id = p_account_id
      AND (p_studios IS NULL OR t.studios && p_studios)
      AND (p_ratings IS NULL OR t.parental_rating = ANY(p_ratings))
      AND (p_years IS NULL OR t.release_year = ANY(p_years))
      AND (p_genres IS NULL OR t.genres && p_genres)
      AND (p_allowed_ratings IS NULL OR t.parental_rating = ANY(p_allowed_ratings)
           OR (p_allow_unrated AND (t.parental_rating IS NULL OR t.parental_rating = ANY(p_unrated_ratings))))
      AND (p_blacklist IS NULL OR t.id <> ALL(p_blacklist))
      AND (p_query IS NULL OR strpos(lower(t.title), lower(p_query)) > 0)
      AND (p_status IS NULL OR t.status = p_status)
      AND (p_include_nulls OR CASE p_sort
          WHEN 'title' THEN t.title IS NOT NULL
          WHEN 'imdb_rating' THEN t.imdb_rating IS NOT NULL
          WHEN 'release_year' THEN t.release_year IS NOT NULL
          WHEN 'release_date' THEN t.release_date IS NOT NULL
          WHEN 'date_added' THEN t.date_added IS NOT NULL
          ELSE false END)
      AND (p_playstate IS NULL OR (p_playstate = 'played') = CASE p_table
          WHEN 'movies' THEN EXISTS (
              SELECT FROM played p
              WHERE p.username = u.username AND p.media_type = 'MOVIE' AND p.tmdb_id = t.id
                AND p.season_number = 0 AND p.episode_number = 0
          )
          ELSE COALESCE((
              SELECT bool_and(p.id IS NOT NULL)
              FROM seasons se
              JOIN episodes ep ON ep.season_id = se.id
              JOIN files f ON f.id = ep.file_id
              LEFT JOIN played p ON p.username = u.username AND p.media_type = 'SHOW' AND p.tmdb_id = t.id
                  AND p.season_number = se.season_number AND p.episode_number = ep.episode_number
              WHERE se.show_id = t.id AND se.season_number > 0 AND ep.episode_number > 0
          ), false) END);
$$;

CREATE OR REPLACE FUNCTION search_catalog_media(
    p_table text, p_studios int[], p_ratings text[], p_years int[], p_genres int[],
    p_sort text, p_direction text, p_include_nulls boolean, p_page int, p_limit int,
    p_allowed_ratings text[], p_allow_unrated boolean, p_unrated_ratings text[], p_blacklist int[],
    p_query text, p_status text, p_playstate text, p_account_id uuid
)
RETURNS TABLE (tmdbId int, title text, posterPath text, imdbRating double precision, release text)
LANGUAGE plpgsql STABLE
AS $$
BEGIN
    IF p_sort NOT IN ('title', 'imdb_rating', 'release_year', 'release_date', 'date_added')
        OR p_direction NOT IN ('ASC', 'DESC') OR p_page < 1 OR p_limit NOT BETWEEN 1 AND 100 THEN
        RAISE EXCEPTION 'Invalid catalog sort or page';
    END IF;
    RETURN QUERY EXECUTE format(
        'SELECT c.id, c.title, c.poster_path, c.imdb_rating, c.release
         FROM catalog_candidates($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11,$12,$13,$14,$15) c
         ORDER BY c.%I %s NULLS LAST, c.id ASC LIMIT $16 OFFSET $17', p_sort, p_direction)
    USING p_table, p_studios, p_ratings, p_years, p_genres, p_sort, p_include_nulls,
          p_allowed_ratings, p_allow_unrated, p_unrated_ratings, p_blacklist, p_query,
          p_status, p_playstate, p_account_id, p_limit, (p_page::bigint - 1) * p_limit;
END;
$$;

CREATE OR REPLACE FUNCTION count_catalog_media(
    p_table text, p_studios int[], p_ratings text[], p_years int[], p_genres int[],
    p_sort text, p_include_nulls boolean, p_allowed_ratings text[],
    p_allow_unrated boolean, p_unrated_ratings text[], p_blacklist int[],
    p_query text, p_status text, p_playstate text, p_account_id uuid
)
RETURNS int
LANGUAGE sql STABLE
AS $$
    SELECT count(*)::int
    FROM catalog_candidates(p_table, p_studios, p_ratings, p_years, p_genres, p_sort, p_include_nulls,
         p_allowed_ratings, p_allow_unrated, p_unrated_ratings, p_blacklist,
         p_query, p_status, p_playstate, p_account_id);
$$;
END;
$migration$;
