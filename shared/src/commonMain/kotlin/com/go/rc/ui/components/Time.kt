package com.go.rc.ui.components

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** 本地时区的 `yyyy-MM-dd HH:mm`。 */
@OptIn(ExperimentalTime::class)
internal fun formatLocalTime(epochMillis: Long): String {
    val time = epochMillis.toLocal()
    return "${time.year}-${time.monthDay()} ${time.hourMinute()}"
}

/** 列表里用的短写：今天只写时刻，今年内省去年份。 */
@OptIn(ExperimentalTime::class)
internal fun formatShortTime(
    epochMillis: Long,
    nowMillis: Long = Clock.System.now().toEpochMilliseconds(),
): String {
    val time = epochMillis.toLocal()
    val now = nowMillis.toLocal()
    return when {
        time.date == now.date -> time.hourMinute()
        time.year == now.year -> "${time.monthDay()} ${time.hourMinute()}"
        else -> "${time.year}-${time.monthDay()}"
    }
}

@OptIn(ExperimentalTime::class)
private fun Long.toLocal(): LocalDateTime = Instant.fromEpochMilliseconds(this).toLocalDateTime(TimeZone.currentSystemDefault())

private fun Int.pad() = toString().padStart(2, '0')

private fun LocalDateTime.monthDay() = "${(month.ordinal + 1).pad()}-${day.pad()}"

private fun LocalDateTime.hourMinute() = "${hour.pad()}:${minute.pad()}"
