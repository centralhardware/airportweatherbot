package me.centralhardware.airportweatherbot

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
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

class WeatherUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** An element of the /metar response. */
@Serializable
private data class MetarDto(
    val rawOb: String? = null,
    val rawTaf: String? = null,
    val fltCat: String? = null,
    /** Seconds since the epoch. */
    val obsTime: Long? = null,
    val name: String? = null,
)

/** An element of the /taf response. */
@Serializable
private data class TafDto(
    val rawTAF: String? = null,
    val name: String? = null,
)

private const val BASE = "https://aviationweather.gov/api/data"

/** Client for the aviationweather.gov data API. */
class WeatherClient(
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofSeconds(90),
    engine: HttpClientEngine = OkHttp.create(),
) {
    private val http = HttpClient(engine) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            // Reports that the service has not cached itself can take well over 10 seconds.
            requestTimeoutMillis = 30_000
        }
        install(UserAgent) { agent = "airport-weather-bot/1.0" }
    }
    private val cache = ConcurrentHashMap<String, Pair<Instant, WeatherReport?>>()
    private val loading = ConcurrentHashMap<String, Deferred<WeatherReport?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Null when the service has neither a METAR nor a TAF for [icao]. Simultaneous callers share one request, and it
     * goes on when a caller stops waiting, so that the next one finds the report in the cache.
     */
    suspend fun report(icao: String): WeatherReport? {
        val now = clock.instant()
        cache[icao]?.let { (at, report) -> if (Duration.between(at, now) < ttl) return report }
        return loading.computeIfAbsent(icao) {
            scope.async {
                try {
                    load(icao).also { remember(icao, it) }
                } finally {
                    loading.remove(icao)
                }
            }
        }.await()
    }

    private fun remember(icao: String, report: WeatherReport?) {
        val now = clock.instant()
        cache.values.removeIf { (at, _) -> Duration.between(at, now) >= ttl }
        cache[icao] = now to report
    }

    private suspend fun load(icao: String): WeatherReport? {
        val metar = request<MetarDto>("metar", icao, withTaf = true).firstOrNull()
        if (metar != null) {
            return WeatherReport(
                metar = metar.rawOb.orNullIfBlank(),
                taf = metar.rawTaf.orNullIfBlank(),
                category = metar.fltCat.orNullIfBlank(),
                observedAt = metar.obsTime?.let(Instant::ofEpochSecond),
                stationName = metar.name.orNullIfBlank(),
            ).takeIf { it.metar != null || it.taf != null }
        }
        // Some stations publish a forecast without an observation.
        val taf = request<TafDto>("taf", icao).firstOrNull() ?: return null
        val raw = taf.rawTAF.orNullIfBlank() ?: return null
        return WeatherReport(taf = raw, stationName = taf.name.orNullIfBlank())
    }

    private suspend inline fun <reified T> request(path: String, icao: String, withTaf: Boolean = false): List<T> =
        try {
            val response: HttpResponse = http.get("$BASE/$path") {
                parameter("ids", icao)
                parameter("format", "json")
                if (withTaf) parameter("taf", true)
            }
            // "No data" is a 204 or an empty body.
            when {
                response.status == HttpStatusCode.NoContent -> emptyList()
                response.status != HttpStatusCode.OK -> throw WeatherUnavailableException("HTTP ${response.status} for $icao")
                response.bodyAsText().isBlank() -> emptyList()
                else -> response.body<List<T>>()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: WeatherUnavailableException) {
            throw e
        } catch (e: Exception) {
            throw WeatherUnavailableException("$path request for $icao failed", e)
        }

    private fun String?.orNullIfBlank(): String? = this?.takeIf { it.isNotBlank() }
}
