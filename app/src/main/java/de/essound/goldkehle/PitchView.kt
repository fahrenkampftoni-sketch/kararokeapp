package de.essound.goldkehle

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Tonhöhenanzeige: erkannte Note, Abweichung in Cent und laufende Tonhöhenkurve.
 * Wird in der App eingebettet und als schwebendes Overlay über anderen Apps verwendet.
 *
 * @param overlay true = schwebendes Fenster (verschiebbar, Schließen-Kreuz, Antippen klappt die Kurve ein)
 */
@SuppressLint("ViewConstructor")
class PitchView(context: Context, private val overlay: Boolean) : View(context) {

    var germanNames = true
        set(value) {
            field = value
            invalidate()
        }

    /** Overlay: Beginn einer Verschiebung */
    var onDragStart: (() -> Unit)? = null

    /** Overlay: Verschiebung seit Beginn in Pixeln */
    var onDrag: ((Int, Int) -> Unit)? = null

    /** Overlay: Schließen-Kreuz angetippt */
    var onClose: (() -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private var compact = false

    private val historySize = 150                       // 150 × 40 ms = 6 Sekunden
    private val history = FloatArray(historySize) { Float.NaN }
    private var head = 0
    private var shown = Float.NaN                       // angezeigte Tonhöhe (MIDI-Notennummer, gebrochen)
    private var silentFrames = 0
    private var center = 57f                            // Mitte der Kurvenanzeige (MIDI)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }

    private val poll = object : Runnable {
        override fun run() {
            sample()
            invalidate()
            postDelayed(this, 40)
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        removeCallbacks(poll)
        if (visibility == VISIBLE) post(poll)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(poll)
        super.onDetachedFromWindow()
    }

    private fun sample() {
        val hz = if (EngineState.running) NativeEngine.readPitch() else 0f
        val midi = if (hz > 0f) (69.0 + 12.0 * ln(hz / 440.0) / ln(2.0)).toFloat() else Float.NaN
        history[head] = midi
        head = (head + 1) % historySize
        if (midi.isNaN()) {
            silentFrames++
            if (silentFrames > 8) shown = Float.NaN     // Anzeige kurz halten, dann löschen
        } else {
            silentFrames = 0
            shown = if (!shown.isNaN() && abs(midi - shown) < 1f) shown + 0.5f * (midi - shown) else midi
            if (abs(midi - center) > 4f) center += (midi - center) * 0.15f
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (250 * dp).toInt()
        val h = ((if (compact) 60 else 170) * dp).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    private fun noteName(note: Int): String {
        val names = if (germanNames) NAMES_DE else NAMES_INT
        return names[((note % 12) + 12) % 12] + (note / 12 - 1)
    }

    private fun centsColor(cents: Float): Int = when {
        abs(cents) <= 15f -> 0xFF43A047.toInt()
        abs(cents) <= 30f -> 0xFFFDD835.toInt()
        else -> 0xFFE53935.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // Hintergrund
        paint.style = Paint.Style.FILL
        paint.color = if (overlay) 0xD9101018.toInt() else 0xFF15151C.toInt()
        canvas.drawRoundRect(0f, 0f, w, h, 12 * dp, 12 * dp, paint)

        val voiced = !shown.isNaN()
        val note = if (voiced) shown.roundToInt() else 0
        val cents = if (voiced) (shown - note) * 100f else 0f

        // Note
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 30 * sp
        textPaint.color = if (voiced) centsColor(cents) else 0xFF777777.toInt()
        canvas.drawText(if (voiced) noteName(note) else "–", 12 * dp, 40 * dp, textPaint)

        // Abweichungs-Balken (-50 … +50 Cent)
        val barL = 92 * dp
        val barR = w - (if (overlay) 40 else 12) * dp
        val barY = 22 * dp
        paint.color = 0xFF3A3A44.toInt()
        canvas.drawRoundRect(barL, barY - 4 * dp, barR, barY + 4 * dp, 4 * dp, 4 * dp, paint)
        val mid = (barL + barR) / 2f
        val zone = (barR - barL) * 0.15f                 // ±15 Cent = "getroffen"
        paint.color = 0xFF2E5E31.toInt()
        canvas.drawRect(mid - zone, barY - 4 * dp, mid + zone, barY + 4 * dp, paint)
        paint.color = 0xFFAAAAAA.toInt()
        canvas.drawRect(mid - 0.75f * dp, barY - 8 * dp, mid + 0.75f * dp, barY + 8 * dp, paint)
        if (voiced) {
            val x = mid + (cents / 50f).coerceIn(-1f, 1f) * (barR - barL) / 2f
            paint.color = centsColor(cents)
            canvas.drawCircle(x, barY, 7 * dp, paint)
        }
        textPaint.typeface = Typeface.DEFAULT
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = 13 * sp
        textPaint.color = 0xFFDDDDDD.toInt()
        val centsText = when {
            !voiced -> "kein Ton"
            abs(cents) < 0.5f -> "±0 Cent"
            else -> "%+.0f Cent %s".format(cents, if (cents > 0) "zu hoch" else "zu tief")
        }
        canvas.drawText(centsText, mid, 50 * dp, textPaint)

        // Schließen-Kreuz
        if (overlay) {
            textPaint.textSize = 22 * sp
            textPaint.color = 0xFFBBBBBB.toInt()
            canvas.drawText("×", w - 20 * dp, 30 * dp, textPaint)
        }

        if (compact) return

        // Tonhöhenkurve
        val gl = 30 * dp
        val gr = w - 8 * dp
        val gt = 64 * dp
        val gb = h - 8 * dp
        val range = 13f                                  // sichtbare Halbtöne
        val low = center - range / 2f
        fun yOf(m: Float) = gb - (m - low) / range * (gb - gt)

        textPaint.textAlign = Paint.Align.RIGHT
        textPaint.textSize = 9 * sp
        textPaint.color = 0xFF999999.toInt()
        paint.strokeWidth = 1f
        for (n in ceil(low).toInt()..floor(low + range).toInt()) {
            val natural = NAMES_INT[((n % 12) + 12) % 12].length == 1
            val y = yOf(n.toFloat())
            paint.color = if (natural) 0xFF44444E.toInt() else 0xFF2A2A32.toInt()
            canvas.drawLine(gl, y, gr, y, paint)
            if (natural) canvas.drawText(noteName(n), gl - 4 * dp, y + 3 * sp, textPaint)
        }

        canvas.save()
        canvas.clipRect(gl, gt, gr, gb)
        paint.strokeWidth = 1.5f * dp
        paint.color = LINE_COLOR
        paint.strokeCap = Paint.Cap.ROUND
        val step = (gr - gl) / (historySize - 1)
        for (i in 1 until historySize) {
            val a = history[(head + i - 1) % historySize]
            val b = history[(head + i) % historySize]
            if (b.isNaN()) continue
            val x = gl + i * step
            if (!a.isNaN() && abs(a - b) < 1.5f) canvas.drawLine(x - step, yOf(a), x, yOf(b), paint)
            else canvas.drawPoint(x, yOf(b), paint)
        }
        canvas.restore()
        paint.strokeCap = Paint.Cap.BUTT
    }

    // ---- Bedienung (nur Overlay): ziehen = verschieben, antippen = ein-/ausklappen, × = schließen
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!overlay) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                dragging = false
                onDragStart?.invoke()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                if (dragging) onDrag?.invoke(dx.toInt(), dy.toInt())
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    if (event.x > width - 44 * dp && event.y < 48 * dp) {
                        onClose?.invoke()
                    } else {
                        compact = !compact
                        requestLayout()
                        invalidate()
                    }
                }
            }
        }
        return true
    }

    companion object {
        private const val LINE_COLOR = 0xFFFFB74D.toInt()
        private val NAMES_INT = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
        private val NAMES_DE = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "H")
    }
}
