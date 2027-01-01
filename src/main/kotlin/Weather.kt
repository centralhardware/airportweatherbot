package me.centralhardware.airportweatherbot

import io.github.mivek.enums.Descriptive
import io.github.mivek.enums.Intensity
import io.github.mivek.enums.Phenomenon
import io.github.mivek.model.WeatherCondition

private fun englishName(phenomenon: Phenomenon): String = when (phenomenon) {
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

/** Grammatical gender and number, which Russian adjectives agree with. */
private enum class Gender { MASCULINE, FEMININE, NEUTER, PLURAL }

private fun russianName(phenomenon: Phenomenon): Pair<String, Gender> = when (phenomenon) {
    Phenomenon.RAIN -> "дождь" to Gender.MASCULINE
    Phenomenon.DRIZZLE -> "морось" to Gender.FEMININE
    Phenomenon.SNOW -> "снег" to Gender.MASCULINE
    Phenomenon.SNOW_GRAINS -> "снежные зёрна" to Gender.PLURAL
    Phenomenon.ICE_PELLETS -> "ледяная крупа" to Gender.FEMININE
    Phenomenon.ICE_CRYSTALS -> "ледяные иглы" to Gender.PLURAL
    Phenomenon.HAIL -> "град" to Gender.MASCULINE
    Phenomenon.SMALL_HAIL -> "мелкий град" to Gender.MASCULINE
    Phenomenon.UNKNOW_PRECIPITATION -> "неопределённые осадки" to Gender.PLURAL
    Phenomenon.FOG -> "туман" to Gender.MASCULINE
    Phenomenon.VOLCANIC_ASH -> "вулканический пепел" to Gender.MASCULINE
    Phenomenon.MIST -> "дымка" to Gender.FEMININE
    Phenomenon.HAZE -> "мгла" to Gender.FEMININE
    Phenomenon.WIDESPREAD_DUST -> "пыль" to Gender.FEMININE
    Phenomenon.SMOKE -> "дым" to Gender.MASCULINE
    Phenomenon.SAND -> "песок" to Gender.MASCULINE
    Phenomenon.SPRAY -> "водяная пыль" to Gender.FEMININE
    Phenomenon.SQUALL -> "шквалы" to Gender.PLURAL
    Phenomenon.SAND_WHIRLS -> "пыльные вихри" to Gender.PLURAL
    Phenomenon.DUSTSTORM -> "пыльная буря" to Gender.FEMININE
    Phenomenon.SANDSTORM -> "песчаная буря" to Gender.FEMININE
    Phenomenon.FUNNEL_CLOUD -> "воронкообразное облако" to Gender.NEUTER
}

/** [stem] takes the hard adjective endings, as in "слаб-ый". */
private fun adjective(stem: String, masculine: String, gender: Gender): String = stem + when (gender) {
    Gender.MASCULINE -> masculine
    Gender.FEMININE -> "ая"
    Gender.NEUTER -> "ое"
    Gender.PLURAL -> "ые"
}

fun weatherWords(condition: WeatherCondition, lang: Lang): String {
    val intensity: Intensity? = condition.intensity
    if (intensity == Intensity.HEAVY && Phenomenon.FUNNEL_CLOUD in condition.phenomenons) {
        return lang.pick("tornado or waterspout", "смерч")
    }
    return if (lang == Lang.RU) russianWeather(condition) else englishWeather(condition)
}

private fun englishWeather(condition: WeatherCondition): String {
    val intensity: Intensity? = condition.intensity
    val descriptive: Descriptive? = condition.descriptive
    val what = condition.phenomenons.joinToString(" and ") { englishName(it) }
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

private fun russianWeather(condition: WeatherCondition): String {
    val intensity: Intensity? = condition.intensity
    val descriptive: Descriptive? = condition.descriptive
    val names = condition.phenomenons.map { russianName(it) }
    val what = names.joinToString(" и ") { it.first }
    val gender = names.firstOrNull()?.second ?: Gender.FEMININE
    val strength = when (intensity) {
        Intensity.LIGHT -> adjective("слаб", "ый", gender) + " "
        Intensity.HEAVY -> adjective("сильн", "ый", gender) + " "
        else -> ""
    }
    val onlySnow = condition.phenomenons == listOf(Phenomenon.SNOW)
    val text = when (descriptive) {
        null -> strength + what
        Descriptive.THUNDERSTORM -> when {
            what.isEmpty() -> strength + "гроза"
            else -> "гроза, $strength$what"
        }
        Descriptive.SHOWERS ->
            if (what.isEmpty()) strength + adjective("ливнев", "ой", Gender.PLURAL) + " осадки"
            else strength + adjective("ливнев", "ой", gender) + " " + what
        Descriptive.SHALLOW -> "$strength${adjective("поземн", "ый", gender)} $what"
        Descriptive.PATCHES -> "$strength$what клочьями"
        Descriptive.PARTIAL -> "$strength$what на части аэродрома"
        Descriptive.DRIFTING -> strength + if (onlySnow) "позёмок" else "позёмок: $what"
        Descriptive.BLOWING -> strength + if (onlySnow) "низовая метель" else "низовой перенос: $what"
        Descriptive.FREEZING -> "$strength${adjective("переохлаждённ", "ый", gender)} $what"
    }.trim()
    return when (intensity) {
        Intensity.IN_VICINITY -> "$text в окрестностях"
        Intensity.RECENT -> "недавно: $text"
        else -> text
    }
}
