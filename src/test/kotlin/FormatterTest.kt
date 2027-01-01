package me.centralhardware.airportweatherbot

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val airports = Airports.load()

private fun station(code: String) = checkNotNull(airports.find(code))

private fun formatter(now: String) = Formatter(Clock.fixed(Instant.parse(now), ZoneOffset.UTC))

private fun observation(code: String, raw: String, now: String = "2027-01-01T15:40:00Z"): List<String> =
    formatter(now).observation(station(code), WeatherReport(metar = raw))

private fun forecast(code: String, raw: String, now: String = "2027-01-01T15:40:00Z"): List<String> =
    formatter(now).forecast(station(code), WeatherReport(taf = raw))

/** The decoded view as the bot sends it. */
private fun full(code: String, report: WeatherReport, now: String, lang: Lang = Lang.EN): String {
    val formatter = formatter(now)
    val station = station(code)
    return joinWithinLimit(
        listOf(formatter.title(station, report, withCategory = true)) +
            formatter.observation(station, report, lang) +
            "" +
            formatter.forecast(station, report, lang)
    )
}

class FormatterTest {

    @Test
    fun bangkok() {
        val report = WeatherReport(
            metar = "METAR VTBS 011530Z VRB02KT CAVOK 28/22 Q1014 NOSIG",
            taf = "TAF VTBS 011100Z 0112/0218 24005KT 9999 FEW040 BECMG 0118/0120 35005KT " +
                "BECMG 0122/0124 00000KT 4000 BR BECMG 0202/0204 03005KT 9999 NSW BECMG 0212/0214 24005KT",
            category = "VFR",
            observedAt = Instant.parse("2027-01-01T15:30:00Z"),
        )

        val expected = """
            🟢 <b>Bangkok Suvarnabhumi</b> · VTBS / BKK
            22:30 local (15:30 UTC) · VFR

            🌡 28 °C, dew point 22 °C
            💨 Variable, 2 kt (4 km/h)
            👁 10 km or more, no significant cloud (CAVOK)
            🧭 1014 hPa
            ➡️ No significant change expected in the next 2 h

            <b>Forecast</b> (local time)
            From Fri 19:00: 240° 5 kt, 10 km or more, few clouds at 4000 ft
            Sat 01–03, becoming: 350° 5 kt
            Sat 05–07, becoming: calm, visibility 4 km, mist
            Sat 09–11, becoming: 030° 5 kt, 10 km or more
            Sat 19–21, becoming: 240° 5 kt
        """.trimIndent()

        assertEquals(expected, full("BKK", report, "2027-01-01T15:40:00Z"))
    }

    @Test
    fun bangkokInRussian() {
        val report = WeatherReport(
            metar = "METAR VTBS 011530Z VRB02KT CAVOK 28/22 Q1014 NOSIG",
            taf = "TAF VTBS 011100Z 0112/0218 24005KT 9999 FEW040 BECMG 0118/0120 35005KT " +
                "BECMG 0122/0124 00000KT 4000 BR BECMG 0202/0204 03005KT 9999 NSW BECMG 0212/0214 24005KT",
            category = "VFR",
            observedAt = Instant.parse("2027-01-01T15:30:00Z"),
        )

        val expected = """
            🟢 <b>Bangkok Suvarnabhumi</b> · VTBS / BKK
            22:30 местное (15:30 UTC) · VFR

            🌡 28 °C, точка росы 22 °C
            💨 Переменный, 2 уз (1 м/с)
            👁 10 км и более, нет значимой облачности (CAVOK)
            🧭 1014 гПа (761 мм рт. ст.)
            ➡️ Без существенных изменений в ближайшие 2 ч

            <b>Прогноз</b> (местное время)
            С пт 19:00: 240° 5 уз, 10 км и более, незначительная облачность на 4000 фт
            Сб 01–03, постепенно: 350° 5 уз
            Сб 05–07, постепенно: штиль, видимость 4 км, дымка
            Сб 09–11, постепенно: 030° 5 уз, 10 км и более
            Сб 19–21, постепенно: 240° 5 уз
        """.trimIndent()

        assertEquals(expected, full("BKK", report, "2027-01-01T15:40:00Z", Lang.RU))
    }

