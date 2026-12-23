package zechs.zplex.sync.utils

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Streams complete output lines to Grafana Loki in small batches. */
internal class LokiLogSink private constructor(
    private val pushUrl: HttpUrl,
    private val credential: String,
    val runId: String,
    private val mode: String,
    private val onFailure: (String) -> Unit
) : OutputStream() {
    private val client = OkHttpClient.Builder().callTimeout(Duration.ofSeconds(20)).build()
    private val partialLine = ByteArrayOutputStream()
    private val queue = LinkedBlockingQueue<Pair<Long, String>>(MAX_QUEUED_LINES)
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
    override fun write(b: Int) {
        if (b == '\n'.code) endLine() else partialLine.write(b)
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        for (i in off until off + len) write(b[i].toInt())
    }

    @Synchronized
    private fun endLine() {
        val line = partialLine.toString(Charsets.UTF_8).trimEnd('\r').take(MAX_LINE_LENGTH)
        partialLine.reset()
        // Loki orders entries by timestamp, so keep them strictly increasing.
        val timestampNs = maxOf(System.currentTimeMillis() * 1_000_000, lastTimestampNs + 1)
        lastTimestampNs = timestampNs
        queue.offer(timestampNs to line)
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            if (partialLine.size() > 0) endLine()
        }
        while (queue.isNotEmpty()) if (!pushQueued()) break
    }

    private fun pushQueued(): Boolean = synchronized(pushLock) {
        val batch = ArrayList<Pair<Long, String>>(MAX_BATCH_LINES)
        queue.drainTo(batch, MAX_BATCH_LINES)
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
            onFailure("Detailed log upload to Grafana Loki failed ($error); some lines may be missing.")
        }
        error == null
    }

    private fun payload(batch: List<Pair<Long, String>>) = buildString {
        append("""{"streams":[{"stream":{"service_name":"zplex-sync","mode":""")
        appendJson(mode)
        append(""","run_id":""")
        appendJson(runId)
        append("""},"values":[""")
        batch.forEachIndexed { index, (timestampNs, line) ->
            if (index > 0) append(',')
            append("[\"").append(timestampNs).append("\",")
            appendJson(line)
            append(']')
        }
        append("]}]}")
    }

    private fun StringBuilder.appendJson(value: String) {
        append('"')
        value.forEach { c ->
            when {
                c == '"' -> append("\\\"")
                c == '\\' -> append("\\\\")
                c < ' ' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 2_000L
        private const val MAX_BATCH_LINES = 1_000
        private const val MAX_QUEUED_LINES = 100_000
        private const val MAX_LINE_LENGTH = 16_384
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
