package zechs.zplex.sync

import zechs.zplex.sync.data.repository.IndexingService
import zechs.zplex.sync.utils.SyncLog
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if ("--public-logs" in args) SyncLog.usePublicOutput()
    val profile = when {
        args.contains("--dev") -> "dev"
        else -> null
    }
    if (profile != null) {
        System.setProperty("app.env", profile)
    }
    SyncLog.phase("Connect to the catalog database")
    val complete = IndexingService(
        refreshMetadata = "--refresh-metadata" in args,
        dryRun = "--dry-run" in args,
        allowLargeDeletions = "--allow-large-deletions" in args
    ).invoke()
    exitProcess(if (complete) 0 else 2)
}