package com.alkamel.network

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Dynamically reads competition question start times ONLY from http://k.net/competition.html
 * without hardcoding fixed hours, question durations, or countdown timers in app code.
 *
 * Key reliability guarantees:
 * 1. Binds HTTP fetch to the active Wi-Fi network first (falling back to default network) so
 *    dual-network devices (Wi-Fi + Cellular) always reach http://k.net/competition.html.
 * 2. Parses start times across JSON, HTML data-* attributes, inline JS (objects with nested
 *    braces, const/let arrays, maps, setHours), and visible Arabic/English text (12h/24h,
 *    Arabic-Indic digits, Arabic ordinal hours, tables/cards).
 * 3. Schedules wakeup alarms via AlarmManager so start notifications fire on time even when
 *    the app is closed, in Doze mode, or ChatKeepAliveService is not running.
 * 4. Deduplicates strictly per (date + slotId + startMinuteOfDay) and logs clear diagnostics.
 */
object CompetitionNotificationManager {

    const val EXTRA_OPEN_COMPETITION = "alkamel_open_competition"
    const val ACTION_COMPETITION_START_ALARM = "com.alkamel.network.action.COMPETITION_START_ALARM"
    const val COMPETITION_CHANNEL_ID = "alkamel_competition_alerts"

    private const val EXTRA_ALARM_SLOT_ID = "alkamel_comp_slot_id"
    private const val EXTRA_ALARM_SLOT_TITLE = "alkamel_comp_slot_title"
    private const val EXTRA_ALARM_START_MIN = "alkamel_comp_start_min"
    private const val EXTRA_ALARM_DATE = "alkamel_comp_date"

    private const val TAG = "AlkamelNet-Competition"
    private const val PREFS_NAME = "alkamel_competition_notifications"
    private const val KEY_CACHED_SCHEDULE_JSON = "cached_schedule_json"
    private const val KEY_NOTIFIED_KEYS = "notified_keys"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"
    private const val KEY_SCHEDULED_ALARM_CODES = "scheduled_alarm_codes"
    private const val KEY_LAST_DIAGNOSTIC = "last_diagnostic"

    private const val NOTIFICATION_BASE_ID = 52400
    private const val ALARM_REQUEST_BASE = 62400
    // Arrival window purely to ensure slight Doze drift or late Wi-Fi reconnect still delivers
    // the start alert once; never models or enforces question duration.
    private const val START_ARRIVAL_TOLERANCE_MINUTES = 15
    private const val FORCE_FETCH_MIN_GAP_MS = 5_000L
    private const val PERIODIC_FETCH_GAP_MS = 45_000L
    private const val MAX_STORED_NOTIFIED_KEYS = 100

    data class ScheduledSlot(
        val id: String,
        val title: String,
        val startMinuteOfDay: Int,
        val specificDate: String? = null,
        val displayTime: String = ""
    )

