package com.alkamel.network

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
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
 * Dynamically reads real competition question start times ONLY from http://k.net/competition.html
 * without hardcoding fixed hours, question spans, or countdown timers in app code.
 *
 * Anti-spam and reliability guarantees:
 * 1. Binds HTTP fetch to the active Wi-Fi network first (falling back to default network) so
 *    dual-network devices (Wi-Fi + Cellular) always reach http://k.net/competition.html.
 * 2. Extracts ONLY explicit question start-time entries (structured JSON, schedule data-* attrs,
 *    validated JS schedule declarations, or explicit question-schedule lines) and ignores random
 *    numbers, countdown timers, IPs, decimals, winner lists, and unrelated tables.
 * 3. Collapses multi-day question banks strictly by (date + startMinuteOfDay) so each unique
 *    start time of the day maps to a single clean daily slot (never fake indices like #15/#45/#90).
 * 4. Enforces a synchronized, persistently committed local deduplication lock keyed by BOTH
 *    (date + startMinuteOfDay) AND (date + realQuestionKey), plus deterministic notification IDs
 *    so at most ONE notification can ever fire per scheduled start time or question per day.
 * 5. Cancels all accumulated/legacy AlarmManager wakeups before scheduling clean upcoming alarms.
 */
object CompetitionNotificationManager {

    const val EXTRA_OPEN_COMPETITION = "alkamel_open_competition"
    const val ACTION_COMPETITION_START_ALARM = "com.alkamel.network.action.COMPETITION_START_ALARM"
    const val COMPETITION_CHANNEL_ID = "alkamel_competition_alerts"

    private const val EXTRA_ALARM_SLOT_ID = "alkamel_comp_slot_id"
    private const val EXTRA_ALARM_SLOT_TITLE = "alkamel_comp_slot_title"
    private const val EXTRA_ALARM_START_MIN = "alkamel_comp_start_min"
    private const val EXTRA_ALARM_DATE = "alkamel_comp_date"
    private const val EXTRA_ALARM_QUESTION_KEY = "alkamel_comp_q_key"

    private const val TAG = "AlkamelNet-Competition"
    private const val PREFS_NAME = "alkamel_competition_notifications"
    private const val KEY_CACHED_SCHEDULE_JSON = "cached_schedule_json"
    private const val KEY_NOTIFIED_KEYS = "notified_keys"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"
    private const val KEY_SCHEDULED_ALARM_CODES = "scheduled_alarm_codes"
    private const val KEY_LAST_DIAGNOSTIC = "last_diagnostic"
    private const val KEY_SCHEDULE_SCHEMA_VERSION = "schedule_schema_version"

    private const val CURRENT_SCHEDULE_SCHEMA_VERSION = 2
    private const val NOTIFICATION_BASE_ID = 52400
    private const val ALARM_REQUEST_BASE = 62400
    private const val LEGACY_ALARM_SWEEP_COUNT = 260
    private const val MAX_DAILY_SLOTS_STRUCTURED = 16
    private const val MAX_DAILY_SLOTS_TEXT = 10
    private const val MAX_UPCOMING_ALARMS = 12
    // Arrival tolerance solely handles brief Doze drift or late Wi-Fi reconnect; never models timers.
    private const val START_ARRIVAL_TOLERANCE_MINUTES = 15
    private const val FORCE_FETCH_MIN_GAP_MS = 5_000L
    private const val PERIODIC_FETCH_GAP_MS = 45_000L
    private const val MAX_STORED_NOTIFIED_KEYS = 240

    private val stateLock = Any()
    private val inProcessNotifiedKeys = HashSet<String>()

    data class ScheduledSlot(
        val id: String,
        val title: String,
        val startMinuteOfDay: Int,
        val specificDate: String? = null,
        val displayTime: String = "",
        val realQuestionKey: String? = null,
        val hasExplicitTitle: Boolean = false
    )

    /**
     * Ensures the high-importance competition notification channel exists with sound & vibration,
     * and migrates/cleans any stale accumulated alarms from earlier versions.
     */
    fun ensureNotificationChannel(context: Context) {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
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
        ensureSchemaMigrated(appContext)
    }

    /**
     * Refreshes question start times from http://k.net/competition.html when due, cancels stale
     * alarms, schedules clean upcoming alarms, and fires at most one notification per due slot.
     */
    fun syncAndCheckNotifications(context: Context, forceFetch: Boolean = false) {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val nowMs = System.currentTimeMillis()
        val shouldFetch = synchronized(stateLock) {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)
            val minGap = if (forceFetch) FORCE_FETCH_MIN_GAP_MS else PERIODIC_FETCH_GAP_MS
            if ((nowMs - lastFetch) >= minGap) {
                prefs.edit().putLong(KEY_LAST_FETCH_MS, nowMs).apply()
                true
            } else {
                false
            }
        }

        if (shouldFetch) {
            fetchLiveStartTimes(appContext, nowMs)
        } else {
            synchronized(stateLock) {
                val cached = loadCachedScheduleLocked(appContext, nowMs)
                if (cached.isNotEmpty()) {
                    scheduleUpcomingAlarmsLocked(appContext, cached, nowMs)
                }
            }
        }

        evaluateStartTimes(appContext, nowMs)
    }

    /**
     * Accepts dynamic start-time schedule JSON reported directly from http://k.net/competition.html
     * (via AndroidBridge.syncCompetitionSchedule), deduplicates strictly, updates alarms, and evaluates.
     */
    fun ingestScheduleFromWeb(context: Context, rawJson: String) {
        if (rawJson.isBlank()) return
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val nowMs = System.currentTimeMillis()
        val parsed = parseScheduleJson(rawJson, nowMs)
        Log.i(TAG, "Bridge JSON received (${rawJson.length} chars) -> parsed ${parsed.size} unique slot(s): ${formatSlotsForLog(parsed)}")
        if (parsed.isNotEmpty()) {
            synchronized(stateLock) {
                saveCachedScheduleLocked(appContext, parsed)
                recordDiagnosticLocked(appContext, "web-json: extracted=${parsed.size} ${formatSlotsForLog(parsed)}")
                scheduleUpcomingAlarmsLocked(appContext, parsed, nowMs)
                evaluateStartTimesLocked(appContext, nowMs)
            }
        }
    }

    /**
     * Accepts rendered DOM/HTML text captured from http://k.net/competition.html inside WebView
     * (covers schedules rendered dynamically via JS or declared with const/let).
     */
    fun ingestRenderedPageFromWeb(context: Context, htmlOrText: String) {
        if (htmlOrText.isBlank()) return
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val nowMs = System.currentTimeMillis()
        val parsed = parseScheduleFromSource(htmlOrText, nowMs)
        Log.i(TAG, "WebView rendered page inspected (${htmlOrText.length} chars) -> parsed ${parsed.size} unique slot(s): ${formatSlotsForLog(parsed)}")
        if (parsed.isNotEmpty()) {
            synchronized(stateLock) {
                saveCachedScheduleLocked(appContext, parsed)
                recordDiagnosticLocked(appContext, "web-dom: extracted=${parsed.size} ${formatSlotsForLog(parsed)}")
                scheduleUpcomingAlarmsLocked(appContext, parsed, nowMs)
                evaluateStartTimesLocked(appContext, nowMs)
            }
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
        val questionKey = intent.getStringExtra(EXTRA_ALARM_QUESTION_KEY)?.takeIf { it.isNotBlank() }

        Log.i(TAG, "Alarm received: id=$slotId title=$slotTitle startMin=$startMin date=$alarmDate")
        if (startMin !in 0 until 1440) {
            syncAndCheckNotifications(appContext, forceFetch = true)
            return
        }

        // Fast-path dedup check BEFORE any network fetch so duplicate/stale alarms exit immediately.
        val alreadyHandled = synchronized(stateLock) {
            val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val timeKey = buildTimeDedupKey(alarmDate, startMin)
            val qKey = questionKey?.let { buildQuestionDedupKey(alarmDate, it) }
            isKeyNotifiedLocked(prefs, timeKey) || (qKey != null && isKeyNotifiedLocked(prefs, qKey))
        }
        if (alreadyHandled) {
            Log.i(TAG, "Ignoring duplicate alarm for date=$alarmDate startMin=$startMin (already notified)")
            return
        }

        // Reject wildly stale alarms from hours ago.
        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val expectedStartMs = computeLocalMillisForDateAndMinute(alarmDate, startMin, calNow)
        if (expectedStartMs != null) {
            val driftMs = nowMs - expectedStartMs
            val maxLateMs = START_ARRIVAL_TOLERANCE_MINUTES * 60_000L
            if (driftMs < -120_000L || driftMs > maxLateMs) {
                Log.i(TAG, "Ignoring out-of-window alarm for date=$alarmDate startMin=$startMin (driftMs=$driftMs)")
                syncAndCheckNotifications(appContext, forceFetch = true)
                return
            }
        }

        // Refresh live page first if reachable so cancelled/updated times never fire stale alerts.
        val fetched = fetchLiveStartTimes(appContext, nowMs)
        synchronized(stateLock) {
            if (fetched != null && fetched.isNotEmpty()) {
                evaluateStartTimesLocked(appContext, nowMs)
                return
            }

            // Network temporarily unreachable during Doze: validate against normalized cached schedule.
            val cached = loadCachedScheduleLocked(appContext, nowMs)
            val matchingCached = cached.firstOrNull { candidate ->
                candidate.startMinuteOfDay == startMin &&
                    (candidate.specificDate.isNullOrBlank() || candidate.specificDate == alarmDate)
            }
            if (matchingCached != null) {
                fireSlotIfNotNotifiedLocked(appContext, matchingCached, alarmDate)
                scheduleUpcomingAlarmsLocked(appContext, cached, nowMs)
            } else if (cached.isEmpty()) {
                // Only if no cache exists at all, fire once with a sanitized title (never fake high numbers).
                val safeTitle = sanitizeFallbackAlarmTitle(slotTitle)
                val fallbackSlot = ScheduledSlot(
                    id = "slot_$startMin",
                    title = safeTitle,
                    startMinuteOfDay = startMin,
                    specificDate = alarmDate,
                    displayTime = formatDisplayTime(startMin),
                    realQuestionKey = questionKey,
                    hasExplicitTitle = false
                )
                fireSlotIfNotNotifiedLocked(appContext, fallbackSlot, alarmDate)
            } else {
                Log.i(TAG, "Dropping stale alarm startMin=$startMin not present in current schedule")
                scheduleUpcomingAlarmsLocked(appContext, cached, nowMs)
            }
        }
    }

    /**
     * Re-schedules AlarmManager wakeups from cached start times (e.g., after reboot or time change).
     */
    fun rescheduleCachedAlarms(context: Context) {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val nowMs = System.currentTimeMillis()
        synchronized(stateLock) {
            val cached = loadCachedScheduleLocked(appContext, nowMs)
            if (cached.isNotEmpty()) {
                scheduleUpcomingAlarmsLocked(appContext, cached, nowMs)
                evaluateStartTimesLocked(appContext, nowMs)
            } else {
                cancelAllCompetitionAlarmsLocked(appContext)
            }
        }
    }

    fun getLastDiagnosticSummary(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_DIAGNOSTIC, "no-sync-yet")
            .orEmpty()
    }

    /**
     * One-time upgrade cleanup: cancels all accumulated legacy alarms (e.g. 90+ alarms from a
     * multi-day question bank) and normalizes any previously cached schedule immediately.
     */
    private fun ensureSchemaMigrated(context: Context) {
        synchronized(stateLock) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedVersion = prefs.getInt(KEY_SCHEDULE_SCHEMA_VERSION, 1)
            if (savedVersion >= CURRENT_SCHEDULE_SCHEMA_VERSION) return

            Log.i(TAG, "Migrating competition notification schema v$savedVersion -> v$CURRENT_SCHEDULE_SCHEMA_VERSION; sweeping legacy alarms")
            cancelAllCompetitionAlarmsLocked(context, sweepLegacyRange = true)

            val nowMs = System.currentTimeMillis()
            val cleaned = loadCachedScheduleLocked(context, nowMs)
            saveCachedScheduleLocked(context, cleaned)
            if (cleaned.isNotEmpty()) {
                scheduleUpcomingAlarmsLocked(context, cleaned, nowMs)
            }
            prefs.edit()
                .putInt(KEY_SCHEDULE_SCHEMA_VERSION, CURRENT_SCHEDULE_SCHEMA_VERSION)
                .commit()
        }
    }

    private fun fetchLiveStartTimes(context: Context, nowMs: Long): List<ScheduledSlot>? {
        val fetchResult = httpGetNoCache(context, CompetitionOverlay.COMPETITION_URL)
        if (fetchResult == null) {
            Log.w(TAG, "Fetch FAILED for ${CompetitionOverlay.COMPETITION_URL} (unreachable or non-2xx)")
            synchronized(stateLock) {
                recordDiagnosticLocked(context, "fetch-failed@${formatTimestamp(nowMs)}")
            }
            return null
        }

        val (html, routeLabel, statusCode) = fetchResult
        val parsed = parseScheduleFromSource(html, nowMs)
        Log.i(
            TAG,
            "Fetched ${CompetitionOverlay.COMPETITION_URL} via $routeLabel (HTTP $statusCode, ${html.length} chars) -> extracted ${parsed.size} unique slot(s): ${formatSlotsForLog(parsed)}"
        )
        synchronized(stateLock) {
            recordDiagnosticLocked(
                context,
                "fetch-ok@$routeLabel HTTP=$statusCode bytes=${html.length} extracted=${parsed.size} ${formatSlotsForLog(parsed)}"
            )
            if (parsed.isNotEmpty()) {
                saveCachedScheduleLocked(context, parsed)
                scheduleUpcomingAlarmsLocked(context, parsed, nowMs)
            }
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

    internal fun parseScheduleFromSource(
        rawText: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<ScheduledSlot> {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return emptyList()

        // 1. Direct JSON array/object (e.g. from JS bridge)
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val fromJson = parseScheduleJson(trimmed, nowMs)
            if (fromJson.isNotEmpty()) return fromJson
        }

        // 2. Embedded <script type="application/json"> blocks inside competition.html
        val jsonScriptRegex = Regex(
            """<script[^>]*type\s*=\s*["']application/json["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        for (match in jsonScriptRegex.findAll(trimmed)) {
            val fromEmbedded = parseScheduleJson(match.groupValues[1], nowMs)
            if (fromEmbedded.isNotEmpty()) return fromEmbedded
        }

        // 3. Explicit HTML data-* attributes on schedule/question elements
        val fromDataAttrs = parseDataAttributes(trimmed, nowMs)
        if (fromDataAttrs.isNotEmpty()) return fromDataAttrs

        // 4. Inline <script> schedule declarations (arrays, objects, maps, guarded setHours)
        val fromScripts = parseInlineScripts(trimmed, nowMs)
        if (fromScripts.isNotEmpty()) return fromScripts

        // 5. Explicit question-schedule lines in visible HTML text (no random page-wide numbers)
        return parseTextSchedule(trimmed, nowMs)
    }

    internal fun parseScheduleJson(
        rawJson: String,
        nowMs: Long = System.currentTimeMillis()
    ): List<ScheduledSlot> {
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
                val nestedArray = parsedTop.optJSONArray("schedule")
                    ?: parsedTop.optJSONArray("startTimes")
                    ?: parsedTop.optJSONArray("slots")
                    ?: parsedTop.optJSONArray("times")
                    ?: parsedTop.optJSONArray("rounds")
                    ?: parsedTop.optJSONArray("questions")
                    ?: parsedTop.optJSONArray("items")
                    ?: parsedTop.optJSONArray("hours")
                if (nestedArray != null) {
                    parseJsonArrayInto(nestedArray, slots)
                } else {
                    val single = parseSlotJsonObject(parsedTop, 0)
                    if (single != null) {
                        slots.add(single)
                    } else {
                        var idx = 0
                        val keys = parsedTop.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            if (isNoisePropertyName(key)) continue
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
                                                displayTime = formatDisplayTime(clk.minuteOfDay),
                                                realQuestionKey = extractCleanQuestionKey(key, null),
                                                hasExplicitTitle = false
                                            )
                                        )
                                        idx++
                                    }
                                }
                                is Number -> {
                                    val h = value.toInt()
                                    if (h in 0..23 && looksLikeHourKey(key)) {
                                        slots.add(
                                            ScheduledSlot(
                                                id = key,
                                                title = defaultQuestionLabel(idx + 1),
                                                startMinuteOfDay = h * 60,
                                                displayTime = formatDisplayTime(h * 60),
                                                realQuestionKey = extractCleanQuestionKey(key, null),
                                                hasExplicitTitle = false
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
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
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
                                displayTime = formatDisplayTime(parsed.minuteOfDay),
                                hasExplicitTitle = false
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
                                displayTime = formatDisplayTime(h * 60),
                                hasExplicitTitle = false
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
                    listOf("startHour", "start_hour", "openHour", "open_hour", "hour", "hours"),
                    listOf("startMinute", "start_minute", "openMinute", "open_minute", "minute", "minutes", "min")
                )
            }
        } ?: return null

        val explicitDate = firstNonBlank(obj, "date", "contestDate", "scheduledDate", "day")?.let { extractIsoDate(it) }
        val rawId = firstNonBlank(obj, "id", "key", "code", "questionId", "slotId")
            ?: fallbackId
            ?: "q${index + 1}"
        val explicitTitle = firstNonBlank(obj, "title", "label", "name", "heading")
        val title = explicitTitle ?: defaultQuestionLabel(index + 1)

        return ScheduledSlot(
            id = rawId,
            title = title.take(80),
            startMinuteOfDay = parsedStart.minuteOfDay,
            specificDate = explicitDate ?: parsedStart.isoDate,
            displayTime = formatDisplayTime(parsedStart.minuteOfDay),
            realQuestionKey = extractCleanQuestionKey(rawId, explicitTitle),
            hasExplicitTitle = !explicitTitle.isNullOrBlank()
        )
    }

    private fun parseDataAttributes(html: String, nowMs: Long): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val cleanedHtml = stripHtmlComments(html)
        val tagRegex = Regex(
            """<[^>]+data-(?:start-?time|open-?time|start-?hour|question-?time|schedule-?time|time|hour|start)\s*=\s*["'][^"']+["'][^>]*>""",
            RegexOption.IGNORE_CASE
        )
        var idx = 0
        for (tagMatch in tagRegex.findAll(cleanedHtml)) {
            val tag = tagMatch.value
            val tagLower = tag.lowercase(Locale.ROOT)
            val hasDedicatedStartAttr = tagLower.contains("data-start-time") ||
                tagLower.contains("data-starttime") ||
                tagLower.contains("data-open-time") ||
                tagLower.contains("data-start-hour") ||
                tagLower.contains("data-question-time") ||
                tagLower.contains("data-schedule-time")
            // Skip countdown/timer/winner/clock DOM tags when only generic data-time/data-start/data-hour is present.
            if (!hasDedicatedStartAttr && NOISE_ELEMENT_REGEX.containsMatchIn(tagLower)) continue

            val startVal = extractHtmlAttr(tag, "data-start-time")
                ?: extractHtmlAttr(tag, "data-starttime")
                ?: extractHtmlAttr(tag, "data-open-time")
                ?: extractHtmlAttr(tag, "data-question-time")
                ?: extractHtmlAttr(tag, "data-schedule-time")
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
            val rawId = extractHtmlAttr(tag, "data-question-id") ?: extractHtmlAttr(tag, "data-id") ?: "q${idx + 1}"
            val explicitTitle = extractHtmlAttr(tag, "data-title") ?: extractHtmlAttr(tag, "data-label")

            slots.add(
                ScheduledSlot(
                    id = rawId,
                    title = (explicitTitle ?: defaultQuestionLabel(idx + 1)).take(80),
                    startMinuteOfDay = parsedStart.minuteOfDay,
                    specificDate = dateVal ?: parsedStart.isoDate,
                    displayTime = formatDisplayTime(parsedStart.minuteOfDay),
                    realQuestionKey = extractCleanQuestionKey(rawId, explicitTitle),
                    hasExplicitTitle = !explicitTitle.isNullOrBlank()
                )
            )
            idx++
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
    }

    private fun parseInlineScripts(html: String, nowMs: Long): List<ScheduledSlot> {
        val scripts = Regex("""<script\b[^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { it.groupValues[1] }
            .joinToString("\n")
        if (scripts.isBlank()) return emptyList()

        val cleaned = stripJsComments(scripts)

        // 4a. Prefer explicit schedule/start-time arrays first (e.g. const startTimes = ['...', '...'])
        val fromArrays = parseJsScheduleArrays(cleaned, nowMs)
        if (fromArrays.isNotEmpty()) return fromArrays

        // 4b. Brace-balanced JS schedule/question objects (collapsed strictly by date + startMinuteOfDay)
        val fromObjects = parseJsScheduleObjects(cleaned, nowMs)
        if (fromObjects.isNotEmpty()) return fromObjects

        // 4c. Named JS key-value schedule maps: e.g. const schedule = { q1: '...', q2: '...' };
        val fromMaps = parseJsTimeMaps(cleaned, nowMs)
        if (fromMaps.isNotEmpty()) return fromMaps

        // 4d. Guarded explicit Date.setHours(H, M) statements
        return parseJsClockStatements(cleaned, nowMs)
    }

    private fun parseJsScheduleObjects(script: String, nowMs: Long): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val objects = extractTopAndArrayJsObjects(script)
        var idx = 0
        for (block in objects) {
            val hasExplicitStartKey = JS_STRONG_START_KEY_HINT.containsMatchIn(block)
            if (!hasExplicitStartKey) {
                // Reject UI/timer/countdown/animation config objects that merely contain generic time/start/hour keys.
                if (JS_NON_SCHEDULE_OBJECT_HINT.containsMatchIn(block)) continue
                if (!JS_QUESTION_CONTEXT_KEY_HINT.containsMatchIn(block)) continue
            }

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
                if (h != null && h in 0..23 && m in 0..59) {
                    // Reject { hour: 0, minute: 0 } midnight/reset literals when not an explicit startHour/openHour
                    if (h == 0 && m == 0 && !hasExplicitStartKey) null else ParsedClock(h * 60 + m, null)
                } else {
                    null
                }
            } ?: continue

            val dateStr = extractJsStringProp(block, "date", "contestDate", "scheduledDate", "day")?.let { extractIsoDate(it) }
            val rawId = extractJsStringProp(block, "id", "key", "questionId", "slotId")
                ?: extractJsIntProp(block, "id", "number", "index")?.toString()
                ?: "q${idx + 1}"
            val explicitTitle = extractJsStringProp(block, "title", "label", "name", "heading")

            slots.add(
                ScheduledSlot(
                    id = rawId,
                    title = (explicitTitle ?: defaultQuestionLabel(idx + 1)).take(80),
                    startMinuteOfDay = parsedStart.minuteOfDay,
                    specificDate = dateStr ?: parsedStart.isoDate,
                    displayTime = formatDisplayTime(parsedStart.minuteOfDay),
                    realQuestionKey = extractCleanQuestionKey(rawId, explicitTitle),
                    hasExplicitTitle = !explicitTitle.isNullOrBlank()
                )
            )
            idx++
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
    }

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
                    if (slice.length in 10..4000 && JS_SCHEDULE_KEY_HINT.containsMatchIn(slice)) {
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

    private val JS_STRONG_START_KEY_HINT = Regex(
        """\b(?:startTime|start_time|startAt|start_at|startHour|start_hour|openTime|open_time|openHour|open_hour|publishAt|scheduledAt)\b\s*:"""
    )

    private val JS_SCHEDULE_KEY_HINT = Regex(
        """\b(?:startTime|start_time|startAt|start_at|startHour|start_hour|openTime|open_time|openHour|open_hour|publishAt|scheduledAt|time|hour|start)\b\s*:"""
    )

    private val JS_QUESTION_CONTEXT_KEY_HINT = Regex(
        """\b(?:question|questions|q|text|prompt|title|label|name|answer|options|choices|round|slot|day|date|contestDate|enabled|active|startMinute|openMinute)\b\s*:""",
        RegexOption.IGNORE_CASE
    )

    private val JS_NON_SCHEDULE_OBJECT_HINT = Regex(
        """\b(?:timeout|interval|countdown|remaining|delay|animation|transition|easing|fps|fontSize|background|backgroundColor|padding|margin|borderRadius|stroke|winner|winners|score|points)\b\s*:""",
        RegexOption.IGNORE_CASE
    )

    private val NOISE_ELEMENT_REGEX = Regex(
        """(?:countdown|timer|clock|remaining|elapsed|current-?time|now-?time|winner|leaderboard|score|footer|copyright)""",
        RegexOption.IGNORE_CASE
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

    private fun parseJsScheduleArrays(script: String, nowMs: Long): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val arrayDeclRegex = Regex(
            """(?:const|let|var|window\.)\s*([A-Za-z0-9_$]*(?:schedule|startTime|openTime|questionTime|contestTime|startHour|openHour|questionHour|times|hours|slots|rounds)[A-Za-z0-9_$]*)\s*=\s*\[([^\[\]]{2,600})\]""",
            RegexOption.IGNORE_CASE
        )
        for (match in arrayDeclRegex.findAll(script)) {
            val varName = match.groupValues[1].lowercase(Locale.ROOT)
            if (isNoisePropertyName(varName)) continue
            val body = match.groupValues[2]

            val strItems = Regex("""["']([^"'\n]{2,40})["']""").findAll(body).map { it.groupValues[1] }.toList()
            if (strItems.isNotEmpty()) {
                val parsedStrings = strItems.mapIndexedNotNull { idx, raw ->
                    val clk = parseClockExpression(raw) ?: return@mapIndexedNotNull null
                    ScheduledSlot(
                        id = "q${idx + 1}",
                        title = defaultQuestionLabel(idx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay),
                        hasExplicitTitle = false
                    )
                }
                if (parsedStrings.isNotEmpty()) {
                    slots.addAll(parsedStrings)
                    break
                }
            }

            if (varName.contains("hour") && !varName.contains("countdown") && !varName.contains("remaining")) {
                val nums = Regex("""\b(\d{1,2})\b""")
                    .findAll(body)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }
                    .filter { it in 0..23 }
                    .toList()
                if (nums.isNotEmpty() && nums.size <= MAX_DAILY_SLOTS_STRUCTURED) {
                    nums.forEachIndexed { idx, h ->
                        slots.add(
                            ScheduledSlot(
                                id = "q${idx + 1}",
                                title = defaultQuestionLabel(idx + 1),
                                startMinuteOfDay = h * 60,
                                displayTime = formatDisplayTime(h * 60),
                                hasExplicitTitle = false
                            )
                        )
                    }
                    break
                }
            }
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
    }

    private fun parseJsTimeMaps(script: String, nowMs: Long): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val mapRegex = Regex(
            """(?:const|let|var|window\.)\s*([A-Za-z0-9_$]*(?:schedule|startTime|openTime|questionTime|contestTime|slots|rounds|times)[A-Za-z0-9_$]*)\s*=\s*\{([^{}]{6,800})\}""",
            RegexOption.IGNORE_CASE
        )
        for (m in mapRegex.findAll(script)) {
            val varName = m.groupValues[1].lowercase(Locale.ROOT)
            if (isNoisePropertyName(varName)) continue
            val body = m.groupValues[2]
            val entryRegex = Regex("""["']?([A-Za-z0-9_\u0600-\u06FF-]+)["']?\s*:\s*["']([^"'\n]{2,40})["']""")
            var idx = 0
            for (em in entryRegex.findAll(body)) {
                val key = em.groupValues[1]
                if (isNoisePropertyName(key)) continue
                val clk = parseClockExpression(em.groupValues[2]) ?: continue
                slots.add(
                    ScheduledSlot(
                        id = key,
                        title = defaultQuestionLabel(idx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay),
                        realQuestionKey = extractCleanQuestionKey(key, null),
                        hasExplicitTitle = false
                    )
                )
                idx++
            }
            if (slots.isNotEmpty()) break
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
    }

    private fun parseJsClockStatements(script: String, nowMs: Long): List<ScheduledSlot> {
        val slots = mutableListOf<ScheduledSlot>()
        val setHoursRegex = Regex("""\.setHours\s*\(\s*(\d{1,2})(?:\s*,\s*(\d{1,2}))?""")
        val closingContextRegex = Regex("""(?:end|close|expire|stop|finish|deadline|limit|countdown|remaining|midnight)\w*\s*$""", RegexOption.IGNORE_CASE)
        var idx = 0
        for (m in setHoursRegex.findAll(script)) {
            val h = m.groupValues[1].toIntOrNull() ?: continue
            val min = m.groupValues[2].toIntOrNull() ?: 0
            if (h !in 0..23 || min !in 0..59) continue
            if ((h == 0 && min == 0) || (h == 23 && min == 59)) continue
            val prefixStart = (m.range.first - 48).coerceAtLeast(0)
            val prefix = script.substring(prefixStart, m.range.first)
            if (closingContextRegex.containsMatchIn(prefix)) continue
            slots.add(
                ScheduledSlot(
                    id = "q${idx + 1}",
                    title = defaultQuestionLabel(idx + 1),
                    startMinuteOfDay = h * 60 + min,
                    displayTime = formatDisplayTime(h * 60 + min),
                    hasExplicitTitle = false
                )
            )
            idx++
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_TEXT)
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

    private fun stripHtmlComments(html: String): String {
        return html.replace(Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL), " ")
    }

    private fun parseTextSchedule(html: String, nowMs: Long): List<ScheduledSlot> {
        val visible = stripHtmlComments(html)
            .replace(Regex("""<(?:script|style|noscript|template)\b[^>]*>.*?</(?:script|style|noscript|template)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), "\n")
            .replace(Regex("""</?(?:tr|li|p|div|section|article|header|footer|h[1-6]|br)\b[^>]*>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), " ")
            .replace("&nbsp;", " ")
            .replace(Regex("""[ \t]+"""), " ")
        val normalized = normalizeArabicDigits(visible)

        val noiseLineRegex = Regex(
            """(?:الوقت\s*المتبقي|عد\s*تنازلي|العد\s*التنازلي|مدة\s*السؤال|ثانية|ثوانٍ|ثوان|دقيقة\s*متبقية|الفائزون|قائمة\s*الفائزين|الوقت\s*الحالي|الساعة\s*الآن|توقيت\s*الجهاز|712180074|أرسل\s*الإجابة|ارسل\s*الاجابة|الشروط\s*والأحكام)""",
            RegexOption.IGNORE_CASE
        )

        // Strict question-schedule label regex: only real daily question ordinals (1..12) or explicit start markers.
        val labelRegex = Regex(
            """(?:السؤال\s*(?:الأول|الاول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|الحادي\s*عشر|الثاني\s*عشر|(?:رقم\s*)?(?:1[0-2]|[1-9])(?![\d]))|سؤال\s*(?:رقم\s*)?(?:1[0-2]|[1-9])(?![\d])|الجولة\s*(?:الأولى|الاولى|الثانية|الثالثة|الرابعة|الخامسة|(?:1[0-2]|[1-9])(?![\d]))|(?:بدء|موعد|وقت)\s*(?:المسابقة|السؤال)|\b(?:Question|Round)\s*(?:1[0-2]|[1-9])\b|\bQ\s*(?:1[0-2]|[1-9])\b)""",
            RegexOption.IGNORE_CASE
        )

        val lines = normalized
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !noiseLineRegex.containsMatchIn(it) }

        val slots = mutableListOf<ScheduledSlot>()
        var idx = 0
        for (lineIdx in lines.indices) {
            val line = lines[lineIdx]
            val labelMatch = labelRegex.find(line) ?: continue
            val clk = parseClockExpression(line)
                ?: lines.getOrNull(lineIdx + 1)
                    ?.takeIf { it.length <= 40 && labelRegex.find(it) == null }
                    ?.let { parseClockExpression(it) }
                ?: continue
            val label = labelMatch.value.trim().replace(Regex("""\s+"""), " ")
            slots.add(
                ScheduledSlot(
                    id = "q${idx + 1}",
                    title = label,
                    startMinuteOfDay = clk.minuteOfDay,
                    specificDate = clk.isoDate,
                    displayTime = formatDisplayTime(clk.minuteOfDay),
                    realQuestionKey = extractCleanQuestionKey(null, label),
                    hasExplicitTitle = true
                )
            )
            idx++
        }
        if (slots.isNotEmpty()) {
            return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_TEXT)
        }

        // Strict schedule-line fallback: ONLY scan lines that explicitly state competition/question start times.
        val scheduleContextLineRegex = Regex(
            """(?:مواعيد|موعد|أوقات|اوقات|وقت\s+(?:الأسئلة|الاسئلة|السؤال|المسابقة|البدء)|تبدأ\s*(?:الأسئلة|المسابقة)|يبدأ\s*(?:السؤال|الأسئلة|المسابقة)|(?:start\s*times?|question\s*schedule|contest\s*schedule))""",
            RegexOption.IGNORE_CASE
        )
        val explicitClockRegex = Regex(
            """(?:الساعة\s*)?(?:\d{1,2}\s*:\s*\d{2}\s*(?:AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)?|\d{1,2}\s*(?:والنصف|ونصف|والربع|وربع)?\s*(?:AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)|(?:الأولى|الاولى|الثانية|الثالثة|الرابعة|الخامسة|السادسة|السابعة|الثامنة|التاسعة|العاشرة|الحادية\s*عشرة|الثانية\s*عشرة)\s*(?:والنصف|ونصف|والربع|وربع)?\s*(?:ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا))""",
            RegexOption.IGNORE_CASE
        )
        var fallbackIdx = 0
        for (line in lines) {
            if (!scheduleContextLineRegex.containsMatchIn(line)) continue
            for (m in explicitClockRegex.findAll(line)) {
                val rawExpr = m.value.trim()
                val clk = parseClockExpression(rawExpr) ?: continue
                slots.add(
                    ScheduledSlot(
                        id = "q${fallbackIdx + 1}",
                        title = defaultQuestionLabel(fallbackIdx + 1),
                        startMinuteOfDay = clk.minuteOfDay,
                        specificDate = clk.isoDate,
                        displayTime = formatDisplayTime(clk.minuteOfDay),
                        hasExplicitTitle = false
                    )
                )
                fallbackIdx++
            }
        }
        return deduplicateAndNormalizeSlots(slots, nowMs, maxPerDay = MAX_DAILY_SLOTS_TEXT)
    }

    private fun evaluateStartTimes(context: Context, nowMs: Long) {
        synchronized(stateLock) {
            evaluateStartTimesLocked(context, nowMs)
        }
    }

    private fun evaluateStartTimesLocked(context: Context, nowMs: Long) {
        val slots = loadCachedScheduleLocked(context, nowMs)
        if (slots.isEmpty()) {
            Log.d(TAG, "No cached competition start times to evaluate.")
            return
        }

        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val today = todayIsoDate(nowMs)
        val yesterday = todayIsoDate(nowMs - 86_400_000L)
        val toleranceMs = START_ARRIVAL_TOLERANCE_MINUTES * 60_000L

        for (slot in slots) {
            val candidateDates = if (!slot.specificDate.isNullOrBlank()) {
                listOf(slot.specificDate)
            } else {
                listOf(today, yesterday)
            }

            for (dateStr in candidateDates) {
                val slotStartMs = computeLocalMillisForDateAndMinute(dateStr, slot.startMinuteOfDay, calNow) ?: continue
                val elapsedMs = nowMs - slotStartMs
                if (elapsedMs in 0L..toleranceMs) {
                    fireSlotIfNotNotifiedLocked(context, slot, dateStr)
                }
            }
        }
    }

    private fun fireSlotIfNotNotifiedLocked(
        context: Context,
        slot: ScheduledSlot,
        dateStr: String
    ) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val timeKey = buildTimeDedupKey(dateStr, slot.startMinuteOfDay)
        val questionKey = slot.realQuestionKey?.let { buildQuestionDedupKey(dateStr, it) }

        if (isKeyNotifiedLocked(prefs, timeKey)) {
            Log.d(TAG, "Dedup lock rejected duplicate time alert: $timeKey")
            return
        }
        if (questionKey != null && isKeyNotifiedLocked(prefs, questionKey)) {
            Log.d(TAG, "Dedup lock rejected duplicate question alert: $questionKey")
            return
        }
        if (!hasNotificationPermission(context)) {
            Log.w(TAG, "Cannot post competition notification for $timeKey: POST_NOTIFICATIONS permission NOT granted")
            recordDiagnosticLocked(context, "blocked-no-permission key=$timeKey")
            return
        }

        // Deterministic ID keyed strictly by (date + startMinuteOfDay) so even at OS level only one notification exists per start time.
        val notificationId = NOTIFICATION_BASE_ID + ((dateStr.hashCode() * 31 + slot.startMinuteOfDay) and 0x3FF)
        val displayTime = slot.displayTime.ifBlank { formatDisplayTime(slot.startMinuteOfDay) }
        val posted = postCompetitionNotification(
            context = context,
            notificationId = notificationId,
            title = "🏆 بدأ ${slot.title} في مسابقة شبكة الكامل",
            body = "حان وقت بدء ${slot.title} ($displayTime) — اضغط للدخول إلى صفحة المسابقة."
        )
        if (posted) {
            // Persist dedup locks synchronously with commit() immediately after posting.
            val keysToLock = if (questionKey != null) listOf(timeKey, questionKey) else listOf(timeKey)
            markNotifiedLocked(prefs, keysToLock)
            Log.i(TAG, "FIRED competition notification timeKey=$timeKey questionKey=$questionKey (${slot.title} @ $displayTime)")
            recordDiagnosticLocked(context, "fired $timeKey@${formatTimestamp(System.currentTimeMillis())}")
        }
    }

    private fun cancelAllCompetitionAlarmsLocked(
        context: Context,
        sweepLegacyRange: Boolean = false
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val codesToCancel = LinkedHashSet<Int>()

        val oldCodes = prefs.getStringSet(KEY_SCHEDULED_ALARM_CODES, emptySet()).orEmpty()
        for (codeStr in oldCodes) {
            codeStr.toIntOrNull()?.let { codesToCancel.add(it) }
        }
        // Always sweep a baseline window of slots (or full legacy range on migration) to guarantee zero stale alarms survive.
        val sweepLimit = if (sweepLegacyRange) LEGACY_ALARM_SWEEP_COUNT else MAX_UPCOMING_ALARMS + 16
        for (offset in 0 until sweepLimit) {
            codesToCancel.add(ALARM_REQUEST_BASE + offset)
        }

        val flags = PendingIntent.FLAG_NO_CREATE or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        var cancelledCount = 0
        for (code in codesToCancel) {
            val cancelIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ACTION_COMPETITION_START_ALARM
            }
            val existing = PendingIntent.getBroadcast(context, code, cancelIntent, flags)
            if (existing != null) {
                alarmManager.cancel(existing)
                existing.cancel()
                cancelledCount++
            }
        }
        prefs.edit().remove(KEY_SCHEDULED_ALARM_CODES).commit()
        if (cancelledCount > 0) {
            Log.i(TAG, "Cancelled $cancelledCount old/accumulated competition alarm(s)")
        }
    }

    /**
     * Cancels all old/accumulated alarms first, then schedules at most ONE AlarmManager wakeup
     * per unique upcoming (date + startMinuteOfDay) occurrence.
     */
    private fun scheduleUpcomingAlarmsLocked(
        context: Context,
        slots: List<ScheduledSlot>,
        nowMs: Long
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        cancelAllCompetitionAlarmsLocked(context, sweepLegacyRange = false)

        val calNow = Calendar.getInstance().apply { timeInMillis = nowMs }
        val today = todayIsoDate(nowMs)
        val tomorrow = todayIsoDate(nowMs + 86_400_000L)

        data class PlannedAlarm(
            val slot: ScheduledSlot,
            val targetDate: String,
            val triggerMs: Long
        )

        val plannedByOccurrence = LinkedHashMap<String, PlannedAlarm>()
        for (slot in slots) {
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

            val timeKey = buildTimeDedupKey(targetDate, slot.startMinuteOfDay)
            if (isKeyNotifiedLocked(prefs, timeKey)) continue
            if (!plannedByOccurrence.containsKey(timeKey)) {
                plannedByOccurrence[timeKey] = PlannedAlarm(slot, targetDate, triggerMs)
            }
        }

        val upcoming = plannedByOccurrence.values
            .sortedBy { it.triggerMs }
            .take(MAX_UPCOMING_ALARMS)

        val newCodes = LinkedHashSet<String>()
        for ((index, planned) in upcoming.withIndex()) {
            val reqCode = ALARM_REQUEST_BASE + index
            val alarmIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ACTION_COMPETITION_START_ALARM
                putExtra(EXTRA_ALARM_SLOT_ID, planned.slot.id)
                putExtra(EXTRA_ALARM_SLOT_TITLE, planned.slot.title)
                putExtra(EXTRA_ALARM_START_MIN, planned.slot.startMinuteOfDay)
                putExtra(EXTRA_ALARM_DATE, planned.targetDate)
                if (!planned.slot.realQuestionKey.isNullOrBlank()) {
                    putExtra(EXTRA_ALARM_QUESTION_KEY, planned.slot.realQuestionKey)
                }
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
                            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, planned.triggerMs, pi)
                        } else {
                            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, planned.triggerMs, pi)
                        }
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, planned.triggerMs, pi)
                    }
                    else -> {
                        alarmManager.set(AlarmManager.RTC_WAKEUP, planned.triggerMs, pi)
                    }
                }
                newCodes.add(reqCode.toString())
                Log.i(TAG, "Scheduled alarm #$reqCode for ${planned.slot.title} (${planned.slot.id}) at ${formatTimestamp(planned.triggerMs)}")
            }.onFailure {
                Log.w(TAG, "Unable to schedule alarm for ${planned.slot.id}", it)
            }
        }

        prefs.edit().putStringSet(KEY_SCHEDULED_ALARM_CODES, newCodes).commit()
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

    private fun saveCachedScheduleLocked(context: Context, slots: List<ScheduledSlot>) {
        val arr = JSONArray()
        for (slot in slots) {
            arr.put(
                JSONObject().apply {
                    put("id", slot.id)
                    put("title", slot.title)
                    put("startMin", slot.startMinuteOfDay)
                    if (!slot.specificDate.isNullOrBlank()) put("date", slot.specificDate)
                    put("displayTime", slot.displayTime)
                    if (!slot.realQuestionKey.isNullOrBlank()) put("qKey", slot.realQuestionKey)
                    put("explicitTitle", slot.hasExplicitTitle)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CACHED_SCHEDULE_JSON, arr.toString())
            .commit()
    }

    private fun loadCachedScheduleLocked(context: Context, nowMs: Long): List<ScheduledSlot> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_SCHEDULE_JSON, null)
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        val parsedRaw = try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val startMin = o.optInt("startMin", -1)
                    if (startMin !in 0 until 24 * 60) continue
                    val title = o.optString("title", defaultQuestionLabel(i + 1))
                    val rawId = o.optString("id", "slot_$startMin")
                    val savedQKey = o.optString("qKey", "").ifBlank { null }
                    add(
                        ScheduledSlot(
                            id = rawId,
                            title = title,
                            startMinuteOfDay = startMin,
                            specificDate = o.optString("date", "").ifBlank { null },
                            displayTime = o.optString("displayTime", formatDisplayTime(startMin)),
                            realQuestionKey = savedQKey,
                            hasExplicitTitle = o.optBoolean("explicitTitle", false)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
        return deduplicateAndNormalizeSlots(parsedRaw, nowMs, maxPerDay = MAX_DAILY_SLOTS_STRUCTURED)
    }

    private fun buildTimeDedupKey(dateStr: String, startMinuteOfDay: Int): String {
        return "time|$dateStr|$startMinuteOfDay"
    }

    private fun buildQuestionDedupKey(dateStr: String, questionKey: String): String {
        return "question|$dateStr|$questionKey"
    }

    private fun isKeyNotifiedLocked(prefs: SharedPreferences, key: String): Boolean {
        if (key in inProcessNotifiedKeys) return true
        val existing = prefs.getStringSet(KEY_NOTIFIED_KEYS, emptySet()) ?: emptySet()
        if (key in existing) {
            inProcessNotifiedKeys.add(key)
            return true
        }
        return false
    }

    private fun markNotifiedLocked(prefs: SharedPreferences, keys: List<String>) {
        inProcessNotifiedKeys.addAll(keys)
        val existing = prefs.getStringSet(KEY_NOTIFIED_KEYS, emptySet())?.toMutableList() ?: mutableListOf()
        for (k in keys) {
            if (k !in existing) existing.add(k)
        }
        // Keep recent keys only so storage stays compact without ever dropping today's dedup locks.
        val cutoffDate = todayIsoDate(System.currentTimeMillis() - 7L * 86_400_000L)
        val recent = existing.filter { entry ->
            val datePart = entry.split('|').getOrNull(1)
            datePart == null || datePart.length != 10 || datePart >= cutoffDate
        }
        val trimmed = if (recent.size > MAX_STORED_NOTIFIED_KEYS) {
            recent.takeLast(MAX_STORED_NOTIFIED_KEYS).toSet()
        } else {
            recent.toSet()
        }
        prefs.edit().putStringSet(KEY_NOTIFIED_KEYS, trimmed).commit()
    }

    private fun recordDiagnosticLocked(context: Context, message: String) {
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

        // 1. Colon time HH:MM with optional :SS and optional AM/PM or Arabic ص/م
        val hhmmColonRegex = Regex(
            """(?:^|[\sT(\[:"'\-])(\d{1,2})\s*:\s*(\d{2})(?::\d{2})?\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)?(?:$|[\s)\],\-،"'؛;])"""
        )
        val hhmm = hhmmColonRegex.find(s)
        if (hhmm != null) {
            var hour = hhmm.groupValues[1].toIntOrNull() ?: return null
            val minute = hhmm.groupValues[2].toIntOrNull() ?: return null
            val meridiem = hhmm.groupValues[3].trim().lowercase(Locale.ROOT)
            if (minute !in 0..59) return null
            // Reject countdown-like "00:30" / "00:45" without explicit AM/PM/ص/م or ISO timestamp marker.
            val hasExplicitClockCue = meridiem.isNotEmpty() || s.contains("الساعة") || s.contains("T")
            if (hour == 0 && !hasExplicitClockCue) return null
            hour = applyMeridiem(hour, meridiem) ?: return null
            return ParsedClock(hour * 60 + minute, isoDate)
        }

        // 2. Dot-separated clock H.MM ONLY when an explicit meridiem (AM/PM/ص/م/مساء/صباح) is present
        //    and NOT part of an IP address or version string like 10.10.10.10 or 1.8.5.
        val hhmmDotRegex = Regex(
            """(?:^|[\s(\[:"'\-])(\d{1,2})\.(\d{2})\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)(?:$|[\s)\],\-،"'؛;])"""
        )
        val hhmmDot = hhmmDotRegex.find(s)
        if (hhmmDot != null) {
            var hour = hhmmDot.groupValues[1].toIntOrNull() ?: return null
            val minute = hhmmDot.groupValues[2].toIntOrNull() ?: return null
            val meridiem = hhmmDot.groupValues[3].trim().lowercase(Locale.ROOT)
            if (minute !in 0..59) return null
            hour = applyMeridiem(hour, meridiem) ?: return null
            return ParsedClock(hour * 60 + minute, isoDate)
        }

        // 3. Hour with explicit AM/PM / Arabic ص/م marker without minutes (e.g. "8 م", "الساعة 10 مساءً", "9 PM")
        val hourMeridiemRegex = Regex(
            """(?:^|[\s(\[:"'\-])(\d{1,2})\s*(?:والنصف|ونصف|والربع|وربع)?\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|صباح|مساءً|مساءا|مساء|ليلاً|ليلا)(?:$|[\s)\],\-،"'؛;])"""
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

        // 4. Arabic ordinal hour words with explicit meridiem (e.g. "الساعة الثامنة مساءً", "العاشرة م")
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
        val m = Regex("""\b(20\d{2})-(\d{2})-(\d{2})\b""").find(s) ?: return null
        val month = m.groupValues[2].toIntOrNull() ?: return null
        val day = m.groupValues[3].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        return m.value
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

    private fun isNoisePropertyName(name: String): Boolean {
        val l = name.lowercase(Locale.ROOT)
        return l.contains("timeout") ||
            l.contains("countdown") ||
            l.contains("interval") ||
            l.contains("delay") ||
            l.contains("winner") ||
            l.contains("score") ||
            l.contains("point") ||
            l.contains("history") ||
            l.contains("limit") ||
            l.contains("expire") ||
            l.contains("close") ||
            l.contains("version") ||
            l.contains("phone") ||
            l.contains("sms")
    }

    private fun looksLikeHourKey(key: String): Boolean {
        val l = key.lowercase(Locale.ROOT)
        return l.contains("hour") || l.contains("start") || l.contains("open") || l.startsWith("q") || l.startsWith("s")
    }

    /**
     * Collapses raw extracted items STRICTLY by (specificDate, startMinuteOfDay).
     * Eliminates multi-day question-bank explosion (e.g. 90 entries across 30 days sharing the
     * same 3 start times -> collapsed cleanly into 3 daily slots: السؤال الأول، الثاني، الثالث).
     */
    internal fun deduplicateAndNormalizeSlots(
        rawSlots: List<ScheduledSlot>,
        nowMs: Long = System.currentTimeMillis(),
        maxPerDay: Int = MAX_DAILY_SLOTS_STRUCTURED
    ): List<ScheduledSlot> {
        if (rawSlots.isEmpty()) return emptyList()

        val yesterdayIso = todayIsoDate(nowMs - 86_400_000L)
        val valid = rawSlots.filter { slot ->
            slot.startMinuteOfDay in 0 until 1440 &&
                (slot.specificDate.isNullOrBlank() || slot.specificDate >= yesterdayIso)
        }
        if (valid.isEmpty()) return emptyList()

        val byDate = valid.groupBy { it.specificDate.orEmpty() }
        val normalized = mutableListOf<ScheduledSlot>()

        for ((dateKey, dateSlots) in byDate.entries.sortedBy { it.key }) {
            val byMinute = dateSlots.groupBy { it.startMinuteOfDay }
            if (byMinute.size > maxPerDay) {
                Log.w(TAG, "Rejecting noisy schedule group date='${dateKey.ifEmpty { "daily" }}' with ${byMinute.size} distinct times (max=$maxPerDay)")
                continue
            }
            val sortedMinutes = byMinute.keys.sorted()
            val daySlotCount = sortedMinutes.size

            for ((orderIdx, minute) in sortedMinutes.withIndex()) {
                val dailyOrdinal = orderIdx + 1
                val group = byMinute[minute].orEmpty()

                val chosenTitle: String
                val chosenQuestionKey: String?

                if (group.size == 1) {
                    val single = group[0]
                    if (single.hasExplicitTitle && isCleanDailyTitle(single.title, daySlotCount)) {
                        chosenTitle = single.title.trim()
                        chosenQuestionKey = extractCleanQuestionKey(single.id, chosenTitle)
                            ?.takeIf { isKeyWithinDailyRange(it, daySlotCount) }
                    } else {
                        chosenTitle = defaultQuestionLabel(dailyOrdinal)
                        chosenQuestionKey = null
                    }
                } else {
                    // Multiple raw items shared the exact same start time (e.g. 30-day bank collapsed to 1 daily time).
                    val distinctExplicitTitles = group
                        .filter { it.hasExplicitTitle && isCleanDailyTitle(it.title, daySlotCount) }
                        .map { it.title.trim() }
                        .distinct()
                    if (distinctExplicitTitles.size == 1) {
                        chosenTitle = distinctExplicitTitles[0]
                        chosenQuestionKey = extractCleanQuestionKey(null, chosenTitle)
                            ?.takeIf { isKeyWithinDailyRange(it, daySlotCount) }
                    } else {
                        chosenTitle = defaultQuestionLabel(dailyOrdinal)
                        chosenQuestionKey = null
                    }
                }

                normalized.add(
                    ScheduledSlot(
                        id = "slot_$minute",
                        title = chosenTitle,
                        startMinuteOfDay = minute,
                        specificDate = dateKey.ifBlank { null },
                        displayTime = formatDisplayTime(minute),
                        realQuestionKey = chosenQuestionKey,
                        hasExplicitTitle = true
                    )
                )
            }
        }

        return normalized.sortedWith(compareBy<ScheduledSlot>({ it.specificDate.orEmpty() }, { it.startMinuteOfDay }))
    }

    /**
     * Checks whether a title is a clean, genuine daily question label rather than a bank/cumulative
     * number (such as "السؤال رقم 45" or "السؤال رقم 90" when the day only has 3 start times).
     */
    private fun isCleanDailyTitle(rawTitle: String, daySlotCount: Int): Boolean {
        val t = normalizeArabicDigits(rawTitle).trim()
        if (t.length < 2 || t.length > 60) return false
        if (t.equals("سؤال المسابقة", ignoreCase = true)) return false
        val numMatch = Regex("""(?:السؤال|سؤال|الجولة|Question|Round|Q)\s*(?:رقم\s*)?(\d+)""", RegexOption.IGNORE_CASE).find(t)
        if (numMatch != null) {
            val n = numMatch.groupValues[1].toIntOrNull() ?: return false
            if (n < 1 || n > daySlotCount.coerceAtLeast(1) || n > MAX_DAILY_SLOTS_TEXT) return false
        }
        return true
    }

    private fun extractCleanQuestionKey(rawId: String?, explicitTitle: String?): String? {
        val titleNorm = explicitTitle?.let { normalizeArabicDigits(it).trim() }.orEmpty()
        if (titleNorm.isNotEmpty()) {
            val ordinal = parseArabicOrdinalNumber(titleNorm)
            if (ordinal != null) return "q$ordinal"
            val numMatch = Regex("""(?:السؤال|سؤال|الجولة|Question|Round|Q)\s*(?:رقم\s*)?(\d{1,2})\b""", RegexOption.IGNORE_CASE).find(titleNorm)
            if (numMatch != null) {
                val n = numMatch.groupValues[1].toIntOrNull()
                if (n != null && n in 1..MAX_DAILY_SLOTS_TEXT) return "q$n"
            }
        }
        val idNorm = rawId?.let { normalizeArabicDigits(it).trim().lowercase(Locale.ROOT) }.orEmpty()
        val idMatch = Regex("""^(?:q|question[_-]?|round[_-]?|slot[_-]?)(\d{1,2})$""").find(idNorm)
        if (idMatch != null) {
            val n = idMatch.groupValues[1].toIntOrNull()
            if (n != null && n in 1..MAX_DAILY_SLOTS_TEXT) return "q$n"
        }
        return null
    }

    private fun isKeyWithinDailyRange(key: String, daySlotCount: Int): Boolean {
        val n = Regex("""^q(\d+)$""").find(key)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return true
        return n in 1..daySlotCount.coerceAtLeast(1)
    }

    private fun parseArabicOrdinalNumber(text: String): Int? {
        return when {
            text.contains("الأول") || text.contains("الاول") || text.contains("الأولى") || text.contains("الاولى") -> 1
            text.contains("الثاني") || text.contains("الثانية") -> 2
            text.contains("الثالث") || text.contains("الثالثة") -> 3
            text.contains("الرابع") || text.contains("الرابعة") -> 4
            text.contains("الخامس") || text.contains("الخامسة") -> 5
            text.contains("السادس") || text.contains("السادسة") -> 6
            text.contains("السابع") || text.contains("السابعة") -> 7
            text.contains("الثامن") || text.contains("الثامنة") -> 8
            text.contains("التاسع") || text.contains("التاسعة") -> 9
            text.contains("العاشر") || text.contains("العاشرة") -> 10
            else -> null
        }
    }

    private fun sanitizeFallbackAlarmTitle(rawTitle: String): String {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return "سؤال المسابقة"
        return if (isCleanDailyTitle(trimmed, MAX_DAILY_SLOTS_TEXT)) trimmed else "سؤال المسابقة"
    }

    private fun defaultQuestionLabel(number: Int): String = when (number) {
        1 -> "السؤال الأول"
        2 -> "السؤال الثاني"
        3 -> "السؤال الثالث"
        4 -> "السؤال الرابع"
        5 -> "السؤال الخامس"
        6 -> "السؤال السادس"
        7 -> "السؤال السابع"
        8 -> "السؤال الثامن"
        9 -> "السؤال التاسع"
        10 -> "السؤال العاشر"
        else -> "سؤال المسابقة"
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
