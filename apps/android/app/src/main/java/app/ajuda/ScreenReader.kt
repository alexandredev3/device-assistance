package app.ajuda

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Something on the screen that can be touched. */
class Element(
    val id: Int,
    val node: AccessibilityNodeInfo,
    val target: SafetyGate.Target,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val bounds: Rect,
)

class Screen(
    val app: SafetyGate.App,
    /** The screen as the AI sees it. */
    val text: String,
    val elements: List<Element>,
    /** What is written at the top, such as the name of the person in a conversation. */
    val heading: String?,
) {
    fun find(id: Int) = elements.find { it.id == id }

    /** The smallest touchable thing at this position. */
    fun at(x: Int, y: Int) = elements.filter { !it.isScrollable && it.bounds.contains(x, y) }
        .minByOrNull { it.bounds.width().toLong() * it.bounds.height() }
}

/**
 * Turns the current screen into a short text list. Element numbers are never reused, so a number from
 * an older screen can't point at a different button on the new one.
 */
class ScreenReader(private val service: AccessibilityService) {
    private var lastId = 0

    fun read(): Screen {
        val windows = service.windows
        val window = windows.find { it.isFocused && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            ?: windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }.maxByOrNull { it.layer }
        val root = window?.root ?: return Screen(SafetyGate.App("", ""), "The screen can't be read right now.", emptyList(), null)
        val app = appOf(root.packageName?.toString().orEmpty())
        if (SafetyGate.isOffLimits(app)) {
            return Screen(
                app,
                "App: ${app.name}\nThe phone hides this app from you because it handles money or installs apps.",
                emptyList(),
                null,
            )
        }
        val scan = Scan(Rect().also { window.getBoundsInScreen(it) })
        scan.walk(root, covered = false)
        val keyboard = windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val text = buildString {
            append("App: ").append(app.name.ifEmpty { app.packageName })
            if (keyboard) append("\nThe keyboard is open.")
            scan.lines.take(MAX_LINES).forEach { append('\n').append(it) }
            if (scan.lines.size > MAX_LINES) append("\n(More elements not listed. Scroll or search.)")
        }
        return Screen(app, text, scan.elements, scan.heading)
    }

    /** Reads an element again just before touching it. Null if it's gone or has become something else. */
    fun recheck(e: Element): Element? {
        if (!e.node.refresh() || !e.node.isVisibleToUser) return null
        val now = describe(e.node, e.id)
        return now.takeIf { e.isEditable || it.target.title == e.target.title }
    }

