package zechs.zplex.sync.data.repository

import com.google.api.services.drive.model.File
import com.google.gson.GsonBuilder
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import zechs.zplex.sync.data.model.DriveFile
import zechs.zplex.sync.data.model.DrivePathFile
import zechs.zplex.sync.data.model.Episode
import zechs.zplex.sync.data.model.EpisodeRef
import zechs.zplex.sync.data.model.Movie
import zechs.zplex.sync.data.model.Season
import zechs.zplex.sync.data.model.SeasonRef
import zechs.zplex.sync.data.model.Show
import zechs.zplex.sync.data.model.omdb.OmdbTvResponse
import zechs.zplex.sync.data.model.tmdb.SeasonEpisode
import zechs.zplex.sync.data.model.tmdb.TvResponse
import zechs.zplex.sync.data.model.tmdb.TvSeason
import zechs.zplex.sync.data.remote.OmdbApi
import zechs.zplex.sync.data.remote.TmdbApi
import zechs.zplex.sync.utils.AppConfig
import zechs.zplex.sync.utils.Constants.Companion.OMDB_API_URL
import zechs.zplex.sync.utils.Constants.Companion.TMDB_API_URL
import zechs.zplex.sync.utils.GoogleDrive
import zechs.zplex.sync.data.repository.SyncSummary.Phase
import zechs.zplex.sync.utils.OmdbApiKeyInterceptor
import zechs.zplex.sync.utils.RedisConfig
import zechs.zplex.sync.utils.SyncLog
import zechs.zplex.sync.utils.SynchronousCallAdapterFactory
import zechs.zplex.sync.utils.TmdbApiKeyInterceptor
import zechs.zplex.sync.utils.ext.nullIfNA
import zechs.zplex.sync.utils.ext.nullIfNAOrElse
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.util.Date
import java.util.Locale


