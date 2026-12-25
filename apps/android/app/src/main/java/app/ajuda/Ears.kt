package app.ajuda

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Listens during the whole conversation, also while the app talks or works, and keeps what the person says until the
 * app is ready for it. Use from the main thread.
 */
class Ears(private val voice: Voice, private val onStop: () -> Unit) {

    /** [mixed] is whether the app was talking at the same time, so that a word may be the app's. [request] is whether it can be one, and not a video or a murmur in the room. */
    class Sentence(val text: String, val sure: Boolean, val mixed: Boolean, val request: Boolean, val began: Long)

    private val waiting = ArrayDeque<Sentence>()

    /** What the person is saying right now. */
    var live = ""
        private set

    /** While a task runs, one clear "parar" is enough, even before the end of the sentence. */
    var busy = false

    /** Whether the person seems to have spoken while the app was talking, but it couldn't make out what they said. */
    private var unclear = false

    /** How often in a row the recognizer has failed. */
    var failures = 0
        private set
    var lastFailure = 0
        private set

    private var began = 0L
    private var sentence = Transcript()

    /** The app's own voice from before this moment isn't in the current sentence. */
    private var ownFrom = 0L
    private var handled = CompletableDeferred<Unit>()
    private var running = false
    private var othersPlaying = 0

    /** What the person has said since the last request, for the screen. */
    val pending get() = (requests().map { it.text } + live).filter { it.isNotEmpty() }.joinToString(". ")

    private fun requests() = waiting.filter { it.request }

    /** For a new conversation. */
    fun clear() {
        waiting.clear()
        unclear = false
        failures = 0
    }

    /** Whether something was [unclear] since the last time this was asked. */
    fun missedSomething() = unclear.also { unclear = false }

    /** Listens until it is cancelled. */
    suspend fun run(): Unit = coroutineScope {
        launch { watch() }
        running = true
        try {
            while (true) {
                began = now()
                ownFrom = maxOf(ownFrom, began - 1200)
                sentence = Transcript()
                val h = voice.listen { hear(it) }
                live = ""
                when (h) {
                    is Voice.Words -> keep(h)

                    is Voice.Failed -> {
                        failures++
                        lastFailure = h.code
                    }

                    Voice.Silence -> failures = 0
                }
                handled.complete(Unit)
                handled = CompletableDeferred()
                if (h is Voice.Failed) delay(1000)
            }
        } finally {
            running = false
            live = ""
        }
    }

    private fun hear(text: String) {
        if (busy && saysStopNow(text, voice.wordsSaid(now() - 4000).joinToString(" ") { it.text })) return onStop()
        val said = withoutEcho(sentence.update(text, now()), voice.wordsSaid(ownFrom))
        live = if (isForUs(said.text)) said.text else ""
    }

    private fun keep(h: Voice.Words) {
        failures = 0
        sentence.update(h.text, now())
        val said = sentence.withoutEcho(voice.wordsSaid(ownFrom))
        if (saysStop(said.text)) return onStop()
        // A single word that is left over is more likely a word of the app that was heard wrong. Only a "não" matters.
        val answer = parseYesNo(said.text)
        val leftOver = said.mixed && ' ' !in said.text && answer != false && !(answer == true && said.after)
        // The recognizer is seldom sure of what it hears while the app is talking.
        val duringSpeech = voice.isTalking || began < voice.talkedUntil
        val clear = h.sure || (duringSpeech && said.text.split(' ').size >= 3)
        val forUs = isForUs(said.text)
        if (duringSpeech && forUs && (leftOver || !clear) && (said.text.length >= 4 || answer == true)) unclear = true
        if (said.text.isEmpty() || leftOver) return
        voice.logPrivate { "Kept: ${said.text}${if (said.mixed) " (from a mix)" else ""}${if (h.sure) "" else " (not sure)"}" }
        waiting.addLast(Sentence(said.text, h.sure, said.mixed && !said.after, request = forUs && clear, began))
        if (waiting.size > 20) waiting.removeFirst()
    }

    private fun isForUs(text: String) = othersPlaying < 5 || callsApp(text)

    private suspend fun watch() {
        var talked = false
        while (true) {
            delay(100)
            if (voice.isTalking) {
                talked = true
                continue
            }
            val silent = now() - voice.talkedUntil
            // Only while the app is silent, because this counts its voice too.
            if (silent > 500) othersPlaying = if (voice.othersPlaying()) othersPlaying + 1 else 0
            // The recognizer is a little behind. By now it has reported all of the app's words.
            if (talked && silent > 700) {
                talked = false
                // From here on nothing can be confused with the app's voice, unless the person is already speaking.
                if (live.isEmpty() && began < voice.talkedUntil) startAfresh(voice.talkedUntil + 150)
            }
        }
    }

    /** Ends the current sentence. The next one starts with the sound from [from] on. */
    private suspend fun startAfresh(from: Long) {
        val done = handled
        while (running && !done.isCompleted) {
            voice.endSentence()
            withTimeoutOrNull(100) { done.await() }
        }
        ownFrom = from
        voice.microphone.forget(from)
    }

    /** Separates what was said until now from the answer to a question. Returns what [answer] needs. */
    suspend fun startQuestion(): Long {
        val since = now()
        startAfresh(since)
        unclear = false
        return since
    }

    /** The next thing said after [startQuestion] returned [since]. Gives up after [patience] without any words, or soon if they were [unclear]. */
    suspend fun answer(since: Long, patience: Long): Sentence? {
        val start = now()
        while (true) {
            waiting.find { it.began >= since }?.let {
                waiting.remove(it)
                return it
            }
            if (live.isEmpty() && now() >= start + limit(patience)) return null
            delay(50)
        }
    }

    /**
     * Everything said to the app since the last request, as one request, because a later sentence may correct an earlier
     * one. Empty if nothing was said for [patience], or soon if it was [unclear].
     */
    suspend fun request(patience: Long): String {
        val start = now()
        while (true) {
            val said = requests()
            if (live.isEmpty() && (said.isNotEmpty() || now() >= start + limit(patience) || failures >= 3)) {
                waiting.clear()
                if (said.isNotEmpty()) unclear = false
                return said.joinToString(". ") { it.text }
            }
            delay(50)
        }
    }

    /** Someone who notices that they weren't heard may already be saying it again. */
    private fun limit(patience: Long) = if (unclear) minOf(patience, 2000) else patience

    private fun now() = SystemClock.elapsedRealtime()
}
