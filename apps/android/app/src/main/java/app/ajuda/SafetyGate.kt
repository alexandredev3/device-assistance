package app.ajuda

import java.text.Normalizer

/**
 * Decides, without asking the AI, whether an action may run. The AI can misread a screen, or be misled by
 * a message on it, so these rules live in code it can't change. The lists are for Brazilian Portuguese
 * plus the English that some apps leave untranslated. They are a starting point, not a complete list.
 */
object SafetyGate {

    sealed interface Verdict

    data object Allow : Verdict

    /** The person must agree first. [what] completes the sentence "Vou ...". */
    data class Ask(val what: String) : Verdict

    /** Never done. [reason] is for the AI, which then explains it to the person. */
    data class Block(val reason: String) : Verdict

    data class App(val packageName: String, val name: String)

    /** What is about to be touched, as read from the screen itself, never as described by the AI. */
    data class Target(
        /** The main text, such as the first line of a list item. */
        val title: String,
        /** All the text in it. */
        val label: String,
        /** The developer's name for it, such as "send_button". */
        val viewId: String = "",
        val isPassword: Boolean = false,
        val isButton: Boolean = false,
    )

    private val ASK_WORDS = setOf(
        "enviar", "envie", "send", "mandar", "encaminhar", "forward",
        "excluir", "apagar", "deletar", "delete", "remover", "remove", "descartar", "discard", "esvaziar",
        "comprar", "compra", "buy", "purchase", "pagar", "pagamento", "pay", "pix", "transferir", "doar", "pedido", "checkout",
        "assinar", "assinatura", "subscribe", "inscrever", "contratar",
        "confirmar", "confirme", "confirm", "confirmo", "autorizar", "aprovar",
        "publicar", "postar", "publish", "post", "compartilhar", "share",
        "ligar", "chamar", "call", "bloquear", "block", "denunciar",
        "desinstalar", "uninstall", "redefinir", "reset", "restaurar", "formatar",
        "permitir", "allow", "aceitar", "aceito", "accept", "concordo", "concordar", "agree",
        "sair", "logout",
    )
    private val ASK_PHRASES = listOf("limpar dados", "limpar tudo", "limpar historico", "chamada de voz", "chamada de video")
    private val ASK_VIEW_IDS = setOf(
        "send", "delete", "remove", "discard", "buy", "purchase", "pay", "checkout", "subscribe",
        "confirm", "publish", "post", "share", "call", "dial", "block", "uninstall", "submit", "allow", "accept",
    )

    private val MONEY_APPS = setOf(
        "com.nu.production", "com.itau", "br.com.bb.android", "com.bradesco", "br.com.bradesco.next",
        "com.santander.app", "br.com.gabba.Caixa", "br.gov.caixa.tem", "br.com.intermedium", "com.c6bank.app",
        "com.picpay", "com.mercadopago.wallet", "br.com.uol.ps.myaccount", "com.google.android.apps.walletnfcrel",
    )
    private val MONEY_WORDS = setOf(
        "banco", "bank", "banking", "nubank", "itau", "bradesco", "santander", "caixa", "sicoob", "sicredi",
        "picpay", "paypal", "pagbank", "wallet", "carteira", "crypto", "cripto", "binance",
    )
    private val INSTALLERS = setOf("com.google.android.packageinstaller", "com.android.packageinstaller")
    private const val STORE = "com.android.vending"
    private const val SETTINGS = "com.android.settings"

    /** The windows where Android asks "Permitir que o app ...?". */
    private val PERMISSIONS = setOf("com.google.android.permissioncontroller", "com.android.permissioncontroller")

    private val SECURITY_SETTINGS = listOf(
        "bloqueio de tela", "impressao digital", "desbloqueio", "reconhecimento facial", "senha", "pin",
        "administrador do dispositivo", "administrador", "desconhecidos", "opcoes do desenvolvedor", "depuracao",
        "dados de fabrica", "apagar todos os dados", "protecao avancada", "play protect", "protecao contra roubo",
        "criptografia", "credenciais", "chaves de acesso", "bloqueio do chip",
    )
    private val SECRET_FIELDS = listOf(
        "senha", "password", "pin", "cvv", "cvc", "codigo de seguranca", "codigo de verificacao", "token",
        "numero do cartao", "card number", "validade do cartao",
    )

    /** Apps whose screens are never shown to the AI and never touched. */
    fun isOffLimits(app: App): Boolean = app.packageName in MONEY_APPS || app.packageName in INSTALLERS ||
        words(app.name).any { it in MONEY_WORDS } || words(app.packageName).any { it in MONEY_WORDS }

    fun checkOpen(app: App): Verdict = if (isOffLimits(app)) offLimits(app) else Allow

