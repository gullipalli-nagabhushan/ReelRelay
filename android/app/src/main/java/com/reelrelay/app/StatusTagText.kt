package com.reelrelay.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import androidx.core.content.ContextCompat

/** Visual state of an inline tag beside a switch label. */
internal enum class StatusTagKind { FIELD, FOUND, MISSING, CHECKING }

internal data class StatusTagSpec(val text: String, val kind: StatusTagKind)

/**
 * Builds a MaterialSwitch label with small rounded tags after its text.
 *
 * Android's switch keeps its original label and view id, so listeners and
 * source checks do not change while the result is shown inline.
 */
internal fun switchLabelWithTags(
    context: Context,
    label: String,
    tags: List<StatusTagSpec>,
): CharSequence {
    if (tags.isEmpty()) return label
    val builder = SpannableStringBuilder(label)
    for (tag in tags) {
        if (tag.text.isBlank()) continue
        builder.append("  ")
        val start = builder.length
        builder.append(tag.text)
        builder.setSpan(
            StatusTagSpan(context, tag.text, tag.kind),
            start,
            builder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
    }
    return builder
}

private class StatusTagSpan(
    context: Context,
    private val label: String,
    private val kind: StatusTagKind,
) : ReplacementSpan() {

    private val density = context.resources.displayMetrics.density
    private val tagTextSize = android.util.TypedValue.applyDimension(
        android.util.TypedValue.COMPLEX_UNIT_SP,
        9.5f,
        context.resources.displayMetrics,
    )
    private val padHorizontal = 6f * density
    private val padVertical = 1.5f * density
    private val borderWidth = 1f * density
    private val marginEnd = 2f * density

    private val textColor: Int
    private val fillColor: Int
    private val strokeColor: Int

    init {
        val colorRes = when (kind) {
            StatusTagKind.FOUND -> R.color.rr_green
            StatusTagKind.FIELD -> R.color.rr_cyan
            StatusTagKind.MISSING, StatusTagKind.CHECKING -> R.color.rr_muted
        }
        val base = ContextCompat.getColor(context, colorRes)
        textColor = when (kind) {
            StatusTagKind.MISSING -> ContextCompat.getColor(context, R.color.rr_muted)
            else -> base
        }
        fillColor = withAlpha(base, if (kind == StatusTagKind.FOUND) 0x24 else 0x18)
        strokeColor = withAlpha(base, if (kind == StatusTagKind.CHECKING) 0x44 else 0x66)
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = tagTextSize
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = textColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = fillColor
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = borderWidth
        color = strokeColor
    }
    private val rect = RectF()

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun chipWidth(): Float =
        textPaint.measureText(label) + padHorizontal * 2f

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int = (chipWidth() + marginEnd).toInt()

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val width = chipWidth()
        val boxTop = y + paint.fontMetrics.ascent - padVertical
        val boxBottom = y + paint.fontMetrics.descent + padVertical
        rect.set(x, boxTop, x + width, boxBottom)
        val radius = rect.height() / 2f
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        if (kind == StatusTagKind.CHECKING) {
            // Dashed outline keeps the checking state visually quieter.
            strokePaint.pathEffect = android.graphics.DashPathEffect(
                floatArrayOf(2.5f * density, 2f * density),
                0f,
            )
        } else {
            strokePaint.pathEffect = null
        }
        canvas.drawRoundRect(rect, radius, radius, strokePaint)
        val baseline = y + (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f -
            (textPaint.fontMetrics.ascent + textPaint.fontMetrics.descent) / 2f
        canvas.drawText(label, x + padHorizontal, baseline, textPaint)
    }
}
