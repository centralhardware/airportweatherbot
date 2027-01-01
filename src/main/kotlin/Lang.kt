package me.centralhardware.airportweatherbot

import java.util.Locale

/** Interface language, chosen from the user's Telegram language. */
enum class Lang(val code: String, val locale: Locale) {
    EN("en", Locale.ENGLISH),
    RU("ru", Locale.of("ru", "RU"));

    /** Picks the text for this language; both versions stay next to each other at the call site. */
    fun pick(en: String, ru: String): String = if (this == RU) ru else en

    companion object {
        fun of(languageCode: String?): Lang =
            if (languageCode?.substringBefore('-')?.lowercase() == RU.code) RU else EN
    }
}
