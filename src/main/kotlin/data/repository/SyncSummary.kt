package zechs.zplex.sync.data.repository

import com.squareup.moshi.JsonDataException
import java.io.IOException
import java.sql.SQLException
import java.sql.SQLNonTransientConnectionException
import zechs.zplex.sync.utils.MetadataRequestException
import zechs.zplex.sync.utils.SyncLog

internal class SyncSummary {
    enum class Phase(val label: String) {
        MOVIE_INDEX("Movie indexing"),
        SHOW_INDEX("Show indexing"),
        MOVIE_REFRESH("Movie metadata refresh"),
        SHOW_REFRESH("Show metadata refresh")
    }

    enum class Outcome { SUCCEEDED, SKIPPED, FAILED, PARTIAL }

    class Title(var name: String) {
        internal var outcome = Outcome.SUCCEEDED
            private set
        internal val reasons = mutableListOf<String>()

        /** Extra context for the outcome line, e.g. how many episodes were written. */
        var detail: String? = null

        fun skip(reason: String) = record(Outcome.SKIPPED, reason)
        fun fail(reason: String) = record(Outcome.FAILED, reason)
        fun partial(reason: String) = record(Outcome.PARTIAL, reason)

        private fun record(result: Outcome, reason: String) {
            if (outcome != Outcome.FAILED) outcome = result
            reasons.add(reason)
        }
    }

    private class Progress(val total: Int) {
        var reportedDecile = 0
        var reportedAtNs = System.nanoTime()
    }

    private val counts = mutableMapOf<Phase, MutableMap<Outcome, Int>>()
    private val progress = mutableMapOf<Phase, Progress>()

    fun begin(phase: Phase, total: Int) {
        counts.putIfAbsent(phase, mutableMapOf())
        progress[phase] = Progress(total)
        SyncLog.status("${phase.label}: $total to process")
    }

    fun title(phase: Phase, id: String, work: Title.() -> Unit) {
        val result = Title(id)
        try {
            result.work()
        } catch (e: Exception) {
            result.fail(titleFailureReason(e))
        }
        val outcomes = counts.getOrPut(phase) { mutableMapOf() }
        outcomes.merge(result.outcome, 1, Int::plus)
        logOutcome(phase, result)
        reportProgress(phase, outcomes)
    }

    private fun logOutcome(phase: Phase, title: Title) {
        val line = buildString {
            append(phase.label).append(' ').append(title.outcome.name.lowercase()).append(": ").append(title.name)
            title.detail?.let { append(" (").append(it).append(')') }
            if (title.reasons.isNotEmpty()) append(" - ").append(title.reasons.joinToString("; "))
        }
        when (title.outcome) {
            Outcome.SUCCEEDED -> SyncLog.info(line)
            Outcome.SKIPPED, Outcome.PARTIAL -> SyncLog.warn(line)
            Outcome.FAILED -> SyncLog.error(line)
        }
    }

    /** Public-safe progress every 10% or 30 seconds, whichever comes first. */
    private fun reportProgress(phase: Phase, outcomes: Map<Outcome, Int>) {
        val state = progress[phase] ?: return
        val done = outcomes.values.sum()
        if (done >= state.total) return
        val decile = done * 10 / state.total
        val now = System.nanoTime()
        if (decile == state.reportedDecile && now - state.reportedAtNs < PROGRESS_INTERVAL_NS) return
        state.reportedDecile = decile
        state.reportedAtNs = now
        val issues = Outcome.entries.filter { it != Outcome.SUCCEEDED && (outcomes[it] ?: 0) > 0 }
            .joinToString(", ") { "${outcomes[it]} ${it.name.lowercase()}" }
        val suffix = if (issues.isEmpty()) "" else " - $issues"
        SyncLog.status("${phase.label}: $done/${state.total} (${done * 100 / state.total}%)$suffix")
    }

    fun printResult() {
        counts.forEach { (phase, outcomes) ->
            SyncLog.status("${phase.label}: ${outcomes.values.sum()} total, ${Outcome.entries.joinToString(", ") {
                "${outcomes[it] ?: 0} ${it.name.lowercase()}"
            }}")
        }
        val hasIncompleteTitles = counts.values.any { Outcome.FAILED in it || Outcome.PARTIAL in it }
        val result = when {
            hasIncompleteTitles -> "PARTIAL"
            counts.values.any { Outcome.SKIPPED in it } -> "SUCCESS_WITH_SKIPS"
            else -> "SUCCESS"
        }
        val skipped = counts.values.sumOf { it[Outcome.SKIPPED] ?: 0 }
        val incomplete = counts.values.sumOf { (it[Outcome.FAILED] ?: 0) + (it[Outcome.PARTIAL] ?: 0) }
        if (skipped > 0) SyncLog.notice("$skipped title(s) skipped; reasons are in the detailed log.")
        if (incomplete > 0) SyncLog.notice("$incomplete title(s) failed or were partly indexed; reasons are in the detailed log.")
        SyncLog.status("Sync result: $result")
    }

    private companion object {
        const val PROGRESS_INTERVAL_NS = 30_000_000_000L
    }
}

internal fun titleFailureReason(e: Exception): String = when (e) {
    is MetadataRequestException -> e.message ?: "metadata request failed"
    is JsonDataException, is IOException -> "could not read metadata (${e.javaClass.simpleName})"
    is SQLNonTransientConnectionException -> throw e
    is SQLException -> "database operation failed (SQLSTATE ${e.sqlState ?: "unknown"})"
    is IllegalArgumentException, is IllegalStateException -> e.message ?: e.javaClass.simpleName
    else -> throw e
}
