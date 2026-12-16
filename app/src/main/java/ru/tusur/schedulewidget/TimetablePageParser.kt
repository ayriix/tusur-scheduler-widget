package ru.tusur.schedulewidget

import org.jsoup.Jsoup
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Reads the week navigation and day-level labels from the official TUSUR group page.
 * These labels (holidays and exam-session periods) are not ordinary lessons and are
 * not present in the group's .ics export when a week has no published timetable.
 */
object TimetablePageParser {
    data class WeekPage(val startDate: LocalDate, val url: URL)

    private val weekLabelPattern = Regex(
        "(?:^|\\s)\\d+\\s+(?:неч[её]тная|ч[её]тная)\\s+с\\s+(\\d{1,2})\\s+([\\p{L}.]+)\\s+(\\d{4})",
        RegexOption.IGNORE_CASE
    )

    private val dayHeaderPattern = Regex(
        "^(пн|вт|ср|чт|пт|сб)\\.?\\s*,?\\s*\\d{1,2}\\s+[\\p{L}.]+$",
        RegexOption.IGNORE_CASE
    )

    private val months = mapOf(
        "января" to 1, "янв" to 1,
        "февраля" to 2, "фев" to 2,
        "марта" to 3, "мар" to 3,
        "апреля" to 4, "апр" to 4,
        "мая" to 5,
        "июня" to 6, "июн" to 6,
        "июля" to 7, "июл" to 7,
        "августа" to 8, "авг" to 8,
        "сентября" to 9, "сен" to 9, "сент" to 9,
        "октября" to 10, "окт" to 10,
        "ноября" to 11, "ноя" to 11,
        "декабря" to 12, "дек" to 12
    )

    /** Extracts links such as "19 нечётная с 4 января 2027" -> ?week_id=857. */
    fun parseWeekPages(html: String, baseUrl: URL): List<WeekPage> {
        val document = Jsoup.parse(html, baseUrl.toString())
        return document.select("a[href]").mapNotNull { anchor ->
            val href = anchor.absUrl("href").ifBlank { return@mapNotNull null }
            if (!href.contains("week_id=")) return@mapNotNull null

            val match = weekLabelPattern.find(normalize(anchor.text())) ?: return@mapNotNull null
            val day = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val monthName = match.groupValues[2].trimEnd('.').lowercase(Locale.ROOT)
            val month = months[monthName] ?: return@mapNotNull null
            val year = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
            val date = runCatching { LocalDate.of(year, month, day) }.getOrNull()
                ?: return@mapNotNull null

            runCatching { WeekPage(date, URL(href)) }.getOrNull()
        }.distinctBy { it.startDate }
            .sortedBy { it.startDate }
    }

    /**
     * Parses the six Monday-Saturday columns in the weekly timetable grid.
     * Day labels are mapped by their column position, not by text order elsewhere
     * on the page, so repeated page headings cannot create false dates.
     */
    fun parseDayStatuses(html: String, weekStart: LocalDate): List<ScheduleDayStatus> {
        val document = Jsoup.parse(html)
        val result = linkedMapOf<LocalDate, ScheduleDayStatus>()
        val unpublished = hasUnpublishedScheduleNotice(html)

        document.select("table").forEach { table ->
            val rows = table.select("tr")
            val headerRow = rows.firstOrNull { row ->
                directCells(row).count { dayHeaderPattern.matches(normalize(it.text())) } >= 5
            } ?: return@forEach
            val header = directCells(headerRow).mapIndexedNotNull { index, cell ->
                if (dayHeaderPattern.matches(normalize(cell.text()))) index else null
            }

            val dayCells = Array(6) { mutableListOf<String>() }
            rows.filter { it !== headerRow }.forEach { row ->
                val cells = directCells(row)
                cells.forEachIndexed { column, cell ->
                    val dayIndex = header.indexOf(column)
                    if (dayIndex !in 0..5) return@forEachIndexed
                    val text = normalize(cell.text())
                    if (text.isNotBlank()) dayCells[dayIndex] += text
                }
            }

            dayCells.forEachIndexed { dayIndex, values ->
                val statuses = values.mapNotNull(::parseStatus)
                val holidayCount = statuses.count { it.second == ScheduleDayStatus.HOLIDAY }
                val examCount = statuses.count { it.second == ScheduleDayStatus.EXAM_SESSION }
                val vacationCount = statuses.count { it.second == ScheduleDayStatus.VACATION }

                // In a published week TUSUR repeats the holiday label in every lesson slot
                // of that date. Require a clear majority and no ordinary lesson text, so a
                // single holiday cell cannot suppress the rest of a teaching day.
                val status = when {
                    unpublished && statuses.isNotEmpty() -> statuses.first()
                    !unpublished && holidayCount >= 4 && holidayCount == values.size ->
                        "Праздничный день" to ScheduleDayStatus.HOLIDAY
                    !unpublished && vacationCount >= 4 && vacationCount == values.size ->
                        "Каникулы" to ScheduleDayStatus.VACATION
                    !unpublished && examCount >= 4 && examCount == values.size ->
                        "Экзаменационная сессия" to ScheduleDayStatus.EXAM_SESSION
                    else -> null
                } ?: return@forEachIndexed

                val date = weekStart.plusDays(dayIndex.toLong())
                result[date] = ScheduleDayStatus(date, status.first, status.second)
            }
        }
        return result.values.toList()
    }


