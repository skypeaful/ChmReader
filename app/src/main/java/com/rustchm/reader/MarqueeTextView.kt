package com.rustchm.reader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View

/**
 * Custom continuous UTF-8 Marquee / Spinner TextView.
 * Smoothly scrolls long text to the left until the entire text exits the left edge,
 * then re-enters seamlessly from the right edge. Full UTF-8 support (Vietnamese, CJK, etc.).
 */
class MarqueeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1F2937")
        textSize = spToPx(15f)
        typeface = Typeface.DEFAULT
    }

    var text: String = ""
        set(value) {
            field = value
            textWidth = paint.measureText(value)
            offsetX = paddingLeft.toFloat()
            pauseUntilMs = System.currentTimeMillis() + 900L
            requestLayout()
            invalidate()
        }

    var textColor: Int
        get() = paint.color
        set(value) {
            paint.color = value
            invalidate()
        }

    var textSizeSp: Float = 15f
        set(value) {
            field = value
            paint.textSize = spToPx(value)
            textWidth = paint.measureText(text)
            requestLayout()
            invalidate()
        }

    var isBold: Boolean = false
        set(value) {
            field = value
            paint.typeface = if (value) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            textWidth = paint.measureText(text)
            invalidate()
        }

    /** Speed in dp per second */
    var speedDpPerSec: Float = 42f

    /** Always scroll even when text fits, or only when wider than view */
    var alwaysScroll: Boolean = false

    private var textWidth: Float = 0f
    private var offsetX: Float = 0f
    private var lastFrameTimeMs: Long = 0L
    private var pauseUntilMs: Long = 0L

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fm = paint.fontMetrics
        val desiredHeight = (fm.descent - fm.ascent + paddingTop + paddingBottom + dpToPx(6f)).toInt()
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, height)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameTimeMs = System.currentTimeMillis()
        pauseUntilMs = lastFrameTimeMs + 900L
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (text.isEmpty()) return

        val availWidth = (width - paddingLeft - paddingRight).toFloat()
        if (availWidth <= 0f) return

        val fm = paint.fontMetrics
        val baseline = (height - fm.bottom - fm.top) / 2f

        val shouldScroll = alwaysScroll || textWidth > availWidth

        canvas.save()
        canvas.clipRect(paddingLeft, 0, width - paddingRight, height)

        if (!shouldScroll) {
            canvas.drawText(text, paddingLeft.toFloat(), baseline, paint)
            canvas.restore()
            return
        }

        val now = System.currentTimeMillis()
        if (lastFrameTimeMs == 0L) lastFrameTimeMs = now
        val dtSec = ((now - lastFrameTimeMs).coerceIn(0L, 100L)) / 1000f
        lastFrameTimeMs = now

        if (now >= pauseUntilMs) {
            val speedPx = dpToPx(speedDpPerSec)
            offsetX -= speedPx * dtSec
            if (offsetX + textWidth < paddingLeft.toFloat()) {
                offsetX = (width - paddingRight).toFloat()
            }
        }

        canvas.drawText(text, offsetX, baseline, paint)
        canvas.restore()

        postInvalidateOnAnimation()
    }
}
