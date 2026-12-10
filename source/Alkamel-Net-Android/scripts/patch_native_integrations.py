#!/usr/bin/env python3
from pathlib import Path
import sys

project = Path(sys.argv[1])
main = project / "app/src/main/java/com/alkamel/network/MainActivity.kt"
manifest = project / "app/src/main/AndroidManifest.xml"
if not main.is_file() or not manifest.is_file():
    raise SystemExit("Android project files are missing")
s = main.read_text(encoding="utf-8")

def once(old, new, label):
    global s
    count = s.count(old)
    if count == 0:
        if new in s:
            return
        raise SystemExit("Could not locate insertion point: " + label)
    if count != 1:
        raise SystemExit(f"Expected one insertion point for {label}, found {count}")
    s = s.replace(old, new, 1)

if "import android.telephony.SmsManager" not in s:
    once("import android.net.Uri\n", "import android.net.Uri\nimport android.telephony.SmsManager\n", "SmsManager import")

once(
    "    private val voicePermissionRequest = 7412\n",
    """    private val voicePermissionRequest = 7412
    private val contestSmsPermissionRequest = 7417
    private val contestSmsSentAction = "com.alkamel.network.CONTEST_SMS_SENT"
    private var pendingContestSmsDigits: String? = null
    private var contestSmsReceiverRegistered = false
    private val contestSmsSentReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != contestSmsSentAction) return
            val body = intent.getStringExtra("contest_sms_body").orEmpty()
            if (resultCode == Activity.RESULT_OK) {
                notifyContestSmsResult("sent", "تم إرسال الإجابة ($body) إلى رقم المسابقة.", body)
            } else {
                notifyContestSmsResult("error", "لم يتمكن الهاتف من إرسال الرسالة النصية. تحقق من الشريحة والرصيد والتغطية.", body)
            }
        }
    }
""",
    "contest SMS activity state"
)

once(
    "        super.onCreate(savedInstanceState)\n",
    """        super.onCreate(savedInstanceState)
        try {
            val contestSmsFilter = IntentFilter(contestSmsSentAction)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(contestSmsSentReceiver, contestSmsFilter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(contestSmsSentReceiver, contestSmsFilter)
            }
            contestSmsReceiverRegistered = true
        } catch (e: Exception) {
            Log.w("AlkamelNet", "Unable to register contest SMS result receiver", e)
        }
""",
    "contest SMS receiver registration"
)

once(
    "            settings.javaScriptCanOpenWindowsAutomatically = false\n            settings.setSupportMultipleWindows(false)\n",
    "            settings.javaScriptCanOpenWindowsAutomatically = true\n            settings.setSupportMultipleWindows(true)\n",
    "WebView popup settings"
)

popup = r'''                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?
                ): Boolean {
                    val message = resultMsg ?: return false
                    val transport = message.obj as? WebView.WebViewTransport ?: return false
                    val hitUrl = view?.hitTestResult?.extra
                    if (!hitUrl.isNullOrBlank()) {
                        val hitUri = runCatching { Uri.parse(hitUrl) }.getOrNull()
                        if (hitUri != null && handleExternalNavigation(hitUri)) return false
                    }
                    fun disposePopup(target: WebView) {
                        runCatching { root.removeView(target) }
                        runCatching { target.stopLoading() }
                        runCatching { target.destroy() }
                    }
                    val popup = WebView(this@MainActivity).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.javaScriptCanOpenWindowsAutomatically = true
                        settings.setSupportMultipleWindows(false)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                popupView: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val uri = request?.url ?: return false
                                val scheme = uri.scheme?.lowercase().orEmpty()
                                if (scheme == "about" || scheme == "javascript" || scheme == "data") return false
                                if (isInternalWebUrl(uri)) {
                                    runOnUiThread {
                                        if (!isFinishing && !isDestroyed) web.loadUrl(uri.toString())
                                        popupView?.let { disposePopup(it) }
                                    }
                                    return true
                                }
                                val handled = handleExternalNavigation(uri)
                                if (handled) popupView?.post { popupView?.let { disposePopup(it) } }
                                return handled
                            }
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onCloseWindow(window: WebView?) {
                                window?.let { disposePopup(it) }
                            }
                        }
                    }
                    root.addView(popup, FrameLayout.LayoutParams(1, 1))
                    transport.webView = popup
                    message.sendToTarget()
                    return true
                }
'''
once(
    """                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    Log.d("AlkamelNet-Web", "${message.message()} -- ${message.sourceId()}:${message.lineNumber()}")
                    return true
                }
""",
    """                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    Log.d("AlkamelNet-Web", "${message.message()} -- ${message.sourceId()}:${message.lineNumber()}")
                    return true
                }
""" + popup,
    "WebChromeClient popup handler"
)

