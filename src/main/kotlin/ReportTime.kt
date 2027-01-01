package me.centralhardware.airportweatherbot

import java.time.Duration
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

/**
 * Reports carry only the day of the month. Picks the month that puts the moment closest to
 * [reference], so that month and year boundaries work. [hour] may be 24.
 */
fun resolveReportTime(day: Int, hour: Int, minute: Int, reference: Instant): Instant? {
    val month = YearMonth.from(reference.atOffset(ZoneOffset.UTC))
    return (-1L..1L)
        .map { month.plusMonths(it) }
        .filter { day >= 1 && day <= it.lengthOfMonth() }
        .map {
            it.atDay(day).atStartOfDay()
                .plusHours(hour.toLong())
                .plusMinutes(minute.toLong())
                .toInstant(ZoneOffset.UTC)
        }
        .minByOrNull { Duration.between(reference, it).abs() }
}
