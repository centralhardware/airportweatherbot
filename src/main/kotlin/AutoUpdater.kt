package me.centralhardware.airportweatherbot

import dev.inmo.kslog.common.KSLog
import dev.inmo.kslog.common.warning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

enum class EditResult { DONE, GONE, RETRY }

/** A report that is kept current until [until]. */
data class LiveReport(val answer: Answer.Report, val until: Instant, val text: String)

/**
 * Edits sent reports when a newer METAR or TAF comes out. Only the latest message per chat, airport and kind of report
 * is updated. Kept in memory: after a restart a message is picked up again once one of its buttons is pressed.
 */
class AutoUpdater<C : Any, M : Any>(
    private val service: BotService,
    private val clock: Clock = Clock.systemUTC(),
    private val edit: suspend (chat: C, message: M, report: LiveReport) -> EditResult,
) {
    private data class Key<C>(val chat: C, val icao: String, val kind: ReportKind)
    private data class Entry<M>(val message: M, val report: LiveReport)

    private val entries = ConcurrentHashMap<Key<C>, Entry<M>>()

    /** The report as it should be shown, with the time until which it is updated. */
    fun prepare(answer: Answer.Report): LiveReport = render(answer, clock.instant().plus(LIFETIME))

    fun track(chat: C, message: M, report: LiveReport) {
        entries[Key(chat, report.answer.icao, report.answer.kind)] = Entry(message, report)
    }

    suspend fun run() {
        while (true) {
            delay(INTERVAL.toMillis())
            updateAll()
        }
    }

    suspend fun updateAll() {
        for ((key, entry) in entries) {
            try {
                update(key, entry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                KSLog.warning("auto-update of ${key.icao} failed", e)
            }
        }
    }

    private suspend fun update(key: Key<C>, entry: Entry<M>) {
        val (shown, until) = entry.report
        if (clock.instant() >= until) {
            entries.remove(key, entry)
            return
        }
        // On a problem, keep the report that is already on screen.
        val answer = service.answer(shown.icao, shown.kind, shown.lang, shown.raw) as? Answer.Report ?: return
        if (answer.text == shown.text) return
        // A button may have been pressed, or a newer message sent, while the report was loading.
        if (entries[key] !== entry) return
        val report = render(answer, until)
        when (edit(key.chat, entry.message, report)) {
            EditResult.DONE -> entries.replace(key, entry, Entry(entry.message, report))
            EditResult.GONE -> entries.remove(key, entry)
            EditResult.RETRY -> Unit
        }
    }

    private fun render(answer: Answer.Report, until: Instant) =
        LiveReport(answer, until, answer.text + "\n\n" + service.updateNote(answer, until))

    private companion object {
        val LIFETIME: Duration = Duration.ofHours(24)
        val INTERVAL: Duration = Duration.ofMinutes(5)
    }
}