    @Test
    fun russianWeatherAgreesInGender() {
        val raw = "METAR LFPG 011530Z 9999 -RA +DZ +SHSN -FZDZ +TSRA BLSN VCFG"
        val station = station("LFPG")
        val lines = formatter("2027-01-01T15:40:00Z").observation(station, WeatherReport(metar = raw), Lang.RU)

        assertContains(
            lines,
            "🌦 Слабый дождь, сильная морось, сильный ливневой снег, слабая переохлаждённая морось, " +
                "гроза, сильный дождь, низовая метель, туман в окрестностях",
        )
    }

    @Test
    fun newYork() {
        val report = WeatherReport(
            metar = "METAR KJFK 011451Z 01005KT 10SM FEW110 FEW150 FEW250 04/M04 A3028 RMK AO2 SLP254 T00391039 50004 $",
            taf = "TAF KJFK 011140Z 0112/0218 31010KT P6SM FEW250 FM011800 31015G25KT P6SM SCT050 " +
                "TEMPO 0122/0202 2SM -SHSN BKN015 FM020600 VRB03KT P6SM SKC",
            category = "VFR",
            observedAt = Instant.parse("2027-01-01T14:51:00Z"),
        )

        val expected = """
            🟢 <b>New York John F Kennedy</b> · KJFK / JFK
            09:51 local (14:51 UTC) · VFR

            🌡 4 °C, dew point -4 °C
            💨 010° 5 kt (9 km/h)
            👁 16 km (10 SM)
            ☁️ Few clouds at 11000 ft, few clouds at 15000 ft, few clouds at 25000 ft
            🧭 1025 hPa (30.28 inHg)

            <b>Forecast</b> (local time)
            From Fri 07:00: 310° 10 kt, visibility over 9.7 km (over 6 SM), few clouds at 25000 ft
            From Fri 13:00: 310° 15 kt, gusting 25 kt, visibility over 9.7 km (over 6 SM), scattered clouds at 5000 ft
            Fri 17–21, temporarily: visibility 3.2 km (2 SM), light snow showers, broken clouds at 1500 ft
            From Sat 01:00: variable 3 kt, visibility over 9.7 km (over 6 SM), sky clear
        """.trimIndent()

        assertEquals(expected, full("KJFK", report, "2027-01-01T15:00:00Z"))
    }

    @Test
    fun gustsVariableSectorRunwaysCloudsAndTrend() {
        val lines = observation(
            "EGLL",
            "METAR EGLL 011520Z AUTO 24015G27KT 200V280 4000 1200NE R27L/1200U R09R/P2000 R27R/0600V1200FT " +
                "-SHRA VCFG FEW008 BKN015TCU OVC030CB 12/10 Q0998 TEMPO TL1700 3000 SHRA BKN009",
        )

        assertEquals(
            listOf(
                "15:20 local (15:20 UTC) · automatic",
                "",
                "🌡 12 °C, dew point 10 °C",
                "💨 240° 15 kt (28 km/h), gusts 27 kt (50 km/h), varying 200°–280°",
                "👁 4 km, minimum 1.2 km to the northeast",
                "🌦 Light rain showers, fog in the vicinity",
                "☁️ Few clouds at 800 ft, broken clouds at 1500 ft (towering cumulus), overcast at 3000 ft (cumulonimbus)",
                "🛬 Runway 27L: visual range 1200 m, rising",
                "🛬 Runway 09R: visual range more than 2000 m",
                "🛬 Runway 27R: visual range 600–1200 ft",
                "🧭 998 hPa",
                "➡️ Temporarily until 17:00: visibility 3 km, rain showers, broken clouds at 900 ft",
            ),
            lines,
        )
    }

