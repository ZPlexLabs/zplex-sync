package zechs.zplex.sync.utils

import java.io.OutputStream
import java.io.PrintStream

internal object SyncLog {
    private val inGitHubActions = System.getenv("GITHUB_ACTIONS") == "true"
    private var publicOutput: PrintStream? = null
    private var phase = "startup"

    /**
     * With [publicLogs], only [status] lines reach the console; everything else, like the full
     * output without it, also goes to Grafana Loki when configured.
     */
    fun init(publicLogs: Boolean, mode: String) {
        val console = System.out
        if (publicLogs) publicOutput = console
        val loki = LokiLogSink.fromEnv(mode, ::warning)
        val detailedOutput = when {
            publicLogs -> loki ?: OutputStream.nullOutputStream()
            loki != null -> TeeOutputStream(console, loki)
            else -> null
        }
        if (detailedOutput != null) {
            val stream = PrintStream(detailedOutput, true, Charsets.UTF_8)
            System.setOut(stream)
            System.setErr(stream)
        }
        if (publicLogs) {
            Thread.currentThread().uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                error.printStackTrace()
                val message = "Sync failed during $phase (${error.javaClass.simpleName})."
                console.println(if (inGitHubActions) "::error::$message" else "[ERROR] $message")
                console.println("Sync result: FAILED")
            }
        }
        when {
            loki != null -> status("Detailed log: Grafana Loki {service_name=\"zplex-sync\", run_id=\"${loki.runId}\"}")
            publicLogs -> status("Detailed log: not configured; set the GRAFANA_LOKI_* secrets to keep it.")
        }
    }

    fun phase(name: String) {
        phase = name
        status("")
        status("▶ $name")
    }

    fun status(message: String) {
        publicOutput?.println(message)
        println(message)
    }

    fun warning(message: String) {
        status(if (publicOutput != null && inGitHubActions) "::warning::$message" else "[WARN] $message")
    }

    private class TeeOutputStream(private val first: OutputStream, private val second: OutputStream) : OutputStream() {
        override fun write(b: Int) {
            first.write(b)
            second.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            first.write(b, off, len)
            second.write(b, off, len)
        }

        override fun flush() {
            first.flush()
            second.flush()
        }
    }
}
