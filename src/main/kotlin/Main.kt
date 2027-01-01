@file:OptIn(RiskFeature::class)

package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.error
import dev.inmo.tgbotapi.bot.exceptions.MessageIsNotModifiedException
import dev.inmo.tgbotapi.extensions.api.answers.answer
import dev.inmo.tgbotapi.extensions.api.answers.answerCallbackQuery
import dev.inmo.tgbotapi.extensions.api.bot.setMyCommands
import dev.inmo.tgbotapi.extensions.api.edit.text.editMessageText
import dev.inmo.tgbotapi.extensions.api.send.sendTextMessage
import dev.inmo.tgbotapi.extensions.api.send.withTypingAction
import dev.inmo.tgbotapi.extensions.behaviour_builder.filters.CommonMessageFilterExcludeCommand
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onAnyInlineQuery
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onCommand
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onCommandWithArgs
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onDataCallbackQuery
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onText
import dev.inmo.tgbotapi.extensions.utils.extensions.raw.from
import dev.inmo.tgbotapi.extensions.utils.types.buttons.dataButton
import dev.inmo.tgbotapi.extensions.utils.types.buttons.inlineKeyboard
import dev.inmo.tgbotapi.longPolling
import dev.inmo.tgbotapi.types.BotCommand
import dev.inmo.tgbotapi.types.InlineQueries.InlineQueryResult.InlineQueryResultArticle
import dev.inmo.tgbotapi.types.InlineQueries.InputMessageContent.InputTextMessageContent
import dev.inmo.tgbotapi.types.InlineQueryId
import dev.inmo.tgbotapi.types.buttons.InlineKeyboardMarkup
import dev.inmo.tgbotapi.types.chat.CommonUser
import dev.inmo.tgbotapi.types.chat.PrivateChat
import dev.inmo.tgbotapi.types.chat.User
import dev.inmo.tgbotapi.types.message.HTMLParseMode
import dev.inmo.tgbotapi.types.queries.callback.InlineMessageIdDataCallbackQuery
import dev.inmo.tgbotapi.types.queries.callback.MessageDataCallbackQuery
import dev.inmo.tgbotapi.utils.RiskFeature
import dev.inmo.tgbotapi.utils.row
import kotlinx.coroutines.CancellationException

private fun help(lang: Lang): String = lang.pick(
    """
    Send me an airport code (IATA like BKK or ICAO like VTBS) and I will decode its weather report and forecast.

    /metar BKK (or /m) - current observation
    /taf BKK (or /t) - forecast

    I also work inline: type my username and a code in any chat.
    """,
    """
    Пришлите код аэропорта (IATA, например BKK, или ICAO, например VTBS), и я расшифрую сводку погоды и прогноз.

    /metar BKK (или /m) - погода сейчас
    /taf BKK (или /t) - прогноз

    Работаю и во встроенном режиме: напишите в любом чате моё имя и код.
    """,
).trimIndent()

private fun languageOf(user: User?): Lang = Lang.of((user as? CommonUser)?.ietfLanguageCode?.code)

private fun keyboard(report: Answer.Report): InlineKeyboardMarkup = inlineKeyboard {
    row {
        val current = Callback(report.raw, report.kind, report.icao, report.lang)
        val toggle = if (report.raw) report.lang.pick("Decoded", "Расшифровка") else report.lang.pick("Raw", "Исходный")
        dataButton(toggle, current.copy(raw = !report.raw).encode())
        dataButton(report.lang.pick("Refresh", "Обновить"), current.encode())
    }
}

private val Answer.markup: InlineKeyboardMarkup?
    get() = (this as? Answer.Report)?.let(::keyboard)

/** Keeps an unexpected failure in one handler from going unnoticed or killing the bot. */
private suspend fun guarded(block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        KSLog.error("handler failed", e)
    }
}