    @Test
    fun metresPerSecondFogAndNegativeTemperatures() {
        val lines = observation("UUEE", "METAR UUEE 011530Z 18005G10MPS 0200 FG VV001 M05/M06 Q1021 R24L/290050 NOSIG")

        assertEquals(
            listOf(
                "18:30 local (15:30 UTC)",
                "",
                "🌡 -5 °C, dew point -6 °C",
                "💨 180° 10 kt (18 km/h), gusts 19 kt (36 km/h)",
                "👁 200 m",
                "🌦 Fog",
                "☁️ Vertical visibility 100 ft",
                "🛬 Runway 24L: wet or water patches",
                "🧭 1021 hPa",
                "➡️ No significant change expected in the next 2 h",
            ),
            lines,
        )
    }

    @Test
    fun missingValuesAreOmitted() {
        val lines = observation("VTBS", "METAR VTBS 011530Z /////KT //// +TSRA FEW018CB ///// Q////")

        assertEquals(
            listOf(
                "22:30 local (15:30 UTC)",
                "",
                "🌦 Thunderstorm with heavy rain",
                "☁️ Few clouds at 1800 ft (cumulonimbus)",
            ),
            lines,
        )
    }

    @Test
    fun observationFromThePreviousYear() {
        val lines = observation("VTBS", "METAR VTBS 312350Z 00000KT CAVOK 25/20 Q1010", now = "2027-01-01T00:20:00Z")

        assertEquals("06:50 local (23:50 UTC)", lines.first())
        assertContains(lines, "💨 Calm")
    }

    @Test
    fun oldObservationIsMarked() {
        val lines = observation("VTBS", "METAR VTBS 011530Z 00000KT CAVOK 25/20 Q1010", now = "2027-01-01T18:40:00Z")

        assertEquals("22:30 local (15:30 UTC) · ⚠️ old report, 3 h ago", lines.first())
    }

    @Test
    fun unknownAirportIsShownInUtc() {
        val report = WeatherReport(metar = "METAR ZZZZ 011530Z 00000KT CAVOK 25/20 Q1010")
        val formatter = formatter("2027-01-01T15:40:00Z")

        assertEquals("<b>ZZZZ</b>", formatter.title(station("ZZZZ"), report, withCategory = false))
        assertEquals("15:30 UTC", formatter.observation(station("ZZZZ"), report).first())
    }

    @Test
    fun probabilityTemperaturesAndYearRollover() {
        val lines = forecast(
            "LFPG",
            "TAF LFPG 312300Z 0100/0206 VRB03KT CAVOK TX08/0113Z TNM02/0206Z BECMG 3123/0101 4000 " +
                "PROB30 TEMPO 0104/0108 0300 FG VV001",
            now = "2026-12-31T23:10:00Z",
        )

        assertEquals(
            listOf(
                "<b>Forecast</b> (local time)",
                "From Fri 01:00: variable 3 kt, 10 km or more, no significant cloud (CAVOK)",
                "Fri 00–02, becoming: visibility 4 km",
                "Fri 05–09, 30% chance, temporarily: visibility 300 m, fog, vertical visibility 100 ft",
                "🌡 Max 8 °C Fri 14:00, min -2 °C Sat 07:00",
            ),
            lines,
        )
    }

    @Test
    fun cancelledForecast() {
        val lines = forecast("LFPG", "TAF LFPG 011100Z 0112/0218 CNL")

        assertContains(lines, "The forecast has been cancelled.")
    }

    @Test
    fun reportsTheLibraryCannotDecodeAreShownRaw() {
        val broken = listOf(
            // the library throws on a variable sector without a wind group
            "METAR LFPG 011530Z AUTO /////KT 180V240 9999 12/// Q1012",
            // and on hour 24 in a trend
            "METAR LFPG 011530Z 24010KT 9999 FEW030 10/08 Q1012 BECMG TL2400 5000",
            "nonsense <report>",
        )

        for (raw in broken) {
            val lines = observation("LFPG", raw)
            assertEquals(2, lines.size, raw)
            assertEquals("<code>${escapeHtml(raw)}</code>", lines[1])
        }
    }

    @Test
    fun longMessagesStayWithinTheTelegramLimit() {
        val text = joinWithinLimit(List(200) { "<b>line $it</b> " + "x".repeat(40) })

        assertTrue(text.length <= 4096)
        assertTrue(text.endsWith("</b> " + "x".repeat(40) + "\n…"))
        assertFalse("null" in text)
    }
}
