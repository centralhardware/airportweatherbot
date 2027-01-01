package me.centralhardware.airportweatherbot

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

private val airports = Airports.load()
private val clock = Clock.fixed(Instant.parse("2027-01-01T15:40:00Z"), ZoneOffset.UTC)

private data class Reply(val status: HttpStatusCode, val body: String)

private val NO_DATA = Reply(HttpStatusCode.NoContent, "")

private fun ok(body: String) = Reply(HttpStatusCode.OK, body)

private fun client(requests: MutableList<String> = mutableListOf(), reply: (String) -> Reply) =
    WeatherClient(
        clock,
        engine = MockEngine { request ->
            val url = request.url.toString()
            requests += url
            val answer = reply(url)
            respond(answer.body, answer.status, headersOf(HttpHeaders.ContentType, "application/json"))
        },
    )

class AirportsTest {

    @Test
    fun iataAndIcaoInAnyCase() {
        assertEquals("VTBS", airports.find("bkk")?.icao)
        assertEquals("BKK", airports.find("VtBs")?.airport?.iata)
        assertEquals(ZoneId.of("Asia/Bangkok"), airports.find("BKK")?.airport?.zone)
    }

    @Test
    fun unknownIcaoIsStillTried() {
        val station = airports.find("zzzz")

        assertEquals("ZZZZ", station?.icao)
        assertNull(station?.airport)
    }

    @Test
    fun notACode() {
        assertNull(airports.find("hello"))
        assertNull(airports.find("12"))
        assertNull(airports.find("a&b"))
    }
}

class LangTest {

    @Test
    fun followsTheTelegramLanguage() {
        assertEquals(Lang.RU, Lang.of("ru"))
        assertEquals(Lang.RU, Lang.of("ru-RU"))
        assertEquals(Lang.EN, Lang.of("de"))
        assertEquals(Lang.EN, Lang.of(null))
    }
}

class ReportTimeTest {

    private fun resolve(day: Int, hour: Int, reference: String) =
        resolveReportTime(day, hour, 0, Instant.parse(reference)).toString()

    @Test
    fun monthAndYearBoundaries() {
        assertEquals("2026-12-31T23:00:00Z", resolve(31, 23, "2027-01-01T00:20:00Z"))
        assertEquals("2027-01-01T00:00:00Z", resolve(1, 0, "2026-12-31T23:00:00Z"))
        assertEquals("2027-01-01T00:00:00Z", resolve(31, 24, "2026-12-31T20:00:00Z"))
        assertEquals("2027-02-28T12:00:00Z", resolve(28, 12, "2027-03-01T00:00:00Z"))
    }
}

class WeatherClientTest {

    @Test
    fun readsObservationAndForecast() = runBlocking {
        val report = client {
            ok("""[{"rawOb":"METAR VTBS","rawTaf":"TAF VTBS","fltCat":"VFR","obsTime":1798817400,"name":"Bangkok","wdir":"VRB"}]""")
        }.report("VTBS")

        assertEquals(
            WeatherReport("METAR VTBS", "TAF VTBS", "VFR", Instant.parse("2027-01-01T15:30:00Z"), "Bangkok"),
            report,
        )
    }

    @Test
    fun missingForecast() = runBlocking {
        val report = client { ok("""[{"rawOb":"METAR VTBS","rawTaf":null}]""") }.report("VTBS")

        assertNull(report?.taf)
    }

    @Test
    fun noDataInAnyShape() = runBlocking {
        for (empty in listOf(NO_DATA, ok(""), ok("[]"))) {
            assertNull(client { empty }.report("ZZZZ"))
        }
    }

    @Test
    fun forecastWithoutObservation() = runBlocking {
        val report = client { url -> if ("/taf?" in url) ok("""[{"rawTAF":"TAF XXXX"}]""") else NO_DATA }.report("XXXX")

        assertEquals("TAF XXXX", report?.taf)
        assertNull(report?.metar)
    }

    @Test
    fun serviceFailures(): Unit = runBlocking {
        assertFailsWith<WeatherUnavailableException> { client { Reply(HttpStatusCode.InternalServerError, "") }.report("VTBS") }
        assertFailsWith<WeatherUnavailableException> { client { ok("<html>") }.report("VTBS") }
        assertFailsWith<WeatherUnavailableException> { client { throw java.io.IOException("timeout") }.report("VTBS") }
    }

    @Test
    fun repeatedRequestsAreCached() = runBlocking {
        val requests = mutableListOf<String>()
        val client = client(requests) { ok("""[{"rawOb":"METAR VTBS"}]""") }

        client.report("VTBS")
        client.report("VTBS")

        assertEquals(1, requests.size)
    }
}

class SlowServiceTest {

    @Test
    fun oneRequestIsSharedAndOutlivesImpatientCallers() = runBlocking {
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val client = WeatherClient(
            clock,
            engine = MockEngine {
                requests++
                release.await()
                respond("""[{"rawOb":"METAR VTBS"}]""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )

        assertNull(withTimeoutOrNull(300) { client.report("VTBS") })
        val second = async { client.report("VTBS") }
        release.complete(Unit)

        withTimeout(10_000) {
            assertEquals("METAR VTBS", second.await()?.metar)
            assertEquals("METAR VTBS", client.report("VTBS")?.metar)
        }
        assertEquals(1, requests)
    }

    @Test
    fun aFailureIsNotRemembered() = runBlocking {
        var status = HttpStatusCode.ServiceUnavailable
        val client = client { Reply(status, """[{"rawOb":"METAR VTBS"}]""") }

        assertFailsWith<WeatherUnavailableException> { client.report("VTBS") }
        status = HttpStatusCode.OK

        assertEquals("METAR VTBS", client.report("VTBS")?.metar)
    }
}

class BotServiceTest {

    private fun service(reply: Reply) = BotService(airports, client { reply }, Formatter(clock))

    private val report = ok("""[{"rawOb":"METAR VTBS 011530Z 00000KT CAVOK 25/20 Q1010"}]""")

    @Test
    fun callbackDataRoundTrip() {
        val callback = Callback(raw = true, ReportKind.FULL, "VTBS", Lang.RU)

        assertEquals("raw:f:VTBS:ru", callback.encode())
        assertEquals(callback, Callback.decode(callback.encode()))
        assertNull(Callback.decode("3f1c2a9e-old-button"))
    }

    @Test
    fun rawView() = runBlocking {
        val answer = service(report).answer("bkk", ReportKind.METAR, Lang.EN, raw = true)

        assertEquals(
            "<b>Bangkok Suvarnabhumi</b> · VTBS / BKK\n<pre>METAR VTBS 011530Z 00000KT CAVOK 25/20 Q1010</pre>",
            answer.text,
        )
    }

    @Test
    fun problemsAreExplained(): Unit = runBlocking {
        assertContains(service(report).answer("123", ReportKind.FULL, Lang.EN).text, "Unknown airport code")
        assertContains(service(NO_DATA).answer("ZZZZ", ReportKind.FULL, Lang.EN).text, "Unknown airport code ZZZZ")
        assertContains(service(NO_DATA).answer("BKK", ReportKind.FULL, Lang.EN).text, "No weather report is available")
        assertContains(service(report).answer("BKK", ReportKind.TAF, Lang.EN).text, "No forecast (TAF)")
        assertContains(service(Reply(HttpStatusCode.ServiceUnavailable, "")).answer("BKK", ReportKind.FULL, Lang.EN).text, "unavailable")
        assertIs<Answer.Report>(service(report).answer("BKK", ReportKind.FULL, Lang.EN))
    }
}
