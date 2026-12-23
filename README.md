# zplex-sync

Standalone **indexer / ingest** service for ZPlex Labs. It is a one-shot batch job
(run on a schedule) that walks the Google Drive media libraries, enriches each title
with metadata from **TMDB** and **OMDB**, writes the catalog into **PostgreSQL**, and
refreshes the filter caches in **Redis/Valkey (RedisJSON)**. The API and stream services
read what this job produces — this is the write side of the CQRS split.

```
Google Drive ──▶ zplex-sync ──▶ PostgreSQL (catalog)
   TMDB/OMDB ──▶ (enrich)   ──▶ Redis/Valkey (filter caches, RedisJSON)
```

## How it runs

```bash
# Build the fat jar
./gradlew build            # produces build/libs/zplex-sync.jar

# Run (prod profile = application.properties only)
java -jar build/libs/zplex-sync.jar

# Run with the dev overrides (application.dev.properties)
java -jar build/libs/zplex-sync.jar --dev

# Also re-fetch and overwrite the metadata of every already-indexed title
java -jar build/libs/zplex-sync.jar --refresh-metadata

# Preview file reconciliation without writing to PostgreSQL or Redis
java -jar build/libs/zplex-sync.jar --dry-run
```

Both libraries are planned before any writes. The dry run lists file-level candidates
for insertion, timestamp updates and deletion; it does not verify metadata or refresh
caches. A normal run stops if a library would lose every existing file, at least 100
files, or at least 10 files and 25% of the library. Inspect a dry run first, then use
`--allow-large-deletions` only if those deletions are intentional.
Existing file sizes are reconciled from Drive listings even when timestamps have not
changed. If Drive omits a size, the known value is retained and the omission is logged.

Entry point: `zechs.zplex.sync.MainKt` → `IndexingService()` runs genres, movies, shows,
(metadata refresh when `--refresh-metadata` is passed), then filter caches, and exits.

The schema in `src/main/resources/setup-db.sql` also defines the read-side query functions
`search_media` and `count_media`. Both accept trailing per-user access params
(`p_allowed_ratings` — NULL means no rating ceiling, `p_allow_unrated`, `p_unrated_ratings`,
`p_blacklist_ids`) so `zplex-api` can filter catalog listings by rating rank and hide
blacklisted titles. The daily suggestions function `fetch_titles_for_today` takes matching
access params (`p_allow_movies`, `p_allow_shows`, `p_allowed_ratings`, `p_allow_unrated`,
`p_unrated_ratings`, `p_movie_blacklist`, `p_show_blacklist`) so per-user library flags,
rating ceiling, and per-type blacklist are applied to the two-type suggestion pool.

For an existing database, apply
[`001_preserve_shared_studios.sql`](src/main/resources/migrations/001_preserve_shared_studios.sql)
before the next sync. This removes obsolete title-delete triggers; title-owned rows still
cascade through foreign keys, and shared studio records are retained.

For the matching API catalog update, apply
[`002_catalog_count_and_sort.sql`](src/main/resources/migrations/002_catalog_count_and_sort.sql)
before deploying the API. It updates the query functions without rebuilding catalog data.
Counts use the selected sort field when excluding nulls; results put nulls last and use
the title ID as a stable tie-breaker.

### Database lifecycle and GitHub Actions

A person creates the PostgreSQL 19 database `zplex`, database logins, and GitHub
secrets first. No pipeline creates a database, creates users, or sets passwords.
Setup and upgrades use `ZPLEX_DATABASE_ADMIN_USER=zplex_admin` and
`ZPLEX_DATABASE_ADMIN_PASSWORD`; indexing/refresh use the separate Sync credentials.

| Actions label | When to run | What it does |
|---|---|---|
| **Database - 1. Set up catalog (first run only)** | Once, after manual database/user/secret setup | Creates catalog tables, views, functions, versions `catalog:000`-`002`, and catalog grants in one transaction. |
| **Database - 2. Migrate catalog (existing database)** | After API prerequisites exist, and for later catalog releases | Applies pending catalog migrations and refreshes catalog grants. Never runs first-install setup. |
| **Catalog - Sync Drive changes** | Normal indexing | Reconciles Drive files with catalog data. |
| **Catalog - Refresh metadata (monthly)** | Scheduled or manual metadata refresh | Indexes changes and refreshes existing title metadata. |

