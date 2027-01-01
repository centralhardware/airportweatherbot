@file:OptIn(RiskFeature::class)

package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.error
import dev.inmo.tgbotapi.bot.TelegramBot
import dev.inmo.tgbotapi.bot.exceptions.ApiException
import dev.inmo.tgbotapi.bot.exceptions.MessageIsNotModifiedException
import dev.inmo.tgbotapi.bot.exceptions.MessageToEditNotFoundException
import dev.inmo.tgbotapi.extensions.api.answers.answer
import dev.inmo.tgbotapi.extensions.api.answers.answerCallbackQuery
import dev.inmo.tgbotapi.extensions.api.bot.setMyCommands
import dev.inmo.tgbotapi.extensions.api.edit.text.editMessageText
import dev.inmo.tgbotapi.extensions.api.send.sendTextMessage
import dev.inmo.tgbotapi.extensions.api.send.withTypingAction
import dev.inmo.tgbotapi.extensions.behaviour_builder.filters.CommonMessageFilterExcludeCommand
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onAnyInlineQuery
import dev.inmo.tgbotapi.extensions.behaviour_builder.triggers_handling.onChosenInlineResult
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
import dev.inmo.tgbotapi.types.IdChatIdentifier
import dev.inmo.tgbotapi.types.InlineMessageId
import dev.inmo.tgbotapi.types.InlineQueryId
import dev.inmo.tgbotapi.types.MessageId
import dev.inmo.tgbotapi.types.buttons.InlineKeyboardMarkup
import dev.inmo.tgbotapi.types.chat.Chat
import dev.inmo.tgbotapi.types.chat.CommonUser
import dev.inmo.tgbotapi.types.chat.PrivateChat
import dev.inmo.tgbotapi.types.chat.User
import dev.inmo.tgbotapi.types.message.HTMLParseMode
import dev.inmo.tgbotapi.types.queries.callback.InlineMessageIdDataCallbackQuery
import dev.inmo.tgbotapi.types.queries.callback.MessageDataCallbackQuery
import dev.inmo.tgbotapi.utils.RiskFeature
import dev.inmo.tgbotapi.utils.row
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** Telegram drops inline queries that are not answered within about 10 seconds. */
private val INLINE_PATIENCE = 6.seconds

private fun help(lang: Lang): String = lang.pick(
    """
    Send me an airport code (IATA like BKK or ICAO like VTBS) and I will decode its weather report and forecast.

    /metar BKK (or /m) - current observation
    /taf BKK (or /t) - forecast

    Reports update themselves for 24 hours when new data comes out.

    I also work inline: type my username and a code in any chat.
    """,
    """
    Пришлите код аэропорта (IATA, например BKK, или ICAO, например VTBS), и я расшифрую сводку погоды и прогноз.

    /metar BKK (или /m) - погода сейчас
    /taf BKK (или /t) - прогноз

    Сводки обновляются сами в течение 24 часов, когда выходят новые данные.

    Работаю и во встроенном режиме: напишите в любом чате моё имя и код.
    """,
).trimIndent()

private fun languageOf(user: User?): Lang = Lang.of((user as? CommonUser)?.ietfLanguageCode?.code)

