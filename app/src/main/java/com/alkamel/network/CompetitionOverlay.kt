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
import android.webkit.JavascriptInterface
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
import org.json.JSONObject
import java.util.concurrent.Executors

class CompetitionOverlay(
    private val activity: Activity,
    private val onDownloadRequested: (DirectDownloadHelper.Request) -> Unit,
    private val onSendContestSms: (digits: String) -> Unit,
    private val onClosed: () -> Unit
) {

    companion object {
        const val COMPETITION_URL = "http://k.net/competition.html"
        private val INTERNAL_HOSTS = setOf(
            "k.net", "www.k.net",
            "k.com", "www.k.com",
            "30.30.30.30", "30.10.10.10", "10.10.10.10"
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

    private var competitionWeb: WebView? = null
    private var lastLoadedUrl: String = COMPETITION_URL
    private var hadMainFrameError = false
    private val scheduleSyncExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideLoadingTimeout = Runnable {
        loadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
    }

    inner class CompetitionBridge {
        @JavascriptInterface
        fun sendContestSms(answer: String) {
            activity.runOnUiThread {
                val digits = ContestSmsHelper.normalizeDigits(answer)
                if (digits.isEmpty()) {
                    showSmsFeedback("error", "يرجى إدخال الإجابة بالأرقام فقط بدون أحرف أو رموز.")
                    return@runOnUiThread
                }
                onSendContestSms(digits)
            }
        }

        @JavascriptInterface
        fun syncCompetitionSchedule(scheduleJson: String) {
            if (scheduleJson.isBlank()) return
            val appCtx = activity.applicationContext
            scheduleSyncExecutor.execute {
                runCatching {
                    CompetitionNotificationManager.ingestScheduleFromWeb(appCtx, scheduleJson)
                }.onFailure {
                    Log.w("AlkamelNet", "Unable to sync competition schedule from page", it)
                }
            }
        }

        @JavascriptInterface
        fun syncCompetitionPageContent(htmlOrText: String) {
            if (htmlOrText.isBlank()) return
            val appCtx = activity.applicationContext
            scheduleSyncExecutor.execute {
                runCatching {
                    CompetitionNotificationManager.ingestRenderedPageFromWeb(appCtx, htmlOrText)
                }.onFailure {
                    Log.w("AlkamelNet", "Unable to sync rendered competition page content", it)
                }
            }
        }

        @JavascriptInterface
        fun closeCompetition() {
            activity.runOnUiThread { close() }
        }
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
            contentDescription = "العودة من مسابقة الشبكة"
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
            text = "مسابقة الشبكة"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(8), 0, dp(8), 0)
        }

        val reloadButton = Button(activity).apply {
            text = "↻"
            contentDescription = "تحديث أسئلة مسابقة الشبكة"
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
            contentDescription = "إغلاق مسابقة الشبكة والعودة للتطبيق"
            setTextColor(Color.rgb(255, 200, 200))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            isAllCaps = false
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = roundedBg(Color.rgb(58, 24, 42), Color.rgb(166, 74, 102), dp(12))
            setOnClickListener { close() }
        }

        topBar.addView(backButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        topBar.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(reloadButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        topBar.addView(closeButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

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
                text = "جاري تحميل أسئلة مسابقة الشبكة…"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                setPadding(0, dp(16), 0, 0)
            })
        }

        errorDetailView = TextView(activity).apply {
            text = "تعذر الاتصال بالرابط $COMPETITION_URL.\nتأكد من اتصالك بشبكة الكامل ثم أعد المحاولة."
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
                text = "تعذر تحميل صفحة مسابقة الشبكة"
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
            actions.addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(10) })
            actions.addView(backHomeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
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

    fun currentUrl(): String = competitionWeb?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedUrl

    fun currentDraftDigits(): String = ""

    fun open(url: String = COMPETITION_URL, draftDigits: String? = null) {
        ensureWebView()
        val targetUrl = url.ifBlank { COMPETITION_URL }
        val alreadyLoadedSame = isVisible() &&
            !hadMainFrameError &&
            competitionWeb?.url == targetUrl &&
            errorOverlay.visibility != View.VISIBLE
        lastLoadedUrl = targetUrl
        rootView.visibility = View.VISIBLE
        rootView.bringToFront()
        competitionWeb?.onResume()
        competitionWeb?.resumeTimers()
        competitionWeb?.requestFocus()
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
        competitionWeb?.stopLoading()
        if (isLiveCompetitionUrl(targetUrl)) {
            competitionWeb?.addJavascriptInterface(CompetitionBridge(), "AndroidBridge")
        }
        competitionWeb?.loadUrl(targetUrl)
    }

    fun handleBack(): Boolean {
        if (!isVisible()) return false
        val wv = competitionWeb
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

    fun close(notifyClosed: Boolean = true) {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        hadMainFrameError = false
        hideSoftKeyboard()
        competitionWeb?.clearFocus()
        rootView.clearFocus()
        rootView.visibility = View.GONE
        competitionWeb?.stopLoading()
        showLoading(false)
        hideError()
        if (notifyClosed) onClosed()
    }

    fun onResume() {
        val wv = competitionWeb ?: return
        wv.onResume()
        wv.resumeTimers()
        if (isVisible()) {
            rootView.bringToFront()
            wv.isEnabled = true
            wv.requestFocus()
            wv.invalidate()
            val cur = wv.url.orEmpty()
            if (cur.isBlank() || cur == "about:blank") {
                open(lastLoadedUrl)
            } else if (wv.progress >= 95 && !hadMainFrameError) {
                showLoading(false)
            }
        }
    }

    fun onPause() {
        competitionWeb?.onPause()
    }

    fun destroy() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        runCatching { scheduleSyncExecutor.shutdownNow() }
        competitionWeb?.apply {
            removeJavascriptInterface("AndroidBridge")
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        competitionWeb = null
    }

    fun showSmsFeedback(status: String, message: String) {
        val wv = competitionWeb
        if (wv != null && isVisible()) {
            val js = "window.onContestSmsResult&&window.onContestSmsResult(${JSONObject.quote(status)},${JSONObject.quote(message)},'');"
            runCatching { wv.evaluateJavascript(js, null) }
        }
        if (status == "error" && message.isNotBlank()) {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun isLiveCompetitionUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        return (uri.scheme == "http" || uri.scheme == "https") &&
            uri.host?.lowercase() in setOf("k.net", "www.k.net") &&
            uri.path?.equals("/competition.html", ignoreCase = true) == true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView() {
        if (competitionWeb != null) return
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
            // Fetch fresh questions whenever competition.html is updated on the server.
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)

            val webView = this
            CookieManager.getInstance().apply {
                setAcceptCookie(true)
                setAcceptThirdPartyCookies(webView, true)
            }

            addJavascriptInterface(CompetitionBridge(), "AndroidBridge")

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                showLoading(false)
                if (!url.isNullOrBlank()) {
                    onDownloadRequested(
                        DirectDownloadHelper.Request(
                            url = url,
                            userAgent = userAgent,
                            contentDisposition = contentDisposition,
                            mimeType = mimetype,
                            referer = this.url ?: COMPETITION_URL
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
                        override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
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
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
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
                    if (isLiveCompetitionUrl(url)) {
                        view?.addJavascriptInterface(CompetitionBridge(), "AndroidBridge")
                    } else if (!url.isNullOrBlank() && url != "about:blank") {
                        view?.removeJavascriptInterface("AndroidBridge")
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
                    mainHandler.removeCallbacks(hideLoadingTimeout)
                    loadingOverlay.visibility = View.GONE
                    progressBar.visibility = View.GONE
                    runCatching { CookieManager.getInstance().flush() }
                    updateBackButtonLabel()
                    if (!hadMainFrameError) {
                        val pageTitle = view?.title?.trim().orEmpty()
                        val looksLikeUrl = pageTitle.startsWith("http", ignoreCase = true) ||
                            pageTitle.contains("k.net", ignoreCase = true) ||
                            pageTitle.contains("k.com", ignoreCase = true) ||
                            pageTitle.contains(".html", ignoreCase = true) ||
                            pageTitle.contains("://")
                        titleView.text = if (pageTitle.isNotBlank() && !looksLikeUrl) {
                            pageTitle
                        } else {
                            "مسابقة الشبكة"
                        }
                        if (isLiveCompetitionUrl(url)) {
                            syncDynamicScheduleFromPage(view)
                        }
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (failingUrl == view?.url || failingUrl == lastLoadedUrl) {
                        hadMainFrameError = true
                        showError("تعذر تحميل صفحة المسابقة من شبكة الكامل.\nتأكد من اتصالك بالشبكة ثم أعد المحاولة.")
                    }
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        hadMainFrameError = true
                        showError("تعذر تحميل صفحة المسابقة من شبكة الكامل.\nتأكد من اتصالك بالشبكة ثم أعد المحاولة.")
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                        hadMainFrameError = true
                        val code = errorResponse?.statusCode ?: 0
                        showError("تعذر فتح صفحة مسابقة الشبكة (رمز الخطأ: $code).\nيرجى المحاولة مرة أخرى.")
                    }
                }
            }
        }
        competitionWeb = wv
        webContainer.addView(wv, 0, FrameLayout.LayoutParams(-1, -1))
    }

    private fun syncDynamicScheduleFromPage(view: WebView?) {
        // Strictly read-only inspection of dynamic schedules declared or rendered in competition.html;
        // never alters localStorage, timers, daily lock state, or DOM elements.
        val probeJs = """
            (function(){
              try{
                if(!window.AndroidBridge)return;
                var sentStructured=false;
                if(typeof window.AndroidBridge.syncCompetitionSchedule==='function'){
                  var candidates=['competitionSchedule','contestSchedule','questionSchedule','startTimes','START_TIMES','schedule','SCHEDULE','slots','SLOTS','times','TIMES','dailyQuestions','rounds','ROUNDS','questions','QUESTIONS'];
                  for(var i=0;i<candidates.length;i++){
                    var v=window[candidates[i]];
                    if(Array.isArray(v)&&v.length>0){
                      window.AndroidBridge.syncCompetitionSchedule(JSON.stringify(v));
                      sentStructured=true;
                      break;
                    }
                    if(v&&typeof v==='object'&&(Array.isArray(v.schedule)||Array.isArray(v.startTimes)||Array.isArray(v.slots)||Array.isArray(v.times)||Array.isArray(v.rounds)||Array.isArray(v.questions))){
                      window.AndroidBridge.syncCompetitionSchedule(JSON.stringify(v));
                      sentStructured=true;
                      break;
                    }
                  }
                  if(!sentStructured){
                    var els=document.querySelectorAll('[data-start-time],[data-starttime],[data-open-time],[data-start-hour],[data-question-time],[data-schedule-time],[data-time],[data-hour],[data-start]');
                    if(els&&els.length>0){
                      var noiseRe=/countdown|timer|clock|remaining|elapsed|current-?time|winner|leaderboard|score|footer/i;
                      var list=[];
                      for(var j=0;j<els.length;j++){
                        var el=els[j];
                        var hasStrong=el.hasAttribute('data-start-time')||el.hasAttribute('data-starttime')||el.hasAttribute('data-open-time')||el.hasAttribute('data-start-hour')||el.hasAttribute('data-question-time')||el.hasAttribute('data-schedule-time');
                        var sig=(el.id||'')+' '+(el.className||'');
                        if(!hasStrong&&noiseRe.test(sig))continue;
                        list.push({
                          id:el.getAttribute('data-question-id')||el.getAttribute('data-id')||'',
                          title:el.getAttribute('data-title')||el.getAttribute('data-label')||'',
                          startTime:el.getAttribute('data-start-time')||el.getAttribute('data-starttime')||el.getAttribute('data-open-time')||el.getAttribute('data-question-time')||el.getAttribute('data-schedule-time')||el.getAttribute('data-time')||el.getAttribute('data-start')||'',
                          startHour:el.getAttribute('data-start-hour')||el.getAttribute('data-hour')||'',
                          startMinute:el.getAttribute('data-start-minute')||el.getAttribute('data-minute')||'',
                          date:el.getAttribute('data-date')||''
                        });
                      }
                      if(list.length>0){
                        window.AndroidBridge.syncCompetitionSchedule(JSON.stringify(list));
                        sentStructured=true;
                      }
                    }
                  }
                }
                if(!sentStructured&&typeof window.AndroidBridge.syncCompetitionPageContent==='function'){
                  var snapshot=(document.documentElement&&document.documentElement.outerHTML)||((document.body&&document.body.innerText)||'');
                  if(snapshot&&snapshot.length>0){
                    window.AndroidBridge.syncCompetitionPageContent(snapshot.slice(0,200000));
                  }
                }
              }catch(_e){}
            })();
        """.trimIndent()
        runCatching { view?.evaluateJavascript(probeJs, null) }
        // Re-inspect once after JS renders dynamic schedule cards/tables.
        mainHandler.postDelayed({
            if (isVisible() && !hadMainFrameError) {
                runCatching { competitionWeb?.evaluateJavascript(probeJs, null) }
            }
        }, 1200L)
        val appCtx = activity.applicationContext
        scheduleSyncExecutor.execute {
            runCatching {
                CompetitionNotificationManager.syncAndCheckNotifications(appCtx, forceFetch = true)
            }
        }
    }

    private fun handleNavigationUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()

        if ((scheme == "http" || scheme == "https") && host in INTERNAL_HOSTS) {
            return false
        }

        if (scheme == "sms" || scheme == "smsto") {
            val rawBody = uri.getQueryParameter("body").orEmpty()
            val digits = ContestSmsHelper.normalizeDigits(rawBody)
            if (digits.isNotEmpty()) {
                onSendContestSms(digits)
                return true
            }
            val rawUri = uri.toString()
            val targetUri = if (rawUri.contains("772072056")) {
                Uri.parse(
                    rawUri
                        .replace("+967772072056", ContestSmsHelper.CONTEST_PHONE)
                        .replace("967772072056", ContestSmsHelper.CONTEST_PHONE)
                        .replace("772072056", ContestSmsHelper.CONTEST_PHONE)
                )
            } else {
                uri
            }
            return try {
                activity.startActivity(Intent(Intent.ACTION_SENDTO, targetUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) {
                Toast.makeText(activity, "تعذر فتح تطبيق الرسائل", Toast.LENGTH_SHORT).show()
                true
            }
        }

        if (scheme == "intent") {
            return try {
                val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                    component = null
                    selector = null
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    activity.startActivity(parsed)
                } catch (_: Exception) {
                    val pkg = parsed.`package`
                    val launch = pkg?.let { activity.packageManager.getLaunchIntentForPackage(it) }
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        activity.startActivity(launch)
                    } else {
                        val fallback = parsed.getStringExtra("browser_fallback_url")
                        if (!fallback.isNullOrBlank()) {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } else if (!pkg.isNullOrBlank()) {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } else {
                            Toast.makeText(activity, "لا يوجد تطبيق مثبت لفتح هذا الرابط", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                true
            } catch (e: Exception) {
                Log.w("AlkamelNet", "Unable to open intent URI: $uri", e)
                Toast.makeText(activity, "تعذر فتح الرابط المطلوب", Toast.LENGTH_SHORT).show()
                true
            }
        }

        return try {
            val externalIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(externalIntent)
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "لا يوجد تطبيق مثبت لفتح هذا الرابط", Toast.LENGTH_SHORT).show()
            true
        } catch (e: Exception) {
            Log.w("AlkamelNet", "External link failed: $uri", e)
            Toast.makeText(activity, "تعذر فتح الرابط الخارجي", Toast.LENGTH_SHORT).show()
            true
        }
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
        val target = lastLoadedUrl.ifBlank { COMPETITION_URL }
        if (isLiveCompetitionUrl(target)) {
            competitionWeb?.addJavascriptInterface(CompetitionBridge(), "AndroidBridge")
        }
        competitionWeb?.loadUrl(target)
    }

    private fun updateBackButtonLabel() {
        val canStepBack = competitionWeb?.canGoBack() == true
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
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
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
