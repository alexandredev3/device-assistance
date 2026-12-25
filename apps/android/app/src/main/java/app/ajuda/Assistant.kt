package app.ajuda

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.speech.SpeechRecognizer
import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Holds a conversation: hears a request, performs the AI's actions one by one until it's done, and takes the next one.
 * What the person says in the meantime waits its turn.
 * It goes on until the person says "parar", presses PARAR, locks the phone, or asks for nothing for a few minutes.
 * During a call it lets go of the microphone and waits.
 */
class Assistant(
    private val context: Context,
    private val scope: CoroutineScope,
    private val panel: Panel,
    private val voice: Voice,
    private val reader: ScreenReader,
    private val phone: PhoneActions,
) {
    private var job: Job? = null
    private var screen = Screen(SafetyGate.App("", ""), "", emptyList(), null)

    /** The last text typed in this task, to read it back before sending. */
    private var typed: String? = null
    private var previous: Previous? = null
    private val ears = Ears(voice, onStop = { stop() })
    private var hearing: Job? = null
    private var conversing = false

    /** Whether the app is waiting for the next request. */
    private var idle = false

    /** Whether a phone that rings interrupts, and not only a call. It lets the person answer without the app touching the screen meanwhile. */
    private var ringingInterrupts = false

    /** The last call that interrupted something. */
    private var call = Call(cameIn = false, millis = 0)

    val isActive get() = job?.isActive == true

    private class Previous(val request: String, val message: String, val at: Long)

    /** [cameIn] is false when the person, or a task, made the call. */
    private class Call(val cameIn: Boolean, val millis: Long)

    /** One press opens the microphone for the whole conversation. */
    fun talk() = launch {
        conversing = true
        if (voice.inCall()) {
            panel.showWorking("Você está em uma ligação. Eu volto a ouvir quando ela terminar.")
            delay(5000)
        } else {
            openEars()
            show("Pode falar.")
        }
        converse()
    }

    /** For testing without a microphone. */
    fun request(text: String) = launch {
        perform(text)
        delay(2500)
    }

    fun stop(say: String = "Parei. Quando precisar, aperte o microfone.") {
        if (!isActive) return
        job?.cancel()
        voice.quiet()
        panel.showIdle()
        if (say.isNotEmpty()) scope.launch { voice.start(say) }
    }

    private fun launch(work: suspend () -> Unit) {
        if (isActive || isLocked()) return
        job = scope.launch {
            ears.clear()
            val updating = launch {
                while (true) {
                    // Makes room for the incoming call.
                    panel.setLow(voice.ringing())
                    panel.showHeard(if (idle) "" else ears.pending)
                    delay(200)
                }
            }
            try {
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                explain(e)
                delay(1500)
            } finally {
                updating.cancel()
                conversing = false
                hearing?.cancel()
                voice.closeMicrophone()
            }
            panel.showIdle()
        }
    }

    private fun openEars() {
        voice.microphone.open()
        hearing = scope.launch { ears.run() }
    }

    private suspend fun explain(e: Exception) {
        Log.e(TAG, "Task failed", e)
        show(if (e is IOException) NO_CONNECTION else "Desculpe, deu um problema. Tente de novo.")
    }

    /** Someone who picks up the locked phone must not be able to use it by voice. */
    private fun isLocked() = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private suspend fun converse() {
        var message = ""
        var reminded = false
        var askedAgain = false
        // Neither silence nor words that weren't meant for the app count as use.
        var lastUse = SystemClock.elapsedRealtime()
        while (true) {
            if (ears.failures >= 3) {
                Log.w(TAG, "Speech recognition error ${ears.lastFailure}")
                val offline =
                    ears.lastFailure == SpeechRecognizer.ERROR_NETWORK || ears.lastFailure == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                return show(
                    if (offline) NO_CONNECTION else "Não consegui usar o microfone. Peça para quem configurou o celular olhar isso.",
                )
            }
            val left = lastUse + UNUSED_LIMIT - SystemClock.elapsedRealtime()
            if (left <= 0) {
                Log.d(TAG, "Not used for a while")
                hearing?.cancelAndJoin()
                voice.closeMicrophone()
                return show("Fechei o microfone. Quando precisar, aperte o botão azul.")
            }
            val request = unlessCalled {
                // When the time is up, someone may be in the middle of a request. A conversation in the room would just go on.
                withTimeoutOrNull(left + LAST_WORDS) { nextRequest(message, if (reminded) left else TIME_TO_ANSWER) } ?: ""
            }
            message = ""
            if (request == null) {
                message = CALL_OVER
                show(message)
                reminded = true
                lastUse = SystemClock.elapsedRealtime()
            } else if (request.isNotEmpty()) {
                reminded = true
                askedAgain = false
                message = try {
                    perform(request)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    explain(e)
                    ""
                }
                if (message.isNotEmpty()) lastUse = SystemClock.elapsedRealtime()
            } else if ((ears.missedSomething() && !askedAgain) || !reminded) {
                // Only once, because it may have been the app's own voice after all.
                askedAgain = true
                reminded = true
                show("Não ouvi bem. Pode repetir?")
            }
        }
    }

    /**
     * What the person has said during the last task, or says now. The last [message] stays for someone who reads slowly,
     * then gets out of the way.
     */
    private suspend fun nextRequest(message: String, patience: Long): String = coroutineScope {
        Log.d(TAG, "Listening")
        val start = SystemClock.elapsedRealtime()
        idle = true
        val showing = launch {
            while (true) {
                when {
                    ears.live.isNotEmpty() -> panel.showWorking("“${ears.live}”")
                    message.isNotEmpty() && SystemClock.elapsedRealtime() < start + 6000 -> panel.showWorking("$message\n\nEstou ouvindo…")
                    else -> panel.showListening(if (voice.othersPlaying()) "Diga “Ajuda”" else "Ouvindo")
                }
                delay(200)
            }
        }
        try {
            ears.request(patience)
        } finally {
            idle = false
            showing.cancel()
        }
    }

    /**
     * Does [work], unless a call starts before it is done: what the person says is then for someone else, and the app
     * must not talk or touch the screen. In that case this drops [work], waits until the call is over and returns null.
     */
    private suspend fun <T : Any> unlessCalled(work: suspend () -> T): T? {
        val result = if (voice.inCall()) {
            null
        } else {
            coroutineScope {
                val working = async { work() }
                val calling = async { while (!voice.inCall() && !(ringingInterrupts && voice.ringing())) delay(200) }
                select<T?> {
                    working.onAwait { it }
                    calling.onAwait { null }
                }.also {
                    working.cancel()
                    calling.cancel()
                }
            }
        }
        if (result == null) waitOutCall()
        return result
    }

    /** Lets go of the microphone and gets out of the way until the call is over. */
    private suspend fun waitOutCall() {
        Log.d(TAG, "Call started")
        hearing?.cancelAndJoin()
        voice.quiet()
        voice.closeMicrophone()
        val start = SystemClock.elapsedRealtime()
        val cameIn = ringingInterrupts && voice.ringing()
        // Between ringing and talking, or between two calls, there can be a moment that looks like the end.
        var calm = 0
        while (calm < 5) {
            val rings = voice.ringing()
            calm = if (rings || voice.inCall()) 0 else calm + 1
            panel.showListening(if (rings) "Tocando" else "Em ligação")
            delay(200)
        }
        call = Call(cameIn, SystemClock.elapsedRealtime() - start)
        Log.d(TAG, "Call over")
        if (call.millis > LONGEST_PAUSE) ears.clear()
        if (!conversing) return
        // The phone app may take a moment to let go of it.
        if (!voice.microphone.open()) delay(1000)
        openEars()
    }

    /** Shows and says something, and waits until it has been said. */
    private suspend fun show(text: String) {
        panel.showWorking(text)
        voice.say(text)
    }

    /** Returns the answer that was given, or nothing if the words were not meant for the app. */
    private suspend fun perform(request: String): String {
        typed = null
        // If it was already ringing, the request may be to answer it.
        ringingInterrupts = !voice.ringing()
        panel.showWorking("Você pediu: “$request”")
        voice.chime()
        ears.busy = true
        val server = ServerClient()
        val cancelTask = { scope.launch { runCatching { server.cancel() } } }
        try {
            look()
            val recent = previous?.takeIf { System.currentTimeMillis() - it.at < 5 * 60_000 }
            var result: Result? = null
            while (true) {
                val last = result
                val (action, called) = next {
                    if (last != null) {
                        server.report(last.text, last.image)
                    } else {
                        server.start(request, screen.text, phone.installedApps().map { it.name }, recent?.let { it.request to it.message })
                    }
                }
                if (action.tool == "finish") {
                    val message = action.input.optString("message")
                    if (message.isBlank()) return ""
                    previous = Previous(request, message, System.currentTimeMillis())
                    return tell(message, called)
                }
                result = if (called) null else unlessCalled { run(action) }
                if (result == null) {
                    if (call.millis > LONGEST_PAUSE) {
                        cancelTask()
                        val message = if (call.cameIn) {
                            "Parei o que eu estava fazendo, porque a ligação foi longa. Se ainda quiser, peça de novo."
                        } else {
                            CALL_OVER
                        }
                        show(message)
                        return message
                    }
                    result = afterCall()
                }
            }
        } catch (e: CancellationException) {
            cancelTask()
            throw e
        } finally {
            ringingInterrupts = false
            ears.busy = false
        }
    }

    /** The AI's next action, and whether a call came while the AI was thinking. The action is then out of date. */
    private suspend fun next(ask: suspend () -> ServerClient.Action): Pair<ServerClient.Action, Boolean> = coroutineScope {
        val answer = async { runCatching { ask() } }
        var called = false
        while (unlessCalled { answer.join() } == null) called = true
        answer.await().getOrThrow() to called
    }

    /** Gives the final [message], after a call if one gets in the way. Returns what was said in the end. */
    private suspend fun tell(message: String, called: Boolean): String {
        var missed = called || unlessCalled { show(message) } == null
        while (missed) {
            // It was probably about the call itself, such as "estou ligando para a Maria".
            if (!call.cameIn) return CALL_OVER.also { show(it) }
            missed = unlessCalled { show(message) } == null
        }
        return message
    }

    /** What to tell the AI instead of the result of the action that a call interrupted. */
    private suspend fun afterCall(): Result {
        // After a call that the person asked for, there may be nothing left to do.
        if (call.cameIn) show("Vou continuar o que você pediu.") else panel.showWorking("Um momento…")
        look()
        val what = if (call.cameIn) {
            "INTERRUPTED: someone called the person, and that is over now. It had nothing to do with this task. " +
                "Your last action may not have been done, so look at the screen and go on from there."
        } else {
            "A phone call was made or answered during this action, and it is over now. " +
                "If that is what the person asked for, it is done: don't call again. Otherwise look at the screen and go on from there."
        }
        return Result("$what\nCurrent screen:\n<screen>\n${screen.text}\n</screen>")
    }

    private suspend fun look() {
        screen = withContext(Dispatchers.Default) { reader.read() }
    }

    private class Result(val text: String, val image: String? = null)

    private suspend fun run(action: ServerClient.Action): Result {
        val input = action.input
        input.optString("narration").takeIf { it.isNotBlank() }?.let {
            panel.showWorking(it)
            voice.start(it)
        }
        when (action.tool) {
            "ask_user" -> return Result(askUser(input.optString("question")))

            "screenshot" -> {
                if (SafetyGate.isOffLimits(screen.app)) return Result("BLOCKED: this app is hidden from you.")
                return phone.screenshot()?.let { Result("The current screen:", it) }
                    ?: Result("The phone doesn't allow a picture of this screen.")
            }
        }
        val outcome = act(action)
        phone.settle()
        look()
        return Result("$outcome\nCurrent screen:\n<screen>\n${screen.text}\n</screen>")
    }

    /** Runs one action and describes in English, for the AI, what happened. */
    private suspend fun act(action: ServerClient.Action): String {
        val input = action.input
        return when (action.tool) {
            "tap" -> onElement(input.getInt("id"), check = { SafetyGate.checkTap(screen.app, it.target, input.optBoolean("risky")) }) {
                phone.tap(it, input.optBoolean("long"))
            }

            "type_text" -> {
                val text = input.getString("text")
                val submit = input.optBoolean("submit")
                onElement(input.getInt("id"), check = { SafetyGate.checkType(screen.app, it.target, text, submit) }, saying = text) {
                    val ok = phone.type(it, text)
                    if (ok) typed = text
                    if (ok && submit) {
                        delay(300)
                        phone.pressEnter(it)
                    } else {
                        ok
                    }
                }
            }

            "set_slider" -> onElement(input.getInt("id"), check = { SafetyGate.checkTap(screen.app, it.target) }) {
                phone.setSlider(it, input.getInt("percent"))
            }

            "scroll" -> {
                val e = if (input.has("id")) screen.find(input.getInt("id")) ?: return GONE else null
                if (phone.scroll(screen, e, input.getString("direction"))) "OK." else "Nothing more to see in that direction."
            }

            "swipe" -> done(phone.swipe(input.getString("direction")))

            "press" -> done(phone.press(input.getString("button")))

            "open_app" -> open(input.getString("name"))

            "tap_point" -> tapPoint(input.getInt("x"), input.getInt("y"), input.getString("target"))

            "wait" -> {
                delay(input.getInt("seconds").coerceIn(1, 10) * 1000L)
                "OK."
            }

            else -> "ERROR: this phone doesn't know the action ${action.tool}."
        }
    }

    private suspend fun onElement(
        id: Int,
        check: (Element) -> SafetyGate.Verdict,
        saying: String? = typed,
        perform: suspend (Element) -> Boolean,
    ): String {
        val old = screen.find(id) ?: return GONE
        val e = reader.recheck(old) ?: return GONE
        if (!e.node.isEnabled) return "That element is disabled right now."
        refusal(check(e), saying)?.let { return it }
        // The screen may have changed while the person was thinking about the answer.
        val still = reader.recheck(e) ?: return GONE
        return done(perform(still))
    }

    private suspend fun tapPoint(x: Int, y: Int, described: String): String {
        val m = context.resources.displayMetrics
        val (px, py) = x * m.widthPixels / 1000 to y * m.heightPixels / 1000
        val known = screen.at(px, py)
        if (known != null) {
            return onElement(known.id, check = { SafetyGate.checkTap(screen.app, it.target) }) { phone.tapAt(px, py) }
        }
        refusal(SafetyGate.checkUnknownTap(screen.app, described), typed)?.let { return it }
        return done(phone.tapAt(px, py))
    }

    private fun open(name: String): String {
        val apps = phone.installedApps()
        val wanted = SafetyGate.plain(name)
        val app = apps.find { SafetyGate.plain(it.name) == wanted }
            ?: apps.filter {
                SafetyGate.plain(it.name).contains(wanted)
            }.let { it.singleOrNull() ?: return "No single app is called \"$name\". Similar: ${it.joinToString { a -> a.name }}" }
        (SafetyGate.checkOpen(app) as? SafetyGate.Block)?.let { return "BLOCKED: ${it.reason}" }
        return done(phone.open(app))
    }

    private fun done(ok: Boolean) = if (ok) "OK." else "The phone didn't accept that action."

    /** Null if the action may run. Otherwise, what to tell the AI. */
    private suspend fun refusal(verdict: SafetyGate.Verdict, saying: String?): String? = when (verdict) {
        SafetyGate.Allow -> null

        is SafetyGate.Block -> "BLOCKED: ${verdict.reason}"

        is SafetyGate.Ask -> {
            // Built only from what is really on the screen, so the AI can't describe it as something else.
            val question = buildString {
                if (!saying.isNullOrBlank()) append("O texto é: “").append(saying).append("”. ")
                // "Sim" comes first, so that the app's own voice can't be mistaken for the answer at the end.
                append("Diga sim ou não: posso ").append(verdict.what)
                if (screen.app.name.isNotEmpty()) append(", em ").append(screen.app.name)
                screen.heading?.let { append(", na tela “").append(it).append("”") }
                append("?")
            }
            if (confirm(question)) null else "The person said NO. Do not do this another way."
        }
    }

    /** True only for a clear yes, spoken or tapped. */
    private suspend fun confirm(question: String): Boolean = coroutineScope {
        val tapped = CompletableDeferred<Boolean>()
        panel.showQuestion(question) { tapped.complete(it) }
        val spoken = async {
            ask(question) ?: ask("Não entendi. Me diga, sim ou não: posso fazer isso?") ?: run {
                // Leave the buttons there for someone who can't answer by voice.
                delay(30_000)
                false
            }
        }
        val answer = select {
            tapped.onAwait { it }
            spoken.onAwait { it }
        }
        spoken.cancel()
        voice.quiet()
        panel.showWorking(if (answer) "Certo." else "Tudo bem, não vou fazer.")
        answer
    }

    /** Asks for a yes or no, which may already come while the app is still talking. Null if there was no clear answer. */
    private suspend fun ask(question: String): Boolean? = answering {
        val since = ears.startQuestion()
        voice.say(question)
        val asked = SystemClock.elapsedRealtime()
        Log.d(TAG, "Listening for the answer")
        var answer: Boolean? = null
        while (true) {
            val heard = ears.answer(since, asked + TIME_TO_ANSWER - SystemClock.elapsedRealtime()) ?: break
            answer = parseYesNo(heard.text)
            // A doubtful no is enough, but a doubtful yes is not, and neither is one in the middle of the app's voice or of other words.
            if (answer == true && (!heard.sure || heard.mixed || (heard.began < asked && heard.text.split(' ').size > 3))) answer = null
            if (answer != null || !heard.mixed) break
        }
        answer
    }

    /** The first word of an answer can be "para", such as "para a Maria". */
    private suspend fun <T> answering(work: suspend () -> T): T {
        val busy = ears.busy
        ears.busy = false
        try {
            return work()
        } finally {
            ears.busy = busy
        }
    }

    private suspend fun askUser(question: String): String = answering {
        repeat(2) {
            val since = ears.startQuestion()
            show(question)
            Log.d(TAG, "Listening for the answer")
            panel.showWorking("$question\n\nEstou ouvindo…")
            ears.answer(since, TIME_TO_ANSWER)?.let { return@answering "The person answered: \"${it.text}\"" }
        }
        "The person didn't answer."
    }

    private companion object {
        const val TAG = "Ajuda"
        const val TIME_TO_ANSWER = 10_000L

        /** After this time without a request, the microphone closes by itself. */
        const val UNUSED_LIMIT = 3 * 60_000L

        /** A little longer for a request that started just before that. */
        const val LAST_WORDS = 20_000L

        /** After a longer call, the person has probably moved on. The server must wait longer than this. */
        const val LONGEST_PAUSE = 10 * 60_000L
        const val CALL_OVER = "A ligação terminou. Pode falar."
        const val NO_CONNECTION = "Não consegui me conectar. Verifique a internet e tente de novo."
        const val GONE = "That element isn't on the screen anymore. Look at the current screen."
    }
}
