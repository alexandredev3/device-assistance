package app.ajuda

import kotlin.math.abs
import kotlin.math.min

/** A word, and when it was said or recognized, in milliseconds. */
data class Word(val text: String, val at: Long)

/**
 * What the person said. [mixed] is whether the app's own voice was in the same sentence, which makes the rest less
 * certain: it may be a word of the app that was heard wrong. Not if it came [after] everything the app said.
 */
data class Cleaned(val text: String, val mixed: Boolean, val after: Boolean = false)

/** Follows a sentence while it is being recognized, and remembers when each word appeared. The recognizer often changes its mind. */
class Transcript {
    var words = emptyList<Word>()
        private set

    /** The sentence as it was before the recognizer took back its last words, although those had stood for a while. */
    private val withdrawn = ArrayList<List<Word>>()
    private var changed = 0L

    fun update(text: String, now: Long): List<Word> {
        val new = text.split(' ').filter { it.isNotEmpty() }
        val old = words
        val most = min(new.size, old.size)
        // Between the unchanged beginning and the unchanged end, words were added or written in another way.
        val start = (0 until most).takeWhile { new[it] == old[it].text }.size
        val end = (1..most - start).takeWhile { new[new.size - it] == old[old.size - it].text }.size
        if (new.size < old.size && start == new.size && now - changed >= 500) withdrawn += old
        changed = now
        words = new.mapIndexed { i, w ->
            when {
                i < start -> old[i]

                i >= new.size - end -> old[old.size - new.size + i]

                i < old.size - end -> Word(w, old[i].at)

                // It was heard no later than the word after it.
                else -> Word(w, if (end > 0) min(now, old[old.size - end].at) else now)
            }
        }
        return words
    }

    /**
     * What the person said over the app's [own] words. The recognizer may hear a request in the middle of the app's
     * voice and drop it in the end, when the app goes on talking. It counts anyway if there is nothing else.
     */
    fun withoutEcho(own: List<Word>): Cleaned {
        val said = withoutEcho(words, own)
        if (said.text.isNotEmpty()) return said
        return withdrawn.map { withoutEcho(it, own) }.lastOrNull { it.mixed && it.text.isNotEmpty() } ?: said
    }
}

/** How long after the app says a word the recognizer usually reports hearing it, and at the latest over a slow connection. */
private const val SOON = 2000L
private const val LATEST = 4000L
private const val EARLIEST = -500L

/** Fewer matching words in a row can be the person's: "O relógio está aberto." "Então fecha o relógio." */
private const val ENOUGH = 3

/** Someone who answers a question at once may repeat a few of its words, such as "para a Maria Silva". */
private const val ENOUGH_LATE = 5

/**
 * The microphone also hears the loudspeaker. This takes the app's [own] words out of what was [heard], by comparing
 * both the words and when they were said.
 */
fun withoutEcho(heard: List<Word>, own: List<Word>): Cleaned {
    fun all() = heard.joinToString(" ") { it.text }
    if (heard.isEmpty() || own.isEmpty()) return Cleaned(all(), mixed = false)
    val h = heard.map { SafetyGate.plain(it.text).replace(" ", "") }
    val o = own.map { SafetyGate.plain(it.text).replace(" ", "") }

    fun same(i: Int, j: Int) = heard[i].at - own[j].at in EARLIEST..LATEST && alike(h[i], o[j])

    // The longest common sequence, which prefers words that follow each other in both.
    val best = Array(h.size + 1) { IntArray(o.size + 1) }

    fun matched(i: Int, j: Int) = 4 + best[i + 1][j + 1] + (if (i + 1 < h.size && j + 1 < o.size && same(i + 1, j + 1)) 1 else 0)
    for (i in h.indices.reversed()) {
        for (j in o.indices.reversed()) {
            best[i][j] = maxOf(best[i + 1][j], best[i][j + 1], if (same(i, j)) matched(i, j) else 0)
        }
    }
    val match = IntArray(h.size) { -1 }
    var i = 0
    var j = 0
    while (i < h.size && j < o.size) {
        when {
            same(i, j) && best[i][j] == matched(i, j) -> match[i++] = j++
            best[i][j] == best[i + 1][j] -> i++
            else -> j++
        }
    }

    val echo = BooleanArray(h.size)

    fun soon(i: Int) = match[i] >= 0 && heard[i].at - own[match[i]].at <= SOON
    if (h.indices.all(::soon)) return Cleaned("", mixed = true)
    var start = 0
    while (start < h.size) {
        if (match[start] < 0) {
            start++
            continue
        }
        // Goes on over a word or two that the recognizer got wrong.
        var end = start
        while (true) {
            val next = (end + 1..min(end + 3, h.size - 1)).firstOrNull { match[it] >= 0 } ?: break
            val wrong = next - end - 1
            if (wrong > 0) {
                // A lone "a" or "de" next to the gap may be a word of the person.
                val before = h[end].length >= 4 || (end > start && match[end - 1] == match[end] - 1)
                val after = h[next].length >= 4 || (next + 1 < h.size && match[next + 1] == match[next] + 1)
                val skipped = match[next] - match[end] - 1
                if (!before || !after || skipped < wrong || (end + 1 until next).any { h[it] == "nao" }) break
            }
            end = next
        }
        // The longest row of words that follow each other in both.
        var row = 1
        val longest = (start + 1..end).maxOfOrNull {
            row = if (match[it] >= 0 && match[it] == match[it - 1] + 1) row + 1 else 1
            row
        } ?: 1
        if ((start..end).count(::soon) >= ENOUGH || longest >= ENOUGH_LATE) echo.fill(true, start, end + 1)
        start = end + 1
    }
    if (echo.none { it }) return Cleaned(all(), mixed = false)
    val last = echo.indexOfLast { it }
    val after = match[last] == o.lastIndex && echo.indexOfFirst { !it } == last + 1
    return Cleaned(heard.filterIndexed { n, _ -> !echo[n] }.joinToString(" ") { it.text }, mixed = true, after)
}

private val numbers = (
    "um uma dois duas tres quatro cinco seis sete oito nove dez onze doze treze catorze quatorze quinze " +
        "dezesseis dezessete dezoito dezenove " +
        "vinte trinta quarenta cinquenta sessenta setenta oitenta noventa cem cento duzentos trezentos quinhentos mil meio meia"
    ).split(' ').toSet()

/**
 * The recognizer often gets one letter wrong, such as "abri" for "abre". Short words have to be equal. It also writes
 * "80%" for "oitenta por cento".
 */
private fun alike(heard: String, own: String): Boolean {
    if (heard == own || (heard.any { it.isDigit() } && own in numbers)) return true
    val (a, b) = heard to own
    val allowed = when (min(a.length, b.length)) {
        in 0..3 -> return false;
        in 4..7 -> 1;
        else -> 2
    }
    if (abs(a.length - b.length) > allowed) return false
    var row = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val next = IntArray(b.length + 1)
        next[0] = i
        for (j in 1..b.length) next[j] = minOf(next[j - 1] + 1, row[j] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        row = next
    }
    return row[b.length] <= allowed
}
