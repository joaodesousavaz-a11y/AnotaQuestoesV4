package br.anotaquestoes

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import kotlin.math.max
import kotlin.math.min

/** Mostra a barra e a camada de desenho por cima de qualquer app. */
class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "br.anotaquestoes.STOP"
        const val ACTION_TOGGLE = "br.anotaquestoes.TOGGLE"
        private const val CHANNEL = "anotador"
        @Volatile var running = false
    }

    private enum class Dock(val label: String) {
        TOP("Topo"), BOTTOM("Embaixo"), LEFT("Esquerda"), RIGHT("Direita"),
        FLOAT_H("Solto (horizontal)"), FLOAT_V("Solto (vertical)")
    }

    private class ToolBtn(val view: IconView, val tools: List<DrawingView.Tool>, val icons: List<Ic>) {
        var last: DrawingView.Tool = tools[0]
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private lateinit var draw: DrawingView
    private lateinit var drawLp: WindowManager.LayoutParams

    private var barWin: FrameLayout? = null
    private var barLp: WindowManager.LayoutParams? = null
    private var popup: FrameLayout? = null
    private var drawAttached = false
    private var barAttached = false
    private var popupAttached = false
    private var hidden = false

    private var toggleView: IconView? = null
    private var swatchBtn: IconView? = null
    private var preview: WidthPreview? = null
    private val toolBtns = ArrayList<ToolBtn>()

    private var dock = Dock.RIGHT
    private var collapsed = false
    private var hideOnNav = true
    private var barX = -1f
    private var barY = -1f
    private var dragDX = 0f
    private var dragDY = 0f

    private val isVertical get() = dock == Dock.FLOAT_V || dock == Dock.LEFT || dock == Dock.RIGHT
    private val isFloat get() = dock == Dock.FLOAT_H || dock == Dock.FLOAT_V

    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val PURPLE = Color.parseColor("#7C3AED")
    private val INK = Color.parseColor("#455A64")
    private val COLORS = listOf("#111111", "#E53935", "#1E88E5", "#43A047", "#FFEB3B", "#FF9800", "#8E24AA", "#00ACC1")
    private val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
    private val overlayType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private val density by lazy { resources.displayMetrics.density }
    private fun px(v: Int) = (v * density).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ ciclo de vida
    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        draw = DrawingView(this)
        loadPrefs()
        try {
            drawLp = WindowManager.LayoutParams(MATCH, MATCH, overlayType, baseFlags, PixelFormat.TRANSLUCENT).apply {
                // acima de 0,8 o Android 12+ bloqueia toques que atravessam a camada
                alpha = 0.8f
                if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            syncDraw()
            rebuildBar()
            running = true
        } catch (e: Exception) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_TOGGLE -> if (::draw.isInitialized) toggleHidden()
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::draw.isInitialized && !hidden) rebuildBar()
    }

    override fun onDestroy() {
        running = false
        if (::draw.isInitialized) {
            savePrefs()
            dismissPopup()
            removeBar()
            removeDraw()
        }
        super.onDestroy()
    }

    private fun startAsForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Anotador de Tela", NotificationManager.IMPORTANCE_LOW))
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val toggle = PendingIntent.getService(this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE), flags)
        val stop = PendingIntent.getService(this, 2,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP), flags)
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Anotador de Tela ligado")
            .setContentText("Toque para abrir as opções")
            .setContentIntent(open)
            .addAction(0, "Mostrar/ocultar", toggle)
            .addAction(0, "Parar", stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }

    // ------------------------------------------------------------ preferências
    private fun loadPrefs() {
        dock = Dock.values().firstOrNull { it.name == prefs.getString("dock2", "RIGHT") } ?: Dock.RIGHT
        collapsed = prefs.getBoolean("collapsed", false)
        hideOnNav = prefs.getBoolean("hideOnNav", true)
        barX = prefs.getFloat("barX", -1f)
        barY = prefs.getFloat("barY", -1f)
        draw.penColor = prefs.getInt("penColor", draw.penColor)
        draw.hlColor = prefs.getInt("hlColor", draw.hlColor)
        draw.penW = prefs.getFloat("penW", draw.penW)
        draw.hlW = prefs.getFloat("hlW", draw.hlW)
        draw.eraserW = prefs.getFloat("eraserW", draw.eraserW)
        draw.laserW = prefs.getFloat("laserW", draw.laserW)
        draw.pressureOn = prefs.getBoolean("pressure", true)
        draw.palmRejection = prefs.getBoolean("palm", true)
        draw.ruler = prefs.getBoolean("ruler", false)
        draw.fingerDraws = prefs.getBoolean("finger", false)
        val t = DrawingView.Tool.values().firstOrNull { it.name == prefs.getString("toolName", "PEN") } ?: DrawingView.Tool.PEN
        draw.selectTool(t)
    }

    private fun savePrefs() {
        prefs.edit()
            .putString("dock2", dock.name).putBoolean("collapsed", collapsed).putBoolean("hideOnNav", hideOnNav)
            .putFloat("barX", barX).putFloat("barY", barY)
            .putInt("penColor", draw.penColor).putInt("hlColor", draw.hlColor)
            .putFloat("penW", draw.penW).putFloat("hlW", draw.hlW)
            .putFloat("eraserW", draw.eraserW).putFloat("laserW", draw.laserW)
            .putBoolean("pressure", draw.pressureOn).putBoolean("palm", draw.palmRejection)
            .putBoolean("ruler", draw.ruler).putBoolean("finger", draw.fingerDraws)
            .putString("toolName", draw.tool.name)
            .apply()
    }

    // ------------------------------------------------------------ janelas
    private fun screenSize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            return Pair(b.width(), b.height())
        }
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        return Pair(m.widthPixels, m.heightPixels)
    }

    private fun addDraw() {
        if (drawAttached) return
        wm.addView(draw, drawLp)
        drawAttached = true
        if (barAttached) { removeBar(); addBar() }      // a barra precisa ficar acima do desenho
    }

    private fun removeDraw() {
        if (!drawAttached) return
        try { wm.removeView(draw) } catch (_: Exception) {}
        drawAttached = false
    }

    private fun addBar() {
        val w = barWin ?: return
        if (barAttached) return
        wm.addView(w, barLp)
        barAttached = true
    }

    private fun removeBar() {
        val w = barWin ?: return
        if (!barAttached) return
        try { wm.removeView(w) } catch (_: Exception) {}
        barAttached = false
    }

    /** Escrever: camada recebe os toques. Navegar: toques atravessam para o app de baixo. */
    private fun syncDraw() {
        val want = !hidden && (draw.drawingEnabled || !hideOnNav)
        if (!want) { removeDraw(); return }
        drawLp.flags = baseFlags or (if (draw.drawingEnabled) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        if (drawAttached) {
            try { wm.updateViewLayout(draw, drawLp) } catch (_: Exception) {}
        } else addDraw()
    }

    private fun toggleHidden() {
        hidden = !hidden
        if (hidden) {
            dismissPopup(); removeBar(); removeDraw()
        } else {
            syncDraw(); addBar()
        }
    }

    private fun onModeChanged() {
        syncDraw()
        refreshAll()
    }

    private fun barParams(): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            WRAP, WRAP, overlayType,
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        )
        val m = px(4)
        when (dock) {
            Dock.TOP -> { lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.y = m }
            Dock.BOTTOM -> { lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; lp.y = m }
            Dock.LEFT -> { lp.gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL; lp.x = m }
            Dock.RIGHT -> { lp.gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL; lp.x = m }
            else -> {
                lp.gravity = Gravity.TOP or Gravity.LEFT
                lp.x = (if (barX >= 0f) barX else px(16).toFloat()).toInt()
                lp.y = (if (barY >= 0f) barY else px(16).toFloat()).toInt()
            }
        }
        return lp
    }

    private fun rebuildBar() {
        dismissPopup()
        removeBar()
        toolBtns.clear()
        barWin = buildBarWindow()
        barLp = barParams()
        if (!hidden) addBar()
        refreshAll()
    }

    // ------------------------------------------------------------ helpers de UI
    private fun iconBtn(ic: Ic, tip: String, size: Int = 36): IconView = IconView(this, ic).apply {
        layoutParams = LinearLayout.LayoutParams(px(size), px(size))
        tooltipText = tip
    }

    private fun sep(v: Boolean) = View(this).apply {
        setBackgroundColor(Color.parseColor("#E3E6EA"))
        layoutParams = if (v) LinearLayout.LayoutParams(px(18), px(1)).apply { setMargins(0, px(4), 0, px(4)) }
        else LinearLayout.LayoutParams(px(1), px(18)).apply { setMargins(px(4), 0, px(4), 0) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun repeatable(v: View, action: () -> Unit) {
        val h = Handler(Looper.getMainLooper())
        val r = object : Runnable {
            override fun run() { action(); h.postDelayed(this, 70) }
        }
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { action(); h.postDelayed(r, 380); view.alpha = 0.45f }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { h.removeCallbacks(r); view.alpha = 1f }
            }
            true
        }
    }

    private fun bump(dir: Int) {
        val nv = draw.widthDp + dir * draw.widthStep
        draw.widthDp = nv.coerceIn(draw.widthMin, draw.widthMax)
        preview?.invalidate()
    }

    private fun currentColor() = if (draw.tool == DrawingView.Tool.HIGHLIGHTER) draw.hlColor else draw.penColor

    private fun chevron(v: Boolean) =
        if (v) (if (collapsed) Ic.CHEV_D else Ic.CHEV_U) else (if (collapsed) Ic.CHEV_R else Ic.CHEV_L)

    // ------------------------------------------------------------ barra
    @SuppressLint("ClickableViewAccessibility")
    private fun buildBarWindow(): FrameLayout {
        val v = isVertical
        val bar = LinearLayout(this).apply {
            orientation = if (v) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = px(26).toFloat(); setStroke(px(1), Color.parseColor("#E3E6EA"))
            }
            elevation = px(6).toFloat()
            if (v) setPadding(px(4), px(6), px(4), px(6)) else setPadding(px(6), px(4), px(6), px(4))
        }

        // alça (só na barra solta)
        if (isFloat) {
            val grip = IconView(this, Ic.GRIP).apply {
                layoutParams = LinearLayout.LayoutParams(px(if (v) 36 else 22), px(if (v) 22 else 36))
                tint = Color.parseColor("#90A4AE")
            }
            grip.setOnTouchListener { _, e ->
                val lp = barLp; val win = barWin
                if (lp != null && win != null) {
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { dragDX = lp.x - e.rawX; dragDY = lp.y - e.rawY }
                        MotionEvent.ACTION_MOVE -> {
                            val (sw, sh) = screenSize()
                            lp.x = (e.rawX + dragDX).toInt().coerceIn(0, max(0, sw - win.width))
                            lp.y = (e.rawY + dragDY).toInt().coerceIn(0, max(0, sh - win.height))
                            barX = lp.x.toFloat(); barY = lp.y.toFloat()
                            try { wm.updateViewLayout(win, lp) } catch (_: Exception) {}
                        }
                    }
                }
                true
            }
            bar.addView(grip)
        }

        // escrever / navegar
        val toggle = IconView(this, Ic.PEN).apply {
            layoutParams = LinearLayout.LayoutParams(px(40), px(40))
            tooltipText = "Escrever / Navegar"
            setOnClickListener { draw.drawingEnabled = !draw.drawingEnabled; onModeChanged() }
        }
        toggleView = toggle
        bar.addView(toggle)

        val scroll: ViewGroup = if (v) ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        else HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val content = LinearLayout(this).apply {
            orientation = if (v) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        scroll.addView(content)
        scroll.visibility = if (collapsed) View.GONE else View.VISIBLE
        bar.addView(scroll)

        val sections = ArrayList<List<View>>()

        // 1) ferramentas
        val defs = listOf(
            Triple(listOf(DrawingView.Tool.PEN), listOf(Ic.PEN), "Lápis"),
            Triple(listOf(DrawingView.Tool.HIGHLIGHTER), listOf(Ic.MARKER), "Marcador"),
            Triple(listOf(DrawingView.Tool.LINE, DrawingView.Tool.ARROW), listOf(Ic.LINE, Ic.ARROW),
                "Linha / seta (toque de novo para alternar)"),
            Triple(listOf(DrawingView.Tool.RECT), listOf(Ic.RECT), "Retângulo"),
            Triple(listOf(DrawingView.Tool.OVAL), listOf(Ic.OVAL), "Círculo"),
            Triple(listOf(DrawingView.Tool.LASER), listOf(Ic.LASER), "Laser"),
            Triple(listOf(DrawingView.Tool.ERASER, DrawingView.Tool.ERASER_PART), listOf(Ic.ERASER, Ic.ERASER_PART),
                "Borracha: traço inteiro / só onde passar (toque de novo para alternar)"),
            Triple(listOf(DrawingView.Tool.LASSO), listOf(Ic.LASSO),
                "Laço: circule para selecionar, arraste para mover, puxe o canto para redimensionar")
        )
        sections.add(defs.map { (tools, icons, tip) ->
            val iv = iconBtn(icons[0], tip)
            val tb = ToolBtn(iv, tools, icons)
            toolBtns.add(tb)
            iv.setOnClickListener { onToolClick(tb) }
            iv
        })

        // 2) cor + espessura
        val swatch = iconBtn(Ic.SWATCH, "Cor")
        swatch.setOnClickListener { showColors(swatch) }
        swatchBtn = swatch
        sections.add(listOf(swatch, sizeWidget(v)))

        // 3) desfazer / refazer
        sections.add(listOf(
            iconBtn(Ic.UNDO, "Desfazer").apply { setOnClickListener { draw.undo() } },
            iconBtn(Ic.REDO, "Refazer").apply { setOnClickListener { draw.redo() } }
        ))

        // 4) mais opções / posição da barra
        val more = iconBtn(Ic.MORE, "Mais opções")
        more.setOnClickListener { showMore(more) }
        val dockBtn = iconBtn(Ic.DOCK, "Posição da barra")
        dockBtn.setOnClickListener { showDock(dockBtn) }
        sections.add(listOf(more, dockBtn))

        for (views in sections) {
            content.addView(sep(v))
            views.forEach { content.addView(it) }
        }

        // recolher / expandir
        val collapse = iconBtn(chevron(v), "Recolher / expandir", 32).apply {
            tint = Color.parseColor("#90A4AE"); iconDp = 18f
        }
        collapse.setOnClickListener {
            collapsed = !collapsed
            scroll.visibility = if (collapsed) View.GONE else View.VISIBLE
            collapse.icon = chevron(v)
            savePrefs()
        }
        bar.addView(collapse)

        // a janela tem uma folga transparente para a sombra aparecer
        return FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(px(8), px(8), px(8), px(8))
            addView(bar)
        }
    }

    private fun sizeWidget(v: Boolean): LinearLayout {
        fun glyph(t: String) = TextView(this).apply {
            text = t; textSize = 20f; gravity = Gravity.CENTER
            setTextColor(INK)
            layoutParams = LinearLayout.LayoutParams(px(if (v) 36 else 28), px(if (v) 26 else 36))
        }
        val minus = glyph("−"); val plus = glyph("+")
        repeatable(minus) { bump(-1) }
        repeatable(plus) { bump(1) }
        val pv = WidthPreview(this, draw).apply { layoutParams = LinearLayout.LayoutParams(px(34), px(36)) }
        preview = pv
        return LinearLayout(this).apply {
            orientation = if (v) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            if (v) { addView(plus); addView(pv); addView(minus) } else { addView(minus); addView(pv); addView(plus) }
        }
    }

    // ------------------------------------------------------------ estado da barra
    private fun onToolClick(tb: ToolBtn) {
        if (!draw.drawingEnabled && draw.tool in tb.tools) {
            draw.drawingEnabled = true; onModeChanged(); return
        }
        val next = when {
            tb.tools.size == 1 -> tb.tools[0]
            draw.tool in tb.tools -> tb.tools[(tb.tools.indexOf(draw.tool) + 1) % tb.tools.size]
            else -> tb.last
        }
        tb.last = next
        draw.selectTool(next)
        draw.drawingEnabled = true
        onModeChanged()
    }

    private fun refreshAll() {
        toggleView?.let { t ->
            if (draw.drawingEnabled) { t.icon = Ic.PEN; t.circleBg = PURPLE; t.tint = Color.WHITE }
            else { t.icon = Ic.CURSOR; t.circleBg = Color.parseColor("#ECEFF1"); t.tint = INK }
            t.invalidate()
        }
        for (tb in toolBtns) {
            if (draw.tool in tb.tools) tb.last = draw.tool
            tb.view.active = draw.tool in tb.tools
            if (tb.tools.size > 1) tb.view.icon = tb.icons[tb.tools.indexOf(tb.last)]
        }
        swatchBtn?.swatch = currentColor()
        preview?.invalidate()
        savePrefs()
    }

    // ------------------------------------------------------------ menus (janelas próprias)
    private fun dismissPopup() {
        val p = popup ?: return
        if (popupAttached) { try { wm.removeView(p) } catch (_: Exception) {} }
        popupAttached = false
        popup = null
    }

    private fun showCard(anchor: View, content: View) {
        dismissPopup()
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = px(16).toFloat(); setStroke(px(1), Color.parseColor("#E3E6EA"))
            }
            elevation = px(6).toFloat()
            setPadding(px(6), px(6), px(6), px(6))
            isClickable = true
            addView(content)
        }
        card.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = card.measuredWidth; val h = card.measuredHeight
        val (sw, sh) = screenSize()
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val gap = px(8)
        var x: Int; var y: Int
        if (isVertical) {
            val onRight = when (dock) {
                Dock.LEFT -> true
                Dock.RIGHT -> false
                else -> loc[0] < sw / 2
            }
            x = if (onRight) loc[0] + anchor.width + gap else loc[0] - w - gap
            y = loc[1] + anchor.height / 2 - h / 2
        } else {
            val below = when (dock) {
                Dock.TOP -> true
                Dock.BOTTOM -> false
                else -> loc[1] < sh / 2
            }
            x = loc[0] + anchor.width / 2 - w / 2
            y = if (below) loc[1] + anchor.height + gap else loc[1] - h - gap
        }
        x = x.coerceIn(gap, max(gap, sw - w - gap))
        y = y.coerceIn(gap, max(gap, sh - h - gap))

        val layer = FrameLayout(this)
        layer.setOnClickListener { dismissPopup() }
        layer.addView(card, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = x; topMargin = y
        })
        val lp = WindowManager.LayoutParams(MATCH, MATCH, overlayType, baseFlags, PixelFormat.TRANSLUCENT)
        wm.addView(layer, lp)
        popup = layer
        popupAttached = true
    }

    private fun menuText(t: String) = TextView(this).apply {
        text = t; textSize = 14f
        setTextColor(Color.parseColor("#263238"))
        minWidth = px(230)
        setPadding(px(14), px(10), px(14), px(10))
    }

    private fun menuDivider() = View(this).apply {
        setBackgroundColor(Color.parseColor("#E3E6EA"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(1)).apply { setMargins(0, px(4), 0, px(4)) }
    }

    private fun showColors(anchor: View) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (rowColors in COLORS.chunked(4)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (hex in rowColors) {
                val color = Color.parseColor(hex)
                val dot = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(px(30), px(30)).apply { setMargins(px(5), px(5), px(5), px(5)) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(color)
                        if (color == currentColor()) setStroke(px(3), PURPLE) else setStroke(px(1), Color.parseColor("#CFD8DC"))
                    }
                    setOnClickListener {
                        if (draw.tool == DrawingView.Tool.HIGHLIGHTER) draw.hlColor = color else draw.penColor = color
                        refreshAll(); dismissPopup()
                    }
                }
                row.addView(dot)
            }
            col.addView(row)
        }
        showCard(anchor, col)
    }

    private fun showDock(anchor: View) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (d in Dock.values()) {
            val tv = menuText((if (d == dock) "●  " else "○  ") + d.label)
            tv.setOnClickListener {
                dismissPopup()
                if (d != dock) { dock = d; rebuildBar() }
            }
            col.addView(tv)
        }
        showCard(anchor, col)
    }

    private fun showMore(anchor: View) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun pre(b: Boolean) = if (b) "●  " else "○  "
        fun toggleRow(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val tv = menuText(pre(get()) + label)
            tv.setOnClickListener { set(!get()); tv.text = pre(get()) + label }
            col.addView(tv)
        }
        fun actionRow(label: String, run: () -> Unit) {
            val tv = menuText(label)
            tv.setOnClickListener { dismissPopup(); run() }
            col.addView(tv)
        }
        toggleRow("Marcador em linha reta (régua)", { draw.ruler }, { draw.ruler = it })
        toggleRow("Sensibilidade à pressão", { draw.pressureOn }, { draw.pressureOn = it })
        toggleRow("Rejeição de palma", { draw.palmRejection }, { draw.palmRejection = it })
        toggleRow("Dedo também desenha", { draw.fingerDraws }, { draw.fingerDraws = it })
        toggleRow("Ocultar anotações ao navegar", { hideOnNav }, { hideOnNav = it; syncDraw() })
        col.addView(menuDivider())
        actionRow("Limpar tudo (dá para desfazer)") { draw.clearAll() }
        actionRow("Fechar o anotador") { stopSelf() }
        showCard(anchor, col)
    }
}