    fun appOf(packageName: String): SafetyGate.App {
        val pm = service.packageManager
        val name = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString() }.getOrDefault("")
        return SafetyGate.App(packageName, name)
    }

    private inner class Scan(private val screen: Rect) {
        val lines = mutableListOf<String>()
        val elements = mutableListOf<Element>()
        var heading: String? = null

        /** [covered] means the texts here are already part of the label of a touchable parent. */
        fun walk(node: AccessibilityNodeInfo, covered: Boolean) {
            var childrenCovered = covered
            val own = ownText(node)
            when {
                // Keep looking inside: Google Messages wraps its visible text field in an "invisible" box.
                !node.isVisibleToUser -> {}

                isTouchable(node) && !(isHuge(node) && own.isEmpty()) -> {
                    val e = describe(node, ++lastId)
                    add(e, line(e))
                    childrenCovered = true
                }

                node.isScrollable -> {
                    val e = describe(node, ++lastId)
                    add(e, "[${e.id}] scrollable area")
                }

                !covered && own.isNotEmpty() -> {
                    lines += (if (node.isHeading) "heading " else "text ") + quote(own)
                    noteHeading(own, Rect().also { node.getBoundsInScreen(it) })
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, childrenCovered) }
        }

        private fun add(e: Element, line: String) {
            elements += e
            lines += line
            if (!e.isScrollable && !e.isEditable) noteHeading(e.target.title, e.bounds)
        }

        private fun noteHeading(text: String, bounds: Rect) {
            val top = bounds.top - screen.top < screen.height() / 7
            if (heading == null && top && text.isNotBlank() && SafetyGate.plain(text) !in BACK) heading = text.take(60)
        }

        /** Some apps make the whole screen touchable. Treating that as one button would hide what's in it. */
        private fun isHuge(node: AccessibilityNodeInfo): Boolean {
            val b = Rect().also { node.getBoundsInScreen(it) }
            return b.height() > screen.height() * 0.4 && b.width() > screen.width() * 0.6
        }
    }

    private fun describe(node: AccessibilityNodeInfo, id: Int): Element {
        val texts = mutableListOf<String>()
        if (node.isEditable) {
            listOf(node.contentDescription, node.hintText).forEach { it?.toString()?.trim()?.let(texts::add) }
        } else {
            texts += ownText(node)
            if (ownText(node).isEmpty()) collect(node, texts)
        }
        val label = texts.filter { it.isNotBlank() }.distinct()
        val kind = node.className?.toString().orEmpty().substringAfterLast('.')
        return Element(
            id = id,
            node = node,
            target = SafetyGate.Target(
                title = label.firstOrNull().orEmpty(),
                label = label.joinToString(", "),
                viewId = node.viewIdResourceName?.substringAfter(":id/").orEmpty(),
                isPassword = node.isPassword,
                isButton = kind.contains("Button"),
            ),
            isEditable = node.isEditable,
            isScrollable = node.isScrollable && !isTouchable(node),
            bounds = Rect().also { node.getBoundsInScreen(it) },
        )
    }

    private fun line(e: Element): String {
        val n = e.node
        val kind = n.className?.toString().orEmpty().substringAfterLast('.')
        val range = n.rangeInfo
        val role = when {
            n.isPassword -> "password field"
            n.isEditable -> "text field"
            range != null && isSlider(n) -> "slider"
            kind.contains("Switch") || kind.contains("Toggle") -> "switch"
            kind.contains("CheckBox") -> "checkbox"
            kind.contains("RadioButton") -> "option"
            kind.contains("Button") -> "button"
            kind.contains("Image") -> "image"
            else -> "item"
        }
        return buildString {
            append("[${e.id}] $role ")
            append(if (e.target.label.isEmpty()) "without a name" else quote(e.target.label))
            if (e.target.label.isEmpty() && e.target.viewId.isNotEmpty()) append(" (technical name: ${e.target.viewId})")
            if (n.isEditable && !n.isPassword && !n.isShowingHintText &&
                !n.text.isNullOrEmpty()
            ) {
                append(" contains ").append(quote(n.text.toString()))
            }
            if (range != null && isSlider(n) && range.max > range.min) {
                append(" at ${((range.current - range.min) / (range.max - range.min) * 100).toInt()}%")
            }
            (if (n.isCheckable) n else findCheckable(n))?.let { append(if (isOn(it)) " (on)" else " (off)") }
            if (n.isSelected) append(" (selected)")
            if (!n.isEnabled) append(" (disabled)")
        }
    }

    private fun collect(node: AccessibilityNodeInfo, out: MutableList<String>) {
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (!c.isVisibleToUser || isTouchable(c)) continue
            ownText(c).takeIf { it.isNotEmpty() }?.let(out::add)
            collect(c, out)
        }
    }

    private fun findCheckable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            if (!c.isVisibleToUser || isTouchable(c)) continue
            if (c.isCheckable) return c
            findCheckable(c)?.let { return it }
        }
        return null
    }

    @Suppress("DEPRECATION") // getChecked() needs Android 16.
    private fun isOn(node: AccessibilityNodeInfo) = node.isChecked

    private fun ownText(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return ""
        return (node.contentDescription?.takeIf { it.isNotBlank() } ?: node.text ?: "").toString().trim()
    }

    private fun isTouchable(n: AccessibilityNodeInfo) = n.isClickable || n.isLongClickable || n.isEditable || isSlider(n)

    private fun isSlider(n: AccessibilityNodeInfo) =
        n.rangeInfo != null && n.actionList.any { it.id == android.R.id.accessibilityActionSetProgress }

    private fun quote(s: String): String {
        val oneLine = s.replace(Regex("\\s+"), " ")
        return "\"" + (if (oneLine.length <= MAX_TEXT) oneLine else oneLine.take(MAX_TEXT) + "…") + "\""
    }

    private companion object {
        const val MAX_LINES = 150
        const val MAX_TEXT = 300
        val BACK = setOf("voltar", "navegar para cima", "back", "fechar", "cancelar", "menu", "abrir menu de navegacao")
    }
}
