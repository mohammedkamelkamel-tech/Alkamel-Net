#!/usr/bin/env python3
"""Merge Alkamel-Net native features (Card Purchase WebView, Direct Downloads,
and Network Contest SMS) cleanly into an extracted Alkamel-Net Android project
while preserving all existing v2.0.0 capabilities and signing config."""

import pathlib
import re
import shutil
import sys


def copy_support_files(src_main: pathlib.Path, dst_main: pathlib.Path) -> None:
    rel_files = [
        "java/com/alkamel/network/CardPurchaseOverlay.kt",
        "java/com/alkamel/network/HdPlayerOverlay.kt",
        "java/com/alkamel/network/CompetitionOverlay.kt",
        "java/com/alkamel/network/DirectDownloadHelper.kt",
        "java/com/alkamel/network/ContestSmsHelper.kt",
        "res/xml/network_security_config.xml",
        "res/xml/file_paths.xml",
    ]
    for rel in rel_files:
        src = src_main / rel
        if not src.is_file():
            raise SystemExit(f"Missing required feature source file: {src}")
        dst = dst_main / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dst)


def patch_manifest(manifest_path: pathlib.Path) -> None:
    text = manifest_path.read_text(encoding="utf-8")

    # 1. Permissions and optional telephony hardware feature
    if "android.permission.SEND_SMS" not in text:
        anchor = '<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />'
        if anchor not in text:
            anchor = '<uses-permission android:name="android.permission.INTERNET" />'
        addition = (
            anchor
            + '\n    <uses-permission android:name="android.permission.SEND_SMS" />'
            + '\n    <uses-permission\n'
            + '        android:name="android.permission.WRITE_EXTERNAL_STORAGE"\n'
            + '        android:maxSdkVersion="28" />'
            + '\n    <uses-feature\n'
            + '        android:name="android.hardware.telephony"\n'
            + '        android:required="false" />'
        )
        text = text.replace(anchor, addition, 1)

    # 2. Queries for SMS fallback, opening downloaded files, and launching external wallet apps
    if 'android:scheme="smsto"' not in text:
        q_close = "</queries>"
        q_extra = (
            '        <intent>\n'
            '            <action android:name="android.intent.action.SENDTO" />\n'
            '            <data android:scheme="smsto" />\n'
            '        </intent>\n'
            '        <intent>\n'
            '            <action android:name="android.intent.action.VIEW" />\n'
            '            <data android:mimeType="*/*" />\n'
            '        </intent>\n'
            '        <intent>\n'
            '            <action android:name="android.intent.action.MAIN" />\n'
            '            <category android:name="android.intent.category.LAUNCHER" />\n'
            '        </intent>\n'
            '        <intent>\n'
            '            <action android:name="android.intent.action.VIEW" />\n'
            '            <data android:scheme="https" />\n'
            '        </intent>\n'
            '        <intent>\n'
            '            <action android:name="android.intent.action.VIEW" />\n'
            '            <data android:scheme="http" />\n'
            '        </intent>\n'
            '        <intent>\n'
            '            <action android:name="android.intent.action.VIEW" />\n'
            '            <data android:scheme="market" />\n'
            '        </intent>\n'
            '    </queries>'
        )
        if q_close in text:
            text = text.replace(q_close, q_extra, 1)

    # 3. Network security config on <application>
    if "android:networkSecurityConfig=" not in text:
        text = text.replace(
            'android:usesCleartextTraffic="true">',
            'android:networkSecurityConfig="@xml/network_security_config"\n        android:usesCleartextTraffic="true">',
            1,
        )

    # 4. FileProvider inside <application>
    if "androidx.core.content.FileProvider" not in text:
        provider = (
            '        <provider\n'
            '            android:name="androidx.core.content.FileProvider"\n'
            '            android:authorities="${applicationId}.fileprovider"\n'
            '            android:exported="false"\n'
            '            android:grantUriPermissions="true">\n'
            '            <meta-data\n'
            '                android:name="android.support.FILE_PROVIDER_PATHS"\n'
            '                android:resource="@xml/file_paths" />\n'
            '        </provider>\n'
            '    </application>'
        )
        if "</application>" not in text:
            raise SystemExit("Missing </application> tag in AndroidManifest.xml")
        text = text.replace("</application>", provider, 1)

    # 5. Prevent Activity recreation on theme, layout, density, font, or resize changes
    text = text.replace(
        'android:configChanges="orientation|screenSize|keyboardHidden"',
        'android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|uiMode|density|fontScale|layoutDirection"',
        1,
    )

    manifest_path.write_text(text, encoding="utf-8")


def ensure_import(text: str, imp: str) -> str:
    line = f"import {imp}"
    if line in text:
        return text
    return text.replace("import android.graphics.Color", f"import android.graphics.Color\n{line}", 1)


def replace_once(text: str, target: str, replacement: str, label: str) -> str:
    if target not in text:
        raise SystemExit(f"Could not find anchor for {label} in MainActivity.kt")
    return text.replace(target, replacement, 1)


