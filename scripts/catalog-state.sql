WITH relations(name, kind) AS (
    VALUES ('files', 'r'), ('movies', 'r'), ('movie_casts', 'r'), ('movie_crews', 'r'),
        ('movie_external_links', 'r'), ('genres', 'r'), ('studios', 'r'), ('shows', 'r'),
        ('show_casts', 'r'), ('show_crews', 'r'), ('show_external_links', 'r'),
        ('seasons', 'r'), ('episodes', 'r'), ('movie_details_mv', 'm'), ('show_details_mv', 'm')
), functions(name) AS (
    VALUES ('delete_season_if_no_episodes'), ('delete_show_if_no_seasons'),
        ('fetch_titles_for_today'), ('search_media'), ('count_media'),
        ('refresh_movie_details_mv'), ('refresh_show_details_mv')
)
SELECT NOT EXISTS (
    SELECT FROM pg_class c JOIN relations r ON r.name = c.relname
    WHERE c.relnamespace = 'public'::regnamespace
) AND NOT EXISTS (
    SELECT FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
        AND p.proname IN (SELECT name FROM functions UNION ALL
            SELECT unnest(ARRAY['delete_related_movie_data', 'delete_related_show_data',
                'catalog_candidates', 'search_catalog_media', 'count_catalog_media']))
) AND to_regclass('public.zplex_schema_migrations') IS NULL AS catalog_empty,
NOT EXISTS (
    SELECT FROM relations r WHERE NOT EXISTS (
        SELECT FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace
            AND c.relname = r.name AND c.relkind::text = r.kind)
) AND NOT EXISTS (
    SELECT FROM functions f WHERE NOT EXISTS (
        SELECT FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
            AND p.proname = f.name AND p.prokind = 'f')
) AS catalog_complete
\gset
