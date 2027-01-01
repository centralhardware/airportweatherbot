package me.centralhardware.airportweatherbot

import io.github.mivek.enums.CloudQuantity
import io.github.mivek.enums.CloudType
import io.github.mivek.enums.LengthUnit
import io.github.mivek.model.AbstractWeatherContainer
import io.github.mivek.model.Cloud
import io.github.mivek.model.Visibility
import io.github.mivek.model.Wind
import java.util.Locale
import kotlin.math.roundToInt

private const val METRES_PER_MILE = 1609.344
private const val KMH_PER_KNOT = 1.852

/** 4.0 -> "4", 1.25 -> "1.3" ("1,3" in Russian). */
private fun decimal(value: Double, lang: Lang): String =
    String.format(lang.locale, "%.1f", value).removeSuffix(".0").removeSuffix(",0")

private fun distance(metres: Double, lang: Lang): String {
    val km = lang.pick("km", "км")
    return when {
        metres < 1000 -> "${(metres / 10).roundToInt() * 10} ${lang.pick("m", "м")}"
        metres < 10_000 -> "${decimal(metres / 1000, lang)} $km"
        else -> "${(metres / 1000).roundToInt()} $km"
    }
}

private fun toKmh(speed: Int, unit: String?): Double = when (unit?.uppercase()) {
    "MPS" -> speed * 3.6
    "KM/H" -> speed.toDouble()
    else -> speed * KMH_PER_KNOT
}

private fun toKnots(speed: Int, unit: String?): Int = (toKmh(speed, unit) / KMH_PER_KNOT).roundToInt()

private fun degrees(value: Int): String = "%03d°".format(value)

/**
 * [detailed] adds the speed in everyday units, km/h in English and m/s in Russian, and sets it apart for
 * observations.
 */
fun windWords(wind: Wind, detailed: Boolean, lang: Lang): String {
    val gust: Int? = wind.gust
    val direction: Int? = wind.directionDegrees
    if (wind.speed == 0 && gust == null) return lang.pick("calm", "штиль")
    fun speed(value: Int): String {
        val knots = "${toKnots(value, wind.unit)} ${lang.pick("kt", "уз")}"
        if (!detailed) return knots
        val kmh = toKmh(value, wind.unit)
        val everyday = lang.pick("${kmh.roundToInt()} km/h", "${(kmh / 3.6).roundToInt()} м/с")
        return "$knots ($everyday)"
    }

    val from = direction?.let(::degrees) ?: lang.pick("variable", "переменный")
    val separator = if (detailed && direction == null) ", " else " "
    var text = from + separator + speed(wind.speed)
    if (gust != null) {
        val gusts = if (detailed) lang.pick("gusts", "порывы до") else lang.pick("gusting", "порывы до")
        text += ", $gusts ${speed(gust)}"
    }
    val min: Int? = wind.minVariation
    val max: Int? = wind.maxVariation
    if (min != null && max != null) text += ", ${lang.pick("varying", "меняется")} ${degrees(min)}–${degrees(max)}"
    return text
}

/** [labelled] is false when the text reads well without the word "visibility" in front. */
data class VisibilityWords(val text: String, val labelled: Boolean)

fun visibilityWords(visibility: Visibility, lang: Lang): VisibilityWords? {
    val main: String? = visibility.mainVisibility
    var words = when {
        main == null -> null
        visibility.unit == LengthUnit.STATUTE_MILES -> statuteMiles(main, lang)
        main == ">10000" -> VisibilityWords(lang.pick("10 km or more", "10 км и более"), false)
        else -> main.toIntOrNull()?.let { VisibilityWords(distance(it.toDouble(), lang), true) }
    }
    val minimum: Int? = visibility.minVisibility
    if (minimum != null) {
        val nearest = distance(minimum.toDouble(), lang)
        val side = compass(visibility.minDirection, lang)
        val text = lang.pick("minimum $nearest to the $side", "минимум $nearest на $side")
        words = words?.let { it.copy(text = "${it.text}, $text") } ?: VisibilityWords(text, true)
    }
    return words
}

