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
        "java/com/alkamel/network/CompetitionNotificationManager.kt",
        "java/com/alkamel/network/DirectDownloadHelper.kt",
        "java/com/alkamel/network/DownloadActionReceiver.kt",
        "java/com/alkamel/network/ContestSmsHelper.kt",
        "java/com/alkamel/network/ChatKeepAliveService.kt",
        "java/com/alkamel/network/BackgroundActivationHelper.kt",
        "java/com/alkamel/network/AppBlockVpnService.kt",
        "java/com/alkamel/network/BackgroundKeepAliveReceiver.kt",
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

    if "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in text:
        anchor_bat = '<uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />'
        if anchor_bat not in text:
            anchor_bat = '<uses-permission android:name="android.permission.INTERNET" />'
        text = text.replace(
            anchor_bat,
            anchor_bat + '\n    <uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />',
            1,
        )

    if "android.permission.RECEIVE_BOOT_COMPLETED" not in text:
        anchor_boot = '<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />'
        if anchor_boot not in text:
            anchor_boot = '<uses-permission android:name="android.permission.INTERNET" />'
        text = text.replace(
            anchor_boot,
            anchor_boot + '\n    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />',
            1,
        )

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

    # 2b. Explicit package queries for Yemeni wallets & WhatsApp (Android 11+ package visibility)
    wallet_packages = (
        "com.mxtech.videoplayer.pro",
        "com.ahd.jaib",
        "com.ama.wecashmobileapp",
        "com.one.onecustomer",
        "com.one.onemerchant",
        "co.ysys.floosak",
        "com.kuraimi.mfloos",
        "com.tamkeen.cash",
        "com.cacbank.mobilemoney",
        "com.sabacash.app",
        "com.whatsapp",
        "com.whatsapp.w4b",
    )
    missing_pkgs = [p for p in wallet_packages if f'android:name="{p}"' not in text]
    if missing_pkgs and "</queries>" in text:
        pkg_lines = "".join(f'        <package android:name="{p}" />\n' for p in missing_pkgs)
        text = text.replace("</queries>", pkg_lines + "    </queries>", 1)

    # 3. Network security config and predictive back opt-in on <application>
    if "android:networkSecurityConfig=" not in text:
        text = text.replace(
            'android:usesCleartextTraffic="true">',
            'android:networkSecurityConfig="@xml/network_security_config"\n        android:enableOnBackInvokedCallback="true"\n        android:usesCleartextTraffic="true">',
            1,
        )
    elif "android:enableOnBackInvokedCallback=" not in text:
        text = text.replace(
            'android:usesCleartextTraffic="true">',
            'android:enableOnBackInvokedCallback="true"\n        android:usesCleartextTraffic="true">',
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

    if "android.webkit.WebView.MetricsOptOut" not in text:
        webview_meta = (
            '        <meta-data\n'
            '            android:name="android.webkit.WebView.MetricsOptOut"\n'
            '            android:value="true" />\n'
            '        <meta-data\n'
            '            android:name="android.webkit.WebView.EnableSafeBrowsing"\n'
            '            android:value="false" />\n'
            '    </application>'
        )
        if "</application>" not in text:
            raise SystemExit("Missing </application> tag in AndroidManifest.xml")
        text = text.replace("</application>", webview_meta, 1)

    if ".BackgroundKeepAliveReceiver" not in text:
        receiver_xml = (
            '        <receiver\n'
            '            android:name=".BackgroundKeepAliveReceiver"\n'
            '            android:enabled="true"\n'
            '            android:exported="true">\n'
            '            <intent-filter>\n'
            '                <action android:name="android.intent.action.BOOT_COMPLETED" />\n'
            '                <action android:name="android.intent.action.LOCKED_BOOT_COMPLETED" />\n'
            '                <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />\n'
            '                <action android:name="android.intent.action.QUICKBOOT_POWERON" />\n'
            '                <action android:name="com.htc.intent.action.QUICKBOOT_POWERON" />\n'
            '                <action android:name="com.alkamel.network.action.RESTART_BACKGROUND_SERVICE" />\n'
            '                <action android:name="com.alkamel.network.action.COMPETITION_START_ALARM" />\n'
            '                <action android:name="android.intent.action.TIME_SET" />\n'
            '                <action android:name="android.intent.action.TIMEZONE_CHANGED" />\n'
            '            </intent-filter>\n'
            '        </receiver>\n'
            '    </application>'
        )
        if "</application>" not in text:
            raise SystemExit("Missing </application> tag in AndroidManifest.xml")
        text = text.replace("</application>", receiver_xml, 1)
    elif "com.alkamel.network.action.COMPETITION_START_ALARM" not in text:
        anchor_recv = '<action android:name="com.alkamel.network.action.RESTART_BACKGROUND_SERVICE" />'
        if anchor_recv in text:
            text = text.replace(
                anchor_recv,
                anchor_recv
                + '\n                <action android:name="com.alkamel.network.action.COMPETITION_START_ALARM" />'
                + '\n                <action android:name="android.intent.action.TIME_SET" />'
                + '\n                <action android:name="android.intent.action.TIMEZONE_CHANGED" />',
                1,
            )

    if ".DownloadActionReceiver" not in text:
        dl_receiver_xml = (
            '        <receiver\n'
            '            android:name=".DownloadActionReceiver"\n'
            '            android:enabled="true"\n'
            '            android:exported="false">\n'
            '            <intent-filter>\n'
            '                <action android:name="com.alkamel.network.action.DOWNLOAD_PAUSE" />\n'
            '                <action android:name="com.alkamel.network.action.DOWNLOAD_RESUME" />\n'
            '                <action android:name="com.alkamel.network.action.DOWNLOAD_CANCEL" />\n'
            '            </intent-filter>\n'
            '        </receiver>\n'
            '    </application>'
        )
        if "</application>" not in text:
            raise SystemExit("Missing </application> tag in AndroidManifest.xml")
        text = text.replace("</application>", dl_receiver_xml, 1)

    # 5. Prevent Activity recreation on theme, layout, density, font, or resize changes + singleTop
    text = text.replace(
        'android:configChanges="orientation|screenSize|keyboardHidden"',
        'android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboard|keyboardHidden|uiMode|density|fontScale|layoutDirection"',
        1,
    )
    if 'android:launchMode="singleTop"' not in text:
        text = text.replace(
            'android:name=".MainActivity"',
            'android:name=".MainActivity"\n            android:launchMode="singleTop"',
            1,
        )

    manifest_path.write_text(text, encoding="utf-8")


def patch_gradle(gradle_path: pathlib.Path) -> None:
    if not gradle_path.is_file():
        return
    text = gradle_path.read_text(encoding="utf-8")

    # 1. Ensure required Java/Gradle imports for fixed release signing
    for imp in (
        "import java.io.File",
        "import java.util.Base64",
        "import org.gradle.api.GradleException",
    ):
        if imp not in text:
            text = imp + "\n" + text

    # 2. Support optional ALKAMEL_VERSION_CODE / ALKAMEL_VERSION_NAME env overrides
    #    while preserving the literal base versionCode/versionName for validate_project.py
    if "ALKAMEL_VERSION_CODE" not in text:
        version_override = (
            '        System.getenv("ALKAMEL_VERSION_CODE")?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let {\n'
            '            versionCode = it\n'
            '        }\n'
            '        System.getenv("ALKAMEL_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }?.let {\n'
            '            versionName = it\n'
            '        }\n'
        )
        m_vname = re.search(r'(?m)^(\s*versionName\s*=\s*"[^"]+"\s*\n)', text)
        if m_vname:
            text = text[:m_vname.end()] + version_override + text[m_vname.end():]

    # 3. Inject fixed release signingConfigs reading strictly from env / GitHub Secrets (no random keystore)
    if 'create("release")' not in text and "hasCompleteReleaseSigning" not in text:
        signing_block = '''
    val releaseKeystoreBase64 = (
        System.getenv("KEYSTORE_BASE64")
            ?: System.getenv("ANDROID_KEYSTORE_BASE64")
            ?: (project.findProperty("KEYSTORE_BASE64") as String?)
    )?.trim().orEmpty()
    val releaseKeystorePath = (
        System.getenv("KEYSTORE_PATH")
            ?: System.getenv("KEYSTORE_FILE")
            ?: System.getenv("ANDROID_KEYSTORE_PATH")
            ?: (project.findProperty("KEYSTORE_PATH") as String?)
    )?.trim().orEmpty()
    val releaseStorePassword = (
        System.getenv("STORE_PASSWORD")
            ?: System.getenv("KEYSTORE_PASSWORD")
            ?: System.getenv("ANDROID_STORE_PASSWORD")
            ?: (project.findProperty("STORE_PASSWORD") as String?)
    )?.trim().orEmpty()
    val releaseKeyAlias = (
        System.getenv("KEY_ALIAS")
            ?: System.getenv("ANDROID_KEY_ALIAS")
            ?: (project.findProperty("KEY_ALIAS") as String?)
    )?.trim().orEmpty()
    val releaseKeyPassword = (
        System.getenv("KEY_PASSWORD")
            ?: System.getenv("ANDROID_KEY_PASSWORD")
            ?: (project.findProperty("KEY_PASSWORD") as String?)
    )?.trim().orEmpty()

    val resolvedReleaseKeystoreFile: File? = when {
        releaseKeystorePath.isNotEmpty() -> file(releaseKeystorePath)
        releaseKeystoreBase64.isNotEmpty() -> {
            val decoded = layout.buildDirectory.file("signing/alkamel-release.jks").get().asFile
            decoded.parentFile.mkdirs()
            val cleanB64 = releaseKeystoreBase64.replace("\\\\s+".toRegex(), "")
            decoded.writeBytes(Base64.getDecoder().decode(cleanB64))
            decoded
        }
        else -> null
    }

    val hasCompleteReleaseSigning =
        resolvedReleaseKeystoreFile != null &&
            resolvedReleaseKeystoreFile.isFile &&
            resolvedReleaseKeystoreFile.length() > 0L &&
            releaseStorePassword.isNotEmpty() &&
            releaseKeyAlias.isNotEmpty() &&
            releaseKeyPassword.isNotEmpty()

    val isReleaseBuildRequested = gradle.startParameter.taskNames.any { task ->
        task.contains("Release", ignoreCase = true)
    }
    if (isReleaseBuildRequested && !hasCompleteReleaseSigning) {
        throw GradleException(
            "Fixed release signing is required for Alkamel-Net distribution builds. " +
                "Provide KEYSTORE_PATH (or KEYSTORE_BASE64), STORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD " +
                "via GitHub Secrets or environment variables. Ephemeral/random keystores are disabled."
        )
    }

    signingConfigs {
        create("release") {
            if (hasCompleteReleaseSigning) {
                storeFile = resolvedReleaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {'''
        if "    buildTypes {" in text:
            text = text.replace("    buildTypes {", signing_block, 1)
        elif "buildTypes {" in text:
            text = text.replace("buildTypes {", signing_block.lstrip("\n"), 1)

    # 4. Bind buildTypes.release to the fixed release signingConfig
    if 'signingConfigs.getByName("release")' not in text:
        release_signing_snippet = (
            '        release {\n'
            '            if (hasCompleteReleaseSigning) {\n'
            '                signingConfig = signingConfigs.getByName("release")\n'
            '            }'
        )
        if "        release {" in text:
            text = text.replace("        release {", release_signing_snippet, 1)
        else:
            text = re.sub(
                r'(?m)^(\s*)release\s*\{',
                r'\1release {\n\1    if (hasCompleteReleaseSigning) {\n\1        signingConfig = signingConfigs.getByName("release")\n\1    }',
                text,
                count=1,
            )

    # 5. Enforce minSdk = 24 (Android 7.0+) and enable coreLibraryDesugaring
    text = re.sub(r'(?m)^(\s*minSdk\s*=\s*)\d+', r'\g<1>24', text)
    if "isCoreLibraryDesugaringEnabled" not in text:
        if "    compileOptions {" in text:
            text = text.replace(
                "    compileOptions {",
                "    compileOptions {\n        isCoreLibraryDesugaringEnabled = true",
                1,
            )
        elif "compileOptions {" in text:
            text = text.replace(
                "compileOptions {",
                "compileOptions {\n        isCoreLibraryDesugaringEnabled = true",
                1,
            )

    # 5b. Ensure coreLibraryDesugaring and Media3 ExoPlayer dependencies are present
    deps = (
        '    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")',
        '    implementation("androidx.media3:media3-exoplayer:1.5.1")',
        '    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")',
    )
    missing = [d for d in deps if d.strip() not in text]
    if missing:
        anchor = '    implementation("androidx.webkit:webkit:1.12.1")'
        if anchor in text:
            text = text.replace(anchor, anchor + "\n" + "\n".join(missing), 1)
        elif "dependencies {" in text:
            text = text.replace("dependencies {", "dependencies {\n" + "\n".join(missing), 1)

    gradle_path.write_text(text, encoding="utf-8")

    # 6. Keep BackgroundKeepAliveReceiver in target ProGuard rules for release builds
    proguard_path = gradle_path.parent / "proguard-rules.pro"
    if proguard_path.is_file():
        pg = proguard_path.read_text(encoding="utf-8")
        if "com.alkamel.network.BackgroundKeepAliveReceiver" not in pg:
            pg = pg.rstrip() + (
                "\n-keep,allowoptimization class com.alkamel.network.BackgroundKeepAliveReceiver {\n"
                "    public <init>();\n"
                "}\n"
            )
        if "com.alkamel.network.DownloadActionReceiver" not in pg:
            pg = pg.rstrip() + (
                "\n-keep,allowoptimization class com.alkamel.network.DownloadActionReceiver {\n"
                "    public <init>();\n"
                "}\n"
            )
        proguard_path.write_text(pg, encoding="utf-8")


def patch_home_rest_and_labels(home_path: pathlib.Path) -> None:
    if not home_path.is_file():
        return
    text = home_path.read_text(encoding="utf-8")
    # Hide visible raw URLs in support/home labels
    text = text.replace("عرض صفحة k.net/Card.html", "طرق الدفع والمحافظ المعتمدة")
    # Upgrade Live section so ONLY the Main Live button (14 channels) exists —
    # all secondary live buttons (بث 1 / بث مباشر HD / بث 2) are completely removed.
    new_live_section = (
        '<section id="live" class="page">'
        '<button class="back" onclick="showPage(\'home\')">→ الرئيسية</button>'
        '<h2 class="heading">البث المباشر</h2>'
        '<div class="panel live-panel-shell">'
        '<p class="key">البث المباشر الرئيسي (14 قناة)</p>'
        '<button type="button" class="live-main-hero-btn" id="mainLiveHeroBtn" onclick="openMainLive()">'
        '<span class="live-main-dot" aria-hidden="true"></span>'
        '<span class="live-main-label">مشاهدة البث المباشر الرئيسي</span>'
        '<span class="live-main-spacer" aria-hidden="true"></span>'
        '</button>'
        '<div class="notice" id="liveNotice"></div>'
        '</div>'
        '<div class="panel service-notes"><h3>ملاحظات مهمة للبث المباشر</h3><ol>'
        '<li>يجمع زر «مشاهدة البث المباشر الرئيسي» جميع القنوات الـ 14 (قناة HD والقنوات 1 إلى 13) في مشغل واحد سريع داخل التطبيق مع تضخيم الصوت حتى 300% والتبديل الفوري بين القنوات.</li>'
        '<li>إذا لم تجد المباراة التي تريدها أو لاحظت تقطّعاً في إحدى القنوات، بدّل مباشرة بين القنوات الـ 14 من نفس المشغل.</li>'
        '<li>إذا لم يكن مقاس الفيديو مناسباً لشاشة جوالك، استخدم زر التكبير الأفقي أو زر «ملائمة»، أو افتح البث عبر <bdi dir="ltr">MX Player</bdi> أو <bdi dir="ltr">VLC</bdi>.</li>'
        '<li>إذا كان صوت القناة منخفضاً، استخدم شريط تضخيم الصوت داخل المشغل (حتى 300%) أو جرّب <bdi dir="ltr">MX Player</bdi> أو <bdi dir="ltr">VLC</bdi>.</li>'
        '</ol></div></section>'
    )
    text = re.sub(
        r'<section id="live" class="page">.*?</section>',
        new_live_section,
        text,
        count=1,
        flags=re.DOTALL,
    )
    new_hd_section = (
        '<section id="hd" class="page">'
        '<button class="back" onclick="showPage(\'home\')">→ الرئيسية</button>'
        '<h2 class="heading">البث المباشر الرئيسي</h2>'
        '<div class="panel"><p class="key">مشغل البث المباشر الرئيسي</p>'
        '<button class="btn" onclick="openMainLive()">مشاهدة البث المباشر الرئيسي</button></div></section>'
    )
    text = re.sub(
        r'<section id="hd" class="page">.*?</section>',
        new_hd_section,
        text,
        count=1,
        flags=re.DOTALL,
    )
    # Ensure third lounge tab exists inside the Leisure section and points strictly to http://10.10.10.10:3000
    if "الاستراحة الثالثة" not in text:
        anchor = '<button class="btn secondary" onclick="go(\'http://30.10.10.10/\')">☕ الاستراحة الثانية</button>'
        if anchor in text:
            text = text.replace(
                anchor,
                anchor + '\n<button class="btn secondary" onclick="go(\'http://10.10.10.10:3000\')">☕ الاستراحة الثالثة</button>',
                1,
            )
    else:
        text = text.replace(
            'onclick="go(\'http://30.10.10.10/\')">☕ الاستراحة الثالثة',
            'onclick="go(\'http://10.10.10.10:3000\')">☕ الاستراحة الثالثة',
        ).replace(
            'onclick="go(\'http://10.10.10.10/\')">☕ الاستراحة الثالثة',
            'onclick="go(\'http://10.10.10.10:3000\')">☕ الاستراحة الثالثة',
        )
    if "rest3:'http://30.10.10.10/'" in text:
        text = text.replace("rest3:'http://30.10.10.10/'", "rest3:'http://10.10.10.10:3000'")
    elif "rest3:'http://10.10.10.10/'" in text:
        text = text.replace("rest3:'http://10.10.10.10/'", "rest3:'http://10.10.10.10:3000'")
    elif "rest3:'http://10.10.10.10:3000'" not in text and "rest2:'http://30.10.10.10/'," in text:
        text = text.replace(
            "rest2:'http://30.10.10.10/',",
            "rest2:'http://30.10.10.10/',rest3:'http://10.10.10.10:3000',",
            1,
        )
    # Ensure Support Section 2 («المشاكل والحلول») opens its own dedicated troubleshooting UI
    # and is strictly decoupled from #networkTest
    new_support2_card = (
        '<button type="button" class="support-section-card" onclick="showPage(\'support2\')">'
        '<span class="support-section-icon">🧰</span><strong>المشاكل والحلول</strong>'
        '<small>حلول سريعة لمشاكل الاتصال</small></button>'
    )
    text = re.sub(
        r'<button[^>]*onclick="showPage\(\'support2\'\)"[^>]*>.*?</button>',
        new_support2_card,
        text,
        count=1,
        flags=re.DOTALL,
    )
    new_support2_section = (
        '<section id="support2" class="page">'
        '<button class="back" onclick="showPage(\'support\')">→ الدعم الفني</button>'
        '<h2 class="heading">المشاكل والحلول</h2>'
        '<div class="panel faq-panel">'
        '<div class="faq-hero"><div class="faq-icon" aria-hidden="true">🧰</div>'
        '<div><h3>المشاكل والحلول</h3><p>إجابات وحلول فورية لأكثر مشاكل الاتصال والخدمات شيوعاً في شبكة الكامل</p></div></div>'
        '<div class="faq-list">'
        '<details class="faq-item" open><summary>عدم فتح صفحة تسجيل الدخول أو توقف الإنترنت</summary><p>تأكد من إيقاف بيانات الهاتف (الشريحة) والاتصال بشبكة الواي فاي الخاصة بشبكة الكامل فقط، ثم افتح «بيانات المشترك» واضغط «تحديث البيانات» للتأكد من نشاط الكرت والرصيد.</p></details>'
        '<details class="faq-item"><summary>بطء التصفح أو تقطّع الاتصال</summary><p>انتقل إلى أقرب نقطة بث لشبكة 5G المفضلة عند توفر التغطية، وراجع قسم «سرعة الكرت الحالية» لاختيار السرعة المناسبة لاستخدامك، كما يمكنك قياس جودة الإشارة من «اختبار اتصالك بالشبكة» في الواجهة الرئيسية.</p></details>'
        '<details class="faq-item"><summary>نفاد رصيد الكرت بسرعة</summary><p>استخدم قسم «معرفة التطبيقات الأكثر استهلاكاً» لتحديد التطبيقات التي تسحب البيانات، ثم أوقف التحديثات التلقائية من «تحديثات جوجل» واستخدم قسم «منع الإنترنت لبعض التطبيقات».</p></details>'
        '<details class="faq-item"><summary>تقطّع البث المباشر أو انخفاض الصوت</summary><p>جرّب التبديل بين قنوات «مشاهدة البث المباشر الرئيسي» الـ 14 داخل المشغل، واستخدم شريط تضخيم الصوت (حتى 300%) أو افتح البث عبر MX Player أو VLC.</p></details>'
        '<details class="faq-item"><summary>تعذر تنزيل الملفات من الاستراحة</summary><p>تأكد من توفر مساحة فارغة على الهاتف؛ تُحفظ الملفات مباشرة في مجلد Downloads. وخلال أوقات المباريات قد تتوقف التنزيلات مؤقتاً لضمان استقرار البث المباشر.</p></details>'
        '<details class="faq-item"><summary>عدم وصول الإشعارات أو توقف التطبيق بالخلفية</summary><p>اسمح بإذن الإشعارات لتشغيل خدمة العمل في الخلفية، ويمكنك اختيارياً ضبط وضع البطارية لتطبيق «شبكة الكامل» على «غير مقيد (Unrestricted)» من إعدادات التطبيق في أندرويد.</p><button type="button" class="btn secondary" style="margin-top:8px" onclick="openOptionalBatterySettings()">⚙️ ضبط البطارية على Unrestricted (اختياري)</button></details>'
        '</div>'
        '<a class="faq-wa-btn" href="https://wa.me/967772072056">💬 تواصل مع الدعم الفني عبر واتساب</a>'
        '</div></section>'
    )
    text = re.sub(
        r'<section id="support2" class="page">.*?</section>',
        new_support2_section,
        text,
        count=1,
        flags=re.DOTALL,
    )
    # Rename Support Section 4 card and section heading to «منع الإنترنت لبعض التطبيقات»
    # while preserving all app-blocking panel controls (#appBlockNotice, #appBlockList) untouched
    new_support4_card = (
        '<button type="button" class="support-section-card" onclick="showPage(\'support4\')">'
        '<span class="support-section-icon">🚫</span><strong>منع الإنترنت لبعض التطبيقات</strong>'
        '<small>التحكم بالإنترنت لكل تطبيق</small></button>'
    )
    text = re.sub(
        r'<button[^>]*onclick="showPage\(\'support4\'\)"[^>]*>.*?</button>',
        new_support4_card,
        text,
        count=1,
        flags=re.DOTALL,
    )
    text = re.sub(
        r'(<section id="support4" class="page"><button class="back"[^>]*>.*?</button>)<h2 class="heading">.*?</h2>',
        r'\1<h2 class="heading">منع الإنترنت لبعض التطبيقات</h2>',
        text,
        count=1,
        flags=re.DOTALL,
    )
    # Upgrade Support Section 5 (support5) to «اختبار اتصالك بشبكة»
    # Clicking support5 routes cleanly to the full #networkTest view via home-ui-enhancements
    new_support5_card = (
        '<button type="button" class="support-section-card" onclick="showPage(\'support5\')">'
        '<span class="support-section-icon">📶</span><strong>اختبار اتصالك بشبكة</strong>'
        '<small>قياس السرعة والإشارة والاستجابة</small></button>'
    )
    text = re.sub(
        r'<button[^>]*onclick="showPage\(\'support5\'\)"[^>]*>.*?</button>',
        new_support5_card,
        text,
        count=1,
        flags=re.DOTALL,
    )
    new_support5_section = (
        '<section id="support5" class="page">'
        '<button class="back" onclick="showPage(\'support\')">→ الدعم الفني</button>'
        '<h2 class="heading">اختبار اتصالك بشبكة</h2>'
        '<div class="panel support-subpage"><div class="support-placeholder-icon">📶</div>'
        '<h3>اختبار اتصالك بشبكة</h3>'
        '<p>قياس سرعة التنزيل وزمن الاستجابة وفحص إشارة الواي فاي ومقارنة سرعة الباقة.</p>'
        '<button class="btn" onclick="showPage(\'support5\')">▶ فتح اختبار اتصالك بشبكة</button>'
        '</div></section>'
    )
    text = re.sub(
        r'<section id="support5" class="page">.*?</section>',
        new_support5_section,
        text,
        count=1,
        flags=re.DOTALL,
    )
    # Upgrade Support Section 6 (support6) to «خدمة سلفني» with approved terms & SMS request button
    new_salafni_card = (
        '<button type="button" class="support-section-card" onclick="showPage(\'support6\')">'
        '<span class="support-section-icon">💳</span><strong>خدمة سلفني</strong>'
        '<small>سلفة كرت أبو 100 ريال عبر SMS</small></button>'
    )
    text = re.sub(
        r'<button[^>]*onclick="showPage\(\'support6\'\)"[^>]*>.*?</button>',
        new_salafni_card,
        text,
        count=1,
        flags=re.DOTALL,
    )
    new_salafni_section = (
        '<section id="support6" class="page">'
        '<button class="back" onclick="showPage(\'support\')">→ الدعم الفني</button>'
        '<h2 class="heading">خدمة سلفني</h2>'
        '<div class="panel salafni-panel">'
        '<div class="salafni-hero">'
        '<div class="salafni-icon" aria-hidden="true">💳</div>'
        '<div><h3>خدمة سلفني</h3><p>سلفة فورية لكرت فئة «أبو 100 ريال» لمشتركي شبكة الكامل</p></div>'
        '</div>'
        '<h4 class="salafni-terms-title">📋 شروط السلفة المعتمدة</h4>'
        '<ul class="salafni-terms">'
        '<li><span class="salafni-term-num">1</span><span>تتيح لك خدمة سلفني الحصول على كرت فئة «أبو 100 ريال» كسلفة إلى حين أول إيداع لك.</span></li>'
        '<li><span class="salafni-term-num">2</span><span>عند أول إيداع، يتم خصم قيمة السلفة وإشعارك برسالة نصية.</span></li>'
        '<li class="salafni-term-warn"><span class="salafni-term-num">!</span><span>شروط الاستخدام: لا تستطيع استخدام الخدمة إلا بعد أول 10 عمليات شراء من بوت الشبكة.</span></li>'
        '</ul>'
        '<button type="button" class="salafni-btn" id="salafniRequestBtn" onclick="requestSalafniSms()">📩 اضغط هنا لطلب السلفة</button>'
        '<p class="salafni-meta">سيتم إرسال رسالة نصية «سلفني» إلى الرقم 712180074 عبر الشريحة الافتراضية</p>'
        '<div class="notice salafni-notice" id="salafniNotice" role="status" aria-live="polite">اضغط على الزر أعلاه لإرسال طلب السلفة مباشرة عبر رسالة SMS.</div>'
        '</div></section>'
    )
    text = re.sub(
        r'<section id="support6" class="page">.*?</section>',
        new_salafni_section,
        text,
        count=1,
        flags=re.DOTALL,
    )
    home_path.write_text(text, encoding="utf-8")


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

    # 0. Use a 4-thread IO pool so slow network tests or usage scans never stall navigation/status refresh
    if "private val io = Executors.newSingleThreadExecutor()" in text:
        text = text.replace(
            "private val io = Executors.newSingleThreadExecutor()",
            "private val io = Executors.newFixedThreadPool(4)",
            1,
        )

    # 1. allowedHosts + fields + state keys + SMS broadcast receiver
    fields_block = '''    @Volatile private var currentPageId: String = "home"
    @Volatile private var lastLoadedWebUrl: String = ""
    @Volatile private var hasLoadedContent: Boolean = false
    @Volatile private var homeLoadGeneration: Int = 0
    @Volatile private var homeAssetUrlFallbackTried: Boolean = false
    private var pendingHomeEmptyCheckRunnable: Runnable? = null
    @Volatile private var bridgeAttached: Boolean = false
    @Volatile private var bridgeRecoveryAttempted: Boolean = false
    private var backInvokedCallback: Any? = null
    @Volatile private var wasStoppedInBackground: Boolean = false
    @Volatile private var suppressNextBackgroundReset: Boolean = false
    private val loadingSafetyRunnable = Runnable {
        if (::loading.isInitialized) loading.visibility = View.GONE
    }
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
    private var awaitingBackgroundActivation = false
    private var awaitingBatterySettingsReturn = false
    private var openedManualBatterySettings = false
    private var activeSetupDialog: AlertDialog? = null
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

    # 2. Remove explicit offscreen LAYER_TYPE_HARDWARE + enable popup/download/UA + third-party cookies on primary WebView
    if "setLayerType(View.LAYER_TYPE_HARDWARE, null)" in text:
        text = text.replace(
            "setLayerType(View.LAYER_TYPE_HARDWARE, null)",
            "// Rely on window hardware acceleration to avoid WebView touch/repaint stalls after resume",
            1,
        )
    text = text.replace(
        "            settings.javaScriptCanOpenWindowsAutomatically = false\n            settings.setSupportMultipleWindows(false)",
        "            settings.javaScriptCanOpenWindowsAutomatically = true\n"
        "            settings.setSupportMultipleWindows(true)\n"
        "            runCatching {\n"
        "                val defaultUa = settings.userAgentString.orEmpty()\n"
        "                if (defaultUa.isNotBlank()) {\n"
        "                    settings.userAgentString = defaultUa\n"
        "                        .replace(\"; wv)\", \")\")\n"
        "                        .replace(\"Version/4.0 \", \"\")\n"
        "                }\n"
        "            }",
        1,
    )
    popup_chrome_addition = '''                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    Log.d("AlkamelNet-Web", "${message.message()} -- ${message.sourceId()}:${message.lineNumber()}")
                    return true
                }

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
                                    return false
                                }
                                scheme == "https" && target.host == "appassets.androidplatform.net" -> {
                                    web.post { if (!isFinishing && !isDestroyed) web.loadUrl(target.toString()) }
                                    destroyPopup()
                                    return true
                                }
                                else -> {
                                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, target)) }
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
                }'''
    text = replace_once(
        text,
        '                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {\n'
        '                    Log.d("AlkamelNet-Web", "${message.message()} -- ${message.sourceId()}:${message.lineNumber()}")\n'
        '                    return true\n'
        '                }',
        popup_chrome_addition,
        "WebChromeClient onCreateWindow download popup handler",
    )
    text = replace_once(
        text,
        '            addJavascriptInterface(Bridge(), "AndroidBridge")',
        '            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)\n'
        '            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->\n'
        '                val activeReferer = this.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl\n'
        '                handleWebDownload(\n'
        '                    url = url,\n'
        '                    userAgent = userAgent ?: settings.userAgentString,\n'
        '                    contentDisposition = contentDisposition,\n'
        '                    mimeType = mimetype,\n'
        '                    referer = activeReferer,\n'
        '                    sourceWebView = this\n'
        '                )\n'
        '            }\n'
        '            addJavascriptInterface(LoungeDownloadBridge(), "AlkamelLoungeDownload")\n'
        '            addJavascriptInterface(Bridge(), "AndroidBridge")\n'
        '            bridgeAttached = true',
        "primary WebView DownloadListener",
    )

    # 3. Route http(s)://k.net/Card.html, /competition.html, blob/data, and lounge download URLs
    text = replace_once(
        text,
        '                    if (uri.host == "appassets.androidplatform.net" && uri.scheme == "https") return false\n'
        '                    if (uri.scheme == "http" && uri.host in allowedHosts) return false',
        '                    val scheme = uri.scheme?.lowercase().orEmpty()\n'
        '                    val activePageUrl = view?.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: lastLoadedWebUrl\n'
        '                    val inLounge = isLoungePage(activePageUrl)\n'
        '                    if (uri.host == "appassets.androidplatform.net" && scheme == "https") return false\n'
        '                    if (scheme == "blob" || scheme == "data") {\n'
        '                        handleWebDownload(\n'
        '                            url = uri.toString(),\n'
        '                            userAgent = view?.settings?.userAgentString,\n'
        '                            contentDisposition = null,\n'
        '                            mimeType = null,\n'
        '                            referer = activePageUrl,\n'
        '                            sourceWebView = view\n'
        '                        )\n'
        '                        return true\n'
        '                    }\n'
        '                    if ((scheme == "http" || scheme == "https") &&\n'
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
        '                    if ((scheme == "http" || scheme == "https") &&\n'
        '                        uri.host?.lowercase() in setOf("k.net", "www.k.net") &&\n'
        '                        uri.path?.equals("/competition.html", ignoreCase = true) == true) {\n'
        '                        runOnUiThread {\n'
        '                            ensureCompetitionNotificationPermission()\n'
        '                            if (::competitionOverlay.isInitialized) {\n'
        '                                closeAllOverlays(except = "competition")\n'
        '                                competitionOverlay.open(uri.toString())\n'
        '                            }\n'
        '                        }\n'
        '                        return true\n'
        '                    }\n'
        '                    if (inLounge && isLikelyDirectDownloadUrl(uri)) {\n'
        '                        handleWebDownload(\n'
        '                            url = uri.toString(),\n'
        '                            userAgent = view?.settings?.userAgentString,\n'
        '                            contentDisposition = null,\n'
        '                            mimeType = null,\n'
        '                            referer = activePageUrl,\n'
        '                            sourceWebView = view\n'
        '                        )\n'
        '                        return true\n'
        '                    }\n'
        '                    if (scheme in setOf("http", "https") &&\n'
        '                        (uri.host in allowedHosts || (inLounge && isPrivateLanHost(uri.host)))'
        ') return false',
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
                }'''
    text = replace_once(text, page_callbacks_old, page_callbacks_new, "onPageStarted..onPageFinished")

    # 3c. Ignore stale external WebView errors when bundled Home is already active
    err_callbacks_old = '''                @Suppress("DEPRECATION")
                override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (failingUrl == view?.url) {
                        Log.e("AlkamelNet", "Load error $errorCode: $description ($failingUrl)")
                        if (urlIsLocal(failingUrl)) loadHomeFallback(description ?: "خطأ غير معروف")
                        else { showLoading(false); showError("تعذر تحميل الصفحة: ${description ?: "خطأ غير معروف"}") }
                    }
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val description = error?.description?.toString() ?: "تعذر تحميل الصفحة"
                        Log.e("AlkamelNet", "Main frame error: $description")
                        if (request?.url?.host == "appassets.androidplatform.net") loadHomeFallback(description)
                        else { showLoading(false); showError("تعذر تحميل الصفحة: $description") }
                    }
                }

                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) {
                        Log.e("AlkamelNet", "HTTP error ${errorResponse?.statusCode} at ${request.url}")
                        val message = "HTTP ${errorResponse?.statusCode ?: "?"}"
                        if (request.url.host == "appassets.androidplatform.net") loadHomeFallback(message)
                        else { showLoading(false); showError("تعذر فتح الصفحة ($message).") }
                    }
                }'''
    err_callbacks_new = '''                @Suppress("DEPRECATION")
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
                }'''
    if err_callbacks_old in text:
        text = text.replace(err_callbacks_old, err_callbacks_new, 1)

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
        '            onOpenFhdRequested = { fhdUrl -> openFhdInApp(fhdUrl) },\n'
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
        '        downloadHelper.restoreAndAutoResume()\n'
        '        renderDownloadDock(downloadHelper.getTasksSnapshot())\n'
        '        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {\n'
        '            registerPredictiveBackCallback()\n'
        '        }\n'
        '        registerSmsSentReceiver()\n'
        '        CompetitionNotificationManager.ensureNotificationChannel(this)',
        "onCreate overlay attachment",
    )

    # 4b. Preserve active screen, section, external page, or overlay across recreation + onNewIntent
    oncreate_tail_old = '''        // Never restore a WebView history snapshot after Activity/process recreation.
        // Such snapshots can point to expired LAN service sessions and leave the UI
        // visible but unresponsive. Always rebuild the bundled home document instead.
        verifyPrivateNetworkAccess { loadHome() }
    }'''
    oncreate_tail_new = '''        val openCompetitionFromNotice =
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
    }'''
    text = replace_once(text, oncreate_tail_old, oncreate_tail_new, "onCreate state restoration")

    # 4c. Foreground-only network guard, higher probe timeouts, verifyPrivateNetworkAccess, loadHome, showLoading timeout
    text = text.replace("connectTimeout = 1800", "connectTimeout = 3500", 1)
    text = text.replace("readTimeout = 1800", "readTimeout = 3500", 1)
    text = replace_once(
        text,
        '        networkGuard.scheduleWithFixedDelay({\n            val reachable = isPrivateNetworkReachable()',
        '        networkGuard.scheduleWithFixedDelay({\n'
        '            if (!appInForeground || isFinishing || isDestroyed) return@scheduleWithFixedDelay\n'
        '            val reachable = isPrivateNetworkReachable()\n'
        '            if (!appInForeground || isFinishing || isDestroyed) return@scheduleWithFixedDelay',
        "networkGuard foreground check",
    )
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
        '                if (networkFailureCount >= 2 && !networkAccessBlocked) {\n'
        '                    networkAccessBlocked = true\n'
        '                    mainHandler.post {\n'
        '                        if (!isFinishing && !isDestroyed) {\n'
        '                            Log.w("AlkamelNet", "Private network lost; locking app and stopping LAN services")\n'
        '                            stopVoiceRoom()\n'
        '                            stopLanChat()\n'
        '                            commandWeb?.stopLoading()',
        '                if (networkFailureCount >= 3 && !networkAccessBlocked) {\n'
        '                    networkAccessBlocked = true\n'
        '                    mainHandler.post {\n'
        '                        if (!isFinishing && !isDestroyed && appInForeground) {\n'
        '                            Log.w("AlkamelNet", "Private network lost; locking app and stopping LAN services")\n'
        '                            stopVoiceRoom()\n'
        '                            stopLanChat()\n'
        '                            if (::hdPlayerOverlay.isInitialized && hdPlayerOverlay.isVisible()) {\n'
        '                                hdPlayerOverlay.onPause()\n'
        '                            }\n'
        '                            commandWeb?.stopLoading()',
        "networkGuard threshold and foreground lock",
    )
    text = replace_once(
        text,
        '        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS)',
        '        }, 6, 6, java.util.concurrent.TimeUnit.SECONDS)',
        "networkGuard interval",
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

    private val wifiScanPermissionRequest = 7414'''
    text = replace_once(text, verify_load_old, verify_load_new, "verifyPrivateNetworkAccess..wifiScanPermissionRequest")

    load_fallback_head = "    private fun loadHomeFallback(reason: String) {\n        if (localFallbackAttempted || isFinishing) {"
    if load_fallback_head in text:
        text = text.replace(
            load_fallback_head,
            "    private fun loadHomeFallback(reason: String) {\n"
            "        if (hasLoadedContent) {\n"
            "            hideError()\n"
            "            showLoading(false)\n"
            "            return\n"
            "        }\n"
            "        if (localFallbackAttempted || isFinishing) {",
            1,
        )

    # 5. Permission results for storage (<= Android 9) and SMS + permission dialog reset guards
    for perm_call in (
        'requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), notificationPermissionRequest)',
        'requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), voicePermissionRequest)',
        'requestPermissions(arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION), wifiScanPermissionRequest)',
        'startActivityForResult(permissionIntent, appVpnPermissionRequest)',
    ):
        if perm_call in text:
            text = text.replace(perm_call, f"suppressNextBackgroundReset = true\n            {perm_call}", 1)
    if "super.onRequestPermissionsResult(requestCode, permissions, grantResults)" in text:
        text = text.replace(
            "super.onRequestPermissionsResult(requestCode, permissions, grantResults)",
            "super.onRequestPermissionsResult(requestCode, permissions, grantResults)\n        suppressNextBackgroundReset = false\n        wasStoppedInBackground = false",
            1,
        )
    if "super.onActivityResult(requestCode, resultCode, data)" in text:
        text = text.replace(
            "super.onActivityResult(requestCode, resultCode, data)",
            "super.onActivityResult(requestCode, resultCode, data)\n        suppressNextBackgroundReset = false\n        wasStoppedInBackground = false",
            1,
        )
    perm_addition = '''        if (requestCode == notificationPermissionRequest) {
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
        if (requestCode == voicePermissionRequest) {'''
    text = replace_once(
        text,
        '        if (requestCode == voicePermissionRequest) {',
        perm_addition,
        "onRequestPermissionsResult",
    )

    # 5a2. Real background activation verification & battery Unrestricted settings flow
    first_run_old = '''    private fun ensureBackgroundService() {
        val intent = Intent(this, ChatKeepAliveService::class.java).apply { action = ChatKeepAliveService.ACTION_START }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to keep app alive in background", e)
            Toast.makeText(this, "تعذر تفعيل العمل في الخلفية. تحقق من إعدادات البطارية.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showFirstRunSetupIfNeeded() {
        val prefs = getSharedPreferences("alkamel_app_setup", MODE_PRIVATE)
        if (prefs.getBoolean("first_run_setup_asked", false)) {
            if (prefs.getBoolean("background_enabled", false)) ensureBackgroundService()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("تفعيل عمل شبكة الكامل في الخلفية")
            .setMessage("فعّل خدمة العمل في الخلفية لتستمر خدمات الشبكة والدردشة عند تصغير التطبيق. سنطلب إذن الإشعارات لتنبيهك بالرسائل والإعلانات المهمة.")
            .setCancelable(false)
            .setNegativeButton("لاحقاً") { _, _ ->
                prefs.edit().putBoolean("first_run_setup_asked", true).apply()
            }
            .setPositiveButton("تفعيل الآن") { _, _ ->
                prefs.edit().putBoolean("first_run_setup_asked", true).putBoolean("background_enabled", true).apply()
                ensureBackgroundService()
                requestNotificationsOnResume = false
                requestNotificationPermission()
                Toast.makeText(this, "تم تفعيل خدمة العمل في الخلفية.", Toast.LENGTH_SHORT).show()
            }
            .show()
    }'''
    first_run_new = '''    private fun ensureBackgroundService(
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

    private fun ensureCompetitionNotificationPermission() {
        if (askedCompetitionNotificationPermission || isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= 33 && !BackgroundActivationHelper.hasNotificationPermission(this)) {
            askedCompetitionNotificationPermission = true
            requestNotificationPermission()
        }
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
    }'''
    if first_run_old in text:
        text = text.replace(first_run_old, first_run_new, 1)
    # Guard private-network guard's stopService so forced persistent background mode stays alive
    text = text.replace(
        '                            stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))',
        '                            if (!BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {\n                                stopService(Intent(this, ChatKeepAliveService::class.java).setAction(ChatKeepAliveService.ACTION_STOP))\n                            }',
        1,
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
        fun sendSalafniSms() {
            handleSalafniSmsFromUi()
        }

        @JavascriptInterface
        fun openBatterySettings() {
            runOnUiThread { openOptionalBatterySettings() }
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
            Regex("^172\\\\.(1[6-9]|2[0-9]|3[0-1])\\\\.").containsMatchIn(h)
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
        val script = "(function(){" +
            "function cleanTxt(s){return String(s||'').replace(/\\\\s+/g,' ').trim();}" +
            "function isNoiseTitle(t){var l=cleanTxt(t).toLowerCase();if(!l||l.length<2)return true;" +
            "return l==='jellyfin'||l==='home'||l==='الرئيسية'||l==='الاستراحة'||l==='الاستراحة الأولى'||l==='الاستراحة الثانية'||l==='الاستراحة الثالثة'||l==='تحميل'||l==='تنزيل'||l==='download'||l==='مشاهدة'||l==='play';}" +
            "function pickBestTitle(el){var c=[];if(el){" +
            "c.push(el.getAttribute&&el.getAttribute('data-title'));c.push(el.getAttribute&&el.getAttribute('data-name'));" +
            "c.push(el.getAttribute&&el.getAttribute('title'));c.push(el.getAttribute&&el.getAttribute('aria-label'));" +
            "var box=el.closest?el.closest('article,.card,.item,.movie,.episode,.listItem,.detailSection,.itemDetailPage,.modal,.dialog,li,tr'):null;" +
            "if(box){var h=box.querySelector('h1,h2,h3,.itemName,.nameContainer,.video-title,.movie-title,.episode-title,.cardText-first,.detailTitle,[class*=\\\"title\\\"],[class*=\\\"name\\\"]');if(h)c.push(h.textContent);}}" +
            "var ps=['.itemDetailPage:not(.hide) h1.itemName','.itemDetailPage:not(.hide) .nameContainer h1','.itemDetailPage:not(.hide) .parentName','h1.itemName','h1.title','.movie-title','.episode-title','.video-title','main h1','h1','h2'];" +
            "for(var i=0;i<ps.length;i++){var n=document.querySelector(ps[i]);if(n&&n.offsetParent!==null)c.push(n.textContent);}" +
            "var og=document.querySelector('meta[property=\\\"og:title\\\"]');if(og)c.push(og.getAttribute('content'));" +
            "c.push(document.title);" +
            "for(var j=0;j<c.length;j++){var t=cleanTxt(c[j]);if(t&&!isNoiseTitle(t))return t.slice(0,140);}return '';}" +
            "window.__alkamelRefreshTitle=function(el){try{var t=pickBestTitle(el||null);if(t){window.__alkamelLastTitle=t;" +
            "if(window.AlkamelLoungeDownload&&window.AlkamelLoungeDownload.updateContentTitle)window.AlkamelLoungeDownload.updateContentTitle(t);}return t;}catch(_e){return '';}};" +
            "window.__alkamelRefreshTitle(null);" +
            "if(window.__alkamelDlHook)return;window.__alkamelDlHook=true;" +
            "window.__alkamelFetchBlob=function(blobUrl,fileName,mimeHint,titleHint){" +
            "if(!window.AlkamelLoungeDownload||!blobUrl)return;" +
            "var rt=cleanTxt(titleHint||window.__alkamelLastTitle||pickBestTitle(null));" +
            "fetch(blobUrl).then(function(resp){" +
            "if(!resp.ok)throw new Error('HTTP '+resp.status);" +
            "var ht=(resp.headers&&resp.headers.get)?(resp.headers.get('content-type')||''):'';" +
            "return resp.blob().then(function(blob){" +
            "var mime=(blob&&blob.type)||ht||mimeHint||'application/octet-stream';" +
            "var sid=window.AlkamelLoungeDownload.beginBlobDownloadWithTitle?window.AlkamelLoungeDownload.beginBlobDownloadWithTitle(fileName||'',mime,rt):window.AlkamelLoungeDownload.beginBlobDownload(fileName||'',mime);" +
            "if(!sid)return;var chunkSize=393216;var offset=0;" +
            "function pump(){" +
            "if(offset>=blob.size){window.AlkamelLoungeDownload.finishBlobDownload(sid);return;}" +
            "var slice=blob.slice(offset,Math.min(offset+chunkSize,blob.size));offset+=slice.size;" +
            "var reader=new FileReader();" +
            "reader.onloadend=function(){try{" +
            "var res=String(reader.result||'');var idx=res.indexOf(',');" +
            "var b64=idx>=0?res.slice(idx+1):res;" +
            "if(b64)window.AlkamelLoungeDownload.appendBlobChunk(sid,b64);pump();" +
            "}catch(err){window.AlkamelLoungeDownload.failBlobDownload(sid,String(err&&err.message||err));}};" +
            "reader.onerror=function(){window.AlkamelLoungeDownload.failBlobDownload(sid,'تعذر قراءة بيانات الملف');};" +
            "reader.readAsDataURL(slice);}" +
            "pump();});" +
            "}).catch(function(err){if(window.AlkamelLoungeDownload)window.AlkamelLoungeDownload.failBlobDownload('',String(err&&err.message||err));});};" +
            "function handleAnchor(a){" +
            "if(!a||!a.href||!window.AlkamelLoungeDownload)return false;" +
            "var href=String(a.href||'').trim();if(!href)return false;" +
            "var title=window.__alkamelRefreshTitle(a)||window.__alkamelLastTitle||'';" +
            "var hasDl=a.hasAttribute('download');var name=hasDl?(a.getAttribute('download')||''):'';" +
            "if(href.indexOf('blob:')===0){window.__alkamelFetchBlob(href,name,'',title);return true;}" +
            "if(href.indexOf('data:')===0){if(window.AlkamelLoungeDownload.downloadUrlWithTitle)window.AlkamelLoungeDownload.downloadUrlWithTitle(href,name,'',title);else window.AlkamelLoungeDownload.downloadUrl(href,name,'');return true;}" +
            "if(hasDl&&(href.indexOf('http://')===0||href.indexOf('https://')===0)){if(window.AlkamelLoungeDownload.downloadUrlWithTitle)window.AlkamelLoungeDownload.downloadUrlWithTitle(href,name,'',title);else window.AlkamelLoungeDownload.downloadUrl(href,name,'');return true;}" +
            "return false;}" +
            "document.addEventListener('click',function(e){window.__alkamelRefreshTitle(e.target);var el=e.target;while(el&&el.tagName!=='A'){el=el.parentElement;}if(el&&handleAnchor(el)){e.preventDefault();e.stopPropagation();}},true);" +
            "var origClick=HTMLAnchorElement.prototype.click;" +
            "HTMLAnchorElement.prototype.click=function(){if(handleAnchor(this))return;return origClick.apply(this,arguments);};" +
            "})();"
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
    resume_and_save_new = '''    override fun onStop() {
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
    }'''
    text = replace_once(text, resume_and_save_old, resume_and_save_new, "onResume..onSaveInstanceState")

    text = replace_once(
        text,
        '    override fun onDestroy() {\n        // Keep LAN workers alive when Android backgrounds/recreates the Activity.',
        '    override fun onDestroy() {\n'
        '        activeSetupDialog?.dismiss()\n'
        '        activeSetupDialog = null\n'
        '        mainHandler.removeCallbacks(hideBannerRunnable)\n'
        '        mainHandler.removeCallbacks(loadingSafetyRunnable)\n'
        '        cancelPendingHomeEmptyCheck()\n'
        '        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {\n'
        '            unregisterPredictiveBackCallback()\n'
        '        }\n'
        '        if (smsSentReceiverRegistered) {\n'
        '            runCatching { unregisterReceiver(smsSentReceiver) }\n'
        '            smsSentReceiverRegistered = false\n'
        '        }\n'
        '        // Keep LAN workers alive when Android backgrounds/recreates the Activity.',
        "onDestroy top",
    )
    text = replace_once(
        text,
        '        if (::web.isInitialized) {\n            web.removeJavascriptInterface("AndroidBridge")',
        '        if (::downloadHelper.isInitialized) downloadHelper.shutdown(isAppExiting = isFinishing)\n'
        '        if (::hdPlayerOverlay.isInitialized) hdPlayerOverlay.destroy()\n'
        '        if (::competitionOverlay.isInitialized) competitionOverlay.destroy()\n'
        '        if (::cardPurchaseOverlay.isInitialized) cardPurchaseOverlay.destroy()\n'
        '        if (::web.isInitialized) {\n            web.removeJavascriptInterface("AndroidBridge")\n            web.removeJavascriptInterface("AlkamelLoungeDownload")\n            bridgeAttached = false',
        "onDestroy overlays",
    )
    if '@Suppress("DEPRECATION") Notification.Builder(this)' in text:
        text = text.replace(
            '@Suppress("DEPRECATION") Notification.Builder(this)',
            '@Suppress("DEPRECATION")\n            Notification.Builder(this)\n                .setPriority(Notification.PRIORITY_HIGH)\n                .setDefaults(Notification.DEFAULT_ALL)',
            1,
        )
    text = replace_once(
        text,
        '        super.onDestroy()\n    }\n}',
        '        super.onDestroy()\n'
        '    }\n\n'
        '    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)\n'
        '    private fun registerPredictiveBackCallback() {\n'
        '        val callback = android.window.OnBackInvokedCallback {\n'
        '            handleBackNavigation()\n'
        '        }\n'
        '        backInvokedCallback = callback\n'
        '        onBackInvokedDispatcher.registerOnBackInvokedCallback(\n'
        '            android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,\n'
        '            callback\n'
        '        )\n'
        '    }\n\n'
        '    @android.annotation.TargetApi(Build.VERSION_CODES.TIRAMISU)\n'
        '    private fun unregisterPredictiveBackCallback() {\n'
        '        (backInvokedCallback as? android.window.OnBackInvokedCallback)?.let {\n'
        '            runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }\n'
        '        }\n'
        '        backInvokedCallback = null\n'
        '    }\n'
        '}',
        "onDestroy predictive back helpers",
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
    patch_gradle(project_dir / "app/build.gradle.kts")
    patch_manifest(dst_main / "AndroidManifest.xml")
    patch_home_rest_and_labels(dst_main / "assets/home.html")
    patch_main_activity(dst_main / "java/com/alkamel/network/MainActivity.kt")
    print("PASS - merged Card Purchase WebView, Direct Downloads, Contest SMS, Main Live 14-Channel Player, and Home/Navigation updates into target project")


if __name__ == "__main__":
    main()