class IndexingService(
    private val refreshMetadata: Boolean = false,
    private val dryRun: Boolean = false,
    private val allowLargeDeletions: Boolean = false
) {

    private data class Info(
        val name: String,
        val year: Int,
        val tmdbId: Int,
        val fileSize: Long?,
        val fileName: String,
        val fileId: String
    )

    private val moshi by lazy {
        Moshi.Builder()
            .add(KotlinJsonAdapterFactory())
            .build()
    }

    private val client by lazy {
        OkHttpClient.Builder()
            .also {
                it.addInterceptor(TmdbApiKeyInterceptor(AppConfig.get("tmdb.api.key")))
                it.addInterceptor(OmdbApiKeyInterceptor(AppConfig.get("omdb.api.key")))
            }.build()
    }

    private val tmdbApi by lazy<TmdbApi> {
        Retrofit.Builder()
            .baseUrl(TMDB_API_URL)
            .client(client)
            .addCallAdapterFactory(SynchronousCallAdapterFactory())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(TmdbApi::class.java)
    }

    private val omdbApi by lazy<OmdbApi> {
        Retrofit.Builder()
            .baseUrl(OMDB_API_URL)
            .client(client)
            .addCallAdapterFactory(SynchronousCallAdapterFactory())
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
            .create(OmdbApi::class.java)
    }

    private val driveRepository = DriveRepository(
        driveService = { GoogleDrive(applicationName = "ZPlex Agent").service }
    )
    private val tmdbRepository = TmdbRepository(tmdbApi)
    private val omdbRepository by lazy { OmdbRepository(omdbApi, moshi) }

    private val gson by lazy {
        GsonBuilder().create()
    }

    private val redisClient = lazy { RedisConfig.buildClient() }
    private val redis by redisClient
    private val summary = SyncSummary()

    operator fun invoke(): Boolean {
        try {
            SyncLog.phase("Plan Drive file changes")
            if (dryRun) tmdbRepository.getConnection().isReadOnly = true
            val movies = planMovies()
            val shows = planShows()
            val blockedLibraries = listOf("Movies" to movies.requiresConfirmation, "Shows" to shows.requiresConfirmation)
                .filter { it.second }
                .map { it.first }
            if (blockedLibraries.isNotEmpty()) {
                val message = "Large deletion plan for ${blockedLibraries.joinToString()}; verify the Drive folders first."
                if (dryRun || !allowLargeDeletions) SyncLog.warning(message)
                if (!dryRun && !allowLargeDeletions) error("Inspect a dry run before using --allow-large-deletions.")
            }
            if (dryRun) {
                SyncLog.status("Dry run complete. No database or cache writes were made.")
                return true
            }

            SyncLog.phase("Synchronize genres")
            updateGenreList()
            println()
            SyncLog.phase("Index movies")
            indexMovies(movies)
            println()
            SyncLog.phase("Index shows")
            indexShows(shows)
            println()
            if (refreshMetadata) {
                SyncLog.phase("Refresh movie metadata")
                refreshMoviesMetadata()
                println()
                SyncLog.phase("Refresh show metadata")
                refreshShowsMetadata()
                println()
            }
            SyncLog.phase("Publish filter caches and completion time")
            updateFiltersCache()
            val completedAt = System.currentTimeMillis()
            redis.set("zplex:sync:last_completed_at_ms", completedAt.toString())
            SyncLog.status("[SYNC] Filter caches and completion time published.")
        } catch (e: Exception) {
            System.err.println("Sync result: FAILED")
            throw e
        } finally {
            try {
                if (redisClient.isInitialized()) redis.close()
            } finally {
                tmdbRepository.disconnect()
            }
        }
        return summary.printResult()
    }

    private fun updateGenreList() {
        println("Beginning genre synchronization...")
        try {
            val existingGenres = tmdbRepository.getAllGenres()
            val movieGenres = tmdbApi.getMovieGenres().genres
            val showGenres = tmdbApi.getShowGenres().genres

            // Eliminate existing genres
            val newMovieGenres = movieGenres.filter { movieGenre ->
                existingGenres.none { existingGenre -> existingGenre.id == movieGenre.id }
            }

            val newShowGenres = showGenres.filter { showGenre ->
                existingGenres.none { existingGenre -> existingGenre.id == showGenre.id }
            }

            if (newMovieGenres.isEmpty() && newShowGenres.isEmpty()) {
                println("No new genres found.")
                return
            }

            // Prepare 3 lists
            val uniqueMovieGenres = newMovieGenres.filter { movieGenre ->
                showGenres.none { showGenre -> showGenre.id == movieGenre.id }
            }

            val uniqueShowGenres = newShowGenres.filter { showGenre ->
                movieGenres.none { movieGenre -> movieGenre.id == showGenre.id }
            }

            val commonGenres = newMovieGenres.filter { movieGenre ->
                showGenres.any { showGenre -> showGenre.id == movieGenre.id }
            }

            tmdbRepository.batchAddGenres(uniqueMovieGenres, "movie")
            tmdbRepository.batchAddGenres(uniqueShowGenres, "show")
            tmdbRepository.batchAddGenres(commonGenres, "both")
        } catch (e: Exception) {
            println("Error updating genre list: ${e.message}")
            throw e
        }
        println("Genre synchronization ended.")
    }

    private fun planMovies(): FileReconciliation<File> {
        val files = driveRepository.getFiles(AppConfig.get("movies.folder"), foldersOnly = false)
            .filter { it.mimeType.startsWith("video/") }
        return FileReconciliation.plan(files, tmdbRepository.getAllMoviesFiles()) { it }
            .also { it.printSummary("Movies", dryRun) { file -> file } }
    }

    private fun planShows(): FileReconciliation<DrivePathFile> {
        val files = driveRepository.getAllFilesRecursively(AppConfig.get("shows.folder"))
        return FileReconciliation.plan(files, tmdbRepository.getAllEpisodesFiles()) { it.file }
            .also { it.printSummary("Shows", dryRun) { file -> file.file } }
    }

    private fun applyFileChanges(plan: FileReconciliation<*>) {
        tmdbRepository.updateFileDetails(plan.modifiedFiles)
        tmdbRepository.deleteFiles(plan.missingFiles.map { it.id })
    }

    private fun indexMovies(plan: FileReconciliation<File>) {
        try {
            println("Beginning indexing movies...")
            applyFileChanges(plan)
            processMovies(plan.newFiles)
            refreshMoviesView()
        } finally {
            println("Ended indexing movies")
        }
    }

    private fun processMovies(driveFiles: List<File>) {
        summary.begin(Phase.MOVIE_INDEX)
        driveFiles.forEach { file ->
            summary.title(Phase.MOVIE_INDEX, "${file.name} (${file.id})") {
                val info = parseFileName(file) ?: return@title skip("invalid movie filename")
                insertNewMovie(info, file)
            }
        }
    }

    private fun refreshMoviesView() {
        val sql = "SELECT refresh_movie_details_mv()"
        val connection = tmdbRepository.getConnection()
        connection.prepareStatement(sql).use { statement ->
            statement.execute()
            println("Materialized view 'movie_details_mv' refreshed successfully at ${LocalDateTime.now()}")
        }
    }

    private fun insertNewMovie(videoFile: Info, driveFile: File) {
        println("New movie: ${videoFile.name}, inserting into the database.")

        val movie = buildMovie(videoFile.tmdbId, videoFile.fileId)
        val file = DriveFile(
            id = videoFile.fileId,
            name = videoFile.fileName,
            size = requireNotNull(videoFile.fileSize) { "Drive did not return the file size" },
            modifiedTime = driveFile.modifiedTime.value
        )
        tmdbRepository.upsertMovie(movie, file)
    }

    /** Fetches TMDB + OMDB metadata of a movie. */
    private fun buildMovie(tmdbId: Int, fileId: String): Movie {
        val movieResponse = tmdbRepository.fetchMovie(tmdbId)
        check(movieResponse.id == tmdbId) { "TMDB returned a different movie ID: ${movieResponse.id}" }
        val imdbId = movieResponse.external_ids?.get("imdb_id")
            ?: error("IMDb ID not found for ${movieResponse.title}")

        val omdbResponse = omdbRepository.fetchMovieById(imdbId)

        return Movie(
            id = movieResponse.id,
            imdbId = omdbResponse.imdbID,
            imdbRating = omdbResponse.imdbRating?.nullIfNAOrElse { it.replace(",", "").toDouble() },
            imdbVotes = omdbResponse.imdbVotes.replace(",", "").toInt(),
            releaseDate = omdbResponse.Released.nullIfNAOrElse { parseDateToEpoch(it) },
            releaseYear = omdbResponse.Year.toInt(),
            parentalRating = omdbResponse.Rated?.nullIfNA(),
            runtime = omdbResponse.Runtime.nullIfNAOrElse { it.split(" ")[0].toInt() },
            posterPath = movieResponse.poster_path,
            backdropPath = movieResponse.backdrop_path,
            logoImage = movieResponse.getBestLogoImage(),
            trailerLink = movieResponse.getOfficialTrailer(),
            tagLine = movieResponse.tagline,
            plot = omdbResponse.Plot,
            director = movieResponse.getDirectorName(),
            cast = movieResponse.credits.cast?.map { it.toCast(tmdbId = movieResponse.id) } ?: emptyList(),
            crew = movieResponse.credits.crew?.map { it.toCrew(tmdbId = movieResponse.id) } ?: emptyList(),
            genres = movieResponse.genres,
            studios = movieResponse.production_companies?.map { it.toStudio() } ?: emptyList(),
            externalLinks = movieResponse.getExternalLinks(),
            title = omdbResponse.Title,
            collectionId = movieResponse.belongs_to_collection?.id,
            fileId = fileId
        )
    }

    private fun indexShows(plan: FileReconciliation<DrivePathFile>) {
        try {
            println("Beginning indexing shows...")
            applyFileChanges(plan)
            syncModifiedTime()
            processShows(plan.newFiles)
            refreshShowsView()
        } finally {
            println("Ended indexing shows")
        }
    }

    private fun syncModifiedTime() {
        val remoteShowFolders = driveRepository.getFiles(
            folderId = AppConfig.get("shows.folder"),
            foldersOnly = true
        )
        val databaseShows = tmdbRepository.getAllShows()
        val updateTheseShows = mutableListOf<Show>()
        remoteShowFolders.forEach { remoteFolder ->
            val dbShow = databaseShows.firstOrNull { show ->
                parseShowFolderName(remoteFolder.name)?.tmdbId == show.id
            }
            if (dbShow != null && dbShow.modifiedTime != remoteFolder.modifiedTime.value) {
                updateTheseShows.add(dbShow.copy(modifiedTime = remoteFolder.modifiedTime.value))
            }
        }
        println("[DATABASE EXECUTION] ${updateTheseShows.size} shows need to be updated.")
        tmdbRepository.updateShowsModifiedTime(updateTheseShows)
    }

    private fun processShows(showFiles: List<DrivePathFile>) {
        summary.begin(Phase.SHOW_INDEX)
        val candidates = showFiles.filter {
            it.file.mimeType.startsWith("video/") ||
                it.file.name.endsWith(".mkv", ignoreCase = true) ||
                it.file.name.endsWith(".mp4", ignoreCase = true)
        }
        if (candidates.isEmpty()) return
        val remoteShowFolders = driveRepository.getFiles(
            folderId = AppConfig.get("shows.folder"),
            foldersOnly = true
        )

        candidates
            .groupBy { getShowFolderName(it) }
            .toSortedMap()
            .forEach { (folder, files) ->
                summary.title(Phase.SHOW_INDEX, folder) {
                    val showFolder = parseShowFolderName(folder) ?: return@title skip("invalid show folder name")
                    val episodeFiles = files.filter { isValidShowPath(it) }
                    if (episodeFiles.isEmpty()) return@title skip("no videos in a season folder")
                    if (episodeFiles.size != files.size) partial("some videos aren't in a season folder")
                    processShow(showFolder, episodeFiles, remoteShowFolders)
                }
            }
    }

    private fun SyncSummary.Title.processShow(showFolder: ShowInfo, files: List<DrivePathFile>, remoteShowFolders: List<File>) {
        val driveShowFolder = findDriveShowFolder(showFolder, remoteShowFolders) ?: error("Drive show folder not found")
        val tvResponse = tmdbRepository.fetchShow(showFolder.tmdbId)
        check(tvResponse.id == showFolder.tmdbId) { "TMDB returned a different show ID: ${tvResponse.id}" }
        val imdbId = tvResponse.external_ids?.get("imdb_id") ?: error("IMDb ID not found for ${tvResponse.name}")
        val omdbResponse = omdbRepository.fetchTvById(imdbId)
        val show = createShow(tvResponse, omdbResponse, driveShowFolder.modifiedTime.value)
        val (seasons, episodes, driveFiles) = processSeasonsAndEpisodes(tvResponse, omdbResponse, files, showFolder.tmdbId)
        if (episodes.isEmpty()) return fail("no episodes could be matched")
        upsertShowData(show, seasons, episodes, driveFiles)
    }

    private fun refreshShowsView() {
        val sql = "SELECT refresh_show_details_mv()"
        val connection = tmdbRepository.getConnection()
        connection.prepareStatement(sql).use { statement ->
            statement.execute()
            println("Materialized view 'shows_details_mv' refreshed successfully at ${LocalDateTime.now()}")
        }
    }

    private fun isValidShowPath(file: DrivePathFile): Boolean {
        return file.path.split("/").size == 3
    }

    private fun getShowFolderName(file: DrivePathFile): String {
        return file.path.split("/")[0]
    }

    private fun getSeasonFolderName(file: DrivePathFile): String {
        return file.path.split("/")[1]
    }

    private fun getEpisodeInfo(file: DrivePathFile): EpisodeInfo? {
        val episodeFileName = file.path.split("/")[2]
        return parseEpisodeFile(episodeFileName)
    }

    private fun findDriveShowFolder(showFolder: ShowInfo, remoteShowFolders: List<File>): File? {
        return remoteShowFolders.find {
            it.name == "${showFolder.title} (${showFolder.year}) [${showFolder.tmdbId}]"
        }
    }

    private fun SyncSummary.Title.processSeasonsAndEpisodes(
        tvResponse: TvResponse,
        omdbResponse: OmdbTvResponse,
        showFiles: List<DrivePathFile>,
        tmdbId: Int
    ): Triple<Set<Season>, Set<Episode>, Set<DriveFile>> {

        val seasonsToBeInserted = mutableSetOf<Season>()
        val episodesToBeInserted = mutableSetOf<Episode>()
        val filesToBeInserted = mutableSetOf<DriveFile>()

        showFiles
            .groupBy { getSeasonFolderName(it) }
            .toSortedMap()
            .forEach seasonLoop@{ (seasonText, episodeFiles) ->
                val seasonNumber = parseSeasonFolder(seasonText) ?: run {
                    partial("invalid season folder: $seasonText")
                    return@seasonLoop
                }

                val foundSeason = tvResponse.seasons?.firstOrNull { it.season_number == seasonNumber } ?: run {
                    partial("season $seasonNumber not found on TMDB")
                    return@seasonLoop
                }
                val tmdbSeason = try {
                    tmdbRepository.fetchSeason(tmdbId, seasonNumber)
                } catch (e: Exception) {
                    partial("season $seasonNumber: ${titleFailureReason(e)}")
                    return@seasonLoop
                }
                if (tmdbSeason.episodes == null) {
                    partial("no TMDB episodes for $seasonText")
                    return@seasonLoop
                }

                val episodeMap =
                    tmdbSeason.episodes.associateBy { formatSeasonEpisodeLabel(it.season_number, it.episode_number) }

                episodeFiles.forEach episodeLoop@{ file ->
                    val episodeInfo = getEpisodeInfo(file) ?: return@episodeLoop partial("invalid episode filename: ${file.path}")
                    val foundEpisode =
                        episodeMap[formatSeasonEpisodeLabel(episodeInfo.seasonNumber, episodeInfo.episodeNumber)]

                    foundEpisode?.let {
                        val episode = createEpisode(foundEpisode, tmdbSeason.id, file.file.id)
                        episodesToBeInserted.add(episode)
                        filesToBeInserted.add(createDriveFile(file))
                    } ?: partial("episode not found: ${file.path}")
                }

                seasonsToBeInserted.add(createSeason(foundSeason, omdbResponse.Title, tmdbId))
            }

        return Triple(seasonsToBeInserted, episodesToBeInserted, filesToBeInserted)
    }

    private fun createEpisode(
        foundEpisode: SeasonEpisode,
        seasonId: Int,
        fileId: String
    ): Episode {
        return Episode(
            id = foundEpisode.id,
            title = foundEpisode.name,
            episodeNumber = foundEpisode.episode_number,
            seasonNumber = foundEpisode.season_number,
            stillPath = foundEpisode.still_path,
            seasonId = seasonId,
            overview = foundEpisode.overview,
            airdate = foundEpisode.air_date?.nullIfNAOrElse { parseDateToEpoch(it, "yyyy-MM-dd") },
            runtime = foundEpisode.runtime,
            fileId = fileId
        )
    }

    private fun createSeason(
        foundSeason: TvSeason,
        showName: String,
        tmdbId: Int
    ): Season {
        return Season(
            id = foundSeason.id,
            name = foundSeason.name,
            posterPath = foundSeason.poster_path,
            overview = foundSeason.getOverview(showName),
            releaseYear = foundSeason.air_date?.substringBefore("-")?.toIntOrNull() ?: 0,
            releaseDate = foundSeason.air_date?.nullIfNAOrElse { parseDateToEpoch(it, "yyyy-MM-dd") },
            seasonNumber = foundSeason.season_number,
            showId = tmdbId
        )
    }

    private fun createDriveFile(file: DrivePathFile): DriveFile {
        return DriveFile(
            id = file.file.id,
            name = file.file.name,
            size = requireNotNull(file.file.getSize()) { "Drive did not return the file size for ${file.path}" },
            modifiedTime = file.file.modifiedTime.value
        )
    }

    private fun formatSeasonEpisodeLabel(seasonNumber: Int, episodeNumber: Int): String {
        return "S%02dE%02d".format(seasonNumber, episodeNumber)
    }

    private fun upsertShowData(
        show: Show,
        seasons: Set<Season>,
        episodes: Set<Episode>,
        files: Set<DriveFile>
    ) {
        val databaseSeasons = tmdbRepository.getAllSeasonIds()
        val seasonsToInsert = seasons.filter { season -> databaseSeasons.none { it == season.id } }

        println("[DATABASE EXECUTION] Inserting show: ${show.title}")
        println("[DATABASE EXECUTION] ${seasonsToInsert.size} seasons, ${episodes.size} episodes, and ${files.size} files to be inserted.")
        tmdbRepository.upsertShow(show, seasonsToInsert.toList(), episodes.toList(), files.toList())
        println()
    }

    private fun createShow(
        tvResponse: TvResponse,
        omdbResponse: OmdbTvResponse,
        modifiedTime: Long
    ): Show {
        return Show(
            id = tvResponse.id,
            imdbId = omdbResponse.imdbID,
            imdbRating = omdbResponse.imdbRating?.nullIfNAOrElse { it.replace(",", "").toDouble() },
            imdbVotes = omdbResponse.imdbVotes.replace(",", "").toInt(),
            releaseDate = omdbResponse.Released.nullIfNAOrElse { parseDateToEpoch(it) },
            releasedYear = omdbResponse.Year.substringBefore("–").toInt(),
            releaseYearTo = omdbResponse.getLatestYear(),
            catalogStatus = tvResponse.catalogStatus(),
            parentalRating = omdbResponse.Rated?.nullIfNA(),
            posterPath = tvResponse.poster_path,
            backdropPath = tvResponse.backdrop_path,
            logoImage = tvResponse.getBestLogoImage(),
            trailerLink = tvResponse.getOfficialTrailer(),
            plot = omdbResponse.Plot,
            director = tvResponse.getDirectorName(),
            cast = tvResponse.credits.cast?.map { it.toCast(tmdbId = tvResponse.id) }
                ?: emptyList(),
            crew = tvResponse.credits.crew?.map { it.toCrew(tmdbId = tvResponse.id) }
                ?: emptyList(),
            genres = tvResponse.genres,
            studios = tvResponse.production_companies?.map { it.toStudio() } ?: emptyList(),
            externalLinks = tvResponse.getExternalLinks(),
            title = omdbResponse.Title,
            modifiedTime = modifiedTime
        )
    }

    private data class ShowInfo(
        val title: String,
        val year: Int,
        val tmdbId: Int,
    )

    private data class EpisodeInfo(
        val seasonNumber: Int,
        val episodeNumber: Int,
    )

    /**
     * Re-fetches TMDB + OMDB metadata of every indexed movie and overwrites the stored values
     * (ids and the linked Drive file are kept). Runs only with `--refresh-metadata`.
     */
    private fun refreshMoviesMetadata() {
        summary.begin(Phase.MOVIE_REFRESH)
        println("Beginning movie metadata refresh...")
        val movies = tmdbRepository.getAllMovieFileIds()
        println("Number of movies to be refreshed: ${movies.size}")

        movies.forEach { (tmdbId, fileId) ->
            summary.title(Phase.MOVIE_REFRESH, "TMDB $tmdbId") {
                val movie = buildMovie(tmdbId, fileId)
                if (tmdbRepository.refreshMovie(movie)) println("[REFRESH] Movie: ${movie.title} ($tmdbId)")
                else fail("database transaction rolled back")
            }
        }

        refreshMoviesView()
    }

    /**
     * Re-fetches TMDB + OMDB metadata of every indexed show, and TMDB metadata of its indexed seasons
     * and episodes, then overwrites the stored values (ids, numbering and Drive links are kept).
     * Runs only with `--refresh-metadata`.
     */
    private fun refreshShowsMetadata() {
        summary.begin(Phase.SHOW_REFRESH)
        println("Beginning show metadata refresh...")
        val shows = tmdbRepository.getAllShowModifiedTimes()
        val seasonsByShow = tmdbRepository.getAllSeasonRefs().groupBy { it.showId }
        val episodesBySeason = tmdbRepository.getAllEpisodeRefs().groupBy { it.seasonId }
        println("Number of shows to be refreshed: ${shows.size}")

        shows.forEach { (tmdbId, modifiedTime) ->
            summary.title(Phase.SHOW_REFRESH, "TMDB $tmdbId") {
                val dbSeasons = seasonsByShow[tmdbId].orEmpty()
                refreshShowMetadata(tmdbId, modifiedTime, dbSeasons, episodesBySeason)
            }
        }

        refreshShowsView()
    }

    private fun SyncSummary.Title.refreshShowMetadata(
        tmdbId: Int,
        modifiedTime: Long,
        dbSeasons: List<SeasonRef>,
        episodesBySeason: Map<Int, List<EpisodeRef>>
    ) {
        val tvResponse = tmdbRepository.fetchShow(tmdbId)
        check(tvResponse.id == tmdbId) { "TMDB returned a different show ID: ${tvResponse.id}" }

        // Seasons and episodes are TMDB-only, so they are still refreshed when the show row can't be
        val show = try {
            val imdbId = tvResponse.external_ids?.get("imdb_id") ?: error("IMDB ID not found")
            val omdbResponse = omdbRepository.fetchTvById(imdbId)
            createShow(tvResponse, omdbResponse, modifiedTime)
        } catch (e: Exception) {
            partial("show details not refreshed: ${titleFailureReason(e)}")
            null
        }
        val showName = show?.title ?: tvResponse.name.orEmpty()

        val seasons = mutableListOf<Season>()
        val episodes = mutableListOf<Episode>()
        dbSeasons.forEach seasonLoop@{ dbSeason ->
            val tmdbSeason = tvResponse.seasons?.firstOrNull { it.id == dbSeason.id } ?: run {
                partial("season ${dbSeason.seasonNumber} not found on TMDB")
                return@seasonLoop
            }
            seasons.add(createSeason(tmdbSeason, showName, tmdbId))

            val dbEpisodes = episodesBySeason[dbSeason.id].orEmpty()
            if (dbEpisodes.isEmpty()) return@seasonLoop

            val seasonResponse = try {
                tmdbRepository.fetchSeason(tmdbId, dbSeason.seasonNumber)
            } catch (e: Exception) {
                partial("season ${dbSeason.seasonNumber}: ${titleFailureReason(e)}")
                return@seasonLoop
            }
            val tmdbEpisodes = seasonResponse.episodes?.associateBy { it.id } ?: run {
                partial("no TMDB episodes for season ${dbSeason.seasonNumber}")
                return@seasonLoop
            }
            dbEpisodes.forEach { dbEpisode ->
                val tmdbEpisode = tmdbEpisodes[dbEpisode.id]
                if (tmdbEpisode != null) {
                    episodes.add(createEpisode(tmdbEpisode, dbSeason.id, dbEpisode.fileId))
                } else {
                    partial("episode ${dbEpisode.id} not found on TMDB")
                }
            }
        }

        if (!tmdbRepository.refreshShow(tmdbId, tvResponse.catalogStatus(), show, seasons, episodes)) {
            return fail("database transaction rolled back")
        }
        println("[REFRESH] Show: $showName ($tmdbId) - ${seasons.size} seasons, ${episodes.size} episodes")
    }

    private fun updateFiltersCache() {
        updateShowGenresCache()
        updateShowStudiosCache()
        updateShowParentalRatingsCache()
        updateShowYearsCache()
        updateMovieGenresCache()
        updateMovieStudiosCache()
        updateMovieParentalRatingsCache()
        updateMovieYearsCache()
    }

    private fun updateShowGenresCache() {
        val commonShowGenres = tmdbRepository.getCommonShowGenres()
        val key = "commonShowGenres"
        redis.jsonSet(key, gson.toJson(commonShowGenres.map { mapOf("id" to it.id, "name" to it.name) }))
        println("[REDIS] Updated Show Genres: ${commonShowGenres.size} items")
    }

    private fun updateShowStudiosCache() {
        val commonShowStudios = tmdbRepository.getCommonShowStudios()
        val key = "commonShowStudios"
        redis.jsonSet(key, gson.toJson(commonShowStudios.map { mapOf("id" to it.first, "name" to it.second) }))
        println("[REDIS] Updated Show Studios: ${commonShowStudios.size} items")
    }

    private fun updateShowParentalRatingsCache() {
        val ratings = tmdbRepository.getCommonShowParentalRatings()
        val (added, removed) = updateListCache("commonShowParentalRatings", ratings)
        println("[REDIS] Updated Show Parental Ratings: ${ratings.size} items, Added: $added, Removed: $removed")
    }

    private fun updateShowYearsCache() {
        val years = tmdbRepository.getCommonShowYears()
        val (added, removed) = updateListCache("commonShowYears", years)
        println("[REDIS] Updated Show Years: ${years.size} items, Added: $added, Removed: $removed")
    }

    private fun updateMovieGenresCache() {
        val commonMovieGenres = tmdbRepository.getCommonMovieGenres()
        val key = "commonMovieGenres"
        redis.jsonSet(key, gson.toJson(commonMovieGenres.map { mapOf("id" to it.id, "name" to it.name) }))
        println("[REDIS] Updated Movie Genres: ${commonMovieGenres.size} items")
    }

    private fun updateMovieStudiosCache() {
        val commonMovieStudios = tmdbRepository.getCommonMovieStudios()
        val key = "commonMovieStudios"
        redis.jsonSet(key, gson.toJson(commonMovieStudios.map { mapOf("id" to it.first, "name" to it.second) }))
        println("[REDIS] Updated Movie Studios: ${commonMovieStudios.size} items")
    }

    private fun updateMovieParentalRatingsCache() {
        val ratings = tmdbRepository.getCommonMovieParentalRatings()
        val (added, removed) = updateListCache("commonMovieParentalRatings", ratings)
        println("[REDIS] Updated Movie Parental Ratings: ${ratings.size} items, Added: $added, Removed: $removed")
    }

    private fun updateMovieYearsCache() {
        val years = tmdbRepository.getCommonMovieYears()
        val (added, removed) = updateListCache("commonMovieYears", years)
        println("[REDIS] Updated Movie Years: ${years.size} items, Added: $added, Removed: $removed")
    }

    private fun updateListCache(key: String, list: List<Any>): Pair<Int, Int> {
        val existing = redis.lrange(key, 0, -1).toSet()

        val toAdd = list.map { it.toString() }.filterNot { existing.contains(it) }
        val toRemove = existing.filterNot { list.map { item -> item.toString() }.contains(it) }

        toRemove.forEach { redis.lrem(key, 0, it) }

        if (toAdd.isNotEmpty()) {
            redis.lpush(key, *toAdd.toTypedArray())
        }
        return Pair(toAdd.size, toRemove.size)
    }

    private fun parseShowFolderName(folderName: String): ShowInfo? {
        val regex = """^(.+) \((\d{4})\) \[(\d+)]$"""
            .toRegex()
        return try {
            val matchResult = regex.matchEntire(folderName)
            if (matchResult != null) {
                val (name, year, tmdbId) = matchResult.destructured
                ShowInfo(name, year.toInt(), tmdbId.toInt())
            } else null
        } catch (e: Exception) {
            println("parseShowFolderName Error parsing file name: $folderName")
            e.printStackTrace()
            null
        }
    }

    private fun parseSeasonFolder(seasonFolderName: String): Int? {
        return try {
            val pattern = "^Season (\\d+)$".toRegex()
            val matchResult = pattern.matchEntire(seasonFolderName)
            matchResult?.groups?.get(1)?.value?.toInt()
        } catch (e: Exception) {
            println("parseSeasonFolder Error parsing file name: $seasonFolderName")
            e.printStackTrace()
            null
        }
    }

    private fun parseEpisodeFile(fileName: String): EpisodeInfo? {
        try {
            val regex = Regex("""S(\d{2})E(\d+)""", RegexOption.IGNORE_CASE)
            val matchResult = regex.find(fileName)
            return matchResult?.let {
                val (season, episode) = it.destructured
                EpisodeInfo(season.toInt(), episode.toInt())
            }
        } catch (e: IndexOutOfBoundsException) {
            println("parseEpisodeFile No match found for $fileName")
            e.printStackTrace()
        }
        return null
    }

    private fun parseFileName(
        driveFile: File,
        extension: Boolean = true
    ): Info? {
        val regex = """^(.+) \((\d{4})\) \[(\d+)]${if (extension) "(\\.mkv|\\.mp4)?" else ""}$"""
            .toRegex()

        return try {
            val matchResult = regex.matchEntire(driveFile.name)
            if (matchResult != null) {
                val (name, year, tmdbId) = matchResult.destructured
                Info(name, year.toInt(), tmdbId.toInt(), driveFile.getSize(), driveFile.name, driveFile.id)
            } else null
        } catch (e: Exception) {
            println("Error parsing file name: ${driveFile.name}")
            e.printStackTrace()
            null
        }
    }

    private fun parseDateToEpoch(dateStr: String, pattern: String = "dd MMM yyyy"): Long? {
        val dateFormat = SimpleDateFormat(pattern, Locale.ENGLISH)
        return try {
            val date: Date? = dateFormat.parse(dateStr)
            date?.time
        } catch (e: Exception) {
            null
        }
    }
}