package zechs.zplex.sync.utils

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Ships log entries to Grafana Loki in batches; one stream per level and phase. */
internal class LokiLogSink private constructor(
    private val pushUrl: HttpUrl,
    private val credential: String,
    val runId: String,
    private val mode: String
) {
    private class Entry(val timestampNs: Long, val level: String, val phase: String, val line: String)

    private val client = OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofSeconds(30))
        .writeTimeout(Duration.ofSeconds(30))
        .callTimeout(Duration.ofSeconds(45))
        .build()
    private val queue = LinkedBlockingQueue<Entry>(MAX_QUEUED_ENTRIES)
    private val pushLock = Any()
    private var lastTimestampNs = 0L
    private var inFlight: List<Entry> = emptyList()
    private var attempts = 0
    private var uploaded = 0
    private var dropped = 0
    private var lastError: String? = null

    @Volatile
    private var closed = false

    init {
        thread(isDaemon = true, name = "loki-push") {
            while (!closed) {
                Thread.sleep(FLUSH_INTERVAL_MS)
                while (!closed && hasPending() && pushNext()) continue
            }
        }
    }

    @Synchronized
    fun log(level: String, phase: String, line: String) {
        if (closed) return
        // Loki orders entries by timestamp, so keep them strictly increasing.
        val timestampNs = maxOf(System.currentTimeMillis() * 1_000_000, lastTimestampNs + 1)
        lastTimestampNs = timestampNs
        if (!queue.offer(Entry(timestampNs, level, phase, line.take(MAX_LINE_LENGTH)))) {
            synchronized(pushLock) { dropped++ }
        }
    }

    /** Uploads what's left (for up to a minute) and returns a one-line delivery report. */
    fun close(): Report {
        synchronized(this) { closed = true }
        val deadline = System.nanoTime() + CLOSE_TIMEOUT_NS
        while (hasPending() && System.nanoTime() < deadline) {
            if (!pushNext()) Thread.sleep(RETRY_DELAY_MS)
        }
        return synchronized(pushLock) {
            dropped += inFlight.size + queue.size
            inFlight = emptyList()
            queue.clear()
            Report(uploaded, dropped, lastError)
        }
    }

    class Report(val uploaded: Int, val dropped: Int, val lastError: String?)

    private fun hasPending() = synchronized(pushLock) { inFlight.isNotEmpty() } || queue.isNotEmpty()

    /** Sends the failed batch again, or the next one; a batch is dropped after [MAX_ATTEMPTS]. */
    private fun pushNext(): Boolean = synchronized(pushLock) {
        if (inFlight.isEmpty()) {
            val batch = ArrayList<Entry>(MAX_BATCH_ENTRIES)
            queue.drainTo(batch, MAX_BATCH_ENTRIES)
            if (batch.isEmpty()) return true
            inFlight = batch
            attempts = 0
        }
        val (error, retryable) = try {
            client.newCall(
                Request.Builder()
                    .url(pushUrl)
                    .header("Authorization", credential)
                    .post(payload(inFlight).toRequestBody(JSON))
                    .build()
            ).execute().use {
                when {
                    it.isSuccessful -> null to false
                    else -> "HTTP ${it.code}" to (it.code == 429 || it.code >= 500)
                }
            }
        } catch (e: IOException) {
            e.javaClass.simpleName to true
        }
        if (error == null) {
            uploaded += inFlight.size
            inFlight = emptyList()
            return true
        }
        lastError = error
        if (!retryable || ++attempts >= MAX_ATTEMPTS) {
            dropped += inFlight.size
            inFlight = emptyList()
        }
        false
    }

    private fun payload(batch: List<Entry>) = buildString {
        append("""{"streams":[""")
        batch.groupBy { it.level to it.phase }.entries.forEachIndexed { streamIndex, (labels, entries) ->
            if (streamIndex > 0) append(',')
            append("""{"stream":{"service_name":"zplex-sync","run_id":""")
            appendJson(runId)
            append(""","mode":""")
            appendJson(mode)
            append(""","level":""")
            appendJson(labels.first)
            append(""","phase":""")
            appendJson(labels.second)
            append("""},"values":[""")
            entries.forEachIndexed { index, entry ->
                if (index > 0) append(',')
                append("[\"").append(entry.timestampNs).append("\",")
                appendJson(entry.line)
                append(']')
            }
            append("]}")
        }
        append("]}")
    }

    private fun StringBuilder.appendJson(value: String) {
        append('"')
        value.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c == '\n' -> append("\\n")
                c == '\t' -> append("\\t")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 2_000L
        private const val RETRY_DELAY_MS = 2_000L
        private const val CLOSE_TIMEOUT_NS = 60_000_000_000L
        private const val MAX_ATTEMPTS = 4
        private const val MAX_BATCH_ENTRIES = 1_000
        private const val MAX_QUEUED_ENTRIES = 100_000
        private const val MAX_LINE_LENGTH = 65_536
        private const val PUSH_PATH = "/loki/api/v1/push"
        private val JSON = "application/json".toMediaType()

        /** Returns null when `GRAFANA_LOKI_URL`, `GRAFANA_LOKI_USER` and `GRAFANA_LOKI_TOKEN` aren't all set. */
        fun fromEnv(mode: String, onInvalidUrl: (String) -> Unit): LokiLogSink? {
            val url = System.getenv("GRAFANA_LOKI_URL")?.trim()?.trimEnd('/').orEmpty()
            val user = System.getenv("GRAFANA_LOKI_USER")?.trim().orEmpty()
            val token = System.getenv("GRAFANA_LOKI_TOKEN")?.trim().orEmpty()
            if (url.isEmpty() || user.isEmpty() || token.isEmpty()) return null
            val pushUrl = (if (url.endsWith(PUSH_PATH)) url else url + PUSH_PATH).toHttpUrlOrNull()
                ?: return null.also { onInvalidUrl("GRAFANA_LOKI_URL is not a valid URL; detailed log disabled.") }
            val runId = System.getenv("GITHUB_RUN_ID")
                ?.let { "$it-${System.getenv("GITHUB_RUN_ATTEMPT") ?: "1"}" }
                ?: "local-${System.currentTimeMillis()}"
            return LokiLogSink(pushUrl, Credentials.basic(user, token), runId, mode)
        }
    }
}
