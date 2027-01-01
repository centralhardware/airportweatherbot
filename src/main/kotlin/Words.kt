package me.centralhardware.airportweatherbot

import io.github.mivek.enums.CloudQuantity
import io.github.mivek.enums.CloudType
import io.github.mivek.enums.Descriptive
import io.github.mivek.enums.Intensity
import io.github.mivek.enums.LengthUnit
import io.github.mivek.enums.Phenomenon
import io.github.mivek.model.AbstractWeatherContainer
import io.github.mivek.model.Cloud
import io.github.mivek.model.Visibility
import io.github.mivek.model.WeatherCondition
import io.github.mivek.model.Wind
import java.util.Locale
import kotlin.math.roundToInt

private const val METRES_PER_MILE = 1609.344
private const val KMH_PER_KNOT = 1.852

/** 4.0 -> "4", 1.25 -> "1.3". */
private fun decimal(value: Double): String = String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0")

private fun distance(metres: Double): String = when {
    metres < 1000 -> "${(metres / 10).roundToInt() * 10} m"
    metres < 10_000 -> "${decimal(metres / 1000)} km"
    else -> "${(metres / 1000).roundToInt()} km"
}

private fun toKmh(speed: Int, unit: String?): Double = when (unit?.uppercase()) {
    "MPS" -> speed * 3.6
    "KM/H" -> speed.toDouble()
    else -> speed * KMH_PER_KNOT
}

private fun toKnots(speed: Int, unit: String?): Int = (toKmh(speed, unit) / KMH_PER_KNOT).roundToInt()

private fun degrees(value: Int): String = "%03d°".format(value)

fun windWords(wind: Wind, withKmh: Boolean): String {
    val gust: Int? = wind.gust
    val direction: Int? = wind.directionDegrees
    if (wind.speed == 0 && gust == null) return "calm"
    fun speed(value: Int): String {
        val knots = "${toKnots(value, wind.unit)} kt"
        return if (withKmh) "$knots (${toKmh(value, wind.unit).roundToInt()} km/h)" else knots
    }

    val from = direction?.let(::degrees) ?: "variable"
    val separator = if (withKmh && direction == null) ", " else " "
    var text = from + separator + speed(wind.speed)
    if (gust != null) text += if (withKmh) ", gusts ${speed(gust)}" else ", gusting ${speed(gust)}"
    val min: Int? = wind.minVariation
    val max: Int? = wind.maxVariation
    if (min != null && max != null) text += ", varying ${degrees(min)}–${degrees(max)}"
    return text
}

/** [labelled] is false when the text reads well without the word "visibility" in front. */
data class VisibilityWords(val text: String, val labelled: Boolean)

fun visibilityWords(visibility: Visibility): VisibilityWords? {
    val main: String? = visibility.mainVisibility
    var words = when {
        main == null -> null
        visibility.unit == LengthUnit.STATUTE_MILES -> statuteMiles(main)
        main == ">10000" -> VisibilityWords("10 km or more", false)
        else -> main.toIntOrNull()?.let { VisibilityWords(distance(it.toDouble()), true) }
    }
    val minimum: Int? = visibility.minVisibility
    if (minimum != null) {
        val text = "minimum ${distance(minimum.toDouble())} to the ${compass(visibility.minDirection)}"
        words = words?.let { it.copy(text = "${it.text}, $text") } ?: VisibilityWords(text, true)
    }
    return words
}

/** The library keeps statute miles as written: "10", "1 1/2", "P6", "M1/4". */
private fun statuteMiles(value: String): VisibilityWords? {
    val qualifier = when (value.firstOrNull()) {
        'P' -> "over "
        'M' -> "under "
        else -> ""
    }
    val number = value.removePrefix("P").removePrefix("M").trim()
    var miles = 0.0
    for (part in number.split(' ').filter { it.isNotEmpty() }) {
        miles += if ('/' in part) {
            val numerator = part.substringBefore('/').toDoubleOrNull() ?: return null
            val denominator = part.substringAfter('/').toDoubleOrNull()?.takeIf { it != 0.0 } ?: return null
            numerator / denominator
        } else {
            part.toDoubleOrNull() ?: return null
        }
    }
    return VisibilityWords("$qualifier${distance(miles * METRES_PER_MILE)} ($qualifier$number SM)", true)
}

private fun compass(direction: String?): String = when (direction?.uppercase()) {
    "N" -> "north"
    "NE" -> "northeast"
    "E" -> "east"
    "SE" -> "southeast"
    "S" -> "south"
    "SW" -> "southwest"
    "W" -> "west"
    "NW" -> "northwest"
    else -> direction.orEmpty()
}

