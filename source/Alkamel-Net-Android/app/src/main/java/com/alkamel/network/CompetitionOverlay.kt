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
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.method.DigitsKeyListener
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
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
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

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
    private val answerInput: EditText
    private val inputHintView: TextView
    private val smsPreviewView: TextView
    private val sendSmsButton: Button
    private val smsStatusView: TextView

    private var competitionWeb: WebView? = null
    private var lastLoadedUrl: String = COMPETITION_URL
    private var hadMainFrameError = false
    private var updatingInputInternally = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideLoadingTimeout = Runnable {
        loadingOverlay.visibility = View.GONE
        progressBar.visibility = View.GONE
    }
    private val unlockSendButtonTimeout = Runnable {
        sendSmsButton.isEnabled = true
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
                setDraftDigits(digits)
                dispatchAnswer(digits)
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

        val smsDock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(Color.rgb(9, 28, 54))
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val dockDivider = View(activity).apply {
            setBackgroundColor(Color.argb(140, 36, 210, 160))
        }

        val dockHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val dockTitle = TextView(activity).apply {
            text = "إرسال إجابة المسابقة (أرقام فقط)"
            setTextColor(Color.rgb(218, 244, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        smsPreviewView = TextView(activity).apply {
            text = "إلى ${ContestSmsHelper.CONTEST_PHONE} · ج----"
            setTextColor(Color.rgb(92, 242, 198))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = roundedBg(Color.rgb(12, 42, 68), Color.rgb(36, 210, 160), dp(10))
        }
        dockHeader.addView(dockTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        dockHeader.addView(smsPreviewView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val inputRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(0, dp(8), 0, dp(4))
        }

        answerInput = EditText(activity).apply {
            hint = "أدخل الإجابة بالأرقام فقط (مثال: 1996)"
            setHintTextColor(Color.rgb(138, 170, 200))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(Color.rgb(13, 37, 66), Color.rgb(42, 134, 178), dp(12))
            inputType = InputType.TYPE_CLASS_NUMBER
            keyListener = DigitsKeyListener.getInstance("0123456789\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669\u06F0\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6\u06F7\u06F8\u06F9")
            filters = arrayOf(InputFilter.LengthFilter(16))
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitAnswerFromDock()
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (updatingInputInternally) return
                    val raw = s?.toString().orEmpty()
                    val cleaned = ContestSmsHelper.normalizeDigits(raw)
                    if (raw != cleaned) {
                        updatingInputInternally = true
                        setText(cleaned)
                        setSelection(cleaned.length)
                        updatingInputInternally = false
                        inputHintView.text = "يُسمح بإدخال الأرقام فقط بدون أحرف أو رموز."
                        inputHintView.visibility = View.VISIBLE
                    } else if (cleaned.isNotEmpty()) {
                        inputHintView.visibility = View.GONE
                    }
                    updatePreview(cleaned)
                }
            })
        }

        sendSmsButton = Button(activity).apply {
            text = "📩 إرسال SMS"
            contentDescription = "إرسال إجابة المسابقة عبر رسالة نصية SMS"
            setTextColor(Color.rgb(4, 25, 42))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(Color.rgb(36, 210, 160), Color.rgb(36, 210, 160), dp(12))
            setOnClickListener { submitAnswerFromDock() }
        }

        inputRow.addView(answerInput, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        inputRow.addView(sendSmsButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        inputHintView = TextView(activity).apply {
            setTextColor(Color.rgb(255, 192, 92))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            visibility = View.GONE
            setPadding(0, dp(2), 0, dp(2))
        }

        smsStatusView = TextView(activity).apply {
            text = "تُرسل الإجابة إلى ${ContestSmsHelper.CONTEST_PHONE} مسبوقة بالحرف «ج» (مثال: ج1996)."
            setTextColor(Color.rgb(176, 212, 238))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, 0)
        }

        smsDock.addView(dockHeader)
        smsDock.addView(inputRow)
        smsDock.addView(inputHintView)
        smsDock.addView(smsStatusView)

        rootView.addView(topBar, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
        rootView.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
        rootView.addView(progressBar, LinearLayout.LayoutParams(-1, dp(4)))
        rootView.addView(webContainer, LinearLayout.LayoutParams(-1, 0, 1f))
        rootView.addView(dockDivider, LinearLayout.LayoutParams(-1, dp(1)))
        rootView.addView(smsDock, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun currentUrl(): String = competitionWeb?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedUrl

    fun currentDraftDigits(): String = ContestSmsHelper.normalizeDigits(answerInput.text?.toString().orEmpty())

    fun setDraftDigits(digits: String) {
        val cleaned = ContestSmsHelper.normalizeDigits(digits)
        updatingInputInternally = true
        answerInput.setText(cleaned)
        answerInput.setSelection(cleaned.length)
        updatingInputInternally = false
        updatePreview(cleaned)
    }

    fun open(url: String = COMPETITION_URL, draftDigits: String? = null) {
        ensureWebView()
        if (!draftDigits.isNullOrBlank()) {
            setDraftDigits(draftDigits)
        }
        val targetUrl = url.ifBlank { COMPETITION_URL }
        val alreadyLoadedSame = isVisible() &&
            !hadMainFrameError &&
            competitionWeb?.url == targetUrl &&
            errorOverlay.visibility != View.VISIBLE
        lastLoadedUrl = targetUrl
        rootView.visibility = View.VISIBLE
        rootView.bringToFront()
        sendSmsButton.isEnabled = true
        competitionWeb?.onResume()
        competitionWeb?.resumeTimers()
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

    fun close() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        mainHandler.removeCallbacks(unlockSendButtonTimeout)
        hadMainFrameError = false
        sendSmsButton.isEnabled = true
        rootView.visibility = View.GONE
        competitionWeb?.stopLoading()
        showLoading(false)
        hideError()
        onClosed()
    }

    fun onResume() {
        competitionWeb?.onResume()
        competitionWeb?.resumeTimers()
        sendSmsButton.isEnabled = true
        if (isVisible() && competitionWeb?.progress == 100) {
            showLoading(false)
        }
    }

    fun onPause() {
        competitionWeb?.onPause()
    }

    fun destroy() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        mainHandler.removeCallbacks(unlockSendButtonTimeout)
        competitionWeb?.apply {
            removeJavascriptInterface("AndroidBridge")
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        competitionWeb = null
    }

    fun showSmsFeedback(status: String, message: String) {
        mainHandler.removeCallbacks(unlockSendButtonTimeout)
        sendSmsButton.isEnabled = status != "sending"
        if (status == "sending") {
            mainHandler.postDelayed(unlockSendButtonTimeout, 15000L)
        }
        smsStatusView.text = message
        val color = when (status) {
            "sent" -> Color.rgb(92, 242, 198)
            "fallback" -> Color.rgb(255, 206, 94)
            "sending" -> Color.rgb(124, 224, 255)
            else -> Color.rgb(255, 138, 138)
        }
        smsStatusView.setTextColor(color)
        if (status == "sent") {
            setDraftDigits("")
        }
    }

    private fun submitAnswerFromDock() {
        val digits = currentDraftDigits()
        if (digits.isEmpty()) {
            inputHintView.text = "لا يمكن ترك حقل الإجابة فارغاً — أدخل الإجابة بالأرقام فقط."
            inputHintView.visibility = View.VISIBLE
            showSmsFeedback("error", "يرجى إدخال الإجابة بالأرقام فقط قبل الإرسال.")
            answerInput.requestFocus()
            return
        }
        inputHintView.visibility = View.GONE
        dispatchAnswer(digits)
    }

    private fun dispatchAnswer(digits: String) {
        val body = ContestSmsHelper.buildSmsBody(digits)
        showSmsFeedback("sending", "جارٍ إرسال الإجابة ($body) إلى ${ContestSmsHelper.CONTEST_PHONE}…")
        onSendContestSms(digits)
    }

    private fun updatePreview(digits: String) {
        val body = if (digits.isNotEmpty()) ContestSmsHelper.buildSmsBody(digits) else "ج----"
        smsPreviewView.text = "إلى ${ContestSmsHelper.CONTEST_PHONE} · $body"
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
            setBackgroundColor(Color.WHITE)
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
                    tempWeb.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                            request?.url?.let { handleNavigationUri(it) }
                            tempWeb.destroy()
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

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    hadMainFrameError = false
                    if (!url.isNullOrBlank() && url != "about:blank") {
                        lastLoadedUrl = url
                    }
                    if (isLiveCompetitionUrl(url)) {
                        view?.addJavascriptInterface(CompetitionBridge(), "AndroidBridge")
                    } else {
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
                        val pageTitle = view?.title?.trim()
                        if (!pageTitle.isNullOrBlank() && !pageTitle.startsWith("http")) {
                            titleView.text = pageTitle
                        } else {
                            titleView.text = "مسابقة الشبكة"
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
                setDraftDigits(digits)
                dispatchAnswer(digits)
                return true
            }
        }

        if (scheme == "intent") {
            return try {
                val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                activity.startActivity(parsed)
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
