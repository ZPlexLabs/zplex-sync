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

    class Title {
        internal var outcome = Outcome.SUCCEEDED
            private set
        internal val reasons = mutableListOf<String>()

        fun skip(reason: String) = record(Outcome.SKIPPED, reason)
        fun fail(reason: String) = record(Outcome.FAILED, reason)
        fun partial(reason: String) = record(Outcome.PARTIAL, reason)

        private fun record(result: Outcome, reason: String) {
            if (outcome != Outcome.FAILED) outcome = result
            reasons.add(reason)
        }
    }

    private val counts = mutableMapOf<Phase, MutableMap<Outcome, Int>>()

    fun begin(phase: Phase) {
        counts.putIfAbsent(phase, mutableMapOf())
    }

    fun title(phase: Phase, id: String, work: Title.() -> Unit) {
        val result = Title()
        try {
            result.work()
        } catch (e: Exception) {
            result.fail(titleFailureReason(e))
        }
        val outcomes = counts.getOrPut(phase) { mutableMapOf() }
        outcomes.merge(result.outcome, 1, Int::plus)
        if (result.outcome != Outcome.SUCCEEDED) {
            println("[${result.outcome}] ${phase.label}: $id - ${result.reasons.joinToString("; ")}")
        }
    }

    fun printResult(): Boolean {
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
        if (skipped > 0) SyncLog.warning("$skipped title(s) skipped.")
        SyncLog.status("Sync result: $result")
        return !hasIncompleteTitles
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
