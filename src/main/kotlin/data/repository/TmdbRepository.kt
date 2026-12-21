package zechs.zplex.sync.data.repository

import com.google.api.services.drive.model.File
import zechs.zplex.sync.data.local.Database
import zechs.zplex.sync.data.local.FileDao
import zechs.zplex.sync.data.local.MovieDao
import zechs.zplex.sync.data.local.ShowDao
import zechs.zplex.sync.data.model.Cast
import zechs.zplex.sync.data.model.Crew
import zechs.zplex.sync.data.model.DriveFile
import zechs.zplex.sync.data.model.Episode
import zechs.zplex.sync.data.model.EpisodeRef
import zechs.zplex.sync.data.model.ExternalLink
import zechs.zplex.sync.data.model.Genre
import zechs.zplex.sync.data.model.Movie
import zechs.zplex.sync.data.model.Season
import zechs.zplex.sync.data.model.SeasonRef
import zechs.zplex.sync.data.model.Show
import zechs.zplex.sync.data.model.tmdb.MovieResponse
import zechs.zplex.sync.data.model.tmdb.SeasonResponse
import zechs.zplex.sync.data.model.tmdb.Studio
import zechs.zplex.sync.data.model.tmdb.TvResponse
import zechs.zplex.sync.data.remote.TmdbApi
import zechs.zplex.sync.utils.DatabaseConnector
import java.sql.Array
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException

