package me.centralhardware.airportweatherbot

import java.time.ZoneId

data class Airport(
    val icao: String,
    val iata: String?,
    val name: String,
    val city: String,
    val country: String,
    val zone: ZoneId?,
) {
    /** "Suvarnabhumi Airport" in Bangkok reads as "Bangkok Suvarnabhumi". */
    val displayName: String
        get() {
            val short = name.removeSuffix(" Airport").removeSuffix(" International").ifBlank { name }
            return if (city.isBlank() || short.contains(city, ignoreCase = true)) short else "$city $short"
        }
}

/** An airport as requested by a user. [airport] is null for ICAO codes missing from the dataset. */
data class Station(val icao: String, val airport: Airport?)

/** Offline airport list from mwgg/Airports (MIT), see META-INF/airports-LICENSE. */
class Airports(airports: List<Airport>) {
    private val byIcao = airports.associateBy { it.icao }
    private val byIata = airports.filter { it.iata != null }.associateBy { it.iata!! }

    /** Null when [code] is neither a known IATA code nor shaped like an ICAO code. */
    fun find(code: String): Station? {
        val upper = code.trim().uppercase()
        return when {
            IATA.matches(upper) -> byIata[upper]?.let { Station(it.icao, it) }
            ICAO.matches(upper) -> Station(upper, byIcao[upper])
            else -> null
        }
    }

    companion object {
        private val IATA = Regex("[A-Z]{3}")
        private val ICAO = Regex("[A-Z][A-Z0-9]{3}")

        fun looksLikeCode(text: String): Boolean =
            text.trim().uppercase().let { IATA.matches(it) || ICAO.matches(it) }

        fun load(): Airports {
            val stream = checkNotNull(Airports::class.java.getResourceAsStream("/airports.tsv")) { "airports.tsv is missing" }
            return stream.bufferedReader().useLines { lines ->
                Airports(
                    lines.map { line ->
                        val (icao, iata, name, city, country) = line.split('\t')
                        val zone = line.substringAfterLast('\t')
                        Airport(icao, iata.ifBlank { null }, name, city, country, runCatching { ZoneId.of(zone) }.getOrNull())
                    }.toList()
                )
            }
        }
    }
}