private fun phenomenonWords(phenomenon: Phenomenon): String = when (phenomenon) {
    Phenomenon.RAIN -> "rain"
    Phenomenon.DRIZZLE -> "drizzle"
    Phenomenon.SNOW -> "snow"
    Phenomenon.SNOW_GRAINS -> "snow grains"
    Phenomenon.ICE_PELLETS -> "ice pellets"
    Phenomenon.ICE_CRYSTALS -> "ice crystals"
    Phenomenon.HAIL -> "hail"
    Phenomenon.SMALL_HAIL -> "small hail"
    Phenomenon.UNKNOW_PRECIPITATION -> "unknown precipitation"
    Phenomenon.FOG -> "fog"
    Phenomenon.VOLCANIC_ASH -> "volcanic ash"
    Phenomenon.MIST -> "mist"
    Phenomenon.HAZE -> "haze"
    Phenomenon.WIDESPREAD_DUST -> "widespread dust"
    Phenomenon.SMOKE -> "smoke"
    Phenomenon.SAND -> "sand"
    Phenomenon.SPRAY -> "spray"
    Phenomenon.SQUALL -> "squalls"
    Phenomenon.SAND_WHIRLS -> "dust or sand whirls"
    Phenomenon.DUSTSTORM -> "duststorm"
    Phenomenon.SANDSTORM -> "sandstorm"
    Phenomenon.FUNNEL_CLOUD -> "funnel cloud"
}

fun weatherWords(condition: WeatherCondition): String {
    val intensity: Intensity? = condition.intensity
    val descriptive: Descriptive? = condition.descriptive
    if (intensity == Intensity.HEAVY && Phenomenon.FUNNEL_CLOUD in condition.phenomenons) return "tornado or waterspout"

    val what = condition.phenomenons.joinToString(" and ") { phenomenonWords(it) }
    val strength = when (intensity) {
        Intensity.LIGHT -> "light "
        Intensity.HEAVY -> "heavy "
        Intensity.RECENT -> "recent "
        Intensity.IN_VICINITY, null -> ""
    }
    val text = when (descriptive) {
        null -> strength + what
        Descriptive.THUNDERSTORM -> when {
            what.isEmpty() -> "${strength}thunderstorm"
            intensity == Intensity.RECENT -> "recent thunderstorm with $what"
            else -> "thunderstorm with $strength$what"
        }
        Descriptive.SHOWERS -> strength + if (what.isEmpty()) "showers" else "$what showers"
        Descriptive.SHALLOW -> "${strength}shallow $what"
        Descriptive.PATCHES -> "${strength}patches of $what"
        Descriptive.PARTIAL -> "${strength}partial $what"
        Descriptive.DRIFTING -> "${strength}low drifting $what"
        Descriptive.BLOWING -> "${strength}blowing $what"
        Descriptive.FREEZING -> "${strength}freezing $what"
    }.trim()
    return if (intensity == Intensity.IN_VICINITY) "$text in the vicinity" else text
}

fun cloudWords(cloud: Cloud): String {
    val amount = when (cloud.quantity) {
        CloudQuantity.FEW -> "few clouds"
        CloudQuantity.SCT -> "scattered clouds"
        CloudQuantity.BKN -> "broken clouds"
        CloudQuantity.OVC -> "overcast"
        CloudQuantity.SKC, CloudQuantity.CLR -> "sky clear"
        CloudQuantity.NSC -> "no significant cloud"
        CloudQuantity.NCD -> "no cloud detected"
        null -> "cloud"
    }
    val height: Int? = cloud.height
    val type = when (val t: CloudType? = cloud.type) {
        null -> ""
        CloudType.CB -> " (cumulonimbus)"
        CloudType.TCU -> " (towering cumulus)"
        else -> " (${t.name})"
    }
    return amount + (height?.let { " at $it ft" } ?: "") + type
}

data class SkyWords(
    val visibility: VisibilityWords?,
    val weather: String?,
    val clouds: String?,
    val windShear: String?,
)

/** Everything but the wind, shared by observations, forecasts and trends. */
fun skyWords(report: AbstractWeatherContainer): SkyWords {
    var visibility = report.visibility?.let(::visibilityWords)
    val layers = report.clouds.map(::cloudWords).toMutableList()
    if (report.isCavok) {
        visibility = VisibilityWords("10 km or more, no significant cloud (CAVOK)", false)
    }
    val vertical: Int? = report.verticalVisibility
    if (vertical != null) layers += "vertical visibility $vertical ft"
    val shear = report.windShear?.let {
        "wind shear at ${it.height} ft: ${windWords(it, withKmh = false)}"
    }
    return SkyWords(
        visibility = visibility,
        weather = report.weatherConditions.joinToString(", ", transform = ::weatherWords).ifEmpty { null },
        clouds = layers.joinToString(", ").ifEmpty { null },
        windShear = shear,
    )
}

/** One-line description used by forecast periods and trends. */
fun conditionWords(report: AbstractWeatherContainer): String {
    val sky = skyWords(report)
    val parts = listOfNotNull(
        report.wind?.let { windWords(it, withKmh = false) },
        sky.visibility?.let { if (it.labelled) "visibility ${it.text}" else it.text },
        sky.weather,
        sky.clouds,
        sky.windShear,
    )
    return parts.joinToString(", ").ifEmpty { if (report.isNsw) "no significant weather" else "" }
}
