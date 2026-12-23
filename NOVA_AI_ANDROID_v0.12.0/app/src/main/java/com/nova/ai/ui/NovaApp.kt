package com.nova.ai.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.media.projection.MediaProjectionManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nova.ai.core.NovaApi
import com.nova.ai.core.NovaProject
import com.nova.ai.core.PendingDeviceAction
import com.nova.ai.core.ProjectEntry
import com.nova.ai.core.ProjectFileVersion
import com.nova.ai.core.ProjectFileDiff
import com.nova.ai.core.SecureVault
import com.nova.ai.model.LocalModelStore
import com.nova.ai.model.NativeLlamaCppProvider
import com.nova.ai.model.ModelLoadResult
import com.nova.ai.service.FloatingRobotService
import com.nova.ai.service.ScreenCaptureService
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val Bg = Color(0xFF0A1020)
private val Panel = Color(0xFF121B30)
private val Panel2 = Color(0xFF192640)
private val Accent = Color(0xFF79B8FF)
private val TextMain = Color(0xFFEAF1FF)
private val TextMuted = Color(0xFF9AABC5)
private val executor = Executors.newSingleThreadExecutor()

private data class ChatMessage(val role: String, val text: String, val previewUrl: String? = null)

@Composable
fun NovaApp() {
    val context = LocalContext.current
    val vault = remember { SecureVault(context) }
    val api = remember { NovaApi() }
    val modelStore = remember { LocalModelStore(context) }
    val localProvider = remember { NativeLlamaCppProvider() }
    val localModels = remember { mutableStateListOf<LocalModelStore.ModelFile>() }
    var showModelManager by remember { mutableStateOf(false) }
    var localMode by remember { mutableStateOf(false) }
    var localModelBusy by remember { mutableStateOf(false) }
    var localModelStatus by remember { mutableStateOf("") }
    var localModelPath by remember { mutableStateOf("") }
    val settings = remember { JSONObject(vault.get("settings") ?: "{}") }
    var backendUrl by remember { mutableStateOf(settings.optString("backend_url")) }
    var apiToken by remember { mutableStateOf(settings.optString("token")) }
    var conversationId by remember { mutableStateOf(settings.optString("conversation_id").ifBlank { UUID.randomUUID().toString() }) }
    var projectId by remember { mutableStateOf(settings.optString("project_id").ifBlank { UUID.randomUUID().toString() }) }
    val legacyProjectId = remember { projectId }
    var projectName by remember { mutableStateOf(settings.optString("project_name", "مشروعي الحالي")) }
    var projectConversationIds by remember { mutableStateOf(JSONObject(settings.optString("conversation_ids", "{}"))) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var banner by remember { mutableStateOf("اربط خادم NOVA لتفعيل العقل اللغوي وأدوات الوكيل.") }
    var showSettings by remember { mutableStateOf(backendUrl.isBlank() || apiToken.isBlank()) }
    var previewUrl by remember { mutableStateOf<String?>(null) }
    var captureActive by remember { mutableStateOf(ScreenCaptureService.isCapturing) }
    var screenPreview by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var showScreenUploadConsent by remember { mutableStateOf(false) }
    var pendingDeviceAction by remember { mutableStateOf<PendingDeviceAction?>(null) }
    var screenQuestion by remember { mutableStateOf("اشرح لي ما يظهر على الشاشة، وما الخطوة التالية المناسبة.") }
    var showProjectManager by remember { mutableStateOf(false) }
    var projectManagerBusy by remember { mutableStateOf(false) }
    var projectManagerStatus by remember { mutableStateOf("") }
    var newProjectName by remember { mutableStateOf("") }
    var renameProjectName by remember { mutableStateOf(settings.optString("project_name", "مشروعي الحالي")) }
    var projectDirectory by remember { mutableStateOf("") }
    var editorPath by remember { mutableStateOf("") }
    var editorContent by remember { mutableStateOf("") }
    var editorOpen by remember { mutableStateOf(false) }
    var fileHistoryLoading by remember { mutableStateOf(false) }
    var fileHistoryStatus by remember { mutableStateOf("") }
    var fileDiffLoading by remember { mutableStateOf(false) }
    var fileDiff by remember { mutableStateOf<ProjectFileDiff?>(null) }
    var fileDiffStatus by remember { mutableStateOf("") }
    val managedProjects = remember { mutableStateListOf<NovaProject>() }
    val projectEntries = remember { mutableStateListOf<ProjectEntry>() }
    val fileVersions = remember { mutableStateListOf<ProjectFileVersion>() }
    val messages = remember { mutableStateListOf<ChatMessage>() }
    LaunchedEffect(Unit) {
        val available = withContext(Dispatchers.IO) { modelStore.listModels() }
        localModels.clear()
        localModels.addAll(available)
    }

    fun saveAll() {
        projectConversationIds.put(projectId, conversationId)
        val state = JSONObject()
            .put("backend_url", backendUrl)
            .put("token", apiToken)
            .put("conversation_id", conversationId)
            .put("project_id", projectId)
            .put("project_name", projectName)
            .put("conversation_ids", projectConversationIds)
        vault.put("settings", state.toString())
        val array = JSONArray()
        messages.forEach { m ->
            array.put(JSONObject().put("role", m.role).put("text", m.text).put("preview", m.previewUrl ?: ""))
        }
        vault.put("chat_history_$projectId", array.toString())
        // Keep a legacy copy so an older APK can still display the latest thread.
        vault.put("chat_history", array.toString())
    }

    fun loadChatForProject(selectedProjectId: String) {
        messages.clear()
        val history = vault.get("chat_history_$selectedProjectId")
            ?: (if (selectedProjectId == legacyProjectId) vault.get("chat_history") else null)
            ?: "[]"
        runCatching {
            val stored = JSONArray(history)
            for (i in 0 until stored.length()) {
                val item = stored.optJSONObject(i) ?: continue
                messages.add(ChatMessage(
                    item.optString("role"),
                    item.optString("text"),
                    item.optString("preview").takeIf { it.isNotBlank() && it != "null" }
                ))
            }
        }
        previewUrl = messages.lastOrNull { it.previewUrl != null }?.previewUrl
        if (messages.isEmpty()) {
            messages.add(ChatMessage("assistant", "هذا مشروع $projectName. اكتب ما تريد من NOVA تنفيذه أو افتح مدير المشاريع لإدارة الملفات."))
        }
    }


    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(context)) {
            startFloatingRobot(context)
            Toast.makeText(context, "تم تشغيل روبوت NOVA العائم", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "لم يتم منح إذن الظهور فوق التطبيقات", Toast.LENGTH_LONG).show()
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(context, "يمكن تشغيل الروبوت، لكن قد لا يظهر إشعار الخدمة في درج الإشعارات.", Toast.LENGTH_LONG).show()
        }
        requestOverlayPermissionOrStart(context, { intent -> overlayPermissionLauncher.launch(intent) })
    }
    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == android.app.Activity.RESULT_OK && data != null) {
            val serviceIntent = Intent(context, ScreenCaptureService::class.java)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            runCatching { ContextCompat.startForegroundService(context, serviceIntent) }
                .onSuccess {
                    captureActive = true
                    banner = "بدأت مشاهدة الشاشة بعد موافقة Android. لن تُرسل اللقطة تلقائيًا."
                }
                .onFailure {
                    captureActive = false
                    banner = "تعذر بدء جلسة مشاهدة الشاشة: ${it.message ?: "خطأ Android"}"
                }
        } else {
            captureActive = false
            banner = "لم توافق على مشاركة الشاشة؛ لم يبدأ الالتقاط."
        }
    }

    val projectExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip")
    ) { destinationUri ->
        if (destinationUri != null) {
            if (backendUrl.isBlank() || apiToken.isBlank()) {
                showSettings = true
                banner = "اربط خادم NOVA أولًا لتصدير المشروع."
            } else if (!busy) {
                val selectedUrl = backendUrl
                val selectedToken = apiToken
                val selectedProject = projectId
                busy = true
                banner = "جارٍ تجهيز نسخة ZIP من مشروع اللعبة…"
                executor.execute {
                    try {
                        val archive = api.downloadProjectArchive(selectedUrl, selectedToken, selectedProject)
                        context.contentResolver.openOutputStream(destinationUri, "w")?.use { output ->
                            output.write(archive)
                            output.flush()
                        } ?: throw IllegalStateException("تعذر فتح ملف الحفظ الذي اخترته.")
                        android.os.Handler(context.mainLooper).post {
                            messages.add(ChatMessage("steps", "تم تصدير مشروع اللعبة إلى ملف ZIP بحجم ${archive.size / 1024} KB."))
                            banner = "تم حفظ نسخة المشروع في الموقع الذي اخترته."
                            busy = false
                            saveAll()
                            Toast.makeText(context, "تم تصدير مشروع NOVA", Toast.LENGTH_SHORT).show()
                        }
                    } catch (error: Exception) {
                        android.os.Handler(context.mainLooper).post {
                            messages.add(ChatMessage("steps", "فشل تصدير المشروع: ${error.message ?: "خطأ غير معروف"}"))
                            banner = "تعذر تصدير المشروع."
                            busy = false
                            saveAll()
                        }
                    }
                }
            }
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            if (backendUrl.isBlank() || apiToken.isBlank()) {
                showSettings = true
                banner = "اربط خادم NOVA أولًا لرفع صورة إلى المشروع."
            } else {
                val contentType = context.contentResolver.getType(uri)?.substringBefore(';')?.lowercase()
                val extension = when (contentType) {
                    "image/png" -> "png"
                    "image/jpeg" -> "jpg"
                    "image/webp" -> "webp"
                    "image/gif" -> "gif"
                    else -> null
                }
                if (extension == null) {
                    Toast.makeText(context, "اختر صورة PNG أو JPEG أو WebP أو GIF.", Toast.LENGTH_LONG).show()
                } else if (!busy) {
                    val assetPath = "assets/${UUID.randomUUID()}.$extension"
                    val selectedUrl = backendUrl
                    val selectedToken = apiToken
                    val selectedProject = projectId
                    busy = true
                    banner = "جارٍ رفع الصورة إلى مساحة المشروع…"
                    executor.execute {
                        try {
                            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                                readLimitedBytes(input, 5_000_000)
                            } ?: throw IllegalStateException("تعذر قراءة الصورة المختارة.")
                            val storedPath = api.uploadImageAsset(
                                selectedUrl, selectedToken, selectedProject, assetPath, contentType ?: "", bytes
                            )
                            android.os.Handler(context.mainLooper).post {
                                messages.add(ChatMessage("steps", "تم رفع صورة إلى المشروع: $storedPath. اطلب من NOVA استخدامها في اللعبة."))
                                banner = "تم رفع الصورة وحفظها في المشروع."
                                busy = false
                                saveAll()
                            }
                        } catch (error: Exception) {
                            android.os.Handler(context.mainLooper).post {
                                messages.add(ChatMessage("steps", "فشل رفع الصورة: ${error.message ?: "خطأ غير معروف"}"))
                                banner = "تعذر رفع الصورة"
                                busy = false
                                saveAll()
                            }
                        }
                    }
                }
            }
        }
    }

    fun refreshProjectManager() {
        if (backendUrl.isBlank() || apiToken.isBlank()) {
            showSettings = true
            projectManagerStatus = "اربط خادم NOVA أولًا لإدارة المشاريع."
            return
        }
        if (projectManagerBusy) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProjectId = projectId
        val selectedProjectName = projectName
        val selectedDirectory = projectDirectory
        projectManagerBusy = true
        projectManagerStatus = "جارٍ تحميل قائمة المشاريع والملفات…"
        executor.execute {
            try {
                val projects = api.listProjects(selectedUrl, selectedToken, selectedProjectId, selectedProjectName)
                val entries = api.listProjectFiles(selectedUrl, selectedToken, selectedProjectId, selectedDirectory)
                val selectedProject = projects.firstOrNull { it.id == selectedProjectId }
                android.os.Handler(context.mainLooper).post {
                    managedProjects.clear()
                    managedProjects.addAll(projects)
                    projectEntries.clear()
                    projectEntries.addAll(entries)
                    selectedProject?.let { projectName = it.name }
                    selectedProject?.let { renameProjectName = it.name }
                    projectManagerBusy = false
                    projectManagerStatus = "تم تحديث المشاريع والملفات."
                    saveAll()
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "تعذر تحميل المشاريع: ${error.message ?: "خطأ اتصال"}"
                }
            }
        }
    }

    fun createManagedProject() {
        val name = newProjectName.trim()
        if (name.isBlank() || name.length > 80 || projectManagerBusy) return
        if (backendUrl.isBlank() || apiToken.isBlank()) { showSettings = true; return }
        saveAll()
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        projectManagerBusy = true
        projectManagerStatus = "جارٍ إنشاء المشروع…"
        executor.execute {
            try {
                val created = api.createProject(selectedUrl, selectedToken, name)
                val projects = api.listProjects(selectedUrl, selectedToken, created.id, created.name)
                val entries = api.listProjectFiles(selectedUrl, selectedToken, created.id, "")
                android.os.Handler(context.mainLooper).post {
                    projectId = created.id
                    projectName = created.name
                    renameProjectName = created.name
                    conversationId = projectConversationIds.optString(created.id).ifBlank { UUID.randomUUID().toString() }
                    projectDirectory = ""
                    editorOpen = false
                    managedProjects.clear(); managedProjects.addAll(projects)
                    projectEntries.clear(); projectEntries.addAll(entries)
                    newProjectName = ""
                    loadChatForProject(created.id)
                    projectManagerBusy = false
                    projectManagerStatus = "تم إنشاء مشروع جديد والتبديل إليه."
                    saveAll()
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "تعذر إنشاء المشروع: ${error.message ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    fun selectManagedProject(project: NovaProject) {
        if (projectManagerBusy || project.id == projectId) return
        fileDiff = null
        fileDiffLoading = false
        saveAll()
        projectId = project.id
        projectName = project.name
        renameProjectName = project.name
        conversationId = projectConversationIds.optString(project.id).ifBlank { UUID.randomUUID().toString() }
        projectDirectory = ""
        editorOpen = false
        loadChatForProject(project.id)
        saveAll()
        refreshProjectManager()
    }

    fun openManagedFile(entry: ProjectEntry) {
        fileDiff = null
        if (entry.kind == "directory") {
            projectDirectory = entry.path
            refreshProjectManager()
            return
        }
        if (!entry.editable) {
            projectManagerStatus = "هذا ملف وسائط للعرض والاستخدام داخل اللعبة، وليس ملفًا نصيًا قابلًا للتحرير."
            return
        }
        if (projectManagerBusy) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        projectManagerBusy = true
        projectManagerStatus = "جارٍ فتح ${entry.path}…"
        executor.execute {
            try {
                val file = api.readProjectFile(selectedUrl, selectedToken, selectedProject, entry.path)
                android.os.Handler(context.mainLooper).post {
                    editorPath = file.path
                    editorContent = file.content
                    editorOpen = true
                    projectManagerBusy = false
                    projectManagerStatus = "تم فتح الملف. احفظ التعديلات يدويًا عند الانتهاء."
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "تعذر فتح الملف: ${error.message ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    fun saveManagedFile() {
        val path = editorPath.trim()
        if (path.isBlank() || projectManagerBusy) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        val selectedContent = editorContent
        projectManagerBusy = true
        projectManagerStatus = "جارٍ حفظ ${path}…"
        executor.execute {
            try {
                val bytes = api.writeProjectFile(selectedUrl, selectedToken, selectedProject, path, selectedContent)
                val entries = api.listProjectFiles(selectedUrl, selectedToken, selectedProject, projectDirectory)
                android.os.Handler(context.mainLooper).post {
                    projectEntries.clear(); projectEntries.addAll(entries)
                    projectManagerBusy = false
                    projectManagerStatus = "تم حفظ $path (${bytes} بايت)."
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "تعذر حفظ الملف: ${error.message ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    fun loadManagedFileHistory() {
        val path = editorPath.trim()
        if (path.isBlank() || backendUrl.isBlank() || apiToken.isBlank() || fileHistoryLoading) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        fileHistoryLoading = true
        fileHistoryStatus = "جارٍ تحميل النسخ السابقة…"
        executor.execute {
            try {
                val versions = api.listProjectFileVersions(selectedUrl, selectedToken, selectedProject, path)
                android.os.Handler(context.mainLooper).post {
                    fileVersions.clear()
                    fileVersions.addAll(versions)
                    fileHistoryLoading = false
                    fileHistoryStatus = if (versions.isEmpty()) "لا توجد نسخ سابقة محفوظة لهذا الملف بعد." else "تم العثور على ${versions.size} نسخة محفوظة."
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    fileHistoryLoading = false
                    fileHistoryStatus = "تعذر تحميل سجل الملف: ${error.message ?: "خطأ اتصال"}"
                }
            }
        }
    }

    fun compareManagedFileVersions(fromVersionId: Long, toVersionId: Long?) {
        if (fileDiffLoading || backendUrl.isBlank() || apiToken.isBlank()) return
        val path = editorPath.trim()
        if (path.isBlank()) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        fileDiffLoading = true
        fileDiff = null
        fileDiffStatus = "جارٍ مقارنة النسخ…"
        executor.execute {
            try {
                val diff = api.compareProjectFileVersions(
                    selectedUrl, selectedToken, selectedProject, path, fromVersionId, toVersionId
                )
                android.os.Handler(context.mainLooper).post {
                    fileDiffLoading = false
                    if (projectId == selectedProject && editorPath.trim() == path) {
                        fileDiff = diff
                        fileDiffStatus = if (diff.identical) "لا توجد اختلافات في محتوى الملف." else "اكتملت المقارنة."
                        banner = fileDiffStatus
                    } else {
                        fileDiffStatus = "تم تجاهل نتيجة قديمة لأن المشروع أو الملف النشط تغيّر أثناء المقارنة."
                    }
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    fileDiffLoading = false
                    fileDiffStatus = "تعذرت مقارنة النسخ: ${error.message ?: "خطأ غير معروف"}"
                    if (projectId == selectedProject && editorPath.trim() == path) banner = fileDiffStatus
                }
            }
        }
    }

    fun restoreManagedFileVersion(version: ProjectFileVersion) {
        if (projectManagerBusy || backendUrl.isBlank() || apiToken.isBlank()) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        projectManagerBusy = true
        projectManagerStatus = "جارٍ استعادة النسخة السابقة…"
        executor.execute {
            try {
                val restored = api.restoreProjectFileVersion(selectedUrl, selectedToken, selectedProject, version.id)
                val file = api.readProjectFile(selectedUrl, selectedToken, selectedProject, restored.path)
                val entries = api.listProjectFiles(selectedUrl, selectedToken, selectedProject, projectDirectory)
                val versions = api.listProjectFileVersions(selectedUrl, selectedToken, selectedProject, restored.path)
                android.os.Handler(context.mainLooper).post {
                    editorPath = file.path
                    editorContent = file.content
                    projectEntries.clear(); projectEntries.addAll(entries)
                    fileVersions.clear(); fileVersions.addAll(versions)
                    fileHistoryStatus = "تمت الاستعادة. حفظ الخادم الحالة السابقة تلقائيًا كنقطة رجوع."
                    projectManagerBusy = false
                    projectManagerStatus = "تمت استعادة ${restored.path} (${restored.bytes} بايت)."
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "فشلت الاستعادة: ${error.message ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    fun renameActiveProject(newName: String) {
        if (projectManagerBusy || newName.trim().isBlank()) return
        val selectedUrl = backendUrl
        val selectedToken = apiToken
        val selectedProject = projectId
        projectManagerBusy = true
        projectManagerStatus = "جارٍ تغيير اسم المشروع…"
        executor.execute {
            try {
                val updated = api.renameProject(selectedUrl, selectedToken, selectedProject, newName)
                val projects = api.listProjects(selectedUrl, selectedToken, selectedProject, newName)
                android.os.Handler(context.mainLooper).post {
                    projectName = updated.name
                    renameProjectName = updated.name
                    managedProjects.clear(); managedProjects.addAll(projects)
                    projectManagerBusy = false
                    projectManagerStatus = "تم تغيير اسم المشروع إلى ${updated.name}."
                    saveAll()
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    projectManagerBusy = false
                    projectManagerStatus = "تعذر تغيير الاسم: ${error.message ?: "خطأ غير معروف"}"
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        loadChatForProject(projectId)
    }

    LaunchedEffect(captureActive) {
        if (captureActive) {
            var serviceStarted = false
            var startupChecks = 0
            while (captureActive && startupChecks < 20) {
                val running = ScreenCaptureService.isCapturing
                if (running) serviceStarted = true
                if (serviceStarted && !running) break
                if (!serviceStarted) startupChecks++
                if (running) {
                    val latest = withContext(Dispatchers.IO) {
                        val frameFile = ScreenCaptureService.latestFrameFile(context)
                        if (frameFile.isFile && frameFile.length() in 1..2_000_000L) {
                            BitmapFactory.decodeFile(frameFile.absolutePath)
                        } else null
                    }
                    if (latest != null) screenPreview = latest
                }
                delay(500)
            }
            if (captureActive && (!ScreenCaptureService.isCapturing || !serviceStarted)) {
                captureActive = false
                screenPreview = null
                banner = if (serviceStarted) "انتهت جلسة مشاهدة الشاشة." else "تعذر تشغيل خدمة مشاهدة الشاشة. تحقق من موافقة Android والإشعار."
            }
        } else {
            screenPreview = null
        }
    }


    fun sendMessage() {
        val text = draft.trim()
        if (text.isBlank() || busy) return
        val selectedLocalMode = localMode
        if (selectedLocalMode && !localProvider.stats().loaded) {
            showModelManager = true
            banner = "حمّل نموذجًا محليًا أولًا."
            return
        }
        if (!selectedLocalMode && (backendUrl.isBlank() || apiToken.isBlank())) {
            showSettings = true
            banner = "أدخل رابط الخادم ورمز الوصول أولًا، أو اختر وضع النموذج المحلي."
            return
        }
        draft = ""
        messages.add(ChatMessage("user", text))
        val localAssistantIndex = if (selectedLocalMode) {
            messages.add(ChatMessage("assistant", "جاري تجهيز الرد…"))
            messages.lastIndex
        } else {
            -1
        }
        saveAll()
        busy = true
        banner = if (selectedLocalMode) "NOVA يولّد الرد محليًا؛ سيظهر تدريجيًا…" else "NOVA ينفّذ المهمة عبر الخادم…"
        executor.execute {
            val mainHandler = android.os.Handler(context.mainLooper)
            try {
                if (selectedLocalMode) {
                    val answer = localProvider.generate(text, onChunk = { chunk ->
                        mainHandler.post {
                            if (localAssistantIndex in messages.indices) {
                                val current = messages[localAssistantIndex]
                                val currentText = if (current.text == "جاري تجهيز الرد…") "" else current.text
                                messages[localAssistantIndex] = current.copy(text = currentText + chunk)
                            }
                        }
                    })
                    mainHandler.post {
                        if (localAssistantIndex in messages.indices) {
                            val current = messages[localAssistantIndex]
                            if (current.text.isBlank() || current.text == "جاري تجهيز الرد…") {
                                messages[localAssistantIndex] = current.copy(
                                    text = answer.ifBlank { "لم يُنتج النموذج نصًا. جرّب سؤالًا أقصر." }
                                )
                            }
                        }
                        banner = "اكتمل الرد المحلي على الجهاز"
                        busy = false
                        saveAll()
                    }
                } else {
                    val result = api.send(backendUrl, apiToken, conversationId, projectId, text)
                    mainHandler.post {
                        messages.add(ChatMessage("assistant", result.answer, result.previewUrl))
                        previewUrl = result.previewUrl ?: previewUrl
                        pendingDeviceAction = result.pendingAction
                        banner = if (result.pendingAction != null) "يوجد إجراء جهاز ينتظر موافقتك" else if (result.steps.isEmpty()) "اكتملت الاستجابة" else "اكتملت المهمة • ${result.steps.size} خطوة مسجلة"
                        if (result.steps.isNotEmpty()) {
                            messages.add(ChatMessage("steps", result.steps.joinToString("\n") { "• $it" }))
                        }
                        busy = false
                        saveAll()
                    }
                }
            } catch (error: Exception) {
                mainHandler.post {
                    val prefix = if (selectedLocalMode) "تعذر تشغيل النموذج المحلي" else "تعذر تنفيذ الطلب"
                    if (selectedLocalMode && localAssistantIndex in messages.indices) {
                        messages[localAssistantIndex] = messages[localAssistantIndex].copy(
                            text = "$prefix: ${error.message ?: "خطأ غير معروف"}"
                        )
                    } else {
                        messages.add(ChatMessage("assistant", "$prefix: ${error.message ?: "خطأ غير معروف"}"))
                    }
                    banner = prefix
                    busy = false
                    saveAll()
                }
            }
        }
    }

    fun analyzeLatestScreen() {
        if (backendUrl.isBlank() || apiToken.isBlank()) {
            showSettings = true
            banner = "اربط خادم NOVA أولًا لتحليل لقطة الشاشة."
            return
        }
        busy = true
        showScreenUploadConsent = false
        banner = "جارٍ إرسال لقطة واحدة لتحليلها بعد موافقتك…"
        val selectedQuestion = screenQuestion.trim().ifBlank { "اشرح ما يظهر على الشاشة." }
        val selectedBackendUrl = backendUrl
        val selectedApiToken = apiToken
        executor.execute {
            try {
                val frame = ScreenCaptureService.latestFrame(context)
                    ?: throw IllegalStateException("لم تصل لقطة حديثة بعد؛ انتظر ثانية وحاول مجددًا.")
                val answer = api.observeScreen(selectedBackendUrl, selectedApiToken, frame, selectedQuestion)
                android.os.Handler(context.mainLooper).post {
                    messages.add(ChatMessage("assistant", "تحليل لقطة الشاشة:\n$answer"))
                    banner = "اكتمل تحليل اللقطة؛ لم تُحفظ الصورة على الخادم."
                    busy = false
                    saveAll()
                }
            } catch (error: Exception) {
                android.os.Handler(context.mainLooper).post {
                    messages.add(ChatMessage("assistant", "تعذر تحليل لقطة الشاشة: ${error.message ?: "خطأ غير معروف"}"))
                    banner = "تعذر تحليل الشاشة"
                    busy = false
                    saveAll()
                }
            }
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(
        primary = Accent,
        background = Bg,
        surface = Panel,
        onPrimary = Bg,
        onBackground = TextMain,
        onSurface = TextMain
    )) {
        Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
            Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Box(modifier = Modifier.size(42.dp).background(Panel2, CircleShape), contentAlignment = Alignment.Center) {
                        Text("N", color = Accent, fontSize = 24.sp, fontWeight = FontWeight.Black)
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("NOVA AI", color = TextMain, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                        Text("MOBILE AGENT  •  v0.11.0", color = TextMuted, fontSize = 10.sp, letterSpacing = 1.sp)
                    }
                    OutlinedButton(onClick = { showSettings = true }, shape = RoundedCornerShape(13.dp)) {
                        Text("الإعدادات", fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { localMode = false; banner = "وضع الخادم مفعّل؛ ستُرسل المحادثات إلى خادم NOVA." },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(13.dp)
                    ) { Text(if (localMode) "استخدام الخادم" else "الخادم • نشط", fontSize = 11.sp) }
                    OutlinedButton(
                        onClick = {
                            if (localProvider.stats().loaded) {
                                localMode = true
                                banner = "وضع محلي مفعّل؛ لن تُرسل الرسائل إلى الخادم."
                            } else {
                                showModelManager = true
                                localModelStatus = "اختر ملف GGUF ثم حمّله للمحرك المحلي."
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(13.dp)
                    ) { Text(if (localMode) "محلي • نشط" else "تشغيل محلي", fontSize = 11.sp) }
                }
                OutlinedButton(
                    onClick = { showModelManager = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(13.dp)
                ) { Text("إدارة نماذج NOVA على الجهاز", fontSize = 11.sp) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                requestOverlayPermissionOrStart(context, { intent -> overlayPermissionLauncher.launch(intent) })
                            }
                        },
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("🤖 إظهار الروبوت", fontSize = 11.sp) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            context.stopService(Intent(context, FloatingRobotService::class.java))
                            Toast.makeText(context, "تم إيقاف الروبوت العائم", Toast.LENGTH_SHORT).show()
                        },
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("إخفاء الروبوت", fontSize = 11.sp) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = !captureActive,
                        onClick = {
                            val manager = context.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                            screenCaptureLauncher.launch(manager.createScreenCaptureIntent())
                        },
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("مشاهدة الشاشة", fontSize = 11.sp) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = captureActive,
                        onClick = {
                            context.stopService(Intent(context, ScreenCaptureService::class.java))
                            captureActive = false
                            screenPreview = null
                            banner = "تم إيقاف مشاهدة الشاشة وحذف اللقطة المؤقتة."
                        },
                        shape = RoundedCornerShape(13.dp)
                    ) { Text("إيقاف المشاهدة", fontSize = 11.sp) }
                }
                OutlinedButton(
                    onClick = {
                        showProjectManager = true
                        editorOpen = false
                        projectDirectory = ""
                        refreshProjectManager()
                    },
                    enabled = !projectManagerBusy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(13.dp)
                ) { Text("إدارة المشاريع والملفات • $projectName", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { imagePickerLauncher.launch("image/*") },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(13.dp)
                ) { Text("إضافة صورة إلى مشروع اللعبة", fontSize = 11.sp) }
                OutlinedButton(
                    onClick = { projectExportLauncher.launch("nova-game-project.zip") },
                    enabled = !busy && backendUrl.isNotBlank() && apiToken.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(13.dp)
                ) { Text("تصدير مشروع اللعبة ZIP", fontSize = 11.sp) }
                Text(
                    "يشمل التصدير الملفات النصية والصور والوسائط المسموحة حتى 20 MB و200 ملف. اختر مكان الحفظ بنفسك.",
                    color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp
                )
                Text(
                    "رفع الصور يدعم PNG وJPEG وWebP وGIF حتى 5 MB للصورة. اختَر ملفات تملك حق استخدامها.",
                    color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp
                )
                Text(
                    "جسر الجهاز: يمكن لـ NOVA اقتراح فتح تطبيق أو رابط HTTPS أو صفحة إعدادات. لا يتم الفتح إلا بعد موافقتك؛ ولا يضغط داخل التطبيقات أو يغيّر إعداداتك تلقائيًا.",
                    color = TextMuted, fontSize = 9.sp, lineHeight = 13.sp
                )
                Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(14.dp)) {
                    Row(modifier = Modifier.fillMaxWidth().padding(11.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).background(if (backendUrl.isNotBlank() && apiToken.isNotBlank()) Color(0xFF55D6A4) else Color(0xFFFFC46B), CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text(banner, color = TextMuted, fontSize = 11.sp, modifier = Modifier.weight(1f))
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(17.dp), strokeWidth = 2.dp, color = Accent)
                    }
                }
                if (captureActive) {
                    Spacer(Modifier.height(8.dp))
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text("مشاهدة الشاشة المباشرة • لقطة محلية كل ثانية تقريبًا", color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            screenPreview?.let { bitmap ->
                                Image(
                                    bitmap = bitmap.asImageBitmap(),
                                    contentDescription = "آخر لقطة من شاشة الجهاز",
                                    modifier = Modifier.fillMaxWidth().height(150.dp),
                                    contentScale = ContentScale.Fit
                                )
                            } ?: Text("بانتظار أول لقطة من Android…", color = TextMuted, fontSize = 11.sp)
                            OutlinedTextField(
                                value = screenQuestion,
                                onValueChange = { screenQuestion = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("ماذا تريد من NOVA أن يلاحظ؟") },
                                maxLines = 2
                            )
                            Button(
                                onClick = { showScreenUploadConsent = true },
                                enabled = screenPreview != null && !busy,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("حلّل اللقطة مع NOVA") }
                            Text("لا تُرسل الصورة إلى الخادم تلقائيًا. اضغط التحليل ثم وافق على الإرسال. أخفِ كلمات المرور والبيانات الخاصة قبل المشاركة.", color = TextMuted, fontSize = 9.sp)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    items(messages) { message ->
                        MessageCard(message, onOpenPreview = { url ->
                            runCatching { openSafePreview(context, url) }
                                .onFailure { Toast.makeText(context, "تعذر فتح رابط المعاينة: ${it.message}", Toast.LENGTH_SHORT).show() }
                        })
                    }
                }
                previewUrl?.let { url ->
                    Spacer(Modifier.height(7.dp))
                    OutlinedButton(onClick = {
                        runCatching { openSafePreview(context, url) }
                            .onFailure { Toast.makeText(context, "تعذر فتح رابط المعاينة: ${it.message}", Toast.LENGTH_SHORT).show() }
                    }, modifier = Modifier.fillMaxWidth()) { Text("فتح آخر معاينة") }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("اكتب المهمة التي تريد من NOVA تنفيذها…", fontSize = 12.sp) },
                        maxLines = 5,
                        shape = RoundedCornerShape(17.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    if (busy && localMode) {
                        OutlinedButton(
                            onClick = {
                                localProvider.cancel()
                                banner = "جارٍ إيقاف التوليد المحلي…"
                            },
                            shape = RoundedCornerShape(15.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 17.dp)
                        ) {
                            Text("إيقاف", fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Button(onClick = { sendMessage() }, enabled = !busy && draft.isNotBlank(), shape = RoundedCornerShape(15.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 15.dp, vertical = 17.dp)) {
                            Text("إرسال", fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("ذاكرة المحادثات محلية ومشفرة. مفاتيح النموذج تبقى على الخادم ولا توضع داخل APK.", color = TextMuted, fontSize = 9.sp)
            }
        }

        if (showProjectManager) {
            ProjectManagerDialog(
                activeProjectId = projectId,
                activeProjectName = projectName,
                projects = managedProjects,
                entries = projectEntries,
                directory = projectDirectory,
                editorOpen = editorOpen,
                editorPath = editorPath,
                editorContent = editorContent,
                fileVersions = fileVersions,
                fileHistoryLoading = fileHistoryLoading,
                fileHistoryStatus = fileHistoryStatus,
                diffLoading = fileDiffLoading,
                loading = projectManagerBusy,
                status = projectManagerStatus,
                newProjectName = newProjectName,
                renameProjectName = renameProjectName,
                onNewProjectNameChange = { newProjectName = it },
                onRenameProjectNameChange = { renameProjectName = it },
                onCreateProject = { createManagedProject() },
                onRenameProject = { renameActiveProject(renameProjectName) },
                onSelectProject = { selectManagedProject(it) },
                onRefresh = { refreshProjectManager() },
                onNavigate = { path -> projectDirectory = path; editorOpen = false; refreshProjectManager() },
                onOpenFile = { openManagedFile(it) },
                onNewFile = {
                    val newName = "new-file-${UUID.randomUUID().toString().take(8)}.md"
                    editorPath = if (projectDirectory.isBlank()) newName else "$projectDirectory/$newName"
                    editorContent = ""
                    editorOpen = true
                    projectManagerStatus = "اكتب محتوى الملف ثم اضغط حفظ."
                },
                onEditorPathChange = { editorPath = it },
                onEditorContentChange = { editorContent = it },
                onSaveFile = { saveManagedFile() },
                onLoadHistory = { loadManagedFileHistory() },
                onRestoreVersion = { restoreManagedFileVersion(it) },
                onCompareVersions = { fromId, toId -> compareManagedFileVersions(fromId, toId) },
                onBackToFiles = { editorOpen = false },
                onDismiss = { showProjectManager = false }
            )
        }

        fileDiff?.let { diff ->
            ProjectDiffDialog(
                diff = diff,
                status = fileDiffStatus,
                onDismiss = { fileDiff = null }
            )
        }

        pendingDeviceAction?.let { action ->
            AlertDialog(
                onDismissRequest = {
                    messages.add(ChatMessage("steps", "تم إلغاء اقتراح إجراء الجهاز: ${action.title}."))
                    pendingDeviceAction = null
                    saveAll()
                },
                containerColor = Panel,
                title = { Text("موافقة على إجراء في الهاتف", color = TextMain) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(action.title, color = Accent, fontWeight = FontWeight.Bold)
                        Text(action.reason, color = TextMain, fontSize = 13.sp)
                        when (action.action) {
                            "open_app" -> Text("التطبيق المطلوب: ${action.packageName ?: "غير محدد"}", color = TextMuted, fontSize = 11.sp)
                            "open_url" -> Text("الرابط: ${action.url ?: "غير محدد"}", color = TextMuted, fontSize = 11.sp)
                            "open_settings" -> Text("صفحة الإعدادات: ${action.settingsPage ?: "الرئيسية"}", color = TextMuted, fontSize = 11.sp)
                        }
                        Text("لن ينفذ NOVA هذا الإجراء إلا بعد ضغطك على موافقة. فتح الصفحة لا يعني تغيير الإعدادات؛ ستتحكم بها بنفسك داخل Android.", color = TextMuted, fontSize = 11.sp)
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        val outcome = runCatching { startApprovedDeviceAction(context, action) }
                        val message = outcome.fold(
                            onSuccess = { "وافقت على الإجراء: ${action.title}. تم إرسال طلب الفتح إلى Android." },
                            onFailure = { "تعذر تنفيذ الإجراء: ${it.message ?: "رفض Android الطلب"}" }
                        )
                        messages.add(ChatMessage("steps", message))
                        banner = message
                        pendingDeviceAction = null
                        saveAll()
                    }) { Text("موافقة وفتح") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        messages.add(ChatMessage("steps", "رفضت اقتراح NOVA: ${action.title}. لم يُفتح شيء."))
                        pendingDeviceAction = null
                        saveAll()
                    }) { Text("رفض") }
                }
            )
        }

        if (showScreenUploadConsent) {
            AlertDialog(
                onDismissRequest = { showScreenUploadConsent = false },
                containerColor = Panel,
                title = { Text("السماح بتحليل لقطة الشاشة؟", color = TextMain) },
                text = {
                    Text(
                        "ستُرسل لقطة واحدة من الشاشة الحالية عبر اتصال خادم NOVA إلى مزود النموذج المرتبط لتحليلها. قد تحتوي الصورة على معلومات شخصية. لا ترسلها إذا كانت تعرض كلمة مرور أو رمز تحقق أو بيانات دفع. لا يخزن NOVA ملف الصورة في سجل المحادثة، لكن مزود النموذج يعالج الصورة وفق سياسة خدمته.",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                },
                confirmButton = { Button(onClick = { analyzeLatestScreen() }) { Text("أوافق وأحلّل") } },
                dismissButton = { TextButton(onClick = { showScreenUploadConsent = false }) { Text("إلغاء") } }
            )
        }

        if (showModelManager) {
            LocalModelManagerDialog(
                models = localModels.toList(),
                status = localModelStatus,
                busy = localModelBusy,
                activePath = localModelPath,
                onDownload = { url, fileName, sha ->
                    localModelBusy = true
                    localModelStatus = "جارٍ تنزيل النموذج والتحقق من بصمته…"
                    executor.execute {
                        try {
                            modelStore.download(
                                sourceUrl = url,
                                fileName = fileName,
                                expectedSha256 = sha,
                                cancelled = AtomicBoolean(false),
                                onProgress = { progress ->
                                    android.os.Handler(context.mainLooper).post {
                                        val total = progress.totalBytes?.let { " / ${it / (1024 * 1024)} MB" } ?: ""
                                        localModelStatus = "تم تنزيل ${progress.downloadedBytes / (1024 * 1024)} MB$total"
                                    }
                                }
                            )
                            val refreshed = modelStore.listModels()
                            android.os.Handler(context.mainLooper).post {
                                localModels.clear()
                                localModels.addAll(refreshed)
                                localModelStatus = "اكتمل التنزيل والتحقق من GGUF وSHA-256."
                                localModelBusy = false
                            }
                        } catch (error: Exception) {
                            android.os.Handler(context.mainLooper).post {
                                localModelStatus = "فشل التنزيل: ${error.message ?: "خطأ غير معروف"}"
                                localModelBusy = false
                            }
                        }
                    }
                },
                onLoad = { model ->
                    localModelBusy = true
                    localModelStatus = "جارٍ تحميل النموذج إلى الذاكرة؛ قد يستغرق ذلك بعض الوقت…"
                    executor.execute {
                        val result = localProvider.load(model.file.absolutePath)
                        android.os.Handler(context.mainLooper).post {
                            when (result) {
                                is ModelLoadResult.Loaded -> {
                                    localModelPath = model.file.absolutePath
                                    localMode = true
                                    localModelStatus = "تم تحميل ${result.modelName}؛ وضع المحادثة المحلي جاهز."
                                    banner = "النموذج المحلي جاهز؛ لا حاجة إلى API للردود النصية."
                                }
                                is ModelLoadResult.Failed -> {
                                    localModelStatus = "تعذر تحميل النموذج: ${result.reason}"
                                }
                            }
                            localModelBusy = false
                        }
                    }
                },
                onDelete = { model ->
                    localModelBusy = true
                    executor.execute {
                        if (localModelPath == model.file.absolutePath) localProvider.unload()
                        val deleted = modelStore.delete(model)
                        val refreshed = modelStore.listModels()
                        android.os.Handler(context.mainLooper).post {
                            localModels.clear()
                            localModels.addAll(refreshed)
                            if (localModelPath == model.file.absolutePath) {
                                localModelPath = ""
                                localMode = false
                            }
                            localModelStatus = if (deleted) "تم حذف ملف النموذج." else "تعذر حذف ملف النموذج."
                            localModelBusy = false
                        }
                    }
                },
                onDismiss = { showModelManager = false }
            )
        }

        if (showSettings) {
            SettingsDialog(
                initialUrl = backendUrl,
                initialToken = apiToken,
                onDismiss = { showSettings = false },
                onSave = { url, token ->
                    backendUrl = url.trim().trimEnd('/')
                    apiToken = token.trim()
                    saveAll()
                    showSettings = false
                    banner = "تم حفظ إعدادات الاتصال محليًا."
                },
                onTest = { url, token, done ->
                    executor.execute {
                        val result = runCatching { api.ping(url, token) }.fold(
                            onSuccess = { "الاتصال ناجح: $it" },
                            onFailure = { "فشل الاتصال: ${it.message}" }
                        )
                        android.os.Handler(context.mainLooper).post { done(result) }
                    }
                }
            )
        }
    }
}

@Composable
private fun ProjectManagerDialog(
    activeProjectId: String,
    activeProjectName: String,
    projects: List<NovaProject>,
    entries: List<ProjectEntry>,
    directory: String,
    editorOpen: Boolean,
    editorPath: String,
    editorContent: String,
    fileVersions: List<ProjectFileVersion>,
    fileHistoryLoading: Boolean,
    fileHistoryStatus: String,
    diffLoading: Boolean,
    loading: Boolean,
    status: String,
    newProjectName: String,
    renameProjectName: String,
    onNewProjectNameChange: (String) -> Unit,
    onRenameProjectNameChange: (String) -> Unit,
    onCreateProject: () -> Unit,
    onRenameProject: () -> Unit,
    onSelectProject: (NovaProject) -> Unit,
    onRefresh: () -> Unit,
    onNavigate: (String) -> Unit,
    onOpenFile: (ProjectEntry) -> Unit,
    onNewFile: () -> Unit,
    onEditorPathChange: (String) -> Unit,
    onEditorContentChange: (String) -> Unit,
    onSaveFile: () -> Unit,
    onLoadHistory: () -> Unit,
    onRestoreVersion: (ProjectFileVersion) -> Unit,
    onCompareVersions: (Long, Long?) -> Unit,
    onBackToFiles: () -> Unit,
    onDismiss: () -> Unit
) {
    var historyVisible by remember { mutableStateOf(false) }
    var pendingRestoreVersion by remember { mutableStateOf<ProjectFileVersion?>(null) }
    var firstCompareVersionId by remember { mutableStateOf<Long?>(null) }
    var previewVisible by remember(editorPath) { mutableStateOf(false) }
    var editorSearch by remember(editorPath) { mutableStateOf("") }
    val undoStack = remember(editorPath) { mutableStateListOf(editorContent) }
    val redoStack = remember(editorPath) { mutableStateListOf<String>() }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth().heightIn(max = 680.dp),
            color = Panel,
            shape = RoundedCornerShape(22.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(15.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("مدير المشاريع", color = TextMain, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                        Text("إدارة مشاريعك وملفاتها النصية", color = TextMuted, fontSize = 10.sp)
                    }
                    if (loading) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = Accent)
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel2), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Text("المشروع النشط: $activeProjectName", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text(activeProjectId, color = TextMuted, fontSize = 9.sp)
                    }
                }
                Text("مشاريع محفوظة", color = TextMain, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 92.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    items(projects, key = { it.id }) { project ->
                        OutlinedButton(
                            onClick = { onSelectProject(project) },
                            enabled = !loading && project.id != activeProjectId,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = (if (project.id == activeProjectId) "● " else "○ ") + project.name,
                                color = if (project.id == activeProjectId) Accent else TextMain,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = newProjectName,
                        onValueChange = onNewProjectNameChange,
                        modifier = Modifier.weight(1f),
                        label = { Text("اسم مشروع جديد") },
                        singleLine = true,
                        enabled = !loading
                    )
                    Button(onClick = onCreateProject, enabled = !loading && newProjectName.trim().isNotEmpty()) {
                        Text("إنشاء", fontSize = 11.sp)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = renameProjectName,
                        onValueChange = onRenameProjectNameChange,
                        modifier = Modifier.weight(1f),
                        label = { Text("اسم المشروع النشط") },
                        singleLine = true,
                        enabled = !loading
                    )
                    OutlinedButton(onClick = onRenameProject, enabled = !loading && renameProjectName.trim().isNotEmpty()) {
                        Text("تسمية", fontSize = 10.sp)
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = Panel2), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (editorOpen) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("محرر الملفات النصية", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                TextButton(onClick = { historyVisible = true; onLoadHistory() }, enabled = !loading && !fileHistoryLoading) { Text("سجل النسخ") }
                                TextButton(onClick = onBackToFiles, enabled = !loading) { Text("رجوع") }
                            }
                            OutlinedTextField(
                                value = editorPath,
                                onValueChange = onEditorPathChange,
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("مسار الملف") },
                                singleLine = true,
                                enabled = !loading
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = editorSearch,
                                    onValueChange = { editorSearch = it },
                                    modifier = Modifier.weight(1f),
                                    label = { Text("بحث داخل الملف") },
                                    singleLine = true,
                                    enabled = !loading
                                )
                                val matches = if (editorSearch.isBlank()) 0 else Regex(Regex.escape(editorSearch), RegexOption.IGNORE_CASE).findAll(editorContent).count()
                                Text("$matches", color = Accent, fontSize = 10.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                OutlinedButton(
                                    onClick = {
                                        if (undoStack.isNotEmpty()) {
                                            redoStack.add(editorContent)
                                            val previous = undoStack.removeAt(undoStack.lastIndex)
                                            onEditorContentChange(previous)
                                        }
                                    },
                                    enabled = !loading && undoStack.isNotEmpty(),
                                    modifier = Modifier.weight(1f)
                                ) { Text("تراجع", fontSize = 10.sp) }
                                OutlinedButton(
                                    onClick = {
                                        if (redoStack.isNotEmpty()) {
                                            undoStack.add(editorContent)
                                            val next = redoStack.removeAt(redoStack.lastIndex)
                                            onEditorContentChange(next)
                                        }
                                    },
                                    enabled = !loading && redoStack.isNotEmpty(),
                                    modifier = Modifier.weight(1f)
                                ) { Text("إعادة", fontSize = 10.sp) }
                                TextButton(onClick = { editorSearch = "" }, enabled = editorSearch.isNotBlank()) { Text("مسح البحث", fontSize = 9.sp) }
                            }
                            OutlinedTextField(
                                value = editorContent,
                                onValueChange = { updated ->
                                    if (updated != editorContent) {
                                        undoStack.add(editorContent)
                                        if (undoStack.size > 100) undoStack.removeAt(0)
                                        redoStack.clear()
                                        onEditorContentChange(updated)
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().height(220.dp),
                                label = { Text("محتوى الملف • ${editorPath.substringAfterLast('.', "نص").uppercase()}") },
                                minLines = 10,
                                maxLines = 18,
                                enabled = !loading,
                                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                visualTransformation = remember(editorPath, editorSearch) { novaCodeTransformation(editorPath, editorSearch) }
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(onClick = onSaveFile, enabled = !loading && editorPath.isNotBlank(), modifier = Modifier.weight(1f)) {
                                    Text("حفظ الملف")
                                }
                                if (editorPath.substringAfterLast('.', "").lowercase() in setOf("html", "htm")) {
                                    OutlinedButton(onClick = { previewVisible = true }, enabled = !loading, modifier = Modifier.weight(1f)) {
                                        Text("معاينة HTML")
                                    }
                                }
                            }
                            Text("تمييز تلقائي للكلمات البرمجية والبحث • تراجع/إعادة حتى 100 خطوة • الملفات النصية حتى 512 KB.", color = TextMuted, fontSize = 9.sp)
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("ملفات المشروع", color = Accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    Text(if (directory.isBlank()) "/" else "/$directory", color = TextMuted, fontSize = 9.sp)
                                }
                                TextButton(
                                    onClick = {
                                        val parent = directory.substringBeforeLast('/', "")
                                        onNavigate(parent)
                                    },
                                    enabled = !loading && directory.isNotBlank()
                                ) { Text("مجلد أعلى") }
                                TextButton(onClick = onNewFile, enabled = !loading) { Text("ملف جديد") }
                            }
                            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 155.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                items(entries, key = { it.path }) { entry ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            when {
                                                entry.kind == "directory" -> "📁"
                                                entry.editable -> "📄"
                                                else -> "🖼"
                                            },
                                            fontSize = 13.sp
                                        )
                                        TextButton(
                                            onClick = { onOpenFile(entry) },
                                            enabled = !loading,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(
                                                text = entry.name + if (entry.kind == "file") "  •  ${entry.bytes / 1024} KB" else "/",
                                                color = TextMain,
                                                fontSize = 10.sp
                                            )
                                        }
                                        if (entry.kind == "file" && !entry.editable) {
                                            Text("عرض فقط", color = TextMuted, fontSize = 8.sp)
                                        }
                                    }
                                }
                                if (entries.isEmpty()) {
                                    item { Text("هذا المجلد فارغ. أنشئ ملفًا أو ارفع صورة للمشروع.", color = TextMuted, fontSize = 10.sp) }
                                }
                            }
                        }
                    }
                }
                if (status.isNotBlank()) Text(status, color = TextMuted, fontSize = 10.sp, lineHeight = 14.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onRefresh, enabled = !loading, modifier = Modifier.weight(1f)) { Text("تحديث") }
                    Button(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("إغلاق") }
                }
            }
        }
    }
    if (previewVisible) {
        AlertDialog(
            onDismissRequest = { previewVisible = false },
            containerColor = Panel,
            title = { Text("معاينة محلية آمنة", color = TextMain, fontWeight = FontWeight.Bold) },
            text = {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().height(420.dp),
                    factory = { viewContext ->
                        WebView(viewContext).apply {
                            settings.javaScriptEnabled = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.blockNetworkLoads = true
                            settings.blockNetworkImage = true
                            loadDataWithBaseURL(null, editorContent, "text/html", "UTF-8", null)
                        }
                    },
                    update = { view -> view.loadDataWithBaseURL(null, editorContent, "text/html", "UTF-8", null) }
                )
            },
            confirmButton = { TextButton(onClick = { previewVisible = false }) { Text("إغلاق") } }
        )
    }
    if (historyVisible) {
        AlertDialog(
            onDismissRequest = { historyVisible = false },
            containerColor = Panel,
            title = { Text("سجل نسخ الملف", color = TextMain, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(editorPath, color = Accent, fontSize = 11.sp)
                    if (fileHistoryLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Accent)
                            Text("جارٍ التحميل…", color = TextMuted, fontSize = 11.sp)
                        }
                    }
                    if (fileHistoryStatus.isNotBlank()) Text(fileHistoryStatus, color = TextMuted, fontSize = 10.sp)
                    if (firstCompareVersionId != null) {
                        Text("تم اختيار النسخة #$firstCompareVersionId. اختر نسخة ثانية لمقارنة النسختين.", color = Accent, fontSize = 9.sp)
                    }
                    if (diffLoading) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = Accent)
                            Text("جارٍ تحضير المقارنة…", color = TextMuted, fontSize = 10.sp)
                        }
                    }
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(fileVersions, key = { it.id }) { version ->
                            Card(colors = CardDefaults.cardColors(containerColor = Panel2), shape = RoundedCornerShape(10.dp)) {
                                Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("نسخة #${version.id}", color = Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                    Text(version.createdAt, color = TextMuted, fontSize = 9.sp)
                                    val sourceLabel = when (version.source) {
                                        "agent_write" -> "تعديل بواسطة NOVA"
                                        "editor_save" -> "حفظ يدوي"
                                        "restore_before" -> "حالة قبل الاستعادة"
                                        else -> "تعديل ملف"
                                    }
                                    Text("الحجم: ${version.bytes} بايت • $sourceLabel", color = TextMuted, fontSize = 9.sp)
                                    Text("SHA-256: ${version.sha256.take(16)}…", color = TextMuted, fontSize = 8.sp)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                        OutlinedButton(
                                            onClick = {
                                                val first = firstCompareVersionId
                                                if (first == null || first == version.id) {
                                                    firstCompareVersionId = if (first == version.id) null else version.id
                                                } else {
                                                    firstCompareVersionId = null
                                                    onCompareVersions(first, version.id)
                                                }
                                            },
                                            enabled = !loading && !fileHistoryLoading && !diffLoading,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text(if (firstCompareVersionId == version.id) "إلغاء الاختيار" else "اختيار للمقارنة", fontSize = 9.sp)
                                        }
                                        OutlinedButton(
                                            onClick = { onCompareVersions(version.id, null) },
                                            enabled = !loading && !fileHistoryLoading && !diffLoading,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("مقارنة بالحالي", fontSize = 9.sp) }
                                    }
                                    OutlinedButton(
                                        onClick = { pendingRestoreVersion = version },
                                        enabled = !loading && !fileHistoryLoading && !diffLoading,
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("استعادة هذه النسخة", fontSize = 10.sp) }
                                }
                            }
                        }
                        if (fileVersions.isEmpty() && !fileHistoryLoading) {
                            item { Text("لا توجد نقاط رجوع لهذا الملف. تظهر النسخ بعد أول تعديل لملف موجود.", color = TextMuted, fontSize = 10.sp) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { historyVisible = false }) { Text("إغلاق") } }
        )
    }
    pendingRestoreVersion?.let { selected ->
        AlertDialog(
            onDismissRequest = { pendingRestoreVersion = null },
            containerColor = Panel,
            title = { Text("تأكيد استعادة الملف؟", color = TextMain) },
            text = {
                Text(
                    "سيتم استعادة ${selected.path} إلى النسخة #${selected.id}. سيحفظ NOVA الحالة الحالية كنقطة رجوع جديدة قبل الاستبدال. أي نص غير محفوظ داخل المحرر سيُستبدل عند إعادة تحميل الملف.",
                    color = TextMuted,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                Button(onClick = {
                    pendingRestoreVersion = null
                    historyVisible = false
                    onRestoreVersion(selected)
                }) { Text("تأكيد الاستعادة") }
            },
            dismissButton = { TextButton(onClick = { pendingRestoreVersion = null }) { Text("إلغاء") } }
        )
    }
}

@Composable
private fun ProjectDiffDialog(
    diff: ProjectFileDiff,
    status: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = { Text("مقارنة تغييرات الملف", color = TextMain, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(diff.path, color = Accent, fontSize = 11.sp)
                Text("من ${diff.fromLabel} إلى ${diff.toLabel}", color = TextMuted, fontSize = 9.sp)
                if (status.isNotBlank()) Text(status, color = TextMuted, fontSize = 9.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("+${diff.additions} إضافة", color = Color(0xFF72D6A0), fontSize = 10.sp)
                    Text("-${diff.deletions} حذف", color = Color(0xFFFF8585), fontSize = 10.sp)
                }
                if (diff.identical) {
                    Text("لا توجد تغييرات في الأسطر.", color = TextMain, fontSize = 12.sp)
                }
                if (diff.newlineChanged || diff.lineEndingsChanged) {
                    Text("تنبيه: يوجد اختلاف في نوع نهاية الأسطر أو وجود سطر أخير جديد.", color = TextMuted, fontSize = 9.sp)
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 390.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(diff.lines) { line ->
                        val marker = when (line.kind) {
                            "add" -> "+"
                            "remove" -> "−"
                            "meta" -> "…"
                            else -> " "
                        }
                        val tint = when (line.kind) {
                            "add" -> Color(0xFF72D6A0)
                            "remove" -> Color(0xFFFF8585)
                            "meta" -> Accent
                            else -> TextMuted
                        }
                        val lineNumbers = when {
                            line.kind == "add" -> "—:${line.newLine ?: ""}"
                            line.kind == "remove" -> "${line.oldLine ?: ""}:—"
                            line.kind == "context" -> "${line.oldLine ?: ""}:${line.newLine ?: ""}"
                            else -> ""
                        }
                        Text(
                            text = "$marker $lineNumbers  ${line.text}",
                            color = tint,
                            fontSize = 9.sp,
                            lineHeight = 13.sp
                        )
                    }
                }
                if (diff.truncated) {
                    Text("تم اختصار المقارنة بسبب حجم الملف. قسّم الملف لعرض الفروقات كاملة.", color = Color(0xFFFFC66D), fontSize = 9.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } }
    )
}

private fun novaCodeTransformation(path: String, search: String): VisualTransformation {
    val extension = path.substringAfterLast('.', "").lowercase()
    return VisualTransformation { source ->
        val builder = AnnotatedString.Builder(source.text)
        val keywordColor = Color(0xFFB9A0FF)
        val stringColor = Color(0xFF9AD7A0)
        val commentColor = Color(0xFF8194A8)
        val numberColor = Color(0xFFFFC782)
        val keywordPattern = when (extension) {
            "kt", "kts", "java" -> Regex("\\b(class|object|fun|val|var|return|if|else|when|for|while|private|public|protected|internal|override|suspend|data|interface|import|package|true|false|null)\\b")
            "py" -> Regex("\\b(def|class|return|if|elif|else|for|while|import|from|as|try|except|finally|with|async|await|True|False|None|pass|raise)\\b")
            "js", "ts", "jsx", "tsx", "html", "css", "json" -> Regex("\\b(const|let|var|function|return|if|else|for|while|class|new|this|async|await|import|export|default|true|false|null|undefined)\\b")
            else -> Regex("\\b(TODO|FIXME|NOTE)\\b")
        }
        keywordPattern.findAll(source.text).forEach { builder.addStyle(SpanStyle(color = keywordColor), it.range.first, it.range.last + 1) }
        Regex("\\\"([^\\\"\\\\]|\\\\.)*\\\"|'([^'\\\\]|\\\\.)*'|`[^`]*`").findAll(source.text).forEach {
            builder.addStyle(SpanStyle(color = stringColor), it.range.first, it.range.last + 1)
        }
        Regex("//[^\\n]*|#[^\\n]*|/\\*[\\s\\S]*?\\*/").findAll(source.text).forEach {
            builder.addStyle(SpanStyle(color = commentColor), it.range.first, it.range.last + 1)
        }
        Regex("\\b\\d+(?:\\.\\d+)?\\b").findAll(source.text).forEach {
            builder.addStyle(SpanStyle(color = numberColor), it.range.first, it.range.last + 1)
        }
        if (search.isNotBlank()) {
            Regex(Regex.escape(search), RegexOption.IGNORE_CASE).findAll(source.text).forEach {
                builder.addStyle(SpanStyle(background = Color(0xFF66551E), color = Color.White), it.range.first, it.range.last + 1)
            }
        }
        TransformedText(builder.toAnnotatedString(), OffsetMapping.Identity)
    }
}

private fun openSafePreview(context: android.content.Context, rawUrl: String) {
    val uri = Uri.parse(rawUrl)
    val scheme = uri.scheme?.lowercase()
    val host = uri.host?.lowercase()
    val localHttp = scheme == "http" && (host == "127.0.0.1" || host == "10.0.2.2")
    val secureRemote = scheme == "https" && !host.isNullOrBlank()
    require((localHttp || secureRemote) && uri.userInfo == null) { "يُسمح بمعاينات HTTPS أو الخادم المحلي فقط." }
    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
}

private fun readLimitedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(output.size() + count <= maxBytes) { "حجم الصورة يتجاوز 5 MB." }
        output.write(buffer, 0, count)
    }
    val result = output.toByteArray()
    require(result.isNotEmpty()) { "ملف الصورة فارغ." }
    return result
}

private fun startApprovedDeviceAction(context: android.content.Context, action: PendingDeviceAction) {
    val intent = when (action.action) {
        "open_app" -> {
            val packageName = action.packageName ?: throw IllegalArgumentException("اسم التطبيق غير موجود.")
            require(packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+){1,8}"))) { "اسم حزمة التطبيق غير صالح." }
            context.packageManager.getLaunchIntentForPackage(packageName)
                ?: throw IllegalStateException("التطبيق غير مثبت أو لا يملك شاشة تشغيل ظاهرة.")
        }
        "open_url" -> {
            val url = action.url ?: throw IllegalArgumentException("الرابط غير موجود.")
            val uri = Uri.parse(url)
            require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
                "يسمح بفتح روابط HTTPS فقط."
            }
            Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        }
        "open_settings" -> when (action.settingsPage) {
            "home" -> Intent(Settings.ACTION_SETTINGS)
            "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
            "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
            "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
            "notifications" -> if (Build.VERSION.SDK_INT >= 33) {
                Intent(Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS)
            } else {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            "battery" -> Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            "privacy" -> if (Build.VERSION.SDK_INT >= 29) Intent(Settings.ACTION_PRIVACY_SETTINGS) else Intent(Settings.ACTION_SETTINGS)
            else -> throw IllegalArgumentException("صفحة إعدادات غير مدعومة.")
        }
        else -> throw IllegalArgumentException("نوع إجراء غير مدعوم.")
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
}

private fun requestOverlayPermissionOrStart(
    context: android.content.Context,
    launchSettings: (Intent) -> Unit
) {
    if (Settings.canDrawOverlays(context)) {
        startFloatingRobot(context)
        Toast.makeText(context, "روبوت NOVA يعمل الآن فوق التطبيقات", Toast.LENGTH_SHORT).show()
    } else {
        val permissionIntent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        launchSettings(permissionIntent)
    }
}

private fun startFloatingRobot(context: android.content.Context) {
    val serviceIntent = Intent(context, FloatingRobotService::class.java)
    ContextCompat.startForegroundService(context, serviceIntent)
}

@Composable
private fun MessageCard(message: ChatMessage, onOpenPreview: (String) -> Unit) {
    val isUser = message.role == "user"
    val isSteps = message.role == "steps"
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = when { isUser -> Color(0xFF173354); isSteps -> Color(0xFF192D28); else -> Panel }),
        shape = RoundedCornerShape(17.dp)
    ) {
        Column(Modifier.padding(13.dp)) {
            Text(when { isUser -> "أنت"; isSteps -> "سجل التنفيذ"; else -> "NOVA" }, color = if (isSteps) Color(0xFF8FE1BA) else Accent, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(5.dp))
            Text(message.text, color = TextMain, fontSize = 13.sp, lineHeight = 20.sp)
            message.previewUrl?.let { url ->
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { onOpenPreview(url) }) { Text("فتح المعاينة") }
                Text(url, color = TextMuted, fontSize = 9.sp)
            }
        }
    }
}

@Composable
private fun SettingsDialog(
    initialUrl: String,
    initialToken: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
    onTest: (String, String, (String) -> Unit) -> Unit
) {
    var url by remember { mutableStateOf(initialUrl) }
    var token by remember { mutableStateOf(initialToken) }
    var status by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Panel,
        title = { Text("ربط خادم NOVA", color = TextMain) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("يحتاج التطبيق خادمًا متصلًا بنموذج لغوي. لا تضع مفتاح مزود الذكاء الاصطناعي هنا؛ ضع رمز NOVA الخاص بخادمك فقط.", color = TextMuted, fontSize = 11.sp)
                OutlinedTextField(value = url, onValueChange = { url = it }, modifier = Modifier.fillMaxWidth(), label = { Text("رابط الخادم HTTPS") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                OutlinedTextField(value = token, onValueChange = { token = it }, modifier = Modifier.fillMaxWidth(), label = { Text("رمز وصول NOVA") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                if (status.isNotBlank()) Text(status, color = TextMuted, fontSize = 11.sp)
            }
        },
        confirmButton = { Button(onClick = { onSave(url, token) }, enabled = url.isNotBlank() && token.isNotBlank()) { Text("حفظ") } },
        dismissButton = {
            Row {
                TextButton(onClick = { onTest(url, token) { status = it } }, enabled = url.isNotBlank() && token.isNotBlank()) { Text("اختبار") }
                TextButton(onClick = onDismiss) { Text("إغلاق") }
            }
        }
    )
}
