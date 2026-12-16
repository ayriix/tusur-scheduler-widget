package ru.tusur.schedulewidget

import java.time.LocalDate

data class ScheduleDayStatus(
    val date: LocalDate,
    val label: String,
    val type: String
) {
    companion object {
        const val HOLIDAY = "holiday"
        const val EXAM_SESSION = "exam_session"
        const val VACATION = "vacation"
    }
}
