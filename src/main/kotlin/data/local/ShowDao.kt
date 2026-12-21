package zechs.zplex.sync.data.local

import zechs.zplex.sync.data.model.DriveFile
import zechs.zplex.sync.data.model.Episode
import zechs.zplex.sync.data.model.EpisodeRef
import zechs.zplex.sync.data.model.Genre
import zechs.zplex.sync.data.model.Season
import zechs.zplex.sync.data.model.SeasonRef
import zechs.zplex.sync.data.model.Show

interface ShowDao {
    fun upsertShow(show: Show, seasons: List<Season>, episodes: List<Episode>, files: List<DriveFile>)
    fun getAllShows(): List<Show>
    fun getAllSeasonIds(): List<Int>

    fun updateShowsModifiedTime(shows: List<Show>)

    /** @return tmdbId -> modified_time of every indexed show. */
    fun getAllShowModifiedTimes(): Map<Int, Long>
    fun getAllSeasonRefs(): List<SeasonRef>
    fun getAllEpisodeRefs(): List<EpisodeRef>

    /**
     * Overwrites the stored metadata of an existing show (skipped when [show] is null),
     * its seasons and episodes in one transaction; returns true when committed.
     */
    fun refreshShow(showId: Int, status: String?, show: Show?, seasons: List<Season>, episodes: List<Episode>): Boolean

    fun getCommonShowGenres(): List<Genre>
    fun getCommonShowStudios(): List<Pair<Int, String>>
    fun getCommonShowParentalRatings(): List<String>
    fun getCommonShowYears(): List<Int>
}