def patch_main_activity(kt_path: pathlib.Path) -> None:
    text = kt_path.read_text(encoding="utf-8")
    if (
        "cardPurchaseOverlay" in text
        and "hdPlayerOverlay" in text
        and "competitionOverlay" in text
        and "sendContestSms" in text
        and "downloadHelper" in text
    ):
        print("PASS - MainActivity.kt already contains native feature integrations")
        return

    for imp in (
        "android.content.BroadcastReceiver",
        "android.content.Context",
        "android.content.IntentFilter",
        "android.graphics.Typeface",
        "android.graphics.drawable.GradientDrawable",
        "android.util.TypedValue",
    ):
        text = ensure_import(text, imp)

    # 1. allowedHosts + fields + state keys + SMS broadcast receiver
    fields_block = '''    @Volatile private var currentPageId: String = "home"
    @Volatile private var lastLoadedWebUrl: String = ""
    @Volatile private var hasLoadedContent: Boolean = false
    @Volatile private var bridgeRecoveryAttempted: Boolean = false
    private val loadingSafetyRunnable = Runnable {
        if (::loading.isInitialized) loading.visibility = View.GONE
    }
    private val allowedHosts = setOf("k.com", "k.net", "www.k.net", "30.30.30.30", "30.10.10.10", "10.10.10.10")
    private lateinit var downloadHelper: DirectDownloadHelper
    private lateinit var cardPurchaseOverlay: CardPurchaseOverlay
    private lateinit var hdPlayerOverlay: HdPlayerOverlay
    private lateinit var competitionOverlay: CompetitionOverlay
    private lateinit var downloadBanner: LinearLayout
    private var downloadBannerTitle: TextView? = null
    private var downloadBannerOpenBtn: Button? = null
    private var pendingDownloadRequest: DirectDownloadHelper.Request? = null
    private var pendingContestSmsDigits: String? = null
    private var askedDownloadNotificationPermission = false
    private val storagePermissionRequest = 7421
    private val smsPermissionRequest = 7422
    private val downloadNotificationPermissionRequest = 7423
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
        private const val STATE_COMPETITION_OPEN = "alkamel_state_competition_open"
        private const val STATE_COMPETITION_URL = "alkamel_state_competition_url"
        private const val STATE_COMPETITION_DRAFT = "alkamel_state_competition_draft"
        private val VALID_PAGE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{1,32}$")
    }
    private val smsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ContestSmsHelper.ACTION_CONTEST_SMS_SENT) return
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
    }'''
    text = replace_once(
        text,
        '    private val allowedHosts = setOf("k.com", "30.30.30.30", "30.10.10.10", "10.10.10.10")',
        fields_block,
        "allowedHosts",
    )

    # 1b. Prevent duplicate launcher activity instance from resetting open screen
    text = replace_once(
        text,
        '    override fun onCreate(savedInstanceState: Bundle?) {\n        super.onCreate(savedInstanceState)',
        '    override fun onCreate(savedInstanceState: Bundle?) {\n'
        '        super.onCreate(savedInstanceState)\n'
        '        if (!isTaskRoot &&\n'
        '            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true &&\n'
        '            intent.action == Intent.ACTION_MAIN\n'
        '        ) {\n'
        '            finish()\n'
        '            return\n'
        '        }',
        "onCreate launcher task guard",
    )

    # 2. DownloadListener + third-party cookies on primary WebView
    text = replace_once(
        text,
        '            addJavascriptInterface(Bridge(), "AndroidBridge")',
        '            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)\n'
        '            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->\n'
        '                handleWebDownload(url, userAgent, contentDisposition, mimetype, this.url)\n'
        '            }\n'
        '            addJavascriptInterface(Bridge(), "AndroidBridge")',
        "primary WebView DownloadListener",
    )

    # 3. Route http(s)://k.net/Card.html and /competition.html to native overlays
    text = replace_once(
        text,
        '                    if (uri.host == "appassets.androidplatform.net" && uri.scheme == "https") return false\n'
        '                    if (uri.scheme == "http" && uri.host in allowedHosts) return false',
        '                    if (uri.host == "appassets.androidplatform.net" && uri.scheme == "https") return false\n'
        '                    if ((uri.scheme == "http" || uri.scheme == "https") &&\n'
        '                        uri.host?.lowercase() in setOf("k.net", "www.k.net") &&\n'
        '                        uri.path?.equals("/Card.html", ignoreCase = true) == true) {\n'
        '                        runOnUiThread {\n'
        '                            if (::cardPurchaseOverlay.isInitialized) {\n'
        '                                closeAllOverlays(except = "card")\n'
        '                                cardPurchaseOverlay.open(uri.toString())\n'
        '                            }\n'
        '                        }\n'
        '                        return true\n'
        '                    }\n'
        '                    if ((uri.scheme == "http" || uri.scheme == "https") &&\n'
        '                        uri.host?.lowercase() in setOf("k.net", "www.k.net") &&\n'
        '                        uri.path?.equals("/competition.html", ignoreCase = true) == true) {\n'
        '                        runOnUiThread {\n'
        '                            if (::competitionOverlay.isInitialized) {\n'
        '                                closeAllOverlays(except = "competition")\n'
        '                                competitionOverlay.open(uri.toString())\n'
        '                            }\n'
        '                        }\n'
        '                        return true\n'
        '                    }\n'
        '                    if (uri.scheme == "http" && uri.host in allowedHosts) return false',
        "shouldOverrideUrlLoading Card.html and competition.html routes",
    )

    # 3b. Harden onPageStarted, onPageCommitVisible, and onPageFinished for bridge + active-page recovery
    page_callbacks_old = '''                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    // Keep the native JavaScript bridge limited to bundled application pages.
                    // The bundled home is loaded with loadDataWithBaseURL and some
                    // WebView versions report its document URL as data:. Keep the native
                    // bridge attached for that embedded home document; remote service pages
                    // still have the bridge removed.
                    if (urlIsLocal(url) || url?.startsWith("data:") == true) {
                        view?.addJavascriptInterface(Bridge(), "AndroidBridge")
                    } else {
                        view?.removeJavascriptInterface("AndroidBridge")
                    }
                    // Avoid flashing the full-screen loader for quick local page transitions.
                    if (urlIsLocal(url) || url?.startsWith("http://30.") == true || url?.startsWith("http://10.") == true) {
                        showLoading(false)
                    } else {
                        showLoading(true)
                    }
                    Log.i("AlkamelNet", "Page started: $url")
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    showLoading(false)
                    hideError()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    showLoading(false)
                    Log.i("AlkamelNet", "Page finished: $url")
                    if (url == homeUrl || url?.startsWith(homeUrl) == true) {
                        val returnPage = pendingPageAfterHome
                        pendingPageAfterHome = null
                        if (returnPage == "live" || returnPage == "rest") {
                            view?.evaluateJavascript("if(typeof showPage==='function')showPage('$returnPage');", null)
                        }
                        view?.evaluateJavascript("document.documentElement && document.body ? document.body.innerText.length : 0") { value ->
                            val hasContent = value != null && value != "null" && value != "0" && value != "\\"\\""
                            if (!hasContent) loadHomeFallback("الصفحة الرئيسية فارغة")
                        }
                    }
                }'''
    page_callbacks_new = '''                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedWebUrl = url
                    }
                    // Keep the native JavaScript bridge limited to bundled application pages.
                    // The bundled home is loaded with loadDataWithBaseURL and some
                    // WebView versions report its document URL as data:. Keep the native
                    // bridge attached for that embedded home document; remote service pages
                    // still have the bridge removed.
                    if (urlIsLocal(url) || url?.startsWith("data:") == true) {
                        view?.addJavascriptInterface(Bridge(), "AndroidBridge")
                    } else if (!url.isNullOrBlank() && url != "about:blank") {
                        view?.removeJavascriptInterface("AndroidBridge")
                    }
                    // Avoid flashing the full-screen loader for quick local or LAN page transitions.
                    if (urlIsLocal(url) || url?.startsWith("data:") == true || url?.startsWith("http://30.") == true || url?.startsWith("http://10.") == true) {
                        showLoading(false)
                    } else if (!hasLoadedContent) {
                        showLoading(true)
                    }
                    Log.i("AlkamelNet", "Page started: $url")
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    hasLoadedContent = true
                    showLoading(false)
                    hideError()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    hasLoadedContent = true
                    showLoading(false)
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
                        view?.evaluateJavascript(
                            "(function(){return (document.documentElement&&document.body&&document.body.innerText.length>0)?(typeof window.AndroidBridge==='object'?'ok':'no-bridge'):'empty';})()"
                        ) { value ->
                            val clean = value.orEmpty()
                            if (clean.contains("empty")) {
                                loadHomeFallback("الصفحة الرئيسية فارغة")
                            } else if (clean.contains("no-bridge") && !bridgeRecoveryAttempted) {
                                bridgeRecoveryAttempted = true
                                pendingPageAfterHome = returnPage ?: currentPageId.takeIf { it != "home" }
                                runOnUiThread {
                                    if (!isFinishing && !isDestroyed) loadHome()
                                }
                            } else if (clean.contains("ok")) {
                                bridgeRecoveryAttempted = false
                            }
                        }
                    }
                }'''
    text = replace_once(text, page_callbacks_old, page_callbacks_new, "onPageStarted..onPageFinished")

    # 4. Attach overlays, download helper, download banner, and SMS receiver in onCreate
    text = replace_once(
        text,
        '        root.addView(web, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(loading, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))\n'
        '        errorPanel.visibility = View.GONE\n'
        '        setContentView(root)',
        '        downloadHelper = DirectDownloadHelper(this) { event -> handleDownloadEvent(event) }\n'
        '        cardPurchaseOverlay = CardPurchaseOverlay(\n'
        '            activity = this,\n'
        '            onDownloadRequested = { request -> handleDirectDownloadRequest(request) },\n'
        '            onClosed = { restoreMainWebInteraction() }\n'
        '        )\n'
        '        hdPlayerOverlay = HdPlayerOverlay(\n'
        '            activity = this,\n'
        '            onExternalPlayerRequested = { url, pkg -> launchExternalPlayer(url, pkg) },\n'
        '            onClosed = { restoreMainWebInteraction() }\n'
        '        )\n'
        '        competitionOverlay = CompetitionOverlay(\n'
        '            activity = this,\n'
        '            onDownloadRequested = { request -> handleDirectDownloadRequest(request) },\n'
        '            onSendContestSms = { digits -> handleContestSmsFromUi(digits) },\n'
        '            onClosed = { restoreMainWebInteraction() }\n'
        '        )\n'
        '        downloadBanner = buildDownloadBanner()\n'
        '        root.addView(web, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(loading, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(cardPurchaseOverlay.rootView, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(competitionOverlay.rootView, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(hdPlayerOverlay.rootView, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(\n'
        '            downloadBanner,\n'
        '            FrameLayout.LayoutParams(\n'
        '                FrameLayout.LayoutParams.MATCH_PARENT,\n'
        '                FrameLayout.LayoutParams.WRAP_CONTENT,\n'
        '                Gravity.BOTTOM\n'
        '            ).apply {\n'
        '                val margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics).toInt()\n'
        '                setMargins(margin, margin, margin, margin)\n'
        '            }\n'
        '        )\n'
        '        errorPanel.visibility = View.GONE\n'
        '        downloadBanner.visibility = View.GONE\n'
        '        setContentView(root)\n'
        '        registerSmsSentReceiver()',
        "onCreate overlay attachment",
    )

    # 4b. Restore active section/URL/overlay across Activity recreation in onCreate
    oncreate_tail_old = '''        // Never restore a WebView history snapshot after Activity/process recreation.
        // Such snapshots can point to expired LAN service sessions and leave the UI
        // visible but unresponsive. Always rebuild the bundled home document instead.
        verifyPrivateNetworkAccess { loadHome() }
    }'''
    oncreate_tail_new = '''        if (savedInstanceState != null) {
            currentPageId = savedInstanceState.getString(STATE_ACTIVE_PAGE, "home").orEmpty().ifBlank { "home" }
            val savedUrl = savedInstanceState.getString(STATE_ACTIVE_URL).orEmpty()
            val savedCardOpen = savedInstanceState.getBoolean(STATE_CARD_OPEN, false)
            val savedCardUrl = savedInstanceState.getString(STATE_CARD_URL).orEmpty().ifBlank { CardPurchaseOverlay.CARD_PURCHASE_URL }
            val savedHdOpen = savedInstanceState.getBoolean(STATE_HD_OPEN, false)
            val savedHdVolume = savedInstanceState.getInt(STATE_HD_VOLUME, 100)
            val savedCompetitionOpen = savedInstanceState.getBoolean(STATE_COMPETITION_OPEN, false)
            val savedCompetitionUrl = savedInstanceState.getString(STATE_COMPETITION_URL).orEmpty().ifBlank { CompetitionOverlay.COMPETITION_URL }
            val savedCompetitionDraft = savedInstanceState.getString(STATE_COMPETITION_DRAFT).orEmpty()
            verifyPrivateNetworkAccess(showLoader = false)
            if (isExternalServiceUrl(savedUrl)) {
                lastLoadedWebUrl = savedUrl
                if (urlIsLocal(savedUrl)) {
                    web.addJavascriptInterface(Bridge(), "AndroidBridge")
                }
                val restored = runCatching { web.restoreState(savedInstanceState)?.currentItem != null }.getOrDefault(false)
                if (!restored || web.url.isNullOrBlank()) {
                    web.loadUrl(savedUrl)
                }
                showLoading(false)
                hideError()
            } else {
                pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                loadHome()
            }
            when {
                savedHdOpen -> hdPlayerOverlay.open(HdPlayerOverlay.HD_STREAM_URL, savedHdVolume)
                savedCompetitionOpen -> competitionOverlay.open(savedCompetitionUrl, savedCompetitionDraft)
                savedCardOpen -> cardPurchaseOverlay.open(savedCardUrl)
            }
        } else {
            verifyPrivateNetworkAccess(showLoader = true) { loadHome() }
        }
    }'''
    text = replace_once(text, oncreate_tail_old, oncreate_tail_new, "onCreate state restoration")

    # 4c. Network guard reconnection, verifyPrivateNetworkAccess, loadHome, showLoading timeout, and wifiScanPermissionRequest fix
    network_block_old = '''                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                hideError()
                                loadHome()
                                val prefs = getSharedPreferences("alkamel_app_setup", MODE_PRIVATE)
                                if (prefs.getBoolean("background_enabled", false)) ensureBackgroundService()
                                Toast.makeText(this, "تم استعادة الاتصال بشبكة الكامل.", Toast.LENGTH_SHORT).show()
                            }
                        }'''
    network_block_new = '''                        mainHandler.post {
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
                        }'''
    text = replace_once(text, network_block_old, network_block_new, "networkGuard reconnect")
    text = replace_once(
        text,
        '                            stopVoiceRoom()\n                            stopLanChat()\n                            commandWeb?.stopLoading()',
        '                            stopVoiceRoom()\n                            stopLanChat()\n                            if (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) {\n                                hdPlayerOverlay.onPause()\n                            }\n                            commandWeb?.stopLoading()',
        "networkGuard pause HD on disconnect",
    )

    verify_load_old = '''    private fun verifyPrivateNetworkAccess(onAllowed: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        showLoading(true)
        errorPanel.visibility = View.GONE
        startNetworkAccessGuard()
        io.execute {
            val reachable = isPrivateNetworkReachable()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showLoading(false)
                if (reachable) {
                    networkAccessBlocked = false
                    networkFailureCount = 0
                    networkSuccessCount = 0
                    hideError()
                    onAllowed?.invoke()
                } else {
                    networkAccessBlocked = true
                    stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))
                    showError("هذا التطبيق مخصص لمشتركي شبكة الكامل. اتصل بشبكة الكامل ثم أعد المحاولة.")
                }
            }
        }
    }

    private fun loadHome() {
        try {
            showErrorHidden()
            showLoading(true)
            // Load the bundled HTML directly as the primary route. This avoids
            // depending on WebViewAssetLoader for the first document, which can
            // otherwise leave older WebView implementations on a blank screen.
            localFallbackAttempted = true
            // Reattach before every local home load so returning from external
            // lounge/live pages never leaves the JavaScript bridge unavailable.
            web.addJavascriptInterface(Bridge(), "AndroidBridge")
            val html = assets.open("home.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            web.loadDataWithBaseURL(homeUrl, html, "text/html", "UTF-8", null)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Embedded home load failed; trying asset URL", e)
            try {
                localFallbackAttempted = false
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
        runOnUiThread { loading.visibility = if (show) View.VISIBLE else View.GONE }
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
            errorPanel.findViewWithTag<TextView>("error_text")?.text = message
            errorPanel.visibility = View.VISIBLE
        }
    }

    private val wifiScanPermissionRequest = 7413'''
    verify_load_new = '''    private fun verifyPrivateNetworkAccess(showLoader: Boolean = !hasLoadedContent, onAllowed: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        if (showLoader) showLoading(true)
        errorPanel.visibility = View.GONE
        startNetworkAccessGuard()
        io.execute {
            val reachable = isPrivateNetworkReachable()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (showLoader) showLoading(false)
                if (reachable) {
                    networkAccessBlocked = false
                    networkFailureCount = 0
                    networkSuccessCount = 0
                    hideError()
                    onAllowed?.invoke()
                } else {
                    networkAccessBlocked = true
                    stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))
                    showError("هذا التطبيق مخصص لمشتركي شبكة الكامل. اتصل بشبكة الكامل ثم أعد المحاولة.")
                }
            }
        }
    }

    private fun loadHome() {
        try {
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
            web.addJavascriptInterface(Bridge(), "AndroidBridge")
            val html = assets.open("home.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            lastLoadedWebUrl = homeUrl
            web.loadDataWithBaseURL(homeUrl, html, "text/html", "UTF-8", null)
            web.requestFocus()
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Embedded home load failed; trying asset URL", e)
            try {
                localFallbackAttempted = false
                web.addJavascriptInterface(Bridge(), "AndroidBridge")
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

    private val wifiScanPermissionRequest = 7414'''
    text = replace_once(text, verify_load_old, verify_load_new, "verifyPrivateNetworkAccess..wifiScanPermissionRequest")

    # 5. Permission results for storage (<= Android 9) and SMS
    perm_addition = '''        if (requestCode == storagePermissionRequest) {
            val pending = pendingDownloadRequest
            pendingDownloadRequest = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (pending != null) downloadHelper.startHttpDownload(pending)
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
        if (requestCode == voicePermissionRequest) {'''
    text = replace_once(
        text,
        '        if (requestCode == voicePermissionRequest) {',
        perm_addition,
        "onRequestPermissionsResult",
    )

    # 5b. Harden Bridge openUrl / openHd / home + add onActivePageChanged
    bridge_nav_old = '''        @JavascriptInterface
        fun openUrl(url: String) {
            runOnUiThread {
                val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return@runOnUiThread
                if (uri.scheme == "http" && uri.host in allowedHosts) {
                    pendingPageAfterHome = when {
                        url.startsWith("http://30.30.30.30:8080/tv/") ||
                            url.startsWith("http://30.10.10.10:88/") -> "live"
                        url.startsWith("http://30.30.30.30:8096/") ||
                            url.startsWith("http://30.10.10.10/") -> "rest"
                        else -> null
                    }
                    web.loadUrl(url)
                } else Toast.makeText(this@MainActivity, "الرابط غير مسموح به داخل التطبيق", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface fun openHd() { runOnUiThread { pendingPageAfterHome = "live"; web.loadUrl("https://appassets.androidplatform.net/assets/hd/index.html") } }
        @JavascriptInterface fun home() { runOnUiThread { if (web.url != homeUrl) loadHome() } }'''
    bridge_nav_new = '''        @JavascriptInterface
        fun onActivePageChanged(pageId: String) {
            val clean = pageId.trim()
            if (VALID_PAGE_ID_REGEX.matches(clean)) {
                currentPageId = clean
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
                            url.startsWith("http://30.10.10.10/") -> "rest"
                        else -> null
                    }
                    lastLoadedWebUrl = url
                    web.stopLoading()
                    web.loadUrl(url)
                } else Toast.makeText(this@MainActivity, "الرابط غير مسموح به داخل التطبيق", Toast.LENGTH_SHORT).show()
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
        fun openCompetition() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::competitionOverlay.isInitialized) {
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
        }'''
    text = replace_once(text, bridge_nav_old, bridge_nav_new, "Bridge navigation methods")

    # 6. Bridge methods (openCardPurchase + sendContestSms)
    bridge_addition = '''        @JavascriptInterface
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
        fun externalPlayer(url: String, packageName: String) {'''
    text = replace_once(
        text,
        '        @JavascriptInterface\n        fun externalPlayer(url: String, packageName: String) {',
        bridge_addition,
        "Bridge methods",
    )

    # 7. Helper methods + overlay back handling before onBackPressed
    helpers_and_back = '''    private fun hasAnyOverlayVisible(): Boolean =
        (::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.isVisible()) ||
            (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) ||
            (::competitionOverlay.isInitialized && competitionOverlay.isVisible())

    private fun closeAllOverlays(except: String? = null) {
        if (except != "card" && ::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.isVisible()) {
            cardPurchaseOverlay.close()
        }
        if (except != "hd" && ::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) {
            hdPlayerOverlay.close()
        }
        if (except != "competition" && ::competitionOverlay.isInitialized && competitionOverlay.isVisible()) {
            competitionOverlay.close()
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
            val cur = web.url.orEmpty()
            val isHome = cur == homeUrl || cur.startsWith(homeUrl) || cur.startsWith("data:")
            if (isHome) {
                web.evaluateJavascript(
                    "(function(){try{if(typeof window.dismissTransientUi==='function')window.dismissTransientUi();return (typeof window.AndroidBridge==='object'&&typeof window.showPage==='function')?'ok':'reload';}catch(e){return 'reload';}})()"
                ) { res ->
                    if (res == null || res.contains("reload")) {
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
                requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), smsPermissionRequest)
            } else {
                dispatchContestSms(digits)
            }
        }
    }

    private fun launchExternalPlayer(url: String, packageName: String) {
        runOnUiThread {
            if (url != "http://10.10.10.10:8888/live/index.m3u8" ||
                packageName !in setOf("org.videolan.vlc", "com.mxtech.videoplayer.ad")) {
                Toast.makeText(this@MainActivity, "طلب تشغيل غير مسموح به", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(url), "application/vnd.apple.mpegurl")
                    setPackage(packageName)
                }
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this@MainActivity, "المشغل المطلوب غير مثبت على الجهاز", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Log.e("AlkamelNet", "External player launch failed", e)
                Toast.makeText(this@MainActivity, "تعذر فتح المشغل الخارجي", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun registerSmsSentReceiver() {
        if (smsSentReceiverRegistered) return
        val filter = IntentFilter(ContestSmsHelper.ACTION_CONTEST_SMS_SENT)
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

    private fun handleWebDownload(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        referer: String?
    ) {
        showLoading(false)
        val cleanUrl = url?.trim().orEmpty()
        if (cleanUrl.isEmpty()) return
        if (cleanUrl.startsWith("data:", ignoreCase = true)) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "يلزم منح إذن التخزين أولاً لحفظ الملفات", Toast.LENGTH_LONG).show()
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), storagePermissionRequest)
                return
            }
            requestDownloadNotificationsIfNeeded()
            val headerMime = cleanUrl.substringAfter("data:").substringBefore(';').substringBefore(',')
            downloadHelper.startBase64Download(cleanUrl, null, headerMime.ifBlank { mimeType })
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
                userAgent = userAgent,
                contentDisposition = contentDisposition,
                mimeType = mimeType,
                referer = referer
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
                requestPermissions(
                    arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    storagePermissionRequest
                )
                return@runOnUiThread
            }
            downloadHelper.startHttpDownload(request)
        }
    }

    private fun requestDownloadNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !askedDownloadNotificationPermission &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askedDownloadNotificationPermission = true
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
                showDownloadCompletedBanner(event.fileName, event.uri, event.mimeType)
            }
            is DirectDownloadHelper.DownloadEvent.Failed -> {
                Toast.makeText(this, "فشل التنزيل (${event.fileName}): ${event.reason}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun buildDownloadBanner(): LinearLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(Color.rgb(11, 45, 74))
            setStroke(dp(1), Color.rgb(32, 214, 156))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            background = bg
            elevation = dp(8).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))

            val title = TextView(this@MainActivity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
            }
            downloadBannerTitle = title

            val openBtn = Button(this@MainActivity).apply {
                text = "فتح الملف"
                setTextColor(Color.rgb(4, 25, 42))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(12), dp(4), dp(12), dp(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.rgb(36, 210, 160))
                }
            }
            downloadBannerOpenBtn = openBtn

            val dismissBtn = Button(this@MainActivity).apply {
                text = "✕"
                contentDescription = "إغلاق إشعار التنزيل"
                setTextColor(Color.rgb(200, 224, 240))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isAllCaps = false
                minHeight = dp(48)
                minWidth = dp(44)
                setBackgroundColor(Color.TRANSPARENT)
                setOnClickListener {
                    mainHandler.removeCallbacks(hideBannerRunnable)
                    visibility = View.GONE
                }
            }

            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            addView(openBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(dismissBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
    }

    private fun showDownloadCompletedBanner(fileName: String, uri: Uri, mimeType: String) {
        if (!::downloadBanner.isInitialized) return
        downloadBannerTitle?.text = "✓ اكتمل التنزيل: $fileName"
        downloadBannerOpenBtn?.setOnClickListener {
            mainHandler.removeCallbacks(hideBannerRunnable)
            downloadBanner.visibility = View.GONE
            openDownloadedFile(uri, mimeType)
        }
        downloadBanner.visibility = View.VISIBLE
        downloadBanner.bringToFront()
        mainHandler.removeCallbacks(hideBannerRunnable)
        mainHandler.postDelayed(hideBannerRunnable, 9000L)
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

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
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
            hideError()
            pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
            loadHome()
            return
        }
        if (!::web.isInitialized) {
            super.onBackPressed()
            return
        }
        val currentUrl = web.url.orEmpty()
        val effectiveUrl = currentUrl.ifBlank { lastLoadedWebUrl }
        val returnPage = when {
            effectiveUrl.startsWith("http://30.30.30.30:8080/tv/") ||
                effectiveUrl.startsWith("http://30.10.10.10:88/") ||
                effectiveUrl.startsWith("https://appassets.androidplatform.net/assets/hd/") -> "live"
            effectiveUrl.startsWith("http://30.30.30.30:8096/") ||
                effectiveUrl.startsWith("http://30.10.10.10/") -> "rest"
            effectiveUrl.isNotBlank() && !urlIsLocal(effectiveUrl) && !effectiveUrl.startsWith("data:") ->
                currentPageId.takeIf { VALID_PAGE_ID_REGEX.matches(it) } ?: "home"
            else -> null
        }
        if (returnPage != null) {
            pendingPageAfterHome = returnPage
            loadHome()
            return
        }

        // Always delegate portal navigation to the page-level back handler.
        // This keeps support sub-pages inside the support menu even when the
        // WebView is serving the bundled page through its data/local fallback URL.
        web.evaluateJavascript(
            "(function(){try{if(typeof window.AndroidBridge!=='object'||typeof window.appBack!=='function')return 'reload';window.appBack();return 'handled';}catch(e){return 'reload';}})()"
        ) { result ->
            if (result == null || result.contains("reload")) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        pendingPageAfterHome = "home"
                        loadHome()
                    }
                }
            }
        }
    }'''
    onback_old = '''    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (!::web.isInitialized) {
            super.onBackPressed()
            return
        }
        val currentUrl = web.url.orEmpty()
        val returnPage = when {
            currentUrl.startsWith("http://30.30.30.30:8080/tv/") ||
                currentUrl.startsWith("http://30.10.10.10:88/") ||
                currentUrl.startsWith("https://appassets.androidplatform.net/assets/hd/") -> "live"
            currentUrl.startsWith("http://30.30.30.30:8096/") ||
                currentUrl.startsWith("http://30.10.10.10/") -> "rest"
            else -> null
        }
        if (returnPage != null) {
            pendingPageAfterHome = returnPage
            loadHome()
            return
        }

        // Always delegate portal navigation to the page-level back handler.
        // This keeps support sub-pages inside the support menu even when the
        // WebView is serving the bundled page through its data/local fallback URL.
        web.evaluateJavascript(
            "if(typeof window.appBack==='function'){window.appBack();'handled';}else{'reload';}"
        ) { result ->
            if (result == null || result.contains("reload")) {
                runOnUiThread { if (!isFinishing && !isDestroyed) loadHome() }
            }
        }
    }'''
    text = replace_once(
        text,
        onback_old,
        helpers_and_back,
        "onBackPressed",
    )

    # 8. Lifecycle hooks (non-resetting onResume, recoverHomeAfterResume, onPause, onSaveInstanceState, onDestroy)
    resume_and_save_old = '''    override fun onResume() {
        super.onResume()
        appInForeground = true
        if (::web.isInitialized) {
            web.onResume()
            web.resumeTimers()
            val pausedFor = if (backgroundedAtMs > 0L) System.currentTimeMillis() - backgroundedAtMs else 0L
            val current = web.url.orEmpty()
            if (pausedFor >= 2500L) {
                // Always return to the main menu after the app has been backgrounded.
                // Reusing a previously opened service page can leave WebView with stale
                // sockets and broken click handlers, so do not reload or restore that page.
                Log.i("AlkamelNet", "Returning to main menu after background pause (${pausedFor}ms)")
                pendingPageAfterHome = null
                verifyPrivateNetworkAccess {
                    if (isExternalServiceUrl(current) || (!current.startsWith(homeUrl) && !current.startsWith("data:"))) {
                        loadHome()
                    } else {
                        recoverHomeAfterResume()
                    }
                }
                // The hidden portal WebView can also keep stale sockets/cookies after resume.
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
            backgroundedAtMs = 0L
        }
        commandWeb?.onResume()
        if (requestNotificationsOnResume) {
            requestNotificationsOnResume = false
            requestNotificationPermission()
        }
    }

    /**
     * Verify that the home page JavaScript and click-navigation functions are alive
     * after returning from background. Recover a broken WebView instead of leaving
     * the user with an interface that looks active but ignores every section tap.
     */
    private fun recoverHomeAfterResume() {
        val token = ++resumeRecoveryToken
        var callbackReceived = false
        web.evaluateJavascript(
            "(function(){try{return document.body && typeof showPage==='function' && document.querySelector('.page') ? 'ok' : 'broken';}catch(e){return 'broken';}})()"
        ) { result ->
            if (token != resumeRecoveryToken || isFinishing || isDestroyed) return@evaluateJavascript
            callbackReceived = true
            if (result?.contains("ok") == true) {
                showLoading(false)
                hideError()
                web.evaluateJavascript(
                    "if(typeof showPage==='function')showPage('home');window.dispatchEvent(new Event('focus'));if(typeof window.appOnResume==='function')window.appOnResume();",
                    null
                )
                Log.i("AlkamelNet", "Home WebView passed resume health check")
            } else {
                Log.w("AlkamelNet", "Home WebView failed resume health check; reloading home")
                loadHome()
            }
        }
        mainHandler.postDelayed({
            if (token == resumeRecoveryToken && !callbackReceived) {
                if (!isFinishing && !isDestroyed) {
                    Log.e("AlkamelNet", "Home WebView did not answer resume health check; recreating Activity")
                    recreate()
                }
            }
        }, 3500L)
    }

    private fun isExternalServiceUrl(url: String): Boolean =
        url.startsWith("http://30.30.30.30:8096/") ||
        url.startsWith("http://30.10.10.10/") ||
        url.startsWith("http://30.30.30.30:8080/tv/") ||
        url.startsWith("http://30.10.10.10:88/") ||
        url.startsWith("https://appassets.androidplatform.net/assets/hd/")

    override fun onPause() {
        appInForeground = false
        backgroundedAtMs = System.currentTimeMillis()
        if (::web.isInitialized) web.onPause()
        commandWeb?.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::web.isInitialized) web.saveState(outState)
        super.onSaveInstanceState(outState)
    }'''
    resume_and_save_new = '''    override fun onResume() {
        super.onResume()
        appInForeground = true
        if (::web.isInitialized) {
            web.onResume()
            web.resumeTimers()
            if (hasLoadedContent) {
                showLoading(false)
            }
            val pausedFor = if (backgroundedAtMs > 0L) System.currentTimeMillis() - backgroundedAtMs else 0L
            val current = web.url.orEmpty()
            val overlayOpen = hasAnyOverlayVisible()
            if (pausedFor >= 2500L && !overlayOpen) {
                // Preserve the active section or external service on resume instead of
                // forcing navigation back to the home page.
                verifyPrivateNetworkAccess(showLoader = false) {
                    if (isExternalServiceUrl(current)) {
                        showLoading(false)
                        hideError()
                    } else if (current.startsWith(homeUrl) || current.startsWith("data:")) {
                        recoverHomeAfterResume()
                    } else if (current.isBlank() || current == "about:blank") {
                        val fallbackUrl = lastLoadedWebUrl
                        if (isExternalServiceUrl(fallbackUrl)) {
                            if (urlIsLocal(fallbackUrl)) web.addJavascriptInterface(Bridge(), "AndroidBridge")
                            web.loadUrl(fallbackUrl)
                        } else {
                            pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                            loadHome()
                        }
                    } else {
                        showLoading(false)
                        hideError()
                    }
                }
                // The hidden portal WebView can also keep stale sockets/cookies after resume.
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
            } else if (!overlayOpen && !networkAccessBlocked) {
                hideError()
            }
            backgroundedAtMs = 0L
        }
        commandWeb?.onResume()
        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onResume()
        if (::competitionOverlay.isInitialized) competitionOverlay.onResume()
        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.onResume()
        if (requestNotificationsOnResume) {
            requestNotificationsOnResume = false
            requestNotificationPermission()
        }
    }

    /**
     * Verify that the home page JavaScript and click-navigation functions are alive
     * after returning from background without resetting the currently active section.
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
                hideError()
                web.evaluateJavascript(
                    "window.dispatchEvent(new Event('focus'));if(typeof window.appOnResume==='function')window.appOnResume();",
                    null
                )
                Log.i("AlkamelNet", "Home WebView passed resume health check")
            } else {
                Log.w("AlkamelNet", "Home WebView failed resume health check ($result); reloading active section: $currentPageId")
                pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                loadHome()
            }
        }
        mainHandler.postDelayed({
            if (token == resumeRecoveryToken && !callbackReceived) {
                if (!isFinishing && !isDestroyed) {
                    Log.e("AlkamelNet", "Home WebView did not answer resume health check; reloading active section")
                    pendingPageAfterHome = currentPageId.takeIf { it != "home" && VALID_PAGE_ID_REGEX.matches(it) }
                    loadHome()
                }
            }
        }, 4500L)
    }

    private fun isExternalServiceUrl(url: String): Boolean =
        url.startsWith("http://30.30.30.30:8096/") ||
        url.startsWith("http://30.10.10.10/") ||
        url.startsWith("http://30.30.30.30:8080/tv/") ||
        url.startsWith("http://30.10.10.10:88/") ||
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
        }
        val competitionOpen = ::competitionOverlay.isInitialized && competitionOverlay.isVisible()
        outState.putBoolean(STATE_COMPETITION_OPEN, competitionOpen)
        if (competitionOpen) {
            outState.putString(STATE_COMPETITION_URL, competitionOverlay.currentUrl())
            outState.putString(STATE_COMPETITION_DRAFT, competitionOverlay.currentDraftDigits())
        }
        if (::web.isInitialized) web.saveState(outState)
        super.onSaveInstanceState(outState)
    }'''
    text = replace_once(text, resume_and_save_old, resume_and_save_new, "onResume..onSaveInstanceState")

    text = replace_once(
        text,
        '    override fun onDestroy() {\n        // Keep LAN workers alive when Android backgrounds/recreates the Activity.',
        '    override fun onDestroy() {\n'
        '        mainHandler.removeCallbacks(hideBannerRunnable)\n'
        '        mainHandler.removeCallbacks(loadingSafetyRunnable)\n'
        '        if (smsSentReceiverRegistered) {\n'
        '            runCatching { unregisterReceiver(smsSentReceiver) }\n'
        '            smsSentReceiverRegistered = false\n'
        '        }\n'
        '        // Keep LAN workers alive when Android backgrounds/recreates the Activity.',
        "onDestroy top",
    )
    text = replace_once(
        text,
        '            stopLanChat()\n            io.shutdownNow()',
        '            stopLanChat()\n            if (::downloadHelper.isInitialized) downloadHelper.shutdown()\n            io.shutdownNow()',
        "onDestroy downloadHelper shutdown",
    )
    text = replace_once(
        text,
        '        if (::web.isInitialized) {\n            web.removeJavascriptInterface("AndroidBridge")',
        '        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.destroy()\n'
        '        if (::competitionOverlay.isInitialized) competitionOverlay.destroy()\n'
        '        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.destroy()\n'
        '        if (::web.isInitialized) {\n            web.removeJavascriptInterface("AndroidBridge")',
        "onDestroy overlays",
    )

    kt_path.write_text(text, encoding="utf-8")


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit("Usage: merge_alkamel_updates.py <source_root> <project_dir>")
    src_root = pathlib.Path(sys.argv[1]).resolve()
    project_dir = pathlib.Path(sys.argv[2]).resolve()
    src_main = src_root / "app/src/main"
    dst_main = project_dir / "app/src/main"

    copy_support_files(src_main, dst_main)
    patch_manifest(dst_main / "AndroidManifest.xml")
    patch_main_activity(dst_main / "java/com/alkamel/network/MainActivity.kt")
    print("PASS - merged Card Purchase WebView, Direct Downloads, and Contest SMS into target project")


if __name__ == "__main__":
    main()
