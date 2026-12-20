package zechs.zplex.sync.data.repository

import com.squareup.moshi.Json
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import okhttp3.ResponseBody
import zechs.zplex.sync.data.model.omdb.OmdbMovieResponse
import zechs.zplex.sync.data.model.omdb.OmdbTvResponse
import zechs.zplex.sync.data.remote.OmdbApi
import zechs.zplex.sync.utils.MetadataRequestException

class OmdbRepository(
    private val omdbApi: OmdbApi,
    moshi: Moshi
) {
    private data class Status(
        @Json(name = "Response") val response: String? = null,
        @Json(name = "Error") val error: String? = null
    )

    private val statusAdapter = moshi.adapter(Status::class.java)
    private val movieAdapter = moshi.adapter(OmdbMovieResponse::class.java)
    private val tvAdapter = moshi.adapter(OmdbTvResponse::class.java)

    fun fetchMovieById(imdbId: String) = decode(omdbApi.fetchMovieById(imdbId), movieAdapter)

    fun fetchTvById(imdbId: String) = decode(omdbApi.fetchTvById(imdbId), tvAdapter)

    fun fetchMovieByName(title: String, year: Int) = decode(omdbApi.fetchMovieByName(title, year), movieAdapter)

    fun fetchTvByName(title: String, year: Int) = decode(omdbApi.fetchTvByName(title, year), tvAdapter)

    private fun <T> decode(body: ResponseBody, adapter: JsonAdapter<T>): T = body.use {
        val reader = JsonReader.of(it.source())
        val status = reader.peekJson().use(statusAdapter::fromJson)
        if (status?.response.equals("False", ignoreCase = true)) {
            val reason = when (status?.error) {
                "Movie not found!", "Series not found!" -> "title not found"
                "Invalid API key!", "No API key provided." -> "invalid or missing API key"
                "Request limit reached!" -> "request quota exhausted"
                else -> "provider rejected the lookup"
            }
            throw MetadataRequestException("OMDB: $reason")
        }
        adapter.fromJson(reader) ?: throw MetadataRequestException("OMDB returned an empty response")
    }
}