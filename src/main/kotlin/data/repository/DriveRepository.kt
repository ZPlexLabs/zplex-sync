package zechs.zplex.sync.data.repository

import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import zechs.zplex.sync.data.model.DrivePathFile
import zechs.zplex.sync.data.remote.DriveApi
import zechs.zplex.sync.utils.DriveApiQueryBuilder

class DriveRepository(
    driveService: () -> Drive,
    maxConcurrentRequests: Int = 100
) : DriveApi {
    private val drive by lazy(driveService)
    private val requests = Semaphore(maxConcurrentRequests)

    override fun getAllFilesRecursively(folderId: String): List<DrivePathFile> = runBlocking {
        getAllFilesRecursive(folderId, "")
    }

    private suspend fun getAllFilesRecursive(folderId: String, parentPath: String): List<DrivePathFile> = coroutineScope {
        val (folders, files) = listFiles(folderId, false).partition { it.mimeType == FOLDER_MIME_TYPE }
        files.map { DrivePathFile(parentPath + it.name, it) } +
            folders.map { folder ->
                async { getAllFilesRecursive(folder.id, "$parentPath${folder.name}/") }
            }.awaitAll().flatten()
    }

    override fun getFiles(
        folderId: String,
        foldersOnly: Boolean
    ): List<File> = runBlocking { listFiles(folderId, foldersOnly) }

    private suspend fun listFiles(folderId: String, foldersOnly: Boolean): List<File> {
        val query = DriveApiQueryBuilder()
            .inParents(folderId)
            .trashed(false)
            .also { if (foldersOnly) it.mimeTypeEquals(FOLDER_MIME_TYPE) }
            .build()

        val files = mutableListOf<File>()
        var pageToken: String? = null
        do {
            val response = requests.withPermit {
                withContext(Dispatchers.IO) {
                    drive.files().list()
                        .setPageSize(1000)
                        .setQ(query)
                        .setPageToken(pageToken)
                        .setFields("nextPageToken, incompleteSearch, files(id, name, size, mimeType, modifiedTime)")
                        .execute()
                }
            }
            check(response.incompleteSearch != true) { "Google Drive returned an incomplete listing for folder $folderId" }
            files.addAll(response.files.orEmpty())
            pageToken = response.nextPageToken
        } while (pageToken != null)

        return files.sortedBy { it.name }
    }

    private companion object {
        const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
    }
}