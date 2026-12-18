package digital.vmstudio.code.core.connectors.drive

import digital.vmstudio.code.core.common.result.VmResult
import digital.vmstudio.code.core.common.result.flatMap
import digital.vmstudio.code.core.common.result.vmCatching
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Client for Google Drive REST API v3.
 * Supports listing files, uploading project archives/backups, and downloading.
 */
@Singleton
class GoogleDriveClient @Inject constructor(
    private val httpClient: VmHttpClient,
    private val json: Json,
) {

    suspend fun listFiles(
        accessToken: String,
        query: String? = null,
        pageSize: Int = 30,
        maxFiles: Int = 100,
    ): VmResult<List<GoogleDriveFile>> {
        val files = mutableListOf<GoogleDriveFile>()
        var pageToken: String? = null
        var pageCount = 0

        do {
            pageCount++
            when (val result = listFilePage(accessToken, query, pageSize, pageToken)) {
                is VmResult.Failure -> return result
                is VmResult.Success -> {
                    files += result.value.files
                    pageToken = result.value.nextPageToken
                }
            }
        } while (pageToken != null && files.size < maxFiles && pageCount < 10)

        return VmResult.Success(if (files.size > maxFiles) files.take(maxFiles) else files)
    }

    /**
     * Lists files and folders inside a specific Google Drive folder (defaults to root).
     */
    suspend fun listFolder(
        accessToken: String,
        folderId: String? = null,
        pageSize: Int = 50,
    ): VmResult<List<GoogleDriveFile>> {
        return listFiles(accessToken = accessToken, query = folderQuery(folderId), pageSize = pageSize, maxFiles = 150)
    }

    suspend fun listFolderPage(
        accessToken: String,
        folderId: String?,
        pageToken: String? = null,
    ): VmResult<GoogleDriveFileListResponse> = listFilePage(accessToken, folderQuery(folderId), 50, pageToken)

    private fun folderQuery(folderId: String?): String =
        "'${folderId?.takeUnless { it.isBlank() || it.equals("root", ignoreCase = true) } ?: "root"}' in parents and trashed = false"

    suspend fun browse(
        accessToken: String,
        collection: DriveCollection,
        folderId: String?,
        search: String,
        pageToken: String?,
    ): VmResult<GoogleDriveFileListResponse> = listFilePage(
        accessToken, collection.query(folderId, search), 50, pageToken,
        if (folderId != null || collection == DriveCollection.FILES) "folder,name_natural" else "modifiedTime desc",
    )

    suspend fun createItem(
        accessToken: String, name: String, parentId: String?, spreadsheet: Boolean,
    ): VmResult<GoogleDriveFile> {
        val metadata = buildJsonObject {
            put("name", name.trim())
            put("mimeType", if (spreadsheet) "application/vnd.google-apps.spreadsheet" else "application/vnd.google-apps.folder")
            parentId?.let { put("parents", buildJsonArray { add(it) }) }
        }
        val request = Request.Builder()
            .url("$DRIVE_API_BASE/files?fields=id,name,mimeType,modifiedTime")
            .header("Authorization", "Bearer $accessToken")
            .post(metadata.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return httpClient.execute(request, RetryPolicy.NONE).flatMap { body ->
            vmCatching { json.decodeFromString<GoogleDriveFile>(body) }
        }
    }

    private suspend fun listFilePage(
        accessToken: String,
        query: String?,
        pageSize: Int,
        pageToken: String?,
        order: String = "folder,name_natural",
    ): VmResult<GoogleDriveFileListResponse> {
        val queryParams = buildList {
            add("pageSize=$pageSize")
            add("orderBy=" + URLEncoder.encode(order, "UTF-8"))
            add("fields=nextPageToken,files(id,name,mimeType,size,modifiedTime)")
            query?.let { add("q=${URLEncoder.encode(it, "UTF-8")}") }
            pageToken?.let { add("pageToken=${URLEncoder.encode(it, "UTF-8")}") }
        }.joinToString("&")
        val request = Request.Builder()
            .url("$DRIVE_API_BASE/files?$queryParams")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return httpClient.execute(request, RetryPolicy()).flatMap { body ->
            vmCatching { json.decodeFromString<GoogleDriveFileListResponse>(body) }
        }
    }

    /**
     * Exports a Google Doc as plain text / Markdown or a Google Sheet as CSV.
     */
    suspend fun exportGoogleDocOrSheet(
        accessToken: String,
        fileId: String,
        mimeType: String,
    ): VmResult<String> {
        val exportMime = when {
            mimeType.contains("spreadsheet") -> "text/csv"
            mimeType.contains("document") -> "text/plain"
            mimeType.contains("presentation") -> "text/plain"
            else -> "text/plain"
        }
        val encodedFileId = URLEncoder.encode(fileId, "UTF-8")
        val encodedExport = URLEncoder.encode(exportMime, "UTF-8")
        val url = "$DRIVE_API_BASE/files/$encodedFileId/export?mimeType=$encodedExport"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return httpClient.execute(request, RetryPolicy())
    }

    suspend fun uploadFile(
        accessToken: String,
        filename: String,
        mimeType: String,
        content: ByteArray,
        parentFolderId: String? = null,
    ): VmResult<GoogleDriveFile> {
        return uploadFile(
            accessToken,
            filename,
            mimeType,
            content.toRequestBody(mimeType.toMediaType()),
            parentFolderId,
        )
    }

    suspend fun uploadFile(
        accessToken: String,
        filename: String,
        mimeType: String,
        file: java.io.File,
        parentFolderId: String? = null,
    ): VmResult<GoogleDriveFile> {
        return uploadFile(accessToken, filename, mimeType, file.asRequestBody(mimeType.toMediaType()), parentFolderId)
    }

    private suspend fun uploadFile(
        accessToken: String,
        filename: String,
        mimeType: String,
        fileBody: okhttp3.RequestBody,
        parentFolderId: String? = null,
    ): VmResult<GoogleDriveFile> {
        val metadataJson = buildJsonObject {
            put("name", filename)
            put("mimeType", mimeType)
            parentFolderId?.let { parent -> put("parents", buildJsonArray { add(parent) }) }
        }.toString()

        val relatedType = "multipart/related".toMediaType()
        val requestBody = MultipartBody.Builder()
            .setType(relatedType)
            .addPart(metadataJson.toRequestBody("application/json; charset=UTF-8".toMediaType()))
            .addPart(fileBody)
            .build()

        val request = Request.Builder()
            .url("$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=id,name,mimeType,size,modifiedTime")
            .addHeader("Authorization", "Bearer $accessToken")
            .post(requestBody)
            .build()

        return httpClient.execute(request, RetryPolicy(maxAttempts = 2))
            .flatMap { body ->
                vmCatching {
                    json.decodeFromString<GoogleDriveFile>(body)
                }
            }
    }

    suspend fun downloadFile(
        accessToken: String,
        fileId: String,
    ): VmResult<String> {
        val encodedFileId = URLEncoder.encode(fileId, "UTF-8")
        val url = "$DRIVE_API_BASE/files/$encodedFileId?alt=media"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()

        return httpClient.execute(request, RetryPolicy())
    }

    suspend fun downloadFileTo(
        accessToken: String,
        fileId: String,
        destination: java.io.File,
    ): VmResult<java.io.File> {
        val encodedFileId = URLEncoder.encode(fileId, "UTF-8")
        val url = "$DRIVE_API_BASE/files/$encodedFileId?alt=media"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return httpClient.download(request, destination)
    }

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
    }
}



