package com.nova.ai.core

import org.json.JSONObject
import android.util.Base64
import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

data class PendingDeviceAction(
    val action: String,
    val title: String,
    val reason: String,
    val packageName: String? = null,
    val url: String? = null,
    val settingsPage: String? = null
)

data class AgentReply(
    val answer: String,
    val steps: List<String> = emptyList(),
    val previewUrl: String? = null,
    val pendingAction: PendingDeviceAction? = null
)

data class NovaProject(
    val id: String,
    val name: String,
    val createdAt: String = "",
    val updatedAt: String = ""
)

data class ProjectEntry(
    val name: String,
    val path: String,
    val kind: String,
    val bytes: Long = 0L,
    val editable: Boolean = false
)

data class ProjectFile(
    val path: String,
    val content: String,
    val bytes: Long
)

data class ProjectFileVersion(
    val id: Long,
    val path: String,
    val bytes: Long,
    val sha256: String,
    val source: String,
    val createdAt: String
)

data class ProjectFileRestoreResult(
    val path: String,
    val bytes: Long,
    val restoredVersionId: Long
)

data class ProjectDiffLine(
    val kind: String,
    val text: String,
    val oldLine: Int?,
    val newLine: Int?
)

data class ProjectFileDiff(
    val path: String,
    val fromLabel: String,
    val toLabel: String,
    val additions: Int,
    val deletions: Int,
    val identical: Boolean,
    val newlineChanged: Boolean,
    val lineEndingsChanged: Boolean,
    val truncated: Boolean,
    val lines: List<ProjectDiffLine>
)

