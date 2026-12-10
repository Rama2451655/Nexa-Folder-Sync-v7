package com.triovision.foldersync

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class FolderState { EXISTS, MISSING, IS_FILE }

data class RemoteImageItem(
    val id: String,
    val name: String,
    val folderPath: String,
    val fullPath: String,
    val size: Long,
    val hash: String
)

data class RemoteTarget(
    val drivePrefix: String,
    val baseItemId: String?,
    val basePath: String,
    val displayLabel: String
) {
    fun itemUrl(relPath: String): String {
        val clean = relPath.trim('/')
        return if (baseItemId != null) {
            if (clean.isEmpty()) "$drivePrefix/items/$baseItemId"
            else "$drivePrefix/items/$baseItemId:/${encodeSegments(clean)}"
        } else {
            val full = joinPath(basePath, clean)
            if (full.isEmpty()) "$drivePrefix/root"
            else "$drivePrefix/root:/${encodeSegments(full)}"
        }
    }

    fun childrenUrl(relPath: String): String {
        val clean = relPath.trim('/')
        return if (baseItemId != null) {
            if (clean.isEmpty()) "$drivePrefix/items/$baseItemId/children"
            else "$drivePrefix/items/$baseItemId:/${encodeSegments(clean)}:/children"
        } else {
            val full = joinPath(basePath, clean)
            if (full.isEmpty()) "$drivePrefix/root/children"
            else "$drivePrefix/root:/${encodeSegments(full)}:/children"
        }
    }

    companion object {
        private fun encodeSegments(p: String): String =
            p.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
    }
}

class GraphException(message: String) : IOException(message)

/**
 * Talks to Microsoft Graph (OneDrive & Shared Folders). Files stream straight from the phone to
 * OneDrive/SharePoint - nothing is copied or cached locally.
 */
class GraphClient(private val http: OkHttpClient, private val auth: AuthManager, private val store: TokenStore) {

    companion object {
        private const val BASE = "https://graph.microsoft.com/v1.0"
        const val TINY_LIMIT = 8_000_000L
        const val SIMPLE_LIMIT = 60_000_000L
        private const val CHUNK = 320 * 1024 * 50
        private const val MAX_RETRIES = 5
        private val OCTET = "application/octet-stream".toMediaType()
        private val JSON = "application/json".toMediaType()
    }

    private val shareCache = ConcurrentHashMap<String, RemoteTarget>()

    suspend fun resolveTarget(rawDest: String): RemoteTarget = withContext(Dispatchers.IO) {
        val trimmed = rawDest.trim()
        if (isSharingUrl(trimmed)) {
            shareCache[trimmed]?.let { return@withContext it }
            val shareId = encodeSharingUrl(trimmed)
            val resolved = execute { t ->
                Request.Builder()
                    .url("$BASE/shares/$shareId/driveItem?\$select=id,name,parentReference")
                    .header("Authorization", "Bearer $t")
                    .build()
            }.use { r ->
                if (!r.isSuccessful) throw GraphException("Shared link error: ${errorOf(r)}")
                val j = JSONObject(r.body!!.string())
                val itemId = j.getString("id")
                val name = j.optString("name", "Shared Folder")
                val driveId = j.optJSONObject("parentReference")?.optString("driveId").orEmpty()
                if (driveId.isEmpty()) throw GraphException("Could not determine driveId for shared folder.")
                RemoteTarget(
                    drivePrefix = "/drives/$driveId",
                    baseItemId = itemId,
                    basePath = "",
                    displayLabel = "Shared/$name"
                )
            }
            shareCache[trimmed] = resolved
            return@withContext resolved
        }

        val clean = normalizeRemotePath(trimmed)
        val parts = clean.split('/').filter { it.isNotEmpty() }

        if (parts.size >= 2 && parts[0].equals("users", ignoreCase = true) && parts[1].contains("@")) {
            val upn = parts[1]
            val sub = parts.drop(2).joinToString("/")
            return@withContext RemoteTarget(
                drivePrefix = "/users/${Uri.encode(upn)}/drive",
                baseItemId = null,
                basePath = sub,
                displayLabel = if (sub.isEmpty()) "OneDrive ($upn)" else "OneDrive ($upn)/$sub"
            )
        }

        if (parts.size >= 4 && parts[0].equals("drives", ignoreCase = true) && parts[2].equals("items", ignoreCase = true)) {
            val driveId = parts[1]
            val itemId = parts[3]
            val sub = parts.drop(4).joinToString("/")
            return@withContext RemoteTarget(
                drivePrefix = "/drives/$driveId",
                baseItemId = itemId,
                basePath = sub,
                displayLabel = if (sub.isEmpty()) "Shared Drive" else "Shared Drive/$sub"
            )
        }

        if (auth.isServiceModeActive()) {
            val upn = store.serviceTargetUpn
            if (upn.isEmpty()) {
                throw GraphException("Paste a Shared Folder URL (https://...) or path like users/email@domain.com/Desktop/images.")
            }
            return@withContext RemoteTarget(
                drivePrefix = "/users/${Uri.encode(upn)}/drive",
                baseItemId = null,
                basePath = clean,
                displayLabel = if (clean.isEmpty()) "OneDrive ($upn)" else "OneDrive ($upn)/$clean"
            )
        }

        RemoteTarget(
            drivePrefix = "/me/drive",
            baseItemId = null,
            basePath = clean,
            displayLabel = if (clean.isEmpty()) "OneDrive (root)" else "OneDrive/$clean"
        )
    }

