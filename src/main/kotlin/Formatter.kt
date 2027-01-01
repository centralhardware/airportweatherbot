package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning
import io.github.mivek.command.metar.AltimeterMecuryCommand
import io.github.mivek.command.metar.MetarCommandSupplier
import io.github.mivek.enums.Flag
import io.github.mivek.enums.RunwayInfoIndicator
import io.github.mivek.enums.RunwayInfoTrend
import io.github.mivek.enums.TimeIndicator
import io.github.mivek.enums.WeatherChangeType
import io.github.mivek.model.Metar
import io.github.mivek.model.RunwayInfo
import io.github.mivek.model.TAF
import io.github.mivek.model.trend.MetarTrend
import io.github.mivek.model.trend.TafProbTrend
import io.github.mivek.model.trend.TafTrend
import io.github.mivek.parser.MetarParser
import io.github.mivek.parser.TAFParser
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private const val HPA_PER_INCH = 33.8639
private const val MESSAGE_LIMIT = 4096
private val STALE_AFTER: Duration = Duration.ofHours(2)
private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DAY = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)

fun escapeHtml(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** Joins lines, dropping whole lines from the end if the message would not fit into Telegram. */
fun joinWithinLimit(lines: List<String>): String {
    val full = lines.joinToString("\n")
    if (full.length <= MESSAGE_LIMIT) return full
    val kept = StringBuilder()
    for (line in lines) {
        if (kept.length + line.length + 3 > MESSAGE_LIMIT) break
        kept.append(line).append('\n')
    }
    return kept.append('…').toString()
}

private fun String.capitalised(): String = replaceFirstChar { it.uppercase() }

/** Turns raw METAR and TAF texts into Telegram HTML lines. */
class Formatter(private val clock: Clock = Clock.systemUTC()) {
    private val metarParser = MetarParser()
    private val tafParser = TAFParser()
    private val metarGroups = MetarCommandSupplier()

    fun title(station: Station, report: WeatherReport, withCategory: Boolean): String {
        val airport = station.airport
        val name = airport?.displayName ?: report.stationName
        val codes = listOfNotNull(station.icao, airport?.iata).joinToString(" / ")
        val dot = if (!withCategory) "" else when (report.category) {
            "VFR" -> "🟢 "
            "MVFR" -> "🔵 "
            "IFR" -> "🔴 "
            "LIFR" -> "🟣 "
            else -> "⚪ "
        }
        return if (name == null) "$dot<b>${escapeHtml(codes)}</b>" else "$dot<b>${escapeHtml(name)}</b> · $codes"
    }

    fun observation(station: Station, report: WeatherReport): List<String> {
        val raw = report.metar ?: return listOf("No current observation (METAR) for this airport.")
        return decode(raw) { observationLines(metarParser.parse(raw), station.airport?.zone, report) }
    }

    fun forecast(station: Station, report: WeatherReport): List<String> {
        val raw = report.taf ?: return listOf("No forecast (TAF) is issued for this airport.")
        val text = if (raw.startsWith("TAF")) raw else "TAF $raw"
        return decode(raw) { forecastLines(tafParser.parse(text), station.airport?.zone) }
    }

    /** The library rejects or crashes on some valid-looking reports: show those as they are. */
    private fun decode(raw: String, lines: () -> List<String>): List<String> =
        try {
            lines()
        } catch (e: Exception) {
            KSLog.warning("cannot decode report: $raw", e)
            listOf("Could not decode this report, here it is as published:", "<code>${escapeHtml(raw.take(3000))}</code>")
        }

    private fun observationLines(metar: Metar, zone: ZoneId?, report: WeatherReport): List<String> {
        val now = clock.instant()
        val time = checkNotNull(metar.time) { "no observation time" }
        val observed = checkNotNull(resolveReportTime(metar.day, time.hour, time.minute, report.observedAt ?: now)) {
            "impossible observation day"
        }

        val utc = TIME.format(observed.atOffset(ZoneOffset.UTC))
        val header = mutableListOf(
            if (zone == null) "$utc UTC" else "${TIME.format(observed.atZone(zone))} local ($utc UTC)"
        )
        report.category?.let { header += it }
        if (Flag.AUTO in metar.flags) header += "automatic"
        if (Flag.COR in metar.flags) header += "corrected"
        val age = Duration.between(observed, now)
        if (age > STALE_AFTER) header += "⚠️ old report, ${age.toHours()} h ago"

        val lines = mutableListOf(header.joinToString(" · "), "")
        if (Flag.NIL in metar.flags) {
            return lines + "The station sent no data in its latest report."
        }

        val temperature: Int? = metar.temperature
        val dewPoint: Int? = metar.dewPoint
        val degrees = listOfNotNull(temperature?.let { "$it °C" }, dewPoint?.let { "dew point $it °C" })
        if (degrees.isNotEmpty()) lines += "🌡 ${degrees.joinToString(", ").capitalised()}"

        metar.wind?.let { lines += "💨 ${windWords(it, withKmh = true).capitalised()}" }

        val sky = skyWords(metar)
        sky.visibility?.let { lines += "👁 ${it.text.capitalised()}" }
        sky.weather?.let { lines += "🌦 ${it.capitalised()}" }
        sky.clouds?.let { lines += "☁️ ${it.capitalised()}" }
        metar.runways.mapNotNull(::runwayWords).forEach { lines += "🛬 $it" }
        sky.windShear?.let { lines += "⚠️ ${it.capitalised()}" }

        pressureWords(metar)?.let { lines += "🧭 $it" }

        if (metar.isNosig) lines += "➡️ No significant change expected in the next 2 h"
        metar.trends.forEach { trend -> trendLine(trend, observed, zone)?.let { lines += it } }
        return lines
    }

    /** The library converts inches of mercury to whole hPa, so the original value is read from the group itself. */
    private fun pressureWords(metar: Metar): String? {
        val inches = metar.message.split(' ')
            .takeWhile { it != "RMK" && it != "TEMPO" && it != "BECMG" }
            .firstOrNull { metarGroups.get(it) is AltimeterMecuryCommand }
            ?.drop(1)?.toIntOrNull()
            ?.let { it / 100.0 }
        if (inches != null) {
            return "${(inches * HPA_PER_INCH).roundToInt()} hPa (${String.format(Locale.ROOT, "%.2f", inches)} inHg)"
        }
        val hectopascals: Int? = metar.altimeter
        return hectopascals?.let { "$it hPa" }
    }

    private fun runwayWords(runway: RunwayInfo): String? {
        val minimum: Int? = runway.minRange
        if (minimum == null) {
            return runway.depositType?.let { "Runway ${runway.name}: ${it.toString(Locale.ENGLISH)}" }
        }
        val unit = runway.unit?.toString()?.lowercase() ?: "m"
        val qualifier = when (runway.indicator) {
            RunwayInfoIndicator.LESS_THAN -> "less than "
            RunwayInfoIndicator.MORE_THAN -> "more than "
            null -> ""
        }
        val maximum: Int? = runway.maxRange
        val range = if (maximum == null) "$qualifier$minimum $unit" else "$minimum–$maximum $unit"
        val tendency = when (runway.trend) {
            RunwayInfoTrend.UPRISING -> ", rising"
            RunwayInfoTrend.DECREASING -> ", falling"
            RunwayInfoTrend.NO_SIGNIFICANT_CHANGE -> ", steady"
            null -> ""
        }
        return "Runway ${runway.name}: visual range $range$tendency"
    }

    private fun trendLine(trend: MetarTrend, observed: Instant, zone: ZoneId?): String? {
        val description = conditionWords(trend)
        if (description.isEmpty()) return null
        val label = StringBuilder(if (trend.type == WeatherChangeType.TEMPO) "Temporarily" else "Becoming")
        for (time in trend.times) {
            var moment = observed.atOffset(ZoneOffset.UTC).toLocalDate().atTime(time.time).toInstant(ZoneOffset.UTC)
            if (moment < observed) moment = moment.plus(Duration.ofDays(1))
            val word = when (time.type) {
                TimeIndicator.FM -> "from"
                TimeIndicator.TL -> "until"
                TimeIndicator.AT, null -> "at"
            }
            label.append(" $word ${TIME.format(moment.atZone(zone ?: ZoneOffset.UTC))}")
        }
        return "➡️ $label: $description"
    }

    private fun forecastLines(taf: TAF, zone: ZoneId?): List<String> {
        val now = clock.instant()
        val shown = zone ?: ZoneOffset.UTC
        val notes = mutableListOf(if (zone == null) "UTC" else "local time")
        if (Flag.AMD in taf.flags) notes += "amended"
        if (Flag.COR in taf.flags) notes += "corrected"
        val lines = mutableListOf("<b>Forecast</b> (${notes.joinToString(", ")})")
        if (Flag.CNL in taf.flags) return lines + "The forecast has been cancelled."
        if (Flag.NIL in taf.flags) return lines + "No forecast data in the latest report."

        val issued = taf.time?.let { resolveReportTime(taf.day, it.hour, it.minute, now) } ?: now
        val validity = taf.validity
        val start = checkNotNull(resolveReportTime(validity.startDay, validity.startHour, 0, issued)) { "bad validity" }

        fun at(day: Int, hour: Int, minute: Int = 0): Instant =
            checkNotNull(resolveReportTime(day, hour, minute, start)) { "impossible day $day" }

        val base = conditionWords(taf)
        if (base.isNotEmpty()) lines += "From ${moment(start.atZone(shown))}: $base"

        val periods = mutableListOf<Pair<Instant, String>>()
        fun add(trend: TafTrend, label: String) {
            val period = checkNotNull(trend.validity) { "period without a time" }
            val begin = at(period.startDay, period.startHour)
            val end = at(period.endDay, period.endHour)
            periods += begin to "${range(begin.atZone(shown), end.atZone(shown))}, $label: ${conditionWords(trend)}"
        }

        fun chance(trend: TafTrend): String? = (trend as? TafProbTrend)?.probability?.let { "$it% chance" }

        taf.getBECMGs().forEach { add(it, "becoming") }
        taf.getTempos().forEach { add(it, chance(it)?.let { c -> "$c, temporarily" } ?: "temporarily") }
        taf.getProbs().forEach { add(it, chance(it) ?: "possibly") }
        taf.getInters().forEach { add(it, "intermittently") }
        taf.getFMs().forEach {
            val begin = at(it.validity.startDay, it.validity.startHour, it.validity.startMinutes)
            periods += begin to "From ${moment(begin.atZone(shown))}: ${conditionWords(it)}"
        }
        periods.sortedBy { it.first }.forEach { lines += it.second }

        val temperatures = listOfNotNull(
            taf.maxTemperature?.let { "max ${it.temperature} °C ${moment(at(it.day, it.hour).atZone(shown))}" },
            taf.minTemperature?.let { "min ${it.temperature} °C ${moment(at(it.day, it.hour).atZone(shown))}" },
        )
        if (temperatures.isNotEmpty()) lines += "🌡 ${temperatures.joinToString(", ").capitalised()}"
        return lines
    }

    private fun moment(time: ZonedDateTime): String = "${DAY.format(time)} ${TIME.format(time)}"

    private fun range(from: ZonedDateTime, to: ZonedDateTime): String {
        val wholeHours = from.minute == 0 && to.minute == 0
        fun clockTime(time: ZonedDateTime) = if (wholeHours) "%02d".format(time.hour) else TIME.format(time)
        val end = if (from.toLocalDate() == to.toLocalDate()) clockTime(to) else "${DAY.format(to)} ${clockTime(to)}"
        return "${DAY.format(from)} ${clockTime(from)}–$end"
    }
}
