package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning
import java.time.Instant

enum class ReportKind(val code: String) {
    METAR("m"),
    TAF("t"),
    FULL("f");

    fun title(lang: Lang): String = when (this) {
        METAR -> "METAR"
        TAF -> lang.pick("Forecast (TAF)", "Прогноз (TAF)")
        FULL -> lang.pick("METAR and forecast", "METAR и прогноз")
    }

    val wantsMetar get() = this != TAF
    val wantsTaf get() = this != METAR

    companion object {
        fun byCode(code: String) = entries.firstOrNull { it.code == code }
    }
}

/** What a button press asks for; carries everything needed, so nothing is stored. */
data class Callback(val raw: Boolean, val kind: ReportKind, val icao: String, val lang: Lang) {
    fun encode(): String = "${if (raw) "raw" else "dec"}:${kind.code}:$icao:${lang.code}"

    companion object {
        private val FORMAT = Regex("(raw|dec):([mtf]):([A-Z][A-Z0-9]{3}):(en|ru)")

        fun decode(data: String): Callback? {
            val match = FORMAT.matchEntire(data) ?: return null
            val (view, kind, icao, lang) = match.destructured
            return Callback(view == "raw", ReportKind.byCode(kind)!!, icao, Lang.of(lang))
        }
    }
}

sealed interface Answer {
    val text: String

    /** A report, which gets buttons. */
    data class Report(
        override val text: String,
        val icao: String,
        val kind: ReportKind,
        val raw: Boolean,
        val lang: Lang,
    ) : Answer

    data class Problem(override val text: String) : Answer
}

class BotService(
    private val airports: Airports,
    private val client: WeatherClient,
    private val formatter: Formatter,
) {

    suspend fun answer(code: String, kind: ReportKind, lang: Lang, raw: Boolean = false): Answer {
        val station = airports.find(code) ?: run {
            val shown = escapeHtml(code.trim().uppercase().take(10))
            return Answer.Problem(lang.pick("Unknown airport code $shown.", "Неизвестный код аэропорта $shown."))
        }
        val report = try {
            client.report(station.icao)
        } catch (e: WeatherUnavailableException) {
            KSLog.warning("weather service failed for ${station.icao}", e)
            return Answer.Problem(
                lang.pick(
                    "The weather service is unavailable, please try again in a minute.",
                    "Сервис погоды недоступен, попробуйте через минуту.",
                )
            )
        }
        val label = station.airport?.let { "${escapeHtml(it.displayName)} (${it.icao})" } ?: station.icao
        if (report == null) {
            return Answer.Problem(
                if (station.airport == null) {
                    lang.pick(
                        "Unknown airport code ${station.icao}, or it publishes no weather reports.",
                        "Неизвестный код аэропорта ${station.icao}, или он не публикует сводки погоды.",
                    )
                } else {
                    lang.pick("No weather report is available for $label.", "Нет сводок погоды для $label.")
                }
            )
        }
        if (kind == ReportKind.METAR && report.metar == null) {
            return Answer.Problem(
                lang.pick(
                    "No current observation (METAR) is available for $label. Try /taf ${station.icao}.",
                    "Нет свежей сводки (METAR) для $label. Попробуйте /taf ${station.icao}.",
                )
            )
        }
        if (kind == ReportKind.TAF && report.taf == null) {
            return Answer.Problem(
                lang.pick(
                    "No forecast (TAF) is available for $label. Try /metar ${station.icao}.",
                    "Нет прогноза (TAF) для $label. Попробуйте /metar ${station.icao}.",
                )
            )
        }
        val text = if (raw) rawView(station, report, kind) else decodedView(station, report, kind, lang)
        return Answer.Report(text, station.icao, kind, raw, lang)
    }

    fun updateNote(report: Answer.Report, until: Instant): String =
        formatter.updateNote(airports.find(report.icao), until, report.lang)

    private fun decodedView(station: Station, report: WeatherReport, kind: ReportKind, lang: Lang): String {
        val lines = mutableListOf(formatter.title(station, report, withCategory = kind.wantsMetar))
        if (kind.wantsMetar) lines += formatter.observation(station, report, lang)
        if (kind.wantsTaf) {
            lines += ""
            lines += formatter.forecast(station, report, lang)
        }
        return joinWithinLimit(lines)
    }

    private fun rawView(station: Station, report: WeatherReport, kind: ReportKind): String {
        val blocks = listOfNotNull(
            report.metar.takeIf { kind.wantsMetar },
            report.taf.takeIf { kind.wantsTaf },
        ).map { "<pre>${escapeHtml(it.take(1500))}</pre>" }
        return (listOf(formatter.title(station, report, withCategory = false)) + blocks).joinToString("\n")
    }
}
