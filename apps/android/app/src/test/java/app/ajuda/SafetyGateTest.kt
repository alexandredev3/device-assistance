package app.ajuda

import app.ajuda.SafetyGate.Allow
import app.ajuda.SafetyGate.App
import app.ajuda.SafetyGate.Ask
import app.ajuda.SafetyGate.Block
import app.ajuda.SafetyGate.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {
    private val whatsapp = App("com.whatsapp", "WhatsApp")
    private val settings = App("com.android.settings", "Configurações")
    private val store = App("com.android.vending", "Google Play Store")

    private fun button(label: String, viewId: String = "") = Target(label, label, viewId, isButton = true)

    private fun item(title: String, label: String = title) = Target(title, label)

    @Test fun `asks before sending, deleting, buying and calling`() {
        val labels = listOf(
            "Enviar", "ENVIAR MENSAGEM", "Excluir", "Apagar para todos", "Comprar agora", "R$ 29,90 Comprar",
            "Ligar", "Send", "Permitir", "Finalizar pedido",
        )
        for (label in labels) {
            assertTrue(label, SafetyGate.checkTap(whatsapp, button(label)) is Ask)
        }
    }

    @Test fun `asks for icon buttons known only by their technical name`() {
        assertTrue(SafetyGate.checkTap(whatsapp, button("", "send")) is Ask)
        assertTrue(SafetyGate.checkTap(whatsapp, button("", "deleteButton")) is Ask)
        assertTrue(SafetyGate.checkTap(whatsapp, button("Pronto", "message_send")) is Ask)
    }

    @Test fun `asks when it can't tell what a button is`() {
        assertTrue(SafetyGate.checkTap(whatsapp, button("")) is Ask)
    }

    @Test fun `allows ordinary navigation`() {
        for (label in listOf("Voltar", "Conversas", "Maria", "Aumentar o tamanho da fonte", "Pesquisar", "Próxima")) {
            assertEquals(label, Allow, SafetyGate.checkTap(whatsapp, button(label)))
        }
        assertEquals(Allow, SafetyGate.checkTap(whatsapp, button("", "preview_right_button")))
        assertEquals(Allow, SafetyGate.checkTap(settings, item("Tela e toque", "Tela e toque Tema escuro, tamanho da fonte, toque")))
    }

    @Test fun `a long item that only mentions a risky word is not a risky button`() {
        val chat = item("Maria", "Maria Oi filho, você pode me enviar aquela foto do almoço de domingo?")
        assertEquals(Allow, SafetyGate.checkTap(whatsapp, chat))
    }

    @Test fun `the AI can add caution but never remove it`() {
        assertTrue(SafetyGate.checkTap(whatsapp, button("Pronto"), aiSaysRisky = true) is Ask)
        assertTrue(SafetyGate.checkTap(whatsapp, button("Enviar"), aiSaysRisky = false) is Ask)
    }

    @Test fun `never touches money apps or installers`() {
        val apps = listOf(
            App("com.nu.production", "Nubank"),
            App("com.itau", "Itaú"),
            App("br.com.outro", "Banco do Povo"),
            App("com.google.android.packageinstaller", "Instalador"),
        )
        for (app in apps) {
            assertTrue(app.name, SafetyGate.isOffLimits(app))
            assertTrue(app.name, SafetyGate.checkOpen(app) is Block)
            assertTrue(app.name, SafetyGate.checkTap(app, button("Voltar")) is Block)
            assertTrue(app.name, SafetyGate.checkUnknownTap(app, "voltar") is Block)
            assertTrue(app.name, SafetyGate.checkType(app, item("Valor"), "10", false) is Block)
        }
        for (app in listOf(whatsapp, settings, store, App("com.google.android.dialer", "Telefone"))) {
            assertFalse(
                app.name,
                SafetyGate.isOffLimits(app),
            )
        }
    }

    @Test fun `never installs apps or changes security settings`() {
        assertTrue(SafetyGate.checkTap(store, button("Instalar")) is Block)
        for (title in listOf(
            "Bloqueio de tela",
            "Desbloqueio facial e por impressão digital",
            "Opções do desenvolvedor",
            "Limpar todos os dados (redefinição para configuração original): apagar todos os dados",
        )) {
            assertTrue(title, SafetyGate.checkTap(settings, item(title)) is Block)
        }
    }

    @Test fun `is careful with permissions for other apps`() {
        val permissions = App("com.google.android.permissioncontroller", "Controlador de permissões")
        assertTrue(SafetyGate.checkTap(permissions, button("Durante o uso do app")) is Ask)
        assertTrue(SafetyGate.checkTap(settings, button("Permitir")) is Block)
    }

    @Test fun `never types secrets`() {
        assertTrue(SafetyGate.checkType(whatsapp, Target("", "", isPassword = true), "x", false) is Block)
        for (label in listOf("Senha", "Código de verificação", "CVV", "Digite seu PIN")) {
            assertTrue(label, SafetyGate.checkType(whatsapp, item(label), "1234", false) is Block)
        }
        assertTrue(SafetyGate.checkType(whatsapp, item("Mensagem"), "4111 1111 1111 1111", false) is Block)
        assertEquals(Allow, SafetyGate.checkType(whatsapp, item("Mensagem"), "Meu telefone é 11 98765-4321", false))
    }

    @Test fun `Enter searches freely but asks before it might send`() {
        assertEquals(Allow, SafetyGate.checkType(whatsapp, item("Pesquisar conversas"), "Maria", submit = true))
        assertTrue(SafetyGate.checkType(whatsapp, item("Mensagem"), "Oi", submit = true) is Ask)
        assertEquals(Allow, SafetyGate.checkType(whatsapp, item("Mensagem"), "Oi", submit = false))
    }

    @Test fun `parar closes the microphone, but not when it is part of a request`() {
        for (stop in listOf("Parar", "para!", "pare", "Pode parar", "para, para", "não, obrigada, pode parar")) {
            assertTrue(
                stop,
                saysStop(stop),
            )
        }
        for (request in listOf("", "parar o alarme", "para a música", "manda para a Maria", "não", "obrigada")) {
            assertFalse(
                request,
                saysStop(request),
            )
        }
    }

    @Test fun `parar is heard during a task, even over the app's own voice`() {
        val own = "Vou mandar a mensagem para a Maria."
        for (stop in listOf("parar", "vou mandar a mensagem parar", "pare com isso")) assertTrue(stop, saysStopNow(stop, own))
        for (other in listOf("", "para", "para a Maria", "vou mandar a mensagem para")) assertFalse(other, saysStopNow(other, own))
        assertFalse(saysStopNow("diga parar", "Diga parar para desligar."))
    }

    @Test fun `an unclear answer is not a yes`() {
        for (yes in listOf("Sim", "Pode sim", "claro que sim", "ok", "com certeza")) assertEquals(yes, true, parseYesNo(yes))
        for (no in listOf("não", "Não pode", "não, espera", "cancela", "deixa pra lá", "ainda não, mas pode depois")) {
            assertEquals(
                no,
                false,
                parseYesNo(no),
            )
        }
        for (unclear in listOf("", "hã?", "quem é?", "a Maria", "pode", "manda", "quero")) assertNull(unclear, parseYesNo(unclear))
    }
}
