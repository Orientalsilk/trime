/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.handwriting

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.google.mlkit.vision.digitalink.recognition.Ink
import splitties.dimensions.dp

/**
 * Touch writing canvas that records ML Kit [Ink.Stroke] points and triggers recognition
 * after a brief pause when the finger lifts.
 */
class HandwritingCanvasView(
    context: Context,
) : View(context) {
    var onInkReady: ((Ink, Float, Float) -> Unit)? = null
    var recognizeDelayMs: Long = 500L

    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#222222")
            style = Paint.Style.STROKE
            strokeWidth = context.dp(4f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private val guidePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(36, 128, 128, 128)
            style = Paint.Style.STROKE
            strokeWidth = context.dp(1f)
        }

    private val paths = ArrayList<Path>()
    private val strokes = ArrayList<Ink.Stroke>()
    private var currentPath: Path? = null
    private var currentStroke: Ink.Stroke.Builder? = null

    private val handler = Handler(Looper.getMainLooper())
    private val triggerRecognize =
        Runnable {
            if (strokes.isEmpty()) return@Runnable
            val ink =
                Ink
                    .builder()
                    .apply { strokes.forEach { addStroke(it) } }
                    .build()
            onInkReady?.invoke(ink, width.toFloat().coerceAtLeast(1f), height.toFloat().coerceAtLeast(1f))
        }

    fun applyColors(
        strokeColor: Int,
        backgroundColor: Int,
    ) {
        strokePaint.color = strokeColor
        setBackgroundColor(backgroundColor)
        invalidate()
    }

    fun clear() {
        handler.removeCallbacks(triggerRecognize)
        paths.clear()
        strokes.clear()
        currentPath = null
        currentStroke = null
        invalidate()
    }

    fun undo() {
        handler.removeCallbacks(triggerRecognize)
        if (paths.isNotEmpty()) paths.removeAt(paths.lastIndex)
        if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex)
        invalidate()
        if (strokes.isNotEmpty()) {
            handler.postDelayed(triggerRecognize, recognizeDelayMs)
        }
    }

    fun hasStrokes(): Boolean = strokes.isNotEmpty()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val t = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                handler.removeCallbacks(triggerRecognize)
                parent?.requestDisallowInterceptTouchEvent(true)
                val path = Path().apply { moveTo(x, y) }
                currentPath = path
                paths.add(path)
                currentStroke = Ink.Stroke.builder().apply { addPoint(Ink.Point.create(x, y, t)) }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                currentPath?.lineTo(x, y)
                currentStroke?.addPoint(Ink.Point.create(x, y, t))
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                currentStroke?.let {
                    it.addPoint(Ink.Point.create(x, y, t))
                    strokes.add(it.build())
                }
                currentPath?.lineTo(x, y)
                currentStroke = null
                currentPath = null
                invalidate()
                handler.postDelayed(triggerRecognize, recognizeDelayMs)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawLine(0f, h / 2f, w, h / 2f, guidePaint)
        canvas.drawLine(w / 2f, 0f, w / 2f, h, guidePaint)
        for (path in paths) {
            canvas.drawPath(path, strokePaint)
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(triggerRecognize)
        super.onDetachedFromWindow()
    }
}
