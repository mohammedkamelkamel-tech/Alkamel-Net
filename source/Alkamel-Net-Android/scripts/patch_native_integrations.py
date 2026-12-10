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
                                if (scheme == "about" || scheme == "javascript") return false
                                if ((scheme == "http" || scheme == "https") && uri.host?.lowercase()?.let { it in allowedHosts } == true) {
                                    runOnUiThread { if (!isFinishing && !isDestroyed) web.loadUrl(uri.toString()) }
                                    return true
                                }
                                try {
                                    val intent = if (scheme == "intent") {
                                        Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                                    } else {
                                        Intent(Intent.ACTION_VIEW, uri)
                                    }
                                    this@MainActivity.startActivity(intent)
                                } catch (e: Exception) {
                                    Log.w("AlkamelNet", "Unable to open card purchase external target: $uri", e)
                                    Toast.makeText(this@MainActivity, "تعذر فتح تطبيق المحفظة. تأكد من تثبيته ثم حاول مرة أخرى.", Toast.LENGTH_LONG).show()
                                } finally {
                                    popupView?.post { popupView?.stopLoading(); popupView?.destroy() }
                                }
                                return true
                            }
                        }
                    }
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

main.write_text(s, encoding="utf-8")
check = main.read_text(encoding="utf-8")
for marker in ("fun sendContestSms(answer: String)", "private fun dispatchContestSms(digits: String)", "override fun onCreateWindow(", "settings.setSupportMultipleWindows(true)"):
    if marker not in check:
        raise SystemExit("Native integration validation failed: " + marker)
if 'android:name="android.permission.SEND_SMS"' not in manifest.read_text(encoding="utf-8"):
    raise SystemExit("Native integration validation failed: SEND_SMS permission missing")
print("PASS - contest SMS bridge and permission flow, sent-result callback, and external wallet popup handling integrated")
