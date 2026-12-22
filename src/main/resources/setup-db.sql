-- First-install catalog baseline; existing catalog objects must never be rebuilt.
DO $catalog_setup$
BEGIN
SET LOCAL search_path = public, pg_catalog;
PERFORM pg_advisory_xact_lock(209151998);
IF EXISTS (
    SELECT FROM pg_class WHERE relnamespace = 'public'::regnamespace
      AND relname IN ('files', 'movies', 'movie_casts', 'movie_crews', 'movie_external_links',
        'genres', 'studios', 'shows', 'show_casts', 'show_crews', 'show_external_links',
        'seasons', 'episodes', 'movie_details_mv', 'show_details_mv')
) OR EXISTS (
    SELECT FROM pg_proc WHERE pronamespace = 'public'::regnamespace
      AND proname IN ('delete_season_if_no_episodes', 'delete_show_if_no_seasons',
        'delete_related_movie_data', 'delete_related_show_data', 'fetch_titles_for_today',
        'search_media', 'count_media', 'refresh_movie_details_mv', 'refresh_show_details_mv',
        'catalog_candidates', 'search_catalog_media', 'count_catalog_media')
) THEN
    RAISE EXCEPTION 'Catalog objects already exist. Use the migration pipeline; first-time setup never rebuilds existing objects.';
END IF;

-- Files
CREATE TABLE IF NOT EXISTS files
(
    id   TEXT PRIMARY KEY NOT NULL,
    name TEXT             NOT NULL,
    size BIGINT           NOT NULL,
    modified_time BIGINT NOT NULL DEFAULT 0
);