bridge_method = r'''    inner class Bridge {
        @JavascriptInterface
        fun sendContestSms(answer: String) {
            val digits = StringBuilder()
            answer.forEach { ch ->
                when (ch) {
                    in '0'..'9' -> digits.append(ch)
                    in '\u0660'..'\u0669' -> digits.append(('0'.code + ch.code - '\u0660'.code).toChar())
                    in '\u06F0'..'\u06F9' -> digits.append(('0'.code + ch.code - '\u06F0'.code).toChar())
                }
            }
            runOnUiThread {
                val clean = digits.toString()
                if (clean.isEmpty()) {
                    notifyContestSmsResult("error", "يرجى إدخال الإجابة بالأرقام فقط.", "")
                    return@runOnUiThread
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    checkSelfPermission(android.Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED
                ) {
                    pendingContestSmsDigits = clean
                    requestPermissions(arrayOf(android.Manifest.permission.SEND_SMS), contestSmsPermissionRequest)
                } else {
                    dispatchContestSms(clean)
                }
            }
        }
'''
once("    inner class Bridge {\n", bridge_method, "sendContestSms JavaScript bridge")

permission_branch = r'''        if (requestCode == contestSmsPermissionRequest) {
            val digits = pendingContestSmsDigits
            pendingContestSmsDigits = null
            if (digits.isNullOrBlank()) return
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                dispatchContestSms(digits)
            } else {
                notifyContestSmsResult("error", "يلزم السماح بإذن الرسائل النصية لإرسال إجابة المسابقة.", "ج$digits")
            }
            return
        }
'''
once("        if (requestCode == voicePermissionRequest) {\n", permission_branch + "        if (requestCode == voicePermissionRequest) {\n", "contest SMS permission callback")

dispatch = r'''    private fun dispatchContestSms(digits: String) {
        val body = "ج$digits"
        try {
            @Suppress("DEPRECATION")
            val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(SmsManager::class.java)
            } else {
                SmsManager.getDefault()
            } ?: throw IllegalStateException("خدمة الرسائل النصية غير متوفرة")
            val sentIntent = Intent(contestSmsSentAction).apply {
                setPackage(packageName)
                putExtra("contest_sms_body", body)
            }
            val sentPendingIntent = PendingIntent.getBroadcast(
                this,
                7418,
                sentIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            notifyContestSmsResult("sending", "جارٍ إرسال الإجابة ($body) إلى 772072056…", body)
            manager.sendTextMessage("772072056", null, body, sentPendingIntent, null)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Contest SMS send failed", e)
            notifyContestSmsResult("error", "تعذر بدء إرسال الرسالة النصية. تحقق من الشريحة والرصيد وصلاحية الرسائل.", body)
        }
    }

    private fun notifyContestSmsResult(status: String, message: String, body: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::web.isInitialized) {
                web.evaluateJavascript(
                    "window.onContestSmsResult&&window.onContestSmsResult(${JSONObject.quote(status)},${JSONObject.quote(message)},${JSONObject.quote(body)});",
                    null
                )
            }
        }
    }

'''
once("    private fun startVoiceRoom() {\n", dispatch + "    private fun startVoiceRoom() {\n", "contest SMS dispatch helpers")

m = manifest.read_text(encoding="utf-8")
if 'android:name="android.permission.SEND_SMS"' not in m:
    marker = '    <uses-permission android:name="android.permission.INTERNET" />\n'
    if m.count(marker) != 1:
        raise SystemExit("Could not locate INTERNET permission in AndroidManifest.xml")
    m = m.replace(marker, marker + '    <uses-permission android:name="android.permission.SEND_SMS" />\n', 1)
    manifest.write_text(m, encoding="utf-8")

once(
    "    override fun onDestroy() {\n",
    """    override fun onDestroy() {
        if (contestSmsReceiverRegistered) {
            runCatching { unregisterReceiver(contestSmsSentReceiver) }
            contestSmsReceiverRegistered = false
        }
""",
    "contest SMS receiver cleanup"
)


# Keep the JavaScript bridge class and annotated entry points intact under R8.
proguard = project / "app/proguard-rules.pro"
if proguard.is_file():
    p = proguard.read_text(encoding="utf-8")
    keep = "\n# WebView JavaScript bridge: names and methods are called reflectively by JavaScript.\n-keep class com.alkamel.network.MainActivity$Bridge { *; }\n-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }\n"
    if "MainActivity$Bridge" not in p:
        proguard.write_text(p + keep, encoding="utf-8")

