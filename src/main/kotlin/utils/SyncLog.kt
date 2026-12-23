package zechs.zplex.sync.utils

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Two audiences: [phase], [status] and [notice] form the concise, public-safe console log;
 * [info], [warn] and [error] form the detailed log (titles, reasons, stack traces), which goes
 * to Grafana Loki when configured and to the console only with `--verbose`.
 */
internal object SyncLog {
    private enum class Level { INFO, WARN, ERROR }

    private val inGitHubActions = System.getenv("GITHUB_ACTIONS") == "true"
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")
    private var console: PrintStream = System.out
    private var verbose = false
    private var loki: LokiLogSink? = null
    private var phase = "startup"

    fun init(verbose: Boolean, mode: String) {
        console = System.out
        this.verbose = verbose
        loki = LokiLogSink.fromEnv(mode, ::notice)
        Runtime.getRuntime().addShutdownHook(Thread(::finish))
        // Library output never reaches the concise console; it's kept with the detailed log.
        System.setOut(PrintStream(LineOutputStream { detailed(Level.INFO, it, raw = true) }, true, Charsets.UTF_8))
        System.setErr(PrintStream(LineOutputStream { detailed(Level.WARN, it, raw = true) }, true, Charsets.UTF_8))
        Thread.currentThread().uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure ->
            error("Sync failed during $phase", failure)
            val message = "Sync failed during $phase (${failure.javaClass.simpleName})."
            console.println(if (inGitHubActions) "::error::$message" else "[ERROR] $message")
            status("Sync result: FAILED")
        }
        val sink = loki
        when {
            sink != null -> status("Detailed log: Grafana Loki {service_name=\"zplex-sync\", run_id=\"${sink.runId}\"}")
            !verbose -> status("Detailed log: off (configure Grafana Loki, or pass --verbose locally).")
        }
    }

    /** Flushes the detailed log and reports whether all of it reached Grafana Loki. */
    @Synchronized
    fun finish() {
        val report = loki?.close() ?: return
        loki = null
        val total = report.uploaded + report.dropped
        if (report.dropped == 0) status("Detailed log: all $total entries uploaded to Grafana Loki.")
        else notice("Detailed log: ${report.dropped} of $total entries could not be uploaded to Grafana Loki (${report.lastError}).")
    }

    fun phase(name: String) {
        phase = name
        console.println()
        status("▶ $name")
    }

    fun status(message: String) {
        console.println(message)
        loki?.log("info", phaseLabel(), message)
    }

    /** A public warning: a workflow annotation in GitHub Actions. */
    fun notice(message: String) {
        console.println(if (inGitHubActions) "::warning::$message" else "[WARN] $message")
        loki?.log("warn", phaseLabel(), message)
    }

    fun info(message: String) = detailed(Level.INFO, message)

    fun warn(message: String, cause: Throwable? = null) = detailed(Level.WARN, withCause(message, cause))

    fun error(message: String, cause: Throwable? = null) = detailed(Level.ERROR, withCause(message, cause))

    private fun withCause(message: String, cause: Throwable?) =
        if (cause == null) message else "$message\n${cause.stackTraceToString().trimEnd()}"

    private fun detailed(level: Level, message: String, raw: Boolean = false) {
        loki?.log(level.name.lowercase(), phaseLabel(), message)
        if (!verbose) return
        if (raw) console.println(message)
        else console.println("${LocalTime.now().format(clock)} ${level.name.padEnd(5)} $message")
    }

    private fun phaseLabel() = phase.lowercase().replace(' ', '-')

    /** Turns captured byte output back into lines. */
    private class LineOutputStream(private val onLine: (String) -> Unit) : OutputStream() {
        private val buffer = ByteArrayOutputStream()

        @Synchronized
        override fun write(b: Int) {
            if (b != '\n'.code) return buffer.write(b)
            onLine(buffer.toString(Charsets.UTF_8).trimEnd('\r'))
            buffer.reset()
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) write(b[i].toInt())
        }
    }
}
