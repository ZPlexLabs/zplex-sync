package zechs.zplex.sync.utils

import java.io.OutputStream
import java.io.PrintStream

internal object SyncLog {
    private var publicOutput: PrintStream? = null
    private var phase = "startup"

    fun usePublicOutput() {
        val output = System.out
        publicOutput = output
        // Only explicitly selected status messages reach the public runner.
        val discardedOutput = PrintStream(OutputStream.nullOutputStream())
        System.setOut(discardedOutput)
        System.setErr(discardedOutput)
        Thread.currentThread().uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            val message = "Sync failed during $phase (${error.javaClass.simpleName})."
            if (System.getenv("GITHUB_ACTIONS") == "true") output.println("::error::$message")
            else output.println("[ERROR] $message")
            output.println("Sync result: FAILED")
        }
    }

    fun phase(name: String) {
        phase = name
        status("[SYNC] $name")
    }

    fun status(message: String) {
        (publicOutput ?: System.out).println(message)
    }

    fun warning(message: String) {
        val prefix = if (publicOutput != null && System.getenv("GITHUB_ACTIONS") == "true") "::warning::" else "[WARN] "
        status("$prefix$message")
    }
}
