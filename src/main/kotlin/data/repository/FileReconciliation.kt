package zechs.zplex.sync.data.repository

import com.google.api.services.drive.model.File
import zechs.zplex.sync.data.model.DriveFile
import zechs.zplex.sync.utils.SyncLog

internal data class FileReconciliation<T>(
    val newFiles: List<T>,
    val modifiedFiles: List<File>,
    val missingFiles: List<DriveFile>,
    val existingCount: Int
) {
    val requiresConfirmation: Boolean
        get() = missingFiles.isNotEmpty() &&
            (missingFiles.size == existingCount || missingFiles.size >= 100 ||
                (missingFiles.size >= 10 && missingFiles.size * 4L >= existingCount))

    fun printSummary(library: String, showFiles: Boolean, asFile: (T) -> File) {
        SyncLog.status("$library file plan: ${newFiles.size} to insert, ${modifiedFiles.size} to update, ${missingFiles.size} to delete")
        if (showFiles) {
            newFiles.forEach { println("  INSERT ${asFile(it).name} (${asFile(it).id})") }
            modifiedFiles.forEach { println("  UPDATE ${it.name} (${it.id})") }
            missingFiles.forEach { println("  DELETE ${it.name} (${it.id})") }
        }
    }

    companion object {
        fun <T> plan(remoteFiles: List<T>, databaseFiles: List<DriveFile>, asFile: (T) -> File): FileReconciliation<T> {
            val existing = databaseFiles.associateBy { it.id }
            val remoteById = remoteFiles.associateBy { asFile(it).id }
            val newFiles = remoteById.filterKeys { it !in existing }.values.toList()
            val modifiedFiles = remoteById.values.map(asFile).filter { file ->
                existing[file.id]?.let { it.modifiedTime != file.modifiedTime.value } == true
            }
            return FileReconciliation(newFiles, modifiedFiles, existing.values.filter { it.id !in remoteById }, existing.size)
        }
    }
}
