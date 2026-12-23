package com.nova.ai.model

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stores GGUF files in app-private storage and verifies their SHA-256 before publishing.
 * A failed or cancelled transfer never replaces an existing model.
 */
class LocalModelStore(context: Context) {
    private val modelDirectory = File(context.filesDir, "models").apply {
        if (!exists() && !mkdirs()) error("تعذر إنشاء مجلد النماذج.")
    }

    data class ModelFile(val file: File, val sha256: String, val sizeBytes: Long)
    data class DownloadProgress(val downloadedBytes: Long, val totalBytes: Long?)

    /** Lists local GGUF files and calculates their current hashes; it does not assert publisher trust. */
    fun listModels(): List<ModelFile> = modelDirectory.listFiles()
        ?.filter { it.isFile && it.extension.equals("gguf", ignoreCase = true) }
        ?.mapNotNull { file ->
            runCatching { ModelFile(file, sha256(file), file.length()) }.getOrNull()
        }
        ?.sortedBy { it.file.name.lowercase(Locale.ROOT) }
        ?: emptyList()

    /**
     * Downloads only HTTPS URLs. expectedSha256 is mandatory and must be 64 hex chars.
     * Run this method on Dispatchers.IO or another worker thread.
     */
    fun download(
        sourceUrl: String,
        fileName: String,
        expectedSha256: String,
        cancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (DownloadProgress) -> Unit = {}
    ): ModelFile {
        require(sourceUrl.startsWith("https://", ignoreCase = true)) {
            "مصدر النموذج يجب أن يستخدم HTTPS."
        }
        require(fileName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,119}\\.gguf", RegexOption.IGNORE_CASE))) {
            "اسم ملف GGUF غير صالح."
        }
        val expected = expectedSha256.lowercase(Locale.ROOT)
        require(expected.matches(Regex("[a-f0-9]{64}"))) { "بصمة SHA-256 يجب أن تكون 64 خانة hexadecimal." }

        val destination = File(modelDirectory, fileName).canonicalFile
        require(destination.parentFile == modelDirectory.canonicalFile) { "مسار النموذج غير مسموح." }
        require(!destination.exists()) { "يوجد نموذج بهذا الاسم؛ احذفه أو اختر اسمًا آخر قبل التنزيل." }
        val partial = File(modelDirectory, "$fileName.part")
        var connection: HttpURLConnection? = null

        try {
            var currentUrl = URL(sourceUrl)
            var connected = false
            for (redirect in 0..5) {
                if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
                    throw IllegalArgumentException("تم رفض تحويل إلى اتصال غير آمن.")
                }
                connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "NOVA-AI-Android")
                }
                val response = connection!!.responseCode
                if (response in 300..399) {
                    val location = connection!!.getHeaderField("Location")
                        ?: error("رابط التحويل غير صالح.")
                    connection!!.disconnect()
                    connection = null
                    currentUrl = URL(currentUrl, location)
                    continue
                }
                if (response !in 200..299) error("فشل تنزيل النموذج: HTTP $response")
                val total = connection!!.contentLengthLong.takeIf { it > 0L }
                val usable = modelDirectory.usableSpace
                if (total != null && total > usable) error("المساحة المتاحة لا تكفي لتنزيل النموذج.")
                connection!!.inputStream.use { input ->
                    FileOutputStream(partial, false).use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        var downloaded = 0L
                        while (true) {
                            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                                throw InterruptedException("تم إلغاء تنزيل النموذج.")
                            }
                            val count = input.read(buffer)
                            if (count < 0) break
                            downloaded += count
                            if (downloaded > usable) error("تجاوز التنزيل المساحة المتاحة.")
                            output.write(buffer, 0, count)
                            onProgress(DownloadProgress(downloaded, total))
                        }
                        output.fd.sync()
                    }
                }
                connected = true
                break
            }
            if (!connected) error("تعذر إكمال تحويلات رابط التنزيل.")
            if (partial.length() < 4L) error("ملف النموذج أقصر من ترويسة GGUF.")
            partial.inputStream().use { input ->
                val magic = ByteArray(4)
                if (input.read(magic) != 4 || String(magic, Charsets.US_ASCII) != "GGUF") {
                    error("الملف الذي تم تنزيله ليس ملف GGUF صالحًا.")
                }
            }
            val actual = sha256(partial)
            if (!actual.equals(expected, ignoreCase = true)) {
                error("فشل التحقق من SHA-256؛ لم يتم تثبيت النموذج.")
            }
            if (!partial.renameTo(destination)) error("تعذر اعتماد ملف النموذج بعد التحقق.")
            return ModelFile(destination, actual, destination.length())
        } catch (error: Exception) {
            partial.delete()
            throw error
        } finally {
            connection?.disconnect()
        }
    }

    fun delete(model: ModelFile): Boolean {
        val target = model.file.canonicalFile
        require(target.parentFile == modelDirectory.canonicalFile) { "ملف خارج مجلد النماذج." }
        return !target.exists() || target.delete()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
