package app.ajuda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class EchoTest {
    /** Three words per second. */
    private fun said(text: String, from: Long = 0) = text.split(" ").mapIndexed { n, w -> Word(w, from + n * 333L) }

    /** The recognizer reports a word a little after it was said. */
    private fun heard(text: String, from: Long) = said(text, from + 700)

    private val answer = said("Pronto, o relógio está aberto. Agora são oito e vinte.")

    @Test fun `the app's own voice is not a request`() {
        assertEquals("", withoutEcho(heard("pronto o relógio está aberto agora são oito e vinte", 0), answer).text)
        assertEquals("", withoutEcho(heard("relógio está aberto", 666), answer).text)
        assertEquals(
            "with words it got wrong",
            "",
            withoutEcho(heard("pronto um relógio está perto agora são oito e vinte", 0), answer).text,
        )
    }

    @Test fun `the app's own voice may be recognized late`() {
        val long = said("No alto aparece a data de hoje, sexta-feira, e a previsão do tempo. No meio ficam os desenhos.")
        val late = heard("sexta-feira e a previsão do tempo", 2331 + 1800)
        assertEquals("", withoutEcho(late, long).text)
        assertEquals("quanto está a bateria", withoutEcho(late + heard("quanto está a bateria", 6500), long).text)
        val question = said("É para a Maria Souza ou para a Maria Silva?")
        assertEquals("a quick answer", "para a Maria Silva", withoutEcho(heard("para a Maria Silva", 1665 + 1600), question).text)
    }

    @Test fun `numbers are written in another way`() {
        val battery = said("A bateria está em oitenta por cento, e o celular está ligado no carregador.")
        assertEquals("Abre a câmera", withoutEcho(heard("A bateria está em 80%,", 0) + heard("Abre a câmera", 3000), battery).text)
        assertEquals("", withoutEcho(heard("agora são 08:20", 1665), answer).text)
    }

    @Test fun `what the person says over it stays`() {
        val mixed = heard("pronto o relógio está aberto agora são oito e vinte", 0) + heard("abre a câmera", 3400)
        assertEquals(Cleaned("abre a câmera", mixed = true, after = true), withoutEcho(mixed, answer))
        val before = heard("quanto está a bateria", 0) + heard("agora são oito e vinte", 1665)
        assertEquals("quanto está a bateria", withoutEcho(before, answer).text)
        val between = heard("pronto o relógio está", 0) + heard("liga para a Maria", 1500) + heard("são oito e vinte", 1998)
        assertEquals("liga para a Maria", withoutEcho(between, answer).text)
    }

    @Test fun `the person may use the same words`() {
        assertEquals(Cleaned("fecha o relógio", mixed = false), withoutEcho(heard("fecha o relógio", 1200), answer))
        val both = heard("pronto o relógio está aberto", 0) + heard("fecha o relógio", 2500)
        assertEquals("fecha o relógio", withoutEcho(both, answer).text)
        val question = said("É para a Maria Souza ou para a Maria Silva?")
        assertEquals("said later, so it is an answer", "para a Maria Silva", withoutEcho(heard("para a Maria Silva", 4000), question).text)
    }

    @Test fun `a no is never lost inside the app's voice`() {
        val question = said("Diga sim ou não: posso tocar em Enviar, em Mensagens, na tela Maria?")
        val mixed = heard("posso tocar em", 1332) + heard("não", 2300) + heard("em mensagens na tela maria", 2331)
        assertEquals("não", withoutEcho(mixed, question).text)
        assertEquals("the app's own sim", "", withoutEcho(heard("sim", 333), question).text)
        val yes = withoutEcho(heard("sim", 3600), question)
        assertEquals("sim", yes.text)
        assertFalse(yes.mixed)
    }

    @Test fun `a yes that may be a word of the app is not certain`() {
        val question = said("Diga sim ou não: posso tocar em Enviar, em Mensagens, na tela Resumo?")
        val instead = withoutEcho(heard("posso tocar em enviar em mensagens na tela", 1332) + heard("sim", 4000), question)
        assertEquals(Cleaned("sim", mixed = true, after = false), instead)
        val afterIt = withoutEcho(heard("posso tocar em enviar em mensagens na tela resumo", 1332) + heard("sim", 4500), question)
        assertEquals(Cleaned("sim", mixed = true, after = true), afterIt)
        val before = withoutEcho(heard("sim", 1200) + heard("posso tocar em enviar em mensagens na tela resumo", 1332), question)
        assertFalse(before.after)
    }

    @Test fun `nothing changes while the app is silent`() {
        assertEquals(Cleaned("abre o relógio", mixed = false), withoutEcho(heard("abre o relógio", 0), emptyList()))
    }

    @Test fun `real transcripts of someone talking over the app`() {
        val long = said("Você está na tela inicial. Em cima há um resumo com a data, sexta, 25 de dezembro, que é Natal, feliz Natal!")
        assertEquals("Abre a câmera", withoutEcho(heard("você está na tela inicial ensina um resumo Abre a câmera", 0), long).text)
    }

    /** Recorded in the emulator: the app's voice and a person's in one microphone. */
    private fun replay(file: String): List<Cleaned> {
        val lines = javaClass.getResourceAsStream("/$file")!!.bufferedReader().readLines().map { it.split(" ", limit = 3) }
        val own = lines.filter { it[0] == "W" }.map { Word(it[2], it[1].toLong()) }
        val sentences = ArrayList<Cleaned>()
        var transcript = Transcript()
        for ((kind, time, text) in lines) {
            when (kind) {
                "P" -> transcript.update(text, time.toLong())

                "E" -> {
                    sentences += transcript.withoutEcho(own.filter { it.at <= time.toLong() })
                    transcript = Transcript()
                }
            }
        }
        return sentences
    }

    @Test fun `real recordings of both voices`() {
        assertEquals("equally loud", listOf("abre a câmera estava a bateria", ""), replay("both-voices.txt").map { it.text })
        assertEquals(
            "a request that the recognizer dropped",
            listOf("abre a câmera", "quanto está a bateria", "Thor"),
            replay("dropped-request.txt").map { it.text },
        )
    }

    @Test fun `the recognizer takes words back`() {
        val t = Transcript()
        t.update("abre a", 100)
        t.update("abre a câmera aparece a data", 200)
        t.update("abre a câmera", 300)
        assertEquals(listOf(100L, 100L, 200L, 900L), t.update("abre a câmera e", 900).map { it.at })
        assertEquals(
            "written in another way",
            listOf(100L, 100L, 200L, 900L),
            Transcript().run {
                update("está em", 100)
                update("está em oitenta", 200)
                update("está em oitenta por cento", 300)
                update("está em oitenta por cento abre", 900)
                update("está em 80% abre", 2500)
            }.map { it.at },
        )
        assertEquals("a corrected word keeps its place", listOf(100L, 100L, 200L, 900L), t.update("abri a câmera e", 1000).map { it.at })
    }
}
