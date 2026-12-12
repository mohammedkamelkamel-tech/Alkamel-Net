package com.alkamel.network

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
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

class CardPurchaseOverlay(
    private val activity: Activity,
    private val onDownloadRequested: (DirectDownloadHelper.Request) -> Unit,
    private val onClosed: () -> Unit
) {

    data class WalletSpec(
        val key: String,
        val primaryPackage: String,
        val packageCandidates: List<String>,
        val keywords: List<String>
    )

    companion object {
        const val CARD_PURCHASE_URL = "http://k.net/Card.html"
        private val INTERNAL_HOSTS = setOf(
            "k.net", "www.k.net",
            "k.com", "www.k.com",
            "30.30.30.30", "30.10.10.10", "10.10.10.10"
        )
        val WALLET_SPECS = listOf(
            WalletSpec(
                key = "jaib",
                primaryPackage = "com.ahd.jaib",
                packageCandidates = listOf("com.ahd.jaib", "com.jaib.wallet", "com.jaib.app"),
                keywords = listOf("jaib", "ahd.jaib", "جيب", "محفظة جيب")
            ),
            WalletSpec(
                key = "jawali",
                primaryPackage = "com.ama.wecashmobileapp",
                packageCandidates = listOf(
                    "com.ama.wecashmobileapp",
                    "com.wecash.jawali",
                    "com.weys.jawali",
                    "com.jawali.wallet",
                    "com.jawali.app"
                ),
                keywords = listOf("jawali", "jawaly", "wecash", "جوالي", "محفظة جوالي")
            ),
            WalletSpec(
                key = "onecash",
                primaryPackage = "com.one.onecustomer",
                packageCandidates = listOf(
                    "com.one.onecustomer",
                    "com.one.onemerchant",
                    "com.one.oneagent",
                    "com.onecash.yemen",
                    "com.onecash.app",
                    "com.onecash.wallet"
                ),
                keywords = listOf("onecash", "one cash", "onecustomer", "ون كاش", "ونكاش", "محفظة ون كاش")
            ),
            WalletSpec(
                key = "floosak",
                primaryPackage = "co.ysys.floosak",
                packageCandidates = listOf(
                    "co.ysys.floosak",
                    "com.ysys.floosak",
                    "com.floosak.app",
                    "com.floosak.wallet",
                    "com.qcb.floosak"
                ),
                keywords = listOf("floosak", "flosak", "فلوسك", "محفظة فلوسك")
            ),
            WalletSpec(
                key = "kuraimi",
                primaryPackage = "com.kuraimi.mfloos",
                packageCandidates = listOf("com.kuraimi.mfloos", "com.alkuraimi.jawwali", "com.kuraimi.wallet"),
                keywords = listOf("kuraimi", "mfloos", "الكريمي", "ام فلوس", "إم فلوس")
            ),
            WalletSpec(
                key = "cash",
                primaryPackage = "com.tamkeen.cash",
                packageCandidates = listOf("com.tamkeen.cash", "com.cash.wallet"),
                keywords = listOf("tamkeen.cash", "محفظة كاش", "كاش")
            ),
            WalletSpec(
                key = "mobilemoney",
                primaryPackage = "com.cacbank.mobilemoney",
                packageCandidates = listOf("com.cacbank.mobilemoney", "com.mobilemoney.yemen"),
                keywords = listOf("mobilemoney", "mobile money", "موبايل موني")
            ),
            WalletSpec(
                key = "sabacash",
                primaryPackage = "com.sabacash.app",
                packageCandidates = listOf("com.sabacash.app", "com.sabacash.wallet"),
                keywords = listOf("sabacash", "saba cash", "سبأ كاش", "سبا كاش")
            ),
            WalletSpec(
                key = "whatsapp",
                primaryPackage = "com.whatsapp",
                packageCandidates = listOf("com.whatsapp", "com.whatsapp.w4b"),
                keywords = listOf("whatsapp", "wa.me", "واتساب", "واتس")
            )
        )

        val BLOCKED_LAUNCHER_PACKAGES = setOf(
            "com.google.android.googlequicksearchbox",
            "com.google.android.apps.searchlite",
            "com.google.android.gms",
            "com.android.chrome",
            "com.chrome.beta",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.opera.browser",
            "com.ucmobile.intl"
        )

        private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+$")

        fun isBlockedLauncherPackage(pkg: String?): Boolean {
            val clean = pkg?.trim()?.lowercase().orEmpty()
            return clean.isBlank() || clean in BLOCKED_LAUNCHER_PACKAGES
        }

        fun extractRealTargetPackage(rawUrl: String?, fallbackUrl: String? = null): String? {
            if (!rawUrl.isNullOrBlank()) {
                val lower = rawUrl.lowercase()
                if (lower.startsWith("intent://")) {
                    val hostCandidate = rawUrl.substringAfter("intent://", "")
                        .substringBefore("#Intent")
                        .substringBefore('/')
                        .substringBefore('?')
                        .trim()
                    if (PACKAGE_NAME_REGEX.matches(hostCandidate) && !isBlockedLauncherPackage(hostCandidate)) {
                        return hostCandidate
                    }
                }
                val parsedUri = runCatching { Uri.parse(rawUrl) }.getOrNull()
                val directId = parsedUri?.getQueryParameter("id")?.trim()
                if (!directId.isNullOrBlank() && PACKAGE_NAME_REGEX.matches(directId) && !isBlockedLauncherPackage(directId)) {
                    return directId
                }
            }
            if (!fallbackUrl.isNullOrBlank()) {
                val fbUri = runCatching { Uri.parse(fallbackUrl) }.getOrNull()
                val fbId = fbUri?.getQueryParameter("id")?.trim()
                if (!fbId.isNullOrBlank() && PACKAGE_NAME_REGEX.matches(fbId) && !isBlockedLauncherPackage(fbId)) {
                    return fbId
                }
            }
            if (!rawUrl.isNullOrBlank()) {
                val pkgMatch = Regex("(?:^|;)package=([^;]+)").find(rawUrl)?.groupValues?.getOrNull(1)?.trim()
                if (!pkgMatch.isNullOrBlank() && PACKAGE_NAME_REGEX.matches(pkgMatch) && !isBlockedLauncherPackage(pkgMatch)) {
                    return pkgMatch
                }
            }
            return null
        }

        private const val WALLET_TRACKER_JS = """
            (function(){
              if(window.__alkamelWalletTrackerInstalled) return;
              window.__alkamelWalletTrackerInstalled = true;
              var WALLET_PKG_BY_KEY = {
                jaib: 'com.ahd.jaib',
                jawali: 'com.ama.wecashmobileapp',
                jawaly: 'com.ama.wecashmobileapp',
                onecash: 'com.one.onecustomer',
                floosak: 'co.ysys.floosak',
                kuraimi: 'com.kuraimi.mfloos',
                cash: 'com.tamkeen.cash',
                mobilemoney: 'com.cacbank.mobilemoney',
                sabacash: 'com.sabacash.app'
              };
              function cardContextFrom(el){
                var cur = el;
                for(var i=0;i<6 && cur;i++){
                  var txt = (cur.innerText || cur.textContent || '').trim();
                  if(txt.length >= 6 && txt.length <= 280 && /جيب|جوالي|ون\s*كاش|فلوسك|الكريمي|كاش|سبأ|موبايل|jaib|jawali|jawaly|one\s*cash|floosak|kuraimi|mfloos/i.test(txt)){
                    return txt.replace(/\s+/g,' ').slice(0,220);
                  }
                  cur = cur.parentElement;
                }
                return (el && (el.innerText || el.getAttribute('aria-label') || el.getAttribute('title') || '')) || '';
              }
              function extractPkgFromHref(href, key){
                var h = String(href || '');
                var mHost = h.match(/^intent:\/\/([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)(?:[\/#?]|$)/);
                if(mHost && mHost[1] && mHost[1].toLowerCase() !== 'com.google.android.googlequicksearchbox'){
                  return mHost[1];
                }
                var mId = h.match(/(?:id=|id%3D)([a-zA-Z0-9_]+(?:\.[a-zA-Z0-9_]+)+)/i);
                if(mId && mId[1] && mId[1].toLowerCase() !== 'com.google.android.googlequicksearchbox'){
                  return mId[1];
                }
                var k = String(key || '').toLowerCase().trim();
                return WALLET_PKG_BY_KEY[k] || '';
              }
              function extractFallbackFromHref(href){
                var h = String(href || '');
                var m = h.match(/S\.browser_fallback_url=([^;]+)/);
                if(!m || !m[1]) return '';
                try { return decodeURIComponent(m[1]); } catch(e) { return m[1]; }
              }
              function rewriteGoogleQuickSearchLinks(){
                try{
                  var links = document.querySelectorAll('a[href*="com.google.android.googlequicksearchbox"], a[data-public-open]');
                  for(var i=0;i<links.length;i++){
                    var a = links[i];
                    var href = a.getAttribute('href') || '';
                    var key = (a.getAttribute('data-public-open') || '').toLowerCase().trim();
                    var realPkg = extractPkgFromHref(href, key);
                    if(realPkg && href.indexOf('com.google.android.googlequicksearchbox') !== -1){
                      var fixed = href.replace(/package=com\.google\.android\.googlequicksearchbox/gi, 'package=' + realPkg);
                      a.setAttribute('href', fixed);
                    }
                  }
                }catch(e){}
              }
              function capture(ev){
                try{
                  var t = ev.target && ev.target.closest ? ev.target.closest('button,a,[onclick]') : ev.target;
                  if(!t) return;
                  var ctx = cardContextFrom(t);
                  if(ctx && window.CardWalletBridge && typeof window.CardWalletBridge.rememberWalletContext === 'function'){
                    window.CardWalletBridge.rememberWalletContext(ctx);
                  }
                }catch(e){}
              }
              function interceptWalletClick(ev){
                try{
                  var a = ev.target && ev.target.closest ? ev.target.closest('a[data-public-open],a[href^="intent://"],a[href*="com.google.android.googlequicksearchbox"]') : null;
                  if(!a) return;
                  var key = (a.getAttribute('data-public-open') || '').toLowerCase().trim();
                  var href = a.getAttribute('href') || '';
                  var realPkg = extractPkgFromHref(href, key);
                  if(!realPkg && !key) return;
                  var num = (a.getAttribute('data-number') || '').trim();
                  if(!num){
                    var box = a.closest ? a.closest('.wallet-card,.number-box,article,section,div') : null;
                    var numEl = box ? box.querySelector('.number-value,[data-number]') : null;
                    if(numEl) num = (numEl.getAttribute('data-number') || numEl.textContent || '').replace(/[^0-9+]/g,'').trim();
                  }
                  var fb = extractFallbackFromHref(href);
                  var ctx = cardContextFrom(a);
                  if(ctx && window.CardWalletBridge && typeof window.CardWalletBridge.rememberWalletContext === 'function'){
                    window.CardWalletBridge.rememberWalletContext(ctx);
                  }
                  if(window.CardWalletBridge && typeof window.CardWalletBridge.copyAndOpenWallet === 'function'){
                    ev.preventDefault();
                    ev.stopImmediatePropagation();
                    try{
                      var origText = a.getAttribute('data-orig-label') || a.textContent || 'نسخ وفتح';
                      a.setAttribute('data-orig-label', origText);
                      a.textContent = 'تم النسخ ✓';
                      setTimeout(function(){ a.textContent = origText; }, 1600);
                    }catch(e){}
                    window.CardWalletBridge.copyAndOpenWallet(num, key, realPkg, fb);
                  }
                }catch(e){}
              }
              rewriteGoogleQuickSearchLinks();
              if(window.MutationObserver && document.body){
                new MutationObserver(rewriteGoogleQuickSearchLinks).observe(document.body, { childList: true, subtree: true });
              }
              document.addEventListener('pointerdown', capture, true);
              document.addEventListener('click', interceptWalletClick, true);
              document.addEventListener('click', capture, true);
            })();
        """
    }

    private inner class WalletBridge {
        @JavascriptInterface
        fun rememberWalletContext(text: String?) {
            val clean = text?.trim().orEmpty()
            if (clean.isNotEmpty()) {
                lastWalletHint = clean
                lastWalletHintAtMs = System.currentTimeMillis()
            }
        }

        @JavascriptInterface
        fun copyAndOpenWallet(number: String?, walletKey: String?, targetPkg: String?, fallbackUrl: String?) {
            activity.runOnUiThread {
                val cleanNumber = number?.trim().orEmpty()
                if (cleanNumber.isNotEmpty()) {
                    runCatching {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("رقم المحفظة", cleanNumber))
                        Toast.makeText(activity, "تم نسخ الرقم $cleanNumber وجاري فتح المحفظة", Toast.LENGTH_SHORT).show()
                    }
                }
                val cleanKey = walletKey?.trim()?.lowercase().orEmpty()
                val explicitPkg = targetPkg?.trim()?.takeIf { !isBlockedLauncherPackage(it) && PACKAGE_NAME_REGEX.matches(it) }
                    ?: extractRealTargetPackage(null, fallbackUrl)
                val spec = WALLET_SPECS.firstOrNull { it.key == cleanKey }
                    ?: matchWalletSpec(explicitPkg, cleanKey, fallbackUrl, recentWalletHint())
                if (!launchWalletDirectlyOrStore(spec, explicitPkg)) {
                    showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
                }
            }
        }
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
    private var hasLoadedSuccessfully = false
    @Volatile private var lastWalletHint: String = ""
    @Volatile private var lastWalletHintAtMs: Long = 0L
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
            text = "تعذر تحميل صفحة خطوات شراء الكروت.\nتأكد من اتصالك بشبكة الكامل ثم أعد المحاولة."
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
        val alreadyLoadedSame = hasLoadedSuccessfully &&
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

    fun close(notifyClosed: Boolean = true) {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        hadMainFrameError = false
        hideSoftKeyboard()
        cardWeb?.clearFocus()
        rootView.clearFocus()
        rootView.visibility = View.GONE
        cardWeb?.stopLoading()
        showLoading(false)
        hideError()
        if (notifyClosed) onClosed()
    }

    fun onResume() {
        val wv = cardWeb ?: return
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
            } else if (wv.progress >= 95 || hasLoadedSuccessfully) {
                showLoading(false)
            }
        }
    }

    fun onPause() {
        cardWeb?.onPause()
    }

    fun destroy() {
        mainHandler.removeCallbacks(hideLoadingTimeout)
        cardWeb?.apply {
            removeJavascriptInterface("CardWalletBridge")
            stopLoading()
            loadUrl("about:blank")
            destroy()
        }
        cardWeb = null
        hasLoadedSuccessfully = false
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

            addJavascriptInterface(WalletBridge(), "CardWalletBridge")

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
                        hasLoadedSuccessfully = true
                        view?.evaluateJavascript(WALLET_TRACKER_JS, null)
                        val pageTitle = view?.title?.trim().orEmpty()
                        val looksLikeUrl = pageTitle.startsWith("http", ignoreCase = true) ||
                            pageTitle.contains("k.net", ignoreCase = true) ||
                            pageTitle.contains("k.com", ignoreCase = true) ||
                            pageTitle.contains(".html", ignoreCase = true) ||
                            pageTitle.contains("://")
                        titleView.text = if (pageTitle.isNotBlank() && !looksLikeUrl) {
                            pageTitle
                        } else {
                            "خطوات شراء الكروت"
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
                        hasLoadedSuccessfully = false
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
                        hasLoadedSuccessfully = false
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
                        hasLoadedSuccessfully = false
                        val code = errorResponse?.statusCode ?: 0
                        showError("تعذر فتح صفحة خطوات شراء الكروت (رمز الخطأ: $code).\nيرجى المحاولة مرة أخرى.")
                    }
                }
            }
        }
        cardWeb = wv
        webContainer.addView(wv, 0, FrameLayout.LayoutParams(-1, -1))
    }

    private fun recentWalletHint(): String {
        val age = System.currentTimeMillis() - lastWalletHintAtMs
        return if (age in 0..8000L) lastWalletHint else ""
    }

    private fun isSearchEngineUrl(uri: Uri): Boolean {
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path?.lowercase().orEmpty()
        return ((host.contains("google.") && (path.startsWith("/search") || path.startsWith("/m"))) ||
            (host == "play.google.com" && path.startsWith("/store/search")) ||
            host.contains("bing.com") || host.contains("duckduckgo.com"))
    }

    private fun matchWalletSpec(vararg rawHints: String?): WalletSpec? {
        val combined = rawHints.filterNotNull().joinToString(" ").lowercase()
        if (combined.isBlank()) return null
        for (spec in WALLET_SPECS) {
            if (spec.packageCandidates.any { combined.contains(it.lowercase()) } ||
                spec.keywords.any { combined.contains(it.lowercase()) }
            ) {
                return spec
            }
        }
        return null
    }

    private fun launchWalletDirectlyOrStore(spec: WalletSpec?, explicitPkg: String? = null): Boolean {
        val tried = mutableSetOf<String>()
        val safeExplicitPkg = explicitPkg?.trim()?.takeIf { !isBlockedLauncherPackage(it) }

        if (!safeExplicitPkg.isNullOrBlank()) {
            tried.add(safeExplicitPkg)
            if (tryLaunchPackage(safeExplicitPkg)) return true
        }

        if (spec != null) {
            for (pkg in spec.packageCandidates) {
                if (!isBlockedLauncherPackage(pkg) && tried.add(pkg) && tryLaunchPackage(pkg)) {
                    return true
                }
            }
            val dynamicPkg = findInstalledWalletPackage(spec)
            if (!dynamicPkg.isNullOrBlank() && !isBlockedLauncherPackage(dynamicPkg) && tried.add(dynamicPkg) && tryLaunchPackage(dynamicPkg)) {
                return true
            }
            val storePkg = safeExplicitPkg?.takeIf { it.contains('.') } ?: spec.primaryPackage
            if (!isBlockedLauncherPackage(storePkg) && openPlayStoreFallback(storePkg)) {
                Toast.makeText(activity, "تطبيق المحفظة غير مثبت؛ تم فتح صفحة التطبيق في المتجر", Toast.LENGTH_SHORT).show()
                return true
            }
            return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
        }

        if (!safeExplicitPkg.isNullOrBlank()) {
            val dynamicByPkg = findInstalledPackageByToken(safeExplicitPkg.substringAfterLast('.'))
            if (!dynamicByPkg.isNullOrBlank() && !isBlockedLauncherPackage(dynamicByPkg) && tried.add(dynamicByPkg) && tryLaunchPackage(dynamicByPkg)) {
                return true
            }
            if (openPlayStoreFallback(safeExplicitPkg)) {
                Toast.makeText(activity, "تطبيق المحفظة غير مثبت؛ تم فتح صفحة التطبيق في المتجر", Toast.LENGTH_SHORT).show()
                return true
            }
            return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
        }

        return false
    }

    private fun findInstalledWalletPackage(spec: WalletSpec): String? {
        val pm = activity.packageManager
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrNull() ?: return null
        val selfPkg = activity.packageName
        for (app in installed) {
            val pkg = app.packageName ?: continue
            if (pkg == selfPkg) continue
            val lowerPkg = pkg.lowercase()
            val label = runCatching { pm.getApplicationLabel(app)?.toString().orEmpty() }.getOrDefault("").lowercase()
            val matched = spec.keywords.any { kw ->
                val cleanKw = kw.lowercase()
                cleanKw.length >= 3 && (lowerPkg.contains(cleanKw) || label.contains(cleanKw))
            }
            if (matched && pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg
            }
        }
        return null
    }

    private fun findInstalledPackageByToken(token: String): String? {
        val clean = token.lowercase().trim()
        if (clean.length < 4) return null
        val pm = activity.packageManager
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrNull() ?: return null
        val selfPkg = activity.packageName
        for (app in installed) {
            val pkg = app.packageName ?: continue
            if (pkg == selfPkg) continue
            val lowerPkg = pkg.lowercase()
            val label = runCatching { pm.getApplicationLabel(app)?.toString().orEmpty() }.getOrDefault("").lowercase()
            if ((lowerPkg.contains(clean) || label.contains(clean)) && pm.getLaunchIntentForPackage(pkg) != null) {
                return pkg
            }
        }
        return null
    }

    private fun handleNavigationUri(uri: Uri): Boolean {
        val rawUrl = uri.toString().trim()
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()

        if ((scheme == "http" || scheme == "https") && host in INTERNAL_HOSTS) {
            return false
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

        if (scheme == "intent") {
            return openIntentUriWithFallbacks(rawUrl)
        }

        val hint = recentWalletHint()

        // Intercept Play Store app links (market://details?id=... or https://play.google.com/store/apps/details?id=...)
        // and launch the installed wallet app directly first before ever falling back to Play Store.
        if (scheme == "market" || (host == "play.google.com" && uri.path?.startsWith("/store/apps/details") == true)) {
            val pkg = uri.getQueryParameter("id")?.trim()
            val spec = matchWalletSpec(pkg, rawUrl, hint)
            if (launchWalletDirectlyOrStore(spec, pkg)) {
                return true
            }
            if (tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
            return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
        }

        // Intercept search engine URLs (e.g. google.com/search?q=... or play.google.com/store/search?q=...)
        // so tapping «نسخ وفتح» NEVER sends the user to Google Search when a wallet app is targeted!
        if (isSearchEngineUrl(uri)) {
            val q = uri.getQueryParameter("q").orEmpty()
            val spec = matchWalletSpec(q, rawUrl, hint)
            if (spec != null) {
                return launchWalletDirectlyOrStore(spec, null)
            }
            return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
        }

        // If this is a custom scheme or URL matching a known wallet, try launching the real app directly first
        val walletSpec = matchWalletSpec(scheme, host, rawUrl, hint)
        if (scheme.isNotBlank() && scheme != "http" && scheme != "https") {
            // Try direct custom scheme intent first ONLY if a non-browser app handles it
            if (tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
            if (walletSpec != null) {
                return launchWalletDirectlyOrStore(walletSpec, null)
            }
            val dynamicPkg = findInstalledPackageByToken(scheme)
            if (!dynamicPkg.isNullOrBlank() && tryLaunchPackage(dynamicPkg)) {
                return true
            }
            return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
        }

        // For external https:// wallet links (or wallet web fallback), check if the wallet app itself is installed first
        if (walletSpec != null && walletSpec.key != "whatsapp") {
            if (launchWalletDirectlyOrStore(walletSpec, null)) {
                return true
            }
        }

        // Standard external https:// links (e.g. WhatsApp wa.me)
        if (tryStartActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
            return true
        }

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

        val fallbackUrl = parsed?.getStringExtra("browser_fallback_url")?.takeIf { it.isNotBlank() }
            ?: extractIntentToken(rawUrl, "S.browser_fallback_url")?.let { Uri.decode(it) }
        val rawIntentPkg = parsed?.`package`?.takeIf { it.isNotBlank() }
            ?: extractIntentToken(rawUrl, "package")
        val realPkg = extractRealTargetPackage(rawUrl, fallbackUrl)
            ?: rawIntentPkg?.takeIf { !isBlockedLauncherPackage(it) }
        val innerScheme = extractIntentToken(rawUrl, "scheme")?.lowercase()
        val hint = recentWalletHint()
        val spec = matchWalletSpec(realPkg, innerScheme, rawUrl, fallbackUrl, hint)

        // 1. Always launch the REAL wallet package directly (NEVER com.google.android.googlequicksearchbox!)
        if (!realPkg.isNullOrBlank() && tryLaunchPackage(realPkg)) {
            return true
        }

        // 2. Try verified package aliases & installed app discovery for the matched wallet
        if (spec != null) {
            for (candidate in spec.packageCandidates) {
                if (candidate != realPkg && tryLaunchPackage(candidate)) {
                    return true
                }
            }
            val dynamicPkg = findInstalledWalletPackage(spec)
            if (!dynamicPkg.isNullOrBlank() && tryLaunchPackage(dynamicPkg)) {
                return true
            }
        }

        // 3. Try the parsed intent directly ONLY when it does NOT target Google Search / a browser
        if (parsed != null && !isBlockedLauncherPackage(parsed.`package`) && innerScheme != "android-app") {
            if (tryStartActivity(parsed)) {
                return true
            }
        }

        // 4. Try opening a non-blocked inner custom scheme (skip android-app which resolves to Google app!)
        if (!innerScheme.isNullOrBlank() &&
            innerScheme !in setOf("intent", "http", "https", "android-app")
        ) {
            val schemeTarget = buildInnerSchemeUri(rawUrl, innerScheme)
            if (!realPkg.isNullOrBlank()) {
                val scoped = Intent(Intent.ACTION_VIEW, schemeTarget).apply {
                    setPackage(realPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (tryStartActivity(scoped)) return true
            }
            if (tryStartActivity(Intent(Intent.ACTION_VIEW, schemeTarget).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))) {
                return true
            }
        }

        // 5. Open Google Play Store page for the real wallet package (NEVER redirect to Google Search!)
        val storePkg = realPkg ?: spec?.primaryPackage
        if (!storePkg.isNullOrBlank() && !isBlockedLauncherPackage(storePkg) && openPlayStoreFallback(storePkg)) {
            Toast.makeText(activity, "تطبيق المحفظة غير مثبت؛ تم فتح صفحة التطبيق في المتجر", Toast.LENGTH_SHORT).show()
            return true
        }

        // 6. Only use S.browser_fallback_url if it is NOT a search engine URL
        if (!fallbackUrl.isNullOrBlank()) {
            val fbUri = runCatching { Uri.parse(fallbackUrl) }.getOrNull()
            if (fbUri != null && !isSearchEngineUrl(fbUri) &&
                tryStartActivity(Intent(Intent.ACTION_VIEW, fbUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ) {
                return true
            }
        }

        Log.w("AlkamelNet", "All fallbacks failed for intent URI: $rawUrl")
        return showLinkError("تطبيق المحفظة غير مثبت على جهازك حالياً")
    }

    private fun tryLaunchPackage(packageName: String): Boolean {
        if (isBlockedLauncherPackage(packageName)) return false
        val launchIntent = runCatching {
            activity.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return tryStartActivity(launchIntent)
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
        hasLoadedSuccessfully = false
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
