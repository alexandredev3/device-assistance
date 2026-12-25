package app.ajuda

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Notices when the microphone still seems to work but gives only zeros, because even a silent room has a little noise.
 * The emulator's microphone does this after each time its loudspeaker stops. Some phones may give zeros on purpose when
 * nobody speaks, so this waits longer after each restart that didn't help.
 */
class DeadMicrophone {
    private var zeros = 0
    private var patience = SHORTEST

    /** How many chunks came since the restart. Null once there was sound. */
    private var sinceRestart: Int? = null

    /** Whether to restart it now. Takes the next [n] bytes, a tenth of a second. */
    fun isDead(chunk: ByteArray, n: Int): Boolean {
        val soFar = sinceRestart?.plus(1)
        sinceRestart = soFar
        if ((0 until n).any { chunk[it] != 0.toByte() }) {
            if (soFar != null && soFar <= SHORTEST) patience = SHORTEST
            sinceRestart = null
            zeros = 0
            return false
        }
        if (++zeros < patience) return false
        zeros = 0
        sinceRestart = 0
        patience = minOf(patience * 2, LONGEST)
        return true
    }

    private companion object {
        const val SHORTEST = 4
        const val LONGEST = 300
    }
}

/**
 * Keeps the microphone open during a whole conversation and hands its sound to the speech recognizer, which
 * only takes one sentence at a time. This way nothing is lost between sentences, and phones that beep each
 * time a recognizer opens the microphone stay quiet. Recognizers accept this from Android 13 on.
 */
class Microphone {
    /** Test builds put recordings here, to be heard together instead of the real sound: raw 16-bit mono at 16 kHz. */
    val recordings = CopyOnWriteArrayList<InputStream>()

    private var record: AudioRecord? = null
    private var listener: LinkedBlockingQueue<ByteArray>? = null

    /** The last second and a half, in case the person starts to speak while the recognizer is being restarted. */
    private val recent = ArrayDeque<Pair<Long, ByteArray>>()

    val isOpen get() = record != null

    @SuppressLint("MissingPermission") // Without the permission it fails, which is handled.
    fun open(): Boolean {
        if (isOpen) return true
        if (Build.VERSION.SDK_INT < 33) return false
        // Helps to hear the person while the app itself is speaking. Phones only have to offer it for the kind of sound that calls use.
        val cancelsEcho = AcousticEchoCanceler.isAvailable()
        val r = try {
            AudioRecord.Builder()
                .setAudioSource(
                    if (cancelsEcho) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                )
                // Otherwise that would silence other apps that record, such as WhatsApp for a voice message.
                .setPrivacySensitive(false)
                .setAudioFormat(
                    AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(),
                )
                .setBufferSizeInBytes(CHUNK * 10)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the microphone", e)
            return false
        }
        if (cancelsEcho) AcousticEchoCanceler.create(r.audioSessionId)?.enabled = true
        r.startRecording()
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            r.release()
            return false
        }
        record = r
        thread(name = "microphone") { readFrom(r) }
        return true
    }

    @Synchronized
    fun close() {
        record?.stop()
        record = null
        recent.clear()
        detach()
    }

    /** Drops what was heard before [time], such as the app's own voice. */
    @Synchronized
    fun forget(time: Long) {
        while (recent.isNotEmpty() && recent.first().first < time) recent.removeFirst()
    }

    /** The sound from now on, for one recognizer. Close it when the recognizer is done. */
    @Synchronized
    fun stream(): ParcelFileDescriptor {
        detach()
        val (output, input) = ParcelFileDescriptor.createPipe()
        // Recognizers miss a short word, such as "não", if the sound begins right with it.
        val queue = LinkedBlockingQueue(List(5) { ByteArray(CHUNK) } + recent.map { it.second })
        listener = queue
        thread(name = "microphone-stream") {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(input).use { out ->
                    while (true) out.write(queue.take().takeIf { it.isNotEmpty() } ?: break)
                }
            } catch (_: IOException) {
                // The recognizer has heard enough.
            }
        }
        return output
    }

    /** Tells the recognizer that there is no more sound. */
    @Synchronized
    fun endStream() = detach()

    private fun detach() {
        listener?.put(END)
        listener = null
    }

    private fun readFrom(r: AudioRecord) {
        val watch = DeadMicrophone()
        while (true) {
            val chunk = ByteArray(CHUNK)
            val n = r.read(chunk, 0, CHUNK)
            if (n <= 0) break
            // Android also gives only zeros while another app has the microphone, such as for a voice message.
            if (watch.isDead(chunk, n) && r.activeRecordingConfiguration?.isClientSilenced != true) restart(r)
            if (recordings.isNotEmpty()) play(chunk, n)
            synchronized(this) {
                if (record !== r) return@synchronized
                val sound = chunk.copyOf(n)
                recent.addLast(SystemClock.elapsedRealtime() to sound)
                if (recent.size > 15) recent.removeFirst()
                listener?.put(sound)
            }
        }
        // Android may also take the microphone away.
        synchronized(this) { if (record === r) close() }
        r.release()
    }

    @Synchronized
    private fun restart(r: AudioRecord) {
        if (record !== r) return
        Log.w(TAG, "The microphone went dead, so it is started again")
        r.stop()
        r.startRecording()
    }

    private fun play(chunk: ByteArray, n: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        val sum = IntArray(n / 2)
        for (r in recordings) {
            val part = ByteArray(n)
            if (r.readNBytes(part, 0, n) < n) recordings.remove(r)
            ByteBuffer.wrap(part).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { for (i in sum.indices) sum[i] += it[i].toInt() }
        }
        val out = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
        for (s in sum) out.putShort(s.coerceIn(-32768, 32767).toShort())
    }

    companion object {
        const val RATE = 16000

        /** A tenth of a second. */
        private const val CHUNK = RATE * 2 / 10
        private val END = ByteArray(0)
        private const val TAG = "Ajuda"
    }
}