-- Movies and related
CREATE TABLE IF NOT EXISTS movies
(
    id              INT   NOT NULL PRIMARY KEY,
    title           TEXT  NOT NULL,
    collection_id   INT,
    file_id         TEXT  NOT NULL,
    imdb_id         TEXT  NOT NULL,
    imdb_rating     DOUBLE PRECISION,
    imdb_votes      INT   NOT NULL,
    release_date    BIGINT,
    release_year    INT   NOT NULL,
    parental_rating TEXT,
    runtime         INT,
    poster_path     TEXT,
    backdrop_path   TEXT,
    logo_image      TEXT,
    trailer_link    TEXT,
    tagline         TEXT,
    plot            TEXT,
    director        TEXT,
    genres          INT[] NOT NULL,
    studios         INT[] NOT NULL,
    FOREIGN KEY (file_id) REFERENCES files (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS movie_casts
(
    id     INT  NOT NULL,
    image  TEXT,
    name   TEXT NOT NULL,
    role   TEXT,
    gender TEXT NOT NULL,
    FOREIGN KEY (id) REFERENCES movies (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS movie_crews
(
    id    INT  NOT NULL,
    image TEXT,
    name  TEXT NOT NULL,
    job   TEXT,
    FOREIGN KEY (id) REFERENCES movies (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS movie_external_links
(
    id   INT  NOT NULL,
    name TEXT NOT NULL,
    url  TEXT NOT NULL,
    FOREIGN KEY (id) REFERENCES movies (id) ON DELETE CASCADE
);

-- Genres and studios
CREATE TABLE IF NOT EXISTS genres
(
    id   INT  NOT NULL PRIMARY KEY,
    name TEXT NOT NULL,
    type TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS studios
(
    id             INT  NOT NULL PRIMARY KEY,
    logo_path      TEXT,
    name           TEXT NOT NULL,
    origin_country TEXT NOT NULL
);

-- Shows and related
CREATE TABLE IF NOT EXISTS shows
(
    id              INT    NOT NULL PRIMARY KEY,
    title           TEXT   NOT NULL,
    imdb_id         TEXT   NOT NULL,
    imdb_rating     DOUBLE PRECISION,
    imdb_votes      INT    NOT NULL,
    release_date    BIGINT,
    release_year    INT    NOT NULL,
    release_year_to BIGINT,
    parental_rating TEXT,
    poster_path     TEXT,
    backdrop_path   TEXT,
    logo_image      TEXT,
    trailer_link    TEXT,
    plot            TEXT,
    director        TEXT,
    genres          INT[]  NOT NULL,
    studios         INT[]  NOT NULL,
    modified_time   BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS show_casts
(
    id     INT  NOT NULL,
    image  TEXT,
    name   TEXT NOT NULL,
    role   TEXT,
    gender TEXT NOT NULL,
    FOREIGN KEY (id) REFERENCES shows (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS show_crews
(
    id    INT  NOT NULL,
    image TEXT,
    name  TEXT NOT NULL,
    job   TEXT,
    FOREIGN KEY (id) REFERENCES shows (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS show_external_links
(
    id   INT  NOT NULL,
    name TEXT NOT NULL,
    url  TEXT NOT NULL,
    FOREIGN KEY (id) REFERENCES shows (id) ON DELETE CASCADE
);

-- Seasons and episodes
CREATE TABLE IF NOT EXISTS seasons
(
    id            INTEGER PRIMARY KEY NOT NULL,
    name          TEXT                NOT NULL,
    season_number INTEGER             NOT NULL,
    release_date  BIGINT,
    release_year  INT                 NOT NULL,
    poster_path   TEXT,
    show_id       INTEGER REFERENCES shows (id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS episodes
(
    id             INTEGER PRIMARY KEY NOT NULL,
    title          TEXT,
    episode_number INTEGER             NOT NULL,
    season_number  INTEGER             NOT NULL,
    overview       TEXT,
    runtime        INT,
    airdate        BIGINT,
    still_path     TEXT,
    season_id      INTEGER REFERENCES seasons (id) ON DELETE CASCADE,
    file_id        TEXT REFERENCES files (id) ON DELETE CASCADE
);

-- Trigger functions
CREATE OR REPLACE FUNCTION delete_season_if_no_episodes()
    RETURNS TRIGGER AS
$$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM episodes WHERE season_id = OLD.season_id) THEN
        DELETE FROM seasons WHERE id = OLD.season_id;
    END IF;
    RETURN OLD;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION delete_show_if_no_seasons()
    RETURNS TRIGGER AS
$$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM seasons WHERE show_id = OLD.show_id) THEN
        DELETE FROM shows WHERE id = OLD.show_id;
    END IF;
    RETURN OLD;
END;
$$ LANGUAGE plpgsql;

-- Triggers (safe recreate)
DROP TRIGGER IF EXISTS check_episodes_before_season_delete ON episodes;
CREATE TRIGGER check_episodes_before_season_delete
    AFTER DELETE
    ON episodes
    FOR EACH ROW
EXECUTE FUNCTION delete_season_if_no_episodes();

DROP TRIGGER IF EXISTS check_seasons_before_show_delete ON seasons;
CREATE TRIGGER check_seasons_before_show_delete
    AFTER DELETE
    ON seasons
    FOR EACH ROW
EXECUTE FUNCTION delete_show_if_no_seasons();

-- Title-owned rows already cascade via foreign keys. Studios are shared.
DROP TRIGGER IF EXISTS delete_related_movie_data_trigger ON movies;
DROP TRIGGER IF EXISTS delete_related_show_data_trigger ON shows;
DROP FUNCTION IF EXISTS delete_related_movie_data();
DROP FUNCTION IF EXISTS delete_related_show_data();

-- Suggestions API and search/count functions
DROP FUNCTION IF EXISTS fetch_titles_for_today(int);
CREATE OR REPLACE FUNCTION fetch_titles_for_today(
    limit_value INT,
    p_allow_movies boolean DEFAULT true,
    p_allow_shows boolean DEFAULT true,
    p_allowed_ratings text[] DEFAULT NULL,
    p_allow_unrated boolean DEFAULT true,
    p_unrated_ratings text[] DEFAULT NULL,
    p_movie_blacklist int[] DEFAULT NULL,
    p_show_blacklist int[] DEFAULT NULL
)
    RETURNS TABLE
            (
                tmdbId        INT,
                title         TEXT,
                poster_path   TEXT,
                backdrop_path TEXT,
                release       TEXT,
                type          TEXT
            )
AS
$$
DECLARE
    now BIGINT;
BEGIN
    now := EXTRACT(EPOCH FROM CURRENT_DATE)::BIGINT;
    RETURN QUERY
        WITH combined_titles AS (SELECT m.id,
                                        m.title,
                                        m.poster_path,
                                        m.backdrop_path,
                                        m.release_year::TEXT as release,
                                        'movie'        AS type
                                 FROM movies m
                                 WHERE p_allow_movies
                                   AND (p_allowed_ratings IS NULL
                                        OR m.parental_rating = ANY(p_allowed_ratings)
                                        OR (p_allow_unrated AND (m.parental_rating IS NULL
                                            OR (p_unrated_ratings IS NOT NULL AND m.parental_rating = ANY(p_unrated_ratings)))))
                                   AND (p_movie_blacklist IS NULL OR m.id <> ALL(p_movie_blacklist))
                                 UNION ALL
                                 SELECT s.id,
                                        s.title,
                                        s.poster_path,
                                        s.backdrop_path,
                                        CASE
                                            WHEN s.release_year_to = 2147483647
                                                THEN CONCAT(s.release_year, ' - Present')
                                            WHEN s.release_year_to IS NULL THEN s.release_year::TEXT
                                            ELSE s.release_year || ' - ' || s.release_year_to
                                            END AS release,
                                        'show'  AS type
                                 FROM shows s
                                 WHERE p_allow_shows
                                   AND (p_allowed_ratings IS NULL
                                        OR s.parental_rating = ANY(p_allowed_ratings)
                                        OR (p_allow_unrated AND (s.parental_rating IS NULL
                                            OR (p_unrated_ratings IS NOT NULL AND s.parental_rating = ANY(p_unrated_ratings)))))
                                   AND (p_show_blacklist IS NULL OR s.id <> ALL(p_show_blacklist)))
        SELECT *
        FROM combined_titles c
        ORDER BY (c.id + now) % GREATEST((SELECT COUNT(*) FROM combined_titles), 1)
        LIMIT limit_value;
END;
$$ LANGUAGE plpgsql;

-- Drop previous signatures so the access-aware versions below are unambiguous
DROP FUNCTION IF EXISTS search_media(text, int[], text[], int[], int[], text, text, boolean, int, int);
DROP FUNCTION IF EXISTS count_media(text, int[], text[], int[], int[], boolean);
DROP FUNCTION IF EXISTS count_media(text, int[], text[], int[], int[], boolean, text[], boolean, text[], int[]);

CREATE OR REPLACE FUNCTION search_media(
    p_table_name text, -- 'movies' or 'shows'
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
    RETURNS TABLE
            (
                tmdbId     int,
                title      text,
                posterPath text,
                imdbRating double precision,
                release    text
            )
AS
$$
DECLARE
    sql_query        text;
    sql_release_expr text;
    sql_offset       int;
    sql_order_expr   text;
    sql_join_files   text := '';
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
            sql_release_expr,
            p_table_name,
            sql_join_files,
            CASE WHEN NOT p_include_nulls THEN 'AND ' || sql_order_expr || ' IS NOT NULL' ELSE '' END,
            sql_order_expr,
            UPPER(p_order_dir),
            p_page_size,
            sql_offset
                 );

    RAISE LOG 'Dynamic search_media query: %', sql_query;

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
AS
$$
DECLARE
    sql_query text;
    total     integer;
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
            p_table_name,
            sql_join_files,
            CASE WHEN NOT p_include_nulls THEN 'AND ' || sql_order_expr || ' IS NOT NULL' ELSE '' END
                 );

    EXECUTE sql_query
        INTO total
        USING p_studios, p_parental_ratings, p_release_years, p_genres,
              p_allowed_ratings, p_allow_unrated, p_unrated_ratings, p_blacklist_ids;

    RETURN total;
END;
$$ LANGUAGE plpgsql;

-- Indexes
CREATE INDEX IF NOT EXISTS idx_movies_studios_gin
    ON movies USING GIN (studios);

CREATE INDEX IF NOT EXISTS idx_movies_genres_gin
    ON movies USING GIN (genres);

CREATE INDEX IF NOT EXISTS idx_movies_parental_rating
    ON movies (parental_rating);

CREATE INDEX IF NOT EXISTS idx_movies_release_year
    ON movies (release_year);

CREATE INDEX IF NOT EXISTS idx_movies_imdb_rating
    ON movies (imdb_rating);

CREATE INDEX IF NOT EXISTS idx_files_modified_time
    ON files (id, modified_time);

CREATE INDEX IF NOT EXISTS idx_shows_studios_gin
    ON shows USING GIN (studios);

CREATE INDEX IF NOT EXISTS idx_shows_genres_gin
    ON shows USING GIN (genres);

CREATE INDEX IF NOT EXISTS idx_shows_parental_rating
    ON shows (parental_rating);

CREATE INDEX IF NOT EXISTS idx_shows_release_year
    ON shows (release_year);

CREATE INDEX IF NOT EXISTS idx_shows_imdb_rating
    ON shows (imdb_rating);

CREATE INDEX IF NOT EXISTS idx_shows_modified_time
    ON shows (modified_time);

-- Materialized views
DROP MATERIALIZED VIEW IF EXISTS movie_details_mv;
CREATE MATERIALIZED VIEW movie_details_mv AS
SELECT m.id,
       m.title,
       m.collection_id,
       m.file_id,
       m.imdb_id,
       TO_CHAR(m.imdb_rating, 'FM9.0')                            AS imdb_rating,
       m.imdb_votes,
       to_char(to_timestamp(m.release_date / 1000), 'DD/MM/YYYY') AS release_date,
       m.release_year,
       m.parental_rating,
       m.runtime,
       m.poster_path,
       m.backdrop_path,
       m.logo_image,
       m.trailer_link,
       m.tagline,
       m.plot,
       m.director,
       g.genres,
       s.studios,
       c.cast,
       cr.crew,
       coll.collections
FROM movies m
         LEFT JOIN LATERAL (
    SELECT json_agg(
                   jsonb_build_object('id', g.id, 'name', g.name)
                   ORDER BY
                       g.name
           ) AS genres
    FROM unnest(m.genres) gid
             JOIN genres g ON g.id = gid
    ) g ON TRUE
         LEFT JOIN LATERAL (
    SELECT json_agg(
                   jsonb_build_object('id', s.id, 'name', s.name, 'logo_path',
                                      s.logo_path, 'origin_country', s.origin_country)
                   ORDER BY
                       s.name
           ) AS studios
    FROM unnest(m.studios) sid
             JOIN studios s ON s.id = sid
    ) s ON TRUE
         LEFT JOIN LATERAL (
    SELECT json_agg(
                   jsonb_build_object(
                           'name', c.name, 'image', c.image, 'gender',
                           c.gender, 'role', c.role
                   )
                   ORDER BY
                       c.role
           ) AS "cast"
    FROM movie_casts c
    WHERE c.id = m.id
    ) c ON TRUE
         LEFT JOIN LATERAL (
    SELECT json_agg(
                   jsonb_build_object(
                           'name', cr.name, 'image', cr.image,
                           'job', cr.job
                   )
                   ORDER BY
                       cr.job
           ) AS crew
    FROM movie_crews cr
    WHERE cr.id = m.id
    ) cr ON TRUE
         LEFT JOIN LATERAL (
    SELECT CASE
               WHEN COUNT(*) > 1 THEN
                   json_agg(
                           jsonb_build_object('id', mm.id, 'title', mm.title)
                           ORDER BY mm.release_date
                   )
               ELSE NULL
               END AS collections
    FROM movies mm
    WHERE mm.collection_id = m.collection_id
    ) coll ON TRUE;

CREATE UNIQUE INDEX IF NOT EXISTS idx_movie_details_id ON movie_details_mv (id);
ALTER MATERIALIZED VIEW movie_details_mv OWNER TO CURRENT_USER;

CREATE OR REPLACE FUNCTION refresh_movie_details_mv()
    RETURNS void
    SECURITY INVOKER
    SET search_path = pg_catalog, public, pg_temp
AS
$$
BEGIN
    REFRESH MATERIALIZED VIEW public.movie_details_mv;
END;
$$ LANGUAGE plpgsql;
ALTER FUNCTION refresh_movie_details_mv() OWNER TO CURRENT_USER;

DROP MATERIALIZED VIEW IF EXISTS show_details_mv;
CREATE MATERIALIZED VIEW show_details_mv AS
SELECT s.id,
       s.title,
       s.imdb_id,
       TO_CHAR(s.imdb_rating, 'FM9.0')                            AS imdb_rating,
       s.imdb_votes,
       to_char(to_timestamp(s.release_date / 1000), 'DD/MM/YYYY') AS release_date,
       CASE
           WHEN s.release_year_to = 2147483647 THEN s.release_year || ' - Present'
           WHEN s.release_year_to IS NULL THEN s.release_year::TEXT
           ELSE s.release_year || ' - ' || s.release_year_to
           END                                                    AS release,
       s.parental_rating,
       s.poster_path,
       s.backdrop_path,
       s.logo_image,
       s.trailer_link,
       s.plot,
       s.director,

       (SELECT json_agg(jsonb_build_object('id', g.id, 'name', g.name) ORDER BY g.name)
        FROM genres g
        WHERE g.id = ANY (s.genres))                              AS genres,

       (SELECT json_agg(jsonb_build_object('id', st.id, 'name', st.name, 'logo_path', st.logo_path, 'origin_country',
                                           st.origin_country) ORDER BY st.name)
        FROM studios st
        WHERE st.id = ANY (s.studios))                            AS studios,

       (SELECT json_agg(jsonb_build_object('name', c.name, 'image', c.image, 'gender', c.gender, 'role', c.role)
                        ORDER BY c.role)
        FROM show_casts c
        WHERE c.id = s.id)                                        AS cast,

       (SELECT json_agg(jsonb_build_object('name', cr.name, 'image', cr.image, 'job', cr.job) ORDER BY cr.job)
        FROM show_crews cr
        WHERE cr.id = s.id)                                       AS crew,

       (SELECT jsonb_build_object(
                       'id', se.id,
                       'name', se.name,
                       'season_number', se.season_number,
                       'release_date', to_char(to_timestamp(se.release_date / 1000), 'DD/MM/YYYY'),
                       'release_year', se.release_year,
                       'poster_path', se.poster_path,
                       'episodes_count', COALESCE(ec.episodes_count, 0)
               )
        FROM seasons se
                 LEFT JOIN (SELECT season_id, COUNT(*) AS episodes_count
                            FROM episodes
                            GROUP BY season_id) ec ON ec.season_id = se.id
        WHERE se.show_id = s.id
        ORDER BY se.season_number DESC
        LIMIT 1)                                                  AS latest_season

FROM shows s;

CREATE UNIQUE INDEX IF NOT EXISTS idx_show_details_id ON show_details_mv (id);
ALTER MATERIALIZED VIEW show_details_mv OWNER TO CURRENT_USER;

CREATE OR REPLACE FUNCTION refresh_show_details_mv()
    RETURNS void
    SECURITY INVOKER
    SET search_path = pg_catalog, public, pg_temp
AS
$$
BEGIN
    REFRESH MATERIALIZED VIEW public.show_details_mv;
END;
$$ LANGUAGE plpgsql;
ALTER FUNCTION refresh_show_details_mv() OWNER TO CURRENT_USER;

-- Set parallel workers
SET max_parallel_workers_per_gather = 4;
END;
$catalog_setup$;