/** The library keeps statute miles as written: "10", "1 1/2", "P6", "M1/4". */
private fun statuteMiles(value: String, lang: Lang): VisibilityWords? {
    val qualifier = when (value.firstOrNull()) {
        'P' -> lang.pick("over ", "более ")
        'M' -> lang.pick("under ", "менее ")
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
    return VisibilityWords("$qualifier${distance(miles * METRES_PER_MILE, lang)} ($qualifier$number SM)", true)
}

private fun compass(direction: String?, lang: Lang): String = when (direction?.uppercase()) {
    "N" -> lang.pick("north", "север")
    "NE" -> lang.pick("northeast", "северо-восток")
    "E" -> lang.pick("east", "восток")
    "SE" -> lang.pick("southeast", "юго-восток")
    "S" -> lang.pick("south", "юг")
    "SW" -> lang.pick("southwest", "юго-запад")
    "W" -> lang.pick("west", "запад")
    "NW" -> lang.pick("northwest", "северо-запад")
    else -> direction.orEmpty()
}

fun cloudWords(cloud: Cloud, lang: Lang): String {
    val amount = when (cloud.quantity) {
        CloudQuantity.FEW -> lang.pick("few clouds", "незначительная облачность")
        CloudQuantity.SCT -> lang.pick("scattered clouds", "рассеянная облачность")
        CloudQuantity.BKN -> lang.pick("broken clouds", "значительная облачность")
        CloudQuantity.OVC -> lang.pick("overcast", "сплошная облачность")
        CloudQuantity.SKC, CloudQuantity.CLR -> lang.pick("sky clear", "ясно")
        CloudQuantity.NSC -> lang.pick("no significant cloud", "нет значимой облачности")
        CloudQuantity.NCD -> lang.pick("no cloud detected", "облачность не обнаружена")
        null -> lang.pick("cloud", "облачность")
    }
    val height: Int? = cloud.height
    val type = when (val t: CloudType? = cloud.type) {
        null -> ""
        CloudType.CB -> lang.pick(" (cumulonimbus)", " (кучево-дождевая)")
        CloudType.TCU -> lang.pick(" (towering cumulus)", " (мощно-кучевая)")
        else -> " (${t.name})"
    }
    return amount + (height?.let { lang.pick(" at $it ft", " на $it фт") } ?: "") + type
}

data class SkyWords(
    val visibility: VisibilityWords?,
    val weather: String?,
    val clouds: String?,
    val windShear: String?,
)

/** Everything but the wind, shared by observations, forecasts and trends. */
fun skyWords(report: AbstractWeatherContainer, lang: Lang): SkyWords {
    var visibility = report.visibility?.let { visibilityWords(it, lang) }
    val layers = report.clouds.map { cloudWords(it, lang) }.toMutableList()
    if (report.isCavok) {
        val cavok = lang.pick("10 km or more, no significant cloud", "10 км и более, нет значимой облачности")
        visibility = VisibilityWords("$cavok (CAVOK)", false)
    }
    val vertical: Int? = report.verticalVisibility
    if (vertical != null) layers += lang.pick("vertical visibility $vertical ft", "вертикальная видимость $vertical фт")
    val shear = report.windShear?.let {
        val wind = windWords(it, detailed = false, lang)
        lang.pick("wind shear at ${it.height} ft: $wind", "сдвиг ветра на ${it.height} фт: $wind")
    }
    return SkyWords(
        visibility = visibility,
        weather = report.weatherConditions.joinToString(", ") { weatherWords(it, lang) }.ifEmpty { null },
        clouds = layers.joinToString(", ").ifEmpty { null },
        windShear = shear,
    )
}

/** One-line description used by forecast periods and trends. */
fun conditionWords(report: AbstractWeatherContainer, lang: Lang): String {
    val sky = skyWords(report, lang)
    val parts = listOfNotNull(
        report.wind?.let { windWords(it, detailed = false, lang) },
        sky.visibility?.let { if (it.labelled) "${lang.pick("visibility", "видимость")} ${it.text}" else it.text },
        sky.weather,
        sky.clouds,
        sky.windShear,
    )
    val nothing = if (report.isNsw) lang.pick("no significant weather", "без значимых явлений погоды") else ""
    return parts.joinToString(", ").ifEmpty { nothing }
}
