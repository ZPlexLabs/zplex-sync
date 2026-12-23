package zechs.zplex.sync

import zechs.zplex.sync.data.repository.IndexingService
import zechs.zplex.sync.utils.SyncLog
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val refreshMetadata = "--refresh-metadata" in args
    val dryRun = "--dry-run" in args
    SyncLog.init(
        verbose = "--verbose" in args,
        mode = when {
            dryRun -> "dry-run"
            refreshMetadata -> "refresh"
            else -> "index"
        }
    )
    if ("--dev" in args) System.setProperty("app.env", "dev")
    SyncLog.phase("Connect to the catalog database")
    IndexingService(
        refreshMetadata = refreshMetadata,
        dryRun = dryRun,
        allowLargeDeletions = "--allow-large-deletions" in args
    ).invoke()
    SyncLog.finish()
    exitProcess(0)
}
