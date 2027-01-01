package me.centralhardware.airportweatherbot

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

private class MovingClock(var now: Instant) : Clock() {
    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

class AutoUpdaterTest {
    private val clock = MovingClock(Instant.parse("2027-01-01T15:40:00Z"))
    private var status = HttpStatusCode.OK
    private var temperature = 25
    private var result = EditResult.DONE
    private val edits = mutableListOf<Pair<Int, String>>()

    private val service = BotService(
        Airports.load(),
        WeatherClient(
            clock,
            engine = MockEngine {
                respond(
                    """[{"rawOb":"METAR VTBS 011530Z 00000KT CAVOK $temperature/20 Q1010"}]""",
                    status,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        ),
        Formatter(clock),
    )
    private val updater = AutoUpdater<Long, Int>(service, clock) { _, message, report ->
        edits += message to report.text
        result
    }

    private suspend fun send(message: Int, raw: Boolean = false): LiveReport {
        val answer = service.answer("BKK", ReportKind.METAR, Lang.EN, raw) as Answer.Report
        return updater.prepare(answer).also { updater.track(1L, message, it) }
    }

    private suspend fun tick(minutes: Long = 5) {
        clock.now += Duration.ofMinutes(minutes)
        updater.updateAll()
    }

    @Test
    fun editsOnlyWhenTheReportChanges() = runBlocking {
        assertContains(send(10).text, "🔄 Updates automatically until Sat 22:40 local")

        tick()
        assertEquals(0, edits.size)

        temperature = 27
        tick()
        tick()
        assertEquals(listOf(10), edits.map { it.first })
        assertContains(edits.single().second, "27 °C")
        assertContains(edits.single().second, "until Sat 22:40 local")
    }

    @Test
    fun onlyTheLatestMessageIsUpdated() = runBlocking {
        send(10)
        send(11)
        temperature = 27
        tick()

        assertEquals(listOf(11), edits.map { it.first })
    }

    @Test
    fun keepsTheRawView() = runBlocking {
        send(10, raw = true)
        temperature = 27
        tick()

        assertContains(edits.single().second, "<pre>METAR VTBS 011530Z 00000KT CAVOK 27/20 Q1010</pre>")
    }

    @Test
    fun stopsAfterADay() = runBlocking {
        send(10)
        temperature = 27
        tick(minutes = 24 * 60)

        assertEquals(0, edits.size)
    }

    @Test
    fun forgetsMessagesThatAreGoneAndRetriesOthers() = runBlocking {
        send(10)
        temperature = 27
        result = EditResult.RETRY
        tick()
        result = EditResult.GONE
        tick()
        tick()

        assertEquals(2, edits.size)
    }

    @Test
    fun keepsTheReportWhileTheServiceIsDown() = runBlocking {
        send(10)
        status = HttpStatusCode.ServiceUnavailable
        tick()
        assertEquals(0, edits.size)

        status = HttpStatusCode.OK
        temperature = 27
        tick()
        assertEquals(1, edits.size)
    }
}
