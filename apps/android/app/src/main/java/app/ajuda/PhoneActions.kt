package app.ajuda

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
import android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/** Touches the phone. Nothing here decides whether an action is allowed: SafetyGate does, before this runs. */
class PhoneActions(private val service: AccessibilityService, private val panel: Panel) {

    @Volatile private var lastChange = 0L

    /** Called for every change on the screen, so that [settle] knows when things stop moving. */
    fun screenChanged() {
        lastChange = System.currentTimeMillis()
    }

    /** Waits for animations and loading to calm down, but never more than a few seconds. */
    suspend fun settle() {
        val start = System.currentTimeMillis()
        delay(300)
        while (true) {
            val now = System.currentTimeMillis()
            if (now - lastChange > 350 || now - start > 3000) return
            delay(50)
        }
    }

    suspend fun tap(e: Element, long: Boolean): Boolean {
        val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        if (e.node.performAction(action)) return true
        return tapAt(e.bounds.centerX(), e.bounds.centerY(), long)
    }

    suspend fun tapAt(x: Int, y: Int, long: Boolean = false): Boolean =
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, if (long) 800 else 60)

    fun type(e: Element, text: String): Boolean {
        e.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        e.node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return e.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun pressEnter(e: Element): Boolean {
        e.node.refresh()
        return e.node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
    }

    /** Scrolls [e], or else the largest area that can move that way. */
    fun scroll(screen: Screen, e: Element?, direction: String): Boolean {
        val (exact, general) = when (direction) {
            "down" -> AccessibilityAction.ACTION_SCROLL_DOWN to AccessibilityAction.ACTION_SCROLL_FORWARD
            "up" -> AccessibilityAction.ACTION_SCROLL_UP to AccessibilityAction.ACTION_SCROLL_BACKWARD
            "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT to AccessibilityAction.ACTION_SCROLL_FORWARD
            else -> AccessibilityAction.ACTION_SCROLL_LEFT to AccessibilityAction.ACTION_SCROLL_BACKWARD
        }
        val candidates = if (e != null) {
            listOf(e)
        } else {
            screen.elements.filter { it.node.isScrollable }
                .sortedByDescending { it.bounds.width().toLong() * it.bounds.height() }
        }
        for (action in listOf(exact, general)) {
            for (c in candidates) {
                if (c.node.actionList.any { it.id == action.id } && c.node.performAction(action.id)) return true
            }
        }
        return false
    }

    suspend fun swipe(direction: String): Boolean {
        val m = service.resources.displayMetrics
        val (w, h) = m.widthPixels.toFloat() to m.heightPixels.toFloat()
        val path = Path()
        when (direction) {
            "left" -> {
                path.moveTo(w * 0.85f, h * 0.5f)
                path.lineTo(w * 0.15f, h * 0.5f)
            }

            "right" -> {
                path.moveTo(w * 0.15f, h * 0.5f)
                path.lineTo(w * 0.85f, h * 0.5f)
            }

            "up" -> {
                path.moveTo(w * 0.5f, h * 0.75f)
                path.lineTo(w * 0.5f, h * 0.3f)
            }

            else -> {
                path.moveTo(w * 0.5f, h * 0.3f)
                path.lineTo(w * 0.5f, h * 0.75f)
            }
        }
        return gesture(path, 300)
    }

    fun setSlider(e: Element, percent: Int): Boolean {
        val range = e.node.rangeInfo ?: return false
        val value = range.min + (range.max - range.min) * percent.coerceIn(0, 100) / 100f
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }
        return e.node.performAction(android.R.id.accessibilityActionSetProgress, args)
    }

    fun press(button: String): Boolean = service.performGlobalAction(
        when (button) {
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> GLOBAL_ACTION_BACK
        },
    )

    /** Every app with an icon. */
    fun installedApps(): List<SafetyGate.App> {
        val pm = service.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { SafetyGate.App(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
            .filter { it.packageName != service.packageName }
            .distinct().sortedBy { it.name.lowercase() }
    }

    fun open(app: SafetyGate.App): Boolean {
        val intent = service.packageManager.getLaunchIntentForPackage(app.packageName) ?: return false
        service.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    /** A picture of the screen as Base64 JPEG, without this app's own panel. Null if the phone refuses. */
    suspend fun screenshot(): String? {
        panel.setHidden(true)
        try {
            delay(150)
            val result = suspendCancellableCoroutine<AccessibilityService.ScreenshotResult?> { done ->
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(r: AccessibilityService.ScreenshotResult) = done.resume(r)

                        override fun onFailure(errorCode: Int) = done.resume(null)
                    },
                )
            } ?: return null
            val full =
                result.hardwareBuffer.use { Bitmap.wrapHardwareBuffer(it, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false) }
                    ?: return null
            val scale = min(1f, 1200f / max(full.width, full.height))
            val small = Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
            val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 75, it) }
            return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally {
            panel.setHidden(false)
        }
    }

    private suspend fun gesture(path: Path, millis: Long): Boolean {
        // Otherwise a touch under the panel would press the panel's own buttons.
        panel.setTouchable(false)
        try {
            delay(50)
            return suspendCancellableCoroutine { done ->
                val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, millis)).build()
                val started = service.dispatchGesture(
                    g,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(d: GestureDescription) = done.resume(true)

                        override fun onCancelled(d: GestureDescription) = done.resume(false)
                    },
                    null,
                )
                if (!started) done.resume(false)
            }
        } finally {
            panel.setTouchable(true)
        }
    }
}