Both database workflows accept the existing API login as the **API role** input
(default `zplex_api`). They only check out this repository. All four workflows
share a concurrency group; database SQL also uses the same PostgreSQL advisory lock
so direct psql executions cannot race setup against migrations.

Setup reports **created**, **skipped**, or a clear failure in logs and the Actions
summary. A complete existing catalog is skipped without changing schema, data,
permissions, or the ledger, even if its tables are empty. A partial catalog is
rejected for manual review, not overwritten. SQL errors roll back the entire
first-time setup. Existing untracked catalogs can be adopted by the migration
workflow after its baseline checks; it does not rebuild their objects.

**API boundary:** these workflows never create, alter, grant on, or transfer
ownership of API tables or their identity sequences. API schema preparation and
Hibernate configuration remain with `zplex-api`; no API files are changed by
these pipelines. The checked-in API currently uses `ddl-auto=validate`, which
does not create tables. If a deployment relies on Hibernate creation, that is
configured and authorized separately on the API side, not by Sync setup.

First-time setup intentionally stops before `catalog:003`, whose query functions
read the API schema. Prepare that schema through the API's own process, then run
**Database - 2. Migrate catalog**. Missing API prerequisites cause a visible error;
Sync will not manufacture the missing tables. The migration ledger records only
catalog versions; existing historical `api:*` rows are left untouched.

No extra readiness gates are added to indexing or refresh jobs. They naturally
fail if database setup, required migrations, or credentials are incomplete.

[`003_catalog_search_status_playstate.sql`](src/main/resources/migrations/003_catalog_search_status_playstate.sql)
runs after the required API schema exists and before deploying matching catalog
query consumers. It adds shared count and search predicates for title matching,
show status and account-scoped playstate without replacing the old functions.
Existing shows start with unknown status until the next metadata refresh.

#### Manual execution and retries

The catalog SQL files can be rerun in dependency order. For an existing catalog,
execute complete files in this order in a SQL editor:

1. Sync `001_preserve_shared_studios.sql`, then `002_catalog_count_and_sort.sql`.
2. Ensure the API's own schema process has prepared `users.account_id`, `users.username`,
   and the `played` columns used by catalog queries.
3. Sync `003_catalog_search_status_playstate.sql`. It changes catalog objects only.

Each catalog migration uses one atomic SQL block; failures do not leave
half-applied changes. Migration `003` retains an existing status column and recreates its
query functions. Missing prerequisites still produce an error. If your editor has
an aborted transaction, execute `ROLLBACK` before retrying the complete file.
`setup-db.sql` is the fresh-install catalog baseline. It runs atomically and refuses
to run if any known catalog table, view, or function already exists, even if tables
contain no rows. It never creates or alters API-owned tables.
[`scripts/setup.sql`](scripts/setup.sql), provisioning, and
[`scripts/migrate.sql`](scripts/migrate.sql) use psql commands and must run through psql,
not a generic SQL editor. Afterwards, use the matching migration runner to record
versions for manually applied changes. Existing objects must match the expected
schema; rerunnability is not automatic repair of arbitrary schema differences.

For manual first installation, run `psql -X -f scripts/setup.sql` with the admin
connection environment. For upgrades, run
`psql -X -f scripts/migrate.sql -f scripts/provision-db-role.sql`.
Add `-v api_role=<login>` for a non-default API role. Use TLS for remote databases.
Future catalog releases add a migration file and its versioned transaction in
the migration runner; the existing upgrade workflow remains the entry point.

#### Database users and permissions (PostgreSQL 19)

Use separate logins for migrations and runtime work. These are PostgreSQL roles,
not the API's application accounts.

| Login | Used by | Required access |
|---|---|---|
| `zplex_admin` | Catalog setup and migrations | `CONNECT` to `zplex`, `USAGE, CREATE` on `public`, and ownership of catalog tables, indexes, views, functions, and `zplex_schema_migrations`. No API-table ownership is required. |
| `zplex_sync` | Scheduled indexing and metadata refresh | `CONNECT`, schema `USAGE`, the catalog operations below, `MAINTAIN` on the two materialized views, and `EXECUTE` on the two refresh functions. No auth/user-data access or migration-ledger access. |
| `zplex_api` (or your existing separate API login) | API service | Sync grants catalog reads and catalog query execution only. API-table access, ownership, schema creation, and Hibernate DDL permissions are managed separately by the API owner. No catalog writes, refreshes, or catalog ownership. |

