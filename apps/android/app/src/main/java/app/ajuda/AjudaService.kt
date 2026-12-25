package app.ajuda

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Runs for as long as the person keeps "Ajuda" turned on in the accessibility settings. */
class AjudaService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var panel: Panel
    lateinit var voice: Voice
        private set
    private lateinit var phone: PhoneActions
    lateinit var reader: ScreenReader
        private set
    lateinit var assistant: Assistant
        private set

    private val lockWatcher = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                assistant.stop(say = "")
                panel.hideAll()
            } else {
                refresh()
            }
        }
    }

    override fun onServiceConnected() {
        panel = Panel(this)
        voice = Voice(this)
        phone = PhoneActions(this, panel)
        reader = ScreenReader(this)
        assistant = Assistant(this, scope, panel, voice, reader, phone)
        panel.onTalk = { assistant.talk() }
        panel.onStop = { assistant.stop() }
        registerReceiver(lockWatcher, IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_USER_PRESENT) })
        running = this
        refresh()
    }

    /** Shows the microphone button only once the owner has agreed, and never on the lock screen. */
    fun refresh() {
        val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!Consent.given(this) || locked) {
            assistant.stop(say = "")
            panel.hideAll()
        } else if (!assistant.isActive) {
            panel.showIdle()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.packageName != packageName) phone.screenChanged()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        running = null
        unregisterReceiver(lockWatcher)
        scope.cancel()
        panel.hideAll()
        voice.close()
        return false
    }

    companion object {
        /** The connected service, if it is turned on. */
        var running: AjudaService? = null
            private set
    }
}

/** The phone's owner agrees before anything works, not only the person who sets it up. */
object Consent {
    private fun prefs(c: Context) = c.getSharedPreferences("ajuda", Context.MODE_PRIVATE)

    fun given(c: Context) = prefs(c).getBoolean("consent", false)

    fun set(c: Context, value: Boolean) = prefs(c).edit().putBoolean("consent", value).apply()
}
