package app.ajuda

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The setup checklist, done once in person with the phone's owner. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private lateinit var voice: Voice
    private lateinit var list: LinearLayout
    private var refreshes = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voice = Voice(this)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(40))
        }
        setContentView(
            ScrollView(this).apply {
                setBackgroundColor(Color.WHITE)
                fitsSystemWindows = true
                addView(list)
            },
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) = refresh()

    override fun onDestroy() {
        scope.cancel()
        voice.close()
        super.onDestroy()
    }

    private fun refresh() {
        val turn = ++refreshes
        scope.launch {
            val server = ServerClient().isReachable()
            val speaks = voice.canSpeak()
            val pack = voice.speechPack()
            if (turn == refreshes) draw(server, speaks, pack)
        }
    }

    private fun refreshSoon() {
        scope.launch {
            delay(4000)
            refresh()
        }
    }

    private fun draw(server: Boolean, speaks: Boolean, pack: Voice.SpeechPack) {
        list.removeAllViews()
        AjudaService.running?.refresh()
        text("Ajuda", 34f, bold = true)
        if (!Consent.given(this)) return drawConsent()

        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val service = AjudaService.running != null
        val hears = SpeechRecognizer.isRecognitionAvailable(this)
        if (mic && service && server && speaks && hears) {
            text(
                "Tudo pronto. Aperte o botão azul do microfone, no lado da tela, e diga o que você precisa. Ela continua ouvindo o tempo todo, também enquanto fala, até você dizer “parar” ou ficar 3 minutos sem pedir nada.",
                24f,
            )
            text("Por exemplo: “Aumenta a letra do meu celular.”", 22f)
        } else {
            text("Falta pouco. Complete os itens marcados com ✗.", 22f)
        }

        step("Microfone", mic, "Permitir") {
            if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) || !askedMic) {
                askedMic = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            } else {
                openAppInfo()
            }
        }
        step("Acesso à tela", service, "Abrir ajustes") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        if (!service) {
            text(
                "Toque em “Ajuda” e ligue. Se o Android disser que a configuração é restrita: abra as informações do app, toque nos três pontinhos, escolha “Permitir configurações restritas” e tente de novo.",
                18f,
            )
            button("Informações do app") { openAppInfo() }
        }
        step("Voz em português", speaks, "Baixar voz") {
            startActivity(Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
        }
        step("Reconhecimento de fala", hears, null) {}
        when (pack) {
            Voice.SpeechPack.MISSING -> {
                text("Recomendado: baixe a fala em português, para a Ajuda entender melhor e mesmo sem internet boa.", 18f)
                button("Baixar fala em português") {
                    voice.downloadSpeechPack()
                    refreshSoon()
                }
            }

            Voice.SpeechPack.DOWNLOADING -> {
                text("Baixando a fala em português…", 18f)
                refreshSoon()
            }

            else -> {}
        }
        step("Conexão com o servidor", server, "Tentar de novo") { refresh() }
        button("Não quero mais usar", Panel.GRAY) {
            Consent.set(this, false)
            refresh()
        }
    }

    private fun drawConsent() {
        text("Leia com o dono do celular antes de continuar.", 20f, bold = true)
        text(
            "A Ajuda usa o celular para você, quando você pede.\n\n" +
                "• Quando você aperta o microfone, ele fica aberto e ela ouve tudo o que se fala por perto, " +
                "até você dizer “parar”, apertar PARAR, bloquear o celular ou ficar 3 minutos sem pedir nada.\n" +
                "• Durante uma ligação ela não ouve nem fala. Quando a ligação termina, ela avisa e volta a ouvir.\n" +
                "• O serviço de voz do celular, normalmente do Google, transforma a fala em texto.\n" +
                "• Até terminar o pedido, ela lê o que está na tela, às vezes tira uma foto da tela, e toca nos botões. " +
                "Isso pode incluir suas mensagens.\n" +
                "• Esses dados vão pela internet para uma inteligência artificial da empresa Anthropic, que decide o próximo passo.\n" +
                "• Ela pergunta antes de enviar, apagar ou comprar.\n" +
                "• Ela não usa aplicativos de banco nem digita senhas.\n" +
                "• Ela pode errar. Diga “parar” ou aperte PARAR quando quiser.\n\n" +
                "Você pode desistir a qualquer momento, aqui nesta tela.",
            22f,
        )
        button("Eu sou o dono do celular e concordo", Panel.GREEN) {
            Consent.set(this, true)
            refresh()
        }
    }

    private var askedMic = false

    private fun openAppInfo() =
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun step(name: String, done: Boolean, action: String?, onClick: () -> Unit) {
        text((if (done) "✓  " else "✗  ") + name, 24f, bold = true, color = if (done) Panel.GREEN else Panel.RED)
        if (!done && action != null) button(action, onClick = onClick)
    }

    private fun text(s: String, size: Float, bold: Boolean = false, color: Int = Color.BLACK) {
        list.addView(
            TextView(this).apply {
                text = s
                textSize = size
                setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) },
        )
    }

    private fun button(s: String, color: Int = Panel.BLUE, onClick: () -> Unit) {
        list.addView(
            Button(this).apply {
                text = s
                textSize = 20f
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(color)
                    cornerRadius = dp(16).toFloat()
                }
                setPadding(dp(16), dp(16), dp(16), dp(16))
                setOnClickListener { onClick() }
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) },
        )
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
