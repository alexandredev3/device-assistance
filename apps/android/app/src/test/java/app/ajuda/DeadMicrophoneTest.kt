package app.ajuda

import org.junit.Assert.assertEquals
import org.junit.Test

class DeadMicrophoneTest {
    /** Each character is a tenth of a second: "_" is only zeros, "." is a quiet room. Returns when it would be restarted. */
    private fun restarts(sound: String): List<Int> {
        val watch = DeadMicrophone()
        return sound.indices.filter { watch.isDead(ByteArray(4).also { b -> if (sound[it] == '.') b[2] = 1 }, 4) }
    }

    @Test fun `a quiet room is not a dead microphone`() {
        assertEquals(emptyList<Int>(), restarts("..........___.......___......"))
    }

    @Test fun `restarts soon each time it goes dead`() {
        assertEquals(listOf(5, 12, 18), restarts("..____...____..____."))
    }

    @Test fun `waits longer and longer if restarting doesn't help`() {
        assertEquals(listOf(3, 11, 27, 59, 123, 251, 507, 807, 1107), restarts("_".repeat(1200)))
    }

    @Test fun `soon leaves a phone alone that gives zeros whenever nobody speaks`() {
        val pause = "_".repeat(20)
        assertEquals(listOf(8, 16, 45), restarts(".....$pause".repeat(20)))
    }
}
