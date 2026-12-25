package app.ajuda

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import java.io.File

/**
 * Test builds only, and only from a computer with USB debugging:
 *
 * A typed request: adb shell am broadcast -a app.ajuda.ASK -p app.ajuda --es text "'aumenta a letra'"
 *
 * A recording to be heard right now instead of the microphone, or once it opens, from the app's own files folder.
 * Several can be heard at the same time:
 * adb shell am broadcast -a app.ajuda.ASK -p app.ajuda --es recording pergunta.pcm
 *
 * Let the microphone hear the app's own voice too, at half its strength, or 0 to turn that off:
 * adb shell am broadcast -a app.ajuda.ASK -p app.ajuda --ef echo 0.5
 *
 * A few seconds in the sound mode of a WhatsApp call: adb shell am broadcast -a app.ajuda.ASK -p app.ajuda --ei mode 3
 *
 * What the AI would see right now, printed as the result: adb shell am broadcast -a app.ajuda.ASK -p app.ajuda --ez screen true
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val service = AjudaService.running ?: return
        if (!Consent.given(context)) return
        if (intent.getBooleanExtra("screen", false)) resultData = service.reader.read().text
        intent.getStringExtra("recording")?.let {
            service.voice.microphone.recordings.add(File(context.filesDir, it).inputStream().buffered())
        }
        if (intent.hasExtra("echo")) {
            val loudness = intent.getFloatExtra("echo", 0f)
            service.voice.echoTest = if (loudness > 0) Loudspeaker(service, service.voice, loudness)::prepare else null
        }
        if (intent.hasExtra("mode")) context.getSystemService(AudioManager::class.java).mode = intent.getIntExtra("mode", 0)
        intent.getStringExtra("text")?.let { service.assistant.request(it) }
    }
}