Neither service login needs `SUPERUSER`, `CREATEDB`, `CREATEROLE`, `REPLICATION`,
`BYPASSRLS`, database `CREATE`, catalog ownership, or role memberships. Sync also
must not have schema `CREATE` or own public objects. API-owned tables and any
schema `CREATE` needed by an API-managed Hibernate setup are outside Sync's control.
The migration login needs ownership of catalog objects, not cluster-wide superuser
powers. Owning the database alone does **not** make it the owner of
pre-existing tables or functions.

**Manual login helper (optional):** a person can run
[`scripts/create-db-users.sql`](scripts/create-db-users.sql)
through psql as the bootstrap administrator, connected to the already-created `zplex`.
It creates missing `zplex_admin`, `zplex_sync`, and `zplex_api` logins, grants database
`CONNECT` and schema `USAGE`, and grants schema `CREATE` only to `zplex_admin`:

```sh
psql -X --set=ON_ERROR_STOP=1 -h "$DB_HOST" -p "$DB_PORT" \
  -U "$DB_BOOTSTRAP_USER" -d zplex -f scripts/create-db-users.sql
```

Set `DB_HOST`, `DB_PORT`, and `DB_BOOTSTRAP_USER` first; use `PGSSLMODE=require`
for remote connections. Let psql prompt for the bootstrap password or use a
protected password file. The bootstrap user needs role-creation and grant authority;
`zplex_admin` deliberately does not have `CREATEROLE`.

