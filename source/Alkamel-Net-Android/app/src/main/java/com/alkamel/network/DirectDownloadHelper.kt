package com.alkamel.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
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
    }

    data class Request(
        val url: String,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val mimeType: String? = null,
        val referer: String? = null
    )

    companion object {
        private const val CHANNEL_ID = "alkamel_direct_downloads"
        private const val CHANNEL_NAME = "تنزيلات شبكة الكامل"
        private const val MAX_REDIRECTS = 6
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val PROGRESS_INTERVAL_MS = 450L
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()
    private val notificationIdSeq = AtomicInteger(8200)

    init {
        ensureNotificationChannel()
    }

    fun startHttpDownload(request: Request) {
        val notificationId = notificationIdSeq.incrementAndGet()
        val initialFileName = resolveFileName(
            url = request.url,
            contentDisposition = request.contentDisposition,
            mimeType = request.mimeType
        )
        emitStarted(notificationId, initialFileName)

        executor.execute {
            var currentFileName = initialFileName
            var connection: HttpURLConnection? = null
            try {
                val resolved = openConnectionFollowingRedirects(request)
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
                    fileName = responseDisposition ?: request.contentDisposition ?: finalUrl
                )

                currentFileName = resolveFileName(
                    url = finalUrl,
                    contentDisposition = responseDisposition ?: request.contentDisposition,
                    mimeType = effectiveMime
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
    }

    fun startBase64Download(base64Payload: String, suggestedName: String?, mimeType: String?) {
        val notificationId = notificationIdSeq.incrementAndGet()
        val safeMime = mimeType?.substringBefore(';')?.trim()?.ifEmpty { null }
            ?: "application/octet-stream"
        val fileName = sanitizeFileName(
            suggestedName?.trim()?.ifEmpty { null }
                ?: "alkamel_file_${System.currentTimeMillis()}.${extensionForMime(safeMime) ?: "bin"}"
        )
        emitStarted(notificationId, fileName)

        executor.execute {
            try {
                val pureBase64 = base64Payload.substringAfter("base64,", base64Payload)
                val bytes = Base64.decode(pureBase64, Base64.DEFAULT)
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

    fun createOpenFileIntent(uri: Uri, mimeType: String): Intent {
        val effectiveMime = mimeType.ifBlank { "*/*" }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, effectiveMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun shutdown() {
        try {
            executor.shutdownNow()
        } catch (_: Exception) {
        }
    }

    private data class ResolvedConnection(
        val connection: HttpURLConnection,
        val finalUrl: String
    )

    private fun openConnectionFollowingRedirects(request: Request): ResolvedConnection {
        var currentUrl = request.url
        var hops = 0
        while (hops <= MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                val ua = request.userAgent?.takeIf { it.isNotBlank() }
                    ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"
                setRequestProperty("User-Agent", ua)
                setRequestProperty("Accept", "video/*,audio/*,application/octet-stream,*/*;q=0.8")
                setRequestProperty("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("Connection", "keep-alive")
                if (!request.referer.isNullOrBlank()) {
                    setRequestProperty("Referer", request.referer)
                    runCatching {
                        val origin = URL(request.referer)
                        setRequestProperty("Origin", "${origin.protocol}://${origin.authority}")
                    }
                }
                // WebView and HttpURLConnection do not share a cookie jar automatically.
                // Flush WebView cookies first, then attach the session cookie to each
                // redirect target so authenticated lounge downloads retain the session.
                runCatching { CookieManager.getInstance().flush() }
                val cookies = runCatching { CookieManager.getInstance().getCookie(currentUrl) }.getOrNull()
                if (!cookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookies)
                }
            }
            conn.connect()
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("تعذر متابعة رابط التحويل أثناء التنزيل")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
                hops++
            } else {
                return ResolvedConnection(conn, currentUrl)
            }
        }
        throw IOException("عدد التحويلات كبير جداً أثناء محاولة التنزيل")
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

    private fun resolveFileName(url: String, contentDisposition: String?, mimeType: String?): String {
        val fromHeader = extractFilenameFromDisposition(contentDisposition)
        val rawName = if (!fromHeader.isNullOrBlank()) {
            fromHeader
        } else {
            val guessed = runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
            guessed ?: "download_${System.currentTimeMillis()}"
        }

        var cleaned = sanitizeFileName(rawName)
        if (cleaned.isBlank() || cleaned == ".bin") {
            cleaned = "alkamel_download_${System.currentTimeMillis()}"
        }
        if (!cleaned.contains('.') || cleaned.endsWith(".bin", ignoreCase = true)) {
            val ext = extensionForMime(mimeType)
            if (!ext.isNullOrBlank() && !cleaned.endsWith(".$ext", ignoreCase = true)) {
                cleaned = cleaned.removeSuffix(".bin") + ".$ext"
            }
        }
        return cleaned
    }

    private fun extractFilenameFromDisposition(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val utf8Regex = Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)''([^;]+)")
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
        val normalizedResponse = responseMime?.lowercase(Locale.US)?.trim()
        if (!normalizedResponse.isNullOrBlank() && normalizedResponse != "application/octet-stream") {
            return normalizedResponse
        }
        val ext = fileName.substringAfterLast('.', "").substringBefore('?').substringBefore('&').lowercase(Locale.US)
        if (ext.isNotBlank() && ext.length <= 6) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        val normalizedHint = hintMime?.lowercase(Locale.US)?.trim()
        if (!normalizedHint.isNullOrBlank()) {
            return normalizedHint
        }
        return "application/octet-stream"
    }

    private fun extensionForMime(mimeType: String?): String? {
        if (mimeType.isNullOrBlank() || mimeType == "application/octet-stream") return null
        return MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType.lowercase(Locale.US))
    }

    private fun sanitizeFileName(raw: String): String {
        val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        return decoded
            .replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), "_")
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
