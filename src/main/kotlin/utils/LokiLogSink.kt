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
    private val mode: String,
    private val onFailure: (String) -> Unit
) {
    private class Entry(val timestampNs: Long, val level: String, val phase: String, val line: String)

    private val client = OkHttpClient.Builder().callTimeout(Duration.ofSeconds(20)).build()
    private val queue = LinkedBlockingQueue<Entry>(MAX_QUEUED_ENTRIES)
    private val pushLock = Any()
    private var lastTimestampNs = 0L
    private var failureReported = false

    @Volatile
    private var closed = false

    init {
        thread(isDaemon = true, name = "loki-push") {
            while (!closed) {
                Thread.sleep(FLUSH_INTERVAL_MS)
                pushQueued()
            }
        }
        Runtime.getRuntime().addShutdownHook(Thread(::close))
    }

    @Synchronized
    fun log(level: String, phase: String, line: String) {
        // Loki orders entries by timestamp, so keep them strictly increasing.
        val timestampNs = maxOf(System.currentTimeMillis() * 1_000_000, lastTimestampNs + 1)
        lastTimestampNs = timestampNs
        queue.offer(Entry(timestampNs, level, phase, line.take(MAX_LINE_LENGTH)))
    }

    fun close() {
        if (closed) return
        closed = true
        while (queue.isNotEmpty()) if (!pushQueued()) break
    }

    private fun pushQueued(): Boolean = synchronized(pushLock) {
        val batch = ArrayList<Entry>(MAX_BATCH_ENTRIES)
        queue.drainTo(batch, MAX_BATCH_ENTRIES)
        if (batch.isEmpty()) return true
        val error = try {
            client.newCall(
                Request.Builder()
                    .url(pushUrl)
                    .header("Authorization", credential)
                    .post(payload(batch).toRequestBody(JSON))
                    .build()
            ).execute().use { if (it.isSuccessful) null else "HTTP ${it.code}" }
        } catch (e: IOException) {
            e.javaClass.simpleName
        }
        if (error != null && !failureReported) {
            failureReported = true
            onFailure("Detailed log upload to Grafana Loki failed ($error); some entries may be missing.")
        }
        error == null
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
        private const val MAX_BATCH_ENTRIES = 1_000
        private const val MAX_QUEUED_ENTRIES = 100_000
        private const val MAX_LINE_LENGTH = 65_536
        private const val PUSH_PATH = "/loki/api/v1/push"
        private val JSON = "application/json".toMediaType()

        /** Returns null when `GRAFANA_LOKI_URL`, `GRAFANA_LOKI_USER` and `GRAFANA_LOKI_TOKEN` aren't all set. */
        fun fromEnv(mode: String, onFailure: (String) -> Unit): LokiLogSink? {
            val url = System.getenv("GRAFANA_LOKI_URL")?.trim()?.trimEnd('/').orEmpty()
            val user = System.getenv("GRAFANA_LOKI_USER")?.trim().orEmpty()
            val token = System.getenv("GRAFANA_LOKI_TOKEN")?.trim().orEmpty()
            if (url.isEmpty() || user.isEmpty() || token.isEmpty()) return null
            val pushUrl = (if (url.endsWith(PUSH_PATH)) url else url + PUSH_PATH).toHttpUrlOrNull()
                ?: return null.also { onFailure("GRAFANA_LOKI_URL is not a valid URL; detailed log disabled.") }
            val runId = System.getenv("GITHUB_RUN_ID")
                ?.let { "$it-${System.getenv("GITHUB_RUN_ATTEMPT") ?: "1"}" }
                ?: "local-${System.currentTimeMillis()}"
            return LokiLogSink(pushUrl, Credentials.basic(user, token), runId, mode, onFailure)
        }
    }
}
