package com.amlouwu7.toff.audio

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Barra de volumen flotante OLED para el modo Bit-Perfect
 * (SYSTEM_ALERT_WINDOW, permiso OPCIONAL nunca forzado al inicio).
 *
 * Cuando [canDrawOverlays] es true y el usuario activa la barra (menú ≡,
 * botón rápido o acción del servicio [com.amlouwu7.toff.ToffPlaybackService]
 * ACTION_SHOW_BP_VOLUME), se muestra una barra vertical independiente en el
 * lateral derecho — estilo OLED negro con acento — con slider directo al
 * volumen hardware del DAC (% y dB) y auto-oculto a los 2.5 s (renovable con
 * cada interacción). Quien llama debe comprobar antes que
 * [com.amlouwu7.toff.engine.PlaybackEngine.bitPerfectEnabled] esté activo.
 *
 * Sin permiso de superposición, [canDrawOverlays] devuelve false y quien
 * llama debe usar su propio fallback in-app (MainActivity.showInAppVolumeBar).
 */
object BitPerfectVolumeOverlay {

    private const val AUTO_HIDE_MS = 2500L

    private var windowManager: WindowManager? = null
    private var root: LinearLayout? = null
    private var bar: VerticalVolumeBar? = null
    private var tvPercent: TextView? = null
    private var tvDb: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null
    private var onVolume: ((Int) -> Unit)? = null

    val isShowing: Boolean get() = root != null

    /** ¿Se puede dibujar por encima de otras apps? (permiso opcional) */
    fun canDrawOverlays(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    /**
     * Muestra (o refresca) la barra lateral derecha y la auto-oculta a los
     * [durationMs]. [onVolumeChanged] recibe cada % del slider (0..100).
     */
    fun show(
        context: Context,
        initialPercent: Int,
        accentColor: Int,
        durationMs: Long = AUTO_HIDE_MS,
        onVolumeChanged: (Int) -> Unit
    ) {
        handler.post {
            try {
                if (!canDrawOverlays(context)) return@post
                onVolume = onVolumeChanged
                if (root == null) {
                    buildView(context.applicationContext, accentColor)
                }
                val v = initialPercent.coerceIn(0, 100)
                bar?.percent = v
                tvPercent?.text = "$v%"
                tvDb?.text = dbLabel(v)
                scheduleHide(durationMs)
            } catch (_: Throwable) {
                hide()
            }
        }
    }

    /** Actualiza el % mostrado (cambio de volumen desde otro origen). */
    fun updatePercent(percent: Int) {
        handler.post {
            val v = percent.coerceIn(0, 100)
            bar?.percent = v
            tvPercent?.text = "$v%"
            tvDb?.text = dbLabel(v)
        }
    }

    /** Oculta y libera la ventana (idempotente). */
    fun hide() {
        handler.post {
            try {
                hideRunnable?.let { handler.removeCallbacks(it) }
                hideRunnable = null
                root?.let { windowManager?.removeViewImmediate(it) }
            } catch (_: Throwable) {
            } finally {
                root = null
                bar = null
                tvPercent = null
                tvDb = null
                windowManager = null
                onVolume = null
            }
        }
    }

    private fun buildView(context: Context, accentColor: Int) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt().coerceAtLeast(1)

        val rl = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8f), dp(10f), dp(8f), dp(10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14f).toFloat()
                setColor(0xF0000000.toInt())
                setStroke(dp(1f), accentColor)
            }
        }
        val pct = TextView(context).apply {
            text = "100%"
            setTextColor(Color.WHITE)
            setTextSize(11f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        val db = TextView(context).apply {
            text = "0.0 dB"
            setTextColor(0xFF888888.toInt())
            setTextSize(9f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
        }
        val vbar = VerticalVolumeBar(context, accentColor) { pctNew ->
            onVolume?.invoke(pctNew)
            tvPercent?.text = "$pctNew%"
            tvDb?.text = dbLabel(pctNew)
            // Cada interacción renueva el auto-oculto.
            scheduleHide(AUTO_HIDE_MS)
        }
        rl.addView(pct)
        rl.addView(
            vbar,
            LinearLayout.LayoutParams(dp(36f), dp(160f)).apply {
                topMargin = dp(6f)
                bottomMargin = dp(6f)
            }
        )
        rl.addView(db)

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        params.x = dp(6f)
        windowManager = wm
        wm.addView(rl, params)
        root = rl
        bar = vbar
        tvPercent = pct
        tvDb = db
    }

    private fun scheduleHide(durationMs: Long) {
        hideRunnable?.let { handler.removeCallbacks(it) }
        val r = Runnable { hide() }
        hideRunnable = r
        handler.postDelayed(r, durationMs.coerceAtLeast(500L))
    }

    /** "20·log10(v/100)"; 100 % = 0.0 dB (bit-perfect). */
    private fun dbLabel(percent: Int): String {
        if (percent >= 100) return "0.0 dB"
        val db = 20.0 * kotlin.math.log10(percent.coerceAtLeast(1) / 100.0)
        return String.format("%.1f dB", db)
    }

    /**
     * Slider vertical minimalista: pista oscura, relleno de acento y thumb
     * blanco. Mapea Y→% y notifica [onChange] en cada arrastre.
     */
    private class VerticalVolumeBar(
        context: Context,
        accentColor: Int,
        private val onChange: (Int) -> Unit
    ) : View(context) {

        var percent: Int = 100
            set(value) {
                field = value.coerceIn(0, 100)
                invalidate()
            }

        private val density = resources.displayMetrics.density
        private fun dp(v: Float): Float = v * density

        private val paintTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF2A2A2A.toInt()
            style = Paint.Style.FILL
        }
        private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            style = Paint.Style.FILL
        }
        private val paintThumb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val barW = dp(5f)
            val padY = dp(10f)
            val top = padY
            val bottom = h - padY
            canvas.drawRoundRect(
                cx - barW / 2f, top, cx + barW / 2f, bottom,
                barW / 2f, barW / 2f, paintTrack
            )
            val usable = bottom - top
            val fillH = usable * percent / 100f
            val fillTop = bottom - fillH
            canvas.drawRoundRect(
                cx - barW / 2f, fillTop, cx + barW / 2f, bottom,
                barW / 2f, barW / 2f, paintFill
            )
            canvas.drawCircle(cx, fillTop, dp(7f), paintThumb)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val h = height.toFloat()
                    val padY = dp(10f)
                    val usable = h - 2f * padY
                    if (usable <= 0f) return true
                    val y = (event.y - padY).coerceIn(0f, usable)
                    val pct = ((1f - y / usable) * 100f).toInt().coerceIn(0, 100)
                    if (pct != percent) {
                        percent = pct
                        onChange(pct)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    performClick()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }
}