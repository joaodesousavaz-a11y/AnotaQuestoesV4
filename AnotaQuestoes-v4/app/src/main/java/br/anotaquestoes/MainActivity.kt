package br.anotaquestoes

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/** Tela inicial: dá a permissão de sobreposição e liga/desliga o anotador. */
class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var btnPerm: Button
    private lateinit var btnToggle: Button
    private lateinit var btnShow: Button
    private val density by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        fun text(t: String, size: Float, bold: Boolean = false, color: String = "#263238") = TextView(this).apply {
            text = t; textSize = size
            setTextColor(Color.parseColor(color))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, px(6), 0, px(6))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(28), px(32), px(28), px(32))
        }
        col.addView(text("Anotador de Tela", 26f, true))
        col.addView(text(
            "Escreva com a S Pen por cima de qualquer app ou navegador.\n\n" +
                "1. Dê a permissão \"Exibir sobre outros apps\".\n" +
                "2. Toque em Iniciar anotador.\n" +
                "3. Abra o navegador. A barra aparece por cima.\n\n" +
                "Na barra, o botão roxo alterna entre escrever (a caneta desenha) e navegar " +
                "(os toques passam para o app de baixo, para rolar a página).", 16f))
        status = text("", 15f, true, "#7C3AED")
        col.addView(status)

        btnPerm = Button(this).apply {
            text = "Conceder permissão de sobreposição"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        btnToggle = Button(this).apply { setOnClickListener { toggleService() } }
        btnShow = Button(this).apply {
            text = "Mostrar / ocultar barra"
            setOnClickListener {
                startService(Intent(this@MainActivity, OverlayService::class.java).setAction(OverlayService.ACTION_TOGGLE))
            }
        }
        for (b in listOf(btnPerm, btnToggle, btnShow)) {
            col.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = px(10) })
        }
        col.addView(text(
            "Dica: no Samsung, deixe a bateria do app como \"Sem restrições\" para o sistema não fechar o anotador.",
            13f, false, "#607D8B"
        ))
        val sv = ScrollView(this)
        sv.addView(col)
        setContentView(sv)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val ok = Settings.canDrawOverlays(this)
        val running = OverlayService.running
        btnPerm.visibility = if (ok) android.view.View.GONE else android.view.View.VISIBLE
        btnToggle.text = if (running) "Parar anotador" else "Iniciar anotador"
        btnToggle.isEnabled = ok || running
        btnShow.visibility = if (running) android.view.View.VISIBLE else android.view.View.GONE
        status.text = when {
            !ok -> "Falta a permissão de sobreposição."
            running -> "Anotador ligado."
            else -> "Pronto para iniciar."
        }
    }

    private fun toggleService() {
        val intent = Intent(this, OverlayService::class.java)
        if (OverlayService.running) {
            stopService(intent)
        } else {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
            ContextCompat.startForegroundService(this, intent)
        }
        Handler(Looper.getMainLooper()).postDelayed({ refresh() }, 500)
    }
}
