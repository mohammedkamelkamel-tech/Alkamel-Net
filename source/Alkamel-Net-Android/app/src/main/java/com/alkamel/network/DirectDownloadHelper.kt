package com.alkamel.network

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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

class DirectDownloadHelper(
    private val context: Context,
    private val onEvent: (DownloadEvent) -> Unit
) {

    sealed class DownloadEvent {
        data class Started(val fileName: String) : DownloadEvent()
        data class Completed(val fileName: String, val uri: Uri, val mimeType: String) : DownloadEvent()
        data class Failed(val fileName: String, val reason: String) : DownloadEvent()
        data class Notice(val message: String) : DownloadEvent()
    }

    data class Request(
        val url: String,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val mimeType: String? = null,
        val referer: String? = null,
        val suggestedFileName: String? = null
    )

    private data class TrackedDmDownload(
        val request: Request,
        val fileName: String,
        val mimeType: String,
        val resolvedUrl: String
    )

    private data class BlobSession(
        val tempFile: File,
        val output: FileOutputStream,
        val suggestedName: String?,
        val mimeType: String?,
        var bytesWritten: Long = 0L
    )

    private data class ProbedMetadata(
        val finalUrl: String,
        val contentDisposition: String?,
        val contentType: String?,
        val preOpenedConnection: HttpURLConnection? = null
    )

    companion object {
        private const val TAG = "AlkamelDownload"
        private const val CHANNEL_ID = "alkamel_direct_downloads"
        private const val CHANNEL_NAME = "تنزيلات شبكة الكامل"
        private const val DOWNLOAD_MANAGER_PACKAGE = "com.android.providers.downloads"
        private const val MAX_REDIRECTS = 10
        private const val PROBE_CONNECT_TIMEOUT_MS = 8_000
        private const val PROBE_READ_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val PROGRESS_INTERVAL_MS = 450L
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

        private val GENERIC_SCRIPT_EXTS = setOf("php", "asp", "aspx", "jsp", "cgi", "htm", "html", "bin", "do", "action")
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val notificationIdSeq = AtomicInteger(8200)
    private val activeDmDownloads = ConcurrentHashMap<Long, TrackedDmDownload>()
    private val blobSessions = ConcurrentHashMap<String, BlobSession>()
    @Volatile private var dmReceiverRegistered = false

    private val dmCompleteReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val downloadId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (downloadId <= 0L) return
            val tracked = activeDmDownloads.remove(downloadId) ?: return
            executor.execute {
                handleDownloadManagerCompletion(downloadId, tracked)
            }
        }
    }

    init {
        ensureNotificationChannel()
        registerDownloadCompleteReceiver()
    }

    fun isDownloadManagerEnabled(): Boolean {
        return try {
            val state = appContext.packageManager.getApplicationEnabledSetting(DOWNLOAD_MANAGER_PACKAGE)
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER &&
                state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        } catch (_: Exception) {
            true
        }
    }

    fun startHttpDownload(request: Request) {
        val initialFileName = resolveFileName(
            url = request.url,
            contentDisposition = request.contentDisposition,
            mimeType = request.mimeType,
            suggestedFileName = request.suggestedFileName
        )
        Log.i(TAG, "Starting HTTP download: url=${request.url}, referer=${request.referer}, initialName=$initialFileName")

        executor.execute {
            val probed = probeDownloadMetadata(request)
            val effectiveUrl = probed?.finalUrl ?: request.url
            val effectiveDisposition = probed?.contentDisposition ?: request.contentDisposition
            val effectiveMime = resolveEffectiveMimeType(
                responseMime = probed?.contentType,
                hintMime = request.mimeType,
                fileName = request.suggestedFileName ?: effectiveDisposition ?: effectiveUrl
            )
            val resolvedFileName = resolveFileName(
                url = effectiveUrl,
                contentDisposition = effectiveDisposition,
                mimeType = effectiveMime,
                suggestedFileName = request.suggestedFileName
            )
            val finalMime = resolveEffectiveMimeType(
                responseMime = effectiveMime,
                hintMime = request.mimeType,
                fileName = resolvedFileName
            )

            // If our probe fell back to a streaming GET that already received a 200 OK body,
            // consume it directly rather than opening a second request to a one-time URL.
            val preOpened = probed?.preOpenedConnection
            if (preOpened != null) {
                streamPreOpenedConnection(preOpened, effectiveUrl, resolvedFileName, finalMime, request)
                return@execute
            }

            val enrichedRequest = request.copy(
                url = effectiveUrl,
                contentDisposition = effectiveDisposition,
                mimeType = finalMime,
                suggestedFileName = resolvedFileName
            )

            if (!isDownloadManagerEnabled()) {
                Log.w(TAG, "System DownloadManager is disabled; falling back to in-app direct download")
                emitNotice("خدمة التنزيل في النظام معطّلة؛ يتم التنزيل مباشرة داخل التطبيق إلى مجلد Downloads.")
                startDirectStreamDownload(enrichedRequest, resolvedFileName)
                return@execute
            }

            val enqueuedId = enqueueWithDownloadManager(enrichedRequest, resolvedFileName, finalMime)
            if (enqueuedId > 0L) {
                activeDmDownloads[enqueuedId] = TrackedDmDownload(
                    request = enrichedRequest,
                    fileName = resolvedFileName,
                    mimeType = finalMime,
                    resolvedUrl = effectiveUrl
                )
                Log.i(TAG, "Enqueued DownloadManager id=$enqueuedId file=$resolvedFileName mime=$finalMime url=$effectiveUrl")
                mainHandler.post { onEvent(DownloadEvent.Started(resolvedFileName)) }
            } else {
                Log.w(TAG, "DownloadManager enqueue unavailable; falling back to Wi-Fi-bound direct stream")
                startDirectStreamDownload(enrichedRequest, resolvedFileName)
            }
        }
    }

    fun startBase64Download(base64Payload: String, suggestedName: String?, mimeType: String?) {
        val notificationId = notificationIdSeq.incrementAndGet()
        val headerMime = if (base64Payload.startsWith("data:", ignoreCase = true)) {
            base64Payload.substringAfter("data:").substringBefore(';').substringBefore(',').trim()
        } else {
            ""
        }
        val safeMime = resolveEffectiveMimeType(
            responseMime = headerMime.ifBlank { mimeType },
            hintMime = mimeType,
            fileName = suggestedName.orEmpty()
        )
        val fileName = resolveFileName(
            url = "",
            contentDisposition = null,
            mimeType = safeMime,
            suggestedFileName = suggestedName?.trim()?.ifEmpty { null }
                ?: "alkamel_file_${System.currentTimeMillis()}.${extensionForMime(safeMime) ?: "bin"}"
        )
        emitStarted(notificationId, fileName)

        executor.execute {
            try {
                val bytes = decodeDataPayload(base64Payload)
                val savedUri = bytes.inputStream().use { input ->
                    saveStreamToPublicDownloads(
                        input = input,
                        fileName = fileName,
                        mimeType = safeMime,
                        totalBytes = bytes.size.toLong(),
                        notificationId = notificationId
                    )
                }
                emitCompleted(notificationId, fileName, savedUri, safeMime)
            } catch (e: Exception) {
                emitFailed(notificationId, fileName, buildFriendlyError(e))
            }
        }
    }

    fun beginBlobSession(suggestedName: String?, mimeType: String?): String {
        val sessionId = UUID.randomUUID().toString()
        val cacheDir = File(appContext.cacheDir, "blob_downloads").apply { mkdirs() }
        val tempFile = File(cacheDir, "blob_$sessionId.tmp")
        val output = FileOutputStream(tempFile)
        blobSessions[sessionId] = BlobSession(
            tempFile = tempFile,
            output = output,
            suggestedName = suggestedName?.trim()?.ifEmpty { null },
            mimeType = mimeType?.substringBefore(';')?.trim()?.ifEmpty { null }
        )
        return sessionId
    }

    fun appendBlobChunk(sessionId: String, base64Chunk: String) {
        val session = blobSessions[sessionId] ?: return
        synchronized(session) {
            try {
                val decoded = Base64.decode(base64Chunk, Base64.DEFAULT)
                if (decoded.isNotEmpty()) {
                    session.output.write(decoded)
                    session.bytesWritten += decoded.size
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed appending blob chunk for $sessionId", e)
            }
        }
    }

    fun finishBlobSession(sessionId: String) {
        val session = blobSessions.remove(sessionId) ?: return
        val notificationId = notificationIdSeq.incrementAndGet()
        val safeMime = resolveEffectiveMimeType(
            responseMime = session.mimeType,
            hintMime = session.mimeType,
            fileName = session.suggestedName.orEmpty()
        )
        val fileName = resolveFileName(
            url = "",
            contentDisposition = null,
            mimeType = safeMime,
            suggestedFileName = session.suggestedName
                ?: "alkamel_file_${System.currentTimeMillis()}.${extensionForMime(safeMime) ?: "bin"}"
        )
        emitStarted(notificationId, fileName)

        executor.execute {
            try {
                synchronized(session) {
                    runCatching { session.output.flush() }
                    runCatching { session.output.close() }
                }
                val totalSize = session.tempFile.length()
                if (totalSize <= 0L) {
                    throw IOException("الملف الذي تم تنزيله فارغ")
                }
                val savedUri = FileInputStream(session.tempFile).use { input ->
                    saveStreamToPublicDownloads(
                        input = input,
                        fileName = fileName,
                        mimeType = safeMime,
                        totalBytes = totalSize,
                        notificationId = notificationId
                    )
                }
                emitCompleted(notificationId, fileName, savedUri, safeMime)
            } catch (e: Exception) {
                emitFailed(notificationId, fileName, buildFriendlyError(e))
            } finally {
                runCatching { session.tempFile.delete() }
            }
        }
    }

    fun failBlobSession(sessionId: String, reason: String?) {
        val session = blobSessions.remove(sessionId)
        if (session != null) {
            synchronized(session) {
                runCatching { session.output.close() }
            }
            runCatching { session.tempFile.delete() }
        }
        val label = session?.suggestedName ?: "الملف"
        val msg = reason?.trim()?.ifEmpty { null } ?: "تعذر قراءة ملف التنزيل من الصفحة"
        emitFailed(notificationIdSeq.incrementAndGet(), label, msg)
    }

    fun createOpenFileIntent(uri: Uri, mimeType: String): Intent {
        val effectiveMime = mimeType.ifBlank { "*/*" }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, effectiveMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun shutdown() {
        if (dmReceiverRegistered) {
            dmReceiverRegistered = false
            runCatching { appContext.unregisterReceiver(dmCompleteReceiver) }
        }
        blobSessions.values.forEach { session ->
            synchronized(session) {
                runCatching { session.output.close() }
            }
            runCatching { session.tempFile.delete() }
        }
        blobSessions.clear()
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private fun registerDownloadCompleteReceiver() {
        if (dmReceiverRegistered) return
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(dmCompleteReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(dmCompleteReceiver, filter)
            }
            dmReceiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Unable to register DownloadManager completion receiver", e)
        }
    }

    private fun enqueueWithDownloadManager(
        request: Request,
        fileName: String,
        mimeType: String
    ): Long {
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            ?: return -1L
        val uri = runCatching { Uri.parse(request.url) }.getOrNull() ?: return -1L
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return -1L

        val ua = request.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
        val referer = resolveEffectiveReferer(request)
        val cookies = collectCookiesForUrl(request.url, request.referer)

        return try {
            val dmRequest = DownloadManager.Request(uri).apply {
                setTitle(fileName)
                setDescription("شبكة الكامل — جاري الحفظ في مجلد Downloads")
                if (mimeType.isNotBlank()) {
                    setMimeType(mimeType)
                }
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                setAllowedNetworkTypes(
                    DownloadManager.Request.NETWORK_WIFI or DownloadManager.Request.NETWORK_MOBILE
                )
                addRequestHeader("User-Agent", ua)
                addRequestHeader("Accept", "*/*")
                addRequestHeader("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                if (!referer.isNullOrBlank()) {
                    addRequestHeader("Referer", referer)
                }
                if (!cookies.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookies)
                }
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    allowScanningByMediaScanner()
                }
            }
            dm.enqueue(dmRequest)
        } catch (e: Exception) {
            Log.w(TAG, "DownloadManager.enqueue failed for ${request.url}: ${e.message}", e)
            -1L
        }
    }

    private fun handleDownloadManagerCompletion(downloadId: Long, tracked: TrackedDmDownload) {
        val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        val query = DownloadManager.Query().setFilterById(downloadId)
        try {
            dm.query(query)?.use { cursor ->
                if (!cursor.moveToFirst()) return
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else DownloadManager.STATUS_FAILED
                if (status == DownloadManager.STATUS_SUCCESSFUL) {
                    val titleIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE)
                    val title = if (titleIdx >= 0) cursor.getString(titleIdx)?.takeIf { it.isNotBlank() } else null
                    val finalName = title ?: tracked.fileName
                    val finalMime = runCatching { dm.getMimeTypeForDownloadedFile(downloadId) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: tracked.mimeType
                    val contentUri = resolveSafeCompletedUri(dm, downloadId, cursor)
                    if (contentUri != null) {
                        mainHandler.post {
                            onEvent(DownloadEvent.Completed(finalName, contentUri, finalMime))
                        }
                    } else {
                        emitNotice("اكتمل التنزيل وتم حفظ $finalName في مجلد Downloads.")
                    }
                } else {
                    val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                    val reasonCode = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else -1
                    Log.w(
                        TAG,
                        "DownloadManager id=$downloadId failed (status=$status, reason=$reasonCode) for ${tracked.resolvedUrl}; retrying via Wi-Fi-bound direct stream"
                    )
                    // Automatic seamless fallback for private LAN servers (e.g. http://10.10.10.10/)
                    // when DownloadManager routes over mobile data or encounters a local server quirk.
                    startDirectStreamDownload(tracked.request, tracked.fileName)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error inspecting DownloadManager completion for id=$downloadId", e)
        }
    }

    private fun resolveSafeCompletedUri(
        dm: DownloadManager,
        downloadId: Long,
        cursor: android.database.Cursor
    ): Uri? {
        runCatching { dm.getUriForDownloadedFile(downloadId) }.getOrNull()?.let { uri ->
            if (!"file".equals(uri.scheme, ignoreCase = true)) {
                return uri
            }
        }
        val localUriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)
        val localUriStr = if (localUriIdx >= 0) cursor.getString(localUriIdx) else null
        if (!localUriStr.isNullOrBlank()) {
            val parsed = runCatching { Uri.parse(localUriStr) }.getOrNull()
            if (parsed != null) {
                if ("content".equals(parsed.scheme, ignoreCase = true)) {
                    return parsed
                }
                if ("file".equals(parsed.scheme, ignoreCase = true) && !parsed.path.isNullOrBlank()) {
                    val file = File(parsed.path!!)
                    if (file.exists()) {
                        return runCatching {
                            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
                        }.getOrNull()
                    }
                }
            }
        }
        return null
    }

    private fun probeDownloadMetadata(request: Request): ProbedMetadata? {
        val scheme = runCatching { Uri.parse(request.url).scheme?.lowercase(Locale.US) }.getOrNull()
        if (scheme != "http" && scheme != "https") return null

        // 1. Try lightweight HEAD probe to follow redirects and read Content-Disposition / Content-Type
        try {
            val headResolved = openConnectionFollowingRedirects(
                request = request,
                method = "HEAD",
                connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
                readTimeoutMs = PROBE_READ_TIMEOUT_MS
            )
            val code = headResolved.connection.responseCode
            val disp = headResolved.connection.getHeaderField("Content-Disposition")
            val ctype = headResolved.connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            headResolved.connection.disconnect()
            if (code in 200..299) {
                return ProbedMetadata(
                    finalUrl = headResolved.finalUrl,
                    contentDisposition = disp,
                    contentType = ctype
                )
            }
        } catch (e: Exception) {
            Log.d(TAG, "HEAD probe skipped for ${request.url}: ${e.message}")
        }

        // 2. If URL has no obvious file extension and WebView provided no disposition/MIME,
        // try a 1-byte Range GET to read Content-Disposition / Content-Type without wasting bandwidth.
        val needsInspection = request.contentDisposition.isNullOrBlank() &&
            request.suggestedFileName.isNullOrBlank() &&
            !hasUsableFileExtension(request.url)
        if (!needsInspection) return null

        return try {
            val rangeResolved = openConnectionFollowingRedirects(
                request = request,
                method = "GET",
                extraHeaders = mapOf("Range" to "bytes=0-0"),
                connectTimeoutMs = PROBE_CONNECT_TIMEOUT_MS,
                readTimeoutMs = PROBE_READ_TIMEOUT_MS
            )
            val code = rangeResolved.connection.responseCode
            val disp = rangeResolved.connection.getHeaderField("Content-Disposition")
            val ctype = rangeResolved.connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (code == 206) {
                rangeResolved.connection.disconnect()
                ProbedMetadata(
                    finalUrl = rangeResolved.finalUrl,
                    contentDisposition = disp,
                    contentType = ctype
                )
            } else if (code in 200..299) {
                // Server ignored Range and already started sending the file body — reuse this stream!
                ProbedMetadata(
                    finalUrl = rangeResolved.finalUrl,
                    contentDisposition = disp,
                    contentType = ctype,
                    preOpenedConnection = rangeResolved.connection
                )
            } else {
                rangeResolved.connection.disconnect()
                null
            }
        } catch (e: Exception) {
            Log.d(TAG, "Range probe skipped for ${request.url}: ${e.message}")
            null
        }
    }

    private fun startDirectStreamDownload(request: Request, initialFileName: String) {
        val notificationId = notificationIdSeq.incrementAndGet()
        emitStarted(notificationId, initialFileName)

        var currentFileName = initialFileName
        var connection: HttpURLConnection? = null
        try {
            val resolved = openConnectionFollowingRedirects(
                request = request,
                method = "GET",
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS
            )
            connection = resolved.connection
            val finalUrl = resolved.finalUrl
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                throw IOException("رمز الاستجابة من الخادم: $responseCode")
            }

            val responseDisposition = connection.getHeaderField("Content-Disposition")
            val responseContentType = connection.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            val effectiveMime = resolveEffectiveMimeType(
                responseMime = responseContentType,
                hintMime = request.mimeType,
                fileName = request.suggestedFileName ?: responseDisposition ?: request.contentDisposition ?: finalUrl
            )

            currentFileName = resolveFileName(
                url = finalUrl,
                contentDisposition = responseDisposition ?: request.contentDisposition,
                mimeType = effectiveMime,
                suggestedFileName = request.suggestedFileName
            )

            val totalBytes = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val finalMime = resolveEffectiveMimeType(
                responseMime = effectiveMime,
                hintMime = request.mimeType,
                fileName = currentFileName
            )

            val savedUri = connection.inputStream.use { input ->
                saveStreamToPublicDownloads(
                    input = input,
                    fileName = currentFileName,
                    mimeType = finalMime,
                    totalBytes = totalBytes,
                    notificationId = notificationId
                )
            }

            emitCompleted(notificationId, currentFileName, savedUri, finalMime)
        } catch (e: Exception) {
            val reason = buildFriendlyError(e)
            emitFailed(notificationId, currentFileName, reason)
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun streamPreOpenedConnection(
        connection: HttpURLConnection,
        finalUrl: String,
        fileName: String,
        mimeType: String,
        request: Request
    ) {
        val notificationId = notificationIdSeq.incrementAndGet()
        emitStarted(notificationId, fileName)
        try {
            val totalBytes = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            val savedUri = connection.inputStream.use { input ->
                saveStreamToPublicDownloads(
                    input = input,
                    fileName = fileName,
                    mimeType = mimeType,
                    totalBytes = totalBytes,
                    notificationId = notificationId
                )
            }
            emitCompleted(notificationId, fileName, savedUri, mimeType)
        } catch (e: Exception) {
            Log.w(TAG, "Pre-opened stream failed for $finalUrl", e)
            emitFailed(notificationId, fileName, buildFriendlyError(e))
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private data class ResolvedConnection(
        val connection: HttpURLConnection,
        val finalUrl: String
    )

    private fun openConnectionFollowingRedirects(
        request: Request,
        method: String = "GET",
        extraHeaders: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): ResolvedConnection {
        var currentUrl = request.url
        var hops = 0
        val referer = resolveEffectiveReferer(request)
        val ua = request.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT
        val wifiNetwork = findActiveWifiNetwork()

        while (hops <= MAX_REDIRECTS) {
            val parsedUrl = URL(currentUrl)
            val rawConn = if (wifiNetwork != null && isPrivateLanHost(parsedUrl.host)) {
                runCatching { wifiNetwork.openConnection(parsedUrl) }.getOrNull() ?: parsedUrl.openConnection()
            } else {
                parsedUrl.openConnection()
            }
            val conn = (rawConn as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                requestMethod = method
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "video/*,audio/*,application/octet-stream,*/*;q=0.8")
                setRequestProperty("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "keep-alive")
                if (!referer.isNullOrBlank()) {
                    setRequestProperty("Referer", referer)
                    runCatching {
                        val origin = URL(referer)
                        setRequestProperty("Origin", "${origin.protocol}://${origin.authority}")
                    }
                }
                val cookies = collectCookiesForUrl(currentUrl, referer)
                if (!cookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookies)
                }
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.connect()
            persistResponseCookies(currentUrl, conn)
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("تعذر متابعة رابط التحويل أثناء التنزيل")
                }
                currentUrl = URL(parsedUrl, location).toString()
                hops++
            } else {
                return ResolvedConnection(conn, currentUrl)
            }
        }
        throw IOException("عدد التحويلات كبير جداً أثناء محاولة التنزيل")
    }

    private fun persistResponseCookies(url: String, conn: HttpURLConnection) {
        try {
            val cm = CookieManager.getInstance()
            val setCookies = conn.headerFields?.entries
                ?.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                ?.flatMap { it.value.orEmpty() }
                .orEmpty()
            if (setCookies.isNotEmpty()) {
                setCookies.forEach { cm.setCookie(url, it) }
                cm.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun collectCookiesForUrl(targetUrl: String, referer: String?): String? {
        return try {
            val cm = CookieManager.getInstance()
            cm.flush()
            val ordered = LinkedHashMap<String, String>()
            fun merge(raw: String?) {
                if (raw.isNullOrBlank()) return
                raw.split(';').forEach { part ->
                    val trimmed = part.trim()
                    val eq = trimmed.indexOf('=')
                    if (eq > 0) {
                        val key = trimmed.substring(0, eq).trim()
                        if (key.isNotEmpty() && !ordered.containsKey(key)) {
                            ordered[key] = trimmed
                        }
                    }
                }
            }
            merge(cm.getCookie(targetUrl))
            if (!referer.isNullOrBlank()) {
                merge(cm.getCookie(referer))
            }
            runCatching {
                val parsed = URL(targetUrl)
                val origin = "${parsed.protocol}://${parsed.authority}/"
                merge(cm.getCookie(origin))
            }
            if (ordered.isEmpty()) null else ordered.values.joinToString("; ")
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveEffectiveReferer(request: Request): String? {
        val raw = request.referer?.trim().orEmpty()
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return raw
        }
        return runCatching {
            val parsed = URL(request.url)
            "${parsed.protocol}://${parsed.authority}/"
        }.getOrNull()
    }

    private fun findActiveWifiNetwork(): Network? {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            networks.firstOrNull { net ->
                val caps = cm.getNetworkCapabilities(net)
                caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isPrivateLanHost(host: String?): Boolean {
        val h = host?.lowercase(Locale.US)?.trim().orEmpty()
        if (h.isEmpty()) return false
        return h == "k.com" || h == "k.net" || h == "www.k.net" ||
            h.startsWith("10.") || h.startsWith("30.") || h.startsWith("192.168.") ||
            Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(h)
    }

    private fun decodeDataPayload(payload: String): ByteArray {
        val commaIndex = payload.indexOf(',')
        if (!payload.startsWith("data:", ignoreCase = true) || commaIndex < 0) {
            return Base64.decode(payload, Base64.DEFAULT)
        }
        val header = payload.substring(0, commaIndex)
        val body = payload.substring(commaIndex + 1)
        return if (header.contains(";base64", ignoreCase = true)) {
            Base64.decode(body, Base64.DEFAULT)
        } else {
            URLDecoder.decode(body, "UTF-8").toByteArray(Charsets.UTF_8)
        }
    }

    private fun saveStreamToPublicDownloads(
        input: InputStream,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        notificationId: Int
    ): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveViaMediaStore(input, fileName, mimeType, totalBytes, notificationId)
        } else {
            saveViaLegacyDownloads(input, fileName, mimeType, totalBytes, notificationId)
        }
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.Q)
    private fun saveViaMediaStore(
        input: InputStream,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        notificationId: Int
    ): Uri {
        val resolver = appContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("تعذر إنشاء الملف داخل مجلد Downloads")

        try {
            resolver.openOutputStream(itemUri)?.use { output ->
                copyWithProgress(input, output, totalBytes, notificationId, fileName)
            } ?: throw IOException("تعذر فتح مسار الحفظ في مجلد Downloads")

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(itemUri, doneValues, null, null)
            return itemUri
        } catch (e: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun saveViaLegacyDownloads(
        input: InputStream,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        notificationId: Int
    ): Uri {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloadsDir.exists() && !downloadsDir.mkdirs()) {
            throw IOException("تعذر الوصول إلى مجلد Downloads")
        }
        val targetFile = resolveUniqueFile(downloadsDir, fileName)
        try {
            FileOutputStream(targetFile).use { output ->
                copyWithProgress(input, output, totalBytes, notificationId, targetFile.name)
            }
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            return FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                targetFile
            )
        } catch (e: Exception) {
            runCatching { if (targetFile.exists()) targetFile.delete() }
            throw e
        }
    }

    private fun copyWithProgress(
        input: InputStream,
        output: OutputStream,
        totalBytes: Long,
        notificationId: Int,
        fileName: String
    ) {
        val buffer = ByteArray(16 * 1024)
        var downloaded = 0L
        var lastNotifyMs = 0L
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            downloaded += read
            val now = System.currentTimeMillis()
            if (now - lastNotifyMs >= PROGRESS_INTERVAL_MS) {
                lastNotifyMs = now
                postProgressNotification(notificationId, fileName, downloaded, totalBytes)
            }
        }
        output.flush()
    }

    private fun resolveUniqueFile(dir: File, desiredName: String): File {
        var candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var index = 1
        while (candidate.exists() && index < 1000) {
            candidate = File(dir, "$base ($index)$ext")
            index++
        }
        return candidate
    }

    private fun hasUsableFileExtension(url: String): Boolean {
        val path = runCatching { Uri.parse(url).lastPathSegment }.getOrNull().orEmpty()
        val ext = path.substringAfterLast('.', "").lowercase(Locale.US)
        return ext.isNotBlank() && ext.length in 2..5 && ext !in GENERIC_SCRIPT_EXTS
    }

    private fun extractFilenameFromQuery(url: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val keys = listOf("filename", "file", "name", "title", "download")
        for (key in keys) {
            val v = runCatching { uri.getQueryParameter(key) }.getOrNull()?.trim()
            if (!v.isNullOrBlank() && v.length >= 3 && v.contains('.') && v != "1" && !v.equals("true", true)) {
                return v.substringAfterLast('/')
            }
        }
        return null
    }

    private fun resolveFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String?,
        suggestedFileName: String? = null
    ): String {
        val fromHeader = extractFilenameFromDisposition(contentDisposition)
        val fromSuggested = suggestedFileName?.trim()?.takeIf { it.isNotBlank() }
        val fromQuery = if (url.isNotBlank()) extractFilenameFromQuery(url) else null
        val rawName = when {
            !fromHeader.isNullOrBlank() -> fromHeader
            !fromSuggested.isNullOrBlank() -> fromSuggested
            !fromQuery.isNullOrBlank() -> fromQuery
            url.isNotBlank() -> {
                val guessed = runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                guessed ?: "alkamel_download_${System.currentTimeMillis()}"
            }
            else -> "alkamel_download_${System.currentTimeMillis()}"
        }

        var cleaned = sanitizeFileName(rawName)
        if (cleaned.isBlank() || cleaned == ".bin") {
            cleaned = "alkamel_download_${System.currentTimeMillis()}"
        }

        val currentExt = cleaned.substringAfterLast('.', "").lowercase(Locale.US)
        val mimeExt = extensionForMime(mimeType)
        if (!cleaned.contains('.') || currentExt in GENERIC_SCRIPT_EXTS) {
            if (!mimeExt.isNullOrBlank() && !cleaned.endsWith(".$mimeExt", ignoreCase = true)) {
                val base = if (currentExt in GENERIC_SCRIPT_EXTS && cleaned.contains('.')) {
                    cleaned.substringBeforeLast('.')
                } else {
                    cleaned
                }
                cleaned = "$base.$mimeExt"
            }
        }
        return cleaned
    }

    private fun extractFilenameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val utf8Regex = Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)''([^;]+)", RegexOption.IGNORE_CASE)
        utf8Regex.find(disposition)?.groupValues?.getOrNull(1)?.let { encoded ->
            return runCatching { URLDecoder.decode(encoded.trim().trim('"'), "UTF-8") }.getOrNull()
        }
        val quotedRegex = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
        quotedRegex.find(disposition)?.groupValues?.getOrNull(1)?.let { name ->
            return name.trim()
        }
        val plainRegex = Regex("filename\\s*=\\s*([^;\\s]+)", RegexOption.IGNORE_CASE)
        plainRegex.find(disposition)?.groupValues?.getOrNull(1)?.let { name ->
            return name.trim().trim('"')
        }
        return null
    }

    private fun resolveEffectiveMimeType(responseMime: String?, hintMime: String?, fileName: String): String {
        val normalizedResponse = responseMime?.substringBefore(';')?.lowercase(Locale.US)?.trim()
        if (!normalizedResponse.isNullOrBlank() &&
            normalizedResponse != "application/octet-stream" &&
            normalizedResponse != "binary/octet-stream" &&
            normalizedResponse != "application/force-download"
        ) {
            return normalizedResponse
        }
        val cleanName = fileName.substringAfterLast('/').substringBefore('?').substringBefore('&')
        val ext = cleanName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotBlank() && ext.length <= 6 && ext !in GENERIC_SCRIPT_EXTS) {
            EXTRA_MIME_BY_EXT[ext]?.let { return it }
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        val normalizedHint = hintMime?.substringBefore(';')?.lowercase(Locale.US)?.trim()
        if (!normalizedHint.isNullOrBlank() &&
            normalizedHint != "application/force-download" &&
            normalizedHint != "binary/octet-stream"
        ) {
            return normalizedHint
        }
        return "application/octet-stream"
    }

    private fun extensionForMime(mimeType: String?): String? {
        val clean = mimeType?.substringBefore(';')?.lowercase(Locale.US)?.trim().orEmpty()
        if (clean.isBlank() ||
            clean == "application/octet-stream" ||
            clean == "binary/octet-stream" ||
            clean == "application/force-download"
        ) {
            return null
        }
        return when (clean) {
            "video/x-matroska" -> "mkv"
            "video/mp4" -> "mp4"
            "audio/mpeg" -> "mp3"
            "application/vnd.android.package-archive" -> "apk"
            "application/vnd.rar", "application/x-rar-compressed" -> "rar"
            "application/x-7z-compressed" -> "7z"
            else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(clean)
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        return decoded
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t\\u0000-\\u001F]+"), "_")
            .trim()
            .trim('.')
            .take(140)
            .ifEmpty { "alkamel_download_${System.currentTimeMillis()}" }
    }

    private fun buildFriendlyError(error: Exception): String {
        val msg = error.message?.trim().orEmpty()
        return when {
            msg.contains("رمز الاستجابة") -> msg
            msg.contains("ENOENT") || msg.contains("ENOSPC") -> "تعذر الحفظ — تأكد من توفر مساحة كافية على الجهاز"
            msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("failed to connect", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true) -> "تعذر الاتصال بخادم الاستراحة أثناء التنزيل"
            else -> "تعذر إكمال التنزيل، يرجى المحاولة مرة أخرى"
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "إشعارات بدء واكتمال وفشل تنزيل الملفات من الاستراحة وخطوات شراء الكروت"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun createNotificationBuilder(): Notification.Builder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(appContext)
        }
    }

    private fun postNotification(id: Int, notification: Notification) {
        try {
            val nm = appContext.getSystemService(NotificationManager::class.java) ?: return
            nm.notify(id, notification)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun postProgressNotification(id: Int, fileName: String, downloaded: Long, total: Long) {
        val builder = createNotificationBuilder()
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("جاري التنزيل")
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (total > 0L) {
            val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
            builder.setProgress(100, percent, false)
            builder.setContentText("$fileName ($percent%)")
        } else {
            builder.setProgress(0, 0, true)
            builder.setContentText("$fileName — ${formatSize(downloaded)}")
        }
        postNotification(id, builder.build())
    }

    private fun emitNotice(message: String) {
        mainHandler.post { onEvent(DownloadEvent.Notice(message)) }
    }

    private fun emitStarted(id: Int, fileName: String) {
        val notification = createNotificationBuilder()
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("بدء التنزيل")
            .setContentText(fileName)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        postNotification(id, notification)
        mainHandler.post { onEvent(DownloadEvent.Started(fileName)) }
    }

    private fun emitCompleted(id: Int, fileName: String, uri: Uri, mimeType: String) {
        val openIntent = createOpenFileIntent(uri, mimeType)
        val openPendingIntent = PendingIntent.getActivity(
            appContext,
            id,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = createNotificationBuilder()
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("اكتمل التنزيل")
            .setContentText("تم حفظ $fileName في مجلد Downloads — اضغط للفتح")
            .setStyle(
                Notification.BigTextStyle()
                    .bigText("تم حفظ $fileName في مجلد Downloads بنجاح. اضغط على الإشعار لفتح الملف.")
            )
            .setContentIntent(openPendingIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        postNotification(id, notification)
        mainHandler.post { onEvent(DownloadEvent.Completed(fileName, uri, mimeType)) }
    }

    private fun emitFailed(id: Int, fileName: String, reason: String) {
        val notification = createNotificationBuilder()
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("فشل التنزيل")
            .setContentText("$fileName — $reason")
            .setStyle(Notification.BigTextStyle().bigText("$fileName\n$reason"))
            .setAutoCancel(true)
            .setOngoing(false)
            .build()
        postNotification(id, notification)
        mainHandler.post { onEvent(DownloadEvent.Failed(fileName, reason)) }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}