    fun checkTap(app: App, target: Target, aiSaysRisky: Boolean = false): Verdict {
        if (isOffLimits(app)) return offLimits(app)
        // A long list item can mention "enviar" in its description, so there only the main text counts.
        val text = plain(if (target.isButton || target.label.length <= 40) target.label else target.title)
        val textWords = text.split(' ').toSet()

        if (app.packageName == STORE && textWords.any { it in setOf("instalar", "install", "comprar", "buy") }) {
            return Block("Installing or buying apps isn't allowed.")
        }
        if (app.packageName == SETTINGS && SECURITY_SETTINGS.any { hasPhrase(plain(target.title), it) }) {
            return Block("Security settings can't be changed by the assistant.")
        }
        // In the settings app, these give another app special powers, such as full control of the phone.
        if (app.packageName == SETTINGS && textWords.any { it in setOf("permitir", "allow") }) {
            return Block("The assistant can't give special access to apps.")
        }

        val named = text.isNotBlank()
        val idWords = words(target.viewId)
        val risky = aiSaysRisky || app.packageName in PERMISSIONS ||
            textWords.any { it in ASK_WORDS } ||
            ASK_PHRASES.any { hasPhrase(text, it) } ||
            (if (named) idWords.takeLast(1) else idWords).any { it in ASK_VIEW_IDS }
        return when {
            risky && named -> Ask("tocar em “${short(target.label)}”")
            risky -> Ask("tocar em um botão sem nome, que parece ser importante")
            !named && idWords.isEmpty() -> Ask("tocar em um botão sem nome")
            else -> Allow
        }
    }

    /** A tap at a position where the screen reader found nothing. [described] is the AI's own description. */
    fun checkUnknownTap(app: App, described: String): Verdict =
        if (isOffLimits(app)) offLimits(app) else Ask("tocar em “${short(described)}”")

    fun checkType(app: App, target: Target, text: String, submit: Boolean): Verdict {
        if (isOffLimits(app)) return offLimits(app)
        val field = plain("${target.label} ${words(target.viewId).joinToString(" ")}")
        if (target.isPassword || SECRET_FIELDS.any { hasPhrase(field, it) }) {
            return Block("Passwords, codes and card details can't be typed by the assistant.")
        }
        if (CARD_NUMBER.containsMatchIn(text)) return Block("Card numbers can't be typed by the assistant.")
        // In a search box Enter only searches. Anywhere else it may send the text.
        val isSearch =
            field.split(' ').any {
                it in setOf("pesquisar", "pesquise", "pesquisa", "buscar", "busca", "busque", "procurar", "search", "url")
            }
        return if (submit && !isSearch) Ask("enviar o texto") else Allow
    }

    private val CARD_NUMBER = Regex("""\d(?:[ -]?\d){12,18}""")

    private fun offLimits(app: App) = Block(
        "\"${app.name}\" handles money or installs apps, so the assistant can't see or use it. " +
            "The person has to do this alone or with someone they trust.",
    )

    private fun short(s: String) = if (s.length <= 80) s else s.take(80).trimEnd() + "…"

    /** Lower case, no accents, only letters and digits, single spaces. */
    fun plain(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    /** Also splits names written together, such as "sendButton" or "send_button". */
    private fun words(s: String) =
        plain(s.replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")).split(' ').filter { it.isNotEmpty() && it != "button" && it != "btn" }

    private fun hasPhrase(plainText: String, phrase: String) = " $plainText ".contains(" $phrase ")
}

/** Whether the person told the app to stop: "parar", "para!", "pode parar, obrigada". Not "parar o alarme", which is a request. */
fun saysStop(heard: String): Boolean {
    val words = SafetyGate.plain(heard).split(' ')
    val stops = setOf("parar", "pare", "para")
    val small = setOf(
        "pode", "agora", "ja", "ai", "ajuda", "por", "favor", "obrigado", "obrigada", "nao",
        "eu", "quero", "ta", "bom", "isso", "so", "tudo", "chega",
    )
    return words.any { it in stops } && words.all { it in stops || it in small }
}

/**
 * While a task runs, one clear word is enough, before the sentence is over. "Para" isn't clear, because it may become
 * "para a Maria". [own] is what the app itself is saying.
 */
fun saysStopNow(heard: String, own: String = ""): Boolean {
    val words = SafetyGate.plain(heard).split(' ')
    val stops = setOf("parar", "pare") - SafetyGate.plain(own).split(' ').toSet()
    return words.first() in stops || words.last() in stops
}

/** While a video or music plays, only words that call the app by its name are for the app. */
fun callsApp(heard: String) = "ajuda" in SafetyGate.plain(heard).split(' ')

/**
 * Understands the answer to "Sim ou não?". Null means it wasn't clear, which never counts as a yes. Speech recognition
 * sometimes loses a short "não", so "pode" or "manda" alone could be what is left of "não pode" and is not enough.
 */
fun parseYesNo(answer: String): Boolean? {
    val words = SafetyGate.plain(answer).split(' ')
    if (words.any {
            it in setOf("nao", "nunca", "para", "pare", "parar", "espera", "cancela", "cancelar", "deixa", "negativo", "nem")
        }
    ) {
        return false
    }
    if (words.any { it in setOf("sim", "claro", "certeza", "ok", "confirmo", "positivo", "aham") }) return true
    return null
}
