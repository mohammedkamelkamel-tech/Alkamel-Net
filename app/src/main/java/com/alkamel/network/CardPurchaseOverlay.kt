package com.alkamel.network

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

class CardPurchaseOverlay(
    private val activity: Activity,
    private val onDownloadRequested: (DirectDownloadHelper.Request) -> Unit,
    private val onClosed: () -> Unit
) {

    companion object {
        const val CARD_PURCHASE_URL = "http://k.net/Card.html"
        private val INTERNAL_HOSTS = setOf(
            "k.net", "www.k.net",
            "k.com", "www.k.com",
            "30.30.30.30", "30.10.10.10", "10.10.10.10"
        )
        private val KNOWN_WALLET_PACKAGES = mapOf(
            "jaib" to listOf("com.ahd.jaib", "com.jaib.wallet", "com.jaib.app"),
            "jawali" to listOf("com.weys.jawali", "com.jawali.wallet", "com.jawali.app"),
            "jawaly" to listOf("com.weys.jawali", "com.jawali.wallet", "com.jawali.app"),
            "floosak" to listOf("com.floosak.app", "com.floosak.wallet", "com.qcb.floosak"),
            "onecash" to listOf("com.onecash.yemen", "com.onecash.app", "com.onecash.wallet"),
            "kuraimi" to listOf("com.kuraimi.mfloos", "com.alkuraimi.jawwali", "com.kuraimi.wallet"),
            "mfloos" to listOf("com.kuraimi.mfloos", "com.mfloos.app"),
            "cash" to listOf("com.tamkeen.cash", "com.cash.wallet"),
            "mobilemoney" to listOf("com.cacbank.mobilemoney", "com.mobilemoney.yemen"),
            "sabacash" to listOf("com.sabacash.app", "com.sabacash.wallet"),
            "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b")
        )
    }

    val rootView: LinearLayout
    private val backButton: Button
    private val titleView: TextView
    private val progressBar: ProgressBar
    private val loadingOverlay: LinearLayout
    private val errorOverlay: LinearLayout
    private val errorDetailView: TextView
    private val webContainer: FrameLayout
    private var cardWeb: WebView? = null
    private var lastLoadedUrl: String = CARD_PURCHASE_URL
    private var hadMainFrameError = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideLoadingTimeout = Runnable {
        loadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
    }

    init {
        rootView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(6, 19, 38))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(7, 27, 55))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minimumHeight = dp(56)
        }

        backButton = Button(activity).apply {
            text = "→ رجوع"
            contentDescription = "العودة من خطوات شراء الكروت"
            setTextColor(Color.rgb(214, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { handleBack() }
        }

        titleView = TextView(activity).apply {
            text = "خطوات شراء الكروت"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(8), 0, dp(8), 0)
        }

        val reloadButton = Button(activity).apply {
            text = "↻"
            contentDescription = "تحديث صفحة خطوات شراء الكروت"
            setTextColor(Color.rgb(124, 236, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.rgb(16, 44, 75), Color.rgb(42, 134, 178), dp(12))
            setOnClickListener { reloadCurrentPage() }
        }

        val closeButton = Button(activity).apply {
            text = "✕"
            contentDescription = "إغلاق والعودة لواجهة التطبيق"
            setTextColor(Color.rgb(255, 200, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.rgb(58, 24, 42), Color.rgb(166, 74, 102), dp(12))
            setOnClickListener { close() }
        }

        topBar.addView(
            backButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        topBar.addView(
            titleView,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        topBar.addView(
            reloadButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        )
        topBar.addView(
            closeButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val divider = View(activity).apply {
            setBackgroundColor(Color.argb(120, 18, 188, 232))
        }

        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }

        webContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.rgb(6, 19, 38))
        }

        loadingOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(225, 6, 19, 38))
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = View.GONE
            addView(ProgressBar(activity))
            addView(TextView(activity).apply {
                text = "جاري تحميل صفحة خطوات شراء الكروت…"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, 0)
            })
        }

        errorDetailView = TextView(activity).apply {
            text = "تعذر الاتصال بالرابط http://k.net/Card.html.\nتأكد من اتصالك بشبكة الكامل ثم أعد المحاولة."
            setTextColor(Color.rgb(198, 218, 236))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(18))
        }

        errorOverlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(6, 19, 38))
            setPadding(dp(28), dp(28), dp(28), dp(28))
            visibility = View.GONE
            addView(TextView(activity).apply {
                text = "تعذر تحميل خطوات شراء الكروت"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            })
            addView(errorDetailView)
            val actions = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val retryBtn = Button(activity).apply {
                text = "إعادة المحاولة"
                setTextColor(Color.rgb(4, 25, 42))
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = roundedBg(Color.rgb(19, 201, 243), Color.rgb(19, 201, 243), dp(14))
                setOnClickListener { reloadCurrentPage() }
            }
            val backHomeBtn = Button(activity).apply {
                text = "العودة للتطبيق"
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                minHeight = dp(48)
                setPadding(dp(18), dp(10), dp(18), dp(10))
                background = roundedBg(Color.rgb(18, 47, 78), Color.rgb(42, 134, 178), dp(14))
                setOnClickListener { close() }
            }
            actions.addView(retryBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(10) })
            actions.addView(backHomeBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(actions)
        }

        webContainer.addView(loadingOverlay, FrameLayout.LayoutParams(-1, -1))
        webContainer.addView(errorOverlay, FrameLayout.LayoutParams(-1, -1))

        rootView.addView(topBar, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        rootView.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
        rootView.addView(progressBar, LinearLayout.LayoutParams(-1, dp(4)))
        rootView.addView(webContainer, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun currentUrl(): String = cardWeb?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedUrl

    fun open(url: String = CARD_PURCHASE_URL) {
        ensureWebView()
        val targetUrl = url.ifBlank { CARD_PURCHASE_URL }
        val alreadyLoadedSame = isVisible() &&
            !hadMainFrameError &&
            cardWeb?.url == targetUrl &&
            errorOverlay.visibility != View.VISIBLE
        lastLoadedUrl = targetUrl
        rootView.visibility = View.VISIBLE
        rootView.bringToFront()
        cardWeb?.onResume()
        cardWeb?.resumeTimers()
        cardWeb?.requestFocus()
        updateBackButtonLabel()
        if (alreadyLoadedSame) {
            showLoading(false)
            hideError()
            return
        }

        if (!hasNetworkConnection()) {
            showError("لا يوجد اتصال بالشبكة حالياً.\nتأكد من تشغيل الواي فاي والاتصال بشبكة الكامل ثم اضغط إعادة المحاولة.")
            return
        }

        hideError()
        showLoading(true)
        hadMainFrameError = false
        cardWeb?.stopLoading()
        cardWeb?.loadUrl(targetUrl)
    }

    fun handleBack(): Boolean {
        if (!isVisible()) return false
        val wv = cardWeb
        if (wv != null && wv.canGoBack()) {
            hideError()
            showLoading(false)
            wv.goBack()
            updateBackButtonLabel()
            return true
        }
        close()
        return true
    }

    fun close() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        hadMainFrameError = false
        hideSoftKeyboard()
        cardWeb?.clearFocus()
        rootView.visibility = View.GONE
        cardWeb?.stopLoading()
        showLoading(false)
        hideError()
        onClosed()
    }

    fun onResume() {
        cardWeb?.onResume()
        cardWeb?.resumeTimers()
        if (isVisible() && cardWeb?.progress == 100) {
            showLoading(false)
        }
    }

    fun onPause() {
        cardWeb?.onPause()
    }

    fun destroy() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        cardWeb?.apply {
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        cardWeb = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView() {
        if (cardWeb != null) return
        val wv = WebView(activity).apply {
            setBackgroundColor(Color.rgb(6, 19, 38))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.blockNetworkImage = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.allowContentAccess = true
            settings.allowFileAccess = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)

            val webView = this
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                showLoading(false)
                if (!url.isNullOrBlank()) {
                    onDownloadRequested(
                        DirectDownloadHelper.Request(
                            url = url,
                            userAgent = userAgent,
                            contentDisposition = contentDisposition,
                            mimeType = mimetype,
                            referer = this.url ?: CARD_PURCHASE_URL
                        )
                    )
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    super.onProgressChanged(view, newProgress)
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                    if (newProgress >= 35) {
                        loadingOverlay.visibility = View.GONE
                    }
                }

                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?
                ): Boolean {
                    val extra = view?.hitTestResult?.extra
                    if (!extra.isNullOrBlank()) {
                        handleNavigationUri(Uri.parse(extra))
                        return false
                    }
                    val tempWeb = WebView(activity)
                    var disposed = false
                    val disposeTemp = Runnable {
                        if (!disposed) {
                            disposed = true
                            runCatching {
                                tempWeb.stopLoading()
                                tempWeb.loadUrl("about:blank")
                                tempWeb.destroy()
                            }
                        }
                    }
                    mainHandler.postDelayed(disposeTemp, 4000L)
                    tempWeb.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            v: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            request?.url?.let { handleNavigationUri(it) }
                            mainHandler.removeCallbacks(disposeTemp)
                            mainHandler.post(disposeTemp)
                            return true
                        }

                        @Suppress("DEPRECATION")
                        override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean {
                            if (!url.isNullOrBlank()) {
                                handleNavigationUri(Uri.parse(url))
                            }
                            mainHandler.removeCallbacks(disposeTemp)
                            mainHandler.post(disposeTemp)
                            return true
                        }
                    }
                    val transport = resultMsg?.obj as? WebView.WebViewTransport
                    transport?.webView = tempWeb
                    resultMsg?.sendToTarget()
                    return true
                }
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    return handleNavigationUri(uri)
                }

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                    if (url.isNullOrBlank()) return false
                    return handleNavigationUri(Uri.parse(url))
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    hadMainFrameError = false
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedUrl = url
                    }
                    hideError()
                    progressBar.visibility = View.VISIBLE
                    updateBackButtonLabel()
                }

                override fun onPageCommitVisible(view: WebView?, url: String?) {
                    super.onPageCommitVisible(view, url)
                    loadingOverlay.visibility = View.GONE
                    updateBackButtonLabel()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    loadingOverlay.visibility = View.GONE
                    progressBar.visibility = View.GONE
                    runCatching { CookieManager.getInstance().flush() }
                    updateBackButtonLabel()
                    if (!hadMainFrameError) {
                        val pageTitle = view?.title?.trim()
                        if (!pageTitle.isNullOrBlank() && !pageTitle.startsWith("http")) {
                            titleView.text = pageTitle
                        } else {
                            titleView.text = "خطوات شراء الكروت"
                        }
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (failingUrl == view?.url || failingUrl == lastLoadedUrl) {
                        hadMainFrameError = true
                        showError(
                            "تعذر تحميل الصفحة من شبكة الكامل.\nتأكد من اتصالك بالشبكة ثم أعد المحاولة."
                        )
                    }
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        hadMainFrameError = true
                        showError(
                            "تعذر تحميل الصفحة من شبكة الكامل.\nتأكد من اتصالك بالشبكة أو الإنترنت ثم أعد المحاولة."
                        )
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                        hadMainFrameError = true
                        val code = errorResponse?.statusCode ?: 0
                        showError("تعذر فتح صفحة خطوات شراء الكروت (رمز الخطأ: $code).\nيرجى المحاولة مرة أخرى.")
                    }
                }
            }
        }
        cardWeb = wv
        webContainer.addView(wv, 0, FrameLayout.LayoutParams(-1, -1))
    }

    private fun handleNavigationUri(uri: Uri): Boolean {
        val rawUrl = uri.toString().trim()
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()

        if ((scheme == "http" || scheme == "https") && host in INTERNAL_HOSTS) {
            return false
        }

        if (scheme == "intent") {
            return openIntentUriWithFallbacks(rawUrl)
        }

        if (scheme == "tel") {
            return tryStartActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                || showLinkError("لا يوجد تطبيق هاتف لفتح الرقم")
        }

        if (scheme == "mailto" || scheme == "sms" || scheme == "smsto") {
            return tryStartActivity(Intent(Intent.ACTION_SENDTO, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                || tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                || showLinkError("لا يوجد تطبيق مثبت لفتح هذا الرابط")
        }

        if (scheme == "market") {
            if (tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
            val pkg = uri.getQueryParameter("id")
            if (!pkg.isNullOrBlank()) {
                return openPlayStoreFallback(pkg)
            }
            return showLinkError("تعذر فتح المتجر على هذا الجهاز")
        }

        // Standard external https:// or custom app schemes (jaib://, jawali://, whatsapp://, etc.)
        if (tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
            return true
        }

        // If a custom wallet scheme isn't registered as browsable, launch its app package directly
        if (scheme.isNotBlank() && scheme != "http" && scheme != "https") {
            if (tryLaunchWalletByKey(scheme)) return true
            if (host.isNotBlank() && tryLaunchWalletByKey(host)) return true
            val firstPkg = KNOWN_WALLET_PACKAGES[scheme]?.firstOrNull()
                ?: KNOWN_WALLET_PACKAGES[host]?.firstOrNull()
            if (!firstPkg.isNullOrBlank() && openPlayStoreFallback(firstPkg)) {
                return true
            }
        }

        // Fallback: chooser for external web links
        if (scheme == "http" || scheme == "https") {
            val chooser = Intent.createChooser(
                Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                "فتح الرابط باستخدام"
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (tryStartActivity(chooser)) return true
        }

        return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
    }

    private fun openIntentUriWithFallbacks(rawUrl: String): Boolean {
        val parsed = runCatching {
            Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME).apply {
                component = null
                selector = null
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }.getOrNull()

        val pkg = parsed?.`package`?.takeIf { it.isNotBlank() }
            ?: extractIntentToken(rawUrl, "package")
        val fallbackUrl = parsed?.getStringExtra("browser_fallback_url")?.takeIf { it.isNotBlank() }
            ?: extractIntentToken(rawUrl, "S.browser_fallback_url")?.let { Uri.decode(it) }
        val innerScheme = extractIntentToken(rawUrl, "scheme")?.lowercase()

        // 1. Try the parsed intent directly
        if (parsed != null && tryStartActivity(parsed)) {
            return true
        }

        // 2. Try launching the target wallet app directly via its Launcher Activity
        if (!pkg.isNullOrBlank() && tryLaunchPackage(pkg)) {
            return true
        }

        // 3. Try opening the inner scheme directly (with or without explicit package)
        if (!innerScheme.isNullOrBlank() && innerScheme != "intent") {
            val schemeTarget = buildInnerSchemeUri(rawUrl, innerScheme)
            if (!pkg.isNullOrBlank()) {
                val scoped = Intent(Intent.ACTION_VIEW, schemeTarget).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(scoped)) return true
            }
            if (tryStartActivity(Intent(Intent.ACTION_VIEW, schemeTarget).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
            if (tryLaunchWalletByKey(innerScheme)) {
                return true
            }
        }

        // 4. Try matching known Yemeni wallet package aliases if package/host hints at one
        if (!pkg.isNullOrBlank()) {
            val lowerPkg = pkg.lowercase()
            for ((key, candidates) in KNOWN_WALLET_PACKAGES) {
                if (lowerPkg.contains(key)) {
                    for (candidate in candidates) {
                        if (candidate != pkg && tryLaunchPackage(candidate)) {
                            return true
                        }
                    }
                }
            }
        }

        // 5. Try S.browser_fallback_url if provided by the page
        if (!fallbackUrl.isNullOrBlank()) {
            val fbUri = runCatching { Uri.parse(fallbackUrl) }.getOrNull()
            if (fbUri != null && tryStartActivity(Intent(Intent.ACTION_VIEW, fbUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
        }

        // 6. If the app package is known but not installed on this device, open Google Play Store
        if (!pkg.isNullOrBlank() && openPlayStoreFallback(pkg)) {
            Toast.makeText(activity, "تطبيق المحفظة غير مثبت؛ تم فتح المتجر لتثبيته", Toast.LENGTH_SHORT).show()
            return true
        }

        Log.w("AlkamelNet", "All fallbacks failed for intent URI: $rawUrl")
        return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
    }

    private fun tryLaunchPackage(packageName: String): Boolean {
        val launchIntent = runCatching {
            activity.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(launchIntent)
    }

    private fun tryLaunchWalletByKey(key: String): Boolean {
        val clean = key.lowercase().trim()
        val candidates = KNOWN_WALLET_PACKAGES[clean]
            ?: KNOWN_WALLET_PACKAGES.entries.firstOrNull { clean.contains(it.key) }?.value
            ?: return false
        for (pkg in candidates) {
            if (tryLaunchPackage(pkg)) return true
        }
        return false
    }

    private fun openPlayStoreFallback(packageName: String): Boolean {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(marketIntent)) return true

        val webStoreIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("https://play.google.com/store/apps/details?id=$packageName")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(webStoreIntent)) return true

        val chooser = Intent.createChooser(webStoreIntent, "فتح متجر التطبيقات")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(chooser)
    }

    private fun extractIntentToken(rawUrl: String, key: String): String? {
        val fragment = rawUrl.substringAfter("#Intent;", "")
        if (fragment.isBlank()) return null
        val prefix = "$key="
        for (part in fragment.split(';')) {
            if (part.startsWith(prefix)) {
                return part.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun buildInnerSchemeUri(rawUrl: String, innerScheme: String): Uri {
        val body = rawUrl.substringAfter("intent://", "").substringBefore("#Intent")
        val target = if (body.isBlank() || body == "/") "$innerScheme://" else "$innerScheme://$body"
        return Uri.parse(target)
    }

    private fun tryStartActivity(intent: Intent): Boolean {
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (e: Exception) {
            Log.w("AlkamelNet", "startActivity failed for $intent", e)
            false
        }
    }

    private fun showLinkError(message: String): Boolean {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        return true
    }

    private fun hideSoftKeyboard() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(rootView.windowToken, 0)
        }
    }

    private fun reloadCurrentPage() {
        if (!hasNetworkConnection()) {
            showError("لا يوجد اتصال بالشبكة حالياً.\nتأكد من اتصالك بالواي فاي ثم أعد المحاولة.")
            return
        }
        ensureWebView()
        hideError()
        showLoading(true)
        hadMainFrameError = false
        val target = lastLoadedUrl.ifBlank { CARD_PURCHASE_URL }
        cardWeb?.loadUrl(target)
    }

    private fun updateBackButtonLabel() {
        val canStepBack = cardWeb?.canGoBack() == true
        backButton.text = if (canStepBack) "→ السابق" else "→ رجوع"
    }

    private fun showLoading(visible: Boolean) {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        loadingOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            mainHandler.postDelayed(hideLoadingTimeout, 12000L)
        } else {
            progressBar.visibility = View.GONE
        }
    }

    private fun showError(message: String) {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        loadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
        errorDetailView.text = message
        errorOverlay.visibility = View.VISIBLE
    }

    private fun hideError() {
        errorOverlay.visibility = View.GONE
    }

    private fun hasNetworkConnection(): Boolean {
        return try {
            val cm = activity.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            } else {
                @Suppress("DEPRECATION")
                cm.activeNetworkInfo?.isConnected == true
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun roundedBg(fillColor: Int, strokeColor: Int, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            activity.resources.displayMetrics
        ).toInt()
}
