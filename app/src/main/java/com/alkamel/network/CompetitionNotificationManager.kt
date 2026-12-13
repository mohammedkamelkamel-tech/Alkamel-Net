package com.alkamel.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
 * Dynamically reads competition question start times ONLY from the live network page
 * (http://k.net/competition.html) without hardcoding fixed hours, durations, or timers
 * inside the application.
 *
 * Question duration, timers, question flow, and progress storage are managed entirely by
 * http://k.net/competition.html. This manager only tracks question start times and posts
 * a single local notification when each start time arrives.
 */
object CompetitionNotificationManager {

    const val EXTRA_OPEN_COMPETITION = "alkamel_open_competition"

    private const val TAG = "AlkamelNet-Competition"
    private const val PREFS_NAME = "alkamel_competition_notifications"
    private const val KEY_CACHED_SCHEDULE_JSON = "cached_schedule_json"
    private const val KEY_NOTIFIED_KEYS = "notified_keys"
    private const val KEY_LAST_FETCH_MS = "last_fetch_ms"
    private const val EVENTS_CHANNEL_ID = "alkamel_events"
    private const val NOTIFICATION_BASE_ID = 52400
    // Small arrival tolerance purely to catch the exact start minute across periodic polls
    // (does not model or assume any question duration).
    private const val START_ARRIVAL_TOLERANCE_MINUTES = 2
    private const val MAX_STORED_NOTIFIED_KEYS = 80

    data class ScheduledSlot(
        val id: String,
        val title: String,
        val startMinuteOfDay: Int,
        val specificDate: String? = null,
        val displayTime: String = ""
    )

    /**
     * Refreshes question start times from http://k.net/competition.html when due and
     * fires a single local notification when a scheduled question start time arrives.
     */
    fun syncAndCheckNotifications(context: Context, forceFetch: Boolean = false) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val nowMs = System.currentTimeMillis()
        val lastFetch = prefs.getLong(KEY_LAST_FETCH_MS, 0L)

        // Refresh start times from http://k.net/competition.html every ~45 seconds (or immediately when forced)
        if (forceFetch || (nowMs - lastFetch) >= 45_000L) {
            prefs.edit().putLong(KEY_LAST_FETCH_MS, nowMs).apply()
            fetchLiveStartTimes(appContext)
        }

        evaluateStartTimes(appContext, nowMs)
    }

    /**
     * Accepts dynamic start-time schedule JSON read directly from http://k.net/competition.html
     * (via AndroidBridge.syncCompetitionSchedule) and immediately evaluates start times.
     */
    fun ingestScheduleFromWeb(context: Context, rawJson: String) {
        if (rawJson.isBlank()) return
        val appContext = context.applicationContext
        val parsed = parseScheduleJson(rawJson)
        if (parsed.isNotEmpty()) {
            saveCachedSchedule(appContext, parsed)
            evaluateStartTimes(appContext, System.currentTimeMillis())
        }
    }

    private fun fetchLiveStartTimes(context: Context) {
        val html = httpGetNoCache(CompetitionOverlay.COMPETITION_URL) ?: return
        val parsed = parseScheduleFromSource(html)
        if (parsed.isNotEmpty()) {
            saveCachedSchedule(context, parsed)
        }
    }

    private fun httpGetNoCache(urlString: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
                setRequestProperty("Pragma", "no-cache")
                setRequestProperty("Connection", "close")
            }
            if (connection.responseCode !in 200..299) {
                null
            } else {
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Unable to fetch competition page: $urlString", e)
            null
        } finally {
            connection?.disconnect()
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

        // 3. HTML data attributes (data-start-time / data-time / data-start-hour)
        val fromDataAttrs = parseDataAttributes(trimmed)
        if (fromDataAttrs.isNotEmpty()) return fromDataAttrs

        // 4. JavaScript object literals with start-time keys inside inline <script> blocks
        val fromJsObjects = parseJsScheduleObjects(trimmed)
        if (fromJsObjects.isNotEmpty()) return fromJsObjects

        // 5. Structured question+start-time labels inside competition.html text
        return parseTextSchedule(trimmed)
    }

    internal fun parseScheduleJson(rawJson: String): List<ScheduledSlot> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array: JSONArray = try {
            when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("questions")
                        ?: obj.optJSONArray("schedule")
                        ?: obj.optJSONArray("slots")
                        ?: obj.optJSONArray("rounds")
                        ?: obj.optJSONArray("items")
                        ?: JSONArray().put(obj)
                }
                else -> return emptyList()
            }
        } catch (_: Exception) {
            return emptyList()
        }

        val slots = mutableListOf<ScheduledSlot>()
        for (i in 0 until array.length()) {
            val entry = array.opt(i) ?: continue
            when (entry) {
                is JSONObject -> {
                    val slot = parseSlotJsonObject(entry, i)
                    if (slot != null) slots.add(slot)
                }
                is String -> {
                    val parsed = parseClockExpression(entry)
                    if (parsed != null) {
                        slots.add(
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
            }
        }
        return deduplicateSlots(slots)
    }

    private fun parseSlotJsonObject(obj: JSONObject, index: Int): ScheduledSlot? {
        if (obj.has("enabled") && !obj.optBoolean("enabled", true)) return null
        if (obj.has("disabled") && obj.optBoolean("disabled", false)) return null

        val startExpr = firstNonBlank(
            obj,
            "startTime", "start_time", "startAt", "start_at", "start",
            "openTime", "open_time", "publishAt", "scheduledAt", "time", "at"
        )
        val parsedStart = if (startExpr != null) {
            parseClockExpression(startExpr)
        } else {
            parseHourMinuteFields(
                obj,
                listOf("startHour", "start_hour", "hour", "h"),
                listOf("startMinute", "start_minute", "minute", "min", "m")
            )
        } ?: return null

        val explicitDate = firstNonBlank(obj, "date", "day", "contestDate", "scheduledDate")?.let { extractIsoDate(it) }
        val rawId = firstNonBlank(obj, "id", "key", "code", "questionId", "number", "index") ?: "q${index + 1}"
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
        val tagRegex = Regex("""<[^>]+data-(?:start-?time|time|start-?hour)\s*=\s*["'][^"']+["'][^>]*>""", RegexOption.IGNORE_CASE)
        var idx = 0
        for (tagMatch in tagRegex.findAll(html)) {
            val tag = tagMatch.value
            val startVal = extractHtmlAttr(tag, "data-start-time")
                ?: extractHtmlAttr(tag, "data-starttime")
                ?: extractHtmlAttr(tag, "data-time")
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

    private fun parseJsScheduleObjects(html: String): List<ScheduledSlot> {
        val scripts = Regex("""<script\b[^>]*>(.*?)</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { it.groupValues[1] }
            .joinToString("\n")
        if (scripts.isBlank()) return emptyList()

        val slots = mutableListOf<ScheduledSlot>()
        // Match individual JS object blocks like { id: 1, title: '...', startTime: 'HH:MM' }
        val objRegex = Regex("""\{[^{}]{8,800}\}""")
        var idx = 0
        for (match in objRegex.findAll(scripts)) {
            val block = match.value
            val startStr = extractJsStringProp(
                block,
                "startTime", "start_time", "startAt", "start_at", "start",
                "openTime", "open_time", "publishAt", "scheduledAt", "time", "at"
            )
            val parsedStart = if (startStr != null) {
                parseClockExpression(startStr)
            } else {
                val h = extractJsIntProp(block, "startHour", "start_hour", "hour")
                val m = extractJsIntProp(block, "startMinute", "start_minute", "minute") ?: 0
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

    private fun parseTextSchedule(html: String): List<ScheduledSlot> {
        val noScripts = html
            .replace(Regex("""<script\b[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<style\b[^>]*>.*?</style>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
            .replace(Regex("""<[^>]+>"""), "\n")
        val normalized = normalizeArabicDigits(noScripts)

        val slots = mutableListOf<ScheduledSlot>()
        val lineRegex = Regex(
            """((?:السؤال\s*(?:الأول|الاول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|\d+)|الجولة\s*\d+|Question\s*\d+)[^\n]{0,80})""",
            RegexOption.IGNORE_CASE
        )
        var idx = 0
        for (m in lineRegex.findAll(normalized)) {
            val segment = m.groupValues[1]
            val parsed = parseClockExpression(segment) ?: continue
            val label = Regex("""^(?:السؤال\s*(?:الأول|الاول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|\d+)|الجولة\s*\d+|Question\s*\d+)""", RegexOption.IGNORE_CASE)
                .find(segment)?.value?.trim() ?: defaultQuestionLabel(idx + 1)
            slots.add(
                ScheduledSlot(
                    id = "q${idx + 1}",
                    title = label,
                    startMinuteOfDay = parsed.minuteOfDay,
                    specificDate = parsed.isoDate,
                    displayTime = formatDisplayTime(parsed.minuteOfDay)
                )
            )
            idx++
        }
        return deduplicateSlots(slots)
    }

    private fun evaluateStartTimes(context: Context, nowMs: Long) {
        val slots = loadCachedSchedule(context)
        if (slots.isEmpty()) return

        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val today = todayIsoDate(cal)
        val currentMinuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

        for ((index, slot) in slots.withIndex()) {
            if (!slot.specificDate.isNullOrBlank() && slot.specificDate != today) continue

            val startMin = slot.startMinuteOfDay
            val minutesSinceStart = currentMinuteOfDay - startMin
            if (minutesSinceStart !in 0..START_ARRIVAL_TOLERANCE_MINUTES) continue

            // Dedup key binds day + slot ID + exact start minute.
            // If a question's start time is updated on http://k.net/competition.html, the key changes
            // automatically so the user receives the start notification at the new time without duplicates.
            val dedupKey = "$today|${slot.id}|$startMin"
            if (isAlreadyNotified(prefs, dedupKey)) continue

            markNotified(prefs, dedupKey)
            val timeLabel = slot.displayTime.ifBlank { formatDisplayTime(startMin) }
            val notifTitle = "🏆 بدأ ${slot.title} في مسابقة شبكة الكامل"
            val notifBody = "حان وقت بدء ${slot.title} ($timeLabel) — اضغط للدخول إلى صفحة المسابقة."
            postCompetitionNotification(
                context = context,
                notificationId = NOTIFICATION_BASE_ID + ((slot.id.hashCode() + index) and 0x3FF),
                title = notifTitle,
                body = notifBody
            )
        }
    }

    private fun postCompetitionNotification(
        context: Context,
        notificationId: Int,
        title: String,
        body: String
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureEventsChannel(context)

        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.alkamel.network.action.OPEN_COMPETITION"
            putExtra(EXTRA_OPEN_COMPETITION, true)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(context, notificationId, openIntent, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, EVENTS_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            context.getSystemService(NotificationManager::class.java).notify(notificationId, notification)
        }.onFailure {
            Log.w(TAG, "Unable to show competition notification", it)
        }
    }

    private fun ensureEventsChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                EVENTS_CHANNEL_ID,
                "تنبيهات شبكة الكامل",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات بدء أسئلة مسابقة الشبكة والإعلانات وتأكيد العمل في الخلفية"
                enableVibration(true)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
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

    internal data class ParsedClock(val minuteOfDay: Int, val isoDate: String?)

    internal fun parseClockExpression(raw: String): ParsedClock? {
        val s = normalizeArabicDigits(raw).trim()
        if (s.isEmpty()) return null
        val isoDate = extractIsoDate(s)

        // 1. ISO date-time or 24-hour HH:MM(:SS)? with optional AM/PM marker
        val hhmmRegex = Regex(
            """(?:^|[\sT(])(\d{1,2})\s*:\s*(\d{2})(?::\d{2})?\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|مساءً|مساءا|مساء)?(?:$|[\s),.\-،])"""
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

        // 2. Hour with explicit AM/PM marker without minutes
        val hourMeridiemRegex = Regex(
            """(?:^|[\s(])(\d{1,2})\s*(AM|PM|am|pm|ص|م|صباحاً|صباحا|مساءً|مساءا|مساء)(?:$|[\s),.\-،])"""
        )
        val hm = hourMeridiemRegex.find(s)
        if (hm != null) {
            val rawHour = hm.groupValues[1].toIntOrNull() ?: return null
            val meridiem = hm.groupValues[2].trim().lowercase(Locale.ROOT)
            val hour = applyMeridiem(rawHour, meridiem) ?: return null
            return ParsedClock(hour * 60, isoDate)
        }

        return null
    }

    private fun applyMeridiem(rawHour: Int, meridiem: String): Int? {
        return when {
            meridiem.isEmpty() -> if (rawHour in 0..23) rawHour else null
            meridiem in setOf("pm", "م", "مساءً", "مساءا", "مساء") -> when {
                rawHour in 1..11 -> rawHour + 12
                rawHour == 12 -> 12
                rawHour in 13..23 -> rawHour
                else -> null
            }
            meridiem in setOf("am", "ص", "صباحاً", "صباحا") -> when {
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

    private fun todayIsoDate(cal: Calendar = Calendar.getInstance()): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(cal.timeInMillis))
    }
}
