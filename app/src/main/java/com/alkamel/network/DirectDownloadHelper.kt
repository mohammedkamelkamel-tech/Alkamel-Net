package com.alkamel.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DirectDownloadHelper(
    context: Context,
    private val onEvent: (DownloadEvent) -> Unit
) {

    enum class TaskStatus {
        DOWNLOADING,
        PAUSED,
        COMPLETED,
        FAILED,
        CANCELED
    }

    data class DownloadTaskSnapshot(
        val id: String,
        val fileName: String,
        val mimeType: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val supportsRange: Boolean,
        val status: TaskStatus,
        val userPaused: Boolean,
        val savedUri: String?,
        val errorMessage: String?,
        val updatedAt: Long
    ) {
        val progressPercent: Int
            get() = if (totalBytes > 0L) {
                ((downloadedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                -1
            }
    }

    sealed class DownloadEvent {
        data class Started(val taskId: String, val fileName: String) : DownloadEvent()
        data class Completed(val taskId: String, val fileName: String, val uri: Uri, val mimeType: String) : DownloadEvent()
        data class Failed(val taskId: String, val fileName: String, val reason: String) : DownloadEvent()
        data class Notice(val message: String) : DownloadEvent()
        data class TasksChanged(val tasks: List<DownloadTaskSnapshot>) : DownloadEvent()
    }

    data class Request(
        val url: String,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val mimeType: String? = null,
        val referer: String? = null,
        val suggestedFileName: String? = null,
        val contentTitle: String? = null
    )

    private data class PersistedTask(
        val id: String,
        val notificationId: Int,
        val url: String,
        var resolvedUrl: String,
        val userAgent: String?,
        var contentDisposition: String?,
        var mimeType: String,
        val referer: String?,
        val suggestedFileName: String?,
        val contentTitle: String?,
        var cookieSnapshot: String?,
        var fileName: String,
        val partFileName: String,
        var downloadedBytes: Long,
        var totalBytes: Long,
        var supportsRange: Boolean,
        var eTag: String?,
        var lastModified: String?,
        var status: TaskStatus,
        var userPaused: Boolean,
        var savedUri: String?,
        var errorMessage: String?,
        val createdAt: Long,
        var updatedAt: Long
    ) {
        fun toSnapshot(): DownloadTaskSnapshot = DownloadTaskSnapshot(
            id = id,
            fileName = fileName,
            mimeType = mimeType,
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            supportsRange = supportsRange,
            status = status,
            userPaused = userPaused,
            savedUri = savedUri,
            errorMessage = errorMessage,
            updatedAt = updatedAt
        )

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("notificationId", notificationId)
            put("url", url)
            put("resolvedUrl", resolvedUrl)
            put("userAgent", userAgent ?: JSONObject.NULL)
            put("contentDisposition", contentDisposition ?: JSONObject.NULL)
            put("mimeType", mimeType)
            put("referer", referer ?: JSONObject.NULL)
            put("suggestedFileName", suggestedFileName ?: JSONObject.NULL)
            put("contentTitle", contentTitle ?: JSONObject.NULL)
            put("cookieSnapshot", cookieSnapshot ?: JSONObject.NULL)
            put("fileName", fileName)
            put("partFileName", partFileName)
            put("downloadedBytes", downloadedBytes)
            put("totalBytes", totalBytes)
            put("supportsRange", supportsRange)
            put("eTag", eTag ?: JSONObject.NULL)
            put("lastModified", lastModified ?: JSONObject.NULL)
            put("status", status.name)
            put("userPaused", userPaused)
            put("savedUri", savedUri ?: JSONObject.NULL)
            put("errorMessage", errorMessage ?: JSONObject.NULL)
            put("createdAt", createdAt)
            put("updatedAt", updatedAt)
        }

        companion object {
            fun fromJson(obj: JSONObject): PersistedTask? {
                val id = obj.optString("id").trim()
                val url = obj.optString("url").trim()
                val fileName = obj.optString("fileName").trim()
                val partFileName = obj.optString("partFileName").trim()
                if (id.isEmpty() || url.isEmpty() || partFileName.isEmpty()) return null
                val status = runCatching {
                    TaskStatus.valueOf(obj.optString("status", TaskStatus.PAUSED.name))
                }.getOrDefault(TaskStatus.PAUSED)
                return PersistedTask(
                    id = id,
                    notificationId = obj.optInt("notificationId", 8201),
                    url = url,
                    resolvedUrl = obj.optString("resolvedUrl").ifBlank { url },
                    userAgent = obj.optString("userAgent").takeIf { it.isNotBlank() && it != "null" },
                    contentDisposition = obj.optString("contentDisposition").takeIf { it.isNotBlank() && it != "null" },
                    mimeType = obj.optString("mimeType").ifBlank { "application/octet-stream" },
                    referer = obj.optString("referer").takeIf { it.isNotBlank() && it != "null" },
                    suggestedFileName = obj.optString("suggestedFileName").takeIf { it.isNotBlank() && it != "null" },
                    contentTitle = obj.optString("contentTitle").takeIf { it.isNotBlank() && it != "null" },
                    cookieSnapshot = obj.optString("cookieSnapshot").takeIf { it.isNotBlank() && it != "null" },
                    fileName = fileName.ifBlank { ensureBrandPrefix("ملف.bin") },
                    partFileName = partFileName,
                    downloadedBytes = obj.optLong("downloadedBytes", 0L).coerceAtLeast(0L),
                    totalBytes = obj.optLong("totalBytes", -1L),
                    supportsRange = obj.optBoolean("supportsRange", false),
                    eTag = obj.optString("eTag").takeIf { it.isNotBlank() && it != "null" },
                    lastModified = obj.optString("lastModified").takeIf { it.isNotBlank() && it != "null" },
                    status = status,
                    userPaused = obj.optBoolean("userPaused", false),
                    savedUri = obj.optString("savedUri").takeIf { it.isNotBlank() && it != "null" },
                    errorMessage = obj.optString("errorMessage").takeIf { it.isNotBlank() && it != "null" },
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
                )
            }
        }
    }

    private data class BlobSession(
        val tempFile: File,
        val output: FileOutputStream,
        val suggestedName: String?,
        val contentTitle: String?,
        val mimeType: String?,
        var bytesWritten: Long = 0L
    )

    companion object {
        private const val TAG = "AlkamelDownload"
        private const val CHANNEL_ID = "alkamel_direct_downloads"
        private const val CHANNEL_NAME = "تنزيلات شبكة الكامل"
        private const val PREFS_NAME = "alkamel_downloads_state_v2"
        private const val PREFS_KEY_TASKS = "tasks_json"
        private const val STAGING_DIR_NAME = "alkamel_downloads"
        const val BRAND_PREFIX = "شبكة الكامل - "

        const val ACTION_DOWNLOAD_PAUSE = "com.alkamel.network.action.DOWNLOAD_PAUSE"
        const val ACTION_DOWNLOAD_RESUME = "com.alkamel.network.action.DOWNLOAD_RESUME"
        const val ACTION_DOWNLOAD_CANCEL = "com.alkamel.network.action.DOWNLOAD_CANCEL"
        const val EXTRA_DOWNLOAD_TASK_ID = "extra_download_task_id"

        private const val MAX_REDIRECTS = 10
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val PROGRESS_UI_INTERVAL_MS = 450L
        private const val PERSIST_INTERVAL_MS = 1_500L
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val EXTRA_MIME_BY_EXT = mapOf(
            "mp4" to "video/mp4",
            "m4v" to "video/x-m4v",
            "mkv" to "video/x-matroska",
            "avi" to "video/x-msvideo",
            "mov" to "video/quicktime",
            "webm" to "video/webm",
            "flv" to "video/x-flv",
            "wmv" to "video/x-ms-wmv",
            "ts" to "video/mp2t",
            "3gp" to "video/3gpp",
            "mp3" to "audio/mpeg",
            "m4a" to "audio/mp4",
            "aac" to "audio/aac",
            "ogg" to "audio/ogg",
            "wav" to "audio/wav",
            "flac" to "audio/flac",
            "apk" to "application/vnd.android.package-archive",
            "xapk" to "application/octet-stream",
            "zip" to "application/zip",
            "rar" to "application/vnd.rar",
            "7z" to "application/x-7z-compressed",
            "tar" to "application/x-tar",
            "gz" to "application/gzip",
            "pdf" to "application/pdf",
            "epub" to "application/epub+zip",
            "srt" to "application/x-subrip",
            "ass" to "text/plain",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "png" to "image/png",
            "webp" to "image/webp"
        )

        private val GENERIC_SCRIPT_EXTS = setOf(
            "php", "asp", "aspx", "jsp", "cgi", "htm", "html", "bin", "do", "action", "cfm"
        )

        private val GENERIC_BASE_NAMES = setOf(
            "download", "downloads", "file", "files", "video", "videos", "stream", "media",
            "watch", "play", "player", "index", "get", "item", "movie", "episode", "clip",
            "alkamel_download", "document", "attachment", "dl", "fetch", "content", "blob",
            "source", "master", "output", "untitled", "unknown", "raw", "data", "asset",
            "jellyfin", "home", "الاستراحة", "الاستراحة الأولى", "الاستراحة الثانية", "الاستراحة الثالثة",
            "شبكة الكامل", "تحميل", "تنزيل", "ملف", "فيديو", "مشاهدة"
        )

        private val SITE_TITLE_NOISE_PATTERNS = listOf(
            Regex("\\s*[|\\-–—•·]+\\s*(Jellyfin|الاستراحة(\\s*(الأولى|الثانية|الثالثة))?|شبكة الكامل|Alkamel[-\\s]?Net|Home|الرئيسية|مشاهدة وتحميل|تحميل مباشر)\\s*$", RegexOption.IGNORE_CASE),
            Regex("^(Jellyfin|الاستراحة(\\s*(الأولى|الثانية|الثالثة))?|شبكة الكامل|Alkamel[-\\s]?Net)\\s*[|\\-–—•·:]+\\s*", RegexOption.IGNORE_CASE),
            Regex("^(مشاهدة وتحميل|مشاهدة|تحميل مباشر|تحميل|تنزيل)\\s+", RegexOption.IGNORE_CASE)
        )

        @Volatile
        private var sharedEngine: Engine? = null

        private fun getEngine(context: Context): Engine {
            return sharedEngine ?: synchronized(this) {
                sharedEngine ?: Engine(context.applicationContext).also { sharedEngine = it }
            }
        }

        fun dispatchNotificationAction(context: Context, action: String, taskId: String) {
            val engine = getEngine(context)
            when (action) {
                ACTION_DOWNLOAD_PAUSE -> engine.pauseDownload(taskId)
                ACTION_DOWNLOAD_RESUME -> engine.resumeDownload(taskId)
                ACTION_DOWNLOAD_CANCEL -> engine.cancelDownload(taskId)
            }
        }

        fun ensureBrandPrefix(rawFileName: String): String {
            val cleaned = sanitizeFileName(rawFileName)
            val withoutDuplicate = cleaned
                .replace(Regex("^شبكة\\s+الكامل\\s*[-–—_:]*\\s*"), "")
                .trim()
                .trimStart('-', '–', '—', '_', '.', ' ')
            val core = if (withoutDuplicate.isBlank()) "ملف" else withoutDuplicate
            return "$BRAND_PREFIX$core"
        }

        fun sanitizeFileName(raw: String): String {
            val cleaned = raw
                .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trim('.')
            if (cleaned.isEmpty()) return "ملف"
            val dot = cleaned.lastIndexOf('.')
            return if (dot > 0 && dot >= cleaned.length - 10) {
                val base = cleaned.substring(0, dot).trim().trim('.', '-', '_').take(110).trim()
                val ext = cleaned.substring(dot).lowercase(Locale.US).replace(Regex("[^a-z0-9.]"), "")
                val safeBase = if (base.isEmpty()) "ملف" else base
                if (ext.length in 2..8) "$safeBase$ext" else safeBase
            } else {
                cleaned.take(110).trim().ifEmpty { "ملف" }
            }
        }

        fun formatByteSize(bytes: Long): String {
            if (bytes < 0L) return "غير معروف"
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
            return String.format(Locale.US, "%.2f GB", mb / 1024.0)
        }
    }

    private val engine: Engine = getEngine(context)

    init {
        engine.attachUiListener(onEvent)
    }

    fun restoreAndAutoResume() {
        engine.restoreAndAutoResume()
    }

    fun getTasksSnapshot(): List<DownloadTaskSnapshot> = engine.getTasksSnapshot()

    fun startHttpDownload(request: Request) {
        engine.startHttpDownload(request)
    }

    fun pauseDownload(taskId: String) {
        engine.pauseDownload(taskId)
    }

    fun resumeDownload(taskId: String) {
        engine.resumeDownload(taskId)
    }

    fun cancelDownload(taskId: String) {
        engine.cancelDownload(taskId)
    }

    fun dismissTask(taskId: String) {
        engine.dismissTask(taskId)
    }

    fun startBase64Download(
        base64Payload: String,
        suggestedName: String?,
        mimeType: String?,
        contentTitle: String? = null
    ) {
        engine.startBase64Download(base64Payload, suggestedName, mimeType, contentTitle)
    }

    fun beginBlobSession(
        suggestedName: String?,
        mimeType: String?,
        contentTitle: String? = null
    ): String {
        return engine.beginBlobSession(suggestedName, mimeType, contentTitle)
    }

    fun appendBlobChunk(sessionId: String, base64Chunk: String) {
        engine.appendBlobChunk(sessionId, base64Chunk)
    }

    fun finishBlobSession(sessionId: String) {
        engine.finishBlobSession(sessionId)
    }

    fun failBlobSession(sessionId: String, reason: String?) {
        engine.failBlobSession(sessionId, reason)
    }

    fun createOpenFileIntent(uri: Uri, mimeType: String): Intent {
        return engine.createOpenFileIntent(uri, mimeType)
    }

    fun shutdown(isAppExiting: Boolean = false) {
        engine.detachUiListener(onEvent, isAppExiting)
    }

    private class Engine(private val appContext: Context) {
        private val mainHandler = Handler(Looper.getMainLooper())
        private val executor = Executors.newCachedThreadPool()
        private val notificationIdSeq = AtomicInteger(8200)
        private val generationSeq = AtomicLong(1L)
        private val stateLock = Any()

        private val tasks = LinkedHashMap<String, PersistedTask>()
        private val activeConnections = ConcurrentHashMap<String, HttpURLConnection>()
        private val activeGenerations = ConcurrentHashMap<String, Long>()
        private val blobSessions = ConcurrentHashMap<String, BlobSession>()

        @Volatile
        private var uiListener: ((DownloadEvent) -> Unit)? = null

        @Volatile
        private var restoredOnce = false

        @Volatile
        private var appExiting = false

        init {
            ensureNotificationChannel()
            loadPersistedTasksLocked()
        }

        fun attachUiListener(listener: (DownloadEvent) -> Unit) {
            appExiting = false
            uiListener = listener
            emitTasksChanged()
        }

        fun detachUiListener(listener: (DownloadEvent) -> Unit, isAppExiting: Boolean) {
            if (uiListener === listener) {
                uiListener = null
            }
            if (isAppExiting) {
                prepareForAppExit()
            }
        }

        fun getTasksSnapshot(): List<DownloadTaskSnapshot> = synchronized(stateLock) {
            tasks.values.sortedByDescending { it.updatedAt }.map { it.toSnapshot() }
        }

        fun restoreAndAutoResume() {
            appExiting = false
            val toResume = mutableListOf<PersistedTask>()
            val toShowPaused = mutableListOf<PersistedTask>()

            synchronized(stateLock) {
                if (!restoredOnce) {
                    loadPersistedTasksLocked()
                    restoredOnce = true
                }
                val now = System.currentTimeMillis()
                val staleIds = mutableListOf<String>()
                for (task in tasks.values) {
                    if (task.status == TaskStatus.CANCELED) {
                        staleIds.add(task.id)
                        continue
                    }
                    if (task.status == TaskStatus.COMPLETED && (now - task.updatedAt) > 12L * 60L * 60L * 1000L) {
                        staleIds.add(task.id)
                        continue
                    }
                    if (task.status == TaskStatus.DOWNLOADING || task.status == TaskStatus.PAUSED || task.status == TaskStatus.FAILED) {
                        val partFile = partFileFor(task.partFileName)
                        if (partFile.exists()) {
                            task.downloadedBytes = partFile.length()
                        } else {
                            task.downloadedBytes = 0L
                        }
                    }
                    when {
                        task.status == TaskStatus.DOWNLOADING && !task.userPaused -> {
                            if (!activeConnections.containsKey(task.id) && !activeGenerations.containsKey(task.id)) {
                                toResume.add(task)
                            }
                        }
                        task.status == TaskStatus.PAUSED || task.userPaused -> {
                            task.status = TaskStatus.PAUSED
                            task.userPaused = true
                            toShowPaused.add(task)
                        }
                    }
                }
                staleIds.forEach { tasks.remove(it) }
                persistTasksLocked()
            }

            toShowPaused.forEach { task ->
                postPausedNotification(task)
            }
            toResume.forEach { task ->
                Log.i(TAG, "Auto-resuming unfinished download on app launch: id=${task.id} file=${task.fileName} bytes=${task.downloadedBytes}")
                launchTaskWorker(task)
            }
            emitTasksChanged()
        }

        fun startHttpDownload(request: Request) {
            appExiting = false
            val initialMime = resolveEffectiveMimeType(
                responseMime = null,
                hintMime = request.mimeType,
                fileName = request.contentDisposition ?: request.suggestedFileName ?: request.url
            )
            val initialFileName = resolveBrandedFileName(
                url = request.url,
                contentDisposition = request.contentDisposition,
                mimeType = initialMime,
                suggestedFileName = request.suggestedFileName,
                contentTitle = request.contentTitle
            )

            // If the exact same URL is already paused or failed, resume it cleanly instead of duplicating.
            val existingToResume: PersistedTask? = synchronized(stateLock) {
                tasks.values.firstOrNull {
                    (it.url == request.url || it.resolvedUrl == request.url) &&
                        (it.status == TaskStatus.PAUSED || it.status == TaskStatus.FAILED || it.status == TaskStatus.DOWNLOADING)
                }
            }
            if (existingToResume != null) {
                if (existingToResume.status == TaskStatus.DOWNLOADING && activeGenerations.containsKey(existingToResume.id)) {
                    emitNotice("التنزيل قيد التنفيذ بالفعل: ${existingToResume.fileName}")
                    emitTasksChanged()
                    return
                }
                resumeDownload(existingToResume.id)
                return
            }

            val id = UUID.randomUUID().toString()
            val notifId = nextNotificationId()
            val cookieSnapshot = collectCookies(request.url, request.referer)
            val now = System.currentTimeMillis()
            val task = PersistedTask(
                id = id,
                notificationId = notifId,
                url = request.url,
                resolvedUrl = request.url,
                userAgent = request.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT,
                contentDisposition = request.contentDisposition,
                mimeType = initialMime,
                referer = request.referer,
                suggestedFileName = request.suggestedFileName,
                contentTitle = request.contentTitle,
                cookieSnapshot = cookieSnapshot,
                fileName = initialFileName,
                partFileName = "$id.part",
                downloadedBytes = 0L,
                totalBytes = -1L,
                supportsRange = false,
                eTag = null,
                lastModified = null,
                status = TaskStatus.DOWNLOADING,
                userPaused = false,
                savedUri = null,
                errorMessage = null,
                createdAt = now,
                updatedAt = now
            )

            synchronized(stateLock) {
                tasks[id] = task
                persistTasksLocked()
            }
            Log.i(TAG, "Starting resumable download: id=$id file=$initialFileName url=${request.url} title=${request.contentTitle}")
            emitEvent(DownloadEvent.Started(id, initialFileName))
            emitTasksChanged()
            launchTaskWorker(task)
        }

        fun pauseDownload(taskId: String) {
            val task: PersistedTask
            synchronized(stateLock) {
                val found = tasks[taskId] ?: return
                if (found.status == TaskStatus.COMPLETED || found.status == TaskStatus.CANCELED) return
                found.userPaused = true
                found.status = TaskStatus.PAUSED
                found.errorMessage = null
                found.updatedAt = System.currentTimeMillis()
                val partFile = partFileFor(found.partFileName)
                if (partFile.exists()) {
                    found.downloadedBytes = partFile.length()
                }
                activeGenerations.remove(taskId)
                persistTasksLocked()
                task = found
            }
            disconnectActive(taskId)
            postPausedNotification(task)
            emitTasksChanged()
            Log.i(TAG, "Download paused by user: id=$taskId bytes=${task.downloadedBytes}")
        }

        fun resumeDownload(taskId: String) {
            appExiting = false
            val task: PersistedTask
            synchronized(stateLock) {
                val found = tasks[taskId] ?: return
                if (found.status == TaskStatus.COMPLETED || found.status == TaskStatus.CANCELED) return
                if (found.status == TaskStatus.DOWNLOADING && activeGenerations.containsKey(taskId)) return
                val partFile = partFileFor(found.partFileName)
                found.downloadedBytes = if (partFile.exists()) partFile.length() else 0L
                found.userPaused = false
                found.status = TaskStatus.DOWNLOADING
                found.errorMessage = null
                found.updatedAt = System.currentTimeMillis()
                persistTasksLocked()
                task = found
            }
            emitTasksChanged()
            Log.i(TAG, "Resuming download: id=$taskId from bytes=${task.downloadedBytes}")
            launchTaskWorker(task)
        }

        fun cancelDownload(taskId: String) {
            val removed: PersistedTask?
            synchronized(stateLock) {
                removed = tasks.remove(taskId)
                activeGenerations.remove(taskId)
                if (removed != null) {
                    removed.status = TaskStatus.CANCELED
                    persistTasksLocked()
                }
            }
            disconnectActive(taskId)
            if (removed != null) {
                runCatching { partFileFor(removed.partFileName).delete() }
                cancelNotification(removed.notificationId)
                Log.i(TAG, "Download canceled: id=$taskId file=${removed.fileName}")
            }
            emitTasksChanged()
        }

        fun dismissTask(taskId: String) {
            synchronized(stateLock) {
                val task = tasks[taskId] ?: return
                if (task.status == TaskStatus.COMPLETED || task.status == TaskStatus.FAILED || task.status == TaskStatus.CANCELED) {
                    tasks.remove(taskId)
                    if (task.status == TaskStatus.FAILED) {
                        runCatching { partFileFor(task.partFileName).delete() }
                        cancelNotification(task.notificationId)
                    }
                    persistTasksLocked()
                }
            }
            emitTasksChanged()
        }

        private fun prepareForAppExit() {
            appExiting = true
            val activeIds = mutableListOf<String>()
            synchronized(stateLock) {
                for (task in tasks.values) {
                    if (task.status == TaskStatus.DOWNLOADING && !task.userPaused) {
                        val partFile = partFileFor(task.partFileName)
                        if (partFile.exists()) {
                            task.downloadedBytes = partFile.length()
                        }
                        task.updatedAt = System.currentTimeMillis()
                        activeIds.add(task.id)
                    }
                }
                persistTasksLocked()
            }
            activeIds.forEach { id ->
                activeGenerations.remove(id)
                disconnectActive(id)
            }
            Log.i(TAG, "Prepared ${activeIds.size} active download(s) for automatic resume on next launch")
        }

        private fun launchTaskWorker(task: PersistedTask) {
            val generation = generationSeq.incrementAndGet()
            activeGenerations[task.id] = generation
            postProgressNotification(task)

            executor.execute {
                runResumableDownload(task.id, generation)
            }
        }

        private fun isStillActive(taskId: String, generation: Long): Boolean {
            if (appExiting) return false
            if (activeGenerations[taskId] != generation) return false
            synchronized(stateLock) {
                val task = tasks[taskId] ?: return false
                return task.status == TaskStatus.DOWNLOADING && !task.userPaused
            }
        }

        private fun runResumableDownload(taskId: String, generation: Long) {
            var connection: HttpURLConnection? = null
            var retriedAfter416 = false

            while (isStillActive(taskId, generation)) {
                val taskSnapshot = synchronized(stateLock) { tasks[taskId]?.copy() } ?: return
                val partFile = partFileFor(taskSnapshot.partFileName)
                partFile.parentFile?.mkdirs()

                val existingOffset = if (partFile.exists()) partFile.length() else 0L
                val wifiNetwork = findActiveWifiNetwork()
                val liveCookies = collectCookies(taskSnapshot.resolvedUrl, taskSnapshot.referer)
                val effectiveCookies = liveCookies ?: taskSnapshot.cookieSnapshot

                try {
                    val conn = openRedirectedConnection(
                        startUrl = taskSnapshot.resolvedUrl.ifBlank { taskSnapshot.url },
                        referer = taskSnapshot.referer,
                        userAgent = taskSnapshot.userAgent,
                        cookies = effectiveCookies,
                        rangeOffset = existingOffset,
                        wifiNetwork = wifiNetwork,
                        taskId = taskId
                    )
                    connection = conn
                    activeConnections[taskId] = conn

                    if (!isStillActive(taskId, generation)) {
                        runCatching { conn.disconnect() }
                        return
                    }

                    val responseCode = conn.responseCode
                    val finalUrl = conn.url?.toString() ?: taskSnapshot.resolvedUrl
                    val respDisposition = conn.getHeaderField("Content-Disposition") ?: taskSnapshot.contentDisposition
                    val respMimeHeader = conn.contentType?.substringBefore(';')?.trim()
                    val acceptRanges = conn.getHeaderField("Accept-Ranges").orEmpty()
                    val respETag = conn.getHeaderField("ETag")?.takeIf { it.isNotBlank() }
                    val respLastMod = conn.getHeaderField("Last-Modified")?.takeIf { it.isNotBlank() }
                    val contentRange = conn.getHeaderField("Content-Range")

                    if (responseCode == 416) {
                        val totalFromRange = parseContentRangeTotal(contentRange)
                        runCatching { conn.disconnect() }
                        activeConnections.remove(taskId)
                        if (totalFromRange > 0L && existingOffset >= totalFromRange) {
                            finalizePartFile(taskId, generation, partFile, finalUrl, respDisposition, respMimeHeader)
                            return
                        }
                        if (!retriedAfter416) {
                            retriedAfter416 = true
                            runCatching { partFile.delete() }
                            synchronized(stateLock) {
                                tasks[taskId]?.let {
                                    it.downloadedBytes = 0L
                                    it.totalBytes = -1L
                                    persistTasksLocked()
                                }
                            }
                            continue
                        }
                        throw IOException("رمز الاستجابة 416")
                    }

                    if (responseCode != HttpURLConnection.HTTP_OK && responseCode != HttpURLConnection.HTTP_PARTIAL) {
                        throw IOException("رمز الاستجابة $responseCode")
                    }

                    val isPartial = responseCode == HttpURLConnection.HTTP_PARTIAL && existingOffset > 0L
                    val contentLength = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        conn.contentLengthLong
                    } else {
                        conn.contentLength.toLong()
                    }
                    val totalFromRange = parseContentRangeTotal(contentRange)
                    val computedTotal = when {
                        totalFromRange > 0L -> totalFromRange
                        isPartial && contentLength > 0L -> existingOffset + contentLength
                        !isPartial && contentLength > 0L -> contentLength
                        else -> -1L
                    }

                    val resolvedMime = resolveEffectiveMimeType(
                        responseMime = respMimeHeader,
                        hintMime = taskSnapshot.mimeType,
                        fileName = respDisposition ?: taskSnapshot.suggestedFileName ?: finalUrl
                    )
                    val resolvedFileName = resolveBrandedFileName(
                        url = finalUrl,
                        contentDisposition = respDisposition,
                        mimeType = resolvedMime,
                        suggestedFileName = taskSnapshot.suggestedFileName,
                        contentTitle = taskSnapshot.contentTitle
                    )
                    val finalMime = resolveEffectiveMimeType(
                        responseMime = resolvedMime,
                        hintMime = taskSnapshot.mimeType,
                        fileName = resolvedFileName
                    )

                    val startOffset = if (isPartial) existingOffset else 0L
                    val rangeSupported = isPartial || acceptRanges.contains("bytes", ignoreCase = true)

                    val updatedTask: PersistedTask? = synchronized(stateLock) {
                        tasks[taskId]?.also {
                            it.resolvedUrl = finalUrl
                            it.contentDisposition = respDisposition
                            it.mimeType = finalMime
                            it.fileName = resolvedFileName
                            it.downloadedBytes = startOffset
                            it.totalBytes = computedTotal
                            it.supportsRange = rangeSupported
                            it.eTag = respETag ?: it.eTag
                            it.lastModified = respLastMod ?: it.lastModified
                            it.cookieSnapshot = effectiveCookies ?: it.cookieSnapshot
                            it.updatedAt = System.currentTimeMillis()
                            persistTasksLocked()
                        }?.copy()
                    }
                    if (updatedTask != null) {
                        postProgressNotification(updatedTask)
                        emitTasksChanged()
                    }

                    var writtenBytes = startOffset
                    var lastUiUpdate = 0L
                    var lastPersistUpdate = System.currentTimeMillis()

                    conn.inputStream.use { input ->
                        FileOutputStream(partFile, isPartial).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                if (!isStillActive(taskId, generation)) {
                                    output.flush()
                                    break
                                }
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                writtenBytes += read

                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate >= PROGRESS_UI_INTERVAL_MS) {
                                    lastUiUpdate = now
                                    val snapshotTask = synchronized(stateLock) {
                                        tasks[taskId]?.also {
                                            it.downloadedBytes = writtenBytes
                                            it.updatedAt = now
                                            if (now - lastPersistUpdate >= PERSIST_INTERVAL_MS) {
                                                lastPersistUpdate = now
                                                persistTasksLocked()
                                            }
                                        }?.copy()
                                    }
                                    if (snapshotTask != null && snapshotTask.status == TaskStatus.DOWNLOADING) {
                                        postProgressNotification(snapshotTask)
                                        emitTasksChanged()
                                    }
                                }
                            }
                            output.flush()
                        }
                    }

                    runCatching { conn.disconnect() }
                    activeConnections.remove(taskId)

                    if (!isStillActive(taskId, generation)) {
                        // Sync exact written bytes on pause/exit so resume starts from the exact byte.
                        synchronized(stateLock) {
                            tasks[taskId]?.let {
                                it.downloadedBytes = if (partFile.exists()) partFile.length() else writtenBytes
                                it.updatedAt = System.currentTimeMillis()
                                persistTasksLocked()
                            }
                        }
                        emitTasksChanged()
                        return
                    }

                    // Verify completeness if total size is known.
                    val expectedTotal = synchronized(stateLock) { tasks[taskId]?.totalBytes ?: -1L }
                    val actualLength = partFile.length()
                    if (expectedTotal > 0L && actualLength < expectedTotal) {
                        throw IOException("انقطع الاتصال قبل اكتمال الملف (${formatByteSize(actualLength)} / ${formatByteSize(expectedTotal)})")
                    }

                    finalizePartFile(taskId, generation, partFile, finalUrl, respDisposition, finalMime)
                    return
                } catch (e: Exception) {
                    runCatching { connection?.disconnect() }
                    activeConnections.remove(taskId)

                    // Check if interruption was intentional (user pause, cancel, or app exit).
                    val currentState = synchronized(stateLock) {
                        tasks[taskId]?.also {
                            val partLen = if (partFile.exists()) partFile.length() else it.downloadedBytes
                            it.downloadedBytes = partLen
                            it.updatedAt = System.currentTimeMillis()
                            persistTasksLocked()
                        }?.copy()
                    }
                    if (appExiting || activeGenerations[taskId] != generation || currentState == null) {
                        return
                    }
                    if (currentState.userPaused || currentState.status == TaskStatus.PAUSED) {
                        postPausedNotification(currentState)
                        emitTasksChanged()
                        return
                    }
                    if (currentState.status == TaskStatus.CANCELED) {
                        return
                    }

                    Log.e(TAG, "Download error id=$taskId file=${currentState.fileName}", e)
                    val reason = friendlyErrorReason(e)
                    val failedTask = synchronized(stateLock) {
                        activeGenerations.remove(taskId)
                        tasks[taskId]?.also {
                            it.status = TaskStatus.FAILED
                            it.errorMessage = reason
                            it.updatedAt = System.currentTimeMillis()
                            persistTasksLocked()
                        }?.copy()
                    }
                    if (failedTask != null) {
                        postFailedNotification(failedTask, reason)
                        emitEvent(DownloadEvent.Failed(failedTask.id, failedTask.fileName, reason))
                        emitTasksChanged()
                    }
                    return
                }
            }
        }

        private fun finalizePartFile(
            taskId: String,
            generation: Long,
            partFile: File,
            finalUrl: String,
            disposition: String?,
            mimeHint: String?
        ) {
            val task = synchronized(stateLock) { tasks[taskId]?.copy() } ?: return
            if (!isStillActive(taskId, generation)) return

            val effectiveMime = resolveEffectiveMimeType(
                responseMime = mimeHint,
                hintMime = task.mimeType,
                fileName = task.fileName
            )
            val brandedFileName = ensureBrandPrefix(
                resolveBrandedFileName(
                    url = finalUrl,
                    contentDisposition = disposition ?: task.contentDisposition,
                    mimeType = effectiveMime,
                    suggestedFileName = task.fileName,
                    contentTitle = task.contentTitle
                )
            )
            val totalSize = partFile.length()
            val savedUri = FileInputStream(partFile).use { input ->
                saveStreamToPublicDownloads(
                    fileName = brandedFileName,
                    mimeType = effectiveMime,
                    input = input
                )
            }
            runCatching { partFile.delete() }

            val completedTask = synchronized(stateLock) {
                activeGenerations.remove(taskId)
                tasks[taskId]?.also {
                    it.fileName = brandedFileName
                    it.mimeType = effectiveMime
                    it.downloadedBytes = totalSize
                    it.totalBytes = totalSize
                    it.status = TaskStatus.COMPLETED
                    it.userPaused = false
                    it.savedUri = savedUri.toString()
                    it.errorMessage = null
                    it.updatedAt = System.currentTimeMillis()
                    persistTasksLocked()
                }?.copy()
            } ?: return

            postCompletedNotification(completedTask.notificationId, brandedFileName, savedUri, effectiveMime)
            emitEvent(DownloadEvent.Completed(completedTask.id, brandedFileName, savedUri, effectiveMime))
            emitTasksChanged()
            Log.i(TAG, "Download completed: id=$taskId file=$brandedFileName uri=$savedUri")
        }

        private fun openRedirectedConnection(
            startUrl: String,
            referer: String?,
            userAgent: String?,
            cookies: String?,
            rangeOffset: Long,
            wifiNetwork: Network?,
            taskId: String
        ): HttpURLConnection {
            var currentUrl = startUrl
            var currentReferer = referer
            var redirects = 0

            while (true) {
                val urlObj = URL(currentUrl)
                val conn = openHttpConnection(urlObj, wifiNetwork).apply {
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doInput = true
                    setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT)
                    setRequestProperty("Accept", "*/*")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Connection", "keep-alive")
                    if (!currentReferer.isNullOrBlank()) {
                        setRequestProperty("Referer", currentReferer)
                    }
                    val reqCookies = collectCookies(currentUrl, currentReferer) ?: cookies
                    if (!reqCookies.isNullOrBlank()) {
                        setRequestProperty("Cookie", reqCookies)
                    }
                    if (rangeOffset > 0L) {
                        setRequestProperty("Range", "bytes=$rangeOffset-")
                    }
                }
                activeConnections[taskId] = conn
                conn.connect()
                persistResponseCookies(currentUrl, conn)

                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                    runCatching { conn.disconnect() }
                    if (location.isNullOrBlank() || redirects >= MAX_REDIRECTS) {
                        throw IOException("تعذر متابعة إعادة التوجيه ($code)")
                    }
                    currentReferer = currentUrl
                    currentUrl = URL(urlObj, location).toString()
                    redirects++
                    continue
                }
                return conn
            }
        }

        private fun disconnectActive(taskId: String) {
            val conn = activeConnections.remove(taskId)
            if (conn != null) {
                executor.execute {
                    runCatching { conn.disconnect() }
                }
            }
        }

        private fun parseContentRangeTotal(header: String?): Long {
            if (header.isNullOrBlank()) return -1L
            val slash = header.lastIndexOf('/')
            if (slash < 0 || slash + 1 >= header.length) return -1L
            val tail = header.substring(slash + 1).trim()
            if (tail == "*") return -1L
            return tail.toLongOrNull() ?: -1L
        }

        // ---- Blob & Base64 downloads (also branded with شبكة الكامل - ...) ----

        fun startBase64Download(
            base64Payload: String,
            suggestedName: String?,
            mimeType: String?,
            contentTitle: String? = null
        ) {
            val notificationId = nextNotificationId()
            val headerMime = if (base64Payload.startsWith("data:", ignoreCase = true)) {
                base64Payload.substringAfter("data:").substringBefore(';').substringBefore(',').trim()
            } else {
                ""
            }
            val effectiveMime = resolveEffectiveMimeType(
                responseMime = headerMime,
                hintMime = mimeType,
                fileName = suggestedName ?: contentTitle ?: ""
            )
            val fileName = resolveBrandedFileName(
                url = "",
                contentDisposition = null,
                mimeType = effectiveMime,
                suggestedFileName = suggestedName,
                contentTitle = contentTitle
            )
            val taskId = UUID.randomUUID().toString()
            emitEvent(DownloadEvent.Started(taskId, fileName))
            postSimpleProgressNotification(notificationId, fileName, 0, -1L)

            executor.execute {
                try {
                    val bytes = decodeDataPayload(base64Payload)
                    if (bytes.isEmpty()) throw IOException("بيانات الملف فارغة")
                    val savedUri = bytes.inputStream().use { input ->
                        saveStreamToPublicDownloads(fileName, effectiveMime, input)
                    }
                    postCompletedNotification(notificationId, fileName, savedUri, effectiveMime)
                    emitEvent(DownloadEvent.Completed(taskId, fileName, savedUri, effectiveMime))
                } catch (e: Exception) {
                    Log.e(TAG, "Base64 download failed for $fileName", e)
                    val reason = friendlyErrorReason(e)
                    postSimpleFailedNotification(notificationId, fileName, reason)
                    emitEvent(DownloadEvent.Failed(taskId, fileName, reason))
                }
            }
        }

        fun beginBlobSession(suggestedName: String?, mimeType: String?, contentTitle: String? = null): String {
            val sessionId = UUID.randomUUID().toString()
            return try {
                val stagingDir = File(appContext.cacheDir, "alkamel_blob_downloads").apply { mkdirs() }
                val tempFile = File(stagingDir, "$sessionId.part")
                val output = FileOutputStream(tempFile)
                blobSessions[sessionId] = BlobSession(
                    tempFile = tempFile,
                    output = output,
                    suggestedName = suggestedName,
                    contentTitle = contentTitle,
                    mimeType = mimeType
                )
                val previewName = resolveBrandedFileName(
                    url = "",
                    contentDisposition = null,
                    mimeType = mimeType,
                    suggestedFileName = suggestedName,
                    contentTitle = contentTitle
                )
                emitEvent(DownloadEvent.Started(sessionId, previewName))
                sessionId
            } catch (e: Exception) {
                Log.e(TAG, "Unable to begin blob download session", e)
                emitEvent(DownloadEvent.Failed(sessionId, ensureBrandPrefix(suggestedName ?: "ملف"), friendlyErrorReason(e)))
                ""
            }
        }

        fun appendBlobChunk(sessionId: String, base64Chunk: String) {
            val session = blobSessions[sessionId] ?: return
            try {
                val clean = base64Chunk.replace(Regex("\\s+"), "")
                if (clean.isEmpty()) return
                val bytes = Base64.decode(clean, Base64.DEFAULT)
                synchronized(session) {
                    session.output.write(bytes)
                    session.bytesWritten += bytes.size
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed appending blob chunk for $sessionId", e)
                failBlobSession(sessionId, friendlyErrorReason(e))
            }
        }

        fun finishBlobSession(sessionId: String) {
            val session = blobSessions.remove(sessionId) ?: return
            executor.execute {
                val notificationId = nextNotificationId()
                val effectiveMime = resolveEffectiveMimeType(
                    responseMime = session.mimeType,
                    hintMime = session.mimeType,
                    fileName = session.suggestedName ?: session.contentTitle ?: ""
                )
                val fileName = resolveBrandedFileName(
                    url = "",
                    contentDisposition = null,
                    mimeType = effectiveMime,
                    suggestedFileName = session.suggestedName,
                    contentTitle = session.contentTitle
                )
                try {
                    synchronized(session) {
                        session.output.flush()
                        session.output.close()
                    }
                    if (!session.tempFile.exists() || session.tempFile.length() == 0L) {
                        throw IOException("بيانات الملف فارغة")
                    }
                    val savedUri = FileInputStream(session.tempFile).use { input ->
                        saveStreamToPublicDownloads(fileName, effectiveMime, input)
                    }
                    postCompletedNotification(notificationId, fileName, savedUri, effectiveMime)
                    emitEvent(DownloadEvent.Completed(sessionId, fileName, savedUri, effectiveMime))
                } catch (e: Exception) {
                    Log.e(TAG, "Failed finishing blob download $fileName", e)
                    val reason = friendlyErrorReason(e)
                    postSimpleFailedNotification(notificationId, fileName, reason)
                    emitEvent(DownloadEvent.Failed(sessionId, fileName, reason))
                } finally {
                    runCatching { session.output.close() }
                    runCatching { session.tempFile.delete() }
                }
            }
        }

        fun failBlobSession(sessionId: String, reason: String?) {
            val session = blobSessions.remove(sessionId)
            val fileName = resolveBrandedFileName(
                url = "",
                contentDisposition = null,
                mimeType = session?.mimeType,
                suggestedFileName = session?.suggestedName,
                contentTitle = session?.contentTitle
            )
            if (session != null) {
                runCatching { session.output.close() }
                runCatching { session.tempFile.delete() }
            }
            emitEvent(DownloadEvent.Failed(sessionId.ifBlank { UUID.randomUUID().toString() }, fileName, reason?.ifBlank { null } ?: "تعذر حفظ الملف"))
        }

        private fun decodeDataPayload(payload: String): ByteArray {
            if (!payload.startsWith("data:", ignoreCase = true)) {
                return Base64.decode(payload.replace(Regex("\\s+"), ""), Base64.DEFAULT)
            }
            val commaIndex = payload.indexOf(',')
            if (commaIndex < 0) return ByteArray(0)
            val meta = payload.substring(5, commaIndex)
            val body = payload.substring(commaIndex + 1)
            return if (meta.contains(";base64", ignoreCase = true)) {
                Base64.decode(body.replace(Regex("\\s+"), ""), Base64.DEFAULT)
            } else {
                URLDecoder.decode(body, "UTF-8").toByteArray(Charsets.UTF_8)
            }
        }

        // ---- Public Downloads Export (API 29+ MediaStore / API 24-28 External Public Dir) ----

        private fun saveStreamToPublicDownloads(
            fileName: String,
            mimeType: String,
            input: InputStream
        ): Uri {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                saveViaMediaStore(fileName, mimeType, input)
            } else {
                saveViaLegacyDownloadsDir(fileName, mimeType, input)
            }
        }

        @android.annotation.TargetApi(Build.VERSION_CODES.Q)
        private fun saveViaMediaStore(
            fileName: String,
            mimeType: String,
            input: InputStream
        ): Uri {
            val resolver = appContext.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("تعذر إنشاء ملف في مجلد Downloads")

            try {
                resolver.openOutputStream(uri)?.use { output ->
                    copySimple(input, output)
                } ?: throw IOException("تعذر فتح مجرى الكتابة للملف")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return uri
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        }

        @Suppress("DEPRECATION")
        private fun saveViaLegacyDownloadsDir(
            fileName: String,
            mimeType: String,
            input: InputStream
        ): Uri {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
                throw IOException("تعذر الوصول إلى مجلد Downloads")
            }
            val target = uniqueFile(downloadsDir, fileName)
            try {
                FileOutputStream(target).use { output ->
                    copySimple(input, output)
                }
                MediaScannerConnection.scanFile(
                    appContext,
                    arrayOf(target.absolutePath),
                    arrayOf(mimeType),
                    null
                )
                return FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    target
                )
            } catch (e: Exception) {
                runCatching { target.delete() }
                throw e
            }
        }

        private fun copySimple(input: InputStream, output: OutputStream) {
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }

        private fun uniqueFile(dir: File, fileName: String): File {
            val candidate = File(dir, fileName)
            if (!candidate.exists()) return candidate
            val dot = fileName.lastIndexOf('.')
            val base = if (dot > 0) fileName.substring(0, dot) else fileName
            val ext = if (dot > 0) fileName.substring(dot) else ""
            for (i in 1..999) {
                val next = File(dir, "$base ($i)$ext")
                if (!next.exists()) return next
            }
            return File(dir, "$base-${System.currentTimeMillis()}$ext")
        }

        // ---- Branded Naming & Content Title Resolution ----

        private fun resolveBrandedFileName(
            url: String,
            contentDisposition: String?,
            mimeType: String?,
            suggestedFileName: String?,
            contentTitle: String?
        ): String {
            val dispRaw = parseContentDispositionFileName(contentDisposition)
            val suggestedRaw = suggestedFileName?.trim()?.takeIf { it.isNotEmpty() }
            val urlRaw = extractUrlFileName(url)

            // 1. Determine the most reliable file extension
            val ext = listOfNotNull(
                extractValidExtension(dispRaw),
                extractValidExtension(suggestedRaw),
                extractValidExtension(urlRaw),
                extensionFromMime(mimeType)
            ).firstOrNull().orEmpty().ifBlank {
                when {
                    mimeType?.startsWith("video/", ignoreCase = true) == true -> "mp4"
                    mimeType?.startsWith("audio/", ignoreCase = true) == true -> "mp3"
                    mimeType?.startsWith("image/", ignoreCase = true) == true -> "jpg"
                    else -> ""
                }
            }

            // 2. Clean candidate base names
            val dispBase = cleanBaseName(stripExtension(dispRaw))
            val titleBase = cleanContentTitle(contentTitle)
            val suggestedBase = cleanBaseName(stripExtension(suggestedRaw))
            val urlBase = cleanBaseName(stripExtension(urlRaw))

            val chosenBase = when {
                // If server Content-Disposition gives a rich human-readable name (not generic/numeric ID),
                // prefer it unless contentTitle is Arabic/human-readable and dispBase is cryptic.
                dispBase.isNotEmpty() && !isGenericBaseName(dispBase) -> {
                    if (titleBase.isNotEmpty() && !isGenericBaseName(titleBase) && isCrypticAsciiName(dispBase)) {
                        titleBase
                    } else {
                        dispBase
                    }
                }
                titleBase.isNotEmpty() && !isGenericBaseName(titleBase) -> titleBase
                suggestedBase.isNotEmpty() && !isGenericBaseName(suggestedBase) -> suggestedBase
                urlBase.isNotEmpty() && !isGenericBaseName(urlBase) -> urlBase
                titleBase.isNotEmpty() -> titleBase
                dispBase.isNotEmpty() -> dispBase
                suggestedBase.isNotEmpty() -> suggestedBase
                urlBase.isNotEmpty() -> urlBase
                else -> "ملف"
            }

            val fullName = if (ext.isNotEmpty()) "$chosenBase.$ext" else chosenBase
            return ensureBrandPrefix(fullName)
        }

        private fun cleanContentTitle(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            var cleaned = raw.trim()
            for (pattern in SITE_TITLE_NOISE_PATTERNS) {
                cleaned = pattern.replace(cleaned, "").trim()
            }
            cleaned = stripExtension(cleaned)
            return cleanBaseName(cleaned)
        }

        private fun cleanBaseName(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            return decoded
                .replace(Regex("^شبكة\\s+الكامل\\s*[-–—_:]*\\s*"), "")
                .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), " ")
                .replace('_', ' ')
                .replace(Regex("\\s+"), " ")
                .trim()
                .trim('.', '-', '–', '—', ' ')
                .take(110)
                .trim()
        }

        private fun stripExtension(name: String?): String {
            if (name.isNullOrBlank()) return ""
            val trimmed = name.trim()
            val dot = trimmed.lastIndexOf('.')
            if (dot <= 0) return trimmed
            val ext = trimmed.substring(dot + 1).lowercase(Locale.US)
            return if (ext.length in 2..6 && ext.all { it.isLetterOrDigit() }) {
                trimmed.substring(0, dot)
            } else {
                trimmed
            }
        }

        private fun isGenericBaseName(name: String): Boolean {
            val lower = name.trim().lowercase(Locale.US)
            if (lower.isEmpty() || lower.length <= 1) return true
            if (lower in GENERIC_BASE_NAMES) return true
            if (Regex("^[0-9_\\-\\s]+$").matches(lower)) return true
            if (Regex("^[0-9a-f\\-]{16,}$").matches(lower)) return true
            if (Regex("^(video|file|stream|movie|episode|download|clip|part|media)[\\s_\\-]*[0-9pPkK]*$").matches(lower)) return true
            if (Regex("^(360|480|720|1080|2160|4k)p?$").matches(lower)) return true
            return false
        }

        private fun isCrypticAsciiName(name: String): Boolean {
            // e.g. Jellyfin / CDN item hashes like "a8f92c01b3d4e5f6" or "vid_98123_hd"
            if (Regex("^[0-9a-fA-F\\-_]{12,}$").matches(name)) return true
            val digits = name.count { it.isDigit() }
            if (name.length >= 6 && digits * 2 >= name.length && name.none { it in '\u0600'..'\u06FF' }) return true
            return false
        }

        private fun extractValidExtension(name: String?): String? {
            if (name.isNullOrBlank()) return null
            val clean = name.substringBefore('?').substringBefore('#').trim()
            val dot = clean.lastIndexOf('.')
            if (dot <= 0 || dot >= clean.length - 1) return null
            val ext = clean.substring(dot + 1).lowercase(Locale.US)
            if (ext.length !in 2..6 || !ext.all { it.isLetterOrDigit() }) return null
            if (ext in GENERIC_SCRIPT_EXTS) return null
            return ext
        }

        private fun extractUrlFileName(url: String): String? {
            if (url.isBlank()) return null
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
            for (param in listOf("filename", "file", "name", "title", "dl", "f")) {
                val value = uri.getQueryParameter(param)?.trim()
                if (!value.isNullOrBlank()) {
                    val tail = value.substringAfterLast('/').substringAfterLast('\\')
                    if (tail.isNotBlank()) return tail
                }
            }
            val guessed = runCatching { URLUtil.guessFileName(url, null, null) }.getOrNull()
            val segment = uri.lastPathSegment?.trim()
            return segment?.takeIf { it.isNotBlank() } ?: guessed
        }

        private fun parseContentDispositionFileName(disposition: String?): String? {
            if (disposition.isNullOrBlank()) return null
            val utf8Match = Regex("filename\\*\\s*=\\s*(?:UTF-8''|utf-8''|[^']*''|)([^;\\r\\n]+)", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (utf8Match != null) {
                val raw = utf8Match.groupValues[1].trim().trim('"', '\'')
                val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                if (decoded.isNotBlank()) return decoded
            }
            val quotedMatch = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (quotedMatch != null) {
                val raw = quotedMatch.groupValues[1].trim()
                val decoded = decodeRfc2047OrUrl(raw)
                if (decoded.isNotBlank()) return decoded
            }
            val bareMatch = Regex("filename\\s*=\\s*([^;\\r\\n]+)", RegexOption.IGNORE_CASE)
                .find(disposition)
            if (bareMatch != null) {
                val raw = bareMatch.groupValues[1].trim().trim('"', '\'')
                val decoded = decodeRfc2047OrUrl(raw)
                if (decoded.isNotBlank()) return decoded
            }
            return null
        }

        private fun decodeRfc2047OrUrl(raw: String): String {
            // Handle ISO-8859-1 mojibake UTF-8 bytes sometimes sent by local HTTP servers
            val urlDecoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            if (urlDecoded.any { it.code in 0x00C0..0x00FF } && urlDecoded.none { it in '\u0600'..'\u06FF' }) {
                val reinterpreted = runCatching {
                    String(urlDecoded.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
                }.getOrNull()
                if (!reinterpreted.isNullOrBlank() && reinterpreted.any { it in '\u0600'..'\u06FF' }) {
                    return reinterpreted
                }
            }
            return urlDecoded
        }

        private fun resolveEffectiveMimeType(
            responseMime: String?,
            hintMime: String?,
            fileName: String?
        ): String {
            val ext = extractValidExtension(fileName).orEmpty()
            val byExt = EXTRA_MIME_BY_EXT[ext]
                ?: if (ext.isNotEmpty()) MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) else null
            val cleanResp = responseMime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
            val cleanHint = hintMime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                cleanResp.isNotEmpty() &&
                    cleanResp != "application/octet-stream" &&
                    cleanResp != "binary/octet-stream" &&
                    cleanResp != "application/force-download" &&
                    !cleanResp.startsWith("text/html") -> cleanResp
                !byExt.isNullOrBlank() -> byExt
                cleanHint.isNotEmpty() &&
                    cleanHint != "application/octet-stream" &&
                    cleanHint != "application/force-download" &&
                    !cleanHint.startsWith("text/html") -> cleanHint
                else -> "application/octet-stream"
            }
        }

        private fun extensionFromMime(mimeType: String?): String? {
            val clean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
            if (clean.isEmpty() || clean == "application/octet-stream" || clean == "application/force-download") return null
            EXTRA_MIME_BY_EXT.entries.firstOrNull { it.value == clean }?.let { return it.key }
            return MimeTypeMap.getSingleton().getExtensionFromMimeType(clean)
        }

        // ---- Network & Cookie Helpers ----

        private fun findActiveWifiNetwork(): Network? {
            return try {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return null
                cm.allNetworks.firstOrNull { network ->
                    val caps = cm.getNetworkCapabilities(network)
                    caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun openHttpConnection(url: URL, wifiNetwork: Network?): HttpURLConnection {
            val conn = if (wifiNetwork != null) {
                runCatching { wifiNetwork.openConnection(url) as HttpURLConnection }.getOrNull()
            } else {
                null
            }
            return conn ?: (url.openConnection() as HttpURLConnection)
        }

        private fun collectCookies(targetUrl: String, referer: String?): String? {
            return try {
                val cm = CookieManager.getInstance()
                val cookieMap = LinkedHashMap<String, String>()
                val candidates = linkedSetOf(targetUrl)
                if (!referer.isNullOrBlank()) candidates.add(referer)
                runCatching {
                    val u = URL(targetUrl)
                    val origin = if (u.port > 0) "${u.protocol}://${u.host}:${u.port}/" else "${u.protocol}://${u.host}/"
                    candidates.add(origin)
                }
                if (!referer.isNullOrBlank()) {
                    runCatching {
                        val r = URL(referer)
                        val origin = if (r.port > 0) "${r.protocol}://${r.host}:${r.port}/" else "${r.protocol}://${r.host}/"
                        candidates.add(origin)
                    }
                }
                for (candidate in candidates) {
                    val raw = cm.getCookie(candidate).orEmpty()
                    if (raw.isNotBlank()) {
                        raw.split(';').forEach { part ->
                            val trimmed = part.trim()
                            val eq = trimmed.indexOf('=')
                            if (eq > 0) {
                                val k = trimmed.substring(0, eq).trim()
                                val v = trimmed.substring(eq + 1).trim()
                                if (k.isNotEmpty()) cookieMap[k] = v
                            }
                        }
                    }
                }
                if (cookieMap.isEmpty()) null else cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
            } catch (_: Exception) {
                null
            }
        }

        private fun persistResponseCookies(url: String, conn: HttpURLConnection) {
            try {
                val cm = CookieManager.getInstance()
                val setCookies = conn.headerFields["Set-Cookie"] ?: conn.headerFields["set-cookie"] ?: return
                for (cookie in setCookies) {
                    if (!cookie.isNullOrBlank()) cm.setCookie(url, cookie)
                }
                cm.flush()
            } catch (_: Exception) {
            }
        }

        // ---- Persistence Helpers ----

        private fun partFileFor(partFileName: String): File {
            val dir = File(appContext.filesDir, STAGING_DIR_NAME).apply { mkdirs() }
            return File(dir, partFileName)
        }

        private fun loadPersistedTasksLocked() {
            try {
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val raw = prefs.getString(PREFS_KEY_TASKS, null) ?: return
                val arr = JSONArray(raw)
                var maxNotif = 8200
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val task = PersistedTask.fromJson(obj) ?: continue
                    if (task.notificationId > maxNotif) maxNotif = task.notificationId
                    if (!tasks.containsKey(task.id)) {
                        tasks[task.id] = task
                    }
                }
                if (notificationIdSeq.get() <= maxNotif) {
                    notificationIdSeq.set(maxNotif + 1)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restore persisted download tasks", e)
            }
        }

        private fun persistTasksLocked() {
            try {
                val arr = JSONArray()
                for (task in tasks.values) {
                    arr.put(task.toJson())
                }
                appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREFS_KEY_TASKS, arr.toString())
                    .apply()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to persist download tasks", e)
            }
        }

        private fun nextNotificationId(): Int = notificationIdSeq.incrementAndGet()

        // ---- Notifications (Pause / Resume / Cancel Actions + Open on Complete) ----

        private fun ensureNotificationChannel() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "تقدّم واكتمال تنزيلات الاستراحة في شبكة الكامل"
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }

        private fun canPostNotifications(): Boolean {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                appContext.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        }

        private fun notificationBuilder(): Notification.Builder {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appContext, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appContext)
            }
        }

        private fun controlPendingIntent(action: String, taskId: String, requestCode: Int): PendingIntent {
            val intent = Intent(appContext, DownloadActionReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_DOWNLOAD_TASK_ID, taskId)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getBroadcast(appContext, requestCode, intent, flags)
        }

        private fun openAppPendingIntent(requestCode: Int): PendingIntent {
            val intent = Intent(appContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getActivity(appContext, requestCode, intent, flags)
        }

        @Suppress("DEPRECATION")
        private fun postProgressNotification(task: PersistedTask) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val pct = if (task.totalBytes > 0L) ((task.downloadedBytes * 100L) / task.totalBytes).toInt().coerceIn(0, 100) else -1
            val text = if (pct >= 0) {
                "جارٍ التنزيل • $pct% (${formatByteSize(task.downloadedBytes)} / ${formatByteSize(task.totalBytes)})"
            } else {
                "جارٍ التنزيل • ${formatByteSize(task.downloadedBytes)}"
            }
            val pauseAction = Notification.Action.Builder(
                android.R.drawable.ic_media_pause,
                "إيقاف مؤقت",
                controlPendingIntent(ACTION_DOWNLOAD_PAUSE, task.id, task.notificationId * 10 + 1)
            ).build()
            val cancelAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "إلغاء",
                controlPendingIntent(ACTION_DOWNLOAD_CANCEL, task.id, task.notificationId * 10 + 3)
            ).build()
            val builder = notificationBuilder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(task.fileName)
                .setContentText(text)
                .setContentIntent(openAppPendingIntent(task.notificationId * 10))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(pauseAction)
                .addAction(cancelAction)
            if (pct >= 0) {
                builder.setProgress(100, pct, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            manager.notify(task.notificationId, builder.build())
        }

        @Suppress("DEPRECATION")
        private fun postPausedNotification(task: PersistedTask) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val pct = if (task.totalBytes > 0L) ((task.downloadedBytes * 100L) / task.totalBytes).toInt().coerceIn(0, 100) else -1
            val text = if (pct >= 0) {
                "متوقف مؤقتاً • $pct% (${formatByteSize(task.downloadedBytes)} / ${formatByteSize(task.totalBytes)})"
            } else {
                "متوقف مؤقتاً • ${formatByteSize(task.downloadedBytes)}"
            }
            val resumeAction = Notification.Action.Builder(
                android.R.drawable.ic_media_play,
                "استئناف",
                controlPendingIntent(ACTION_DOWNLOAD_RESUME, task.id, task.notificationId * 10 + 2)
            ).build()
            val cancelAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "إلغاء",
                controlPendingIntent(ACTION_DOWNLOAD_CANCEL, task.id, task.notificationId * 10 + 3)
            ).build()
            val builder = notificationBuilder()
                .setSmallIcon(android.R.drawable.ic_media_pause)
                .setContentTitle(task.fileName)
                .setContentText(text)
                .setContentIntent(openAppPendingIntent(task.notificationId * 10))
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .addAction(resumeAction)
                .addAction(cancelAction)
            if (pct >= 0) {
                builder.setProgress(100, pct, false)
            }
            manager.notify(task.notificationId, builder.build())
        }

        @Suppress("DEPRECATION")
        private fun postFailedNotification(task: PersistedTask, reason: String) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val resumeAction = Notification.Action.Builder(
                android.R.drawable.ic_media_play,
                "استئناف",
                controlPendingIntent(ACTION_DOWNLOAD_RESUME, task.id, task.notificationId * 10 + 2)
            ).build()
            val cancelAction = Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "إلغاء",
                controlPendingIntent(ACTION_DOWNLOAD_CANCEL, task.id, task.notificationId * 10 + 3)
            ).build()
            val notification = notificationBuilder()
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("توقف التنزيل: ${task.fileName}")
                .setContentText(reason)
                .setContentIntent(openAppPendingIntent(task.notificationId * 10))
                .setOngoing(false)
                .addAction(resumeAction)
                .addAction(cancelAction)
                .build()
            manager.notify(task.notificationId, notification)
        }

        private fun postSimpleProgressNotification(notificationId: Int, fileName: String, percent: Int, total: Long) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val builder = notificationBuilder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(fileName)
                .setContentText("جارٍ حفظ الملف في مجلد Downloads…")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
            if (total > 0L && percent >= 0) {
                builder.setProgress(100, percent, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            manager.notify(notificationId, builder.build())
        }

        private fun postCompletedNotification(notificationId: Int, fileName: String, uri: Uri, mimeType: String) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val openIntent = createOpenFileIntent(uri, mimeType)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getActivity(appContext, notificationId, openIntent, flags)
            val notification = notificationBuilder()
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(fileName)
                .setContentText("اكتمل التنزيل في مجلد Downloads — اضغط لفتح الملف")
                .setAutoCancel(true)
                .setOngoing(false)
                .setContentIntent(pendingIntent)
                .build()
            manager.notify(notificationId, notification)
        }

        private fun postSimpleFailedNotification(notificationId: Int, fileName: String, reason: String) {
            if (!canPostNotifications()) return
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
            val notification = notificationBuilder()
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("فشل التنزيل: $fileName")
                .setContentText(reason)
                .setAutoCancel(true)
                .setOngoing(false)
                .build()
            manager.notify(notificationId, notification)
        }

        private fun cancelNotification(notificationId: Int) {
            runCatching {
                appContext.getSystemService(NotificationManager::class.java)?.cancel(notificationId)
            }
        }

        fun createOpenFileIntent(uri: Uri, mimeType: String): Intent {
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        private fun friendlyErrorReason(e: Exception): String {
            val msg = e.message.orEmpty()
            return when {
                e is SecurityException -> "يلزم منح إذن التخزين لحفظ الملف"
                msg.contains("رمز الاستجابة") -> msg
                msg.contains("انقطع الاتصال") -> msg
                msg.contains("timeout", ignoreCase = true) -> "انتهت مهلة الاتصال بخادم الاستراحة"
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                    msg.contains("ConnectException", ignoreCase = true) -> "تعذر الاتصال بخادم الاستراحة؛ تحقق من الاتصال بشبكة الكامل"
                else -> msg.ifBlank { "حدث خطأ أثناء التنزيل" }
            }
        }

        private fun emitEvent(event: DownloadEvent) {
            val listener = uiListener ?: return
            mainHandler.post { listener(event) }
        }

        private fun emitNotice(message: String) {
            emitEvent(DownloadEvent.Notice(message))
        }

        private fun emitTasksChanged() {
            val listener = uiListener ?: return
            val snapshot = getTasksSnapshot()
            mainHandler.post { listener(DownloadEvent.TasksChanged(snapshot)) }
        }
    }
}
