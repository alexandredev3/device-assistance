package app.ajuda

import android.content.Context
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred

/** Plays the app's own voice into its microphone, as a phone's loudspeaker does. [loudness] is 1 for the voice at full strength. */
class Loudspeaker(private val context: Context, private val voice: Voice, private val loudness: Float) {
    private val ready = CompletableDeferred<Unit>()
    private var done = CompletableDeferred<Unit>()
    private val tts: TextToSpeech = TextToSpeech(context) { ready.complete(Unit) }

    suspend fun prepare(text: String): () -> Unit {
        ready.await()
        tts.setLanguage(Locale.forLanguageTag("pt-BR"))
        tts.setSpeechRate(0.9f)
        done = CompletableDeferred()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}

            override fun onDone(id: String) {
                done.complete(Unit)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(id: String) {
                done.complete(Unit)
            }
        })
        val file = File(context.cacheDir, "echo.wav")
        tts.synthesizeToFile(text, null, file, "echo")
        done.await()
        val sound = at16kHz(file.readBytes())
        return { if (voice.microphone.isOpen) voice.microphone.recordings.add(Playing(sound)) }
    }

    private fun at16kHz(wav: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        val samples = (wav.size - 44) / 2
        val n = (samples.toLong() * Microphone.RATE / rate).toInt()
        val out = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            val at = i.toDouble() * rate / Microphone.RATE
            val k = at.toInt().coerceAtMost(samples - 2)
            val s = b.getShort(44 + k * 2) * (1 - (at - k)) + b.getShort(46 + k * 2) * (at - k)
            out.putShort((s * loudness).toInt().coerceIn(-32768, 32767).toShort())
        }
        return out.array()
    }

    /** Ends when the app stops talking, also if the microphone was closed in the meantime. */
    private inner class Playing(private val sound: ByteArray) : InputStream() {
        private var at = 0
        private val end = SystemClock.elapsedRealtime() + sound.size / (Microphone.RATE * 2 / 1000) + 500

        override fun read(): Int =
            if (at < sound.size && voice.isTalking && SystemClock.elapsedRealtime() < end) sound[at++].toInt() and 255 else -1
    }
}
