package com.alkamel.network

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.AudioAttributes
import android.net.wifi.WifiManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Network
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.content.pm.PackageManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var commandWeb: WebView? = null
    private var commandPageReady = false
    private var pendingCommand: Pair<String, String?>? = null
    private var commandAttemptInProgress = false
    private var pendingCommandAttempts = 0
    private lateinit var root: FrameLayout
    private lateinit var loading: LinearLayout
    private lateinit var errorPanel: LinearLayout
    private val io = Executors.newFixedThreadPool(4)
    private val homeUrl = "https://appassets.androidplatform.net/assets/home.html"
    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }
    private val refreshInProgress = AtomicBoolean(false)
    private val networkGuard = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var networkGuardStarted = false
    @Volatile private var networkAccessBlocked = true
    private var networkFailureCount = 0
    private var networkSuccessCount = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var resumeRecoveryToken = 0
    @Volatile private var appInForeground = false
    private val notificationChannelId = "alkamel_events"
    private val notificationPermissionRequest = 7413
    private val appVpnPermissionRequest = 7417
    private var pendingBlockedPackages: ArrayList<String> = arrayListOf()
    private var requestNotificationsOnResume = false
    private var awaitingBackgroundActivation = false
    private var awaitingBatterySettingsReturn = false
    private var openedManualBatterySettings = false
    private var activeSetupDialog: AlertDialog? = null
    private val chatRunning = AtomicBoolean(false)
    private val chatRequested = AtomicBoolean(false)
    private val chatSessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var chatSocket: DatagramSocket? = null
    @Volatile private var chatMulticastLock: WifiManager.MulticastLock? = null
    @Volatile private var chatNickname = ""
    private val chatId = java.util.UUID.randomUUID().toString()
    private val chatPeerAddresses = ConcurrentHashMap<String, InetAddress>()
    private val chatExecutor = Executors.newSingleThreadExecutor()
    private val chatSendExecutor = Executors.newSingleThreadExecutor()
    private val voiceExecutor = Executors.newSingleThreadExecutor()
    private val voiceReceiveExecutor = Executors.newSingleThreadExecutor()
    private val voiceRunning = AtomicBoolean(false)
    private val voiceSessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val voiceMuted = AtomicBoolean(false)
    @Volatile private var voiceSocket: java.net.MulticastSocket? = null
    @Volatile private var multicastLock: WifiManager.MulticastLock? = null
    private val voiceGroup = InetAddress.getByName("239.10.10.10")
    private val voicePort = 39128
    private val voicePermissionRequest = 7412
    private var localFallbackAttempted = false
    private var pendingPageAfterHome: String? = null
    @Volatile private var currentPageId: String = "home"
    @Volatile private var lastLoadedWebUrl: String = ""
    @Volatile private var hasLoadedContent: Boolean = false
    @Volatile private var homeLoadGeneration: Int = 0
    @Volatile private var homeAssetUrlFallbackTried: Boolean = false
    private var pendingHomeEmptyCheckRunnable: Runnable? = null
    @Volatile private var bridgeAttached: Boolean = false
    @Volatile private var bridgeRecoveryAttempted: Boolean = false
    private var backInvokedCallback: Any? = null
    private val loadingSafetyRunnable = Runnable {
        if (::loading.isInitialized) loading.visibility = View.GONE
    }
    @Volatile private var backgroundedAtMs: Long = 0L
    @Volatile private var wasStoppedInBackground: Boolean = false
    @Volatile private var suppressNextBackgroundReset: Boolean = false
    private val allowedHosts = setOf("k.com", "k.net", "www.k.net", "30.30.30.30", "30.10.10.10", "10.10.10.10")
    private lateinit var downloadHelper: DirectDownloadHelper
    private lateinit var cardPurchaseOverlay: CardPurchaseOverlay
    private lateinit var hdPlayerOverlay: HdPlayerOverlay
    private lateinit var competitionOverlay: CompetitionOverlay
    private lateinit var downloadBanner: LinearLayout
    private var downloadDockHeader: TextView? = null
    private var downloadDockToggleBtn: Button? = null
    private var downloadDockList: LinearLayout? = null
    private var downloadDockCollapsed = false
    private var lastLoungeContentTitle: String = ""
    private data class PendingBlobDownload(
        val blobUrl: String,
        val suggestedName: String?,
        val mimeType: String?,
        val contentTitle: String? = null
    )
    private data class PendingDataDownload(
        val dataUrl: String,
        val suggestedName: String?,
        val mimeType: String?,
        val contentTitle: String? = null
    )
    private var pendingDownloadRequest: DirectDownloadHelper.Request? = null
    private var pendingBlobDownload: PendingBlobDownload? = null
    private var pendingDataDownload: PendingDataDownload? = null
    private var pendingContestSmsDigits: String? = null
    private var pendingSalafniSmsRequest = false
    private var askedDownloadNotificationPermission = false
    private var askedCompetitionNotificationPermission = false
    private val storagePermissionRequest = 7421
    private val smsPermissionRequest = 7422
    private val downloadNotificationPermissionRequest = 7423
    private val salafniSmsPermissionRequest = 7424
    private var smsSentReceiverRegistered = false
    private val hideBannerRunnable = Runnable {
        if (::downloadBanner.isInitialized) downloadBanner.visibility = View.GONE
    }
    companion object {
        private const val STATE_ACTIVE_PAGE = "alkamel_state_active_page"
        private const val STATE_ACTIVE_URL = "alkamel_state_active_url"
        private const val STATE_CARD_OPEN = "alkamel_state_card_open"
        private const val STATE_CARD_URL = "alkamel_state_card_url"
        private const val STATE_HD_OPEN = "alkamel_state_hd_open"
        private const val STATE_HD_VOLUME = "alkamel_state_hd_volume"
        private const val STATE_HD_MULTI_CHANNEL = "alkamel_state_hd_multi_channel"
        private const val STATE_HD_CHANNEL_INDEX = "alkamel_state_hd_channel_index"
        private const val STATE_COMPETITION_OPEN = "alkamel_state_competition_open"
        private const val STATE_COMPETITION_URL = "alkamel_state_competition_url"
        private const val STATE_COMPETITION_DRAFT = "alkamel_state_competition_draft"
        private val VALID_PAGE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,32}$")
    }
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ContestSmsHelper.ACTION_CONTEST_SMS_SENT -> {
                    val body = intent.getStringExtra(ContestSmsHelper.EXTRA_SMS_BODY).orEmpty()
                    val digits = intent.getStringExtra(ContestSmsHelper.EXTRA_SMS_DIGITS).orEmpty()
                    if (resultCode == RESULT_OK) {
                        val msg = "تم إرسال إجابتك ($body) بنجاح إلى الرقم ${ContestSmsHelper.CONTEST_PHONE}."
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        notifyContestSmsResult("sent", msg, body)
                    } else {
                        val opened = ContestSmsHelper.openSmsAppFallback(this@MainActivity, digits)
                        if (opened) {
                            notifyContestSmsResult(
                                "fallback",
                                "تعذر الإرسال المباشر عبر الشبكة؛ تم فتح تطبيق الرسائل بالرسالة ($body) لإرسالها إلى ${ContestSmsHelper.CONTEST_PHONE}.",
                                body
                            )
                        } else {
                            notifyContestSmsResult(
                                "error",
                                "تعذر إرسال الرسالة النصية ($body). تحقق من الشريحة والرصيد ثم حاول مجدداً.",
                                body
                            )
                        }
                    }
                }
                ContestSmsHelper.ACTION_SALAFNI_SMS_SENT -> {
                    if (resultCode == RESULT_OK) {
                        val msg = "تم إرسال طلب السلفة «${ContestSmsHelper.SALAFNI_MESSAGE}» بنجاح إلى الرقم ${ContestSmsHelper.SALAFNI_PHONE}."
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        notifySalafniSmsResult("sent", msg)
                    } else {
                        val opened = ContestSmsHelper.openSalafniSmsAppFallback(this@MainActivity)
                        if (opened) {
                            notifySalafniSmsResult(
                                "fallback",
                                "تعذر الإرسال المباشر عبر الشبكة؛ تم فتح تطبيق الرسائل بالرسالة (${ContestSmsHelper.SALAFNI_MESSAGE}) لإرسالها إلى ${ContestSmsHelper.SALAFNI_PHONE}."
                            )
                        } else {
                            notifySalafniSmsResult(
                                "error",
                                "تعذر إرسال رسالة طلب السلفة (${ContestSmsHelper.SALAFNI_MESSAGE}). تحقق من الشريحة والرصيد ثم حاول مجدداً."
                            )
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true &&
            intent.action == Intent.ACTION_MAIN
        ) {
            finish()
            return
        }
        window.statusBarColor = Color.rgb(7, 20, 38)
        window.navigationBarColor = Color.rgb(7, 20, 38)
        CookieManager.getInstance().setAcceptCookie(true)

        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(7, 20, 38)) }
        web = WebView(this).apply {
            setBackgroundColor(Color.rgb(7, 20, 38))
            // Rely on the window's hardware acceleration without forcing an offscreen hardware
            // layer, which can stall touch dispatch and repaints after pause/resume on Android 12-15.
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            settings.loadsImagesAutomatically = true
            settings.blockNetworkImage = false
            settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            settings.setRenderPriority(android.webkit.WebSettings.RenderPriority.HIGH)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                settings.offscreenPreRaster = true
            }
            runCatching {
                val defaultUa = settings.userAgentString.orEmpty()
                if (defaultUa.isNotBlank()) {
                    settings.userAgentString = defaultUa
                        .replace("; wv)", ")")
                        .replace("Version/4.0 ", "")
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    Log.d("AlkamelNet-Web", "${message.message()} -- ${message.sourceId()}:${message.lineNumber()}")
                    return true
                }

                // Capture target="_blank" and window.open() links from lounges (including download links)
                // and wallet pages so downloads and deep links are never silently dropped.
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    val parentPageUrl = view?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl
                    if (resultMsg == null || (!isUserGesture && !isLoungePage(parentPageUrl))) return false
                    var popupDestroyed = false
                    val popup = WebView(this@MainActivity)
                    val destroyPopup: () -> Unit = {
                        if (!popupDestroyed) {
                            popupDestroyed = true
                            popup.post {
                                runCatching {
                                    popup.stopLoading()
                                    popup.destroy()
                                }
                            }
                        }
                    }
                    popup.settings.javaScriptEnabled = true
                    popup.settings.domStorageEnabled = true
                    popup.settings.javaScriptCanOpenWindowsAutomatically = false
                    popup.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    popup.settings.userAgentString = settings.userAgentString
                    CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
                    popup.addJavascriptInterface(LoungeDownloadBridge(), "AlkamelLoungeDownload")
                    popup.setDownloadListener { dlUrl, userAgent, contentDisposition, mimetype, _ ->
                        handleWebDownload(
                            url = dlUrl,
                            userAgent = userAgent ?: settings.userAgentString,
                            contentDisposition = contentDisposition,
                            mimeType = mimetype,
                            referer = parentPageUrl,
                            sourceWebView = popup
                        )
                        if (dlUrl?.startsWith("blob:", ignoreCase = true) == true) {
                            mainHandler.postDelayed({ destroyPopup() }, 8000L)
                        } else {
                            destroyPopup()
                        }
                    }
                    popup.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            popupView: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val target = request?.url ?: return true
                            val scheme = target.scheme?.lowercase().orEmpty()
                            when {
                                scheme == "blob" || scheme == "data" -> {
                                    handleWebDownload(
                                        url = target.toString(),
                                        userAgent = settings.userAgentString,
                                        contentDisposition = null,
                                        mimeType = null,
                                        referer = parentPageUrl,
                                        sourceWebView = popupView ?: popup
                                    )
                                    if (scheme == "blob") {
                                        mainHandler.postDelayed({ destroyPopup() }, 8000L)
                                    } else {
                                        destroyPopup()
                                    }
                                    return true
                                }
                                isLikelyDirectDownloadUrl(target) -> {
                                    handleWebDownload(
                                        url = target.toString(),
                                        userAgent = settings.userAgentString,
                                        contentDisposition = null,
                                        mimeType = null,
                                        referer = parentPageUrl
                                    )
                                    destroyPopup()
                                    return true
                                }
                                scheme in setOf("http", "https") &&
                                    (target.host in allowedHosts || (isLoungePage(parentPageUrl) && isPrivateLanHost(target.host))) -> {
                                    // Let popup load the URL with full cookies/Referer so Content-Disposition: attachment
                                    // responses automatically trigger popup's DownloadListener without leaving the current page.
                                    return false
                                }
                                scheme == "https" && target.host == "appassets.androidplatform.net" -> {
                                    web.post { if (!isFinishing && !isDestroyed) web.loadUrl(target.toString()) }
                                    destroyPopup()
                                    return true
                                }
                                else -> {
                                    openExternalAppLink(target)
                                    destroyPopup()
                                    return true
                                }
                            }
                        }

                        override fun onPageFinished(popupView: WebView?, url: String?) {
                            super.onPageFinished(popupView, url)
                            if (popupDestroyed) return
                            val target = runCatching { Uri.parse(url ?: return) }.getOrNull() ?: return
                            val scheme = target.scheme?.lowercase().orEmpty()
                            if (scheme in setOf("http", "https") &&
                                (target.host in allowedHosts || (isLoungePage(parentPageUrl) && isPrivateLanHost(target.host)))
                            ) {
                                web.post {
                                    if (!isFinishing && !isDestroyed) {
                                        val headers = if (parentPageUrl.startsWith("http://", true) || parentPageUrl.startsWith("https://", true)) {
                                            mapOf("Referer" to parentPageUrl)
                                        } else {
                                            emptyMap()
                                        }
                                        web.loadUrl(target.toString(), headers)
                                    }
                                }
                                destroyPopup()
                            }
                        }
                    }
                    val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
                        destroyPopup()
                        return false
                    }
                    mainHandler.postDelayed({ destroyPopup() }, 20_000L)
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    return true
                }
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                val activeReferer = this.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl
                handleWebDownload(
                    url = url,
                    userAgent = userAgent ?: settings.userAgentString,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype,
                    referer = activeReferer,
                    sourceWebView = this
                )
            }
            addJavascriptInterface(LoungeDownloadBridge(), "AlkamelLoungeDownload")
            addJavascriptInterface(Bridge(), "AndroidBridge")
            bridgeAttached = true
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    val loaded = assetLoader.shouldInterceptRequest(uri)
                    if (loaded != null) return loaded
                    // Compatibility fallback: serve bundled assets directly if the
                    // AndroidX asset loader cannot resolve a local resource.
                    if (uri.host == "appassets.androidplatform.net" && uri.path?.startsWith("/assets/") == true) {
                        val relative = uri.path!!.removePrefix("/assets/")
                        val mime = when (relative.substringAfterLast('.', "").lowercase()) {
                            "html" -> "text/html"
                            "js" -> "application/javascript"
                            "css" -> "text/css"
                            "json" -> "application/json"
                            "png" -> "image/png"
                            "jpg", "jpeg" -> "image/jpeg"
                            "svg" -> "image/svg+xml"
                            "woff", "woff2" -> "font/woff2"
                            "ttf" -> "font/ttf"
                            else -> "application/octet-stream"
                        }
                        val textMime = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")
                        return try {
                            WebResourceResponse(mime, if (textMime) "UTF-8" else null, assets.open(relative))
                        } catch (e: Exception) {
                            Log.e("AlkamelNet", "Missing bundled asset: $relative", e)
                            null
                        }
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase().orEmpty()
                    val activePageUrl = view?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl
                    val inLounge = isLoungePage(activePageUrl)

                    if (uri.host == "appassets.androidplatform.net" && scheme == "https") return false
                    if (scheme == "blob" || scheme == "data") {
                        handleWebDownload(
                            url = uri.toString(),
                            userAgent = view?.settings?.userAgentString,
                            contentDisposition = null,
                            mimeType = null,
                            referer = activePageUrl,
                            sourceWebView = view
                        )
                        return true
                    }
                    if ((scheme == "http" || scheme == "https") &&
                        uri.host?.lowercase() in setOf("k.net", "www.k.net") &&
                        uri.path?.equals("/Card.html", ignoreCase = true) == true) {
                        runOnUiThread {
                            if (::cardPurchaseOverlay.isInitialized) {
                                closeAllOverlays(except = "card")
                                cardPurchaseOverlay.open(uri.toString())
                            }
                        }
                        return true
                    }
                    if ((scheme == "http" || scheme == "https") &&
                        uri.host?.lowercase() in setOf("k.net", "www.k.net") &&
                        uri.path?.equals("/competition.html", ignoreCase = true) == true) {
                        runOnUiThread {
                            ensureCompetitionNotificationPermission()
                            if (::competitionOverlay.isInitialized) {
                                closeAllOverlays(except = "competition")
                                competitionOverlay.open(uri.toString())
                            }
                        }
                        return true
                    }
                    if (inLounge && isLikelyDirectDownloadUrl(uri)) {
                        handleWebDownload(
                            url = uri.toString(),
                            userAgent = view?.settings?.userAgentString,
                            contentDisposition = null,
                            mimeType = null,
                            referer = activePageUrl,
                            sourceWebView = view
                        )
                        return true
                    }
                    if (scheme in setOf("http", "https") &&
                        (uri.host in allowedHosts || (inLounge && isPrivateLanHost(uri.host)))
                    ) {
                        return false
                    }
                    if (scheme == "https" && uri.host == "wa.me" &&
                        uri.path == "/967772072056") {
                        openExternalAppLink(uri)
                        return true
                    }
                    // Wallet applications use Android deep links (custom schemes or
                    // intent:// URLs). Open them outside WebView only after a user tap.
                    if (request.hasGesture() &&
                        (scheme == "intent" ||
                            (scheme !in setOf("http", "https", "file", "data", "javascript", "about")) ||
                            (scheme in setOf("http", "https") && uri.host !in allowedHosts))) {
                        openExternalAppLink(uri)
                        return true
                    }
                    Log.w("AlkamelNet", "Blocked navigation without an allowed user action: $uri")
                    return true
                }

                override fun onRenderProcessGone(view: WebView?, detail: android.webkit.RenderProcessGoneDetail?): Boolean {
                    Log.e("AlkamelNet", "WebView renderer exited; recovering Activity")
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) recreate()
                    }
                    return true
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedWebUrl = url
                    }
                    // Keep the native JavaScript bridge limited to bundled application pages.
                    // The bundled home is loaded with loadDataWithBaseURL and some
                    // WebView versions report its document URL as data:. Keep the native
                    // bridge attached for that embedded home document; remote service pages
                    // still have the bridge removed.
                    if (urlIsLocal(url) || isLiveCompetitionPage(url) || url?.startsWith("data:") == true) {
                        lastLoungeContentTitle = ""
                        if (!bridgeAttached) {
                            view?.addJavascriptInterface(Bridge(), "AndroidBridge")
                            bridgeAttached = true
                        }
                    } else if (!url.isNullOrBlank() && url != "about:blank") {
                        if (bridgeAttached) {
                            view?.removeJavascriptInterface("AndroidBridge")
                            bridgeAttached = false
                        }
                    }
                    // Keep the initial startup loader visible until the home document paints;
                    // avoid flashing the full-screen loader on subsequent local or LAN transitions.
                    val isLocalHome = urlIsLocal(url) || url?.startsWith("data:") == true
                    if (isLocalHome) {
                        hideError()
                        if (hasLoadedContent) showLoading(false) else showLoading(true)
                    } else if (url?.startsWith("http://30.") == true || url?.startsWith("http://10.") == true) {
                        showLoading(false)
                    } else if (!hasLoadedContent) {
                        showLoading(true)
                    }
                    Log.i("AlkamelNet", "Page started: $url")
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    hideError()
                    val isHomeDoc = url == homeUrl || url?.startsWith(homeUrl) == true || url?.startsWith("data:") == true
                    if (!isHomeDoc) {
                        hasLoadedContent = true
                    }
                    showLoading(false)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedWebUrl = url
                    }
                    Log.i("AlkamelNet", "Page finished: $url")
                    val isHomeDocument = url == homeUrl || url?.startsWith(homeUrl) == true || url?.startsWith("data:") == true
                    if (isHomeDocument) {
                        val returnPage = pendingPageAfterHome
                        pendingPageAfterHome = null
                        if (!returnPage.isNullOrBlank() && VALID_PAGE_ID_REGEX.matches(returnPage)) {
                            currentPageId = returnPage
                            view?.evaluateJavascript("if(typeof showPage==='function')showPage('$returnPage');", null)
                        }
                        verifyHomeDocumentReady(
                            view = view,
                            generation = homeLoadGeneration,
                            attempt = 0,
                            returnPage = returnPage
                        )
                    } else {
                        hasLoadedContent = true
                        hideError()
                        showLoading(false)
                        if (isLoungePage(url)) {
                            injectLoungeDownloadHook(view)
                        }
                    }
                }

                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedWebUrl = url
                    }
                    if (isLoungePage(url)) {
                        injectLoungeDownloadHook(view)
                        view?.evaluateJavascript(
                            "window.__alkamelRefreshTitle && window.__alkamelRefreshTitle();",
                            null
                        )
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (!urlIsLocal(failingUrl) && (urlIsLocal(view?.url) || view?.url?.startsWith("data:") == true)) {
                        return
                    }
                    if (failingUrl == view?.url) {
                        Log.e("AlkamelNet", "Load error $errorCode: $description ($failingUrl)")
                        if (urlIsLocal(failingUrl)) loadHomeFallback(description ?: "خطأ غير معروف")
                        else { showLoading(false); showError("تعذر تحميل الصفحة المطلوبة. تحقق من الاتصال بشبكة الكامل.") }
                    }
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        if (request.url?.host != "appassets.androidplatform.net" &&
                            (urlIsLocal(view?.url) || view?.url?.startsWith("data:") == true)
                        ) {
                            return
                        }
                        val description = error?.description?.toString() ?: "تعذر تحميل الصفحة"
                        Log.e("AlkamelNet", "Main frame error: $description")
                        if (request.url?.host == "appassets.androidplatform.net") loadHomeFallback(description)
                        else { showLoading(false); showError("تعذر تحميل الصفحة المطلوبة. تحقق من الاتصال بشبكة الكامل.") }
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) {
                        if (request.url?.host != "appassets.androidplatform.net" &&
                            (urlIsLocal(view?.url) || view?.url?.startsWith("data:") == true)
                        ) {
                            return
                        }
                        Log.e("AlkamelNet", "HTTP error ${errorResponse?.statusCode} at ${request.url}")
                        val message = "HTTP ${errorResponse?.statusCode ?: "?"}"
                        if (request.url.host == "appassets.androidplatform.net") loadHomeFallback(message)
                        else { showLoading(false); showError("تعذر فتح الصفحة المطلوبة ($message).") }
                    }
                }
            }
        }

        loading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(7, 20, 38))
            addView(ProgressBar(this@MainActivity))
            addView(TextView(this@MainActivity).apply {
                text = "جاري تشغيل الكامل-نت…"
                setTextColor(Color.WHITE)
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(24, 18, 24, 0)
            })
        }
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 24, 28, 24)
            setBackgroundColor(Color.rgb(7, 20, 38))
            addView(TextView(this@MainActivity).apply {
                text = "تعذر تشغيل التطبيق"
                setTextColor(Color.WHITE)
                textSize = 21f
                gravity = Gravity.CENTER
            })
            addView(TextView(this@MainActivity).apply {
                tag = "error_text"
                setTextColor(Color.LTGRAY)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, 14, 0, 18)
            })
            addView(Button(this@MainActivity).apply {
                text = "إعادة المحاولة"
                setOnClickListener { hideError(); verifyPrivateNetworkAccess { loadHome() } }
            })
        }
        downloadHelper = DirectDownloadHelper(this) { event -> handleDownloadEvent(event) }
        cardPurchaseOverlay = CardPurchaseOverlay(
            activity = this,
            onDownloadRequested = { request -> handleDirectDownloadRequest(request) },
            onClosed = { restoreMainWebInteraction() }
        )
        hdPlayerOverlay = HdPlayerOverlay(
            activity = this,
            onExternalPlayerRequested = { url, pkg -> launchExternalPlayer(url, pkg) },
            onOpenFhdRequested = { fhdUrl -> openFhdInApp(fhdUrl) },
            onClosed = { restoreMainWebInteraction() }
        )
        competitionOverlay = CompetitionOverlay(
            activity = this,
            onDownloadRequested = { request -> handleDirectDownloadRequest(request) },
            onSendContestSms = { digits -> handleContestSmsFromUi(digits) },
            onClosed = { restoreMainWebInteraction() }
        )
        downloadBanner = buildDownloadBanner()

        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        root.addView(loading, FrameLayout.LayoutParams(-1, -1))
        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))
        root.addView(cardPurchaseOverlay.rootView, FrameLayout.LayoutParams(-1, -1))
        root.addView(competitionOverlay.rootView, FrameLayout.LayoutParams(-1, -1))
        root.addView(hdPlayerOverlay.rootView, FrameLayout.LayoutParams(-1, -1))
        root.addView(
            downloadBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                val margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics).toInt()
                setMargins(margin, margin, margin, margin)
            }
        )
        errorPanel.visibility = View.GONE
        downloadBanner.visibility = View.GONE
        setContentView(root)
        downloadHelper.restoreAndAutoResume()
        renderDownloadDock(downloadHelper.getTasksSnapshot())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerPredictiveBackCallback()
        }
        registerSmsSentReceiver()
        createEventNotificationChannel()
        CompetitionNotificationManager.ensureNotificationChannel(this)
        showFirstRunSetupIfNeeded()
        // Initialize the hidden portal WebView only when a subscriber changes a setting.
        // Avoid loading a second k.com page during normal app startup.

        val openCompetitionFromNotice =
            intent?.getBooleanExtra(CompetitionNotificationManager.EXTRA_OPEN_COMPETITION, false) == true

        // Preserve active screen, section, external page, or overlay across recreation.
        if (savedInstanceState != null) {
            val savedPage = savedInstanceState.getString(STATE_ACTIVE_PAGE)
                ?.takeIf { VALID_PAGE_ID_REGEX.matches(it) } ?: "home"
            val savedUrl = savedInstanceState.getString(STATE_ACTIVE_URL).orEmpty()
            val savedCardOpen = savedInstanceState.getBoolean(STATE_CARD_OPEN, false)
            val savedCardUrl = savedInstanceState.getString(STATE_CARD_URL).orEmpty()
            val savedHdOpen = savedInstanceState.getBoolean(STATE_HD_OPEN, false)
            val savedHdVolume = savedInstanceState.getInt(STATE_HD_VOLUME, 100)
            val savedHdMulti = savedInstanceState.getBoolean(STATE_HD_MULTI_CHANNEL, false)
            val savedHdChannel = savedInstanceState.getInt(STATE_HD_CHANNEL_INDEX, 0)
            val savedCompetitionOpen = savedInstanceState.getBoolean(STATE_COMPETITION_OPEN, false)
            val savedCompetitionUrl = savedInstanceState.getString(STATE_COMPETITION_URL).orEmpty()
            val savedCompetitionDraft = savedInstanceState.getString(STATE_COMPETITION_DRAFT)

            currentPageId = savedPage
            pendingPageAfterHome = savedPage.takeIf { it != "home" }

            verifyPrivateNetworkAccess(showLoader = false) {
                if (savedUrl.isNotBlank() && isExternalServiceUrl(savedUrl)) {
                    lastLoadedWebUrl = savedUrl
                    web.loadUrl(savedUrl)
                } else {
                    loadHome()
                }
                when {
                    openCompetitionFromNotice -> handleCompetitionNotificationIntent(intent)
                    savedHdOpen -> {
                        if (savedHdMulti) hdPlayerOverlay.openMainLive(savedHdChannel, savedHdVolume)
                        else hdPlayerOverlay.open(HdPlayerOverlay.HD_STREAM_URL, savedHdVolume)
                    }
                    savedCompetitionOpen -> competitionOverlay.open(
                        savedCompetitionUrl.ifBlank { CompetitionOverlay.COMPETITION_URL },
                        savedCompetitionDraft
                    )
                    savedCardOpen -> cardPurchaseOverlay.open(
                        savedCardUrl.ifBlank { CardPurchaseOverlay.CARD_PURCHASE_URL }
                    )
                }
                io.execute {
                    runCatching {
                        CompetitionNotificationManager.syncAndCheckNotifications(applicationContext, forceFetch = true)
                    }
                }
            }
        } else {
            verifyPrivateNetworkAccess(showLoader = true) {
                loadHome()
                if (openCompetitionFromNotice) {
                    handleCompetitionNotificationIntent(intent)
                }
                io.execute {
                    runCatching {
                        CompetitionNotificationManager.syncAndCheckNotifications(applicationContext, forceFetch = true)
                    }
                }
            }
        }
    }

    private fun handleCompetitionNotificationIntent(targetIntent: Intent?): Boolean {
        if (targetIntent?.getBooleanExtra(CompetitionNotificationManager.EXTRA_OPEN_COMPETITION, false) != true) {
            return false
        }
        targetIntent.removeExtra(CompetitionNotificationManager.EXTRA_OPEN_COMPETITION)
        if (::competitionOverlay.isInitialized) {
            closeAllOverlays(except = "competition")
            competitionOverlay.open(CompetitionOverlay.COMPETITION_URL)
            return true
        }
        return false
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            if (intent.getBooleanExtra(CompetitionNotificationManager.EXTRA_OPEN_COMPETITION, false)) {
                verifyPrivateNetworkAccess(showLoader = false) {
                    handleCompetitionNotificationIntent(intent)
                }
            }
        }
    }


    @SuppressLint("SetJavaScriptEnabled")
    private fun initializeCommandWebView() {
        commandWeb = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url?.startsWith("http://k.com") == true) {
                        view?.evaluateJavascript("if(typeof getRequest==='function')getRequest('/status?var=callBack');", null)
                        view?.evaluateJavascript(
                            "(function(){var n=0;var t=setInterval(function(){n++;if(window.un&&window.un.username){clearInterval(t);window.portalCommandReady=true;}else if(n>=40){clearInterval(t);}},250);})()",
                            null
                        )
                        commandPageReady = true
                        runPendingCommand()
                    }
                }
            }
            alpha = 0f
        }
        commandWeb?.let { hidden ->
            root.addView(hidden, FrameLayout.LayoutParams(1, 1))
            hidden.loadUrl("http://k.com/")
        }
    }

    private fun runPendingCommand() {
        val command = pendingCommand ?: return
        val target = commandWeb ?: return
        if (!commandPageReady || commandAttemptInProgress) return
        commandAttemptInProgress = true
        val speed = JSONObject.quote(command.first)
        val flag = JSONObject.quote(command.second ?: "")
        target.evaluateJavascript(
            "(function(){if(typeof loginst!=='function')return 'missing-loginst';if(!window.un||!window.un.username)return 'subscriber-not-ready';loginst($speed,$flag);return 'submitted';})()"
        ) { result ->
            runOnUiThread {
                commandAttemptInProgress = false
                if (pendingCommand != command) {
                    pendingCommandAttempts = 0
                    runPendingCommand()
                    return@runOnUiThread
                }
                val success = result?.contains("submitted") == true
                val waitingForSubscriber = result?.contains("subscriber-not-ready") == true
                if (waitingForSubscriber && pendingCommandAttempts < 20) {
                    pendingCommandAttempts++
                    target.postDelayed({ runPendingCommand() }, 500)
                    return@runOnUiThread
                }
                pendingCommand = null
                pendingCommandAttempts = 0
                val message = when {
                    success -> "تم تمرير الطلب إلى كود الموقع الأصلي."
                    waitingForSubscriber -> "لم تكتمل قراءة بيانات المشترك من بوابة الشبكة؛ لم يتم إرسال الطلب."
                    else -> "تعذر العثور على دالة الموقع الأصلية؛ لم يتم إرسال الطلب."
                }
                web.evaluateJavascript(
                    "if(document.getElementById('speedNotice')){document.getElementById('speedNotice').textContent=${JSONObject.quote(message)};if(${success})setTimeout(function(){if(window.AndroidBridge)AndroidBridge.refresh();},1200);}if(document.getElementById('googleNotice'))document.getElementById('googleNotice').textContent=${JSONObject.quote(message)};",
                    null
                )
                if (!success) Log.e("AlkamelNet", "Original portal command was not submitted: $result")
            }
        }
    }


    private fun ensureBackgroundService(
        showErrorToast: Boolean = false,
        showActivationNotice: Boolean = false
    ): Boolean {
        val started = BackgroundActivationHelper.startKeepAliveService(
            context = this,
            showActivationNotification = showActivationNotice
        )
        if (!started && showErrorToast) {
            Toast.makeText(
                this,
                "تعذر بدء خدمة العمل في الخلفية حالياً؛ حاول مرة أخرى.",
                Toast.LENGTH_LONG
            ).show()
        }
        return started
    }

    private fun showFirstRunSetupIfNeeded() {
        val prefs = getSharedPreferences("alkamel_app_setup", MODE_PRIVATE)
        if (prefs.getBoolean("first_run_setup_asked", false)) {
            if (BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
                if (BackgroundActivationHelper.hasNotificationPermission(this)) {
                    ensureBackgroundService()
                } else {
                    BackgroundActivationHelper.markForcedBackgroundEnabled(this, false)
                }
            }
            ensureCompetitionNotificationPermission()
            return
        }
        activeSetupDialog?.dismiss()
        activeSetupDialog = AlertDialog.Builder(this)
            .setTitle("تفعيل عمل شبكة الكامل في الخلفية")
            .setMessage("فعّل العمل المستمر في الخلفية لتبقى خدمات شبكة الكامل والدردشة والإشعارات نشطة باستمرار مع إعادة تشغيل تلقائية عند الحاجة.")
            .setCancelable(false)
            .setNegativeButton("لاحقاً") { _, _ ->
                activeSetupDialog = null
                BackgroundActivationHelper.markForcedBackgroundEnabled(this, false)
                ensureCompetitionNotificationPermission()
            }
            .setPositiveButton("تفعيل الآن") { _, _ ->
                activeSetupDialog = null
                prefs.edit()
                    .putBoolean("first_run_setup_asked", true)
                    .putBoolean("background_enabled", false)
                    .putBoolean("background_verified", false)
                    .apply()
                awaitingBackgroundActivation = true
                openedManualBatterySettings = false
                requestNotificationsOnResume = false
                if (!BackgroundActivationHelper.hasNotificationPermission(this)) {
                    requestNotificationPermission()
                } else {
                    continueBackgroundActivationAfterNotification()
                }
            }
            .show()
    }

    private fun openOptionalBatterySettings() {
        if (isFinishing || isDestroyed) return
        openedManualBatterySettings = true
        awaitingBatterySettingsReturn = true
        suppressNextBackgroundReset = true
        val opened = BackgroundActivationHelper.openBatterySettingsScreen(this)
        if (!opened) {
            awaitingBatterySettingsReturn = false
            Toast.makeText(
                this,
                "تعذر فتح إعدادات البطارية تلقائياً؛ يمكنك ضبط وضع البطارية على Unrestricted يدوياً من إعدادات الهاتف.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun continueBackgroundActivationAfterNotification() {
        if (isFinishing || isDestroyed) return
        // Start forced persistent foreground service immediately inside the app — never open Battery or App info.
        BackgroundActivationHelper.markForcedBackgroundEnabled(this, true)
        val started = ensureBackgroundService(showErrorToast = true, showActivationNotice = true)
        if (!started) {
            BackgroundActivationHelper.markForcedBackgroundEnabled(this, false)
            awaitingBackgroundActivation = false
            return
        }
        verifyBackgroundActivationStatus(fromBatteryReturn = false)
    }

    private fun verifyBackgroundActivationStatus(fromBatteryReturn: Boolean, attempt: Int = 0) {
        if (isFinishing || isDestroyed) return
        if (attempt == 0 &&
            BackgroundActivationHelper.hasNotificationPermission(this) &&
            !ChatKeepAliveService.isServiceRunning
        ) {
            ensureBackgroundService()
        }
        mainHandler.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val status = BackgroundActivationHelper.getRealStatus(this)
            if (status.notificationGranted && !status.serviceRunning && attempt < 2) {
                verifyBackgroundActivationStatus(fromBatteryReturn, attempt + 1)
                return@postDelayed
            }
            BackgroundActivationHelper.persistRealStatus(this, status)
            awaitingBackgroundActivation = false
            if (fromBatteryReturn) {
                openedManualBatterySettings = false
                if (status.batteryUnrestricted) {
                    if (status.notificationGranted && !status.serviceRunning) {
                        ensureBackgroundService()
                    }
                    Toast.makeText(
                        this,
                        "تم ضبط البطارية على الوضع غير المقيد (Unrestricted) بنجاح.",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        "الخدمة تعمل في الخلفية حالياً بشكل مستمر.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@postDelayed
            }
            when {
                status.isServiceActivated -> {
                    BackgroundActivationHelper.postBackgroundActivatedNotification(this)
                    val msg = "تم تفعيل خدمة العمل الإجباري في الخلفية بنجاح ✓"
                    notifyBackgroundActivationUi(true, msg)
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
                !status.notificationGranted -> {
                    val msg = "لم يتم التفعيل: يلزم السماح بإذن الإشعارات أولاً لتشغيل خدمة الخلفية."
                    notifyBackgroundActivationUi(false, msg)
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
                else -> {
                    val msg = "تعذر تأكيد تشغيل خدمة العمل في الخلفية حالياً؛ حاول مرة أخرى."
                    notifyBackgroundActivationUi(false, msg)
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }, if (attempt == 0) 400L else 600L)
    }

    private fun notifyBackgroundActivationUi(active: Boolean, message: String) {
        if (isFinishing || isDestroyed || !::web.isInitialized) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::web.isInitialized) {
                web.evaluateJavascript(
                    "window.onBackgroundActivationState&&window.onBackgroundActivationState($active,${JSONObject.quote(message)});",
                    null
                )
            }
        }
    }

    private fun createEventNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(notificationChannelId, "تنبيهات شبكة الكامل", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "إشعارات الدردشة والإعلانات والعروض والتنبيهات المهمة"
                enableVibration(true)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            suppressNextBackgroundReset = true
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), notificationPermissionRequest)
        }
    }

    private fun ensureCompetitionNotificationPermission() {
        if (askedCompetitionNotificationPermission || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= 33 && !BackgroundActivationHelper.hasNotificationPermission(this)) {
            askedCompetitionNotificationPermission = true
            requestNotificationPermission()
        }
    }

    private fun postEventNotification(title: String, message: String, notificationId: Int) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val openApp = PendingIntent.getActivity(
            this, notificationId,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, notificationChannelId) else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
        }
        val notification = builder.setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(message.take(180))
            .setStyle(Notification.BigTextStyle().bigText(message.take(500)))
            .setAutoCancel(true).setContentIntent(openApp).build()
        getSystemService(NotificationManager::class.java).notify(notificationId, notification)
    }

    private fun notifyIncomingChat(obj: JSONObject) {
        if (appInForeground) return
        val type = obj.optString("type")
        val sender = obj.optString("name", "عضو")
        val message = obj.optString("text").trim()
        val privateMessage = type == "private_message" && obj.optString("to") == chatId
        val privateRequest = type == "private_request" && obj.optString("to") == chatId
        val nickname = chatNickname.trim()
        val mentioned = nickname.isNotEmpty() && message.contains(nickname, ignoreCase = true)
        if (type != "message" && !privateMessage && !privateRequest) return
        val title = when {
            privateRequest -> "طلب محادثة خاصة جديد"
            privateMessage -> "رسالة خاصة جديدة من $sender"
            mentioned -> "تم ذكرك في دردشة شبكة الكامل"
            else -> "رسالة جديدة في دردشة شبكة الكامل"
        }
        val body = when {
            privateRequest -> "يريد $sender بدء محادثة خاصة معك."
            else -> "$sender: $message"
        }
        postEventNotification(title, body, (System.currentTimeMillis() % 2000000000L).toInt())
    }

    private fun startLanChat(name: String, ensureService: Boolean = true) {
        val clean = name.trim().take(24)
        if (clean.isEmpty()) return
        chatNickname = clean
        chatRequested.set(true)
        if (ensureService && getSharedPreferences("alkamel_app_setup", MODE_PRIVATE).getBoolean("background_enabled", false)) {
        val keepAlive = Intent(this, ChatKeepAliveService::class.java).apply { action = ChatKeepAliveService.ACTION_START }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(keepAlive) else startService(keepAlive)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to start background chat service", e)
            runOnUiThread { if (::web.isInitialized && !isDestroyed) web.evaluateJavascript("window.onChatServiceError&&window.onChatServiceError();", null) }
        }
        }
        if (!chatRunning.compareAndSet(false, true)) {
            sendLanPacket("presence", "")
            return
        }
        val sessionId = chatSessionGeneration.incrementAndGet()
        chatExecutor.execute {
            var sessionSocket: DatagramSocket? = null
            var sessionMulticastLock: WifiManager.MulticastLock? = null
            try {
                if (chatSessionGeneration.get() != sessionId || !chatRunning.get()) return@execute
                // Bind the receiver to Wi-Fi explicitly; wildcard UDP sockets can
                // otherwise follow Android's cellular/default route and miss LAN packets.
                val wifiNetwork = chatWifiNetwork()
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                runCatching {
                    sessionMulticastLock = wifi.createMulticastLock("AlkamelNetChat").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                    chatMulticastLock = sessionMulticastLock
                }.onFailure { Log.w("AlkamelNet", "Unable to acquire chat Wi-Fi receive lock", it) }
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1000
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && wifiNetwork != null) {
                        runCatching { wifiNetwork.bindSocket(this) }
                            .onFailure { Log.w("AlkamelNet", "Unable to bind chat receiver to Wi-Fi network", it) }
                    }
                    bind(java.net.InetSocketAddress(39127))
                }
                sessionSocket = socket
                if (chatSessionGeneration.get() != sessionId || !chatRunning.get()) {
                    socket.close()
                    return@execute
                }
                chatSocket = socket
                notifyChatState("joined", "")
                var lastPresence = 0L
                while (chatRunning.get() && chatSessionGeneration.get() == sessionId) {
                    val now = System.currentTimeMillis()
                    if (now - lastPresence >= 5000) { sendLanPacket("presence", ""); lastPresence = now }
                    try {
                        val buffer = ByteArray(4096); val packet = DatagramPacket(buffer, buffer.size); socket.receive(packet)
                        val raw = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val obj = JSONObject(raw)
                        val packetType = obj.optString("type")
                        val senderId = obj.optString("id")
                        if (senderId != chatId) {
                            // Learn the sender's current LAN address from both presence and
                            // private handshake packets. The receiver may not have seen the
                            // sender's latest broadcast yet when it needs to accept/reject.
                            if (packetType in setOf("presence", "private_request", "private_response", "private_message")) {
                                chatPeerAddresses[senderId] = packet.address
                            }
                            val isPublicPacket = packetType in setOf("presence", "message")
                            val isPrivatePacket = packetType in setOf("private_request", "private_response", "private_message") && obj.optString("to") == chatId
                            if (isPublicPacket || isPrivatePacket) {
                                if (packetType == "message" || packetType == "private_message" || packetType == "private_request") {
                                    try { notifyIncomingChat(obj) } catch (notificationError: Exception) { Log.w("AlkamelNet", "Unable to show chat notification", notificationError) }
                                }
                                runOnUiThread { if (::web.isInitialized && !isFinishing && !isDestroyed) web.evaluateJavascript("if(window.onLanChatPacket)window.onLanChatPacket(${JSONObject.quote(raw)});", null) }
                            }
                        }
                    } catch (_: SocketTimeoutException) { }
                }
            } catch (e: SocketException) {
                // Closing a DatagramSocket while receive() is blocked raises EBADF.
                // Treat intentional shutdown as normal; retry unexpected socket loss.
                if (chatRunning.get() && chatRequested.get() && chatSessionGeneration.get() == sessionId) {
                    Log.w("AlkamelNet", "LAN chat socket interrupted; preparing reconnect", e)
                    chatRunning.set(false)
                    notifyChatState("reconnecting", "انقطع اتصال الدردشة مؤقتاً، جارٍ إعادة الاتصال…")
                    try { Thread.sleep(1200) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    if (chatRequested.get() && chatSessionGeneration.get() == sessionId) startLanChat(chatNickname, ensureService = false)
                }
            } catch (e: Exception) {
                if (chatRunning.get() && chatRequested.get() && chatSessionGeneration.get() == sessionId) {
                    Log.e("AlkamelNet", "LAN chat socket failed", e)
                    chatRunning.set(false)
                    notifyChatState("reconnecting", "حدث انقطاع في اتصال الدردشة، جارٍ إعادة المحاولة…")
                    try { Thread.sleep(1500) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    if (chatRequested.get()) startLanChat(chatNickname, ensureService = false)
                } else {
                    Log.d("AlkamelNet", "LAN chat receiver stopped during socket cleanup")
                }
            } finally {
                try { sessionSocket?.close() } catch (_: Exception) { }
                if (chatSocket === sessionSocket) chatSocket = null
                runCatching { sessionMulticastLock?.let { if (it.isHeld) it.release() } }
                    .onFailure { Log.w("AlkamelNet", "Unable to release chat Wi-Fi lock", it) }
                if (chatMulticastLock === sessionMulticastLock) chatMulticastLock = null
            }
        }
    }
    private fun notifyChatState(state: String, detail: String) {
        val stateJson = JSONObject.quote(state)
        val detailJson = JSONObject.quote(detail)
        runOnUiThread {
            if (::web.isInitialized && !isFinishing && !isDestroyed) {
                web.evaluateJavascript("window.onChatState&&window.onChatState($stateJson,$detailJson);", null)
            }
        }
    }

    /** Select the connected Wi-Fi network rather than Android's default route. */
    private fun chatWifiNetwork(): Network? {
        return try {
            val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
            val candidates = buildList {
                connectivity.activeNetwork?.let { add(it) }
                addAll(connectivity.allNetworks)
            }.distinct()
            candidates.firstOrNull { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (e: Exception) {
            Log.w("AlkamelNet", "Unable to identify active Wi-Fi network for chat", e)
            null
        }
    }

    /**
     * Resolve broadcast routes from the actual local interfaces instead of relying
     * only on ConnectivityManager.activeNetwork. Android may report cellular as the
     * active default network while Wi-Fi is still the LAN used by the chat room.
     */
    private fun chatBroadcastRoutes(): List<Pair<InetAddress, InetAddress>> {
        val routes = linkedMapOf<String, Pair<InetAddress, InetAddress>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.asSequence()?.toList().orEmpty()
            interfaces.forEach { network ->
                val name = network.name.lowercase()
                val isLanInterface = name.startsWith("wlan") || name.startsWith("wifi") ||
                    name.startsWith("ap") || name.startsWith("eth")
                if (!isLanInterface || !runCatching { network.isUp && !network.isLoopback && !network.isVirtual }.getOrDefault(false)) {
                    return@forEach
                }
                network.interfaceAddresses.forEach { address ->
                    val local = address.address
                    val broadcast = address.broadcast
                    if (local is java.net.Inet4Address && broadcast is java.net.Inet4Address &&
                        !local.isLoopbackAddress && !local.isLinkLocalAddress && !broadcast.isAnyLocalAddress) {
                        val key = "${local.hostAddress}->${broadcast.hostAddress}"
                        routes[key] = local to broadcast
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("AlkamelNet", "Unable to enumerate LAN broadcast interfaces", e)
        }
        return routes.values.toList()
    }

    private fun sendLanPacket(type: String, message: String) {
        if (!chatRunning.get()) return
        val sessionId = chatSessionGeneration.get()
        val messageId = if (type == "message") java.util.UUID.randomUUID().toString() else ""
        val payload = JSONObject().put("type", type).put("id", chatId).put("name", chatNickname)
            .put("text", message).apply { if (messageId.isNotEmpty()) put("messageId", messageId) }
            .toString().toByteArray(Charsets.UTF_8)
        chatSendExecutor.execute {
            if (!chatRunning.get() || chatSessionGeneration.get() != sessionId) return@execute
            try {
                val routes = chatBroadcastRoutes()
                val limitedBroadcast = InetAddress.getByName("255.255.255.255")
                val copies = if (type == "message") 3 else 1
                if (routes.isEmpty()) {
                    DatagramSocket(null).use { sender ->
                        sender.broadcast = true
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            chatWifiNetwork()?.let { network ->
                                runCatching { network.bindSocket(sender) }
                                    .onFailure { Log.w("AlkamelNet", "Unable to bind fallback chat sender to Wi-Fi", it) }
                            }
                        }
                        sender.bind(java.net.InetSocketAddress(0))
                        repeat(copies) { index ->
                            if (chatRunning.get() && chatSessionGeneration.get() == sessionId) sender.send(DatagramPacket(payload, payload.size, limitedBroadcast, 39127))
                            if (index < copies - 1) Thread.sleep(90)
                        }
                    }
                } else {
                    routes.forEach { (localAddress, subnetBroadcast) ->
                        if (!chatRunning.get() || chatSessionGeneration.get() != sessionId) return@forEach
                        DatagramSocket(null).use { sender ->
                            sender.reuseAddress = true
                            sender.broadcast = true
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                                chatWifiNetwork()?.let { network ->
                                    runCatching { network.bindSocket(sender) }
                                        .onFailure { Log.w("AlkamelNet", "Unable to bind chat sender to Wi-Fi", it) }
                                }
                            }
                            sender.bind(java.net.InetSocketAddress(localAddress, 0))
                            repeat(copies) { index ->
                                if (chatRunning.get() && chatSessionGeneration.get() == sessionId) {
                                    sender.send(DatagramPacket(payload, payload.size, subnetBroadcast, 39127))
                                    // Limited broadcast is retained as a fallback for APs
                                    // that do not forward the calculated subnet broadcast.
                                    if (subnetBroadcast != limitedBroadcast) {
                                        sender.send(DatagramPacket(payload, payload.size, limitedBroadcast, 39127))
                                    }
                                }
                                if (index < copies - 1) Thread.sleep(90)
                            }
                        }
                    }
                }
                Log.d("AlkamelNet", "LAN chat packet sent through ${routes.size} LAN interfaces")
            } catch (e: Exception) {
                Log.w("AlkamelNet", "LAN chat send failed", e)
            }
        }
    }
    private fun sendPrivateLanPacket(type: String, targetId: String, requestId: String, message: String) {
        if (!chatRunning.get() || targetId.isBlank() || requestId.isBlank()) return
        val sessionId = chatSessionGeneration.get()
        val address = chatPeerAddresses[targetId] ?: run {
            Log.w("AlkamelNet", "Private chat target is not present in the LAN peer table")
            return
        }
        val payload = JSONObject()
            .put("type", type)
            .put("id", chatId)
            .put("name", chatNickname)
            .put("to", targetId)
            .put("requestId", requestId)
            .put("text", message.take(1000))
            .toString().toByteArray(Charsets.UTF_8)
        chatSendExecutor.execute {
            if (!chatRunning.get() || chatSessionGeneration.get() != sessionId) return@execute
            try {
                DatagramSocket(null).use { sender ->
                    // Private unicast packets must follow the same Wi-Fi route as
                    // group chat; otherwise Android may send them over cellular.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        chatWifiNetwork()?.let { network ->
                            runCatching { network.bindSocket(sender) }
                                .onFailure { Log.w("AlkamelNet", "Unable to bind private chat sender to Wi-Fi", it) }
                        }
                    }
                    sender.bind(java.net.InetSocketAddress(0))
                    sender.send(DatagramPacket(payload, payload.size, address, 39127))
                }
            } catch (e: Exception) {
                Log.w("AlkamelNet", "Private LAN packet send failed", e)
            }
        }
    }

    private fun stopLanChat() {
        chatSessionGeneration.incrementAndGet()
        chatRequested.set(false)
        chatRunning.set(false)
        chatPeerAddresses.clear()
        chatSocket?.close()
        chatSocket = null
        runCatching { chatMulticastLock?.let { if (it.isHeld) it.release() } }
            .onFailure { Log.w("AlkamelNet", "Unable to release chat Wi-Fi lock", it) }
        chatMulticastLock = null
        notifyChatState("stopped", "")
    }


    private fun requestVoiceRoom() {
        runOnUiThread {
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                suppressNextBackgroundReset = true
                requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), voicePermissionRequest)
            } else startVoiceRoom()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        suppressNextBackgroundReset = false
        wasStoppedInBackground = false
        if (requestCode == notificationPermissionRequest) {
            val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (awaitingBackgroundActivation) {
                if (granted) {
                    continueBackgroundActivationAfterNotification()
                } else {
                    awaitingBackgroundActivation = false
                    awaitingBatterySettingsReturn = false
                    BackgroundActivationHelper.persistRealStatus(this, BackgroundActivationHelper.getRealStatus(this))
                    Toast.makeText(
                        this,
                        "لم يتم تفعيل خدمة العمل في الخلفية: يلزم السماح بإذن الإشعارات أولاً.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            if (granted) {
                io.execute {
                    runCatching {
                        CompetitionNotificationManager.syncAndCheckNotifications(applicationContext, forceFetch = true)
                    }
                }
            }
            return
        }
        if (requestCode == wifiScanPermissionRequest) {
            if (grantResults.size > 1 && grantResults[1] == PackageManager.PERMISSION_GRANTED) {
                performNearbyWifiScan()
            } else {
                runOnUiThread { if (::web.isInitialized) web.evaluateJavascript("window.onNearbyWifiResult&&window.onNearbyWifiResult({error:'يلزم السماح بإذن الموقع لعرض الشبكات القريبة'});", null) }
            }
            return
        }
        if (requestCode == storagePermissionRequest) {
            val pending = pendingDownloadRequest
            val pendingData = pendingDataDownload
            val pendingBlob = pendingBlobDownload
            pendingDownloadRequest = null
            pendingDataDownload = null
            pendingBlobDownload = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                when {
                    pending != null -> downloadHelper.startHttpDownload(pending)
                    pendingData != null -> downloadHelper.startBase64Download(
                        pendingData.dataUrl,
                        pendingData.suggestedName,
                        pendingData.mimeType,
                        pendingData.contentTitle
                    )
                    pendingBlob != null -> fetchBlobInWebView(
                        web,
                        pendingBlob.blobUrl,
                        pendingBlob.suggestedName,
                        pendingBlob.mimeType,
                        pendingBlob.contentTitle
                    )
                }
            } else {
                Toast.makeText(this, "يلزم منح إذن التخزين لحفظ الملفات في مجلد Downloads", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (requestCode == smsPermissionRequest) {
            val digits = pendingContestSmsDigits
            pendingContestSmsDigits = null
            if (digits.isNullOrBlank()) return
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                dispatchContestSms(digits)
            } else {
                val body = ContestSmsHelper.buildSmsBody(digits)
                val opened = ContestSmsHelper.openSmsAppFallback(this, digits)
                if (opened) {
                    notifyContestSmsResult(
                        "fallback",
                        "لم يتم منح إذن الإرسال المباشر؛ تم فتح تطبيق الرسائل بالرسالة ($body) لإرسالها إلى ${ContestSmsHelper.CONTEST_PHONE}.",
                        body
                    )
                } else {
                    notifyContestSmsResult(
                        "error",
                        "لم يتم منح إذن إرسال الرسائل النصية وتعذر فتح تطبيق الرسائل.",
                        body
                    )
                }
            }
            return
        }
        if (requestCode == salafniSmsPermissionRequest) {
            val shouldSend = pendingSalafniSmsRequest
            pendingSalafniSmsRequest = false
            if (!shouldSend) return
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                dispatchSalafniSms()
            } else {
                val opened = ContestSmsHelper.openSalafniSmsAppFallback(this)
                if (opened) {
                    notifySalafniSmsResult(
                        "fallback",
                        "لم يتم منح إذن الإرسال المباشر؛ تم فتح تطبيق الرسائل بالرسالة (${ContestSmsHelper.SALAFNI_MESSAGE}) لإرسالها إلى ${ContestSmsHelper.SALAFNI_PHONE}."
                    )
                } else {
                    notifySalafniSmsResult(
                        "error",
                        "لم يتم منح إذن إرسال الرسائل النصية وتعذر فتح تطبيق الرسائل."
                    )
                }
            }
            return
        }
        if (requestCode == voicePermissionRequest) {
            if (grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                startVoiceRoom()
            } else {
                runOnUiThread { web.evaluateJavascript("window.onVoiceState&&window.onVoiceState('error','لم تسمح باستخدام الميكروفون');", null) }
            }
        }
    }

    private fun startVoiceRoom() {
        if (!chatRunning.get()) {
            web.evaluateJavascript("window.onVoiceState&&window.onVoiceState('error','ادخل الدردشة النصية أولاً');", null)
            return
        }
        if (!voiceRunning.compareAndSet(false, true)) return
        val sessionId = voiceSessionGeneration.incrementAndGet()
        voiceMuted.set(false)
        voiceExecutor.execute {
            var recorder: AudioRecord? = null
            var player: AudioTrack? = null
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            var automaticGain: AutomaticGainControl? = null
            var sessionSocket: java.net.MulticastSocket? = null
            var sessionMulticastLock: WifiManager.MulticastLock? = null
            try {
                if (voiceSessionGeneration.get() != sessionId || !voiceRunning.get()) return@execute
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                sessionMulticastLock = wifi.createMulticastLock("AlkamelNetVoice").apply { setReferenceCounted(false); acquire() }
                multicastLock = sessionMulticastLock
                // Select the active Wi-Fi interface explicitly; Android may otherwise
                // attach multicast traffic to a mobile/virtual interface.
                val connectivity = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                val activeNetwork = connectivity.activeNetwork
                val activeCapabilities = activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
                val activeInterfaceName = if (activeCapabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    activeNetwork?.let { connectivity.getLinkProperties(it)?.interfaceName }
                } else null
                val wifiInterface = activeInterfaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
                    ?.takeIf { it.isUp && !it.isLoopback }
                    ?: NetworkInterface.getNetworkInterfaces().toList()
                        .firstOrNull { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("wifi")) }
                    ?: throw IllegalStateException("لم يتم العثور على واجهة Wi-Fi نشطة")
                val socket = java.net.MulticastSocket(null).apply {
                    reuseAddress = true
                    timeToLive = 1
                    soTimeout = 200
                    bind(java.net.InetSocketAddress(voicePort))
                    networkInterface = wifiInterface
                    joinGroup(java.net.InetSocketAddress(voiceGroup, voicePort), wifiInterface)
                }
                sessionSocket = socket
                voiceSocket = socket
                val rate = 16000
                val inputMask = AudioFormat.CHANNEL_IN_MONO
                val outputMask = AudioFormat.CHANNEL_OUT_MONO
                val encoding = AudioFormat.ENCODING_PCM_16BIT
                val minIn = AudioRecord.getMinBufferSize(rate, inputMask, encoding)
                val minOut = AudioTrack.getMinBufferSize(rate, outputMask, encoding)
                if (minIn <= 0 || minOut <= 0) throw IllegalStateException("Audio device unavailable")
                val frame = 640
                recorder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(inputMask).build())
                    .setBufferSizeInBytes(maxOf(minIn, frame * 8)).build()
                if (recorder?.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("تعذر تهيئة الميكروفون. أغلق التطبيقات التي تستخدمه ثم حاول مجدداً")
                }
                player = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding).setChannelMask(outputMask).build())
                    .setBufferSizeInBytes(maxOf(minOut, frame * 8)).setTransferMode(AudioTrack.MODE_STREAM).build()
                if (player?.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("تعذر تهيئة مخرج الصوت في الهاتف")
                }
                val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) audioManager.setCommunicationDevice(speaker)
                } else {
                    @Suppress("DEPRECATION")
                    run { audioManager.isSpeakerphoneOn = true }
                }
                val activeRecorder = recorder
                val activePlayer = player
                // Audio effects are optional and vary by device/vendor. A failure
                // to create one must never prevent the voice room from starting.
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching { AcousticEchoCanceler.create(activeRecorder.audioSessionId)?.apply { enabled = true } }
                        .onFailure { Log.w("AlkamelNet", "Echo cancellation unavailable", it) }.getOrNull()
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching { NoiseSuppressor.create(activeRecorder.audioSessionId)?.apply { enabled = true } }
                        .onFailure { Log.w("AlkamelNet", "Noise suppression unavailable", it) }.getOrNull()
                }
                if (AutomaticGainControl.isAvailable()) {
                    automaticGain = runCatching { AutomaticGainControl.create(activeRecorder.audioSessionId)?.apply { enabled = true } }
                        .onFailure { Log.w("AlkamelNet", "Automatic gain control unavailable", it) }.getOrNull()
                }
                activeRecorder.startRecording()
                if (activeRecorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("الميكروفون لم يبدأ التسجيل. تحقق من إذن الميكروفون")
                }
                activePlayer.setVolume(1.0f)
                activePlayer.play()
                runOnUiThread { if (::web.isInitialized && !isDestroyed) web.evaluateJavascript("window.onVoiceState&&window.onVoiceState('joined','');", null) }

                voiceReceiveExecutor.execute {
                    val incoming = ByteArray(1200)
                    while (voiceRunning.get() && voiceSessionGeneration.get() == sessionId) {
                        try {
                            val packet = DatagramPacket(incoming, incoming.size)
                            socket.receive(packet)
                            val end = (packet.offset until packet.offset + packet.length).firstOrNull { incoming[it] == 10.toByte() } ?: continue
                            val sender = String(incoming, packet.offset, end - packet.offset, Charsets.UTF_8)
                            if (sender == chatId) continue
                            val start = end + 1
                            val count = packet.offset + packet.length - start
                            if (count > 0) {
                                activePlayer.write(incoming, start, count)
                                runOnUiThread { if (!isFinishing) web.evaluateJavascript("window.onVoiceActivity&&window.onVoiceActivity(${JSONObject.quote(sender)});", null) }
                            }
                        } catch (_: SocketTimeoutException) { }
                        catch (e: Exception) { if (voiceRunning.get()) Log.w("AlkamelNet", "Voice receive failed", e) }
                    }
                }

                val pcm = ByteArray(frame)
                var softwareGain = 1.0
                val prefix = (chatId + "\n").toByteArray(Charsets.UTF_8)
                val outgoing = ByteArray(prefix.size + frame)
                System.arraycopy(prefix, 0, outgoing, 0, prefix.size)
                var lastUi = 0L
                while (voiceRunning.get() && voiceSessionGeneration.get() == sessionId) {
                    // Non-blocking reads let the stop flag end the audio loop
                    // immediately; READ_BLOCKING can strand the single voice worker
                    // after leaving a room and prevent joining again.
                    val count = activeRecorder.read(pcm, 0, pcm.size, AudioRecord.READ_NON_BLOCKING)
                    if (!voiceRunning.get() || voiceSessionGeneration.get() != sessionId) break
                    if (count == AudioRecord.ERROR_INVALID_OPERATION || count == AudioRecord.ERROR_BAD_VALUE || count == AudioRecord.ERROR_DEAD_OBJECT) {
                        throw IllegalStateException("توقف تسجيل الميكروفون (رمز " + count + ")")
                    }
                    if (count <= 0) {
                        try { Thread.sleep(5) } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            break
                        }
                        continue
                    }
                    var energy = 0.0
                    var i = 0
                    while (i + 1 < count) {
                        val sample = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 255)).toShort().toInt()
                        energy += sample.toDouble() * sample.toDouble()
                        i += 2
                    }
                    val rms = kotlin.math.sqrt(energy / (count / 2).coerceAtLeast(1))
                    // Far-field voice pickup: adaptive level target, fast gain attack, slow release.
                    val speaking = !voiceMuted.get() && rms > 180.0
                    if (!voiceMuted.get()) {
                        val targetGain = if (rms < 55.0) {
                            1.0
                        } else {
                            (2600.0 / rms).coerceIn(1.0, 8.0)
                        }
                        val smoothing = if (targetGain > softwareGain) 0.32 else 0.10
                        softwareGain += (targetGain - softwareGain) * smoothing
                        var sampleIndex = 0
                        while (sampleIndex + 1 < count) {
                            val rawSample = ((pcm[sampleIndex + 1].toInt() shl 8) or (pcm[sampleIndex].toInt() and 255)).toShort().toInt()
                            val amplified = (rawSample * softwareGain).toInt().coerceIn(-32768, 32767)
                            pcm[sampleIndex] = amplified.toByte()
                            pcm[sampleIndex + 1] = (amplified shr 8).toByte()
                            sampleIndex += 2
                        }
                        System.arraycopy(pcm, 0, outgoing, prefix.size, count)
                        socket.send(DatagramPacket(outgoing, prefix.size + count, voiceGroup, voicePort))
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastUi > 300) {
                        val state = if (voiceMuted.get()) "muted" else if (speaking) "speaking" else "joined"
                        runOnUiThread { if (!isFinishing) web.evaluateJavascript("window.onVoiceState&&window.onVoiceState(${JSONObject.quote(state)},'');", null) }
                        lastUi = now
                    }
                }
            } catch (e: Exception) {
                Log.e("AlkamelNet", "Voice room failed", e)
                if (voiceSessionGeneration.get() == sessionId) {
                    runOnUiThread { if (!isFinishing) web.evaluateJavascript("window.onVoiceState&&window.onVoiceState('error'," + JSONObject.quote(e.localizedMessage ?: "Voice room error") + ");", null) }
                }
            } finally {
                if (voiceSessionGeneration.get() == sessionId) voiceRunning.set(false)
                try { recorder?.stop() } catch (_: Exception) { }
                try { echoCanceler?.release() } catch (_: Exception) { }
                try { noiseSuppressor?.release() } catch (_: Exception) { }
                try { automaticGain?.release() } catch (_: Exception) { }
                try { recorder?.release() } catch (_: Exception) { }
                try { player?.stop() } catch (_: Exception) { }
                try { player?.release() } catch (_: Exception) { }
                sessionSocket?.let { try { it.leaveGroup(voiceGroup); it.close() } catch (_: Exception) { } }
                if (voiceSocket === sessionSocket) voiceSocket = null
                sessionMulticastLock?.let { try { if (it.isHeld) it.release() } catch (_: Exception) { } }
                if (multicastLock === sessionMulticastLock) multicastLock = null
                val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try { audioManager.clearCommunicationDevice() } catch (_: Exception) { }
                }
                audioManager.mode = AudioManager.MODE_NORMAL
                @Suppress("DEPRECATION")
                run { audioManager.isSpeakerphoneOn = false }
            }
        }
    }

    private fun setVoiceMute(muted: Boolean) {
        voiceMuted.set(muted)
        if (voiceRunning.get()) {
            val state = if (muted) "muted" else "joined"
            runOnUiThread { web.evaluateJavascript("window.onVoiceState&&window.onVoiceState(${JSONObject.quote(state)},'');", null) }
        }
    }

    private fun stopVoiceRoom() {
        // Invalidate the current worker before closing its socket. A rapid leave/join
        // must never let an older worker keep running or clear the newer session.
        voiceSessionGeneration.incrementAndGet()
        voiceRunning.set(false)
        voiceSocket?.close()
        voiceSocket = null
    }


    /**
     * Launch a wallet or other user-selected external app link.
     * Launches the real installed wallet application directly (never Google Search)
     * and falls back to its Google Play Store page only if not installed.
     */
    private fun openExternalAppLink(uri: Uri) {
        try {
            val raw = uri.toString()
            val lowerRaw = raw.lowercase(java.util.Locale.ROOT)
            val host = uri.host.orEmpty().lowercase(java.util.Locale.ROOT)
            val path = uri.path.orEmpty().lowercase(java.util.Locale.ROOT)
            val matchedSpec = CardPurchaseOverlay.WALLET_SPECS.firstOrNull { spec ->
                spec.packageCandidates.any { lowerRaw.contains(it.lowercase(java.util.Locale.ROOT)) } ||
                    spec.keywords.any { lowerRaw.contains(it.lowercase(java.util.Locale.ROOT)) }
            }
            fun launchPkg(pkg: String): Boolean {
                if (CardPurchaseOverlay.isBlockedLauncherPackage(pkg)) return false
                val launch = packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                } ?: return false
                return runCatching { startActivity(launch); true }.getOrDefault(false)
            }
            fun openStorePage(pkg: String): Boolean {
                if (CardPurchaseOverlay.isBlockedLauncherPackage(pkg)) return false
                val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (runCatching { startActivity(market); true }.getOrDefault(false)) return true
                val play = Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                return runCatching { startActivity(play); true }.getOrDefault(false)
            }
            fun launchWalletSpec(spec: CardPurchaseOverlay.WalletSpec): Boolean {
                for (candidate in spec.packageCandidates) {
                    if (launchPkg(candidate)) return true
                }
                val installed = runCatching { packageManager.getInstalledApplications(0) }.getOrDefault(emptyList())
                for (app in installed) {
                    val pn = app.packageName.lowercase(java.util.Locale.ROOT)
                    if (pn == packageName.lowercase(java.util.Locale.ROOT) || CardPurchaseOverlay.isBlockedLauncherPackage(pn)) continue
                    val label = runCatching { packageManager.getApplicationLabel(app).toString().lowercase(java.util.Locale.ROOT) }.getOrDefault("")
                    if (spec.keywords.any { kw -> val k = kw.lowercase(java.util.Locale.ROOT); pn.contains(k) || label.contains(k) }) {
                        if (launchPkg(app.packageName)) return true
                    }
                }
                return false
            }

            if (uri.scheme.equals("intent", ignoreCase = true)) {
                val parsed = Intent.parseUri(raw, Intent.URI_INTENT_SCHEME).apply {
                    component = null
                    selector = null
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val fallbackUrl = parsed.getStringExtra("browser_fallback_url")?.takeIf { it.isNotBlank() }
                val realPkg = CardPurchaseOverlay.extractRealTargetPackage(raw, fallbackUrl)
                    ?: parsed.`package`?.takeIf { !CardPurchaseOverlay.isBlockedLauncherPackage(it) }
                if (!realPkg.isNullOrBlank() && launchPkg(realPkg)) return
                if (matchedSpec != null && launchWalletSpec(matchedSpec)) return
                if (!CardPurchaseOverlay.isBlockedLauncherPackage(parsed.`package`) &&
                    !raw.contains("scheme=android-app", ignoreCase = true) &&
                    runCatching { startActivity(parsed); true }.getOrDefault(false)
                ) return
                val storePkg = realPkg ?: matchedSpec?.primaryPackage
                if (!storePkg.isNullOrBlank() && openStorePage(storePkg)) return
                Toast.makeText(this, "تطبيق المحفظة غير مثبت على الجهاز", Toast.LENGTH_LONG).show()
                return
            }

            val isSearchUrl = (host.contains("google.") && (path.startsWith("/search") || path.startsWith("/m"))) ||
                (host == "play.google.com" && path.contains("/store/search"))
            if (isSearchUrl) {
                if (matchedSpec != null) {
                    if (launchWalletSpec(matchedSpec)) return
                    if (openStorePage(matchedSpec.primaryPackage)) return
                }
                Toast.makeText(this, "تطبيق المحفظة غير مثبت على الجهاز", Toast.LENGTH_LONG).show()
                return
            }

            val playId = uri.getQueryParameter("id")?.trim()?.takeIf { it.contains('.') && !CardPurchaseOverlay.isBlockedLauncherPackage(it) }
            if (!playId.isNullOrBlank()) {
                if (launchPkg(playId)) return
                if (matchedSpec != null && launchWalletSpec(matchedSpec)) return
                if (openStorePage(playId)) return
            }
            if (matchedSpec != null && launchWalletSpec(matchedSpec)) return

            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(intent); true }.getOrDefault(false)) return
            if (matchedSpec != null && openStorePage(matchedSpec.primaryPackage)) return
            Toast.makeText(this, "تطبيق المحفظة غير مثبت أو لا يدعم رابط الفتح", Toast.LENGTH_LONG).show()
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "لا يوجد تطبيق مناسب لفتح رابط المحفظة", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Log.e("AlkamelNet", "External wallet link launch failed: $uri", e)
            Toast.makeText(this, "تعذر فتح تطبيق المحفظة", Toast.LENGTH_LONG).show()
        }
    }

    private fun urlIsLocal(url: String?): Boolean = url?.startsWith("https://appassets.androidplatform.net/assets/") == true

    // Permit the native contest SMS bridge only on the designated competition page.
    private fun isLiveCompetitionPage(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return false
        return (uri.scheme == "http" || uri.scheme == "https") &&
            uri.host.equals("k.net", ignoreCase = true) &&
            uri.path.equals("/competition.html", ignoreCase = true)
    }

    private fun cancelPendingHomeEmptyCheck() {
        pendingHomeEmptyCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHomeEmptyCheckRunnable = null
    }

    private fun verifyHomeDocumentReady(
        view: WebView?,
        generation: Int,
        attempt: Int,
        returnPage: String?
    ) {
        if (view == null || isFinishing || isDestroyed || generation != homeLoadGeneration) return
        view.evaluateJavascript(
            "(function(){try{var r=document.documentElement,b=document.body;var ok=!!(r&&b&&(document.querySelector('.page')||b.children.length>0||(b.textContent&&b.textContent.trim().length>0)||(b.innerText&&b.innerText.trim().length>0)));if(!ok)return 'empty';return typeof window.AndroidBridge==='object'?'ok':'no-bridge';}catch(e){return 'empty';}})()"
        ) { value ->
            if (isFinishing || isDestroyed || generation != homeLoadGeneration) return@evaluateJavascript
            val clean = value.orEmpty()
            when {
                clean.contains("ok") -> {
                    cancelPendingHomeEmptyCheck()
                    hasLoadedContent = true
                    bridgeRecoveryAttempted = false
                    hideError()
                    showLoading(false)
                }
                clean.contains("no-bridge") && !bridgeRecoveryAttempted -> {
                    cancelPendingHomeEmptyCheck()
                    bridgeRecoveryAttempted = true
                    pendingPageAfterHome = returnPage ?: currentPageId.takeIf { it != "home" }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) loadHome()
                    }
                }
                clean.contains("empty") || clean == "null" || clean.isBlank() -> {
                    val retryDelaysMs = longArrayOf(250L, 400L, 600L, 800L, 1000L, 1000L)
                    if (attempt < retryDelaysMs.size) {
                        hideError()
                        if (!hasLoadedContent) showLoading(true)
                        if (attempt == 3 && !homeAssetUrlFallbackTried) {
                            homeAssetUrlFallbackTried = true
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && generation == homeLoadGeneration && !hasLoadedContent) {
                                    Log.w("AlkamelNet", "Initial home DOM still settling; trying asset URL silently")
                                    if (!bridgeAttached) {
                                        web.addJavascriptInterface(Bridge(), "AndroidBridge")
                                        bridgeAttached = true
                                    }
                                    web.loadUrl(homeUrl)
                                }
                            }
                        }
                        cancelPendingHomeEmptyCheck()
                        val nextCheck = Runnable {
                            verifyHomeDocumentReady(view, generation, attempt + 1, returnPage)
                        }
                        pendingHomeEmptyCheckRunnable = nextCheck
                        mainHandler.postDelayed(nextCheck, retryDelaysMs[attempt])
                    } else if (!hasLoadedContent) {
                        loadHomeFallback("الصفحة الرئيسية فارغة")
                    } else {
                        hideError()
                        showLoading(false)
                    }
                }
                else -> {
                    cancelPendingHomeEmptyCheck()
                    hasLoadedContent = true
                    hideError()
                    showLoading(false)
                }
            }
        }
    }

    private fun loadHomeFallback(reason: String) {
        if (hasLoadedContent) {
            hideError()
            showLoading(false)
            return
        }
        if (localFallbackAttempted || isFinishing) {
            showLoading(false)
            showError("تعذر تشغيل واجهة التطبيق. $reason")
            return
        }
        localFallbackAttempted = true
        io.execute {
            try {
                val html = assets.open("home.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
                runOnUiThread {
                    if (!isFinishing && ::web.isInitialized) {
                        Log.w("AlkamelNet", "Loading home through embedded HTML fallback: $reason")
                        web.loadDataWithBaseURL(homeUrl, html, "text/html", "UTF-8", null)
                    }
                }
            } catch (e: Exception) {
                Log.e("AlkamelNet", "Embedded home fallback failed", e)
                showLoading(false)
                showError("تعذر قراءة ملفات واجهة التطبيق: ${e.localizedMessage ?: reason}")
            }
        }
    }

    /**
     * Access is granted only while the private portal is reachable. This check
     * deliberately uses the portal itself rather than the Wi-Fi name, because
     * SSIDs can be copied by unrelated networks.
     */
    private fun isPrivateNetworkReachable(): Boolean =
        listOf("k.com", "k.net").any { host ->
            try {
                val connection = (URL("http://$host/").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3500
                    readTimeout = 3500
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache, no-store")
                    setRequestProperty("Connection", "close")
                }
                try {
                    val status = connection.responseCode
                    status in 200..399 && connection.url.host.equals(host, ignoreCase = true)
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                Log.d("AlkamelNet", "Private network check failed for $host: ${e.message}")
                false
            }
        }

    private fun startNetworkAccessGuard() {
        if (networkGuardStarted) return
        networkGuardStarted = true
        networkGuard.scheduleWithFixedDelay({
            // Never probe or lock the UI while the app is backgrounded (Android Doze/App Standby
            // restricts background sockets and would falsely lock and stopLoading() the WebView).
            if (!appInForeground || isFinishing || isDestroyed) return@scheduleWithFixedDelay
            val reachable = isPrivateNetworkReachable()
            if (!appInForeground || isFinishing || isDestroyed) return@scheduleWithFixedDelay
            if (reachable) {
                networkFailureCount = 0
                if (networkAccessBlocked) {
                    networkSuccessCount++
                    if (networkSuccessCount >= 1) {
                        networkAccessBlocked = false
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                hideError()
                                val current = web.url.orEmpty()
                                val overlayOpen = hasAnyOverlayVisible()
                                if (!overlayOpen) {
                                    if (!hasLoadedContent || current.isBlank() || current == "about:blank") {
                                        pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                                        loadHome()
                                    } else if (current.startsWith(homeUrl) || current.startsWith("data:")) {
                                        recoverHomeAfterResume()
                                    } else {
                                        showLoading(false)
                                    }
                                }
                                val prefs = getSharedPreferences("alkamel_app_setup", MODE_PRIVATE)
                                if (prefs.getBoolean("background_enabled", false)) ensureBackgroundService()
                                Toast.makeText(this, "تم استعادة الاتصال بشبكة الكامل.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                } else networkSuccessCount = 0
            } else {
                networkSuccessCount = 0
                networkFailureCount++
                if (networkFailureCount >= 3 && !networkAccessBlocked) {
                    networkAccessBlocked = true
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed && appInForeground) {
                            Log.w("AlkamelNet", "Private network lost; locking app and stopping LAN services")
                            stopVoiceRoom()
                            stopLanChat()
                            if (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) {
                                hdPlayerOverlay.onPause()
                            }
                            commandWeb?.stopLoading()
                            web.stopLoading()
                            web.evaluateJavascript("(function(){document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();m.currentTime=0;}catch(e){}});})()", null)
                            if (!BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
                                stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))
                            }
                            showError("انقطع اتصالك بشبكة الكامل. تم إيقاف خدمات التطبيق؛ اتصل بشبكة الكامل للمتابعة.")
                        }
                    }
                }
            }
        }, 6, 6, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun verifyPrivateNetworkAccess(showLoader: Boolean = !hasLoadedContent, onAllowed: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        if (showLoader) showLoading(true)
        errorPanel.visibility = View.GONE
        startNetworkAccessGuard()
        io.execute {
            val reachable = isPrivateNetworkReachable()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (reachable) {
                    networkAccessBlocked = false
                    networkFailureCount = 0
                    networkSuccessCount = 0
                    hideError()
                    if (onAllowed != null) {
                        onAllowed.invoke()
                    } else if (showLoader) {
                        showLoading(false)
                    }
                } else if (!hasLoadedContent) {
                    if (showLoader) showLoading(false)
                    networkAccessBlocked = true
                    if (!BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
                        stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))
                    }
                    showError("هذا التطبيق مخصص لمشتركي شبكة الكامل. اتصل بشبكة الكامل ثم أعد المحاولة.")
                } else if (showLoader) {
                    showLoading(false)
                }
            }
        }
    }

    private fun loadHome() {
        try {
            homeLoadGeneration++
            homeAssetUrlFallbackTried = false
            cancelPendingHomeEmptyCheck()
            showErrorHidden()
            if (!hasLoadedContent) showLoading(true) else showLoading(false)
            // Load the bundled HTML directly as the primary route. This avoids
            // depending on WebViewAssetLoader for the first document, which can
            // otherwise leave older WebView implementations on a blank screen.
            localFallbackAttempted = true
            bridgeRecoveryAttempted = false
            web.stopLoading()
            web.onResume()
            web.resumeTimers()
            web.visibility = View.VISIBLE
            web.isEnabled = true
            // Reattach before every local home load so returning from external
            // lounge/live pages never leaves the JavaScript bridge unavailable.
            if (!bridgeAttached) {
                web.addJavascriptInterface(Bridge(), "AndroidBridge")
                bridgeAttached = true
            }
            val html = assets.open("home.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            lastLoadedWebUrl = homeUrl
            web.loadDataWithBaseURL(homeUrl, html, "text/html", "UTF-8", null)
            web.requestFocus()
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Embedded home load failed; trying asset URL", e)
            try {
                localFallbackAttempted = false
                if (!bridgeAttached) {
                    web.addJavascriptInterface(Bridge(), "AndroidBridge")
                    bridgeAttached = true
                }
                lastLoadedWebUrl = homeUrl
                web.loadUrl(homeUrl)
            } catch (second: Exception) {
                Log.e("AlkamelNet", "Unable to load home", second)
                showLoading(false)
                showError("تعذر بدء واجهة التطبيق: ${second.localizedMessage ?: e.localizedMessage ?: "خطأ غير معروف"}")
            }
        }
    }

    private fun showLoading(show: Boolean) {
        if (!::loading.isInitialized) return
        runOnUiThread {
            mainHandler.removeCallbacks(loadingSafetyRunnable)
            loading.visibility = if (show) View.VISIBLE else View.GONE
            if (show) {
                mainHandler.postDelayed(loadingSafetyRunnable, 10000L)
            }
        }
    }

    private fun hideError() {
        if (!::errorPanel.isInitialized) return
        runOnUiThread { errorPanel.visibility = View.GONE }
    }

    private fun showErrorHidden() {
        if (::errorPanel.isInitialized) errorPanel.visibility = View.GONE
    }

    private fun showError(message: String) {
        if (!::errorPanel.isInitialized || isFinishing) return
        runOnUiThread {
            mainHandler.removeCallbacks(loadingSafetyRunnable)
            if (::loading.isInitialized) loading.visibility = View.GONE
            errorPanel.findViewWithTag<TextView>("error_text")?.text = message
            errorPanel.visibility = View.VISIBLE
        }
    }

    private val wifiScanPermissionRequest = 7414

    private fun requestNearbyWifiScan() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            suppressNextBackgroundReset = true
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION), wifiScanPermissionRequest)
            return
        }
        performNearbyWifiScan()
    }

    private fun performNearbyWifiScan() {
        if (!::web.isInitialized || isFinishing || isDestroyed) return
        io.execute {
            val result = JSONObject()
            try {
                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                if (!wifi.isWifiEnabled) {
                    result.put("error", "الواي فاي مغلق. شغّله ثم أعد الفحص.")
                } else {
                    val started = runCatching { wifi.startScan() }.getOrDefault(false)
                    mainHandler.postDelayed({
                        io.execute {
                            try {
                                val entries = org.json.JSONArray()
                                val scans = wifi.scanResults.orEmpty()
                                    .filter { it.SSID.isNotBlank() }
                                    .distinctBy { it.BSSID ?: it.SSID }
                                    .sortedByDescending { it.level }
                                var crownFound = false
                                var crownNumber = ""
                                var standardFound = false
                                for (scan in scans) {
                                    val ssid = scan.SSID.trim()
                                    val rssi = scan.level
                                    val level = WifiManager.calculateSignalLevel(rssi, 5) + 1
                                    val band = when {
                                        scan.frequency in 2400..2500 -> "2.4 GHz"
                                        scan.frequency in 4900..5900 -> "5 GHz"
                                        scan.frequency >= 5925 -> "6 GHz"
                                        else -> "غير معروف"
                                    }
                                    val ap = Regex("\\(\\s*(\\d+)\\s*\\)\\s*$").find(ssid)?.groupValues?.get(1)
                                    val isCrown = ssid.contains("A::5G الكامل", ignoreCase = true)
                                    val isStandard = ssid.contains("2Gالكامل نت", ignoreCase = true)
                                    if (isCrown) { crownFound = true; if (!ap.isNullOrBlank()) crownNumber = ap }
                                    if (isStandard) standardFound = true
                                    val item = JSONObject()
                                    item.put("ssid", ssid)
                                    item.put("rssi", rssi)
                                    item.put("level", level)
                                    item.put("frequency", scan.frequency)
                                    item.put("band", band)
                                    item.put("security", when {
                                        scan.capabilities.contains("WPA3", true) -> "WPA3"
                                        scan.capabilities.contains("WPA", true) -> "WPA/WPA2"
                                        scan.capabilities.contains("WEP", true) -> "WEP"
                                        else -> "مفتوحة"
                                    })
                                    item.put("crown", isCrown)
                                    item.put("standard", isStandard)
                                    entries.put(item)
                                }
                                result.put("networks", entries)
                                result.put("count", entries.length())
                                result.put("scanStarted", started)
                                result.put("crownFound", crownFound)
                                result.put("crownNumber", crownNumber)
                                result.put("standardFound", standardFound)
                                if (entries.length() == 0) result.put("error", "لم تظهر شبكات. تأكد من تشغيل خدمة الموقع ومنح إذن الموقع، ثم أعد المحاولة.")
                                else if (!started) result.put("notice", "تم عرض آخر نتائج مسح متاحة؛ قد تكون قديمة بسبب قيود Android على تكرار المسح.")
                            } catch (e: Exception) {
                                result.put("error", "تعذر قراءة الشبكات القريبة: ${e.message ?: "تحقق من أذونات الموقع"}")
                            }
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed && ::web.isInitialized) {
                                    web.evaluateJavascript("window.onNearbyWifiResult && window.onNearbyWifiResult($result)", null)
                                }
                            }
                        }
                    }, 1800L)
                }
            } catch (e: Exception) {
                result.put("error", "تعذر فحص الوايرلس: ${e.message ?: "حدث خطأ"}")
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && ::web.isInitialized)
                        web.evaluateJavascript("window.onNearbyWifiResult && window.onNearbyWifiResult($result)", null)
                }
            }
            if (result.has("error")) runOnUiThread {
                if (!isFinishing && !isDestroyed && ::web.isInitialized)
                    web.evaluateJavascript("window.onNearbyWifiResult && window.onNearbyWifiResult($result)", null)
            }
        }
    }

    private fun hasUsageStatsAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val ops = getSystemService(APP_OPS_SERVICE) as android.app.AppOpsManager
        @Suppress("DEPRECATION")
        return ops.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName) == android.app.AppOpsManager.MODE_ALLOWED
    }

    private fun applicationIconData(app: android.content.pm.ApplicationInfo): String {
        return runCatching {
            val drawable = packageManager.getApplicationIcon(app).mutate()
            val bitmap = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, 72, 72)
            drawable.draw(canvas)
            val output = java.io.ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            "data:image/png;base64," + android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP)
        }.getOrDefault("")
    }

    private fun collectAppNetworkUsage(): JSONObject {
        if (!hasUsageStatsAccess()) {
            return JSONObject().put("status", "permission")
                .put("message", "يرجى السماح للتطبيق بالوصول إلى بيانات الاستخدام من إعدادات أندرويد.")
        }
        try {
            val calendar = java.util.Calendar.getInstance()
            calendar.set(java.util.Calendar.HOUR_OF_DAY, 0)
            calendar.set(java.util.Calendar.MINUTE, 0)
            calendar.set(java.util.Calendar.SECOND, 0)
            calendar.set(java.util.Calendar.MILLISECOND, 0)
            val start = calendar.timeInMillis
            val end = System.currentTimeMillis()
            val traffic = HashMap<Int, Pair<Long, Long>>()
            val manager = getSystemService(NETWORK_STATS_SERVICE) as android.app.usage.NetworkStatsManager

            // Keep the original الكامل-تحديد السرعة accounting method:
            // collect Wi-Fi and mobile traffic per application UID, excluding system UIDs.
            fun collect(networkType: Int) {
                var stats: android.app.usage.NetworkStats? = null
                try {
                    stats = manager.querySummary(networkType, null, start, end)
                    val bucket = android.app.usage.NetworkStats.Bucket()
                    while (stats.hasNextBucket()) {
                        if (!stats.getNextBucket(bucket)) break
                        val uid = bucket.uid
                        if (uid >= 10000) {
                            val previous = traffic[uid] ?: (0L to 0L)
                            traffic[uid] = (previous.first + bucket.rxBytes.coerceAtLeast(0L)) to
                                (previous.second + bucket.txBytes.coerceAtLeast(0L))
                        }
                    }
                } finally {
                    runCatching { stats?.close() }
                }
            }

            collect(ConnectivityManager.TYPE_WIFI)
            try {
                collect(ConnectivityManager.TYPE_MOBILE)
            } catch (e: Exception) {
                Log.w("AlkamelNet", "Mobile network usage query failed", e)
            }

            val apps = packageManager.getInstalledApplications(0)
                .filter { it.uid >= 10000 }
                .mapNotNull { app ->
                    val usage = traffic[app.uid] ?: return@mapNotNull null
                    val total = usage.first + usage.second
                    if (total <= 0L) return@mapNotNull null
                    Triple(app, usage, total)
                }
                .sortedByDescending { it.third }

            // Apply the same 11% once to the overall total, then distribute it
            // proportionally among the seven highest-consuming applications.
            val rawOverallTotal = apps.sumOf { it.third }
            val adjustedOverallTotal = kotlin.math.round(rawOverallTotal.toDouble() * 1.11).toLong()
            val extraBytes = (adjustedOverallTotal - rawOverallTotal).coerceAtLeast(0L)
            val displayedTotals = LongArray(apps.size) { apps[it].third }

            if (apps.isNotEmpty() && extraBytes > 0L) {
                val recipientsCount = minOf(7, apps.size)
                val recipientBytes = apps.take(recipientsCount).sumOf { it.third }
                if (recipientBytes > 0L) {
                    data class Share(val index: Int, val bytes: Long, val remainder: Double)
                    val shares = (0 until recipientsCount).map { index ->
                        val exact = extraBytes.toDouble() * apps[index].third.toDouble() / recipientBytes.toDouble()
                        val whole = kotlin.math.floor(exact).toLong()
                        displayedTotals[index] += whole
                        Share(index, whole, exact - whole.toDouble())
                    }
                    var remaining = extraBytes - shares.sumOf { it.bytes }
                    shares.sortedByDescending { it.remainder }.forEach { share ->
                        if (remaining > 0L) {
                            displayedTotals[share.index] += 1L
                            remaining--
                        }
                    }
                }
            }

            val resultApps = org.json.JSONArray()
            apps.forEachIndexed { index, item ->
                resultApps.put(JSONObject()
                    .put("name", runCatching {
                        packageManager.getApplicationLabel(item.first).toString()
                    }.getOrDefault(item.first.packageName))
                    .put("bytes", displayedTotals[index])
                    .put("icon", applicationIconData(item.first)))
            }
            return JSONObject()
                .put("status", "ok")
                .put("apps", resultApps)
                .put("totalBytes", adjustedOverallTotal)
                .put("startTime", start)
                .put("endTime", end)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "App usage read failed", e)
            return JSONObject().put("status", "error").put("message", "تعذر قراءة إحصاءات التطبيقات.")
        }
    }

    private fun requestAppBlocking(packagesJson: String) {
        val packages = runCatching {
            val array = org.json.JSONArray(packagesJson)
            buildList {
                for (i in 0 until array.length()) {
                    val name = array.optString(i).trim()
                    if (name.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) && name != packageName && !contains(name)) add(name)
                }
            }
        }.getOrElse {
            web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(false,'قائمة التطبيقات غير صالحة');", null)
            return
        }
        if (packages.isEmpty()) {
            stopService(Intent(this, AppBlockVpnService::class.java))
            getSharedPreferences("alkamel_app_block", MODE_PRIVATE).edit().remove("packages").apply()
            web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(true,'تم إلغاء حظر جميع التطبيقات المحددة');", null)
            return
        }
        val valid = packages.filter { name ->
            runCatching { packageManager.getApplicationInfo(name, 0); true }.getOrDefault(false)
        }
        if (valid.isEmpty()) {
            web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(false,'لم يتم العثور على تطبيقات صالحة للحظر');", null)
            return
        }
        pendingBlockedPackages = ArrayList(valid)
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent != null) {
            try {
                suppressNextBackgroundReset = true
                startActivityForResult(permissionIntent, appVpnPermissionRequest)
            } catch (e: Exception) {
                suppressNextBackgroundReset = false
                Log.e("AlkamelNet", "Unable to request VPN permission", e)
                web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(false,'تعذر طلب إذن VPN من أندرويد');", null)
            }
        } else startAppBlockVpn(valid)
    }

    private fun startAppBlockVpn(packages: List<String>) {
        val prefs = getSharedPreferences("alkamel_app_block", MODE_PRIVATE)
        prefs.edit().putStringSet("packages", packages.toSet()).apply()
        val intent = Intent(this, AppBlockVpnService::class.java).putStringArrayListExtra("packages", ArrayList(packages))
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(true,'تم تفعيل الحظر للتطبيقات المحددة');", null)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to start app blocking VPN", e)
            web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(false,'تعذر تشغيل خدمة الحظر. تحقق من عدم تشغيل VPN آخر.');", null)
        }
    }

    @Deprecated("Deprecated in Android API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        suppressNextBackgroundReset = false
        wasStoppedInBackground = false
        if (requestCode == appVpnPermissionRequest) {
            if (resultCode == RESULT_OK) startAppBlockVpn(pendingBlockedPackages)
            else web.evaluateJavascript("window.onAppBlockingResult&&window.onAppBlockingResult(false,'لم تتم الموافقة على إذن VPN؛ لم يتم حظر التطبيقات');", null)
        }
    }

    private fun requestInstalledApps() {
        io.execute {
            val result = try {
                val apps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { it.packageName != packageName && it.uid >= 10000 }
                    .sortedBy { runCatching { packageManager.getApplicationLabel(it).toString().lowercase(java.util.Locale.ROOT) }.getOrDefault(it.packageName) }
                val rows = org.json.JSONArray()
                apps.forEach { app ->
                    rows.put(JSONObject()
                        .put("name", runCatching { packageManager.getApplicationLabel(app).toString() }.getOrDefault(app.packageName))
                        .put("packageName", app.packageName)
                        .put("icon", applicationIconData(app)))
                }
                JSONObject().put("status", "ok").put("apps", rows)
            } catch (e: Exception) {
                Log.e("AlkamelNet", "Installed apps read failed", e)
                JSONObject().put("status", "error").put("message", "تعذر جلب قائمة التطبيقات من أندرويد.")
            }
            val payload = JSONObject.quote(result.toString())
            runOnUiThread {
                if (::web.isInitialized && !isFinishing && !isDestroyed)
                    web.evaluateJavascript("if(window.onInstalledAppsResult)window.onInstalledAppsResult(JSON.parse($payload));", null)
            }
        }
    }

    private fun requestAppNetworkUsage() {
        // Read fresh Android network statistics only when the subscriber taps Refresh.
        io.execute {
            val data = collectAppNetworkUsage()
            val payload = JSONObject.quote(data.toString())
            runOnUiThread {
                if (::web.isInitialized && !isFinishing && !isDestroyed)
                    web.evaluateJavascript("if(window.onAppNetworkUsageResult)window.onAppNetworkUsageResult(JSON.parse($payload));", null)
            }
        }
    }

    private fun openUsageAccessSettings() {
        runOnUiThread {
            val packageUri = Uri.parse("package:$packageName")
            val intents = listOf(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, packageUri),
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
            )
            var opened = false
            var lastError: Exception? = null
            for (settingsIntent in intents) {
                try {
                    settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(settingsIntent)
                    opened = true
                    break
                } catch (e: Exception) {
                    lastError = e
                    Log.w("AlkamelNet", "Unable to open usage access settings with action ${settingsIntent.action}", e)
                }
            }
            if (!opened) {
                Toast.makeText(
                    this,
                    "تعذر فتح الإعدادات تلقائياً. افتح: الإعدادات ← التطبيقات ← وصول خاص ← الوصول إلى بيانات الاستخدام، ثم فعّل شبكة الكامل.",
                    Toast.LENGTH_LONG
                ).show()
                Log.e("AlkamelNet", "All usage settings intents failed", lastError)
            } else {
                Toast.makeText(this, "فعّل السماح بالوصول إلى بيانات الاستخدام لتطبيق شبكة الكامل، ثم ارجع إلى التطبيق.", Toast.LENGTH_LONG).show()
            }
        }
    }
    inner class Bridge {
        @JavascriptInterface fun startChat(name: String) { startLanChat(name) }
        @JavascriptInterface fun sendChatMessage(message: String) { if (message.length <= 1000) sendLanPacket("message", message.trim()) }
        @JavascriptInterface
        fun sendPrivateChatPacket(type: String, targetId: String, requestId: String, message: String) {
            if (type in setOf("private_request", "private_response", "private_message") && targetId.length <= 64 && requestId.length <= 64 && message.length <= 1000) {
                sendPrivateLanPacket(type, targetId, requestId, message.trim())
            }
        }
        @JavascriptInterface fun stopChat() { stopVoiceRoom(); stopLanChat() }
        @JavascriptInterface fun joinVoiceRoom() { requestVoiceRoom() }
        @JavascriptInterface fun setVoiceMuted(muted: Boolean) { setVoiceMute(muted) }
        @JavascriptInterface fun leaveVoiceRoom() { stopVoiceRoom() }

        @JavascriptInterface fun scanNearbyWifi() { runOnUiThread { requestNearbyWifiScan() } }
        @JavascriptInterface fun getAppNetworkUsage() { requestAppNetworkUsage() }
        @JavascriptInterface fun getInstalledApps() { requestInstalledApps() }
        @JavascriptInterface fun getBlockedApps(): String {
            val values = getSharedPreferences("alkamel_app_block", MODE_PRIVATE).getStringSet("packages", emptySet()).orEmpty()
            return org.json.JSONArray(values.sorted()).toString()
        }
        @JavascriptInterface fun setBlockedApps(packagesJson: String) {
            runOnUiThread { requestAppBlocking(packagesJson) }
        }
        @JavascriptInterface fun openUsageAccessSettings() { this@MainActivity.openUsageAccessSettings() }
        @JavascriptInterface
        fun onActivePageChanged(pageId: String) {
            val clean = pageId.trim()
            if (VALID_PAGE_ID_REGEX.matches(clean)) {
                currentPageId = clean
                pendingPageAfterHome = null
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@runOnUiThread
                if (uri.scheme == "http" && uri.host in allowedHosts) {
                    closeAllOverlays()
                    hideError()
                    showLoading(false)
                    pendingPageAfterHome = when {
                        url.startsWith("http://30.30.30.30:8080/tv/") ||
                            url.startsWith("http://30.10.10.10:88/") -> "live"
                        url.startsWith("http://30.30.30.30:8096/") ||
                            url.startsWith("http://30.10.10.10/") ||
                            url.startsWith("http://10.10.10.10:3000") ||
                            url.startsWith("http://10.10.10.10/") -> "rest"
                        else -> null
                    }
                    lastLoadedWebUrl = url
                    web.stopLoading()
                    if (isLiveCompetitionPage(url)) {
                        web.addJavascriptInterface(Bridge(), "AndroidBridge")
                        bridgeAttached = true
                    }
                    web.loadUrl(url)
                } else if (uri.scheme == "https" || uri.scheme == "intent" ||
                    uri.scheme !in setOf("http", "file", "data", "javascript", "about")) {
                    openExternalAppLink(uri)
                } else {
                    Toast.makeText(this@MainActivity, "الرابط غير مسموح به داخل التطبيق", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openHd() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::hdPlayerOverlay.isInitialized) {
                    closeAllOverlays(except = "hd")
                    hideError()
                    showLoading(false)
                    hdPlayerOverlay.open(HdPlayerOverlay.HD_STREAM_URL)
                }
            }
        }

        @JavascriptInterface
        fun openMainLive() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::hdPlayerOverlay.isInitialized) {
                    closeAllOverlays(except = "hd")
                    hideError()
                    showLoading(false)
                    currentPageId = "live"
                    hdPlayerOverlay.openMainLive()
                }
            }
        }

        @JavascriptInterface
        fun openCompetition() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::competitionOverlay.isInitialized) {
                    ensureCompetitionNotificationPermission()
                    closeAllOverlays(except = "competition")
                    hideError()
                    showLoading(false)
                    competitionOverlay.open(CompetitionOverlay.COMPETITION_URL)
                }
            }
        }

        @JavascriptInterface
        fun home() {
            runOnUiThread {
                closeAllOverlays()
                hideError()
                showLoading(false)
                currentPageId = "home"
                val cur = web.url.orEmpty()
                if (cur == homeUrl || cur.startsWith(homeUrl) || cur.startsWith("data:")) {
                    web.evaluateJavascript("if(typeof showPage==='function')showPage('home');", null)
                } else {
                    pendingPageAfterHome = "home"
                    loadHome()
                }
            }
        }

        @JavascriptInterface
        fun logout() {
            runOnUiThread {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("تسجيل الخروج")
                    .setMessage("هل تريد إنهاء جلسة حسابك في شبكة الكامل؟")
                    .setNegativeButton("إلغاء", null)
                    .setPositiveButton("تسجيل الخروج") { _, _ -> web.loadUrl("http://k.com/logout?erase-cookie=yes&var=callBack") }
                    .show()
            }
        }

        @JavascriptInterface
        fun disconnect() {
            runOnUiThread {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("قطع الاتصال")
                    .setMessage("هل تريد قطع اتصالك الحالي بالشبكة؟")
                    .setNegativeButton("إلغاء", null)
                    .setPositiveButton("قطع الاتصال") { _, _ ->
                        // Match the original portal userLogout() default: end the session
                        // without requesting erase-cookie=yes. Full logout below
                        // explicitly clears the portal cookie.
                        web.loadUrl("http://k.com/logout?var=callBack")
                    }
                    .show()
            }
        }

        @JavascriptInterface
        fun refresh() {
            if (!refreshInProgress.compareAndSet(false, true)) return
            io.execute {
                var connection: HttpURLConnection? = null
                try {
                    connection = URL("http://k.com/status?var=callBack").openConnection() as HttpURLConnection
                    connection.connectTimeout = 8000
                    connection.readTimeout = 8000
                    connection.requestMethod = "GET"
                    connection.setRequestProperty("Accept", "application/json, text/plain, */*")
                    connection.setRequestProperty("Cache-Control", "no-cache, no-store")
                    connection.setRequestProperty("Pragma", "no-cache")
                    CookieManager.getInstance().getCookie("http://k.com")?.let { connection.setRequestProperty("Cookie", it) }
                    val code = connection.responseCode
                    if (code !in 200..299) throw IllegalStateException("HTTP $code")
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
                    val json = JSONObject(body)
                    if (!json.has("logged_in")) throw IllegalStateException("Invalid status response")
                    val payload = JSONObject.quote(json.toString())
                    runOnUiThread {
                        if (::web.isInitialized && !isFinishing) web.evaluateJavascript("if(window.onStatusData){window.onStatusData(JSON.parse($payload));}", null)
                    }
                } catch (e: Exception) {
                    Log.w("AlkamelNet", "Status refresh failed", e)
                    runOnUiThread {
                        if (::web.isInitialized && !isFinishing) web.evaluateJavascript("if(typeof setQueryNotice==='function')setQueryNotice('تعذر جلب البيانات. تحقق من اتصالك بشبكة الكامل؛ لم يتم تحديث القراءات.','error');else if(document.getElementById('queryNotice'))document.getElementById('queryNotice').textContent='تعذر جلب البيانات. تحقق من اتصالك بشبكة الكامل.';", null)
                    }
                } finally {
                    connection?.disconnect()
                    refreshInProgress.set(false)
                }
            }
        }

        @JavascriptInterface
        fun runNetworkTest(planValue: String, selectedPlan: String) {
            if (selectedPlan.length > 100 || planValue.length > 40) return
            io.execute {
                val result = JSONObject()
                try {
                    val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                    val info = runCatching { wifi.connectionInfo }.getOrNull()
                    val rawSsid = info?.ssid?.trim()?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
                    val apNumber = rawSsid?.let { Regex("\\(\\s*(\\d+)\\s*\\)\\s*$").find(it)?.groupValues?.get(1) }
                    val rssi = info?.rssi ?: -127
                    val level = if (rssi in -100..-1) WifiManager.calculateSignalLevel(rssi, 5) else -1
                    val wifiConnected = runCatching { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetwork?.let { network -> (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) } == true }.getOrDefault(false)
                    result.put("wifiConnected", wifiConnected)
                    result.put("ssid", rawSsid ?: "غير متاح (قد يتطلب إذن الموقع في Android)")
                    result.put("signal", if (level >= 0) "${rssi} dBm · ${level + 1}/5" else "غير متاح")
                    result.put("apNumber", apNumber ?: "غير معروف")
                    var pingText = "تعذر القياس"
                    runCatching {
                        val started = System.nanoTime()
                        val conn = URL("https://www.google.com/generate_204").openConnection() as HttpURLConnection
                        conn.connectTimeout = 7000; conn.readTimeout = 7000; conn.requestMethod = "GET"
                        val code = conn.responseCode; conn.disconnect()
                        if (code in 200..399) pingText = "${(System.nanoTime() - started) / 1_000_000} ms"
                    }
                    result.put("ping", pingText)
                    var downloadText = "تعذر القياس"
                    var measuredMbps = 0.0
                    runCatching {
                        val conn = URL("https://speed.cloudflare.com/__down?bytes=3000000").openConnection() as HttpURLConnection
                        conn.connectTimeout = 10000; conn.readTimeout = 15000
                        conn.setRequestProperty("Cache-Control", "no-cache")
                        val started = System.nanoTime(); var total = 0L
                        conn.inputStream.use { input ->
                            val buffer = ByteArray(16384)
                            while (true) { val count = input.read(buffer); if (count < 0) break; total += count }
                        }
                        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
                        conn.disconnect()
                        if (total > 0 && seconds > 0.0) {
                            measuredMbps = total * 8.0 / seconds / 1_000_000.0
                            downloadText = String.format(java.util.Locale.US, "%.2f Mbps", measuredMbps)
                        }
                    }
                    result.put("download", downloadText)
                    val downloadPart = planValue.substringAfter('/', planValue).trim()
                    val rateMatch = Regex("(\\d+(?:[.,]\\d+)?)([kKmM]?)").find(downloadPart)
                    val rawRate = rateMatch?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
                    val unit = rateMatch?.groupValues?.get(2)?.lowercase()
                    val expected = when (unit) { "k" -> rawRate?.div(1000.0); "m" -> rawRate; else -> rawRate }
                    val planResult = when {
                        expected == null || expected <= 0 -> "تعذرت قراءة سرعة الباقة: $selectedPlan"
                        measuredMbps <= 0 -> "لم تكتمل مقارنة السرعة"
                        measuredMbps >= expected * 0.8 -> "السرعة قريبة من الباقة أو أعلى منها ($selectedPlan)"
                        else -> "السرعة المقاسة أقل من سرعة الباقة ($selectedPlan)"
                    }
                    result.put("planResult", planResult)
                    if (pingText == "تعذر القياس" || downloadText == "تعذر القياس") result.put("error", "تعذر إكمال بعض القياسات؛ تحقق من اتصال الإنترنت. اختبار التنزيل يستهلك نحو 3 ميجابايت.")
                } catch (e: Exception) {
                    result.put("error", "حدث خطأ أثناء الاختبار: ${e.message ?: "تعذر الوصول للشبكة"}")
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed && ::web.isInitialized) {
                        web.evaluateJavascript("window.onNetworkTestResult && window.onNetworkTestResult(${result})", null)
                    }
                }
            }
        }
        @JavascriptInterface
        fun applyNetworkSetting(speed: String, googleFlag: String?) {
            runOnUiThread {
                if (!speed.matches(Regex("[A-Za-z0-9./]+"))) {
                    Toast.makeText(this@MainActivity, "قيمة السرعة غير صالحة", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                if (googleFlag != null && googleFlag !in setOf("*yes**", "*no**")) {
                    Toast.makeText(this@MainActivity, "قيمة إعداد جوجل غير صالحة", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                pendingCommand = speed to googleFlag
                if (commandWeb == null) initializeCommandWebView()
                runPendingCommand()
            }
        }

        @JavascriptInterface
        fun openCardPurchase() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::cardPurchaseOverlay.isInitialized) {
                    closeAllOverlays(except = "card")
                    showLoading(false)
                    hideError()
                    cardPurchaseOverlay.open(CardPurchaseOverlay.CARD_PURCHASE_URL)
                }
            }
        }

        @JavascriptInterface
        fun sendContestSms(answer: String) {
            handleContestSmsFromUi(answer)
        }

        @JavascriptInterface
        fun sendSalafniSms() {
            handleSalafniSmsFromUi()
        }

        @JavascriptInterface
        fun openBatterySettings() {
            runOnUiThread { openOptionalBatterySettings() }
        }

        @JavascriptInterface
        fun externalPlayer(url: String, packageName: String) {
            launchExternalPlayer(url, packageName)
        }
    }

    private fun hasAnyOverlayVisible(): Boolean =
        (::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.isVisible()) ||
            (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) ||
            (::competitionOverlay.isInitialized && competitionOverlay.isVisible())

    private fun closeAllOverlays(except: String? = null, notifyClosed: Boolean = true) {
        if (except != "card" && ::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.isVisible()) {
            cardPurchaseOverlay.close(notifyClosed)
        }
        if (except != "hd" && ::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) {
            hdPlayerOverlay.close(notifyClosed)
        }
        if (except != "competition" && ::competitionOverlay.isInitialized && competitionOverlay.isVisible()) {
            competitionOverlay.close(notifyClosed)
        }
    }

    private fun restoreMainWebInteraction() {
        if (isFinishing || isDestroyed || !::web.isInitialized) return
        runOnUiThread {
            if (isFinishing || isDestroyed || !::web.isInitialized || hasAnyOverlayVisible()) return@runOnUiThread
            showLoading(false)
            if (!networkAccessBlocked) hideError()
            web.visibility = View.VISIBLE
            web.isEnabled = true
            web.onResume()
            web.resumeTimers()
            web.requestFocus()
            web.invalidate()
            val cur = web.url.orEmpty()
            val isHome = cur == homeUrl || cur.startsWith(homeUrl) || cur.startsWith("data:")
            if (isHome) {
                web.evaluateJavascript(
                    "(function(){try{if(typeof window.dismissTransientUi==='function')window.dismissTransientUi();return (typeof window.showPage==='function')?'ok':'reload';}catch(e){return 'reload';}})()"
                ) { res ->
                    if (res != null && res.contains("reload")) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && !hasAnyOverlayVisible()) {
                                pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                                loadHome()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleContestSmsFromUi(answer: String) {
        runOnUiThread {
            val digits = ContestSmsHelper.normalizeDigits(answer)
            if (digits.isEmpty()) {
                notifyContestSmsResult("error", "يرجى إدخال الإجابة بالأرقام فقط بدون أحرف أو رموز.", "")
                return@runOnUiThread
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingContestSmsDigits = digits
                suppressNextBackgroundReset = true
                requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), smsPermissionRequest)
            } else {
                dispatchContestSms(digits)
            }
        }
    }

    private fun handleSalafniSmsFromUi() {
        runOnUiThread {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingSalafniSmsRequest = true
                suppressNextBackgroundReset = true
                requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), salafniSmsPermissionRequest)
            } else {
                dispatchSalafniSms()
            }
        }
    }

    private fun openFhdInApp(url: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !::web.isInitialized) return@runOnUiThread
            val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@runOnUiThread
            if (uri.scheme == "http" && uri.host in allowedHosts) {
                closeAllOverlays(notifyClosed = false)
                hideError()
                showLoading(false)
                currentPageId = "live"
                pendingPageAfterHome = "live"
                lastLoadedWebUrl = url
                web.visibility = View.VISIBLE
                web.isEnabled = true
                web.onResume()
                web.resumeTimers()
                web.stopLoading()
                web.loadUrl(url)
            } else {
                Toast.makeText(this@MainActivity, "الرابط غير مسموح به داخل التطبيق", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun launchExternalPlayer(url: String, packageName: String) {
        runOnUiThread {
            // Only allow the 14 documented live stream URLs and the external players
            // exposed by the app UI; never pass arbitrary URLs to other apps.
            if (url !in HdPlayerOverlay.ALLOWED_STREAM_URLS ||
                packageName !in setOf("org.videolan.vlc", "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro")) {
                Toast.makeText(this@MainActivity, "طلب تشغيل غير مسموح به", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            val mimeType = if (url.contains(".m3u8", ignoreCase = true)) {
                "application/vnd.apple.mpegurl"
            } else {
                "video/*"
            }
            val candidates = if (packageName == "com.mxtech.videoplayer.ad") {
                listOf("com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro")
            } else {
                listOf(packageName)
            }
            var launched = false
            for (pkg in candidates) {
                try {
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(Uri.parse(url), mimeType)
                        setPackage(pkg)
                    }
                    startActivity(intent)
                    launched = true
                    break
                } catch (_: ActivityNotFoundException) {
                    continue
                } catch (e: Exception) {
                    Log.e("AlkamelNet", "External player launch failed for $pkg", e)
                }
            }
            if (!launched) {
                Toast.makeText(this@MainActivity, "المشغل المطلوب غير مثبت على الجهاز", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun registerSmsSentReceiver() {
        if (smsSentReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ContestSmsHelper.ACTION_CONTEST_SMS_SENT)
            addAction(ContestSmsHelper.ACTION_SALAFNI_SMS_SENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(smsSentReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(smsSentReceiver, filter)
            }
            smsSentReceiverRegistered = true
        } catch (e: Exception) {
            Log.w("AlkamelNet", "Unable to register SMS sent receiver", e)
        }
    }

    private fun dispatchContestSms(digits: String) {
        val body = ContestSmsHelper.buildSmsBody(digits)
        notifyContestSmsResult("sending", "جارٍ إرسال الإجابة ($body) إلى الرقم ${ContestSmsHelper.CONTEST_PHONE}…", body)
        val result = ContestSmsHelper.sendDirectSms(this, digits)
        if (result.isFailure) {
            Log.w("AlkamelNet", "Direct SMS failed, opening fallback SMS app", result.exceptionOrNull())
            val opened = ContestSmsHelper.openSmsAppFallback(this, digits)
            if (opened) {
                notifyContestSmsResult(
                    "fallback",
                    "تعذر الإرسال المباشر؛ تم فتح تطبيق الرسائل بالرسالة ($body) لإرسالها إلى ${ContestSmsHelper.CONTEST_PHONE}.",
                    body
                )
            } else {
                notifyContestSmsResult(
                    "error",
                    "تعذر إرسال الرسالة النصية أو فتح تطبيق الرسائل على هذا الجهاز.",
                    body
                )
            }
        }
    }

    private fun notifyContestSmsResult(status: String, message: String, smsBody: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (::competitionOverlay.isInitialized) {
                competitionOverlay.showSmsFeedback(status, message)
            }
            if (::web.isInitialized) {
                web.evaluateJavascript(
                    "window.onContestSmsResult&&window.onContestSmsResult(${JSONObject.quote(status)},${JSONObject.quote(message)},${JSONObject.quote(smsBody)});",
                    null
                )
            }
        }
    }

    private fun dispatchSalafniSms() {
        notifySalafniSmsResult(
            "sending",
            "جارٍ إرسال طلب السلفة «${ContestSmsHelper.SALAFNI_MESSAGE}» إلى الرقم ${ContestSmsHelper.SALAFNI_PHONE}…"
        )
        val result = ContestSmsHelper.sendSalafniSms(this)
        if (result.isFailure) {
            Log.w("AlkamelNet", "Direct Salafni SMS failed, opening fallback SMS app", result.exceptionOrNull())
            val opened = ContestSmsHelper.openSalafniSmsAppFallback(this)
            if (opened) {
                notifySalafniSmsResult(
                    "fallback",
                    "تعذر الإرسال المباشر؛ تم فتح تطبيق الرسائل بالرسالة (${ContestSmsHelper.SALAFNI_MESSAGE}) لإرسالها إلى ${ContestSmsHelper.SALAFNI_PHONE}."
                )
            } else {
                notifySalafniSmsResult(
                    "error",
                    "تعذر إرسال رسالة طلب السلفة أو فتح تطبيق الرسائل على هذا الجهاز."
                )
            }
        }
    }

    private fun notifySalafniSmsResult(status: String, message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (::web.isInitialized) {
                web.evaluateJavascript(
                    "window.onSalafniSmsResult&&window.onSalafniSmsResult(${JSONObject.quote(status)},${JSONObject.quote(message)});",
                    null
                )
            }
        }
    }

    private fun isPrivateLanHost(host: String?): Boolean {
        val h = host?.lowercase()?.trim().orEmpty()
        if (h.isEmpty()) return false
        return h in allowedHosts ||
            h.startsWith("10.") ||
            h.startsWith("30.") ||
            h.startsWith("192.168.") ||
            Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(h)
    }

    private fun isLoungePage(url: String?): Boolean {
        val uri = runCatching { Uri.parse(url ?: return false) }.getOrNull() ?: return false
        val host = uri.host?.lowercase()?.trim().orEmpty()
        if (host.isEmpty() || host == "k.com" || host == "k.net" || host == "www.k.net" || host == "appassets.androidplatform.net") {
            return false
        }
        return host == "10.10.10.10" || host == "30.10.10.10" || host == "30.30.30.30" || isPrivateLanHost(host)
    }

    private fun isLikelyDirectDownloadUrl(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val lastSegment = uri.lastPathSegment?.lowercase().orEmpty()
        val ext = lastSegment.substringAfterLast('.', "")
        val downloadExts = setOf(
            "mp4", "mkv", "avi", "mov", "m4v", "webm", "flv", "wmv", "ts", "3gp",
            "mp3", "m4a", "wav", "flac", "ogg", "aac",
            "zip", "rar", "7z", "tar", "gz", "iso", "apk", "xapk", "obb", "exe", "msi",
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "epub", "srt", "ass"
        )
        if (ext.isNotEmpty() && ext != lastSegment && ext in downloadExts) return true
        val query = uri.query?.lowercase().orEmpty()
        return query.contains("download=1") ||
            query.contains("download=true") ||
            query.contains("dl=1") ||
            query.contains("attachment=1") ||
            query.contains("action=download") ||
            query.contains("response-content-disposition=attachment")
    }

    private inner class LoungeDownloadBridge {
        @JavascriptInterface
        fun updateContentTitle(title: String?) {
            val clean = title?.trim().orEmpty()
            if (clean.isNotBlank()) {
                runOnUiThread {
                    lastLoungeContentTitle = clean.take(140)
                }
            }
        }

        @JavascriptInterface
        fun downloadUrl(url: String?, suggestedName: String?, mimeType: String?) {
            downloadUrlWithTitle(url, suggestedName, mimeType, null)
        }

        @JavascriptInterface
        fun downloadUrlWithTitle(url: String?, suggestedName: String?, mimeType: String?, contentTitle: String?) {
            val raw = url?.trim().orEmpty()
            if (raw.isEmpty()) return
            runOnUiThread {
                val activePage = web.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl
                if (!isLoungePage(activePage)) return@runOnUiThread
                val effectiveTitle = contentTitle?.trim()?.takeIf { it.isNotBlank() } ?: lastLoungeContentTitle.takeIf { it.isNotBlank() }
                handleWebDownload(
                    url = raw,
                    userAgent = web.settings.userAgentString,
                    contentDisposition = null,
                    mimeType = mimeType,
                    referer = activePage,
                    suggestedFileName = suggestedName,
                    contentTitle = effectiveTitle,
                    sourceWebView = web
                )
            }
        }

        @JavascriptInterface
        fun beginBlobDownload(fileName: String?, mimeType: String?): String {
            return beginBlobDownloadWithTitle(fileName, mimeType, null)
        }

        @JavascriptInterface
        fun beginBlobDownloadWithTitle(fileName: String?, mimeType: String?, contentTitle: String?): String {
            if (!isLoungePage(lastLoadedWebUrl)) return ""
            val effectiveTitle = contentTitle?.trim()?.takeIf { it.isNotBlank() } ?: lastLoungeContentTitle.takeIf { it.isNotBlank() }
            return downloadHelper.beginBlobSession(fileName, mimeType, effectiveTitle)
        }

        @JavascriptInterface
        fun appendBlobChunk(sessionId: String?, base64Chunk: String?) {
            if (sessionId.isNullOrBlank() || base64Chunk.isNullOrBlank()) return
            downloadHelper.appendBlobChunk(sessionId, base64Chunk)
        }

        @JavascriptInterface
        fun finishBlobDownload(sessionId: String?) {
            if (sessionId.isNullOrBlank()) return
            downloadHelper.finishBlobSession(sessionId)
        }

        @JavascriptInterface
        fun failBlobDownload(sessionId: String?, reason: String?) {
            downloadHelper.failBlobSession(sessionId.orEmpty(), reason)
        }
    }

    private fun injectLoungeDownloadHook(targetView: WebView?) {
        if (targetView == null || isFinishing || isDestroyed) return
        val script = """
            (function(){
              function cleanTxt(s){
                return String(s || '').replace(/\s+/g, ' ').trim();
              }
              function isNoiseTitle(t){
                var l = cleanTxt(t).toLowerCase();
                if(!l || l.length < 2) return true;
                return l === 'jellyfin' || l === 'home' || l === 'الرئيسية' ||
                  l === 'الاستراحة' || l === 'الاستراحة الأولى' || l === 'الاستراحة الثانية' || l === 'الاستراحة الثالثة' ||
                  l === 'تحميل' || l === 'تنزيل' || l === 'download' || l === 'مشاهدة' || l === 'play';
              }
              function pickBestTitle(el){
                var cands = [];
                if(el){
                  cands.push(el.getAttribute && el.getAttribute('data-title'));
                  cands.push(el.getAttribute && el.getAttribute('data-name'));
                  cands.push(el.getAttribute && el.getAttribute('title'));
                  cands.push(el.getAttribute && el.getAttribute('aria-label'));
                  var box = el.closest ? el.closest('article, .card, .item, .movie, .episode, .listItem, .detailSection, .itemDetailPage, .modal, .dialog, li, tr') : null;
                  if(box){
                    var h = box.querySelector('h1, h2, h3, .itemName, .nameContainer, .video-title, .movie-title, .episode-title, .cardText-first, .detailTitle, [class*="title"], [class*="name"]');
                    if(h) cands.push(h.textContent);
                  }
                }
                var pageSelectors = [
                  '.itemDetailPage:not(.hide) h1.itemName',
                  '.itemDetailPage:not(.hide) .nameContainer h1',
                  '.itemDetailPage:not(.hide) .parentName',
                  'h1.itemName',
                  'h1.title',
                  '.movie-title',
                  '.episode-title',
                  '.video-title',
                  'main h1',
                  'h1',
                  'h2'
                ];
                for(var i = 0; i < pageSelectors.length; i++){
                  var node = document.querySelector(pageSelectors[i]);
                  if(node && node.offsetParent !== null){
                    cands.push(node.textContent);
                  }
                }
                var og = document.querySelector('meta[property="og:title"]');
                if(og) cands.push(og.getAttribute('content'));
                cands.push(document.title);
                for(var j = 0; j < cands.length; j++){
                  var t = cleanTxt(cands[j]);
                  if(t && !isNoiseTitle(t)) return t.slice(0, 140);
                }
                return '';
              }
              window.__alkamelRefreshTitle = function(el){
                try{
                  var t = pickBestTitle(el || null);
                  if(t){
                    window.__alkamelLastTitle = t;
                    if(window.AlkamelLoungeDownload && window.AlkamelLoungeDownload.updateContentTitle){
                      window.AlkamelLoungeDownload.updateContentTitle(t);
                    }
                  }
                  return t;
                }catch(_e){ return ''; }
              };
              window.__alkamelRefreshTitle(null);
              if(window.__alkamelDlHook) return;
              window.__alkamelDlHook = true;
              window.__alkamelFetchBlob = function(blobUrl, fileName, mimeHint, titleHint){
                if(!window.AlkamelLoungeDownload || !blobUrl) return;
                var resolvedTitle = cleanTxt(titleHint || window.__alkamelLastTitle || pickBestTitle(null));
                fetch(blobUrl).then(function(resp){
                  if(!resp.ok) throw new Error('HTTP ' + resp.status);
                  var headerType = resp.headers && resp.headers.get ? (resp.headers.get('content-type') || '') : '';
                  return resp.blob().then(function(blob){
                    var mime = (blob && blob.type) || headerType || mimeHint || 'application/octet-stream';
                    var sid = window.AlkamelLoungeDownload.beginBlobDownloadWithTitle
                      ? window.AlkamelLoungeDownload.beginBlobDownloadWithTitle(fileName || '', mime, resolvedTitle)
                      : window.AlkamelLoungeDownload.beginBlobDownload(fileName || '', mime);
                    if(!sid) return;
                    var chunkSize = 393216;
                    var offset = 0;
                    function pump(){
                      if(offset >= blob.size){
                        window.AlkamelLoungeDownload.finishBlobDownload(sid);
                        return;
                      }
                      var slice = blob.slice(offset, Math.min(offset + chunkSize, blob.size));
                      offset += slice.size;
                      var reader = new FileReader();
                      reader.onloadend = function(){
                        try{
                          var res = String(reader.result || '');
                          var idx = res.indexOf(',');
                          var b64 = idx >= 0 ? res.slice(idx + 1) : res;
                          if(b64) window.AlkamelLoungeDownload.appendBlobChunk(sid, b64);
                          pump();
                        }catch(err){
                          window.AlkamelLoungeDownload.failBlobDownload(sid, String(err && err.message || err));
                        }
                      };
                      reader.onerror = function(){
                        window.AlkamelLoungeDownload.failBlobDownload(sid, 'تعذر قراءة بيانات الملف');
                      };
                      reader.readAsDataURL(slice);
                    }
                    pump();
                  });
                }).catch(function(err){
                  if(window.AlkamelLoungeDownload){
                    window.AlkamelLoungeDownload.failBlobDownload('', String(err && err.message || err));
                  }
                });
              };
              function handleAnchor(a){
                if(!a || !a.href || !window.AlkamelLoungeDownload) return false;
                var href = String(a.href || '').trim();
                if(!href) return false;
                var title = window.__alkamelRefreshTitle(a) || window.__alkamelLastTitle || '';
                var hasDl = a.hasAttribute('download');
                var name = hasDl ? (a.getAttribute('download') || '') : '';
                if(href.indexOf('blob:') === 0){
                  window.__alkamelFetchBlob(href, name, '', title);
                  return true;
                }
                if(href.indexOf('data:') === 0){
                  if(window.AlkamelLoungeDownload.downloadUrlWithTitle){
                    window.AlkamelLoungeDownload.downloadUrlWithTitle(href, name, '', title);
                  } else {
                    window.AlkamelLoungeDownload.downloadUrl(href, name, '');
                  }
                  return true;
                }
                if(hasDl && (href.indexOf('http://') === 0 || href.indexOf('https://') === 0)){
                  if(window.AlkamelLoungeDownload.downloadUrlWithTitle){
                    window.AlkamelLoungeDownload.downloadUrlWithTitle(href, name, '', title);
                  } else {
                    window.AlkamelLoungeDownload.downloadUrl(href, name, '');
                  }
                  return true;
                }
                return false;
              }
              document.addEventListener('click', function(e){
                window.__alkamelRefreshTitle(e.target);
                var el = e.target;
                while(el && el.tagName !== 'A'){ el = el.parentElement; }
                if(el && handleAnchor(el)){
                  e.preventDefault();
                  e.stopPropagation();
                }
              }, true);
              var origClick = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function(){
                if(handleAnchor(this)) return;
                return origClick.apply(this, arguments);
              };
            })();
        """.trimIndent()
        targetView.evaluateJavascript(script, null)
    }

    private fun fetchBlobInWebView(
        targetView: WebView?,
        blobUrl: String,
        suggestedName: String?,
        mimeType: String?,
        contentTitle: String? = null
    ) {
        val viewToUse = targetView ?: if (::web.isInitialized) web else return
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            injectLoungeDownloadHook(viewToUse)
            val js = "window.__alkamelFetchBlob && window.__alkamelFetchBlob(" +
                "${JSONObject.quote(blobUrl)},${JSONObject.quote(suggestedName.orEmpty())}," +
                "${JSONObject.quote(mimeType.orEmpty())},${JSONObject.quote(contentTitle.orEmpty())});"
            viewToUse.evaluateJavascript(js, null)
        }
    }

    private fun resolveActiveContentTitle(
        explicitTitle: String?,
        sourceWebView: WebView?,
        effectiveReferer: String?
    ): String? {
        val candidates = listOf(
            explicitTitle,
            lastLoungeContentTitle,
            sourceWebView?.title,
            if (::web.isInitialized && isLoungePage(effectiveReferer)) web.title else null
        )
        return candidates
            .mapNotNull { it?.trim()?.takeIf { t -> t.isNotBlank() && !t.startsWith("http://", true) && !t.startsWith("https://", true) } }
            .firstOrNull()
    }

    private fun handleWebDownload(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String?,
        suggestedFileName: String? = null,
        contentTitle: String? = null,
        sourceWebView: WebView? = null
    ) {
        showLoading(false)
        val cleanUrl = url?.trim().orEmpty()
        if (cleanUrl.isEmpty()) return
        val effectiveReferer = referer?.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        } ?: lastLoadedWebUrl.takeIf {
            it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
        }
        val effectiveTitle = resolveActiveContentTitle(contentTitle, sourceWebView, effectiveReferer)

        if (cleanUrl.startsWith("blob:", ignoreCase = true)) {
            requestDownloadNotificationsIfNeeded()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingBlobDownload = PendingBlobDownload(cleanUrl, suggestedFileName, mimeType, effectiveTitle)
                Toast.makeText(this, "يلزم منح إذن التخزين أولاً لحفظ الملفات في مجلد Downloads", Toast.LENGTH_LONG).show()
                suppressNextBackgroundReset = true
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), storagePermissionRequest)
                return
            }
            fetchBlobInWebView(sourceWebView, cleanUrl, suggestedFileName, mimeType, effectiveTitle)
            return
        }

        if (cleanUrl.startsWith("data:", ignoreCase = true)) {
            requestDownloadNotificationsIfNeeded()
            val headerMime = cleanUrl.substringAfter("data:").substringBefore(';').substringBefore(',')
            val resolvedMime = headerMime.ifBlank { mimeType }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingDataDownload = PendingDataDownload(cleanUrl, suggestedFileName, resolvedMime, effectiveTitle)
                Toast.makeText(this, "يلزم منح إذن التخزين أولاً لحفظ الملفات في مجلد Downloads", Toast.LENGTH_LONG).show()
                suppressNextBackgroundReset = true
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), storagePermissionRequest)
                return
            }
            downloadHelper.startBase64Download(cleanUrl, suggestedFileName, resolvedMime, effectiveTitle)
            return
        }

        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            Toast.makeText(this, "رابط التنزيل غير مدعوم مباشرة", Toast.LENGTH_SHORT).show()
            return
        }
        handleDirectDownloadRequest(
            DirectDownloadHelper.Request(
                url = cleanUrl,
                userAgent = userAgent ?: if (::web.isInitialized) web.settings.userAgentString else null,
                contentDisposition = contentDisposition,
                mimeType = mimeType,
                referer = effectiveReferer,
                suggestedFileName = suggestedFileName,
                contentTitle = effectiveTitle
            )
        )
    }

    private fun handleDirectDownloadRequest(request: DirectDownloadHelper.Request) {
        runOnUiThread {
            requestDownloadNotificationsIfNeeded()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                pendingDownloadRequest = request
                Toast.makeText(this, "يلزم منح إذن التخزين لحفظ الملف في مجلد Downloads", Toast.LENGTH_LONG).show()
                suppressNextBackgroundReset = true
                requestPermissions(
                    arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    storagePermissionRequest
                )
                return@runOnUiThread
            }
            downloadDockCollapsed = false
            downloadHelper.startHttpDownload(request)
        }
    }

    private fun requestDownloadNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !askedDownloadNotificationPermission &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedDownloadNotificationPermission = true
            suppressNextBackgroundReset = true
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                downloadNotificationPermissionRequest
            )
        }
    }

    private fun handleDownloadEvent(event: DirectDownloadHelper.DownloadEvent) {
        if (isFinishing || isDestroyed) return
        when (event) {
            is DirectDownloadHelper.DownloadEvent.Started -> {
                Toast.makeText(this, "بدء التنزيل: ${event.fileName}", Toast.LENGTH_SHORT).show()
            }
            is DirectDownloadHelper.DownloadEvent.Completed -> {
                Toast.makeText(this, "اكتمل التنزيل في مجلد Downloads: ${event.fileName}", Toast.LENGTH_LONG).show()
                downloadDockCollapsed = false
                renderDownloadDock(downloadHelper.getTasksSnapshot())
            }
            is DirectDownloadHelper.DownloadEvent.Failed -> {
                Toast.makeText(this, "توقف التنزيل (${event.fileName}): ${event.reason}", Toast.LENGTH_LONG).show()
            }
            is DirectDownloadHelper.DownloadEvent.Notice -> {
                Toast.makeText(this, event.message, Toast.LENGTH_LONG).show()
            }
            is DirectDownloadHelper.DownloadEvent.TasksChanged -> {
                renderDownloadDock(event.tasks)
            }
        }
    }

    private fun buildDownloadBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.rgb(9, 34, 58))
            setStroke(dp(1), Color.rgb(32, 214, 156))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = bg
            elevation = dp(10).toFloat()
            setPadding(dp(12), dp(8), dp(12), dp(8))

            val headerRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            val headerTitle = TextView(this@MainActivity).apply {
                text = "تنزيلات شبكة الكامل"
                setTextColor(Color.rgb(160, 240, 214))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
            }
            downloadDockHeader = headerTitle

            val toggleBtn = Button(this@MainActivity).apply {
                text = "تصغير"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                isAllCaps = false
                minHeight = dp(40)
                setPadding(dp(10), dp(2), dp(10), dp(2))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.rgb(20, 62, 98))
                }
                setOnClickListener {
                    downloadDockCollapsed = !downloadDockCollapsed
                    renderDownloadDock(downloadHelper.getTasksSnapshot())
                }
            }
            downloadDockToggleBtn = toggleBtn

            headerRow.addView(headerTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            headerRow.addView(toggleBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            val listContainer = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            downloadDockList = listContainer

            val scroll = android.widget.ScrollView(this@MainActivity).apply {
                isFillViewport = false
                addView(listContainer, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ))
            }

            addView(headerRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(scroll, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            })
        }
    }

    private fun renderDownloadDock(tasks: List<DirectDownloadHelper.DownloadTaskSnapshot>) {
        if (!::downloadBanner.isInitialized || isFinishing || isDestroyed) return
        val visibleTasks = tasks.filter { it.status != DirectDownloadHelper.TaskStatus.CANCELED }
        if (visibleTasks.isEmpty()) {
            downloadBanner.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val activeCount = visibleTasks.count { it.status == DirectDownloadHelper.TaskStatus.DOWNLOADING }
        val pausedCount = visibleTasks.count { it.status == DirectDownloadHelper.TaskStatus.PAUSED }
        val primary = visibleTasks.first()
        val summary = when {
            activeCount > 0 -> {
                val pct = primary.progressPercent
                if (pct >= 0) "جارٍ التنزيل ($activeCount) • $pct%" else "جارٍ التنزيل ($activeCount)"
            }
            pausedCount > 0 -> "تنزيلات متوقفة مؤقتاً ($pausedCount)"
            else -> "تنزيلات شبكة الكامل (${visibleTasks.size})"
        }
        downloadDockHeader?.text = summary
        downloadDockToggleBtn?.text = if (downloadDockCollapsed) "عرض" else "تصغير"

        val listContainer = downloadDockList ?: return
        listContainer.removeAllViews()
        listContainer.visibility = if (downloadDockCollapsed) View.GONE else View.VISIBLE

        if (!downloadDockCollapsed) {
            val capped = visibleTasks.take(3)
            for (task in capped) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.rgb(14, 48, 79))
                    }
                }

                val nameTv = TextView(this).apply {
                    text = task.fileName
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                }

                val progressText = when (task.status) {
                    DirectDownloadHelper.TaskStatus.DOWNLOADING -> {
                        val sizeText = if (task.totalBytes > 0L) {
                            "${DirectDownloadHelper.formatByteSize(task.downloadedBytes)} / ${DirectDownloadHelper.formatByteSize(task.totalBytes)}"
                        } else {
                            DirectDownloadHelper.formatByteSize(task.downloadedBytes)
                        }
                        if (task.progressPercent >= 0) "جارٍ التنزيل • ${task.progressPercent}% ($sizeText)" else "جارٍ التنزيل • $sizeText"
                    }
                    DirectDownloadHelper.TaskStatus.PAUSED -> {
                        val sizeText = if (task.totalBytes > 0L) {
                            "${DirectDownloadHelper.formatByteSize(task.downloadedBytes)} / ${DirectDownloadHelper.formatByteSize(task.totalBytes)}"
                        } else {
                            DirectDownloadHelper.formatByteSize(task.downloadedBytes)
                        }
                        if (task.progressPercent >= 0) "متوقف مؤقتاً • ${task.progressPercent}% ($sizeText)" else "متوقف مؤقتاً • $sizeText"
                    }
                    DirectDownloadHelper.TaskStatus.FAILED -> {
                        "توقف: ${task.errorMessage ?: "تعذر الإكمال"} • ${DirectDownloadHelper.formatByteSize(task.downloadedBytes)}"
                    }
                    DirectDownloadHelper.TaskStatus.COMPLETED -> {
                        "✓ اكتمل في Downloads (${DirectDownloadHelper.formatByteSize(task.totalBytes.coerceAtLeast(task.downloadedBytes))})"
                    }
                    DirectDownloadHelper.TaskStatus.CANCELED -> ""
                }

                val statusTv = TextView(this).apply {
                    text = progressText
                    setTextColor(
                        when (task.status) {
                            DirectDownloadHelper.TaskStatus.COMPLETED -> Color.rgb(100, 240, 188)
                            DirectDownloadHelper.TaskStatus.FAILED -> Color.rgb(255, 168, 168)
                            DirectDownloadHelper.TaskStatus.PAUSED -> Color.rgb(255, 218, 130)
                            else -> Color.rgb(198, 226, 246)
                        }
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                }

                card.addView(nameTv)
                card.addView(statusTv, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) })

                if (task.status == DirectDownloadHelper.TaskStatus.DOWNLOADING || task.status == DirectDownloadHelper.TaskStatus.PAUSED) {
                    val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 100
                        isIndeterminate = task.status == DirectDownloadHelper.TaskStatus.DOWNLOADING && task.progressPercent < 0
                        if (task.progressPercent >= 0) progress = task.progressPercent
                    }
                    card.addView(bar, LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(8)
                    ).apply { topMargin = dp(4) })
                }

                val actionsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutDirection = View.LAYOUT_DIRECTION_RTL
                }

                fun makeActionBtn(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): Button {
                    return Button(this).apply {
                        text = label
                        setTextColor(textColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        typeface = Typeface.DEFAULT_BOLD
                        isAllCaps = false
                        minHeight = dp(42)
                        setPadding(dp(12), dp(2), dp(12), dp(2))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dp(10).toFloat()
                            setColor(bgColor)
                        }
                        setOnClickListener { onClick() }
                    }
                }

                when (task.status) {
                    DirectDownloadHelper.TaskStatus.DOWNLOADING -> {
                        actionsRow.addView(
                            makeActionBtn("إيقاف مؤقت", Color.rgb(245, 184, 65), Color.rgb(18, 26, 36)) {
                                downloadHelper.pauseDownload(task.id)
                            },
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(8)
                            }
                        )
                        actionsRow.addView(
                            makeActionBtn("إلغاء", Color.rgb(176, 56, 68), Color.WHITE) {
                                downloadHelper.cancelDownload(task.id)
                            }
                        )
                    }
                    DirectDownloadHelper.TaskStatus.PAUSED, DirectDownloadHelper.TaskStatus.FAILED -> {
                        actionsRow.addView(
                            makeActionBtn("استئناف", Color.rgb(36, 210, 160), Color.rgb(4, 25, 42)) {
                                downloadHelper.resumeDownload(task.id)
                            },
                            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                marginEnd = dp(8)
                            }
                        )
                        actionsRow.addView(
                            makeActionBtn("إلغاء", Color.rgb(176, 56, 68), Color.WHITE) {
                                downloadHelper.cancelDownload(task.id)
                            }
                        )
                    }
                    DirectDownloadHelper.TaskStatus.COMPLETED -> {
                        val savedUri = task.savedUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
                        if (savedUri != null) {
                            actionsRow.addView(
                                makeActionBtn("فتح الملف", Color.rgb(36, 210, 160), Color.rgb(4, 25, 42)) {
                                    openDownloadedFile(savedUri, task.mimeType)
                                },
                                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                                    marginEnd = dp(8)
                                }
                            )
                        }
                        actionsRow.addView(
                            makeActionBtn("إخفاء", Color.rgb(26, 70, 108), Color.WHITE) {
                                downloadHelper.dismissTask(task.id)
                            }
                        )
                    }
                    DirectDownloadHelper.TaskStatus.CANCELED -> Unit
                }

                card.addView(actionsRow, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) })

                listContainer.addView(card, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })
            }
        }

        downloadBanner.visibility = View.VISIBLE
        downloadBanner.bringToFront()
    }

    private fun openDownloadedFile(uri: Uri, mimeType: String) {
        try {
            startActivity(downloadHelper.createOpenFileIntent(uri, mimeType))
        } catch (_: ActivityNotFoundException) {
            try {
                val fallback = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "*/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(Intent.createChooser(fallback, "فتح الملف باستخدام"))
            } catch (_: Exception) {
                Toast.makeText(this, "تم حفظ الملف في مجلد Downloads، لا يوجد تطبيق مناسب لفتحه تلقائياً", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Failed opening downloaded file", e)
            Toast.makeText(this, "تم حفظ الملف في مجلد Downloads", Toast.LENGTH_LONG).show()
        }
    }

    private fun canGoBackWithinExternalSite(): Boolean {
        if (!::web.isInitialized || !web.canGoBack()) return false
        val history = runCatching { web.copyBackForwardList() }.getOrNull() ?: return false
        val prevIndex = history.currentIndex - 1
        if (prevIndex < 0) return false
        val prevUrl = history.getItemAtIndex(prevIndex)?.url.orEmpty()
        return prevUrl.isNotBlank() &&
            prevUrl != "about:blank" &&
            !urlIsLocal(prevUrl) &&
            !prevUrl.startsWith("data:")
    }

    private fun handleBackNavigation() {
        if (isFinishing || isDestroyed) return
        if (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.handleBack()) {
            return
        }
        if (::competitionOverlay.isInitialized && competitionOverlay.handleBack()) {
            return
        }
        if (::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.handleBack()) {
            return
        }
        if (::errorPanel.isInitialized && errorPanel.visibility == View.VISIBLE) {
            if (!hasLoadedContent) {
                moveTaskToBack(true)
            } else {
                hideError()
                showLoading(false)
                restoreMainWebInteraction()
            }
            return
        }
        if (!::web.isInitialized) {
            moveTaskToBack(true)
            return
        }
        val currentUrl = web.url.orEmpty()
        val effectiveUrl = currentUrl.ifBlank { lastLoadedWebUrl }
        val isExternalPage = effectiveUrl.isNotBlank() &&
            effectiveUrl != "about:blank" &&
            !urlIsLocal(effectiveUrl) &&
            !effectiveUrl.startsWith("data:")

        if (isExternalPage) {
            if (canGoBackWithinExternalSite()) {
                web.goBack()
                return
            }
            val returnPage = when {
                effectiveUrl.startsWith("http://30.30.30.30:8080/tv/") ||
                    effectiveUrl.startsWith("http://30.10.10.10:88/") ||
                    effectiveUrl.startsWith("http://10.10.10.10:9999") ||
                    effectiveUrl.startsWith("https://appassets.androidplatform.net/assets/hd/") -> "live"
                effectiveUrl.startsWith("http://30.30.30.30:8096/") ||
                    effectiveUrl.startsWith("http://30.10.10.10/") ||
                    effectiveUrl.startsWith("http://10.10.10.10:3000") ||
                    effectiveUrl.startsWith("http://10.10.10.10/") -> "rest"
                isLiveCompetitionPage(effectiveUrl) -> "home"
                else -> currentPageId.takeIf { VALID_PAGE_ID_REGEX.matches(it) } ?: "home"
            }
            pendingPageAfterHome = returnPage
            loadHome()
            return
        }

        // Delegate portal back navigation to the page-level history handler with a fast
        // safety timeout so Back/Swipe-Back never stalls even if WebView JS is momentarily busy.
        var handled = false
        val fallbackPage = currentPageId
        val fallbackRunnable = Runnable {
            if (handled || isFinishing || isDestroyed) return@Runnable
            handled = true
            when {
                fallbackPage == "home" -> moveTaskToBack(true)
                Regex("^support[1-6]$").matches(fallbackPage) -> {
                    currentPageId = "support"
                    web.evaluateJavascript("if(typeof window.showPage==='function')window.showPage('support',true);", null)
                }
                else -> {
                    currentPageId = "home"
                    web.evaluateJavascript("if(typeof window.showPage==='function')window.showPage('home',true);", null)
                }
            }
        }
        mainHandler.postDelayed(fallbackRunnable, 400L)
        web.evaluateJavascript(
            "(function(){try{if(typeof window.appBack!=='function')return 'reload';var r=window.appBack();return r||'handled';}catch(e){return 'reload';}})()"
        ) { result ->
            runOnUiThread {
                if (handled || isFinishing || isDestroyed) return@runOnUiThread
                handled = true
                mainHandler.removeCallbacks(fallbackRunnable)
                val clean = result.orEmpty()
                when {
                    clean.contains("at_home") -> moveTaskToBack(true)
                    result == null || clean.contains("reload") -> {
                        pendingPageAfterHome = "home"
                        loadHome()
                    }
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            handleBackNavigation()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBackNavigation()
    }

    override fun onStop() {
        if (!isChangingConfigurations && !suppressNextBackgroundReset) {
            wasStoppedInBackground = true
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        appInForeground = true
        networkFailureCount = 0
        val pausedFor = if (backgroundedAtMs > 0L) System.currentTimeMillis() - backgroundedAtMs else 0L
        val resumedAfterPause = wasStoppedInBackground || pausedFor >= 1000L
        wasStoppedInBackground = false
        suppressNextBackgroundReset = false
        backgroundedAtMs = 0L

        if (resumedAfterPause) {
            // Release any in-flight flags that could have been interrupted while backgrounded.
            refreshInProgress.set(false)
            commandAttemptInProgress = false
        }

        // Preserve the user's exact active screen, section, external page, or overlay on return.
        if (::web.isInitialized) {
            web.onResume()
            web.resumeTimers()
            web.visibility = View.VISIBLE
            web.isEnabled = true
            web.invalidate()
            if (hasLoadedContent) {
                showLoading(false)
            }
            val current = web.url.orEmpty()
            val isBlankWeb = current.isBlank() || current == "about:blank"
            val isHomeDoc = current.startsWith(homeUrl) || current.startsWith("data:")
            if (!networkAccessBlocked) {
                hideError()
                if (!hasAnyOverlayVisible()) {
                    web.requestFocus()
                    if (isBlankWeb && hasLoadedContent) {
                        pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                        loadHome()
                    } else if (isHomeDoc) {
                        recoverHomeAfterResume()
                    }
                }
            } else {
                verifyPrivateNetworkAccess(showLoader = !hasLoadedContent) {
                    val nowUrl = web.url.orEmpty()
                    val nowBlank = nowUrl.isBlank() || nowUrl == "about:blank"
                    val nowHome = nowUrl.startsWith(homeUrl) || nowUrl.startsWith("data:")
                    if (!hasLoadedContent || nowBlank) {
                        pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                        loadHome()
                    } else if (!hasAnyOverlayVisible() && nowHome) {
                        web.requestFocus()
                        recoverHomeAfterResume()
                    } else {
                        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onResume()
                        if (::competitionOverlay.isInitialized) competitionOverlay.onResume()
                        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.onResume()
                    }
                }
            }
            if (resumedAfterPause) {
                // Reconnect the hidden portal command WebView silently without disrupting the active screen.
                commandWeb?.let { hidden ->
                    commandPageReady = false
                    commandAttemptInProgress = false
                    hidden.post {
                        if (!isFinishing && !isDestroyed) {
                            hidden.stopLoading()
                            hidden.loadUrl("http://k.com/")
                        }
                    }
                }
            }
        }
        commandWeb?.onResume()
        commandWeb?.resumeTimers()
        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onResume()
        if (::competitionOverlay.isInitialized) competitionOverlay.onResume()
        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.onResume()
        if (awaitingBatterySettingsReturn) {
            awaitingBatterySettingsReturn = false
            verifyBackgroundActivationStatus(fromBatteryReturn = true)
        } else {
            val setupPrefs = getSharedPreferences(BackgroundActivationHelper.PREFS_NAME, MODE_PRIVATE)
            if (setupPrefs.getBoolean(BackgroundActivationHelper.KEY_BACKGROUND_ENABLED, false)) {
                val real = BackgroundActivationHelper.getRealStatus(this)
                if (!real.notificationGranted) {
                    BackgroundActivationHelper.persistRealStatus(this, real)
                } else if (!real.serviceRunning) {
                    ensureBackgroundService()
                }
            }
        }
        if (requestNotificationsOnResume) {
            requestNotificationsOnResume = false
            requestNotificationPermission()
        }
        io.execute {
            runCatching {
                CompetitionNotificationManager.syncAndCheckNotifications(applicationContext, forceFetch = true)
            }
        }
    }

    /**
     * Verify that the home page JavaScript and bridge remain responsive after returning
     * from background WITHOUT resetting or switching away from the user's active section.
     */
    private fun recoverHomeAfterResume() {
        val token = ++resumeRecoveryToken
        var callbackReceived = false
        web.evaluateJavascript(
            "(function(){try{if(!document.body||typeof showPage!=='function'||!document.querySelector('.page'))return 'broken';if(typeof window.AndroidBridge!=='object')return 'no-bridge';return 'ok';}catch(e){return 'broken';}})()"
        ) { result ->
            if (token != resumeRecoveryToken || isFinishing || isDestroyed) return@evaluateJavascript
            callbackReceived = true
            if (result?.contains("ok") == true) {
                showLoading(false)
                if (!networkAccessBlocked) hideError()
                web.requestFocus()
                web.evaluateJavascript(
                    "window.dispatchEvent(new Event('focus'));if(typeof window.appOnResume==='function')window.appOnResume();",
                    null
                )
                Log.i("AlkamelNet", "Home WebView passed resume health check (preserving active section: $currentPageId)")
            } else {
                Log.w("AlkamelNet", "Home WebView failed resume health check ($result); restoring active section: $currentPageId")
                pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                bridgeAttached = false
                loadHome()
            }
        }
        mainHandler.postDelayed({
            if (token == resumeRecoveryToken && !callbackReceived) {
                if (!isFinishing && !isDestroyed && appInForeground && !hasAnyOverlayVisible()) {
                    Log.e("AlkamelNet", "Home WebView did not answer resume health check; restoring active section: $currentPageId")
                    pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                    bridgeAttached = false
                    loadHome()
                }
            }
        }, 1800L)
    }

    private fun isExternalServiceUrl(url: String): Boolean =
        url.startsWith("http://30.30.30.30:8096/") ||
        url.startsWith("http://30.10.10.10/") ||
        url.startsWith("http://10.10.10.10:3000") ||
        url.startsWith("http://10.10.10.10/") ||
        url.startsWith("http://30.30.30.30:8080/tv/") ||
        url.startsWith("http://30.10.10.10:88/") ||
        url.startsWith("http://10.10.10.10:9999") ||
        url.startsWith("https://appassets.androidplatform.net/assets/hd/")

    override fun onPause() {
        appInForeground = false
        backgroundedAtMs = System.currentTimeMillis()
        if (::web.isInitialized) web.onPause()
        commandWeb?.onPause()
        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onPause()
        if (::competitionOverlay.isInitialized) competitionOverlay.onPause()
        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_ACTIVE_PAGE, currentPageId)
        val activeUrl = if (::web.isInitialized) {
            web.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl
        } else {
            lastLoadedWebUrl
        }
        outState.putString(STATE_ACTIVE_URL, activeUrl)
        val cardOpen = ::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.isVisible()
        outState.putBoolean(STATE_CARD_OPEN, cardOpen)
        if (cardOpen) {
            outState.putString(STATE_CARD_URL, cardPurchaseOverlay.currentUrl())
        }
        val hdOpen = ::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()
        outState.putBoolean(STATE_HD_OPEN, hdOpen)
        if (::hdPlayerOverlay.isInitialized) {
            outState.putInt(STATE_HD_VOLUME, hdPlayerOverlay.currentVolume())
            outState.putBoolean(STATE_HD_MULTI_CHANNEL, hdPlayerOverlay.isMultiChannelMode())
            outState.putInt(STATE_HD_CHANNEL_INDEX, hdPlayerOverlay.currentChannelIndex())
        }
        val competitionOpen = ::competitionOverlay.isInitialized && competitionOverlay.isVisible()
        outState.putBoolean(STATE_COMPETITION_OPEN, competitionOpen)
        if (competitionOpen) {
            outState.putString(STATE_COMPETITION_URL, competitionOverlay.currentUrl())
            outState.putString(STATE_COMPETITION_DRAFT, competitionOverlay.currentDraftDigits())
        }
        if (::web.isInitialized) web.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        activeSetupDialog?.dismiss()
        activeSetupDialog = null
        mainHandler.removeCallbacks(hideBannerRunnable)
        mainHandler.removeCallbacks(loadingSafetyRunnable)
        cancelPendingHomeEmptyCheck()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            unregisterPredictiveBackCallback()
        }
        if (smsSentReceiverRegistered) {
            runCatching { unregisterReceiver(smsSentReceiver) }
            smsSentReceiverRegistered = false
        }
        // Keep LAN workers alive when Android backgrounds/recreates the Activity.
        if (isFinishing) {
            stopVoiceRoom()
            stopLanChat()
            io.shutdownNow()
            voiceExecutor.shutdownNow()
            voiceReceiveExecutor.shutdownNow()
            chatExecutor.shutdownNow()
            chatSendExecutor.shutdownNow()
        }
        if (::downloadHelper.isInitialized) downloadHelper.shutdown(isAppExiting = isFinishing)
        networkGuard.shutdownNow()
        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.destroy()
        if (::competitionOverlay.isInitialized) competitionOverlay.destroy()
        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.destroy()
        if (::web.isInitialized) {
            web.removeJavascriptInterface("AndroidBridge")
            web.removeJavascriptInterface("AlkamelLoungeDownload")
            bridgeAttached = false
            web.stopLoading()
            web.loadUrl("about:blank")
            web.destroy()
        }
        commandWeb?.apply { stopLoading(); loadUrl("about:blank"); destroy() }
        commandWeb = null
        super.onDestroy()
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun registerPredictiveBackCallback() {
        val callback = android.window.OnBackInvokedCallback {
            handleBackNavigation()
        }
        backInvokedCallback = callback
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
            callback
        )
    }

    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)
    private fun unregisterPredictiveBackCallback() {
        (backInvokedCallback as? android.window.OnBackInvokedCallback)?.let {
            runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        }
        backInvokedCallback = null
    }
}