private fun keyboard(report: Answer.Report): InlineKeyboardMarkup = inlineKeyboard {
    row {
        val current = Callback(report.raw, report.kind, report.icao, report.lang)
        val toggle = if (report.raw) report.lang.pick("Decoded", "Расшифровка") else report.lang.pick("Raw", "Исходный")
        dataButton(toggle, current.copy(raw = !report.raw).encode())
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

private suspend fun TelegramBot.sendAnswer(
    chat: Chat,
    answer: Answer,
    updater: AutoUpdater<IdChatIdentifier, MessageId>,
) {
    when (answer) {
        is Answer.Problem -> sendTextMessage(chat, answer.text, parseMode = HTMLParseMode)
        is Answer.Report -> {
            val live = updater.prepare(answer)
            val sent = sendTextMessage(chat, live.text, parseMode = HTMLParseMode, replyMarkup = keyboard(answer))
            updater.track(sent.chat.id, sent.messageId, live)
        }
    }
}

private suspend fun editResult(edit: suspend () -> Unit): EditResult =
    try {
        edit()
        EditResult.DONE
    } catch (e: MessageIsNotModifiedException) {
        EditResult.DONE
    } catch (e: MessageToEditNotFoundException) {
        EditResult.GONE
    } catch (e: ApiException) {
        // 400 and 403: the message can no longer be edited, or the bot was blocked or removed from the chat.
        if (e.httpResponseCode == 400 || e.httpResponseCode == 403) EditResult.GONE else throw e
    }

suspend fun main() {
    val service = BotService(Airports.load(), WeatherClient(), Formatter())

    longPolling("airportWeatherBot") {
        val updater = AutoUpdater<IdChatIdentifier, MessageId>(service) { chat, message, report ->
            editResult {
                editMessageText(chat, message, report.text, parseMode = HTMLParseMode, replyMarkup = keyboard(report.answer))
            }
        }
        // Inline messages have no known chat: each one is updated on its own.
        val inlineUpdater = AutoUpdater<InlineMessageId, InlineMessageId>(service) { _, message, report ->
            editResult {
                editMessageText(message, report.text, parseMode = HTMLParseMode, replyMarkup = keyboard(report.answer))
            }
        }
        launch { updater.run() }
        launch { inlineUpdater.run() }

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
                            sendAnswer(message.chat, service.answer(code, kind, lang), updater)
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
                        sendAnswer(message.chat, service.answer(text, ReportKind.FULL, lang), updater)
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
                // The report keeps loading after the timeout, so the next query finds it ready.
                val answers = withTimeoutOrNull(INLINE_PATIENCE) {
                    ReportKind.entries.map { it to service.answer(code, it, lang) }
                }
                if (answers == null) {
                    val text = lang.pick(
                        "The weather service is slow, the report is still loading. Please try again in a few seconds.",
                        "Сервис погоды отвечает медленно, сводка ещё загружается. Попробуйте через несколько секунд.",
                    )
                    val article = InlineQueryResultArticle(
                        InlineQueryId("wait"),
                        lang.pick("Still loading, try again", "Ещё загружается, попробуйте снова"),
                        InputTextMessageContent(text),
                    )
                    answer(query, listOf(article), cachedTime = 0, isPersonal = true)
                    return@guarded
                }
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
                answer(query, results, cachedTime = if (reports.isEmpty()) 0 else 60, isPersonal = true)
            }
        }

        // Comes only when inline feedback is enabled in @BotFather; until then a button press starts the updates.
        onChosenInlineResult { chosen ->
            guarded {
                val message = chosen.inlineMessageId ?: return@guarded
                val kind = ReportKind.byCode(chosen.resultId.string.substringBefore(':')) ?: return@guarded
                val code = chosen.resultId.string.substringAfter(':')
                val report = service.answer(code, kind, languageOf(chosen.from)) as? Answer.Report ?: return@guarded
                val live = inlineUpdater.prepare(report)
                inlineUpdater.track(message, message, live)
                // Shows until when the message is updated.
                editMessageText(message, live.text, parseMode = HTMLParseMode, replyMarkup = keyboard(report))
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
                            is MessageDataCallbackQuery -> {
                                val live = updater.prepare(answer)
                                // Tracked first, so that a message with nothing new to show is still picked up.
                                updater.track(query.message.chat.id, query.message.messageId, live)
                                editMessageText(
                                    query.message.chat.id,
                                    query.message.messageId,
                                    live.text,
                                    parseMode = HTMLParseMode,
                                    replyMarkup = keyboard(answer),
                                )
                            }
                            is InlineMessageIdDataCallbackQuery -> {
                                val live = inlineUpdater.prepare(answer)
                                inlineUpdater.track(query.inlineMessageId, query.inlineMessageId, live)
                                editMessageText(
                                    query.inlineMessageId,
                                    live.text,
                                    parseMode = HTMLParseMode,
                                    replyMarkup = keyboard(answer),
                                )
                            }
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