    suspend fun me(): String = withContext(Dispatchers.IO) {
        if (auth.isServiceModeActive()) {
            return@withContext "Service App (${store.serviceTargetUpn.ifEmpty { "Shared Links" }})"
        }
        execute { t -> Request.Builder().url("$BASE/me").header("Authorization", "Bearer $t").build() }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            val j = JSONObject(r.body!!.string())
            j.optString("displayName").ifEmpty { j.optString("userPrincipalName") }
        }
    }

    suspend fun checkFolder(rawDest: String): FolderState = withContext(Dispatchers.IO) {
        val target = resolveTarget(rawDest)
        val url = "$BASE${target.itemUrl("")}"
        execute { t -> Request.Builder().url(url).header("Authorization", "Bearer $t").build() }.use { r ->
            when {
                r.code == 404 -> FolderState.MISSING
                !r.isSuccessful -> throw GraphException(errorOf(r))
                JSONObject(r.body!!.string()).has("folder") -> FolderState.EXISTS
                else -> FolderState.IS_FILE
            }
        }
    }

    suspend fun ensureFolder(target: RemoteTarget, relPath: String) = withContext(Dispatchers.IO) {
        val clean = relPath.trim('/')
        if (clean.isEmpty()) return@withContext
        val parent = clean.substringBeforeLast('/', "")
        val name = clean.substringAfterLast('/')
        val url = "$BASE${target.childrenUrl(parent)}"
        val body = JSONObject().put("name", name).put("folder", JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail").toString().toRequestBody(JSON)
        execute { t -> Request.Builder().url(url).header("Authorization", "Bearer $t").post(body).build() }.use { r ->
            if (r.code != 409 && !r.isSuccessful) throw GraphException(errorOf(r))
        }
    }

    suspend fun ensureFolders(target: RemoteTarget, relPaths: List<String>) = withContext(Dispatchers.IO) {
        val valid = relPaths.map { it.trim('/') }.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return@withContext
        val reqs = JSONArray()
        valid.forEachIndexed { i, path ->
            val parent = path.substringBeforeLast('/', "")
            val name = path.substringAfterLast('/')
            val url = target.childrenUrl(parent)
            reqs.put(
                JSONObject().put("id", i.toString()).put("method", "POST").put("url", url)
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject().put("name", name).put("folder", JSONObject())
                            .put("@microsoft.graph.conflictBehavior", "fail")
                    )
            )
        }
        val body = JSONObject().put("requests", reqs).toString().toRequestBody(JSON)
        val retry = ArrayList<String>()
        execute { t -> Request.Builder().url("$BASE/\$batch").header("Authorization", "Bearer $t").post(body).build() }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            val resp = JSONObject(r.body!!.string()).getJSONArray("responses")
            for (i in 0 until resp.length()) {
                val o = resp.getJSONObject(i)
                val st = o.optInt("status")
                if (st in 200..299 || st == 409) continue
                val idx = o.optString("id").toIntOrNull() ?: continue
                if (idx in valid.indices) retry.add(valid[idx])
            }
        }
        for (p in retry) ensureFolder(target, p)
    }

    suspend fun listRemote(target: RemoteTarget, relDirPath: String): Map<String, Long>? = withContext(Dispatchers.IO) {
        val out = HashMap<String, Long>()
        val first = "$BASE${target.childrenUrl(relDirPath)}"
        var url: String? = "$first?\$select=name,size,file&\$top=999"
        while (url != null) {
            val u: String = url
            val next: String? = execute { t -> Request.Builder().url(u).header("Authorization", "Bearer $t").build() }.use { r ->
                if (r.code == 404) return@withContext emptyMap<String, Long>()
                if (!r.isSuccessful) return@withContext null
                val j = JSONObject(r.body!!.string())
                val arr = j.optJSONArray("value")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.has("file")) out[o.getString("name")] = o.optLong("size", -1L)
                    }
                }
                j.optString("@odata.nextLink").ifEmpty { null }
            }
            url = next
        }
        out
    }

    suspend fun scanImagesRecursive(
        rawRootDest: String,
        onProgress: (foldersScanned: Int, imagesFound: Int) -> Unit = { _, _ -> }
    ): List<RemoteImageItem> = withContext(Dispatchers.IO) {
        val target = resolveTarget(rawRootDest)
        val imageExts = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tif", "tiff", "dng", "raw")
        val results = ArrayList<RemoteImageItem>()
        val queue = ArrayDeque<String>()
        queue.add("")
        var foldersScanned = 0

        while (queue.isNotEmpty()) {
            val relDir = queue.removeFirst()
            foldersScanned++
            val first = "$BASE${target.childrenUrl(relDir)}"
            var url: String? = "$first?\$select=id,name,size,file,folder,parentReference&\$top=999"
            while (url != null) {
                val u: String = url
                val next: String? = execute { t -> Request.Builder().url(u).header("Authorization", "Bearer $t").build() }.use { r ->
                    if (r.code == 404) throw GraphException("Folder not found: ${target.displayLabel}")
                    if (!r.isSuccessful) throw GraphException(errorOf(r))
                    val j = JSONObject(r.body!!.string())
                    val arr = j.optJSONArray("value")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val name = o.optString("name")
                            if (name.isEmpty()) continue
                            val childRel = joinPath(relDir, name)
                            if (o.has("folder")) {
                                queue.add(childRel)
                            } else if (o.has("file")) {
                                val ext = name.substringAfterLast('.', "").lowercase()
                                val fileObj = o.optJSONObject("file")
                                val mime = fileObj?.optString("mimeType").orEmpty()
                                if (ext in imageExts || mime.startsWith("image/")) {
                                    val hashes = fileObj?.optJSONObject("hashes")
                                    val hash = hashes?.optString("quickXorHash").orEmpty()
                                        .ifEmpty { hashes?.optString("sha256Hash").orEmpty() }
                                        .ifEmpty { hashes?.optString("sha1Hash").orEmpty() }
                                    val itemDriveId = o.optJSONObject("parentReference")?.optString("driveId").orEmpty()
                                    val encodedId = if (itemDriveId.isNotEmpty()) "$itemDriveId|${o.getString("id")}" else o.getString("id")
                                    val folderDisp = if (relDir.isEmpty()) target.displayLabel else "${target.displayLabel}/$relDir"
                                    results.add(
                                        RemoteImageItem(
                                            id = encodedId,
                                            name = name,
                                            folderPath = folderDisp,
                                            fullPath = "$folderDisp/$name",
                                            size = o.optLong("size", 0L),
                                            hash = hash
                                        )
                                    )
                                }
                            }
                        }
                    }
                    j.optString("@odata.nextLink").ifEmpty { null }
                }
                url = next
            }
            onProgress(foldersScanned, results.size)
        }
        results
    }

    private fun itemEndpoint(encodedId: String): String {
        return if ('|' in encodedId) {
            val (driveId, itemId) = encodedId.split('|', limit = 2)
            "$BASE/drives/$driveId/items/$itemId"
        } else {
            "$BASE/me/drive/items/$encodedId"
        }
    }

    suspend fun fetchThumbnailBitmap(encodedId: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val baseItem = itemEndpoint(encodedId)
            execute { t ->
                Request.Builder()
                    .url("$baseItem/thumbnails/0/medium/content")
                    .header("Authorization", "Bearer $t")
                    .build()
            }.use { r ->
                if (!r.isSuccessful) return@withContext null
                val bytes = r.body?.bytes() ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun deleteItem(encodedId: String) = withContext(Dispatchers.IO) {
        val baseItem = itemEndpoint(encodedId)
        execute { t ->
            Request.Builder().url(baseItem).header("Authorization", "Bearer $t").delete().build()
        }.use { r ->
            if (!r.isSuccessful && r.code != 204 && r.code != 404) throw GraphException(errorOf(r))
        }
    }

    suspend fun uploadFile(
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        target: RemoteTarget,
        relPath: String,
        onBytes: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (size <= SIMPLE_LIMIT) uploadSmall(resolver, uri, size, target, relPath, onBytes)
        else uploadLarge(resolver, uri, size, target, relPath, onBytes)
    }

    private suspend fun uploadSmall(
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        target: RemoteTarget,
        relPath: String,
        onBytes: (Long) -> Unit
    ) {
        val url = "$BASE${target.itemUrl(relPath)}:/content?@microsoft.graph.conflictBehavior=replace"
        var counted = 0L
        execute { t ->
            Request.Builder().url(url).header("Authorization", "Bearer $t")
                .put(StreamBody(resolver, uri, size) { n ->
                    if (n < 0) { onBytes(-counted); counted = 0L } else { counted += n; onBytes(n) }
                }).build()
        }.use { r ->
            if (!r.isSuccessful) {
                onBytes(-counted)
                throw GraphException(errorOf(r))
            }
            verifyStored(r.body?.string().orEmpty(), size, relPath)
        }
    }

    private fun verifyStored(text: String, expected: Long, relPath: String) {
        val j = try { JSONObject(text) } catch (_: Exception) { throw GraphException("No confirmation from OneDrive for $relPath") }
        if (j.optString("id").isEmpty()) throw GraphException("OneDrive did not confirm $relPath")
        val got = j.optLong("size", -1L)
        if (got != expected) throw GraphException("Size mismatch for $relPath (sent $expected, OneDrive has $got)")
    }

    private suspend fun uploadLarge(
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        target: RemoteTarget,
        relPath: String,
        onBytes: (Long) -> Unit
    ) {
        val sessionBody = """{"item":{"@microsoft.graph.conflictBehavior":"replace"}}""".toRequestBody(JSON)
        val sessionUrl = "$BASE${target.itemUrl(relPath)}:/createUploadSession"
        val uploadUrl = execute { t ->
            Request.Builder().url(sessionUrl).header("Authorization", "Bearer $t").post(sessionBody).build()
        }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            JSONObject(r.body!!.string()).getString("uploadUrl")
        }

        try {
            val input = resolver.openInputStream(uri) ?: throw GraphException("Cannot open file")
            input.use { ins ->
                val buf = ByteArray(CHUNK)
                var offset = 0L
                while (offset < size) {
                    val len = minOf(CHUNK.toLong(), size - offset).toInt()
                    readFully(ins, buf, len)
                    val range = "bytes $offset-${offset + len - 1}/$size"
                    execute(authed = false) {
                        Request.Builder().url(uploadUrl).header("Content-Range", range)
                            .put(buf.toRequestBody(OCTET, 0, len)).build()
                    }.use { r ->
                        if (r.code != 200 && r.code != 201 && r.code != 202) throw GraphException(errorOf(r))
                        if (offset + len >= size) {
                            if (r.code == 202) throw GraphException("OneDrive did not finish $relPath")
                            verifyStored(r.body?.string().orEmpty(), size, relPath)
                        }
                    }
                    offset += len
                    onBytes(len.toLong())
                }
            }
        } catch (e: Throwable) {
            try { http.newCall(Request.Builder().url(uploadUrl).delete().build()).execute().close() } catch (_: Exception) {}
            throw e
        }
    }

    private suspend fun execute(authed: Boolean = true, build: (token: String?) -> Request): Response {
        var attempt = 0
        while (true) {
            val token = if (authed) auth.accessToken() else null
            val resp: Response = try {
                http.newCall(build(token)).await()
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) throw e
                attempt++
                delay(backoff(attempt))
                continue
            }
            if (authed && resp.code == 401 && attempt < MAX_RETRIES) {
                resp.close(); auth.forceRefresh(token); attempt++
                continue
            }
            if ((resp.code == 429 || resp.code in 500..599) && attempt < MAX_RETRIES) {
                val wait = resp.header("Retry-After")?.toLongOrNull()?.times(1000) ?: backoff(attempt + 1)
                resp.close(); attempt++
                delay(wait)
                continue
            }
            return resp
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response)
            }
        })
    }

    private fun backoff(n: Int): Long = minOf(30_000L, 1000L * (1L shl n))

    private fun errorOf(r: Response): String {
        val text = r.body?.string().orEmpty()
        val msg = try { JSONObject(text).getJSONObject("error").optString("message") } catch (_: Exception) { "" }
        return "HTTP ${r.code}: ${msg.ifEmpty { text.take(200) }}"
    }

    private fun readFully(ins: InputStream, buf: ByteArray, len: Int) {
        var read = 0
        while (read < len) {
            val n = ins.read(buf, read, len - read)
            if (n < 0) throw IOException("Unexpected end of file")
            read += n
        }
    }

    private class StreamBody(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val length: Long,
        private val progress: (Long) -> Unit
    ) : RequestBody() {
        override fun contentType() = OCTET
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            val ins = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            progress(-1L)
            ins.use { input ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    sink.write(buf, 0, n)
                    progress(n.toLong())
                }
            }
        }
    }
}
