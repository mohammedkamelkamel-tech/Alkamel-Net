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

    # 2. Queries for SMS fallback and opening downloaded files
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
    if "cardPurchaseOverlay" in text and "sendContestSms" in text and "downloadHelper" in text:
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

    # 1. allowedHosts + fields + SMS broadcast receiver
    fields_block = '''    private val allowedHosts = setOf("k.com", "k.net", "www.k.net", "30.30.30.30", "30.10.10.10", "10.10.10.10")
    private lateinit var downloadHelper: DirectDownloadHelper
    private lateinit var cardPurchaseOverlay: CardPurchaseOverlay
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

    # 3. Route http(s)://k.net/Card.html to CardPurchaseOverlay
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
        '                                cardPurchaseOverlay.open(uri.toString())\n'
        '                            }\n'
        '                        }\n'
        '                        return true\n'
        '                    }\n'
        '                    if (uri.scheme == "http" && uri.host in allowedHosts) return false',
        "shouldOverrideUrlLoading Card.html route",
    )

    # 4. Attach overlay, download helper, download banner, and SMS receiver in onCreate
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
        '            onClosed = { }\n'
        '        )\n'
        '        downloadBanner = buildDownloadBanner()\n'
        '        root.addView(web, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(loading, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))\n'
        '        root.addView(cardPurchaseOverlay.rootView, FrameLayout.LayoutParams(-1, -1))\n'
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

    # 6. Bridge methods (openCardPurchase + sendContestSms)
    bridge_addition = '''        @JavascriptInterface
        fun openCardPurchase() {
            runOnUiThread {
                if (!isFinishing && !isDestroyed && ::cardPurchaseOverlay.isInitialized) {
                    cardPurchaseOverlay.open(CardPurchaseOverlay.CARD_PURCHASE_URL)
                }
            }
        }

        @JavascriptInterface
        fun sendContestSms(answer: String) {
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

        @JavascriptInterface
        fun externalPlayer(url: String, packageName: String) {'''
    text = replace_once(
        text,
        '        @JavascriptInterface\n        fun externalPlayer(url: String, packageName: String) {',
        bridge_addition,
        "Bridge methods",
    )

    # 7. Helper methods + CardPurchase back handling before onBackPressed
    helpers_and_back = '''    private fun registerSmsSentReceiver() {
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
            if (!isFinishing && !isDestroyed && ::web.isInitialized) {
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
        if (::cardPurchaseOverlay.isInitialized && cardPurchaseOverlay.handleBack()) {
            return
        }'''
    text = replace_once(
        text,
        '    @Suppress("DEPRECATION")\n    override fun onBackPressed() {',
        helpers_and_back,
        "onBackPressed",
    )

    # 8. Lifecycle hooks (onResume, onPause, onDestroy)
    text = replace_once(
        text,
        '        commandWeb?.onResume()\n        if (requestNotificationsOnResume) {',
        '        commandWeb?.onResume()\n        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onResume()\n        if (requestNotificationsOnResume) {',
        "onResume",
    )
    text = replace_once(
        text,
        '        commandWeb?.onPause()\n        super.onPause()',
        '        commandWeb?.onPause()\n        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.onPause()\n        super.onPause()',
        "onPause",
    )
    text = replace_once(
        text,
        '    override fun onDestroy() {\n        // Keep LAN workers alive when Android backgrounds/recreates the Activity.',
        '    override fun onDestroy() {\n'
        '        mainHandler.removeCallbacks(hideBannerRunnable)\n'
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
        '        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.destroy()\n        if (::web.isInitialized) {\n            web.removeJavascriptInterface("AndroidBridge")',
        "onDestroy cardPurchaseOverlay",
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
