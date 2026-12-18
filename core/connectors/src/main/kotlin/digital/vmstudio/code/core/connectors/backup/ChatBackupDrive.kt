package digital.vmstudio.code.core.connectors.backup

import digital.vmstudio.code.core.common.result.getOrThrow
import digital.vmstudio.code.core.connectors.drive.GoogleDriveFile
import digital.vmstudio.code.core.connectors.drive.GoogleDriveFileListResponse
import digital.vmstudio.code.core.network.http.RetryPolicy
import digital.vmstudio.code.core.network.http.VmHttpClient
import javax.inject.Inject
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.coroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class ChatBackupDrive @Inject constructor(private val http: VmHttpClient) {
    private val base = "https://www.googleapis.com/drive/v3"
    private val media = "application/json; charset=utf-8".toMediaType()

    private suspend fun execute(token: String, request: Request.Builder): String =
        http.execute(request.header("Authorization", "Bearer $token").build(), RetryPolicy.NONE).getOrThrow()

    suspend fun list(token: String, parent: String?, folders: Boolean = false): List<GoogleDriveFile> {
        val query = if (folders) {
            "trashed = false and mimeType = 'application/vnd.google-apps.folder' and appProperties has { key='xcodes' and value='chats-v1' }"
        } else {
            require(parent?.matches(Regex("[A-Za-z0-9_-]+")) == true)
            "trashed = false and '$parent' in parents and mimeType = 'application/json'"
        }
        val files = mutableListOf<GoogleDriveFile>()
        var page: String? = null
        val seen = mutableSetOf<String>()
        do {
            coroutineContext.ensureActive()
            val url = "$base/files".toHttpUrl().newBuilder().addQueryParameter("q", query)
                .addQueryParameter("pageSize", "100")
                .addQueryParameter("fields", "files(id,name,mimeType,size,modifiedTime),nextPageToken")
            page?.let { url.addQueryParameter("pageToken", it) }
            val body = execute(token, Request.Builder().url(url.build()))
            val response = snapshotJson.decodeFromString<GoogleDriveFileListResponse>(body)
            files += response.files
            require(files.size <= 10_000) { "Too many backup versions. Manage the Chat Backups folder in Drive." }
            page = response.nextPageToken?.takeIf(String::isNotBlank)
            require(page == null || seen.add(page)) { "Drive repeated a backup page." }
        } while (page != null)
        return files
    }

    suspend fun folder(token: String): GoogleDriveFile {
        list(token, null, folders = true).firstOrNull()?.let { return it }
        val metadata = """{"name":"X-Codes Chat Backups","mimeType":"application/vnd.google-apps.folder","appProperties":{"xcodes":"chats-v1"}}"""
        val body = execute(token, Request.Builder().url("$base/files?fields=id,name,mimeType")
            .post(metadata.toRequestBody(media)))
        return snapshotJson.decodeFromString(body)
    }

    suspend fun upload(token: String, folder: String, name: String, data: String): GoogleDriveFile {
        val metadata = buildJsonObject {
            put("name", name)
            put("mimeType", "application/json")
            put("parents", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(folder)) })
        }
        val body = MultipartBody.Builder().setType("multipart/related".toMediaType())
            .addPart(metadata.toString().toRequestBody(media))
            .addPart(data.toRequestBody(media)).build()
        val response = execute(token, Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,mimeType,size")
            .post(body))
        return snapshotJson.decodeFromString(response)
    }

    suspend fun read(token: String, file: GoogleDriveFile): String {
        require(file.sizeBytes in 1..MAX_SNAPSHOT_BYTES) { "Chat snapshot exceeds the 4 MB limit." }
        val encoded = java.net.URLEncoder.encode(file.id, "UTF-8")
        val body = execute(token, Request.Builder().url("$base/files/$encoded?alt=media"))
        require(body.toByteArray().size <= MAX_SNAPSHOT_BYTES)
        return body
    }

    companion object {
        const val MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024
    }
}