class TmdbRepository(
    private val tmdbApi: TmdbApi
) : MovieDao, ShowDao, FileDao, Database {

    private val database by lazy {
        DatabaseConnector()
    }

    init {
        connect()
        displayStatistics()
    }

    fun getAllGenres(): List<Genre> {
        val genres = mutableListOf<Genre>()
        val query = "SELECT * FROM genres ORDER BY id"
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            genres.add(parseResultSetForGenre(it))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read genres", e)
        }
        return genres
    }

    fun batchAddGenres(genres: List<Genre>, type: String) {
        val connection = getConnection()
        var insertGenreStmt: PreparedStatement? = null
        try {
            println("Transaction started.")
            connection.autoCommit = false // Start transaction
            println("Inserting ${genres.size} genres for $type into the database.")

            val insertGenreSQL = """
            INSERT INTO genres (id, name, type) 
            VALUES (?, ?, ?)
            ON CONFLICT DO NOTHING 
            """.trimIndent()
            insertGenreStmt = connection.prepareStatement(insertGenreSQL)
            genres.forEach { genre ->
                insertGenreStmt.apply {
                    setInt(1, genre.id)
                    setString(2, genre.name)
                    setString(3, type)
                    addBatch()
                    clearParameters()
                }
            }
            insertGenreStmt.executeBatch()
            connection.commit()
            println("Transaction committed successfully")
        } catch (e: SQLException) {
            rollback(connection, e)
            throw e
        } finally {
            try {
                insertGenreStmt?.close()
            } catch (ex: SQLException) {
                ex.printStackTrace()
            } finally {
                if (!connection.isClosed) connection.autoCommit = true
            }
        }
    }

    /**
     * Retrieves the row count of a specified table in the database.
     *
     * @param connection The database connection.
     * @param tableName The name of the table to get the row count from.
     * @return The row count of the specified table.
     */
    private fun getTableRowCount(connection: Connection, tableName: String): Int {
        var rowCount = 0
        val query = "SELECT COUNT(*) AS row_count FROM $tableName"
        try {
            connection.createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    if (resultSet.next()) {
                        rowCount = resultSet.getInt("row_count")
                    }
                }
            }
        } catch (e: SQLException) {
            println("Error occurred while retrieving row count of table \"$tableName\" : ${e.message}")
        }
        return rowCount
    }

    private fun displayStatistics() {
        val connection = getConnection()
        println("Movies: ${getTableRowCount(connection, "movies")}")
        println("Shows: ${getTableRowCount(connection, "shows")}")
    }

    override fun upsertMovie(movie: Movie, file: DriveFile) {
        val connection = getConnection()

        var insertMovieStmt: PreparedStatement? = null
        var insertFileStmt: PreparedStatement? = null
        var insertStudioStmt: PreparedStatement? = null
        var insertCastStmt: PreparedStatement? = null
        var insertCrewStmt: PreparedStatement? = null
        var insertExternalLinkStmt: PreparedStatement? = null

        try {
            println("Transaction started.")
            connection.autoCommit = false // Start transaction
            println("Inserting ${movie.title} with file id ${file.id} into the database.")

            // ======= INSERT files =======
            val insertFileSQL = """
            INSERT INTO files (id, name, size, modified_time)
            VALUES (?, ?, ?, ?)
            """.trimIndent()
            insertFileStmt = connection.prepareStatement(insertFileSQL).apply {
                setString(1, file.id)
                setString(2, file.name)
                setLong(3, file.size)
                setLong(4, file.modifiedTime)
            }
            insertFileStmt.executeUpdate()

            // ======= INSERT studios =======
            val insertStudioSQL = """
            INSERT INTO studios (id, logo_path, name, origin_country) 
            VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING 
            """.trimIndent()
            insertStudioStmt = connection.prepareStatement(insertStudioSQL)
            movie.studios.forEach { studio ->
                insertStudioStmt.apply {
                    setInt(1, studio.id)
                    setObject(2, studio.logo)
                    setString(3, studio.name)
                    setString(4, studio.country)
                    addBatch()
                    clearParameters()
                }
            }
            insertStudioStmt.executeBatch()

            // ======= INSERT movies =======
            val insertMovieSQL = """
            INSERT INTO movies (
                id, title, collection_id, file_id, imdb_id, imdb_rating, imdb_votes, release_date, release_year,
                parental_rating, runtime, poster_path, backdrop_path, logo_image, trailer_link, tagline, plot,
                director, genres, studios
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            insertMovieStmt = connection.prepareStatement(insertMovieSQL).apply {
                setInt(1, movie.id)
                setString(2, movie.title)
                setObject(3, movie.collectionId)
                setString(4, movie.fileId)
                setString(5, movie.imdbId)
                setObject(6, movie.imdbRating)
                setObject(7, movie.imdbVotes)
                setObject(8, movie.releaseDate)
                setObject(9, movie.releaseYear)
                setObject(10, movie.parentalRating)
                setObject(11, movie.runtime)
                setObject(12, movie.posterPath)
                setObject(13, movie.backdropPath)
                setObject(14, movie.logoImage)
                setObject(15, movie.trailerLink)
                setObject(16, movie.tagLine)
                setObject(17, movie.plot)
                setObject(18, movie.director)
                setObject(19, createIntegerArray(movie.genres.map { genre -> genre.id }))
                setArray(20, createIntegerArray(movie.studios.map { studio -> studio.id }))
            }
            insertMovieStmt.executeUpdate()

            // ======= INSERT casts =======
            val insertCastSQL = """
            INSERT INTO movie_casts (id, image, name, role, gender)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent()
            insertCastStmt = connection.prepareStatement(insertCastSQL)
            movie.cast.forEach { cast ->
                insertCastStmt.apply {
                    setInt(1, cast.id)
                    setObject(2, cast.image)
                    setString(3, cast.name)
                    setObject(4, cast.role)
                    setString(5, cast.gender.name)
                    addBatch()
                    clearParameters()
                }
            }
            insertCastStmt.executeBatch()

            // ======= INSERT crews =======
            val insertCrewSQL = """
            INSERT INTO movie_crews (id, image, name, job)
            VALUES (?, ?, ?, ?)
            """.trimIndent()
            insertCrewStmt = connection.prepareStatement(insertCrewSQL)
            movie.crew.forEach { crew ->
                insertCrewStmt.apply {
                    setInt(1, crew.id)
                    setObject(2, crew.image)
                    setString(3, crew.name)
                    setObject(4, crew.job)
                    addBatch()
                    clearParameters()
                }
            }
            insertCrewStmt.executeBatch()

            // ======= INSERT external links =======
            val insertExternalLinkSQL = """
            INSERT INTO movie_external_links (id, name, url)
            VALUES (?, ?, ?)
            """.trimIndent()
            insertExternalLinkStmt = connection.prepareStatement(insertExternalLinkSQL)
            movie.externalLinks.forEach { link ->
                insertExternalLinkStmt.apply {
                    setInt(1, link.id)
                    setString(2, link.name)
                    setString(3, link.url)
                    addBatch()
                    clearParameters()
                }
            }
            insertExternalLinkStmt.executeBatch()
            connection.commit()

            println("Transaction committed successfully")
        } catch (e: Exception) {
            rollback(connection, e)
            throw e
        } finally {
            try {
                insertMovieStmt?.close()
                insertFileStmt?.close()
                insertStudioStmt?.close()
                insertCastStmt?.close()
                insertCrewStmt?.close()
                insertExternalLinkStmt?.close()
            } catch (ex: SQLException) {
                ex.printStackTrace()
            } finally {
                if (!connection.isClosed) connection.autoCommit = true
            }
        }
    }

    override fun getCommonMovieGenres(): List<Genre> {
        return getCommonGenres(MediaType.MOVIE)
    }

    override fun getCommonMovieStudios(): List<Pair<Int, String>> {
        return getCommonStudios(MediaType.MOVIE)
    }

    override fun getCommonMovieParentalRatings(): List<String> {
        return getCommonParentalRatings(MediaType.MOVIE)
    }

    override fun getCommonMovieYears(): List<Int> {
        return getCommonYears(MediaType.MOVIE)
    }

    private fun createIntegerArray(list: List<Int>): Array {
        return getConnection().createArrayOf("INTEGER", list.toTypedArray())
    }

    override fun updateFileDetails(files: List<File>) {
        val query = """
            UPDATE files
            SET modified_time = ?, size = COALESCE(?, size)
            WHERE id = ?
        """.trimIndent()
        val connection = getConnection()
        val updateStatement = connection.prepareStatement(query)
        try {
            connection.autoCommit = false
            for (file in files) {
                updateStatement.setLong(1, file.modifiedTime.value)
                if (file.getSize() == null) {
                    updateStatement.setNull(2, java.sql.Types.BIGINT)
                } else {
                    updateStatement.setLong(2, file.getSize())
                }
                updateStatement.setString(3, file.id)
                updateStatement.addBatch()
            }
            updateStatement.executeBatch()
            connection.commit()
            println("Updated ${files.size} files")
        } catch (e: SQLException) {
            rollback(connection, e)
            throw SQLException("Unable to update file timestamps and sizes", e)
        } finally {
            try {
                updateStatement?.close()
            } catch (ex: SQLException) {
                ex.printStackTrace()
            }
            if (!connection.isClosed) connection.autoCommit = true
        }
    }

    override fun upsertShow(show: Show, seasons: List<Season>, episodes: List<Episode>, files: List<DriveFile>) {
        val connection: Connection = getConnection()

        var insertShowStmt: PreparedStatement? = null
        var insertFileStmt: PreparedStatement? = null
        var insertStudioStmt: PreparedStatement? = null
        var insertCastStmt: PreparedStatement? = null
        var insertCrewStmt: PreparedStatement? = null
        var insertExternalLinkStmt: PreparedStatement? = null
        var insertSeasonStmt: PreparedStatement? = null
        var insertEpisodeStmt: PreparedStatement? = null

        try {
            println("Transaction started.")
            connection.autoCommit = false // Start a transaction

            println("Inserting ${show.title} with ${seasons.size} seasons and ${episodes.size} episodes into the database.")

            // ======= INSERT files =======
            val insertFileSQL = """
            INSERT INTO files (id, name, size, modified_time)
            VALUES (?, ?, ?, ?)
            """.trimIndent()
            insertFileStmt = connection.prepareStatement(insertFileSQL)

            files.forEach { file ->
                insertFileStmt.apply {
                    setString(1, file.id)
                    setString(2, file.name)
                    setLong(3, file.size)
                    setLong(4, file.modifiedTime)
                    addBatch()
                    clearParameters()
                }
            }
            insertFileStmt.executeBatch()

            // ======= INSERT studios =======
            val insertStudioSQL = """
            INSERT INTO studios (id, logo_path, name, origin_country) 
            VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING 
            """.trimIndent()
            insertStudioStmt = connection.prepareStatement(insertStudioSQL)
            show.studios.forEach { studio ->
                insertStudioStmt.apply {
                    setInt(1, studio.id)
                    setObject(2, studio.logo)
                    setString(3, studio.name)
                    setString(4, studio.country)
                    addBatch()
                    clearParameters()
                }
            }
            insertStudioStmt.executeBatch()

            // ======= INSERT shows =======
            val insertShowSQL = """
            INSERT INTO shows (
                id, title, imdb_id, imdb_rating, imdb_votes, release_date, release_year, release_year_to,
                parental_rating, poster_path, backdrop_path, logo_image, trailer_link, plot,
                director, genres, studios, modified_time, catalog_status
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET catalog_status = EXCLUDED.catalog_status
            """.trimIndent()
            insertShowStmt = connection.prepareStatement(insertShowSQL).apply {
                setInt(1, show.id)
                setString(2, show.title)
                setString(3, show.imdbId)
                setObject(4, show.imdbRating)
                setObject(5, show.imdbVotes)
                setObject(6, show.releaseDate)
                setInt(7, show.releasedYear)
                setObject(8, show.releaseYearTo)
                setObject(9, show.parentalRating)
                setObject(10, show.posterPath)
                setObject(11, show.backdropPath)
                setObject(12, show.logoImage)
                setObject(13, show.trailerLink)
                setObject(14, show.plot)
                setObject(15, show.director)
                setObject(16, createIntegerArray(show.genres.map { genre -> genre.id }))
                setArray(17, createIntegerArray(show.studios.map { studio -> studio.id }))
                setLong(18, show.modifiedTime)
                setString(19, show.catalogStatus)
            }
            insertShowStmt.executeUpdate()

            // ======= INSERT seasons =======
            val insertSeasonSQL = """
                INSERT INTO seasons (
                id, name, season_number, release_date, release_year, poster_path, show_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (id) DO NOTHING
            """.trimIndent()
            insertSeasonStmt = connection.prepareStatement(insertSeasonSQL)
            seasons.forEach { season ->
                insertSeasonStmt.apply {
                    setInt(1, season.id)
                    setString(2, season.name)
                    setInt(3, season.seasonNumber)
                    setObject(4, season.releaseDate)
                    setObject(5, season.releaseYear)
                    setString(6, season.posterPath)
                    setInt(7, season.showId)
                    addBatch()
                    clearParameters()
                }
            }
            insertSeasonStmt.executeBatch()

            // ======= INSERT episodes =======
            val insertEpisodeSQL = """
                INSERT INTO episodes (
                id, title, episode_number, season_number, overview, runtime, airdate, still_path, season_id, file_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()
            insertEpisodeStmt = connection.prepareStatement(insertEpisodeSQL)
            episodes.forEach { episode ->
                insertEpisodeStmt.apply {
                    setInt(1, episode.id)
                    setString(2, episode.title)
                    setInt(3, episode.episodeNumber)
                    setInt(4, episode.seasonNumber)
                    setObject(5, episode.overview)
                    setObject(6, episode.runtime)
                    setObject(7, episode.airdate)
                    setString(8, episode.stillPath)
                    setInt(9, episode.seasonId)
                    setString(10, episode.fileId)
                    addBatch()
                    clearParameters()
                }
            }
            insertEpisodeStmt.executeBatch()

            // ======= INSERT casts =======
            if (getRowCountForShow(show.id, "show_casts") != show.cast.size) {
                val deleteCastSQL = "DELETE FROM show_casts WHERE id = ?"
                val deleteCastStmt = connection.prepareStatement(deleteCastSQL)
                deleteCastStmt.setInt(1, show.id)
                deleteCastStmt.executeUpdate()

                val insertCastSQL = """
                INSERT INTO show_casts (id, image, name, role, gender)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent()
                insertCastStmt = connection.prepareStatement(insertCastSQL)
                show.cast.forEach { cast ->
                    insertCastStmt.apply {
                        setInt(1, cast.id)
                        setObject(2, cast.image)
                        setString(3, cast.name)
                        setObject(4, cast.role)
                        setString(5, cast.gender.name)
                        addBatch()
                        clearParameters()
                    }
                }
                insertCastStmt.executeBatch()
            }

            // ======= INSERT crews =======
            if (getRowCountForShow(show.id, "show_crews") != show.cast.size) {
                val deleteCastSQL = "DELETE FROM show_crews WHERE id = ?"
                val deleteCastStmt = connection.prepareStatement(deleteCastSQL)
                deleteCastStmt.setInt(1, show.id)
                deleteCastStmt.executeUpdate()

                val insertCrewSQL = """
                INSERT INTO show_crews (id, image, name, job)
                VALUES (?, ?, ?, ?)
                """.trimIndent()
                insertCrewStmt = connection.prepareStatement(insertCrewSQL)
                show.crew.forEach { crew ->
                    insertCrewStmt.apply {
                        setInt(1, crew.id)
                        setObject(2, crew.image)
                        setString(3, crew.name)
                        setObject(4, crew.job)
                        addBatch()
                        clearParameters()
                    }
                }
                insertCrewStmt.executeBatch()
            }

            // ======= INSERT external links =======
            if (getRowCountForShow(show.id, "show_external_links") != show.cast.size) {
                val deleteCastSQL = "DELETE FROM show_external_links WHERE id = ?"
                val deleteCastStmt = connection.prepareStatement(deleteCastSQL)
                deleteCastStmt.setInt(1, show.id)
                deleteCastStmt.executeUpdate()
                val insertExternalLinkSQL = """
                INSERT INTO show_external_links (id, name, url)
                VALUES (?, ?, ?)
                """.trimIndent()
                insertExternalLinkStmt = connection.prepareStatement(insertExternalLinkSQL)
                show.externalLinks.forEach { link ->
                    insertExternalLinkStmt.apply {
                        setInt(1, link.id)
                        setString(2, link.name)
                        setString(3, link.url)
                        addBatch()
                        clearParameters()
                    }
                }
                insertExternalLinkStmt.executeBatch()
            }

            connection.commit()
            println("Transaction committed successfully")
        } catch (e: Exception) {
            rollback(connection, e)
            throw e
        } finally {
            try {
                insertShowStmt?.close()
                insertSeasonStmt?.close()
                insertEpisodeStmt?.close()
                insertFileStmt?.close()
                insertStudioStmt?.close()
                insertCastStmt?.close()
                insertCrewStmt?.close()
                insertExternalLinkStmt?.close()
            } catch (ex: SQLException) {
                ex.printStackTrace()
            } finally {
                if (!connection.isClosed) connection.autoCommit = true
            }
        }
    }

    override fun getAllShows(): List<Show> {
        val shows = mutableListOf<Show>()
        val query = "SELECT * FROM shows ORDER BY id"
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            // shows.add(parseResultSetForShow(it))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read shows", e)
        }
        return shows
    }


    override fun updateShowsModifiedTime(shows: List<Show>) {
        val queryUpdateShow = """
            UPDATE shows
            SET modified_time = ?
            WHERE id = ?
        """.trimIndent()
        val connection = getConnection()
        val updateStatement = connection.prepareStatement(queryUpdateShow)
        try {
            connection.autoCommit = false
            for (show in shows) {
                updateStatement.setLong(1, show.modifiedTime)
                updateStatement.setInt(2, show.id)
                updateStatement.addBatch()
            }
            updateStatement.executeBatch()
            connection.commit()
            println("Updated ${shows.size} shows")
        } catch (e: SQLException) {
            rollback(connection, e)
            throw SQLException("Unable to update show timestamps", e)
        } finally {
            try {
                updateStatement?.close()
            } catch (ex: SQLException) {
                ex.printStackTrace()
            }
            if (!connection.isClosed) connection.autoCommit = true
        }
    }

    override fun getCommonShowGenres(): List<Genre> {
        return getCommonGenres(MediaType.SHOW)
    }

    override fun getCommonShowStudios(): List<Pair<Int, String>> {
        return getCommonStudios(MediaType.SHOW)
    }

    override fun getCommonShowParentalRatings(): List<String> {
        return getCommonParentalRatings(MediaType.SHOW)
    }

    override fun getCommonShowYears(): List<Int> {
        return getCommonYears(MediaType.SHOW)
    }

    private fun getCommonGenres(type: MediaType): List<Genre> {
        val genres = mutableListOf<Genre>()
        val primaryTable = when (type) {
            MediaType.MOVIE -> "movies"
            MediaType.SHOW -> "shows"
        }
        val query = """
        SELECT DISTINCT g.id, g.name
        FROM genres g
        JOIN (
            SELECT DISTINCT UNNEST(genres) AS genre_id
            FROM $primaryTable
        ) AS unique_genre_ids ON g.id = unique_genre_ids.genre_id
        WHERE g.type IN ('both', '${if (type == MediaType.MOVIE) "movie" else "show"}')
        ORDER BY g.name;
        """.trimIndent()

        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            genres.add(
                                Genre(
                                    id = resultSet.getInt("id"),
                                    name = resultSet.getString("name")
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read common $type genres", e)
        }
        return genres.toList()
    }

    private fun getCommonStudios(type: MediaType): List<Pair<Int, String>> {
        val studios = mutableListOf<Pair<Int, String>>()
        val primaryTable = when (type) {
            MediaType.MOVIE -> "movies"
            MediaType.SHOW -> "shows"
        }
        val query = """SELECT DISTINCT s.id, s.name
        FROM studios s
             JOIN (SELECT DISTINCT studios[1] AS studio_id FROM $primaryTable)
             AS unique_studio_ids ON s.id = unique_studio_ids.studio_id
        ORDER BY s.name;
        """.trimIndent()
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            studios.add(
                                Pair(
                                    resultSet.getInt("id"),
                                    resultSet.getString("name")
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read common $type studios", e)
        }
        return studios.toList()
    }

    private enum class MediaType {
        MOVIE, SHOW
    }

    private fun getCommonParentalRatings(type: MediaType): List<String> {
        val ratings = mutableListOf<String>()
        val primaryTable = when (type) {
            MediaType.MOVIE -> "movies"
            MediaType.SHOW -> "shows"
        }
        val query = """SELECT DISTINCT parental_rating FROM $primaryTable 
        WHERE parental_rating IS NOT NULL 
        ORDER BY parental_rating
        """.trimIndent()
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            ratings.add(resultSet.getString("parental_rating"))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read common $type parental ratings", e)
        }
        return ratings.toList()
    }

    private fun getCommonYears(type: MediaType): List<Int> {
        val years = mutableListOf<Int>()
        val primaryTable = when (type) {
            MediaType.MOVIE -> "movies"
            MediaType.SHOW -> "shows"
        }
        val query = "SELECT DISTINCT release_year FROM $primaryTable ORDER BY release_year"
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            years.add(resultSet.getInt("release_year"))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read common $type years", e)
        }
        return years.toList()
    }

    override fun getAllSeasonIds(): List<Int> {
        val seasonIds = mutableListOf<Int>()
        val query = "SELECT id FROM seasons ORDER BY id"
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            seasonIds.add(resultSet.getInt("id"))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read season IDs", e.sqlState, e)
        }
        return seasonIds
    }

    private fun getFiles(query: String): List<DriveFile> {
        val files = mutableListOf<DriveFile>()
        try {
            getConnection().prepareStatement(query).use { statement ->
                statement.executeQuery().use { resultSet ->
                    resultSet?.let {
                        while (resultSet.next()) {
                            files.add(parseResultSetForDriveFile(it))
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read the catalog files for reconciliation", e)
        }
        return files
    }

    override fun getAllFiles(): List<DriveFile> {
        return getFiles("SELECT * FROM files ORDER BY id")
    }

    override fun getAllMoviesFiles(): List<DriveFile> {
        return getFiles("SELECT f.id, f.name, f.size, f.modified_time FROM files f INNER JOIN movies m ON f.id = m.file_id ORDER BY f.id")
    }

    override fun getAllEpisodesFiles(): List<DriveFile> {
        return getFiles("SELECT f.id, f.name, f.size, f.modified_time FROM files f INNER JOIN episodes e ON f.id = e.file_id ORDER BY f.id")
    }

    override fun getFileById(id: String): DriveFile? {
        val query = "SELECT * FROM files WHERE id = ? LIMIT 1"
        try {
            getConnection().prepareStatement(query).use { statement ->
                statement.setString(1, id)
                statement.executeQuery().use { resultSet ->
                    if (resultSet.next()) {
                        resultSet?.let { return parseResultSetForDriveFile(resultSet) }
                    }
                }
            }
        } catch (e: SQLException) {
            println("Error occurred while retrieving episode by id: ${e.message}")
        }
        return null
    }

    override fun deleteFileById(id: String) {
        val query = "DELETE FROM files WHERE id = ?"
        try {
            getConnection().prepareStatement(query).use { statement ->
                statement.setString(1, id)
                statement.executeUpdate()
            }
            println("File deleted: $id")
        } catch (e: SQLException) {
            println("Error occurred while deleting file: ${e.message}")
        }
    }

    private fun parseResultSetForDriveFile(resultSet: ResultSet): DriveFile {
        return DriveFile(
            resultSet.getString("id"),
            resultSet.getString("name"),
            resultSet.getLong("size"),
            resultSet.getLong("modified_time")
        )
    }

    private fun parseResultSetForGenre(resultSet: ResultSet): Genre {
        return Genre(
            resultSet.getInt("id"),
            resultSet.getString("name")
        )
    }

    override fun getAllMovieFileIds(): Map<Int, String> {
        return queryList("SELECT id, file_id FROM movies ORDER BY id", "movie ids") {
            it.getInt("id") to it.getString("file_id")
        }.toMap()
    }

    override fun getAllShowModifiedTimes(): Map<Int, Long> {
        return queryList("SELECT id, modified_time FROM shows ORDER BY id", "show ids") {
            it.getInt("id") to it.getLong("modified_time")
        }.toMap()
    }

    override fun getAllSeasonRefs(): List<SeasonRef> {
        val query = "SELECT id, show_id, season_number FROM seasons WHERE show_id IS NOT NULL ORDER BY show_id, season_number"
        return queryList(query, "seasons") {
            SeasonRef(it.getInt("id"), it.getInt("show_id"), it.getInt("season_number"))
        }
    }

    override fun getAllEpisodeRefs(): List<EpisodeRef> {
        val query = """
            SELECT id, season_id, file_id FROM episodes
            WHERE season_id IS NOT NULL AND file_id IS NOT NULL
            ORDER BY season_id, episode_number
        """.trimIndent()
        return queryList(query, "episodes") {
            EpisodeRef(it.getInt("id"), it.getInt("season_id"), it.getString("file_id"))
        }
    }

    override fun refreshMovie(movie: Movie): Boolean {
        return inTransaction { connection ->
            upsertStudios(connection, movie.studios)

            val updateMovieSQL = """
            UPDATE movies
            SET title = ?, collection_id = ?, imdb_id = ?, imdb_rating = ?, imdb_votes = ?, release_date = ?,
                release_year = ?, parental_rating = ?, runtime = ?, poster_path = ?, backdrop_path = ?,
                logo_image = ?, trailer_link = ?, tagline = ?, plot = ?, director = ?, genres = ?, studios = ?
            WHERE id = ?
            """.trimIndent()
            connection.prepareStatement(updateMovieSQL).use { statement ->
                statement.setString(1, movie.title)
                statement.setObject(2, movie.collectionId)
                statement.setString(3, movie.imdbId)
                statement.setObject(4, movie.imdbRating)
                statement.setInt(5, movie.imdbVotes)
                statement.setObject(6, movie.releaseDate)
                statement.setInt(7, movie.releaseYear)
                statement.setObject(8, movie.parentalRating)
                statement.setObject(9, movie.runtime)
                statement.setObject(10, movie.posterPath)
                statement.setObject(11, movie.backdropPath)
                statement.setObject(12, movie.logoImage)
                statement.setObject(13, movie.trailerLink)
                statement.setObject(14, movie.tagLine)
                statement.setObject(15, movie.plot)
                statement.setObject(16, movie.director)
                statement.setArray(17, createIntegerArray(movie.genres.map { genre -> genre.id }))
                statement.setArray(18, createIntegerArray(movie.studios.map { studio -> studio.id }))
                statement.setInt(19, movie.id)
                statement.executeUpdate()
            }

            replaceCasts(connection, "movie_casts", movie.id, movie.cast)
            replaceCrews(connection, "movie_crews", movie.id, movie.crew)
            replaceExternalLinks(connection, "movie_external_links", movie.id, movie.externalLinks)
        }
    }

    override fun refreshShow(showId: Int, status: String?, show: Show?, seasons: List<Season>, episodes: List<Episode>): Boolean {
        return inTransaction { connection ->
            connection.prepareStatement("UPDATE shows SET catalog_status = ? WHERE id = ?").use { statement ->
                statement.setString(1, status)
                statement.setInt(2, showId)
                check(statement.executeUpdate() == 1) { "Show $showId no longer exists" }
            }
            if (show != null) {
                upsertStudios(connection, show.studios)

                val updateShowSQL = """
                UPDATE shows
                SET title = ?, imdb_id = ?, imdb_rating = ?, imdb_votes = ?, release_date = ?, release_year = ?,
                    release_year_to = ?, parental_rating = ?, poster_path = ?, backdrop_path = ?, logo_image = ?,
                    trailer_link = ?, plot = ?, director = ?, genres = ?, studios = ?
                WHERE id = ?
                """.trimIndent()
                connection.prepareStatement(updateShowSQL).use { statement ->
                    statement.setString(1, show.title)
                    statement.setString(2, show.imdbId)
                    statement.setObject(3, show.imdbRating)
                    statement.setInt(4, show.imdbVotes)
                    statement.setObject(5, show.releaseDate)
                    statement.setInt(6, show.releasedYear)
                    statement.setObject(7, show.releaseYearTo)
                    statement.setObject(8, show.parentalRating)
                    statement.setObject(9, show.posterPath)
                    statement.setObject(10, show.backdropPath)
                    statement.setObject(11, show.logoImage)
                    statement.setObject(12, show.trailerLink)
                    statement.setObject(13, show.plot)
                    statement.setObject(14, show.director)
                    statement.setArray(15, createIntegerArray(show.genres.map { genre -> genre.id }))
                    statement.setArray(16, createIntegerArray(show.studios.map { studio -> studio.id }))
                    statement.setInt(17, show.id)
                    statement.executeUpdate()
                }

                replaceCasts(connection, "show_casts", show.id, show.cast)
                replaceCrews(connection, "show_crews", show.id, show.crew)
                replaceExternalLinks(connection, "show_external_links", show.id, show.externalLinks)
            }

            // seasons.name is NOT NULL, so keep the stored name when TMDB has none
            val updateSeasonSQL = """
            UPDATE seasons
            SET name = COALESCE(?, name), release_date = ?, release_year = ?, poster_path = ?
            WHERE id = ?
            """.trimIndent()
            connection.prepareStatement(updateSeasonSQL).use { statement ->
                seasons.forEach { season ->
                    statement.setString(1, season.name)
                    statement.setObject(2, season.releaseDate)
                    statement.setInt(3, season.releaseYear)
                    statement.setString(4, season.posterPath)
                    statement.setInt(5, season.id)
                    statement.addBatch()
                }
                statement.executeBatch()
            }

            val updateEpisodeSQL = """
            UPDATE episodes
            SET title = ?, overview = ?, runtime = ?, airdate = ?, still_path = ?
            WHERE id = ?
            """.trimIndent()
            connection.prepareStatement(updateEpisodeSQL).use { statement ->
                episodes.forEach { episode ->
                    statement.setString(1, episode.title)
                    statement.setObject(2, episode.overview)
                    statement.setObject(3, episode.runtime)
                    statement.setObject(4, episode.airdate)
                    statement.setString(5, episode.stillPath)
                    statement.setInt(6, episode.id)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
        }
    }

    private fun <T> queryList(query: String, label: String, mapper: (ResultSet) -> T): List<T> {
        val rows = mutableListOf<T>()
        try {
            getConnection().createStatement().use { statement ->
                statement.executeQuery(query).use { resultSet ->
                    while (resultSet.next()) {
                        rows.add(mapper(resultSet))
                    }
                }
            }
        } catch (e: SQLException) {
            throw SQLException("Unable to read $label", e)
        }
        return rows
    }

    /**
     * Runs [block] in a single transaction. Any exception rolls back everything; it must not escape
     * with the transaction open, because restoring autoCommit would commit the partial writes.
     */
    private fun inTransaction(block: (Connection) -> Unit): Boolean {
        val connection = getConnection()
        return try {
            connection.autoCommit = false
            block(connection)
            connection.commit()
            true
        } catch (e: Exception) {
            rollback(connection, e)
            println("[ERROR] Transaction rolled back: ${e.message}")
            false
        } finally {
            if (!connection.isClosed) connection.autoCommit = true
        }
    }

    private fun rollback(connection: Connection, failure: Exception) {
        try {
            connection.rollback()
        } catch (rollbackFailure: SQLException) {
            failure.addSuppressed(rollbackFailure)
            try {
                connection.close()
            } catch (closeFailure: SQLException) {
                failure.addSuppressed(closeFailure)
            }
            throw java.sql.SQLNonTransientConnectionException("Database transaction could not be rolled back", failure)
        }
    }

    private fun upsertStudios(connection: Connection, studios: List<Studio>) {
        val upsertStudioSQL = """
        INSERT INTO studios (id, logo_path, name, origin_country)
        VALUES (?, ?, ?, ?)
        ON CONFLICT (id) DO UPDATE
        SET logo_path = EXCLUDED.logo_path, name = EXCLUDED.name, origin_country = EXCLUDED.origin_country
        """.trimIndent()
        connection.prepareStatement(upsertStudioSQL).use { statement ->
            studios.forEach { studio ->
                statement.setInt(1, studio.id)
                statement.setObject(2, studio.logo)
                statement.setString(3, studio.name)
                statement.setString(4, studio.country)
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    private fun deleteById(connection: Connection, table: String, id: Int) {
        connection.prepareStatement("DELETE FROM $table WHERE id = ?").use { statement ->
            statement.setInt(1, id)
            statement.executeUpdate()
        }
    }

    private fun replaceCasts(connection: Connection, table: String, id: Int, casts: List<Cast>) {
        deleteById(connection, table, id)
        connection.prepareStatement("INSERT INTO $table (id, image, name, role, gender) VALUES (?, ?, ?, ?, ?)")
            .use { statement ->
                casts.forEach { cast ->
                    statement.setInt(1, cast.id)
                    statement.setObject(2, cast.image)
                    statement.setString(3, cast.name)
                    statement.setObject(4, cast.role)
                    statement.setString(5, cast.gender.name)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
    }

    private fun replaceCrews(connection: Connection, table: String, id: Int, crews: List<Crew>) {
        deleteById(connection, table, id)
        connection.prepareStatement("INSERT INTO $table (id, image, name, job) VALUES (?, ?, ?, ?)")
            .use { statement ->
                crews.forEach { crew ->
                    statement.setInt(1, crew.id)
                    statement.setObject(2, crew.image)
                    statement.setString(3, crew.name)
                    statement.setObject(4, crew.job)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
    }

    private fun replaceExternalLinks(connection: Connection, table: String, id: Int, links: List<ExternalLink>) {
        deleteById(connection, table, id)
        connection.prepareStatement("INSERT INTO $table (id, name, url) VALUES (?, ?, ?)")
            .use { statement ->
                links.forEach { link ->
                    statement.setInt(1, link.id)
                    statement.setString(2, link.name)
                    statement.setString(3, link.url)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
    }

    fun fetchShow(id: Int): TvResponse {
        val extras = listOf("images", "external_ids", "credits", "videos")
        return tmdbApi.getShow(id, append_to_response = extras.joinToString(","))
    }

    fun fetchSeason(id: Int, seasonNumber: Int): SeasonResponse {
        return tmdbApi.getSeason(id, seasonNumber)
    }

    fun fetchMovie(id: Int): MovieResponse {
        val extras = listOf("images", "external_ids", "credits", "videos")
        return tmdbApi.getMovie(id, append_to_response = extras.joinToString(","))
    }

    override fun connect() {
        if (database.connection == null) {
            database.connect()
        }
    }

    override fun disconnect() {
        database.disconnect()
    }

    override fun getConnection(): Connection {
        if (database.connection == null) connect()
        if (database.connection!!.isClosed) connect()
        return database.connection!!
    }

    fun deleteFiles(deleteIds: List<String>) {
        val query = "DELETE FROM files WHERE id = ?"
        try {
            getConnection().prepareStatement(query).use { statement ->
                for (id in deleteIds) {
                    statement.setString(1, id)
                    statement.addBatch()
                }
                statement.executeBatch()
            }
            println("Deleted ${deleteIds.size} files")
        } catch (e: SQLException) {
            throw SQLException("Unable to delete missing files", e)
        }
    }

    private fun getRowCountForShow(showId: Int, tableName: String): Int {
        val countSQL = "SELECT COUNT(*) FROM $tableName WHERE id = ?"
        var count = 0
        getConnection().prepareStatement(countSQL).use { preparedStatement ->
            preparedStatement.setInt(1, showId)
            preparedStatement.executeQuery().use { resultSet ->
                if (resultSet.next()) {
                    count = resultSet.getInt(1)
                }
            }
        }
        return count
    }

}