# Ensure that the bridge is really visible to the page; recover once if WebView
# attached the interface after navigation or R8 changed reflective members.
once(
    "    private var contestSmsReceiverRegistered = false\n",
    "    private var contestSmsReceiverRegistered = false\n    private var bridgeRecoveryAttempted = false\n",
    "bridge recovery state"
)
once(
    """                    super.onPageFinished(view, url)
                    showLoading(false)
                    Log.i("AlkamelNet", "Page finished: $url")
""",
    """                    super.onPageFinished(view, url)
                    showLoading(false)
                    Log.i("AlkamelNet", "Page finished: $url")
                    if (urlIsLocal(url)) {
                        view?.evaluateJavascript("(typeof window.AndroidBridge !== 'undefined' && typeof window.AndroidBridge.sendContestSms === 'function')") { available ->
                            if (available != "true" && !bridgeRecoveryAttempted && !isFinishing && !isDestroyed) {
                                bridgeRecoveryAttempted = true
                                Log.e("AlkamelNet", "Contest JavaScript bridge missing; reattaching and reloading local page once")
                                view?.addJavascriptInterface(Bridge(), "AndroidBridge")
                                view?.post { view?.reload() }
                            } else if (available == "true") {
                                bridgeRecoveryAttempted = false
                            }
                        }
                    }
""",
    "JavaScript bridge availability check"
)

# Route every external navigation from Card.html through Android's app-link resolver.
navigation_old = """                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (uri.host == "appassets.androidplatform.net" && uri.scheme == "https") return false
                    if (uri.scheme == "http" && uri.host in allowedHosts) return false
                    if (uri.scheme == "https" && uri.host == "wa.me" &&
                        uri.path == "/96772072056") {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                        } catch (e: Exception) {
                            Log.e("AlkamelNet", "Unable to open WhatsApp contact", e)
                            Toast.makeText(this@MainActivity, "تعذر فتح واتساب", Toast.LENGTH_SHORT).show()
                        }
                        return true
                    }
                    Log.w("AlkamelNet", "Blocked navigation: $uri")
                    return true
                }
"""
navigation_new = """                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    if (request.isForMainFrame.not()) return false
                    if (isInternalWebUrl(uri)) return false
                    return handleExternalNavigation(uri)
                }
"""
if navigation_old in s:
    s = s.replace(navigation_old, navigation_new, 1)
elif navigation_new not in s:
    raise SystemExit("Could not replace main WebView navigation handler")

helpers = r'''    private fun isInternalWebUrl(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        return (scheme == "https" && host == "appassets.androidplatform.net") ||
            ((scheme == "http" || scheme == "https") && host in allowedHosts)
    }

    private fun handleExternalNavigation(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme.isBlank() || scheme in setOf("about", "javascript", "data", "blob")) return false
        if (isInternalWebUrl(uri)) return false
        try {
            val intent = if (scheme == "intent") {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            Log.i("AlkamelNet", "Opened external target: $uri")
            return true
        } catch (e: Exception) {
            Log.w("AlkamelNet", "External app link failed: $uri", e)
            val fallback = runCatching {
                if (scheme == "intent") Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                    .getStringExtra("browser_fallback_url") else null
            }.getOrNull()
            if (!fallback.isNullOrBlank()) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallback)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    return true
                } catch (fallbackError: Exception) {
                    Log.w("AlkamelNet", "Browser fallback failed: $fallback", fallbackError)
                }
            }
            runOnUiThread {
                Toast.makeText(this, "تعذر فتح تطبيق المحفظة أو الرابط المطلوب. تأكد من تثبيت المحفظة.", Toast.LENGTH_LONG).show()
            }
            return true
        }
    }

'''
if "private fun handleExternalNavigation(uri: Uri)" not in s:
    anchor = "    private fun loadHome() {\n"
    if anchor not in s: raise SystemExit("Could not locate helper insertion point")
    s = s.replace(anchor, helpers + anchor, 1)


main.write_text(s, encoding="utf-8")
check = main.read_text(encoding="utf-8")
for marker in ("fun sendContestSms(answer: String)", "private fun dispatchContestSms(digits: String)", "override fun onCreateWindow(", "settings.setSupportMultipleWindows(true)"):
    if marker not in check:
        raise SystemExit("Native integration validation failed: " + marker)
if 'android:name="android.permission.SEND_SMS"' not in manifest.read_text(encoding="utf-8"):
    raise SystemExit("Native integration validation failed: SEND_SMS permission missing")
print("PASS - contest SMS bridge and permission flow, sent-result callback, and external wallet popup handling integrated")
