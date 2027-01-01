package me.centralhardware.airportweatherbot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

data class WeatherReport(
    val metar: String? = null,
    val taf: String? = null,
    /** VFR, MVFR, IFR or LIFR. */
    val category: String? = null,
    val observedAt: Instant? = null,
    /** Station name as the weather service spells it. */
    val stationName: String? = null,
)

data class HttpReply(val status: Int, val body: String)

class WeatherUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Client for the aviationweather.gov data API. */
class WeatherClient(
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofSeconds(90),
    private val fetch: suspend (String) -> HttpReply = ::httpGet,
) {
    private val cache = ConcurrentHashMap<String, Pair<Instant, WeatherReport?>>()

    /** Null when the service has neither a METAR nor a TAF for [icao]. */
    suspend fun report(icao: String): WeatherReport? {
        val now = clock.instant()
        cache[icao]?.let { (at, report) -> if (Duration.between(at, now) < ttl) return report }
        val report = load(icao)
        cache.values.removeIf { (at, _) -> Duration.between(at, now) >= ttl }
        cache[icao] = now to report
        return report
    }

    private suspend fun load(icao: String): WeatherReport? {
        val metar = request("$BASE/metar?ids=$icao&format=json&taf=true").firstOrNull()
        if (metar != null) {
            return WeatherReport(
                metar = metar.text("rawOb"),
                taf = metar.text("rawTaf"),
                category = metar.text("fltCat"),
                observedAt = metar.long("obsTime")?.let(Instant::ofEpochSecond),
                stationName = metar.text("name"),
            ).takeIf { it.metar != null || it.taf != null }
        }
        // Some stations publish a forecast without an observation.
        val taf = request("$BASE/taf?ids=$icao&format=json").firstOrNull() ?: return null
        val raw = taf.text("rawTAF") ?: return null
        return WeatherReport(taf = raw, stationName = taf.text("name"))
    }

    private suspend fun request(url: String): List<JsonObject> {
        val reply = try {
            fetch(url)
        } catch (e: java.io.IOException) {
            throw WeatherUnavailableException("request failed: $url", e)
        }
        if (reply.status == 204) return emptyList()
        if (reply.status != 200) throw WeatherUnavailableException("HTTP ${reply.status} from $url")
        if (reply.body.isBlank()) return emptyList()
        return try {
            Json.parseToJsonElement(reply.body).jsonArray.map { it.jsonObject }
        } catch (e: IllegalArgumentException) {
            throw WeatherUnavailableException("unexpected response from $url", e)
        }
    }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? = get(key)?.jsonPrimitive?.longOrNull

    private companion object {
        const val BASE = "https://aviationweather.gov/api/data"
    }
}

private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

private suspend fun httpGet(url: String): HttpReply = withContext(Dispatchers.IO) {
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(10))
        .header("User-Agent", "airport-weather-bot/1.0")
        .build()
    val response = http.send(request, HttpResponse.BodyHandlers.ofString())
    HttpReply(response.statusCode(), response.body())
}
