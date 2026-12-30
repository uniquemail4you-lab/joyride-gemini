package inc.`fun`.joyride.skydive

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Sleek draggable floating control pill with live voice bars, transcript, mute, pause, and stop. */
internal class SkydiveControlPill(
    context: Context,
    private val showCaptions: Boolean,
    private val onToggleMute: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onOpenCommand: () -> Unit,
    private val onStop: () -> Unit,
    private val onDrag: (dx: Float, dy: Float) -> Unit
) : LinearLayout(context) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).roundToInt()

    private val bars = SpectrumView(context)
    private val label = TextView(context).apply {
        text = "Connecting…"
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = dp(148)
        includeFontPadding = false
        setPadding(dp(7), 0, dp(7), 0)
    }
    private val cmdBtn = chip("Cmd", 0xff2563eb.toInt()) { onOpenCommand() }
    private val muteBtn = chip("Mic", 0xff2b2d38.toInt()) { onToggleMute() }
    private val pauseBtn = chip("Live", 0xff1e4d36.toInt()) { onTogglePause() }
    private val stopBtn = chip("Stop", 0xffc62828.toInt()) { onStop() }

    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(11), dp(7), dp(7), dp(7))
        background = GradientDrawable().apply {
            setColor(0xe611131b.toInt())
            cornerRadius = dp(100).toFloat()
            setStroke(maxOf(1, dp(1)), 0x44ffffff)
        }
        elevation = dp(8).toFloat()
        addView(bars, LayoutParams(dp(24), dp(18)))
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(cmdBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) })
        addView(muteBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) })
        addView(pauseBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28)).apply { marginEnd = dp(4) })
        addView(stopBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(28)))
        setMuted(false)
        setPaused(false)
    }

    private fun chip(text: String, bg: Int, onClick: () -> Unit) = TextView(context).apply {
        this.text = text
        textSize = 11f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        setPadding(dp(9), 0, dp(9), 0)
        background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(100).toFloat()
        }
        setOnClickListener { onClick() }
    }

    fun setStatus(text: String) {
        if (text.isNotBlank()) label.text = text
    }

    fun setTranscript(text: String) {
        if (!showCaptions) return
        val clean = text.replace('\n', ' ').trim()
        if (clean.isNotEmpty()) label.text = clean
    }

    fun setLevels(levels: DoubleArray, speaking: Boolean) {
        bars.update(levels, speaking)
    }

    fun setMuted(muted: Boolean) {
        muteBtn.text = if (muted) "Muted" else "Mic"
        (muteBtn.background as? GradientDrawable)?.setColor(
            if (muted) 0xffd97706.toInt() else 0xff2b2d38.toInt()
        )
    }

    fun setPaused(paused: Boolean) {
        pauseBtn.text = if (paused) "Paused" else "Live"
        (pauseBtn.background as? GradientDrawable)?.setColor(
            if (paused) 0xff5c4b8a.toInt() else 0xff1e4d36.toInt()
        )
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.hypot(ev.rawX - downX, ev.rawY - downY) > dp(10)) {
                    dragging = true
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                downX = event.rawX
                downY = event.rawY
                onDrag(dx, dy)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private class SpectrumView(context: Context) : View(context) {
        private val heights = FloatArray(VoiceSpectrum.BANDS) { 0.2f }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private var speaking = false

        fun update(levels: DoubleArray, isJoySpeaking: Boolean) {
            speaking = isJoySpeaking
            for (i in heights.indices) {
                val target = levels.getOrNull(i)?.toFloat()?.coerceIn(0.15f, 1f) ?: 0.15f
                heights[i] = heights[i] * 0.4f + target * 0.6f
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val count = heights.size
            val gap = width.toFloat() / count
            paint.strokeWidth = gap * 0.56f
            paint.color = if (speaking) 0xff8ab4ff.toInt() else 0xff5eead4.toInt()
            val midY = height / 2f
            val maxHalf = height * 0.44f
            for (i in 0 until count) {
                val x = gap * i + gap / 2f
                val half = (heights[i] * maxHalf).coerceAtLeast(paint.strokeWidth / 2f)
                canvas.drawLine(x, midY - half, x, midY + half, paint)
            }
        }
    }
}