suspend fun main() {
    val service = BotService(Airports.load(), WeatherClient(), Formatter())

    longPolling("airportWeatherBot") {
        setMyCommands(
            BotCommand("metar", "Current weather at an airport: /metar BKK"),
            BotCommand("taf", "Forecast for an airport: /taf BKK"),
            BotCommand("help", "How to use the bot"),
        )
        setMyCommands(
            BotCommand("metar", "Погода в аэропорту сейчас: /metar BKK"),
            BotCommand("taf", "Прогноз для аэропорта: /taf BKK"),
            BotCommand("help", "Как пользоваться ботом"),
            languageCode = Lang.RU.code,
        )

        listOf("start", "help").forEach { command ->
            onCommand(command, requireOnlyCommandInMessage = false) { message ->
                guarded { sendTextMessage(message.chat, help(languageOf(message.from))) }
            }
        }

        listOf(Regex("metar|m") to ReportKind.METAR, Regex("taf|t") to ReportKind.TAF).forEach { (command, kind) ->
            onCommandWithArgs(command) { message, args ->
                guarded {
                    val lang = languageOf(message.from)
                    val code = args.firstOrNull { it.isNotBlank() }
                    if (code == null) {
                        val name = kind.name.lowercase()
                        sendTextMessage(
                            message.chat,
                            lang.pick(
                                "Add an airport code, for example /$name BKK.",
                                "Добавьте код аэропорта, например /$name BKK.",
                            ),
                        )
                    } else {
                        withTypingAction(message.chat) {
                            val answer = service.answer(code, kind, lang)
                            sendTextMessage(message.chat, answer.text, parseMode = HTMLParseMode, replyMarkup = answer.markup)
                        }
                    }
                }
            }
        }

        // Plain codes are answered in private chats only, so that groups are left alone.
        onText(initialFilter = CommonMessageFilterExcludeCommand()) { message ->
            guarded {
                if (message.chat !is PrivateChat) return@guarded
                val text = message.content.text.trim()
                val lang = languageOf(message.from)
                when {
                    Airports.looksLikeCode(text) -> withTypingAction(message.chat) {
                        val answer = service.answer(text, ReportKind.FULL, lang)
                        sendTextMessage(message.chat, answer.text, parseMode = HTMLParseMode, replyMarkup = answer.markup)
                    }
                    // Multi-line texts are most likely reports shared back through inline mode.
                    '\n' !in text -> sendTextMessage(message.chat, help(lang))
                }
            }
        }

        onAnyInlineQuery { query ->
            guarded {
                val code = query.query.trim()
                if (!Airports.looksLikeCode(code)) {
                    answer(query, emptyList(), cachedTime = 0)
                    return@guarded
                }
                val lang = languageOf(query.from)
                val answers = ReportKind.entries.map { it to service.answer(code, it, lang) }
                val reports = answers.filter { it.second is Answer.Report }
                // With nothing to show, a single article explains why.
                val results = reports.ifEmpty { answers.takeLast(1) }.map { (kind, answer) ->
                    InlineQueryResultArticle(
                        InlineQueryId("${kind.code}:${code.uppercase()}"),
                        if (answer is Answer.Report) "${kind.title(lang)} ${answer.icao}"
                        else lang.pick("No report for ${code.uppercase()}", "Нет сводки для ${code.uppercase()}"),
                        InputTextMessageContent(answer.text, HTMLParseMode),
                        replyMarkup = answer.markup,
                    )
                }
                answer(query, results, cachedTime = 60, isPersonal = true)
            }
        }

        onDataCallbackQuery { query ->
            var note: String? = null
            var lang = languageOf(query.from)
            try {
                val callback = Callback.decode(query.data)
                if (callback == null) {
                    note = lang.pick(
                        "This button no longer works, send the airport code again.",
                        "Эта кнопка больше не работает, пришлите код аэропорта ещё раз.",
                    )
                } else {
                    lang = callback.lang
                    when (val answer = service.answer(callback.icao, callback.kind, callback.lang, callback.raw)) {
                        // Keep the report that is already on screen.
                        is Answer.Problem -> note = answer.text
                        is Answer.Report -> when (query) {
                            is MessageDataCallbackQuery -> editMessageText(
                                query.message.chat.id,
                                query.message.messageId,
                                answer.text,
                                parseMode = HTMLParseMode,
                                replyMarkup = keyboard(answer),
                            )
                            is InlineMessageIdDataCallbackQuery -> editMessageText(
                                query.inlineMessageId,
                                answer.text,
                                parseMode = HTMLParseMode,
                                replyMarkup = keyboard(answer),
                            )
                            else -> note = lang.pick("This message cannot be updated.", "Это сообщение нельзя обновить.")
                        }
                    }
                }
            } catch (e: MessageIsNotModifiedException) {
                note = lang.pick("Already up to date.", "Изменений нет.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KSLog.error("callback ${query.data} failed", e)
                note = lang.pick("Something went wrong, please try again.", "Что-то пошло не так, попробуйте ещё раз.")
            }
            guarded { answerCallbackQuery(query, note) }
        }
    }.second.join()
}