    /**
     * Reads subgroup information from the expanded lesson details (the same data shown
     * by TUSUR's small question-mark tooltip): "Комментарий: подгруппа а".
     * Keys use local date + lesson start time to match the corresponding iCalendar event.
     */
    fun parseSubgroups(html: String): Map<String, String> {
        val document = Jsoup.parse(html)
        val result = linkedMapOf<String, String>()
        val subgroupPattern = Regex("(?i)подгруппа\\s*([а-яa-z])")
        val datePattern = Regex("(?i)дата проведения:\\s*(\\d{2}\\.\\d{2}\\.\\d{4})")
        val timePattern = Regex("(?i)время проведения:\\s*(\\d{2}:\\d{2})\\s*[-–]\\s*(\\d{2}:\\d{2})")
        val dateFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.ROOT)

        document.select("*").forEach { element ->
            val ownText = normalize(element.ownText())
            if (!ownText.contains("подгруппа")) return@forEach
            val subgroup = subgroupPattern.find(ownText)?.groupValues?.getOrNull(1)
                ?.lowercase(Locale.ROOT) ?: return@forEach

            var candidate: org.jsoup.nodes.Element? = element
            var details = ""
            for (depth in 0 until 7) {
                val current = candidate ?: break
                val text = normalize(current.text())
                if (datePattern.containsMatchIn(text) && timePattern.containsMatchIn(text)) {
                    details = text
                    break
                }
                candidate = current.parent()
            }
            if (details.isBlank()) return@forEach
            val dateText = datePattern.find(details)?.groupValues?.getOrNull(1) ?: return@forEach
            val startTime = timePattern.find(details)?.groupValues?.getOrNull(1) ?: return@forEach
            val date = runCatching { LocalDate.parse(dateText, dateFormatter) }.getOrNull()
                ?: return@forEach
            result["${date}|${startTime}"] = subgroup
        }
        return result
    }

    /** True when TUSUR explicitly says that the selected week has no published timetable. */
    fun hasUnpublishedScheduleNotice(html: String): Boolean =
        normalize(Jsoup.parse(html).text())
            .contains("на данную неделю еще не опубликовано расписание")

    /** A lightweight guard against saving labels from an unrelated or error page. */
    fun isGroupPage(html: String, groupName: String): Boolean {
        val title = Jsoup.parse(html).selectFirst("h1")?.text().orEmpty()
            .lowercase(Locale.ROOT)
        return title.contains("расписание занятий группы") && title.contains(groupName.lowercase(Locale.ROOT))
    }

    /** True when a page contains the expected six-day header row. */
    fun hasWeekGrid(html: String): Boolean {
        val document = Jsoup.parse(html)
        return document.select("table tr").any { row ->
            directCells(row).count { dayHeaderPattern.matches(normalize(it.text())) } >= 5
        }
    }

    /** Detects official status labels even if a future layout change breaks their mapping. */
    fun hasStatusMarkers(html: String): Boolean {
        val document = Jsoup.parse(html)
        return document.select("table tr").any { row ->
            directCells(row).any { parseStatus(it.text()) != null }
        }
    }

    private fun directCells(row: org.jsoup.nodes.Element) = row.children()
        .filter { it.tagName() == "td" || it.tagName() == "th" }

    private fun parseStatus(raw: String): Pair<String, String>? {
        val value = normalize(raw).trimEnd('.', ':')
        return when {
            value == "праздничный день" -> "Праздничный день" to ScheduleDayStatus.HOLIDAY
            value.contains("экзаменационная сессия") -> "Экзаменационная сессия" to ScheduleDayStatus.EXAM_SESSION
            value == "каникулы" || value.startsWith("каникулы ") -> "Каникулы" to ScheduleDayStatus.VACATION
            else -> null
        }
    }

    private fun normalize(value: String): String = value
        .replace('\u00a0', ' ')
        .replace('\u202f', ' ')
        .replace(Regex("\\s+"), " ")
        .trim()
        .lowercase(Locale.ROOT)
        .replace('ё', 'е')
}
