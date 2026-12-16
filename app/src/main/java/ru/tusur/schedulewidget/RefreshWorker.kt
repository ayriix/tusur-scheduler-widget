package ru.tusur.schedulewidget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import javax.net.ssl.HttpsURLConnection

class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private const val TAG = "TusurRefreshWorker"
        const val KEY_FORCE_STATUS_REFRESH = "force_status_refresh"
        private const val STATUS_REFRESH_INTERVAL_MILLIS = 12L * 60L * 60L * 1000L
        private const val STATUS_LOOKAHEAD_DAYS = 90L
        private val TOMSK_ZONE = ZoneId.of("Asia/Tomsk")
    }

    override suspend fun doWork(): Result {
        var connection: HttpURLConnection? = null
        return try {
            val group = ScheduleStore.selectedGroup(applicationContext)
            val calendarUrl = URL(group.calendarUrl)
            connection = openConnection(
                calendarUrl,
                accept = "text/calendar, text/plain, */*",
                readTimeoutMillis = 40_000
            )
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Сайт ТУСУРа ответил кодом $code")
            val calendar = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (!hasCalendarEnvelope(calendar)) {
                throw IllegalStateException("Сайт вернул ответ не в формате календаря")
            }

            val lessons = IcalParser.parse(calendar)
            val eventCount = Regex("(?im)^BEGIN:VEVENT\\s*$").findAll(calendar).count()
            if (eventCount > 0 && lessons.isEmpty()) {
                // Do not wipe a working offline cache when the feed contains events
                // that the current parser cannot understand.
                throw IllegalStateException("Не удалось прочитать занятия из календаря")
            }

            // An empty but valid VCALENDAR is authoritative and must replace old lessons.
            var finalLessons = lessons
            ScheduleStore.save(applicationContext, finalLessons)
            ScheduleStore.setError(applicationContext, "")

            // The .ics export contains ordinary lessons only. The HTML week grid also
            // carries holiday labels and subgroup tooltip details absent from some feeds.
            if (shouldRefreshDayStatuses()) {
                runCatching { finalLessons = refreshDayStatuses(group, lessons) }
                    .onFailure { Log.w(TAG, "Не удалось обновить статусы/подгруппы из недельного календаря", it) }
                if (finalLessons != lessons) ScheduleStore.save(applicationContext, finalLessons)
            }

            updateWidgets(applicationContext)
            Result.success()
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось обновить расписание", error)
            ScheduleStore.setError(applicationContext, TusurTls.userFacingError(error))
            updateWidgets(applicationContext)
            if (TusurTls.shouldRetry(error) && runAttemptCount < 2) Result.retry() else Result.failure()
        } finally {
            connection?.disconnect()
        }
    }

    private fun shouldRefreshDayStatuses(): Boolean {
        if (inputData.getBoolean(KEY_FORCE_STATUS_REFRESH, false)) return true
        if (ScheduleStore.dayStatusParserVersion(applicationContext) != ScheduleStore.DAY_STATUS_PARSER_VERSION) return true
        val updatedAt = ScheduleStore.dayStatusesUpdatedAt(applicationContext)
        return updatedAt == 0L || System.currentTimeMillis() - updatedAt >= STATUS_REFRESH_INTERVAL_MILLIS
    }

    /** Fetches the official week pages so holidays and session days are not mistaken for blank days. */
    private fun refreshDayStatuses(group: GroupOption, lessons: List<Lesson>): List<Lesson> {
        val groupUrl = URL(group.browserUrl)
        val indexHtml = fetchText(groupUrl)
        if (!TimetablePageParser.isGroupPage(indexHtml, group.name) ||
            !TimetablePageParser.hasWeekGrid(indexHtml)) {
            throw IllegalStateException("Не удалось распознать страницу расписания группы ${group.name}")
        }

        val today = LocalDate.now(TOMSK_ZONE)
        val firstVisibleWeek = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusDays(7)
        val lastVisibleDate = today.plusDays(STATUS_LOOKAHEAD_DAYS)
        val weekPages = TimetablePageParser.parseWeekPages(indexHtml, groupUrl)
            .filter { it.startDate >= firstVisibleWeek && it.startDate <= lastVisibleDate }
            .distinctBy { it.url.toExternalForm() }

        if (weekPages.isEmpty()) {
            throw IllegalStateException("На странице группы не найдены ссылки на недели расписания")
        }

        val statuses = mutableListOf<ScheduleDayStatus>()
        val subgroupByDateAndTime = mutableMapOf<String, String>()
        weekPages.forEach { week ->
            val html = fetchText(week.url)
            if (!TimetablePageParser.isGroupPage(html, group.name) ||
                !TimetablePageParser.hasWeekGrid(html)) {
                throw IllegalStateException("Не удалось прочитать неделю с ${week.startDate}")
            }
            val isUnpublishedWeek = TimetablePageParser.hasUnpublishedScheduleNotice(html)
            val parsedStatuses = TimetablePageParser.parseDayStatuses(html, week.startDate)
            if (isUnpublishedWeek && TimetablePageParser.hasStatusMarkers(html) && parsedStatuses.isEmpty()) {
                throw IllegalStateException(
                    "Не удалось сопоставить статусы дней недели с ${week.startDate}"
                )
            }
            statuses += parsedStatuses
            subgroupByDateAndTime.putAll(TimetablePageParser.parseSubgroups(html))
        }

        // Replace the cache only after every requested week was fetched and validated.
        // A temporary error must not erase already known holiday/session labels.
        ScheduleStore.saveDayStatuses(applicationContext, statuses.distinctBy { it.date })
        Log.i(TAG, "Обновлены статусы дней: ${statuses.size}, подгрупп: ${subgroupByDateAndTime.size}, проверено недель: ${weekPages.size}")
        return lessons.map { lesson ->
            if (lesson.subgroup.isNotBlank()) return@map lesson
            val local = java.time.Instant.ofEpochMilli(lesson.start).atZone(TOMSK_ZONE)
            val key = "${local.toLocalDate()}|${local.format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))}"
            lesson.copy(subgroup = subgroupByDateAndTime[key].orEmpty())
        }
    }

    private fun fetchText(url: URL): String {
        val connection = openConnection(
            url,
            accept = "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
            readTimeoutMillis = 15_000
        )
        return try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("Сайт ТУСУРа ответил кодом $code")
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: URL, accept: String, readTimeoutMillis: Int): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            // Android 7+ uses the host-specific Network Security Config. Android 6
            // needs the same GlobalSign R46 compatibility via an explicit trust manager.
            if (this is HttpsURLConnection && TusurTls.isSupportedHost(url.host) &&
                Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                sslSocketFactory = TusurTls.legacySocketFactory(applicationContext, url.host)
            }
            connectTimeout = 12_000
            readTimeout = readTimeoutMillis
            requestMethod = "GET"
            setRequestProperty("User-Agent", "TUSUR-Schedule/2.0 (Android)")
            setRequestProperty("Accept", accept)
            setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9")
        }

    private fun hasCalendarEnvelope(calendar: String): Boolean {
        val normalized = calendar.removePrefix("\uFEFF")
        val hasBegin = Regex("(?im)^BEGIN:VCALENDAR\\s*$").containsMatchIn(normalized)
        val hasEnd = Regex("(?im)^END:VCALENDAR\\s*$").containsMatchIn(normalized)
        return hasBegin && hasEnd
    }

    private fun updateWidgets(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, ScheduleWidgetProvider::class.java))
        ids.forEach { ScheduleWidgetProvider.update(context, manager, it) }
    }
}
