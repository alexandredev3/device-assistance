package app.ajuda

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Speaks and listens in Brazilian Portuguese. Use from the main thread. */
class Voice(private val context: Context) {

    sealed interface Heard

    /** [sure] is false when the recognizer heard this but then doubted it, which is common with a single short word. */
    data class Words(val text: String, val sure: Boolean) : Heard

    data object Silence : Heard

    data class Failed(val code: Int) : Heard

    val microphone = Microphone()

    /** Kept during a conversation, because starting the phone's speech service again for each sentence is slow and often fails. */
    private var recognizer: SpeechRecognizer? = null

    /** Whether the recognizer has shown that it hears the sound we hand it. */
    private var hearsOurSound = false

    /** Whether the recognizer has shown that it can go on after a pause. */
    private var continuous = false
    private var cancelledAt = 0L

    private val isTestBuild = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val chime by lazy { runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 50) }.getOrNull() }

    private val language: Locale = Locale.forLanguageTag("pt-BR")
    private var ready = CompletableDeferred<Boolean>()
    private val speaking = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private var count = 0

    /** What the app said lately, because the microphone hears it too. */
    private val said = ArrayDeque<Said>()

    /** Test builds use this to play the app's voice into its own microphone, as a loudspeaker does. It prepares the sound and returns how to start it. */
    var echoTest: (suspend (String) -> () -> Unit)? = null
    private var startEcho: (() -> Unit)? = null

    private class Said(val id: String, text: String) {
        val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

        /** Where each word starts in the text. */
        val places = Regex("\\S+").findAll(text).map { it.range.first }.toList()
        val times = LongArray(words.size)

        /** Not every voice tells when it says each word. */
        var tellsTimes = false
        var beganAt = 0L
        var endedAt = 0L

        fun timeOf(n: Int): Long = when {
            beganAt == 0L -> 0
            tellsTimes -> times[n]
            endedAt > 0 -> beganAt + (endedAt - beganAt) * n / words.size
            else -> beganAt + n * 400L
        }
    }

    /** The words that came out of the loudspeaker since [from], and when. */
    fun wordsSaid(from: Long): List<Word> = synchronized(said) {
        val now = SystemClock.elapsedRealtime()
        said.flatMap { s -> s.words.indices.map { Word(s.words[it], s.timeOf(it)) } }.filter { it.at in maxOf(from, 1)..now }
    }

    val isTalking get() = speaking.isNotEmpty()

    /** When the app last stopped talking. */
    @Volatile var talkedUntil = 0L
        private set

    private var tts = connect()

    private fun connect() = TextToSpeech(context) { status -> onTtsReady(status) }

    private fun onTtsReady(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ready.complete(false)
            return
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {
                synchronized(said) { said.find { it.id == id }?.beganAt = SystemClock.elapsedRealtime() }
                startEcho?.invoke()
            }

            override fun onRangeStart(id: String, start: Int, end: Int, frame: Int) = synchronized(said) {
                val s = said.find { it.id == id } ?: return
                s.tellsTimes = true
                val n = s.places.indexOfLast { it <= start }
                if (n >= 0 && s.times[n] == 0L) s.times[n] = SystemClock.elapsedRealtime()
            }

            override fun onDone(id: String) = finished(id)

            override fun onStop(id: String, interrupted: Boolean) = finished(id)

            @Deprecated("Deprecated in Java")
            override fun onError(id: String) = finished(id)

            override fun onError(id: String, code: Int) = finished(id)
        })
        val ok = tts.setLanguage(language) >= TextToSpeech.LANG_AVAILABLE
        tts.setSpeechRate(0.9f)
        ready.complete(ok)
    }

    private fun finished(id: String) {
        talkedUntil = SystemClock.elapsedRealtime()
        synchronized(said) { said.find { it.id == id }?.endedAt = talkedUntil }
        speaking.remove(id)?.complete(Unit)
    }

    /** What people say is only logged in test builds. */
    fun logPrivate(line: () -> String) {
        if (isTestBuild) Log.d("Ajuda", line())
    }

    suspend fun canSpeak(): Boolean = withTimeoutOrNull(5000) { ready.await() } ?: false

    /** Starts speaking and returns at once. Replaces anything being said. */
    suspend fun start(text: String): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (text.isBlank() || !canSpeak()) return done.apply { complete(Unit) }
        // In a call, the other person would hear it.
        if (inCall()) {
            logPrivate { "In a call, so not said: $text" }
            return done.apply { complete(Unit) }
        }
        val id = "u${++count}"
        speaking[id] = done
        synchronized(said) {
            said.addLast(Said(id, text))
            if (said.size > 20) said.removeFirst()
        }
        startEcho = echoTest?.invoke(text)
        logPrivate { "Says: $text" }
        if (!speak(text, id)) {
            // The connection is lost for good when the phone updates its voice app.
            tts.shutdown()
            ready = CompletableDeferred()
            tts = connect()
            if (!canSpeak() || !speak(text, id)) finished(id)
        }
        main.removeCallbacks(hush)
        main.post(hush)
        return done
    }

    private fun speak(text: String, id: String) = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS

    /** Stops talking as soon as a call starts, whatever else is going on. */
    private val hush = object : Runnable {
        override fun run() {
            if (inCall()) {
                quiet()
            } else if (speaking.isNotEmpty()) {
                main.postDelayed(this, 200)
            }
        }
    }

    /** Speaks and waits until the end. */
    suspend fun say(text: String) {
        val done = start(text)
        withTimeoutOrNull(60_000) { done.await() }
    }

    /** A short sound that means "I heard you". */
    fun chime() {
        if (!inCall()) chime?.startTone(ToneGenerator.TONE_PROP_ACK, 150)
    }

    /** On the phone, or in a WhatsApp call. The modes above "ringtone" are all kinds of calls. */
    fun inCall() = audio.mode > AudioManager.MODE_RINGTONE

    /** Someone is calling. A phone set to silent doesn't tell. */
    fun ringing() = audio.mode == AudioManager.MODE_RINGTONE

    /** Whether a video or music is playing. The microphone hears that as well. Ask only while the app is silent. */
    fun othersPlaying() = audio.isMusicActive

    fun quiet() {
        if (ready.isCompleted) tts.stop()
    }

    /** Listens for one sentence. [onPartial] gets the words as they are recognized. */
    suspend fun listen(onPartial: (String) -> Unit): Heard {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return Failed(SpeechRecognizer.ERROR_CLIENT)
        repeat(5) { attempt ->
            val h = listenOnce(onPartial)
            logPrivate { "Heard: $h" }
            when ((h as? Failed)?.code) {
                // Still busy with the previous sentence.
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> delay(200)

                SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> {
                    dropRecognizer()
                    delay(300)
                }

                SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_CLIENT -> {
                    if (!microphone.isOpen) return h
                    // Perhaps this phone's recognizer only takes sound from the microphone it opens by itself.
                    if (attempt > 0 && !hearsOurSound) microphone.close()
                    delay(200)
                }

                else -> return h
            }
        }
        return Failed(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
    }

    /** Makes [listen] return now, with the words it has. */
    fun endSentence() = endNow()

    private var endNow: () -> Unit = {}

    /** Ends a conversation. */
    fun closeMicrophone() {
        microphone.close()
        dropRecognizer()
    }

    private fun dropRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    /**
     * With our own open microphone, the recognizer goes on after each pause, and we decide when the person is done.
     * Otherwise it stops by itself after the first pause.
     */
    private suspend fun listenOnce(onPartial: (String) -> Unit): Heard {
        // A cancelled session still reports an error a moment later, which must not end the next one.
        var ended = false
        endNow = { ended = true }
        delay(cancelledAt + 250 - SystemClock.elapsedRealtime())
        if (ended) return Silence
        val recognizer = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { recognizer = it }
        val sound = if (microphone.isOpen) microphone.stream() else null
        val timer = Handler(Looper.getMainLooper())
        var before = "" // The finished parts, before the last pause.
        var firm = ""
        var live = "" // Everything, with the words that may still change.
        var finished = false

        fun heard() = if (live.isBlank() || inCall()) Silence else Words(live, sure = (before + firm).isNotBlank())
        try {
            return withTimeoutOrNull(MAX_TIME) {
                suspendCancellableCoroutine { done ->
                    fun end(h: Heard) {
                        if (done.isActive) done.resume(h)
                    }

                    /** Words that disappear again were heard, but not clearly. They stay in [live]. */
                    fun update(maybe: String) {
                        val all = "$before $firm $maybe".trim().replace(Regex("\\s+"), " ")
                        if (all.isEmpty() || all == live) return
                        live = all
                        onPartial(all)
                    }
                    endNow = { end(heard()) }
                    val timeIsUp = Runnable { end(heard()) }

                    fun endAfterPause() {
                        timer.removeCallbacks(timeIsUp)
                        // "Para" may still become "para a Maria".
                        timer.postDelayed(timeIsUp, if (saysStop(live) && saysStopNow(live)) 800 else PAUSE)
                    }
                    // When a call starts, what the person says is for someone else.
                    timer.post(object : Runnable {
                        override fun run() {
                            if (inCall()) end(Silence) else timer.postDelayed(this, 500)
                        }
                    })
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onPartialResults(b: Bundle) {
                            hearsOurSound = hearsOurSound || sound != null
                            val old = live
                            firm = b.words(SpeechRecognizer.RESULTS_RECOGNITION)
                            update(b.words("android.speech.extra.UNSTABLE_TEXT"))
                            if (live != old) endAfterPause()
                        }

                        override fun onSegmentResults(b: Bundle) {
                            continuous = true
                            before = "$before ${b.words(SpeechRecognizer.RESULTS_RECOGNITION)}".trim()
                            firm = ""
                            update("")
                        }

                        override fun onEndOfSegmentedSession() = onResults(Bundle())

                        override fun onResults(b: Bundle) {
                            finished = true
                            b.words(SpeechRecognizer.RESULTS_RECOGNITION).takeIf { it.isNotEmpty() }?.let { firm = it }
                            update("")
                            end(heard())
                        }

                        override fun onError(code: Int) {
                            finished = true
                            val nothing = code == SpeechRecognizer.ERROR_NO_MATCH || code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                            end(if (nothing || live.isNotBlank()) heard() else Failed(code))
                        }

                        override fun onReadyForSpeech(b: Bundle?) {}

                        override fun onBeginningOfSpeech() {}

                        override fun onRmsChanged(db: Float) {}

                        override fun onBufferReceived(b: ByteArray?) {}

                        override fun onEndOfSpeech() {
                            // A recognizer that can't go on gives its words only when the sound ends.
                            if (!continuous && sound != null) timer.postDelayed({ if (!continuous) microphone.endStream() }, 1500)
                        }

                        override fun onEvent(type: Int, b: Bundle?) {}
                    })
                    recognizer.startListening(recognitionIntent().also { if (sound != null) hearFrom(sound, it) })
                }
            } ?: heard()
        } finally {
            endNow = {}
            timer.removeCallbacksAndMessages(null)
            if (!finished) {
                recognizer.cancel()
                cancelledAt = SystemClock.elapsedRealtime()
            }
            sound?.close()
        }
    }

    enum class SpeechPack { INSTALLED, DOWNLOADING, MISSING, UNKNOWN }

    /** Whether Portuguese can be recognized on the phone itself, without depending on Google's servers. */
    suspend fun speechPack(): SpeechPack {
        if (Build.VERSION.SDK_INT < 33 || !SpeechRecognizer.isRecognitionAvailable(context)) return SpeechPack.UNKNOWN
        val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        try {
            return withTimeoutOrNull(5000) {
                suspendCancellableCoroutine { done ->
                    recognizer.checkRecognitionSupport(
                        recognitionIntent(),
                        context.mainExecutor,
                        object : RecognitionSupportCallback {
                            override fun onSupportResult(s: RecognitionSupport) {
                                fun List<String>.hasPortuguese() = any { it.replace('_', '-').equals("pt-BR", ignoreCase = true) }
                                val pack = when {
                                    s.installedOnDeviceLanguages.hasPortuguese() -> SpeechPack.INSTALLED
                                    s.pendingOnDeviceLanguages.hasPortuguese() -> SpeechPack.DOWNLOADING
                                    s.supportedOnDeviceLanguages.hasPortuguese() -> SpeechPack.MISSING
                                    else -> SpeechPack.UNKNOWN
                                }
                                if (done.isActive) done.resume(pack)
                            }

                            override fun onError(error: Int) {
                                if (done.isActive) done.resume(SpeechPack.UNKNOWN)
                            }
                        },
                    )
                }
            } ?: SpeechPack.UNKNOWN
        } finally {
            recognizer.destroy()
        }
    }

    /** Android may first ask the person to agree to the download. */
    fun downloadSpeechPack() {
        if (Build.VERSION.SDK_INT < 33) return
        SpeechRecognizer.createSpeechRecognizer(context).triggerModelDownload(recognitionIntent())
    }

    private fun hearFrom(sound: ParcelFileDescriptor, intent: Intent) {
        if (Build.VERSION.SDK_INT < 33) return
        intent.putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, sound)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, Microphone.RATE)
            .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    private fun recognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pt-BR")
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        // Many of the people using this pause in the middle of a sentence.
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE.toInt())
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, PAUSE.toInt())

    private fun Bundle.words(key: String) = getStringArrayList(key)?.firstOrNull()?.trim().orEmpty()

    fun close() {
        speaking.values.forEach { it.complete(Unit) }
        closeMicrophone()
        chime?.release()
        tts.shutdown()
    }

    private companion object {
        /** How long the person may think in the middle of a request. */
        const val PAUSE = 2000L
        const val MAX_TIME = 120_000L
    }
}
