package app.ajuda

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * What the person sees on top of every app: a round blue microphone while it is closed, a red PARAR button in the
 * same place while it is open, and a panel with a large PARAR button while the assistant is working or answering.
 * Use from the main thread.
 */
class Panel(private val service: AccessibilityService) {
    var onTalk: () -> Unit = {}
    var onStop: () -> Unit = {}
    private var onAnswer: (Boolean) -> Unit = {}

    private val wm = service.getSystemService(WindowManager::class.java)
    private val density = service.resources.displayMetrics.density

    private fun dp(v: Int) = (v * density).toInt()

    private val mic = ImageButton(service).apply {
        setImageResource(R.drawable.ic_mic)
        contentDescription = "Falar com a Ajuda"
        background = rounded(BLUE, 100)
        elevation = dp(6).toFloat()
    }
    private val micParams = params(dp(76), dp(76)).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        x = dp(8)
    }

    private val state = label(18f)
    private val open = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = rounded(RED, 24).apply { setStroke(dp(3), Color.WHITE) }
        elevation = dp(6).toFloat()
        setPadding(dp(14), dp(12), dp(14), dp(12))
        addView(ImageView(service).apply { setImageResource(R.drawable.ic_mic) }, LinearLayout.LayoutParams(dp(40), dp(40)))
        addView(state, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        addView(label(22f).apply { text = "PARAR" }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
    }
    private val openParams = params(WRAP_CONTENT, WRAP_CONTENT, keepScreenOn = true).apply {
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        x = dp(8)
    }

    private val message = TextView(service).apply {
        textSize = 24f
        setTextColor(Color.BLACK)
        maxLines = 14
    }

    /** What the person said while the app was busy, so that they know it was heard. */
    private val heard = TextView(service).apply {
        textSize = 20f
        setTextColor(BLUE)
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 3
        visibility = View.GONE
    }
    private val yes = bigButton("SIM", GREEN) { onAnswer(true) }
    private val no = bigButton("NÃO", GRAY) { onAnswer(false) }
    private val answers = LinearLayout(service).apply {
        addView(yes, LinearLayout.LayoutParams(0, dp(68), 1f).apply { marginEnd = dp(12) })
        addView(no, LinearLayout.LayoutParams(0, dp(68), 1f))
    }
    private val stop = bigButton("PARAR", RED) { onStop() }
    private val box = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(Color.WHITE, 24).apply { setStroke(dp(4), BLUE) }
        elevation = dp(8).toFloat()
        setPadding(dp(18), dp(14), dp(18), dp(14))
        addView(message, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(heard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        addView(answers, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        addView(stop, LinearLayout.LayoutParams(MATCH_PARENT, dp(68)).apply { topMargin = dp(12) })
    }
    private val boxParams = params(MATCH_PARENT, WRAP_CONTENT, keepScreenOn = true).apply {
        gravity = Gravity.TOP
        horizontalMargin = 0.02f
        y = dp(32)
    }

    init {
        letMove(mic) { onTalk() }
        letMove(open) { onStop() }
    }

    fun showIdle() {
        remove(box)
        remove(open)
        add(mic, micParams)
    }

    /** The microphone is open, and the person can use the phone as usual. */
    fun showListening(text: String) {
        if (state.text != text) {
            state.text = text
            open.contentDescription = "$text. Toque para parar."
        }
        remove(mic)
        remove(box)
        add(open, openParams)
    }

    fun showWorking(text: String) {
        remove(mic)
        remove(open)
        if (message.text.toString() != text) message.text = text
        message.textSize = if (text.length > 180) 20f else 24f
        answers.visibility = View.GONE
        add(box, boxParams)
    }

    fun showHeard(text: String) {
        val line = if (text.isEmpty()) "" else "Ouvi: “$text”"
        if (heard.text.toString() == line) return
        heard.text = line
        heard.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
    }

    fun showQuestion(text: String, answer: (Boolean) -> Unit) {
        showWorking(text)
        onAnswer = answer
        answers.visibility = View.VISIBLE
    }

    fun hideAll() {
        remove(mic)
        remove(open)
        remove(box)
    }

    /** Moves the panel to the bottom, because Android shows an incoming call at the top. */
    fun setLow(low: Boolean) {
        val gravity = if (low) Gravity.BOTTOM else Gravity.TOP
        if (boxParams.gravity == gravity) return
        boxParams.gravity = gravity
        if (box.isAttachedToWindow) wm.updateViewLayout(box, boxParams)
    }

    /** Leaves the panel out of screenshots. */
    fun setHidden(hidden: Boolean) = update { it.alpha = if (hidden) 0f else 1f }

    /** Lets the assistant's own touches pass through the panel. */
    fun setTouchable(touchable: Boolean) = update {
        it.flags = if (touchable) it.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv() else it.flags or LayoutParams.FLAG_NOT_TOUCHABLE
    }

    private fun update(change: (LayoutParams) -> Unit) {
        for ((view, p) in listOf(mic to micParams, open to openParams, box to boxParams)) {
            change(p)
            if (view.isAttachedToWindow) wm.updateViewLayout(view, p)
        }
    }

    private fun add(v: View, p: LayoutParams) {
        if (v.parent == null) wm.addView(v, p)
    }

    private fun remove(v: View) {
        if (v.parent != null) wm.removeViewImmediate(v)
    }

    /** The side button can be dragged up and down when it covers something. */
    @Suppress("ClickableViewAccessibility") // A tap still goes through performClick.
    private fun letMove(button: View, onTap: () -> Unit) {
        var startY = 0
        var touchY = 0f
        var moved = false
        button.setOnClickListener { onTap() }
        button.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = micParams.y
                    touchY = e.rawY
                    moved = false
                }

                MotionEvent.ACTION_MOVE -> {
                    val by = (e.rawY - touchY).toInt()
                    // Shaky hands move a little while tapping.
                    if (abs(by) > dp(24)) moved = true
                    if (moved) update { if (it !== boxParams) it.y = startY + by }
                }

                MotionEvent.ACTION_UP -> if (!moved) button.performClick()
            }
            true
        }
    }

    private fun label(size: Float) = TextView(service).apply {
        textSize = size
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun bigButton(text: String, color: Int, onClick: () -> Unit) = Button(service).apply {
        this.text = text
        textSize = 24f
        setTextColor(Color.WHITE)
        background = rounded(color, 16)
        setOnClickListener { onClick() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun params(w: Int, h: Int, keepScreenOn: Boolean = false) = LayoutParams(
        w,
        h,
        LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or
            // Turning the screen off locks the phone, which closes the microphone.
            (if (keepScreenOn) LayoutParams.FLAG_KEEP_SCREEN_ON else 0),
        PixelFormat.TRANSLUCENT,
    )

    companion object {
        val BLUE = Color.rgb(11, 87, 208)
        val GREEN = Color.rgb(20, 108, 46)
        val RED = Color.rgb(179, 38, 30)
        val GRAY = Color.rgb(68, 71, 70)
    }
}
