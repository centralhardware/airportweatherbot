package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning

enum class ReportKind(val code: String, val title: String) {
    METAR("m", "METAR"),
    TAF("t", "Forecast (TAF)"),
    FULL("f", "METAR and forecast");

    val wantsMetar get() = this != TAF
    val wantsTaf get() = this != METAR

    companion object {
        fun byCode(code: String) = entries.firstOrNull { it.code == code }
    }
}

/** What a button press asks for; carries everything needed, so nothing is stored. */
data class Callback(val raw: Boolean, val kind: ReportKind, val icao: String) {
    fun encode(): String = "${if (raw) "raw" else "dec"}:${kind.code}:$icao"

    companion object {
        private val FORMAT = Regex("(raw|dec):([mtf]):([A-Z][A-Z0-9]{3})")

        fun decode(data: String): Callback? {
            val match = FORMAT.matchEntire(data) ?: return null
            val (view, kind, icao) = match.destructured
            return Callback(view == "raw", ReportKind.byCode(kind)!!, icao)
        }
    }
}

sealed interface Answer {
    val text: String

    /** A report, which gets buttons. */
    data class Report(override val text: String, val icao: String, val kind: ReportKind, val raw: Boolean) : Answer

    data class Problem(override val text: String) : Answer
}

class BotService(
    private val airports: Airports,
    private val client: WeatherClient,
    private val formatter: Formatter,
) {

    suspend fun answer(code: String, kind: ReportKind, raw: Boolean = false): Answer {
        val station = airports.find(code)
            ?: return Answer.Problem("Unknown airport code ${escapeHtml(code.trim().uppercase().take(10))}.")
        val report = try {
            client.report(station.icao)
        } catch (e: WeatherUnavailableException) {
            KSLog.warning("weather service failed for ${station.icao}", e)
            return Answer.Problem("The weather service is unavailable, please try again in a minute.")
        }
        val label = station.airport?.let { "${escapeHtml(it.displayName)} (${it.icao})" } ?: station.icao
        if (report == null) {
            return Answer.Problem(
                if (station.airport == null) "Unknown airport code ${station.icao}, or it publishes no weather reports."
                else "No weather report is available for $label."
            )
        }
        if (kind == ReportKind.METAR && report.metar == null) {
            return Answer.Problem("No current observation (METAR) is available for $label. Try /taf ${station.icao}.")
        }
        if (kind == ReportKind.TAF && report.taf == null) {
            return Answer.Problem("No forecast (TAF) is available for $label. Try /metar ${station.icao}.")
        }
        val text = if (raw) rawView(station, report, kind) else decodedView(station, report, kind)
        return Answer.Report(text, station.icao, kind, raw)
    }

    private fun decodedView(station: Station, report: WeatherReport, kind: ReportKind): String {
        val lines = mutableListOf(formatter.title(station, report, withCategory = kind.wantsMetar))
        if (kind.wantsMetar) lines += formatter.observation(station, report)
        if (kind.wantsTaf) {
            lines += ""
            lines += formatter.forecast(station, report)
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
