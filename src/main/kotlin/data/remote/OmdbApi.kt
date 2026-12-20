package zechs.zplex.sync.data.remote

import okhttp3.ResponseBody
import retrofit2.http.GET
import retrofit2.http.Query

interface OmdbApi {

    @GET("/")
    fun fetchMovieById(
        @Query("i") tmdbId: String,
        @Query("plot") plot: String = "full",
    ): ResponseBody

    @GET("/")
    fun fetchTvById(
        @Query("i") tmdbId: String,
        @Query("plot") plot: String = "full",
    ): ResponseBody

    @GET("/")
    fun fetchMovieByName(
        @Query("t") name: String,
        @Query("y") year: Int?,
        @Query("plot") plot: String = "full",
    ): ResponseBody

    @GET("/")
    fun fetchTvByName(
        @Query("t") name: String,
        @Query("y") year: Int?,
        @Query("plot") plot: String = "full",
    ): ResponseBody

}