package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning
import io.github.mivek.command.metar.AltimeterMecuryCommand
import io.github.mivek.command.metar.MetarCommandSupplier
import io.github.mivek.enums.Flag
import io.github.mivek.enums.LengthUnit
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
private const val MMHG_PER_HPA = 0.750062
/** Telegram allows 4096 characters; the rest is left for the auto-update note. */
private const val MESSAGE_LIMIT = 4000
private val STALE_AFTER: Duration = Duration.ofHours(2)
private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)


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

private fun dayName(time: ZonedDateTime, lang: Lang): String = DateTimeFormatter.ofPattern("EEE", lang.locale).format(time)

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

    /** Tells until when a sent report is kept current. */
    fun updateNote(station: Station?, until: Instant, lang: Lang): String {
        val zone = station?.airport?.zone
        val time = moment(until.atZone(zone ?: ZoneOffset.UTC), lang)
        val suffix = if (zone == null) "UTC" else lang.pick("local", "местного времени")
        return "🔄 " + lang.pick("Updates automatically until $time $suffix", "Обновляется автоматически до $time $suffix")
    }

    fun observation(station: Station, report: WeatherReport, lang: Lang = Lang.EN): List<String> {
        val raw = report.metar ?: return listOf(
            lang.pick("No current observation (METAR) for this airport.", "Для этого аэропорта нет свежей сводки (METAR).")
        )
        return decode(raw, lang) { observationLines(metarParser.parse(raw), station.airport?.zone, report, lang) }
    }

    fun forecast(station: Station, report: WeatherReport, lang: Lang = Lang.EN): List<String> {
        val raw = report.taf ?: return listOf(
            lang.pick("No forecast (TAF) is issued for this airport.", "Прогноз (TAF) для этого аэропорта не выпускается.")
        )
        val text = if (raw.startsWith("TAF")) raw else "TAF $raw"
        return decode(raw, lang) { forecastLines(tafParser.parse(text), station.airport?.zone, lang) }
    }

    /** The library rejects or crashes on some valid-looking reports: show those as they are. */
    private fun decode(raw: String, lang: Lang, lines: () -> List<String>): List<String> =
        try {
            lines()
        } catch (e: Exception) {
            KSLog.warning("cannot decode report: $raw", e)
            val note = lang.pick(
                "Could not decode this report, here it is as published:",
                "Не удалось расшифровать сводку, вот она как есть:",
            )
            listOf(note, "<code>${escapeHtml(raw.take(3000))}</code>")
        }

    private fun observationLines(metar: Metar, zone: ZoneId?, report: WeatherReport, lang: Lang): List<String> {
        val now = clock.instant()
        val time = checkNotNull(metar.time) { "no observation time" }
        val observed = checkNotNull(resolveReportTime(metar.day, time.hour, time.minute, report.observedAt ?: now)) {
            "impossible observation day"
        }

        val utc = TIME.format(observed.atOffset(ZoneOffset.UTC))
        val header = mutableListOf(
            if (zone == null) "$utc UTC"
            else "${TIME.format(observed.atZone(zone))} ${lang.pick("local", "местное")} ($utc UTC)"
        )
        report.category?.let { header += it }
        if (Flag.AUTO in metar.flags) header += lang.pick("automatic", "автоматическая сводка")
        if (Flag.COR in metar.flags) header += lang.pick("corrected", "исправленная")
        val age = Duration.between(observed, now)
        if (age > STALE_AFTER) {
            header += lang.pick("⚠️ old report, ${age.toHours()} h ago", "⚠️ устаревшая сводка, ${age.toHours()} ч назад")
        }

        val lines = mutableListOf(header.joinToString(" · "), "")
        if (Flag.NIL in metar.flags) {
            return lines + lang.pick("The station sent no data in its latest report.", "В последней сводке станции нет данных.")
        }

        val temperature: Int? = metar.temperature
        val dewPoint: Int? = metar.dewPoint
        val degrees = listOfNotNull(
            temperature?.let { "$it °C" },
            dewPoint?.let { "${lang.pick("dew point", "точка росы")} $it °C" },
        )
        if (degrees.isNotEmpty()) lines += "🌡 ${degrees.joinToString(", ").capitalised()}"

        metar.wind?.let { lines += "💨 ${windWords(it, detailed = true, lang).capitalised()}" }

        val sky = skyWords(metar, lang)
        sky.visibility?.let { lines += "👁 ${it.text.capitalised()}" }
        sky.weather?.let { lines += "🌦 ${it.capitalised()}" }
        sky.clouds?.let { lines += "☁️ ${it.capitalised()}" }
        metar.runways.mapNotNull { runwayWords(it, lang) }.forEach { lines += "🛬 $it" }
        sky.windShear?.let { lines += "⚠️ ${it.capitalised()}" }

        pressureWords(metar, lang)?.let { lines += "🧭 $it" }

        if (metar.isNosig) {
            lines += "➡️ " + lang.pick(
                "No significant change expected in the next 2 h",
                "Без существенных изменений в ближайшие 2 ч",
            )
        }
        metar.trends.forEach { trend -> trendLine(trend, observed, zone, lang)?.let { lines += it } }
        return lines
    }

    /** The library converts inches of mercury to whole hPa, so the original value is read from the group itself. */
    private fun pressureWords(metar: Metar, lang: Lang): String? {
        val inches = metar.message.split(' ')
            .takeWhile { it != "RMK" && it != "TEMPO" && it != "BECMG" }
            .firstOrNull { metarGroups.get(it) is AltimeterMecuryCommand }
            ?.drop(1)?.toIntOrNull()
            ?.let { it / 100.0 }
        val reported: Int? = metar.altimeter
        val hectopascals = inches?.let { (it * HPA_PER_INCH).roundToInt() } ?: reported ?: return null
        val unit = lang.pick("hPa", "гПа")
        val extras = listOfNotNull(
            if (lang == Lang.RU) "${(hectopascals * MMHG_PER_HPA).roundToInt()} мм рт. ст." else null,
            inches?.let { "${String.format(Locale.ROOT, "%.2f", it)} inHg" },
        )
        return "$hectopascals $unit" + if (extras.isEmpty()) "" else " (${extras.joinToString(", ")})"
    }

    private fun runwayWords(runway: RunwayInfo, lang: Lang): String? {
        val name = "${lang.pick("Runway", "ВПП")} ${runway.name}"
        val minimum: Int? = runway.minRange
        if (minimum == null) {
            return runway.depositType?.let { "$name: ${it.toString(lang.locale)}" }
        }
        val unit = if (runway.unit == LengthUnit.FEET) lang.pick("ft", "фт") else lang.pick("m", "м")
        val qualifier = when (runway.indicator) {
            RunwayInfoIndicator.LESS_THAN -> lang.pick("less than ", "менее ")
            RunwayInfoIndicator.MORE_THAN -> lang.pick("more than ", "более ")
            null -> ""
        }
        val maximum: Int? = runway.maxRange
        val range = if (maximum == null) "$qualifier$minimum $unit" else "$minimum–$maximum $unit"
        val tendency = when (runway.trend) {
            RunwayInfoTrend.UPRISING -> lang.pick(", rising", ", растёт")
            RunwayInfoTrend.DECREASING -> lang.pick(", falling", ", падает")
            RunwayInfoTrend.NO_SIGNIFICANT_CHANGE -> lang.pick(", steady", ", без изменений")
            null -> ""
        }
        return "$name: ${lang.pick("visual range", "дальность видимости")} $range$tendency"
    }

    private fun trendLine(trend: MetarTrend, observed: Instant, zone: ZoneId?, lang: Lang): String? {
        val description = conditionWords(trend, lang)
        if (description.isEmpty()) return null
        val label = StringBuilder(
            if (trend.type == WeatherChangeType.TEMPO) lang.pick("Temporarily", "Временами")
            else lang.pick("Becoming", "Изменение")
        )
        for (time in trend.times) {
            var moment = observed.atOffset(ZoneOffset.UTC).toLocalDate().atTime(time.time).toInstant(ZoneOffset.UTC)
            if (moment < observed) moment = moment.plus(Duration.ofDays(1))
            val word = when (time.type) {
                TimeIndicator.FM -> lang.pick("from", "с")
                TimeIndicator.TL -> lang.pick("until", "до")
                TimeIndicator.AT, null -> lang.pick("at", "в")
            }
            label.append(" $word ${TIME.format(moment.atZone(zone ?: ZoneOffset.UTC))}")
        }
        return "➡️ $label: $description"
    }

    private fun forecastLines(taf: TAF, zone: ZoneId?, lang: Lang): List<String> {
        val now = clock.instant()
        val shown = zone ?: ZoneOffset.UTC
        val notes = mutableListOf(if (zone == null) "UTC" else lang.pick("local time", "местное время"))
        if (Flag.AMD in taf.flags) notes += lang.pick("amended", "изменён")
        if (Flag.COR in taf.flags) notes += lang.pick("corrected", "исправлен")
        val lines = mutableListOf("<b>${lang.pick("Forecast", "Прогноз")}</b> (${notes.joinToString(", ")})")
        if (Flag.CNL in taf.flags) return lines + lang.pick("The forecast has been cancelled.", "Прогноз отменён.")
        if (Flag.NIL in taf.flags) {
            return lines + lang.pick("No forecast data in the latest report.", "В последнем прогнозе нет данных.")
        }

        val issued = taf.time?.let { resolveReportTime(taf.day, it.hour, it.minute, now) } ?: now
        val validity = taf.validity
        val start = checkNotNull(resolveReportTime(validity.startDay, validity.startHour, 0, issued)) { "bad validity" }

        fun at(day: Int, hour: Int, minute: Int = 0): Instant =
            checkNotNull(resolveReportTime(day, hour, minute, start)) { "impossible day $day" }

        fun since(time: Instant, description: String): String =
            "${lang.pick("From", "С")} ${moment(time.atZone(shown), lang)}: $description"

        val base = conditionWords(taf, lang)
        if (base.isNotEmpty()) lines += since(start, base)

        val periods = mutableListOf<Pair<Instant, String>>()
        fun add(trend: TafTrend, label: String) {
            val period = checkNotNull(trend.validity) { "period without a time" }
            val begin = at(period.startDay, period.startHour)
            val end = at(period.endDay, period.endHour)
            val span = range(begin.atZone(shown), end.atZone(shown), lang).capitalised()
            periods += begin to "$span, $label: ${conditionWords(trend, lang)}"
        }

        fun chance(trend: TafTrend): String? =
            (trend as? TafProbTrend)?.probability?.let { lang.pick("$it% chance", "вероятность $it%") }

        val temporarily = lang.pick("temporarily", "временами")
        taf.getBECMGs().forEach { add(it, lang.pick("becoming", "постепенно")) }
        taf.getTempos().forEach { add(it, chance(it)?.let { c -> "$c, $temporarily" } ?: temporarily) }
        taf.getProbs().forEach { add(it, chance(it) ?: lang.pick("possibly", "возможно")) }
        taf.getInters().forEach { add(it, lang.pick("intermittently", "периодически")) }
        taf.getFMs().forEach {
            val begin = at(it.validity.startDay, it.validity.startHour, it.validity.startMinutes)
            periods += begin to since(begin, conditionWords(it, lang))
        }
        periods.sortedBy { it.first }.forEach { lines += it.second }

        fun extreme(name: String, temperature: Int, day: Int, hour: Int): String =
            "$name $temperature °C ${moment(at(day, hour).atZone(shown), lang)}"

        val temperatures = listOfNotNull(
            taf.maxTemperature?.let { extreme(lang.pick("max", "макс."), it.temperature, it.day, it.hour) },
            taf.minTemperature?.let { extreme(lang.pick("min", "мин."), it.temperature, it.day, it.hour) },
        )
        if (temperatures.isNotEmpty()) lines += "🌡 ${temperatures.joinToString(", ").capitalised()}"
        return lines
    }

    private fun moment(time: ZonedDateTime, lang: Lang): String = "${dayName(time, lang)} ${TIME.format(time)}"

    private fun range(from: ZonedDateTime, to: ZonedDateTime, lang: Lang): String {
        val wholeHours = from.minute == 0 && to.minute == 0
        fun clockTime(time: ZonedDateTime) = if (wholeHours) "%02d".format(time.hour) else TIME.format(time)
        val sameDay = from.toLocalDate() == to.toLocalDate()
        val end = if (sameDay) clockTime(to) else "${dayName(to, lang)} ${clockTime(to)}"
        return "${dayName(from, lang)} ${clockTime(from)}–$end"
    }
}
