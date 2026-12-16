package com.yoon.recapapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Drawn over the preview video: the blur band and a sample Burmese subtitle.
 * Both can be dragged up/down with a finger; the fractions are reported back
 * so sliders/settings stay in sync. What you place here is what gets rendered.
 */
class PreviewOverlayView(context: Context) : View(context) {

    var blurEnabled = true
    var blurTop = 0.80f
    var blurHeight = 0.12f
    var subtitleEnabled = true
    var subtitleY = 0.86f
    var subtitleSize = 20
    var videoAspect = 16f / 9f // width / height

    /** Called while dragging: (blurTop, subtitleY) */
    var onMoved: ((Float, Float) -> Unit)? = null

    private val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 30, 30, 30)
    }
    private val blurBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 7)
        textSize = 30f
        isFakeBoldText = true
    }

    private var draggingBlur = false
    private var draggingSubtitle = false
    private var lastTouchY = 0f

    /** The rect the video actually occupies inside this view (letterboxed). */
    private fun videoRect(): RectF {
        val viewAspect = width.toFloat() / height.coerceAtLeast(1)
        return if (videoAspect > viewAspect) {
            val h = width / videoAspect
            RectF(0f, (height - h) / 2f, width.toFloat(), (height + h) / 2f)
        } else {
            val w = height * videoAspect
            RectF((width - w) / 2f, 0f, (width + w) / 2f, height.toFloat())
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = videoRect()
        if (blurEnabled) {
            val top = rect.top + rect.height() * blurTop
            val bottom = rect.top + rect.height() * (blurTop + blurHeight)
            val band = RectF(rect.left, top, rect.right, bottom)
            canvas.drawRect(band, blurPaint)
            canvas.drawRect(band, blurBorder)
            canvas.drawText("BLUR ↕ ဆွဲရွှေ့", rect.left + 14f, top + 36f, labelPaint)
        }
        if (subtitleEnabled) {
            val sample = "မြန်မာစာတန်းထိုး ဒီနေရာမှာ ပေါ်မယ် ↕"
            val textSizePx = rect.height() * subtitleSize / 540f * 2.2f
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = textSizePx
                isFakeBoldText = true
                setShadowLayer(textSizePx * 0.14f, 0f, 2f, Color.BLACK)
            }
            val layout = StaticLayout.Builder
                .obtain(sample, 0, sample.length, paint, (rect.width() * 0.92f).toInt())
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .build()
            val top = rect.top + rect.height() * subtitleY - layout.height / 2f
            val left = rect.left + (rect.width() - layout.width) / 2f
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 0, 0, 0) }
            canvas.drawRoundRect(
                RectF(left - 12f, top - 6f, left + layout.width + 12f, top + layout.height + 6f),
                12f, 12f, bg)
            canvas.save()
            canvas.translate(left, top)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val rect = videoRect()
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                val yFraction = (event.y - rect.top) / rect.height()
                // Subtitle wins if the touch is closer to it than to the blur band centre.
                val blurCentre = blurTop + blurHeight / 2f
                draggingSubtitle = subtitleEnabled &&
                    abs(yFraction - subtitleY) < abs(yFraction - blurCentre) &&
                    abs(yFraction - subtitleY) < 0.09f
                draggingBlur = !draggingSubtitle && blurEnabled &&
                    yFraction in (blurTop - 0.03f)..(blurTop + blurHeight + 0.03f)
                lastTouchY = event.y
                if (draggingBlur || draggingSubtitle) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!draggingBlur && !draggingSubtitle) return false
                val deltaFraction = (event.y - lastTouchY) / rect.height()
                lastTouchY = event.y
                if (draggingBlur) {
                    blurTop = (blurTop + deltaFraction).coerceIn(0f, 1f - blurHeight)
                }
                if (draggingSubtitle) {
                    subtitleY = (subtitleY + deltaFraction).coerceIn(0.05f, 0.97f)
                }
                invalidate()
                onMoved?.invoke(blurTop, subtitleY)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = draggingBlur || draggingSubtitle
                draggingBlur = false
                draggingSubtitle = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return wasDragging
            }
        }
        return super.onTouchEvent(event)
    }
}
