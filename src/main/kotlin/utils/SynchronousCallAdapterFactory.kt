package zechs.zplex.sync.utils

import java.lang.reflect.Type
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.net.ssl.SSLException
import retrofit2.Call
import retrofit2.CallAdapter
import retrofit2.Retrofit

class SynchronousCallAdapterFactory(
    private val sleep: (Long) -> Unit = Thread::sleep
) : CallAdapter.Factory() {

    override fun get(returnType: Type, annotations: Array<out Annotation>, retrofit: Retrofit): CallAdapter<*, *>? {

        if (getRawType(returnType) == Call::class.java) return null
        return object : CallAdapter<Any, Any> {
            override fun responseType(): Type = returnType
            override fun adapt(call: Call<Any>): Any = execute(call)
        }
    }

    private fun execute(call: Call<Any>): Any {
        val provider = call.request().url.host
        for (attempt in 1..MAX_ATTEMPTS) {
            val backoffMs = 1_000L shl (attempt - 1)
            val response = try {
                (if (attempt == 1) call else call.clone()).execute()
            } catch (e: IOException) {
                val transient = e !is SSLException &&
                    (e !is InterruptedIOException || e is SocketTimeoutException) &&
                    e !is com.squareup.moshi.JsonEncodingException && e !is java.io.EOFException
                if (!transient || attempt == MAX_ATTEMPTS || call.isCanceled) {
                    throw MetadataRequestException("$provider: ${e.javaClass.simpleName} after $attempt attempt(s)", e)
                }
                retry(provider, e.javaClass.simpleName, attempt, backoffMs)
                continue
            }
            if (response.isSuccessful) {
                return response.body() ?: throw MetadataRequestException("$provider returned an empty response")
            }
            response.errorBody()?.close()
            val status = response.code()
            val retryAfter = retryAfterMs(response.headers()["Retry-After"])
            val delayMs = maxOf(backoffMs, retryAfter ?: 0)
            if ((status == 429 || status in 500..599) && attempt < MAX_ATTEMPTS && delayMs <= MAX_DELAY_MS) {
                retry(provider, "HTTP $status", attempt, delayMs)
            } else {
                throw MetadataRequestException("$provider: HTTP $status after $attempt attempt(s)")
            }
        }
        error("Metadata retry loop exhausted without a result")
    }

    private fun retry(provider: String, reason: String, attempt: Int, delayMs: Long) {
        println("[WARN] $provider: $reason (attempt $attempt/$MAX_ATTEMPTS); retrying in ${delayMs}ms")
        try {
            sleep(delayMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
    }

    private fun retryAfterMs(value: String?): Long? {
        if (value == null) return null
        value.toLongOrNull()?.let { return it.coerceIn(0L, MAX_DELAY_MS / 1000 + 1) * 1000 }
        return try {
            val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
            Duration.between(java.time.Instant.now(), date.toInstant()).toMillis().coerceAtLeast(0L)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val MAX_DELAY_MS = 30_000L
    }
}

class MetadataRequestException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)