class NovaApi {
    fun listProjects(
        baseUrl: String,
        token: String,
        currentProjectId: String,
        currentProjectName: String = "مشروعي الحالي"
    ): List<NovaProject> {
        requireValidProjectId(currentProjectId)
        val query = URLEncoder.encode(currentProjectId, "UTF-8")
        val nameQuery = URLEncoder.encode(currentProjectName.take(80), "UTF-8")
        val json = requestJson(
            baseUrl, token, "GET", "/v1/projects?current_project_id=$query&current_project_name=$nameQuery", null
        )
        val array = json.optJSONArray("projects") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (!id.matches(Regex("[a-fA-F0-9-]{16,64}"))) continue
                add(NovaProject(
                    id = id,
                    name = item.optString("name", "مشروع بدون اسم"),
                    createdAt = item.optString("created_at"),
                    updatedAt = item.optString("updated_at")
                ))
            }
        }
    }

    fun createProject(baseUrl: String, token: String, name: String): NovaProject {
        require(name.trim().isNotEmpty() && name.trim().length <= 80) { "اسم المشروع غير صالح." }
        val json = requestJson(
            baseUrl, token, "POST", "/v1/projects", JSONObject().put("name", name.trim())
        )
        return json.optJSONObject("project")?.let { parseProject(it) }
            ?: throw IllegalStateException("لم يرجع الخادم بيانات المشروع الجديد.")
    }

    fun renameProject(baseUrl: String, token: String, projectId: String, name: String): NovaProject {
        requireValidProjectId(projectId)
        require(name.trim().isNotEmpty() && name.trim().length <= 80) { "اسم المشروع غير صالح." }
        val json = requestJson(
            baseUrl, token, "POST", "/v1/projects/${Uri.encode(projectId)}/rename",
            JSONObject().put("name", name.trim())
        )
        return json.optJSONObject("project")?.let { parseProject(it) }
            ?: throw IllegalStateException("لم يرجع الخادم بيانات المشروع.")
    }

    fun listProjectFiles(baseUrl: String, token: String, projectId: String, directory: String): List<ProjectEntry> {
        requireValidProjectId(projectId)
        val query = URLEncoder.encode(directory, "UTF-8")
        val json = requestJson(
            baseUrl, token, "GET", "/v1/projects/${Uri.encode(projectId)}/files?directory=$query", null
        )
        val array = json.optJSONArray("entries") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val path = item.optString("path")
                val kind = item.optString("kind")
                if (path.isBlank() || kind !in setOf("file", "directory")) continue
                add(ProjectEntry(
                    name = item.optString("name", path.substringAfterLast('/')),
                    path = path,
                    kind = kind,
                    bytes = item.optLong("bytes", 0L),
                    editable = item.optBoolean("editable", false)
                ))
            }
        }
    }

    fun readProjectFile(baseUrl: String, token: String, projectId: String, path: String): ProjectFile {
        requireValidProjectId(projectId)
        val query = URLEncoder.encode(path, "UTF-8")
        val json = requestJson(
            baseUrl, token, "GET", "/v1/projects/${Uri.encode(projectId)}/file?path=$query", null
        )
        return ProjectFile(json.optString("path", path), json.optString("content"), json.optLong("bytes", 0L))
    }

    fun writeProjectFile(baseUrl: String, token: String, projectId: String, path: String, content: String): Long {
        requireValidProjectId(projectId)
        require(path.isNotBlank() && path.length <= 240) { "مسار الملف غير صالح." }
        require(content.toByteArray(StandardCharsets.UTF_8).size <= 512_000) { "الملف أكبر من 512 KB." }
        val json = requestJson(
            baseUrl, token, "PUT", "/v1/projects/${Uri.encode(projectId)}/file",
            JSONObject().put("path", path).put("content", content)
        )
        if (!json.optBoolean("ok")) throw IllegalStateException("لم يتم حفظ الملف.")
        return json.optLong("bytes", content.toByteArray(StandardCharsets.UTF_8).size.toLong())
    }

    fun listProjectFileVersions(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String
    ): List<ProjectFileVersion> {
        requireValidProjectId(projectId)
        require(path.isNotBlank() && path.length <= 240) { "مسار الملف غير صالح." }
        val query = URLEncoder.encode(path, "UTF-8")
        val json = requestJson(
            baseUrl, token, "GET", "/v1/projects/${Uri.encode(projectId)}/file-versions?path=$query", null
        )
        val array = json.optJSONArray("versions") ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optLong("id", -1L)
                val versionPath = item.optString("relative_path", path)
                if (id <= 0L || versionPath != path) continue
                add(ProjectFileVersion(
                    id = id,
                    path = versionPath,
                    bytes = item.optLong("byte_size", 0L),
                    sha256 = item.optString("sha256"),
                    source = item.optString("source"),
                    createdAt = item.optString("created_at")
                ))
            }
        }
    }

    fun compareProjectFileVersions(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String,
        fromVersionId: Long,
        toVersionId: Long? = null
    ): ProjectFileDiff {
        requireValidProjectId(projectId)
        require(path.isNotBlank() && path.length <= 240) { "مسار الملف غير صالح." }
        require(fromVersionId > 0L) { "النسخة الأساسية غير صالحة." }
        require(toVersionId == null || toVersionId > 0L) { "النسخة المقارنة غير صالحة." }
        val query = buildString {
            append("path=").append(URLEncoder.encode(path, "UTF-8"))
            append("&from_version_id=").append(fromVersionId)
            if (toVersionId != null) append("&to_version_id=").append(toVersionId)
        }
        val json = requestJson(
            baseUrl, token, "GET", "/v1/projects/${Uri.encode(projectId)}/file-diff?$query", null
        )
        val rows = json.optJSONArray("lines")
        val diffLines = buildList {
            if (rows != null) for (index in 0 until rows.length()) {
                val item = rows.optJSONObject(index) ?: continue
                val kind = item.optString("kind")
                if (kind !in setOf("add", "remove", "context", "meta")) continue
                val oldLine = if (item.isNull("old_line")) null else item.optInt("old_line")
                val newLine = if (item.isNull("new_line")) null else item.optInt("new_line")
                add(ProjectDiffLine(kind, item.optString("text"), oldLine, newLine))
            }
        }
        val from = json.optJSONObject("from_version")
        val to = json.optJSONObject("to_version")
        return ProjectFileDiff(
            path = json.optString("path", path),
            fromLabel = from?.optString("label", "النسخة الأساسية") ?: "النسخة الأساسية",
            toLabel = to?.optString("label", "النسخة المقارنة") ?: "النسخة المقارنة",
            additions = json.optInt("additions", 0),
            deletions = json.optInt("deletions", 0),
            identical = json.optBoolean("identical", false),
            newlineChanged = json.optBoolean("newline_changed", false),
            lineEndingsChanged = json.optBoolean("line_endings_changed", false),
            truncated = json.optBoolean("truncated", false),
            lines = diffLines
        )
    }

    fun restoreProjectFileVersion(
        baseUrl: String,
        token: String,
        projectId: String,
        versionId: Long
    ): ProjectFileRestoreResult {
        requireValidProjectId(projectId)
        require(versionId > 0L) { "رقم النسخة غير صالح." }
        val json = requestJson(
            baseUrl, token, "POST", "/v1/projects/${Uri.encode(projectId)}/restore-version",
            JSONObject().put("version_id", versionId)
        )
        if (!json.optBoolean("ok")) throw IllegalStateException("لم تتم استعادة النسخة.")
        return ProjectFileRestoreResult(
            path = json.optString("path"),
            bytes = json.optLong("bytes"),
            restoredVersionId = json.optLong("restored_version_id", versionId)
        )
    }

    private fun parseProject(item: JSONObject) = NovaProject(
        id = item.optString("id"),
        name = item.optString("name", "مشروع بدون اسم"),
        createdAt = item.optString("created_at"),
        updatedAt = item.optString("updated_at")
    )

    private fun requestJson(
        baseUrl: String,
        token: String,
        method: String,
        route: String,
        body: JSONObject?
    ): JSONObject {
        val base = validateBackendBase(baseUrl)
        val connection = (URL(base + route).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Nova-Token", token)
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try { JSONObject(text).optString("detail", text) } catch (_: Exception) { text }
                throw IllegalStateException("HTTP $code: ${detail.take(400)}")
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun requireValidProjectId(projectId: String) {
        require(projectId.matches(Regex("[a-fA-F0-9-]{16,64}"))) { "معرف المشروع غير صالح." }
    }

    fun send(baseUrl: String, token: String, conversationId: String, projectId: String, message: String): AgentReply {
        val base = validateBackendBase(baseUrl)
        val connection = (URL("$base/v1/chat").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 120_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Nova-Token", token)
        }
        try {
            val body = JSONObject()
                .put("conversation_id", conversationId)
                .put("project_id", projectId)
                .put("message", message)
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try { JSONObject(response).optString("detail", response) } catch (_: Exception) { response }
                throw IllegalStateException("Server returned HTTP $code: ${detail.take(500)}")
            }
            val json = JSONObject(response)
            val steps = buildList {
                val array = json.optJSONArray("steps") ?: return@buildList
                for (index in 0 until array.length()) add(array.optString(index))
            }
            val pendingJson = json.optJSONObject("pending_action")
            val pendingAction = pendingJson?.let { item ->
                PendingDeviceAction(
                    action = item.optString("action"),
                    title = item.optString("title"),
                    reason = item.optString("reason"),
                    packageName = item.optString("package_name").takeIf { it.isNotBlank() && it != "null" },
                    url = item.optString("url").takeIf { it.isNotBlank() && it != "null" },
                    settingsPage = item.optString("settings_page").takeIf { it.isNotBlank() && it != "null" }
                )
            }
            return AgentReply(
                answer = json.optString("answer", "لم يرجع الخادم ردًا."),
                steps = steps,
                previewUrl = json.optString("preview_url").takeIf { it.isNotBlank() && it != "null" },
                pendingAction = pendingAction
            )
        } finally {
            connection.disconnect()
        }
    }


    fun observeScreen(baseUrl: String, token: String, jpegBytes: ByteArray, question: String): String {
        require(jpegBytes.isNotEmpty() && jpegBytes.size <= 2_000_000) { "Screen image must be between 1 byte and 2 MB" }
        val base = validateBackendBase(baseUrl)
        val connection = (URL("$base/v1/observe").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 90_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Nova-Token", token)
        }
        try {
            val body = JSONObject()
                .put("image_base64", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                .put("question", question.take(1500))
                .toString()
            connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try { JSONObject(response).optString("detail", response) } catch (_: Exception) { response }
                throw IllegalStateException("Screen analysis failed (HTTP $code): ${detail.take(400)}")
            }
            return JSONObject(response).optString("answer", "لم يرجع خادم NOVA تحليلًا.")
        } finally {
            connection.disconnect()
        }
    }

    fun uploadImageAsset(
        baseUrl: String,
        token: String,
        projectId: String,
        relativePath: String,
        contentType: String,
        bytes: ByteArray
    ): String {
        require(bytes.isNotEmpty() && bytes.size <= 5_000_000) { "Image must be between 1 byte and 5 MB" }
        val allowedTypes = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
        require(contentType.lowercase() in allowedTypes) { "Only PNG, JPEG, WebP, and GIF images are supported" }
        require(projectId.matches(Regex("[a-fA-F0-9-]{16,64}"))) { "Invalid project identifier" }
        require(relativePath.startsWith("assets/") && relativePath.split('/').all {
            it.isNotBlank() && it != "." && it != ".." && it.matches(Regex("[A-Za-z0-9._-]{1,100}"))
        }) { "Invalid asset path" }
        val expectedExtension = when (contentType.lowercase()) {
            "image/png" -> ".png"
            "image/jpeg" -> if (relativePath.lowercase().endsWith(".jpeg")) ".jpeg" else ".jpg"
            "image/webp" -> ".webp"
            "image/gif" -> ".gif"
            else -> throw IllegalArgumentException("Unsupported image type")
        }
        require(relativePath.lowercase().endsWith(expectedExtension)) { "File extension does not match image type" }
        val base = validateBackendBase(baseUrl)
        val encodedPath = relativePath.split('/').joinToString("/") { Uri.encode(it) }
        val connection = (URL("$base/v1/projects/${Uri.encode(projectId)}/assets/$encodedPath").openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 15_000
            readTimeout = 60_000
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("Content-Type", contentType.lowercase())
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Nova-Token", token)
        }
        try {
            connection.outputStream.use { it.write(bytes) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = try { JSONObject(response).optString("detail", response) } catch (_: Exception) { response }
                throw IllegalStateException("Image upload failed (HTTP $code): ${detail.take(400)}")
            }
            val json = JSONObject(response)
            return json.optString("asset_path", relativePath)
        } finally {
            connection.disconnect()
        }
    }

    fun downloadProjectArchive(baseUrl: String, token: String, projectId: String): ByteArray {
        require(projectId.matches(Regex("[a-fA-F0-9-]{16,64}"))) { "Invalid project identifier" }
        val base = validateBackendBase(baseUrl)
        val connection = (URL("$base/v1/projects/${Uri.encode(projectId)}/export.zip").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Accept", "application/zip")
            setRequestProperty("X-Nova-Token", token)
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                val error = connection.errorStream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
                val detail = try { JSONObject(error).optString("detail", error) } catch (_: Exception) { error }
                throw IllegalStateException("Project export failed (HTTP $code): ${detail.take(400)}")
            }
            val contentType = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
            require(contentType == "application/zip") { "الخادم لم يُرجع ملف ZIP صالح النوع." }
            require(connection.contentLengthLong <= 25_000_000L || connection.contentLengthLong == -1L) {
                "ملف المشروع المضغوط أكبر من 25 MB."
            }
            val output = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(output.size().toLong() + count <= 25_000_000L) { "ملف المشروع المضغوط أكبر من 25 MB." }
                    output.write(buffer, 0, count)
                }
            }
            val archive = output.toByteArray()
            require(archive.size >= 4 && archive[0] == 0x50.toByte() && archive[1] == 0x4b.toByte()) {
                "بيانات التصدير لا تبدو كملف ZIP صالح."
            }
            return archive
        } finally {
            connection.disconnect()
        }
    }

    private fun validateBackendBase(raw: String): String {
        val base = raw.trim().trimEnd('/')
        val uri = Uri.parse(base)
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase()
        val localHttp = scheme == "http" && (host == "127.0.0.1" || host == "10.0.2.2")
        val secureRemote = scheme == "https" && !host.isNullOrBlank()
        require((localHttp || secureRemote) && uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "استخدم HTTPS للخادم البعيد، أو HTTP على 127.0.0.1 / 10.0.2.2 للتطوير المحلي فقط."
        }
        return base
    }

    fun ping(baseUrl: String, token: String): String {
        val base = validateBackendBase(baseUrl)
        val connection = (URL("$base/health").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("X-Nova-Token", token)
        }
        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("Health check failed: HTTP $code")
            return JSONObject(text).optString("status", "ok")
        } finally { connection.disconnect() }
    }
}
