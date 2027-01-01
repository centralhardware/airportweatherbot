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
import dev.inmo.tgbotapi.extensions.utils.types.buttons.dataButton
import dev.inmo.tgbotapi.extensions.utils.types.buttons.inlineKeyboard
import dev.inmo.tgbotapi.longPolling
import dev.inmo.tgbotapi.types.BotCommand
import dev.inmo.tgbotapi.types.InlineQueries.InlineQueryResult.InlineQueryResultArticle
import dev.inmo.tgbotapi.types.InlineQueries.InputMessageContent.InputTextMessageContent
import dev.inmo.tgbotapi.types.InlineQueryId
import dev.inmo.tgbotapi.types.buttons.InlineKeyboardMarkup
import dev.inmo.tgbotapi.types.chat.PrivateChat
import dev.inmo.tgbotapi.types.message.HTMLParseMode
import dev.inmo.tgbotapi.types.queries.callback.InlineMessageIdDataCallbackQuery
import dev.inmo.tgbotapi.types.queries.callback.MessageDataCallbackQuery
import dev.inmo.tgbotapi.utils.row
import kotlinx.coroutines.CancellationException

private val HELP = """
    Send me an airport code (IATA like BKK or ICAO like VTBS) and I will decode its weather report and forecast.

    /metar BKK (or /m) - current observation
    /taf BKK (or /t) - forecast

    I also work inline: type my username and a code in any chat.
""".trimIndent()

private fun keyboard(report: Answer.Report): InlineKeyboardMarkup = inlineKeyboard {
    row {
        val toggle = Callback(!report.raw, report.kind, report.icao)
        dataButton(if (report.raw) "Decoded" else "Raw", toggle.encode())
        dataButton("Refresh", Callback(report.raw, report.kind, report.icao).encode())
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

        listOf("start", "help").forEach { command ->
            onCommand(command, requireOnlyCommandInMessage = false) { message ->
                guarded { sendTextMessage(message.chat, HELP) }
            }
        }

        listOf(Regex("metar|m") to ReportKind.METAR, Regex("taf|t") to ReportKind.TAF).forEach { (command, kind) ->
            onCommandWithArgs(command) { message, args ->
                guarded {
                    val code = args.firstOrNull { it.isNotBlank() }
                    if (code == null) {
                        val name = kind.name.lowercase()
                        sendTextMessage(message.chat, "Add an airport code, for example /$name BKK.")
                    } else {
                        withTypingAction(message.chat) {
                            val answer = service.answer(code, kind)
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
                when {
                    Airports.looksLikeCode(text) -> withTypingAction(message.chat) {
                        val answer = service.answer(text, ReportKind.FULL)
                        sendTextMessage(message.chat, answer.text, parseMode = HTMLParseMode, replyMarkup = answer.markup)
                    }
                    // Multi-line texts are most likely reports shared back through inline mode.
                    '\n' !in text -> sendTextMessage(message.chat, HELP)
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
                val answers = ReportKind.entries.map { it to service.answer(code, it) }
                val reports = answers.filter { it.second is Answer.Report }
                // With nothing to show, a single article explains why.
                val results = reports.ifEmpty { answers.takeLast(1) }.map { (kind, answer) ->
                    InlineQueryResultArticle(
                        InlineQueryId("${kind.code}:${code.uppercase()}"),
                        if (answer is Answer.Report) "${kind.title} ${answer.icao}" else "No report for ${code.uppercase()}",
                        InputTextMessageContent(answer.text, HTMLParseMode),
                        replyMarkup = answer.markup,
                    )
                }
                answer(query, results, cachedTime = 60)
            }
        }

        onDataCallbackQuery { query ->
            var note: String? = null
            try {
                val callback = Callback.decode(query.data)
                if (callback == null) {
                    note = "This button no longer works, send the airport code again."
                } else {
                    when (val answer = service.answer(callback.icao, callback.kind, callback.raw)) {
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
                            else -> note = "This message cannot be updated."
                        }
                    }
                }
            } catch (e: MessageIsNotModifiedException) {
                note = "Already up to date."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KSLog.error("callback ${query.data} failed", e)
                note = "Something went wrong, please try again."
            }
            guarded { answerCallbackQuery(query, note) }
        }
    }.second.join()
}