The script is transactional and rerunnable. It does not set/reset passwords,
alter existing role attributes, transfer ownership, or grant table access.
Afterwards, use interactive psql's `\password zplex_admin`, `\password zplex_sync`,
and `\password zplex_api` (or the service's secure password interface). New logins
have no password until you set one. Do not put passwords in SQL files.

The helper and catalog grant script accept `-v api_role=<login>` instead of
the default `zplex_api`. Use that same role in both database workflow inputs.
No workflow invokes the login helper.

Setup rejects elevated runtime attributes, any runtime role membership (including
non-inherited `SET ROLE` access), database `CREATE`, and Sync schema `CREATE`. Have the
bootstrap administrator review/remove old direct grants, database ownership, or
memberships first. If schema `CREATE` comes from `PUBLIC`, the schema owner must
review that grant; scripts do not revoke shared schema/database privileges from
unrelated users. Default PostgreSQL database `TEMPORARY` privileges are unchanged.

For an existing database, have the current owner/bootstrap administrator transfer
**only catalog objects** to `zplex_admin`, including the two refresh functions and
materialized views. For example, `ALTER TABLE public.shows OWNER TO zplex_admin;`
and `ALTER FUNCTION public.refresh_show_details_mv() OWNER TO zplex_admin;`.
Repeat for all catalog objects, not API tables. Indexes follow their table.
Avoid database-wide `REASSIGN OWNED` in a shared
database because it can change unrelated objects. Merely granting `ALL` on a table
does not authorize migrations to alter its definition.

**After migrations:** run [`scripts/provision-db-role.sql`](scripts/provision-db-role.sql)
as `zplex_admin`, connected to `zplex`. The GitHub migration workflow does this
automatically. For manual migrations, run it explicitly:

```sh
PGPASSWORD="$ZPLEX_DATABASE_ADMIN_PASSWORD" PGSSLMODE=require \
  psql -X -h "$DB_HOST" -p "$DB_PORT" -U "$ZPLEX_DATABASE_ADMIN_USER" -d zplex \
  -f scripts/provision-db-role.sql
```

The script requires the catalog baseline and catalog ownership by `zplex_admin`.
It is transactional and rerunnable. It replaces grants only on named catalog
objects for `PUBLIC` and both service roles, including old column/function grants.
It never changes API-table grants, any identity sequences, ownership, or passwords.
It reports pending API-dependent catalog functions during first installation.
If Sync already has access to an API table, it fails and asks the API owner to
remove that access; it does not repair API permissions itself.
Other roles' explicit grants and unrelated objects are untouched. Review any
additional users with explicit access separately.

Sync permissions follow the SQL in
[`TmdbRepository`](src/main/kotlin/data/repository/TmdbRepository.kt) and the two
refresh calls in [`IndexingService`](src/main/kotlin/data/repository/IndexingService.kt):

| Catalog objects | `zplex_sync` privileges | Reason |
|---|---|---|
| `files` | `SELECT, INSERT, UPDATE, DELETE` | Reconcile Drive files and remove missing files. |
| `movies`, `episodes` | `SELECT, INSERT, UPDATE` | Index and refresh metadata; removal cascades from `files`. |
| `shows`, `seasons` | `SELECT, INSERT, UPDATE, DELETE` | Index/refresh plus trigger-driven removal of empty parents. |
| `genres` | `SELECT, INSERT` | Discover and insert missing genre IDs; no updates/deletes in Sync. |
| `studios` | `SELECT, INSERT, UPDATE` | Discover studios and upsert refreshed metadata; shared studios are not deleted. |
| Movie/show casts, crews, external links | `SELECT, INSERT, DELETE` | Replace child metadata by title ID; no in-place updates. |
| `movie_details_mv`, `show_details_mv` | `MAINTAIN` only | Refresh the existing views; no ownership, DDL, or view reads needed by Sync. |
| `refresh_movie_details_mv()`, `refresh_show_details_mv()` | `EXECUTE` | Current Sync calls these wrappers. |
| API auth/user-data tables, all sequences, migration ledger, API query functions | None | Not used by indexing or metadata refresh. |

Both refresh functions are `SECURITY INVOKER`, with a fixed search path. Existing
definitions are changed by provisioning as well as the fresh baseline. They use
the caller's PostgreSQL 19
[`MAINTAIN`](https://www.postgresql.org/docs/19/sql-refreshmaterializedview.html)
privilege rather than executing as `zplex_admin`. API cannot call them or refresh
views directly. Trigger functions also run as the caller; Sync needs `DELETE`
on seasons/shows for empty-parent cleanup even though its direct deletes target files.
Catalog IDs are supplied by Sync, so it needs no sequence grants.

The script revokes public execution of known project functions and grants API
only the current catalog query signatures that have been installed. Legacy query
overloads are not needed by current clients. Update explicit catalog grants with
future schema changes. Sync scripts do not change global default privileges,
because those could affect future API-managed tables. Avoid broad defaults that
expose accounts to Sync or permit API catalog writes.

| Configuration location | Username | Password |
|---|---|---|
| Sync repository migration secrets | `ZPLEX_DATABASE_ADMIN_USER=zplex_admin` | `ZPLEX_DATABASE_ADMIN_PASSWORD` |
| Sync repository indexing secrets | `ZPLEX_DATABASE_USERNAME=zplex_sync` | `ZPLEX_DATABASE_PASSWORD` |
| API deployment environment | `ZPLEX_DATABASE_USERNAME=zplex_api` (or existing API login) | `ZPLEX_DATABASE_PASSWORD` |

API and Sync use the same runtime variable names in **separate environments**;
they should not share database credentials. `zplex-stream` needs no PostgreSQL login.
Never put migration credentials in runtime configuration.

**Upgrading from the earlier provisioning script:** do not reuse an old copy.
It transferred ownership and schema creation to `zplex_sync`; the current script
deliberately refuses that state. Have the bootstrap administrator transfer only
catalog ownership to `zplex_admin` and remove Sync schema `CREATE` first. Have the
API owner separately reconcile any API ownership/grants left by older scripts, then
run the updated setup, migrations, and grants in that order. No live database
ownership or grants change merely by updating these files.

## Metadata refresh (monthly)

Normal runs only fetch metadata for **new** Drive files. `--refresh-metadata` additionally
re-fetches TMDB/OMDB data for every title already in the catalog and overwrites it in place,
then rebuilds `movie_details_mv` / `show_details_mv` and the filter caches:

- **Movies / shows:** title, plot, tagline, IMDb rating + votes (OMDB), release date/year(s),
  parental rating, runtime, poster, backdrop, logo, trailer, director, genres, studios
  (studio name/logo/country are upserted), cast, crew and external links. Shows also
  store TMDB status as `continuing` (returning or in production), `ended` (ended or
  canceled), or unknown.
- **Seasons:** name, release date/year, poster.
- **Episodes:** title, overview, runtime, air date, still (thumbnail).
- **Kept as-is:** ids, Drive file links (`file_id`), season/episode numbering and parent links,
  and the Drive `modified_time`.

Each title is refreshed in its own transaction; a failing title is logged and skipped. When OMDB
has no data for a show, its status, seasons and episodes (TMDB-only) are still refreshed.

Metadata requests make up to three attempts for transient network failures, HTTP 429,
and HTTP 5xx. Retries wait at least 1–2 seconds and honor `Retry-After`; if the
provider asks for more than 30 seconds, the request fails rather than retrying early.
Permanent errors (including a missing title or exhausted OMDB request quota) aren't retried.

After each completed indexing run (including metadata refresh runs), the Redis/Valkey string key
`zplex:sync:last_completed_at_ms` contains the completion time as a Unix timestamp in milliseconds.
Clients can read it with `GET` and compare it to their previously observed value. The key has no
expiry and may be absent before the first completed run. It is updated even if nothing changed or
individual titles were logged and skipped; a run that aborts before the cache update does not
advance it, even if it already made partial database changes.

The CLI prints how many titles each phase will process, progress every 10% (or 30 seconds), and
per-phase counts for succeeded, skipped, failed and partially processed titles at the end.
`SUCCESS`, `SUCCESS_WITH_SKIPS` and `PARTIAL` (some titles failed or were only partly indexed)
all exit with code 0 after publishing caches and the completion timestamp; skipped, failed and
partial titles raise a warning and are logged with their reasons in the detailed log. Only a
fatal error fails the run (code 1). The timestamp indicates publication, not that every title
succeeded.

## GitHub Actions workflows

| Workflow | File | Triggers | Runs |
| --- | --- | --- | --- |
| `Sync media catalog` | `.github/workflows/build_run.yml` | manual (daily cron kept commented out) | indexing only |
| `Refresh catalog metadata` | `.github/workflows/refresh_metadata.yml` | monthly cron `0 3 1 * *` (1st, 03:00 UTC) + manual | indexing, then `--refresh-metadata` |

Both call the reusable `.github/workflows/sync.yml` (build the jar, then run it with the
repository secrets), so build steps and secrets live in one place. Each can be turned off on its
own from the repository's **Actions** tab (select the workflow → **⋯** → **Disable workflow**);
`sync.yml` has no trigger of its own and should stay enabled. The two share the `zplex-sync`
concurrency group, so a run of one waits for a running one of the other instead of writing to
the database at the same time.

GitHub only runs schedules from the default branch, and disables them in public repositories
after 60 days without repository activity.

Signed-in GitHub users with read access to this public repository can
[view and download workflow logs](https://docs.github.com/en/actions/how-tos/monitor-workflows/use-workflow-run-logs).
Both workflows use `--public-logs`: the workflow log shows phase names, aggregate file and title
counts, progress and the final outcome, not titles, file names or IDs, connection details, raw
exceptions, or library output. Fatal failures report the phase and exception type. This setting
does not change logs from previous runs.

### Detailed log (Grafana Cloud Loki)

The full output (titles, per-title reasons, stack traces) is streamed in batches every two
seconds to [Grafana Cloud](https://grafana.com/pricing/) Loki when the `GRAFANA_LOKI_*`
secrets are set; otherwise it's discarded under `--public-logs`. The free tier deletes logs
automatically after 14 days. An upload failure prints a warning but never fails the sync.

1. Create a free Grafana Cloud stack. Under **Connections → Data sources → grafanacloud-…-logs**,
   copy the Loki URL (e.g. `https://logs-prod-…grafana.net`) and the numeric user.
2. Create an access policy token with the `logs:write` scope (**Administration → Cloud access
   policies**).
3. Add repository secrets `GRAFANA_LOKI_URL`, `GRAFANA_LOKI_USER` and `GRAFANA_LOKI_TOKEN`.
4. Open **Explore** (or **Drilldown → Logs**) in Grafana and query the selector printed at the
   start of the workflow log, e.g. `{service_name="zplex-sync", run_id="<run id>-<attempt>"}`.
   Labels: `service_name`, `run_id`, and `mode` (`index`, `refresh` or `dry-run`).

The same variables also work for local runs (`run_id` is then `local-<epoch ms>`), where the
output is printed to the console as well.

## Configuration

Config is layered: `application.properties` (base) is overridden by
`application.<profile>.properties` when `--dev` is passed. Values support
`${ENV_VAR:default}` placeholders resolved from environment variables first, then JVM
properties, then other properties.

| Key | Purpose |
|-----|---------|
| `tmdb.api.key` / `omdb.api.key` | Metadata provider keys |
| `movies.folder` / `shows.folder` | Google Drive library folder IDs |
| `google.drive.client.email` / `client.id` / `private.key` / `private.key.id` | Drive service-account credentials |
| `zplex.db.host` / `port` / `username` / `password` | PostgreSQL catalog store |
| `zplex.cache.host` / `port` / `username` / `password` | Redis/Valkey (TLS) filter cache |

### Environment variables used now

All placeholders in `src/main/resources/application.properties` are required today
(no defaults are defined there).

| Variable | Required | Purpose |
|----------|----------|---------|
| `GOOGLE_DRIVE_CLIENT_EMAIL` | Yes | Service account email for Drive API JWT auth. |
| `GOOGLE_DRIVE_CLIENT_ID` | Yes | Service account client id. |
| `GOOGLE_DRIVE_PRIVATE_KEY_ID` | Yes | Service account private key id. |
| `GOOGLE_DRIVE_PRIVATE_KEY_PKCS8` | Yes | Service account private key (supports escaped `\\n`). |
| `MOVIES_FOLDER` | Yes | Google Drive folder id for movies library root. |
| `SHOWS_FOLDER` | Yes | Google Drive folder id for shows library root. |
| `ZPLEX_DATABASE_HOST` | Yes | PostgreSQL host. |
| `ZPLEX_DATABASE_PORT` | Yes | PostgreSQL port. |
| `ZPLEX_DATABASE_USERNAME` | Yes | PostgreSQL username. |
| `ZPLEX_DATABASE_PASSWORD` | Yes | PostgreSQL password. |
| `ZPLEX_CACHE_HOST` | Yes | Redis/Valkey host. |
| `ZPLEX_CACHE_PORT` | Yes | Redis/Valkey port. |
| `ZPLEX_CACHE_USERNAME` | Yes | Redis/Valkey username. |
| `ZPLEX_CACHE_PASSWORD` | Yes | Redis/Valkey password. |
| `OMDB_API_KEY` | Yes | OMDB API key for metadata enrichment. |
| `TMDB_API_KEY` | Yes | TMDB API key for metadata enrichment. |
| `GRAFANA_LOKI_URL` | No | Grafana Cloud Loki URL for the [detailed log](#detailed-log-grafana-cloud-loki). |
| `GRAFANA_LOKI_USER` | No | Grafana Cloud Loki numeric user. |
| `GRAFANA_LOKI_TOKEN` | No | Access policy token with `logs:write`. |

## Tech stack

| Concern | Library | Version |
|---------|---------|---------|
| Language | Kotlin (JVM 21) | 2.3.21 |
| Build | Gradle | 9.7.0 |
| Fat jar | GradleUp Shadow | 9.6.1 |
| Codegen | KSP | 2.3.11 |
| Redis/Valkey | Jedis | 8.0.0 |
| HTTP | OkHttp | 5.4.0 |
| REST | Retrofit | 3.0.0 |
| JSON | Moshi | 1.15.2 |
| DB driver | PostgreSQL | 42.7.13 |
| Coroutines | kotlinx-coroutines | 1.11.0 |
| Google Drive | google-api-services-drive | v3-rev20260720-2.0.0 |

## Dependency notes

- **Kotlin is pinned to 2.3.21** (latest with a matching stable KSP `2.3.11`); Kotlin
  2.4.x has no released KSP yet.
- **Shadow moved to the GradleUp coordinates** (`com.gradleup.shadow`); the task class
  namespace stayed `com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar`.
- **Jedis 8 removed `JedisPooled`.** The client is now built via the recommended
  `RedisClient.builder()` family (see `RedisConfig`), and TLS is configured through
  `SslOptions` instead of the deprecated `.ssl(true)` setter. TLS trust uses the JVM
  default truststore — add your provider CA if it is not publicly trusted.

## Continuous integration

Pull requests, including Renovate updates, and pushes to `main` run
`./gradlew --no-daemon clean build shadowJar` on Zulu JDK 21, matching the catalog
workflow. CI validates the Gradle wrapper before building the executable JAR and
running the test task; there are currently no tests in this repository. Verify
behavior separately with a manual/dry run.