    /**
     * Ensures the high-importance competition notification channel exists with sound & vibration.
     */
    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val channel = NotificationChannel(
                COMPETITION_CHANNEL_ID,
                "تنبيهات مسابقة شبكة الكامل",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات فورية عند بدء أسئلة مسابقة شبكة الكامل"
                enableVibration(true)
                enableLights(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setSound(soundUri, audioAttrs)
            }
            manager.createNotificationChannel(channel)
        }
    }

    /**
     * Refreshes question start times from http://k.net/competition.html when due, updates
     * AlarmManager schedules, and immediately fires any start notification whose time has arrived.
     */
    fun syncAndCheckNotifications(context: Context, forceFetch: Boolean = false) {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val lastFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)
        val minGap = if (forceFetch) FORCE_FETCH_MIN_GAP_MS else PERIODIC_FETCH_GAP_MS

        if ((nowMs - lastFetch) >= minGap) {
            prefs.edit().putLong(KEY_LAST_FETCH_MS, nowMs).apply()
            fetchLiveStartTimes(appContext, nowMs)
        } else {
            val cached = loadCachedSchedule(appContext)
            if (cached.isNotEmpty()) {
                scheduleUpcomingAlarms(appContext, cached, nowMs)
            }
        }

        evaluateStartTimes(appContext, nowMs)
    }

    /**
     * Accepts dynamic start-time schedule JSON reported directly from http://k.net/competition.html
     * (via AndroidBridge.syncCompetitionSchedule), updates alarms, and evaluates immediately.
     */
    fun ingestScheduleFromWeb(context: Context, rawJson: String) {
        if (rawJson.isBlank()) return
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val parsed = parseScheduleJson(rawJson)
        Log.i(TAG, "Bridge JSON received (${rawJson.length} chars) -> parsed ${parsed.size} slot(s): ${formatSlotsForLog(parsed)}")
        if (parsed.isNotEmpty()) {
            saveCachedSchedule(appContext, parsed)
            recordDiagnostic(appContext, "web-json: extracted=${parsed.size} ${formatSlotsForLog(parsed)}")
            scheduleUpcomingAlarms(appContext, parsed, nowMs)
            evaluateStartTimes(appContext, nowMs)
        }
    }

    /**
     * Accepts rendered DOM/HTML text captured from http://k.net/competition.html inside WebView
     * (covers schedules rendered dynamically via JS or declared with const/let).
     */
    fun ingestRenderedPageFromWeb(context: Context, htmlOrText: String) {
        if (htmlOrText.isBlank()) return
        val appContext = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val parsed = parseScheduleFromSource(htmlOrText)
        Log.i(TAG, "WebView rendered page inspected (${htmlOrText.length} chars) -> parsed ${parsed.size} slot(s): ${formatSlotsForLog(parsed)}")
        if (parsed.isNotEmpty()) {
            saveCachedSchedule(appContext, parsed)
            recordDiagnostic(appContext, "web-dom: extracted=${parsed.size} ${formatSlotsForLog(parsed)}")
            scheduleUpcomingAlarms(appContext, parsed, nowMs)
            evaluateStartTimes(appContext, nowMs)
        }
    }

    /**
     * Called by BackgroundKeepAliveReceiver when an AlarmManager wakeup fires for a question start.
     */
    fun handleStartAlarm(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val nowMs = System.currentTimeMillis()
        val slotId = intent.getStringExtra(EXTRA_ALARM_SLOT_ID).orEmpty()
        val slotTitle = intent.getStringExtra(EXTRA_ALARM_SLOT_TITLE).orEmpty()
        val startMin = intent.getIntExtra(EXTRA_ALARM_START_MIN, -1)
        val alarmDate = intent.getStringExtra(EXTRA_ALARM_DATE).orEmpty().ifBlank { todayIsoDate(nowMs) }

        Log.i(TAG, "Alarm received: id=$slotId title=$slotTitle startMin=$startMin date=$alarmDate")
        if (slotId.isNotBlank() && startMin in 0 until 1440) {
            val slot = ScheduledSlot(
                id = slotId,
                title = slotTitle.ifBlank { "سؤال المسابقة" },
                startMinuteOfDay = startMin,
                specificDate = alarmDate,
                displayTime = formatDisplayTime(startMin)
            )
            // Refresh live page first if reachable so a cancelled/rescheduled time doesn't fire stale
            val fetched = fetchLiveStartTimes(appContext, nowMs)
            if (fetched != null) {
                evaluateStartTimes(appContext, nowMs)
            } else {
                // Network temporarily asleep during Doze: trust the scheduled alarm slot directly
                fireSlotIfNotNotified(appContext, slot, alarmDate, slotIndex = 0)
                val cached = loadCachedSchedule(appContext)
                if (cached.isNotEmpty()) {
                    scheduleUpcomingAlarms(appContext, cached, nowMs)
                }
            }
        } else {
            syncAndCheckNotifications(appContext, forceFetch = true)
        }
    }

    /**
     * Re-schedules AlarmManager wakeups from cached start times (e.g., after reboot or time change).
     */
    fun rescheduleCachedAlarms(context: Context) {
        val appContext = context.applicationContext
        val cached = loadCachedSchedule(appContext)
        if (cached.isNotEmpty()) {
            val nowMs = System.currentTimeMillis()
            scheduleUpcomingAlarms(appContext, cached, nowMs)
            evaluateStartTimes(appContext, nowMs)
        }
    }

    fun getLastDiagnosticSummary(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_DIAGNOSTIC, "no-sync-yet")
            .orEmpty()
    }

    private fun fetchLiveStartTimes(context: Context, nowMs: Long): List<ScheduledSlot>? {
        val fetchResult = httpGetNoCache(context, CompetitionOverlay.COMPETITION_URL)
        if (fetchResult == null) {
            Log.w(TAG, "Fetch FAILED for ${CompetitionOverlay.COMPETITION_URL} (unreachable or non-2xx)")
            recordDiagnostic(context, "fetch-failed@${formatTimestamp(nowMs)}")
            return null
        }

        val (html, routeLabel, statusCode) = fetchResult
        val parsed = parseScheduleFromSource(html)
        Log.i(
            TAG,
            "Fetched ${CompetitionOverlay.COMPETITION_URL} via $routeLabel (HTTP $statusCode, ${html.length} chars) -> extracted ${parsed.size} slot(s): ${formatSlotsForLog(parsed)}"
        )
        recordDiagnostic(
            context,
            "fetch-ok@$routeLabel HTTP=$statusCode bytes=${html.length} extracted=${parsed.size} ${formatSlotsForLog(parsed)}"
        )

        if (parsed.isNotEmpty()) {
            saveCachedSchedule(context, parsed)
            scheduleUpcomingAlarms(context, parsed, nowMs)
        }
        return parsed
    }

    private data class FetchResult(val body: String, val route: String, val statusCode: Int)

    private fun httpGetNoCache(context: Context, urlString: String): FetchResult? {
        val wifiNetwork = findActiveWifiNetwork(context)
        if (wifiNetwork != null) {
            val wifiResult = performHttpGet(urlString, wifiNetwork, "wifi")
            if (wifiResult != null) return wifiResult
        }
        return performHttpGet(urlString, null, "default")
    }

    private fun performHttpGet(urlString: String, network: Network?, routeLabel: String): FetchResult? {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            val rawConn = if (network != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                network.openConnection(url)
            } else {
                url.openConnection()
            }
            connection = (rawConn as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("Connection", "close")
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "HTTP $code from $urlString via $routeLabel")
                null
            } else {
                val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                FetchResult(body, routeLabel, code)
            }
        } catch (e: Exception) {
            Log.d(TAG, "HTTP fetch failed for $urlString via $routeLabel: ${e.message}")
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun findActiveWifiNetwork(context: Context): Network? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val active = cm.activeNetwork
            if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                return active
            }
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseScheduleFromSource(rawText: String): List<ScheduledSlot> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()

        // 1. Direct JSON array/object (e.g. from JS bridge)
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val fromJson = parseScheduleJson(trimmed)
            if (fromJson.isNotEmpty()) return fromJson
        }

        // 2. Embedded <script type="application/json"> blocks inside competition.html
        val jsonScriptRegex = Regex(
            """<script[^>]*type\s*=\s*["']application/json["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        for (match in jsonScriptRegex.findAll(trimmed)) {
            val fromEmbedded = parseScheduleJson(match.groupValues[1])
            if (fromEmbedded.isNotEmpty()) return fromEmbedded
        }

        // 3. HTML data-* attributes (data-start-time / data-time / data-start-hour / data-start)
        val fromDataAttrs = parseDataAttributes(trimmed)
        if (fromDataAttrs.isNotEmpty()) return fromDataAttrs

        // 4. Inline <script> schedules: brace-balanced JS objects, time/hour arrays, maps, setHours
        val fromScripts = parseInlineScripts(trimmed)
        if (fromScripts.isNotEmpty()) return fromScripts

        // 5. Visible HTML/Arabic/English schedule text (cards, tables, headings, countdown text)
        return parseTextSchedule(trimmed)
    }

    internal fun parseScheduleJson(rawJson: String): List<ScheduledSlot> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parsedTop: Any = try {
            when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> JSONObject(trimmed)
                else -> return emptyList()
            }
        } catch (_: Exception) {
            return emptyList()
        }

        val slots = mutableListOf<ScheduledSlot>()
        when (parsedTop) {
            is JSONArray -> parseJsonArrayInto(parsedTop, slots)
            is JSONObject -> {
                val nestedArray = parsedTop.optJSONArray("questions")
                    ?: parsedTop.optJSONArray("schedule")
                    ?: parsedTop.optJSONArray("slots")
                    ?: parsedTop.optJSONArray("rounds")
                    ?: parsedTop.optJSONArray("items")
                    ?: parsedTop.optJSONArray("times")
                    ?: parsedTop.optJSONArray("startTimes")
                    ?: parsedTop.optJSONArray("hours")
                if (nestedArray != null) {
                    parseJsonArrayInto(nestedArray, slots)
                } else {
                    val single = parseSlotJsonObject(parsedTop, 0)
                    if (single != null) {
                        slots.add(single)
                    } else {
                        // Handle key-value maps like { "q1": "HH:MM", "q2": "HH:MM" } or { "1": { startTime: "HH:MM" } }
                        var idx = 0
                        val keys = parsedTop.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val value = parsedTop.opt(key) ?: continue
                            when (value) {
                                is JSONObject -> {
                                    val slot = parseSlotJsonObject(value, idx, fallbackId = key)
                                    if (slot != null) {
                                        slots.add(slot)
                                        idx++
                                    }
                                }
                                is String -> {
                                    val clk = parseClockExpression(value)
                                    if (clk != null) {
                                        slots.add(
                                            ScheduledSlot(
                                                id = key,
                                                title = defaultQuestionLabel(idx + 1),
                                                startMinuteOfDay = clk.minuteOfDay,
                                                specificDate = clk.isoDate,
                                                displayTime = formatDisplayTime(clk.minuteOfDay)
                                            )
                                        )
                                        idx++
                                    }
                                }
                                is Number -> {
                                    val h = value.toInt()
                                    if (h in 0..23) {
                                        slots.add(
                                            ScheduledSlot(
                                                id = key,
                                                title = defaultQuestionLabel(idx + 1),
                                                startMinuteOfDay = h * 60,
                                                displayTime = formatDisplayTime(h * 60)
                                            )
                                        )
                                        idx++
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return deduplicateSlots(slots)
    }

    private fun parseJsonArrayInto(array: JSONArray, out: MutableList<ScheduledSlot>) {
        for (i in 0 until array.length()) {
            val entry = array.opt(i) ?: continue
            when (entry) {
                is JSONObject -> {
                    val slot = parseSlotJsonObject(entry, i)
                    if (slot != null) out.add(slot)
                }
                is String -> {
                    val parsed = parseClockExpression(entry)
                    if (parsed != null) {
                        out.add(
                            ScheduledSlot(
                                id = "q${i + 1}",
                                title = defaultQuestionLabel(i + 1),
                                startMinuteOfDay = parsed.minuteOfDay,
                                specificDate = parsed.isoDate,
                                displayTime = formatDisplayTime(parsed.minuteOfDay)
                            )
                        )
                    }
                }
                is Number -> {
                    val h = entry.toInt()
                    if (h in 0..23) {
                        out.add(
                            ScheduledSlot(
                                id = "q${i + 1}",
                                title = defaultQuestionLabel(i + 1),
                                startMinuteOfDay = h * 60,
                                displayTime = formatDisplayTime(h * 60)
                            )
                        )
                    }
                }
            }
        }
    }

    private fun parseSlotJsonObject(
        obj: JSONObject,
        index: Int,
        fallbackId: String? = null
    ): ScheduledSlot? {
        if (obj.has("enabled") && !obj.optBoolean("enabled", true)) return null
        if (obj.has("disabled") && obj.optBoolean("disabled", false)) return null

        val startExpr = firstNonBlank(
            obj,
            "startTime", "start_time", "startAt", "start_at", "start",
            "openTime", "open_time", "openAt", "publishAt", "scheduledAt", "time", "at"
        )
        val parsedStart = when {
            startExpr != null -> {
                parseClockExpression(startExpr) ?: run {
                    // Support numeric start hour stored as string or int under "start"/"open"
                    val asInt = normalizeArabicDigits(startExpr).toIntOrNull()
                    if (asInt != null && asInt in 0..23) ParsedClock(asInt * 60, null) else null
                }
            }
            obj.optJSONObject("start") != null -> {
                val nested = obj.optJSONObject("start")!!
                parseHourMinuteFields(
                    nested,
                    listOf("hour", "h", "hours"),
                    listOf("minute", "min", "m", "minutes")
                )
            }
            else -> {
                parseHourMinuteFields(
                    obj,
                    listOf("startHour", "start_hour", "openHour", "open_hour", "hour", "hours", "h"),
                    listOf("startMinute", "start_minute", "openMinute", "open_minute", "minute", "minutes", "min", "m")
                )
            }
        } ?: return null

        val explicitDate = firstNonBlank(obj, "date", "day", "contestDate", "scheduledDate")?.let { extractIsoDate(it) }
        val rawId = firstNonBlank(obj, "id", "key", "code", "questionId", "number", "index")
            ?: fallbackId
            ?: "q${index + 1}"
        val rawTitle = firstNonBlank(obj, "title", "label", "name", "heading")
            ?: defaultQuestionLabel(index + 1)

        return ScheduledSlot(
            id = rawId,
            title = rawTitle.take(80),
            startMinuteOfDay = parsedStart.minuteOfDay,
            specificDate = explicitDate ?: parsedStart.isoDate,
            displayTime = formatDisplayTime(parsedStart.minuteOfDay)
        )
    }

    private fun parseDataAttributes(html: String): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val tagRegex = Regex(
            """<[^>]+data-(?:start-?time|time|start-?hour|hour|start|open-?time)\s*=\s*["'][^"']+["'][^>]*>""",
            RegexOption.IGNORE_CASE
        )
        var idx = 0
        for (tagMatch in tagRegex.findAll(html)) {
            val tag = tagMatch.value
            val startVal = extractHtmlAttr(tag, "data-start-time")
                ?: extractHtmlAttr(tag, "data-starttime")
                ?: extractHtmlAttr(tag, "data-open-time")
                ?: extractHtmlAttr(tag, "data-time")
                ?: extractHtmlAttr(tag, "data-start")
            val hourVal = extractHtmlAttr(tag, "data-start-hour") ?: extractHtmlAttr(tag, "data-hour")
            val minVal = extractHtmlAttr(tag, "data-start-minute") ?: extractHtmlAttr(tag, "data-minute")

            val parsedStart = when {
                !startVal.isNullOrBlank() -> parseClockExpression(startVal)
                !hourVal.isNullOrBlank() -> {
                    val h = normalizeArabicDigits(hourVal).toIntOrNull()
                    val m = normalizeArabicDigits(minVal ?: "0").toIntOrNull() ?: 0
                    if (h != null && h in 0..23 && m in 0..59) ParsedClock(h * 60 + m, null) else null
                }
                else -> null
            } ?: continue

            val dateVal = extractHtmlAttr(tag, "data-date")?.let { extractIsoDate(it) }
            val idVal = extractHtmlAttr(tag, "data-question-id") ?: extractHtmlAttr(tag, "data-id") ?: "q${idx + 1}"
            val titleVal = extractHtmlAttr(tag, "data-title") ?: extractHtmlAttr(tag, "data-label") ?: defaultQuestionLabel(idx + 1)

            slots.add(
                ScheduledSlot(
                    id = idVal,
                    title = titleVal.take(80),
                    startMinuteOfDay = parsedStart.minuteOfDay,
                    specificDate = dateVal ?: parsedStart.isoDate,
                    displayTime = formatDisplayTime(parsedStart.minuteOfDay)
                )
            )
            idx++
        }
        return deduplicateSlots(slots)
    }

    private fun parseInlineScripts(html: String): List<ScheduledSlot> {
        val scripts = Regex("""<script\b[^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { it.groupValues[1] }
            .joinToString("\n")
        if (scripts.isBlank()) return emptyList()

        // Strip single-line and multi-line JS comments so commented-out old times are never picked up
        val cleaned = stripJsComments(scripts)

        // 4a. Brace-balanced JS objects (handles nested objects/arrays and long question text)
        val fromObjects = parseJsScheduleObjects(cleaned)
        if (fromObjects.isNotEmpty()) return fromObjects

        // 4b. Named JS arrays of time strings or hour integers:
        // e.g. const times = ['HH:MM', ...]; or const startHours = [h1, h2, ...];
        val fromArrays = parseJsScheduleArrays(cleaned)
        if (fromArrays.isNotEmpty()) return fromArrays

        // 4c. Named JS key-value schedule maps: e.g. const schedule = { q1: 'HH:MM', q2: 'HH:MM' };
        val fromMaps = parseJsTimeMaps(cleaned)
        if (fromMaps.isNotEmpty()) return fromMaps

        // 4d. Explicit JS setHours(H, M) / startHour = H assignments
        return parseJsClockStatements(cleaned)
    }

    private fun parseJsScheduleObjects(script: String): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val objects = extractTopAndArrayJsObjects(script)
        var idx = 0
        for (block in objects) {
            val startStr = extractJsStringProp(
                block,
                "startTime", "start_time", "startAt", "start_at", "start",
                "openTime", "open_time", "openAt", "publishAt", "scheduledAt", "time", "at"
            )
            val parsedStart = if (startStr != null) {
                parseClockExpression(startStr)
            } else {
                val h = extractJsIntProp(block, "startHour", "start_hour", "openHour", "open_hour", "hour", "hours")
                val m = extractJsIntProp(block, "startMinute", "start_minute", "openMinute", "open_minute", "minute", "minutes", "min") ?: 0
                if (h != null && h in 0..23 && m in 0..59) ParsedClock(h * 60 + m, null) else null
            } ?: continue

            val dateStr = extractJsStringProp(block, "date", "day", "contestDate")?.let { extractIsoDate(it) }
            val idStr = extractJsStringProp(block, "id", "key", "questionId")
                ?: extractJsIntProp(block, "id", "number", "index")?.toString()
                ?: "q${idx + 1}"
            val titleStr = extractJsStringProp(block, "title", "label", "name", "heading")
                ?: defaultQuestionLabel(idx + 1)

            slots.add(
                ScheduledSlot(
                    id = idStr,
                    title = titleStr.take(80),
                    startMinuteOfDay = parsedStart.minuteOfDay,
                    specificDate = dateStr ?: parsedStart.isoDate,
                    displayTime = formatDisplayTime(parsedStart.minuteOfDay)
                )
            )
            idx++
        }
        return deduplicateSlots(slots)
    }

    /**
     * Scans JS source with brace balancing (respecting single/double/template strings) and
     * extracts object literals that appear to carry start-time/hour keys.
     */
    private fun extractTopAndArrayJsObjects(script: String): List<String> {
        val results = mutableListOf<String>()
        val len = script.length
        var i = 0
        while (i < len) {
            val ch = script[i]
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = skipJsString(script, i)
                continue
            }
            if (ch == '{') {
                val end = findMatchingBrace(script, i)
                if (end > i) {
                    val slice = script.substring(i, end + 1)
                    // Only collect leaf-or-question-sized blocks containing a schedule/time key
                    if (slice.length in 10..4000 && JS_SCHEDULE_KEY_HINT.containsMatchIn(slice)) {
                        // Avoid matching an entire outer function body or config wrapper that contains sub-objects
                        val innerObjCount = countNestedObjectsWithScheduleKeys(slice)
                        if (innerObjCount == 0) {
                            results.add(slice)
                            i = end + 1
                            continue
                        }
                    }
                }
            }
            i++
        }
        return results
    }

    private val JS_SCHEDULE_KEY_HINT = Regex(
        """\b(?:startTime|start_time|startAt|start_at|startHour|start_hour|openTime|open_time|openHour|open_hour|publishAt|scheduledAt|time|hour|start)\b\s*:"""
    )

    private fun countNestedObjectsWithScheduleKeys(outer: String): Int {
        if (outer.length < 4) return 0
        val inner = outer.substring(1, outer.length - 1)
        var count = 0
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = skipJsString(inner, i)
                continue
            }
            if (ch == '{') {
                val end = findMatchingBrace(inner, i)
                if (end > i) {
                    val sub = inner.substring(i, end + 1)
                    if (JS_SCHEDULE_KEY_HINT.containsMatchIn(sub)) count++
                    i = end + 1
                    continue
                }
            }
            i++
        }
        return count
    }

    private fun findMatchingBrace(src: String, openIdx: Int): Int {
        var depth = 0
        var i = openIdx
        while (i < src.length) {
            val ch = src[i]
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = skipJsString(src, i)
                continue
            }
            if (ch == '{') depth++
            else if (ch == '}') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun skipJsString(src: String, startIdx: Int): Int {
        val quote = src[startIdx]
        var i = startIdx + 1
        while (i < src.length) {
            val ch = src[i]
            if (ch == '\\') {
                i += 2
                continue
            }
            if (ch == quote) return i + 1
            i++
        }
        return src.length
    }

    private fun parseJsScheduleArrays(script: String): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val arrayDeclRegex = Regex(
            """(?:const|let|var|window\.)\s*([A-Za-z0-9_$]*(?:time|hour|schedule|slot|round|question|contest|start|open)[A-Za-z0-9_$]*)\s*=\s*\[([^\[\]]{3,600})\]""",
            RegexOption.IGNORE_CASE
        )
        for (match in arrayDeclRegex.findAll(script)) {
            val varName = match.groupValues[1].lowercase(Locale.ROOT)
            val body = match.groupValues[2]

            // First try quoted clock strings inside the array: ['HH:MM', ...] or ['H:MM م', ...]
            val strItems = Regex("""["']([^"'\n]{2,40})["']""").findAll(body).map { it.groupValues[1] }.toList()
            if (strItems.isNotEmpty()) {
                val parsedStrings = strItems.mapIndexedNotNull { idx, raw ->
                    val clk = parseClockExpression(raw) ?: return@mapIndexedNotNull null
                    ScheduledSlot(
                        id = "q${idx + 1}",
                        title = defaultQuestionLabel(idx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay)
                    )
                }
                if (parsedStrings.isNotEmpty()) {
                    slots.addAll(parsedStrings)
                    break
                }
            }

            // Next try bare hour numbers when variable name clearly means hours: const startHours = [20, 21, 22]
            if (varName.contains("hour")) {
                val nums = Regex("""\b(\d{1,2})\b""").findAll(body).mapNotNull { it.groupValues[1].toIntOrNull() }.filter { it in 0..23 }.toList()
                if (nums.isNotEmpty()) {
                    nums.forEachIndexed { idx, h ->
                        slots.add(
                            ScheduledSlot(
                                id = "q${idx + 1}",
                                title = defaultQuestionLabel(idx + 1),
                                startMinuteOfDay = h * 60,
                                displayTime = formatDisplayTime(h * 60)
                            )
                        )
                    }
                    break
                }
            }
        }
        return deduplicateSlots(slots)
    }

    private fun parseJsTimeMaps(script: String): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val mapRegex = Regex(
            """(?:const|let|var|window\.)\s*[A-Za-z0-9_$]*(?:time|schedule|slot|round|question|contest|start|open)[A-Za-z0-9_$]*\s*=\s*\{([^{}]{6,800})\}""",
            RegexOption.IGNORE_CASE
        )
        for (m in mapRegex.findAll(script)) {
            val body = m.groupValues[1]
            val entryRegex = Regex("""["']?([A-Za-z0-9_\u0600-\u06FF-]+)["']?\s*:\s*["']([^"'\n]{2,40})["']""")
            var idx = 0
            for (em in entryRegex.findAll(body)) {
                val key = em.groupValues[1]
                val clk = parseClockExpression(em.groupValues[2]) ?: continue
                slots.add(
                    ScheduledSlot(
                        id = key,
                        title = defaultQuestionLabel(idx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay)
                    )
                )
                idx++
            }
            if (slots.isNotEmpty()) break
        }
        return deduplicateSlots(slots)
    }

    private fun parseJsClockStatements(script: String): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        // Match explicit Date.setHours(h, m) calls excluding midnight/end-of-day resets (0,0) and (23,59)
        val setHoursRegex = Regex("""\.setHours\s*\(\s*(\d{1,2})(?:\s*,\s*(\d{1,2}))?""")
        var idx = 0
        for (m in setHoursRegex.findAll(script)) {
            val h = m.groupValues[1].toIntOrNull() ?: continue
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (h !in 0..23 || min !in 0..59) continue
            if ((h == 0 && min == 0) || (h == 23 && min == 59)) continue
            slots.add(
                ScheduledSlot(
                    id = "q${idx + 1}",
                    title = defaultQuestionLabel(idx + 1),
                    startMinuteOfDay = h * 60 + min,
                    displayTime = formatDisplayTime(h * 60 + min)
                )
            )
            idx++
        }
        return deduplicateSlots(slots)
    }

    private fun stripJsComments(script: String): String {
        val sb = StringBuilder(script.length)
        var i = 0
        val len = script.length
        while (i < len) {
            val ch = script[i]
            if (ch == '\'' || ch == '"' || ch == '`') {
                val end = skipJsString(script, i)
                sb.append(script, i, end)
                i = end
                continue
            }
            if (ch == '/' && i + 1 < len && script[i + 1] == '/') {
                while (i < len && script[i] != '\n') i++
                continue
            }
            if (ch == '/' && i + 1 < len && script[i + 1] == '*') {
                i += 2
                while (i + 1 < len && !(script[i] == '*' && script[i + 1] == '/')) i++
                i = (i + 2).coerceAtMost(len)
                continue
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun parseTextSchedule(html: String): List<ScheduledSlot> {
        // Preserve table rows, list items, divs, and line breaks as boundaries, while collapsing
        // inline tags (span, td, th, strong, b, small) into spaces so "<td>السؤال الأول</td><td>8:00 م</td>"
        // stays on the same logical line!
        val visible = html
            .replace(Regex("""<script\b[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "\n")
            .replace(Regex("""<style\b[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "\n")
            .replace(Regex("""</?(?:tr|li|p|div|section|article|header|h[1-6]|br)\b[^>]*>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), " ")
            .replace("&nbsp;", " ")
            .replace(Regex("""[ \t]+"""), " ")
        val normalized = normalizeArabicDigits(visible)

        val slots = mutableListOf<ScheduledSlot>()
        val labelPattern = """(?:السؤال\s*(?:الأول|الاول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|رقم\s*\d+|\d+)|سؤال\s*(?:رقم\s*)?\d+|س\s*\d+|الجولة\s*(?:الأولى|الاولى|الثانية|الثالثة|\d+)|Question\s*\d+|Q\s*\d+|Round\s*\d+|(?:بدء|موعد|وقت)\s*(?:المسابقة|السؤال))"""
        val labelRegex = Regex(labelPattern, RegexOption.IGNORE_CASE)

        val lines = normalized.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        var idx = 0
        for (lineIdx in lines.indices) {
            val line = lines[lineIdx]
            val labelMatch = labelRegex.find(line)
            if (labelMatch != null) {
                // Check same line first (handles both "السؤال الأول 8:00 م" and "8:00 م السؤال الأول"),
                // and also inspect the immediately following short line if card puts label & time in stacked divs.
                val clk = parseClockExpression(line)
                    ?: lines.getOrNull(lineIdx + 1)
                        ?.takeIf { it.length <= 45 && labelRegex.find(it) == null }
                        ?.let { parseClockExpression(it) }
                if (clk != null) {
                    val label = labelMatch.value.trim().replace(Regex("""\s+"""), " ")
                    slots.add(
                        ScheduledSlot(
                            id = "q${idx + 1}",
                            title = label,
                            startMinuteOfDay = clk.minuteOfDay,
                            specificDate = clk.isoDate,
                            displayTime = formatDisplayTime(clk.minuteOfDay)
                        )
                    )
                    idx++
                }
            }
        }
        if (slots.isNotEmpty()) return deduplicateSlots(slots)

        // Fallback on competition text: extract explicit clock expressions with AM/PM / Arabic ص/م / الساعة
        val explicitClockRegex = Regex(
            """(?:الساعة\s*)?(?:\d{1,2}\s*[:.]\s*\d{2}\s*(?:AM|PM|am|pm|ص|م|صباحاً|صباحا|مساءً|مساءا|مساء)?|\d{1,2}\s*(?:AM|PM|am|pm|ص|م|صباحاً|صباحا|مساءً|مساءا|مساء)|(?:الأولى|الاولى|الثانية|الثالثة|الرابعة|الخامسة|السادسة|السابعة|الثامنة|التاسعة|العاشرة|الحادية\s*عشرة|الثانية\s*عشرة)\s*(?:والنصف|ونصف|والربع|وربع)?\s*(?:ص|م|صباحاً|صباحا|مساءً|مساءا|مساء))""",
            RegexOption.IGNORE_CASE
        )
        var fallbackIdx = 0
        for (line in lines) {
            for (m in explicitClockRegex.findAll(line)) {
                val rawExpr = m.value.trim()
                // Skip bare HH:MM without AM/PM or "الساعة" if it looks like a 00:30 countdown timer
                val hasMarker = Regex("""AM|PM|am|pm|ص|م|صباح|مساء|الساعة""", RegexOption.IGNORE_CASE).containsMatchIn(rawExpr)
                if (!hasMarker && rawExpr.startsWith("00:")) continue
                val clk = parseClockExpression(rawExpr) ?: continue
                slots.add(
                    ScheduledSlot(
                        id = "q${fallbackIdx + 1}",
                        title = defaultQuestionLabel(fallbackIdx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay)
                    )
                )
                fallbackIdx++
            }
        }
        return deduplicateSlots(slots)
    }

    private fun evaluateStartTimes(context: Context, nowMs: Long) {
        val slots = loadCachedSchedule(context)
        if (slots.isEmpty()) {
            Log.d(TAG, "No cached competition start times to evaluate.")
            return
        }

        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val today = todayIsoDate(nowMs)
        val yesterday = todayIsoDate(nowMs - 86_400_000L)
        val toleranceMs = START_ARRIVAL_TOLERANCE_MINUTES * 60_000L

        for ((index, slot) in slots.withIndex()) {
            val candidateDates = if (!slot.specificDate.isNullOrBlank()) {
                listOf(slot.specificDate)
            } else {
                listOf(today, yesterday)
            }

            for (dateStr in candidateDates) {
                val slotStartMs = computeLocalMillisForDateAndMinute(dateStr, slot.startMinuteOfDay, calNow) ?: continue
                val elapsedMs = nowMs - slotStartMs
                if (elapsedMs in 0L..toleranceMs) {
                    fireSlotIfNotNotified(context, slot, dateStr, index)
                }
            }
        }
    }

    private fun fireSlotIfNotNotified(
        context: Context,
        slot: ScheduledSlot,
        dateStr: String,
        slotIndex: Int
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dedupKey = "$dateStr|${slot.id}|${slot.startMinuteOfDay}"
        if (isAlreadyNotified(prefs, dedupKey)) {
            Log.d(TAG, "Skipping already-notified slot key=$dedupKey")
            return
        }
        if (!hasNotificationPermission(context)) {
            Log.w(TAG, "Cannot post competition notification for key=$dedupKey: POST_NOTIFICATIONS permission NOT granted")
            recordDiagnostic(context, "blocked-no-permission key=$dedupKey")
            return
        }

        val posted = postCompetitionNotification(
            context = context,
            notificationId = NOTIFICATION_BASE_ID + ((slot.id.hashCode() + slotIndex) and 0x3FF),
            title = "🏆 بدأ ${slot.title} في مسابقة شبكة الكامل",
            body = "حان وقت بدء ${slot.title} (${slot.displayTime.ifBlank { formatDisplayTime(slot.startMinuteOfDay) }}) — اضغط للدخول إلى صفحة المسابقة."
        )
        if (posted) {
            // Only mark notified AFTER notification actually succeeded so a missing permission never
            // permanently suppresses the alert once permission is granted!
            markNotified(prefs, dedupKey)
            Log.i(TAG, "FIRED competition notification key=$dedupKey (${slot.title} @ ${slot.displayTime})")
            recordDiagnostic(context, "fired key=$dedupKey@${formatTimestamp(System.currentTimeMillis())}")
        }
    }

    /**
     * Schedules AlarmManager wakeup broadcasts for every upcoming start time in [slots]
     * and cancels any stale alarms from previous schedules.
     */
    private fun scheduleUpcomingAlarms(context: Context, slots: List<ScheduledSlot>, nowMs: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Cancel previously scheduled alarms first so renamed/removed times never fire stale
        val oldCodes = prefs.getStringSet(KEY_SCHEDULED_ALARM_CODES, emptySet()).orEmpty()
        for (codeStr in oldCodes) {
            val code = codeStr.toIntOrNull() ?: continue
            val cancelIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ACTION_COMPETITION_START_ALARM
            }
            val existing = PendingIntent.getBroadcast(
                context,
                code,
                cancelIntent,
                PendingIntent.FLAG_NO_CREATE or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )
            if (existing != null) {
                alarmManager.cancel(existing)
                existing.cancel()
            }
        }

        val newCodes = mutableSetOf<String>()
        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val today = todayIsoDate(nowMs)
        val tomorrow = todayIsoDate(nowMs + 86_400_000L)

        for ((index, slot) in slots.withIndex()) {
            val targetDate: String
            val triggerMs: Long
            if (!slot.specificDate.isNullOrBlank()) {
                targetDate = slot.specificDate
                triggerMs = computeLocalMillisForDateAndMinute(targetDate, slot.startMinuteOfDay, calNow) ?: continue
                if (triggerMs <= nowMs) continue
            } else {
                val todayMs = computeLocalMillisForDateAndMinute(today, slot.startMinuteOfDay, calNow) ?: continue
                if (todayMs > nowMs) {
                    targetDate = today
                    triggerMs = todayMs
                } else {
                    targetDate = tomorrow
                    triggerMs = computeLocalMillisForDateAndMinute(tomorrow, slot.startMinuteOfDay, calNow) ?: continue
                }
            }

            val reqCode = ALARM_REQUEST_BASE + index
            val alarmIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ACTION_COMPETITION_START_ALARM
                putExtra(EXTRA_ALARM_SLOT_ID, slot.id)
                putExtra(EXTRA_ALARM_SLOT_TITLE, slot.title)
                putExtra(EXTRA_ALARM_START_MIN, slot.startMinuteOfDay)
                putExtra(EXTRA_ALARM_DATE, targetDate)
            }
            val pi = PendingIntent.getBroadcast(
                context,
                reqCode,
                alarmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )

            runCatching {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                        if (alarmManager.canScheduleExactAlarms()) {
                            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
                        } else {
                            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
                        }
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi)
                    }
                    else -> {
                        alarmManager.set(AlarmManager.RTC_WAKEUP, triggerMs, pi)
                    }
                }
                newCodes.add(reqCode.toString())
                Log.i(TAG, "Scheduled alarm #$reqCode for ${slot.title} (${slot.id}) at ${formatTimestamp(triggerMs)}")
            }.onFailure {
                Log.w(TAG, "Unable to schedule alarm for ${slot.id}", it)
            }
        }

        prefs.edit().putStringSet(KEY_SCHEDULED_ALARM_CODES, newCodes).apply()
    }

    private fun hasNotificationPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun postCompetitionNotification(
        context: Context,
        notificationId: Int,
        title: String,
        body: String
    ): Boolean {
        if (!hasNotificationPermission(context)) return false
        ensureNotificationChannel(context)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.alkamel.network.action.OPEN_COMPETITION"
            putExtra(EXTRA_OPEN_COMPETITION, true)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(context, notificationId, openIntent, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, COMPETITION_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_EVENT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return runCatching {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            nm.notify(notificationId, notification)
            true
        }.onFailure {
            Log.w(TAG, "Unable to post competition notification", it)
        }.getOrDefault(false)
    }

    private fun computeLocalMillisForDateAndMinute(
        isoDate: String,
        minuteOfDay: Int,
        templateCal: Calendar
    ): Long? {
        val parts = isoDate.split("-")
        if (parts.size != 3) return null
        val y = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        val d = parts[2].toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31 || minuteOfDay !in 0 until 1440) return null

        val cal = (templateCal.clone() as Calendar).apply {
            set(Calendar.YEAR, y)
            set(Calendar.MONTH, m - 1)
            set(Calendar.DAY_OF_MONTH, d)
            set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
            set(Calendar.MINUTE, minuteOfDay % 60)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    private fun saveCachedSchedule(context: Context, slots: List<ScheduledSlot>) {
        val arr = JSONArray()
        for (slot in slots) {
            arr.put(
                JSONObject().apply {
                    put("id", slot.id)
                    put("title", slot.title)
                    put("startMin", slot.startMinuteOfDay)
                    if (!slot.specificDate.isNullOrBlank()) put("date", slot.specificDate)
                    put("displayTime", slot.displayTime)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CACHED_SCHEDULE_JSON, arr.toString())
            .apply()
    }

    private fun loadCachedSchedule(context: Context): List<ScheduledSlot> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_SCHEDULE_JSON, null)
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val startMin = o.optInt("startMin", -1)
                    if (startMin !in 0 until 24 * 60) continue
                    add(
                        ScheduledSlot(
                            id = o.optString("id", "q${i + 1}"),
                            title = o.optString("title", defaultQuestionLabel(i + 1)),
                            startMinuteOfDay = startMin,
                            specificDate = o.optString("date", "").ifBlank { null },
                            displayTime = o.optString("displayTime", formatDisplayTime(startMin))
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun isAlreadyNotified(prefs: android.content.SharedPreferences, key: String): Boolean {
        val existing = prefs.getStringSet(KEY_NOTIFIED_KEYS, emptySet()) ?: emptySet()
        return key in existing
    }

    private fun markNotified(prefs: android.content.SharedPreferences, key: String) {
        val existing = prefs.getStringSet(KEY_NOTIFIED_KEYS, emptySet())?.toMutableList() ?: mutableListOf()
        if (key !in existing) {
            existing.add(key)
        }
        val trimmed = if (existing.size > MAX_STORED_NOTIFIED_KEYS) {
            existing.takeLast(MAX_STORED_NOTIFIED_KEYS).toSet()
        } else {
            existing.toSet()
        }
        prefs.edit().putStringSet(KEY_NOTIFIED_KEYS, trimmed).apply()
    }

    private fun recordDiagnostic(context: Context, message: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_DIAGNOSTIC, message)
            .apply()
    }

    private fun formatSlotsForLog(slots: List<ScheduledSlot>): String {
        if (slots.isEmpty()) return "[]"
        return slots.joinToString(prefix = "[", postfix = "]") { slot ->
            val hh = slot.startMinuteOfDay / 60
            val mm = slot.startMinuteOfDay % 60
            val datePrefix = slot.specificDate?.let { "$it " }.orEmpty()
            "${slot.id}:${slot.title}@${datePrefix}${String.format(Locale.US, "%02d:%02d", hh, mm)}"
        }
    }

    internal data class ParsedClock(val minuteOfDay: Int, val isoDate: String?)

    internal fun parseClockExpression(raw: String): ParsedClock? {
        val s = normalizeArabicDigits(raw).trim()
        if (s.isEmpty()) return null
        val isoDate = extractIsoDate(s)

        // 1. ISO date-time or HH:MM / HH.MM with optional AM/PM / Arabic ص/م marker
        val hhmmRegex = Regex(
            """(?:^|[\sT(\[:"'\-])(\d{1,2})\s*[:.]\s*(\d{2})(?::\d{2})?\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)?(?:$|[\s)\],.\-،"'؛;])"""
        )
        val hhmm = hhmmRegex.find(s)
        if (hhmm != null) {
            var hour = hhmm.groupValues[1].toIntOrNull() ?: return null
            val minute = hhmm.groupValues[2].toIntOrNull() ?: return null
            val meridiem = hhmm.groupValues[3].trim().lowercase(Locale.ROOT)
            if (minute !in 0..59) return null
            hour = applyMeridiem(hour, meridiem) ?: return null
            return ParsedClock(hour * 60 + minute, isoDate)
        }

        // 2. Hour with explicit AM/PM / Arabic ص/م marker without minutes (e.g. "8 م", "الساعة 8 مساءً", "9 PM")
        val hourMeridiemRegex = Regex(
            """(?:^|[\s(\[:"'\-])(\d{1,2})\s*(?:والنصف|ونصف|والربع|وربع)?\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)(?:$|[\s)\],.\-،"'؛;])"""
        )
        val hm = hourMeridiemRegex.find(s)
        if (hm != null) {
            val rawHour = hm.groupValues[1].toIntOrNull() ?: return null
            val meridiem = hm.groupValues[2].trim().lowercase(Locale.ROOT)
            val minute = when {
                hm.value.contains("نصف") -> 30
                hm.value.contains("ربع") -> 15
                else -> 0
            }
            val hour = applyMeridiem(rawHour, meridiem) ?: return null
            return ParsedClock(hour * 60 + minute, isoDate)
        }

        // 3. Arabic ordinal hour words (e.g. "الساعة الثامنة مساءً", "التاسعة والنصف م")
        val ordinalRegex = Regex(
            """(الحادية\s*عشرة|الثانية\s*عشرة|الأولى|الاولى|الثانية|الثالثة|الرابعة|الخامسة|السادسة|السابعة|الثامنة|التاسعة|العاشرة)\s*(والنصف|ونصف|والربع|وربع)?\s*(ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)"""
        )
        val ord = ordinalRegex.find(s)
        if (ord != null) {
            val word = ord.groupValues[1].replace(Regex("""\s+"""), " ").trim()
            val rawHour = when (word) {
                "الأولى", "الاولى" -> 1
                "الثانية" -> 2
                "الثالثة" -> 3
                "الرابعة" -> 4
                "الخامسة" -> 5
                "السادسة" -> 6
                "السابعة" -> 7
                "الثامنة" -> 8
                "التاسعة" -> 9
                "العاشرة" -> 10
                "الحادية عشرة" -> 11
                "الثانية عشرة" -> 12
                else -> null
            } ?: return null
            val minute = when {
                ord.groupValues[2].contains("نصف") -> 30
                ord.groupValues[2].contains("ربع") -> 15
                else -> 0
            }
            val meridiem = ord.groupValues[3].trim().lowercase(Locale.ROOT)
            val hour = applyMeridiem(rawHour, meridiem) ?: return null
            return ParsedClock(hour * 60 + minute, isoDate)
        }

        return null
    }

    private fun applyMeridiem(rawHour: Int, meridiem: String): Int? {
        return when {
            meridiem.isEmpty() -> if (rawHour in 0..23) rawHour else null
            meridiem in setOf("pm", "م", "مساءً", "مساءا", "مساء", "ليلاً", "ليلا") -> when {
                rawHour in 1..11 -> rawHour + 12
                rawHour == 12 -> 12
                rawHour in 13..23 -> rawHour
                else -> null
            }
            meridiem in setOf("am", "ص", "صباحاً", "صباحا", "صباح") -> when {
                rawHour == 12 -> 0
                rawHour in 0..11 -> rawHour
                else -> null
            }
            else -> if (rawHour in 0..23) rawHour else null
        }
    }

    private fun parseHourMinuteFields(obj: JSONObject, hourKeys: List<String>, minuteKeys: List<String>): ParsedClock? {
        var hour: Int? = null
        for (k in hourKeys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val parsed = normalizeArabicDigits(obj.opt(k)?.toString().orEmpty()).toIntOrNull()
                if (parsed != null && parsed in 0..23) {
                    hour = parsed
                    break
                }
            }
        }
        if (hour == null) return null
        var minute = 0
        for (k in minuteKeys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val parsed = normalizeArabicDigits(obj.opt(k)?.toString().orEmpty()).toIntOrNull()
                if (parsed != null && parsed in 0..59) {
                    minute = parsed
                    break
                }
            }
        }
        return ParsedClock(hour * 60 + minute, null)
    }

    private fun extractIsoDate(s: String): String? {
        return Regex("""\b(\d{4}-\d{2}-\d{2})\b""").find(s)?.groupValues?.getOrNull(1)
    }

    private fun extractHtmlAttr(tag: String, attr: String): String? {
        val m = Regex("""\b${Regex.escape(attr)}\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(tag)
        return m?.groupValues?.getOrNull(1)?.trim()
    }

    private fun extractJsStringProp(block: String, vararg keys: String): String? {
        for (key in keys) {
            val m = Regex("""(?:["']?${Regex.escape(key)}["']?)\s*:\s*["']([^"'\n]{1,120})["']""").find(block)
            if (m != null) return m.groupValues[1].trim()
        }
        return null
    }

    private fun extractJsIntProp(block: String, vararg keys: String): Int? {
        for (key in keys) {
            val m = Regex("""(?:["']?${Regex.escape(key)}["']?)\s*:\s*(\d{1,4})\b""").find(block)
            if (m != null) return m.groupValues[1].toIntOrNull()
        }
        return null
    }

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.opt(k)?.toString()?.trim().orEmpty()
                if (v.isNotEmpty() && v != "null") return v
            }
        }
        return null
    }

    private fun deduplicateSlots(slots: List<ScheduledSlot>): List<ScheduledSlot> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<ScheduledSlot>()
        for (slot in slots) {
            val key = "${slot.specificDate.orEmpty()}|${slot.startMinuteOfDay}|${slot.id}"
            if (seen.add(key)) result.add(slot)
        }
        return result.sortedBy { it.startMinuteOfDay }
    }

    private fun defaultQuestionLabel(number: Int): String = when (number) {
        1 -> "السؤال الأول"
        2 -> "السؤال الثاني"
        3 -> "السؤال الثالث"
        4 -> "السؤال الرابع"
        5 -> "السؤال الخامس"
        else -> "السؤال رقم $number"
    }

    private fun formatDisplayTime(minuteOfDay: Int): String {
        val h24 = (minuteOfDay / 60) % 24
        val m = minuteOfDay % 60
        val suffix = if (h24 >= 12) "م" else "ص"
        val h12 = when {
            h24 == 0 -> 12
            h24 > 12 -> h24 - 12
            else -> h24
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, suffix)
    }

    private fun normalizeArabicDigits(raw: String): String {
        val out = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '\u0660'..'\u0669' -> out.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                in '\u06F0'..'\u06F9' -> out.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                else -> out.append(ch)
            }
        }
        return out.toString()
    }

    private fun todayIsoDate(epochMs: Long = System.currentTimeMillis()): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))
    }

    private fun formatTimestamp(epochMs: Long): String {
        return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))
    }
}
