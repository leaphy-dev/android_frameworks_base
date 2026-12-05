/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.floatingwindow

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Chrome of one floating window: a host layer that carries the task surface, a 40dp caption with
 * grip dots and a close button, a rounded "L" resize grip and a bottom pill that restores the task
 * to a regular window when pulled down far enough.
 *
 * The host layer is not touchable, so touches inside the content area reach the task itself; only
 * the caption, the corner grip and the bottom pill are separate touchable overlay windows.
 */
internal class FloatingWindowChrome(
    private val context: Context,
    private val style: FloatingWindowStyle,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onMove(taskId: Int, bounds: Rect)
        fun onMoveFinished(taskId: Int, bounds: Rect)
        fun onResize(taskId: Int, bounds: Rect)
        fun onResizeFinished(taskId: Int, bounds: Rect)
        fun onRestore(taskId: Int)
        fun onClose(taskId: Int)
        fun onSurfaceReady(taskId: Int)
    }

    companion object {
        private const val TAG = "FloatingWindowChrome"
    }

    class Session(val taskId: Int) {
        var bounds = Rect()
        var host: FrameLayout? = null
        var hostLp: WindowManager.LayoutParams? = null
        var surfaceView: SurfaceView? = null
        var caption: FrameLayout? = null
        var captionLp: WindowManager.LayoutParams? = null
        var corner: View? = null
        var cornerLp: WindowManager.LayoutParams? = null
        var bar: View? = null
        var barLp: WindowManager.LayoutParams? = null
        var dragging = false
    }

    private val wm = context.getSystemService(WindowManager::class.java)

    fun attach(taskId: Int, bounds: Rect): Session {
        val session = Session(taskId)
        session.bounds = Rect(bounds)

        val captionH = style.captionHeight
        val host = FrameLayout(context)
        val sv = SurfaceView(context)
        sv.setZOrderMediaOverlay(true)
        host.addView(sv, FrameLayout.LayoutParams(bounds.width(), bounds.height()).apply {
            topMargin = captionH
        })
        session.host = host
        session.surfaceView = sv
        session.hostLp = layoutParams(bounds.width(), bounds.height() + captionH, false)

        val caption = buildCaption(taskId)
        session.caption = caption
        session.captionLp = layoutParams(bounds.width(), captionH, true)

        val corner = CornerGrip(context)
        session.corner = corner
        session.cornerLp = layoutParams(style.cornerGripSize, style.cornerGripSize, true)

        val bar = RestoreBar(context)
        session.bar = bar
        session.barLp = layoutParams(style.barWidth, style.barHeight, true)

        attachDrag(session, caption)
        attachResize(session, corner)
        attachRestore(session, bar)

        try {
            wm.addView(host, session.hostLp)
            wm.addView(caption, session.captionLp)
            wm.addView(corner, session.cornerLp)
            wm.addView(bar, session.barLp)
            position(session, bounds)
            sv.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                    callbacks.onSurfaceReady(taskId)
                }

                override fun surfaceChanged(holder: android.view.SurfaceHolder,
                                            format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {}
            })
        } catch (t: Throwable) {
            Log.w(TAG, "attach($taskId) failed", t)
            detach(session)
        }
        return session
    }

    fun update(session: Session, bounds: Rect) {
        session.bounds = Rect(bounds)
        position(session, bounds)
    }

    fun detach(session: Session) {
        try {
            session.host?.let { wm.removeView(it) }
            session.caption?.let { wm.removeView(it) }
            session.corner?.let { wm.removeView(it) }
            session.bar?.let { wm.removeView(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "detach(${session.taskId}) failed", t)
        }
    }

    fun isDragging(session: Session): Boolean = session.dragging

    private fun layoutParams(w: Int, h: Int, touchable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun statusBarHeight(): Int {
        val metrics: WindowMetrics = wm.currentWindowMetrics
        return metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.statusBars()).top
    }

    private fun position(session: Session, r: Rect) {
        val captionH = style.captionHeight
        val hostY = maxOf(r.top - captionH, statusBarHeight())

        session.hostLp?.let {
            it.width = r.width()
            it.height = r.height() + captionH
            it.x = r.left
            it.y = hostY
        }
        session.captionLp?.let {
            it.width = r.width()
            it.x = r.left
            it.y = hostY
        }
        session.cornerLp?.let {
            it.x = r.right - style.cornerGripSize
            it.y = r.bottom - style.cornerGripSize
        }
        session.barLp?.let {
            it.x = r.centerX() - style.barWidth / 2
            it.y = r.bottom - style.barHeight - style.dp(4)
        }
        try {
            session.hostLp?.let { wm.updateViewLayout(session.host, it) }
            session.captionLp?.let { wm.updateViewLayout(session.caption, it) }
            session.cornerLp?.let { wm.updateViewLayout(session.corner, it) }
            session.barLp?.let { wm.updateViewLayout(session.bar, it) }
        } catch (t: Throwable) {
            Log.w(TAG, "position failed", t)
        }
    }

    private fun buildCaption(taskId: Int): FrameLayout {
        val radius = style.cornerRadius.toFloat()
        val caption = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                // Same radius on all corners: the caption reads as a rounded bar floating above
                // the rounded content card instead of a square seam.
                cornerRadii = floatArrayOf(radius, radius, radius, radius, radius, radius,
                    radius, radius)
                setColor(style.captionColor)
            }
        }

        caption.addView(GripDots(context), FrameLayout.LayoutParams(
            style.gripWidth, style.captionHeight).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            marginStart = style.dp(12)
        })

        caption.addView(TextView(context).apply {
            text = "\u00d7"
            textSize = 16f
            setTextColor(style.captionForeground)
            gravity = Gravity.CENTER
            setOnClickListener { callbacks.onClose(taskId) }
        }, FrameLayout.LayoutParams(style.buttonSize, style.buttonSize).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            marginEnd = style.dp(4)
        })

        return caption
    }

    private fun attachDrag(session: Session, view: View) {
        var startX = 0f
        var startY = 0f
        var startRect = Rect()

        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = ev.rawX
                    startY = ev.rawY
                    startRect = Rect(session.bounds)
                    session.dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(startRect)
                    r.offset((ev.rawX - startX).toInt(), (ev.rawY - startY).toInt())
                    clamp(r)
                    update(session, r)
                    callbacks.onMove(session.taskId, r)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    session.dragging = false
                    callbacks.onMoveFinished(session.taskId, session.bounds)
                    true
                }
                else -> false
            }
        }
    }

    private fun attachResize(session: Session, view: View) {
        var startX = 0f
        var startY = 0f
        var startRect = Rect()

        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = ev.rawX
                    startY = ev.rawY
                    startRect = Rect(session.bounds)
                    session.dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(startRect)
                    r.right = maxOf(r.left + style.minWidth,
                        startRect.right + (ev.rawX - startX).toInt())
                    r.bottom = maxOf(r.top + style.minHeight,
                        startRect.bottom + (ev.rawY - startY).toInt())
                    clamp(r)
                    update(session, r)
                    callbacks.onResize(session.taskId, r)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    session.dragging = false
                    callbacks.onResizeFinished(session.taskId, session.bounds)
                    true
                }
                else -> false
            }
        }
    }

    private fun attachRestore(session: Session, view: View) {
        var startY = 0f
        var triggered = false
        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = ev.rawY
                    triggered = false
                    view.animate().cancel()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (ev.rawY - startY).coerceAtLeast(0f)
                    view.translationY = dy
                    view.alpha = (1f - dy / (style.restoreDrag * 1.4f)).coerceIn(0.35f, 1f)
                    if (!triggered && dy >= style.restoreDrag) {
                        triggered = true
                        callbacks.onRestore(session.taskId)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!triggered) {
                        view.animate().translationY(0f).alpha(1f).setDuration(160L).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun clamp(r: Rect) {
        val dm = context.resources.displayMetrics
        val w = r.width()
        val h = r.height()
        if (r.left < 0) r.offsetTo(0, r.top)
        if (r.top < 0) r.offsetTo(r.left, 0)
        if (r.right > dm.widthPixels) r.offsetTo(dm.widthPixels - w, r.top)
        if (r.bottom > dm.heightPixels) r.offsetTo(r.left, dm.heightPixels - h)
    }

    private inner class GripDots(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = style.gripColor }
        private val radius = style.dp(2).toFloat()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cy = height / 2f
            val cx = width / 2f
            val gap = radius * 4f
            for (i in -1..1) canvas.drawCircle(cx + i * gap, cy, radius, paint)
        }
    }

    private inner class CornerGrip(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = style.dp(2).toFloat() + 0.5f
            strokeCap = Paint.Cap.ROUND
            color = (resolveAccent() and 0x00FFFFFF) or (style.cornerAlpha shl 24)
        }
        private val path = Path()

        private fun resolveAccent(): Int {
            val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorAccent))
            val c = ta.getColor(0, 0xFFFFFFFF.toInt())
            ta.recycle()
            return c
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = paint.strokeWidth
            val r = style.dp(10).toFloat()
            val right = width - inset
            val bottom = height - inset
            path.reset()
            path.moveTo(right, height * 0.30f)
            path.lineTo(right, bottom - r)
            path.quadTo(right, bottom, right - r, bottom)
            path.lineTo(width * 0.30f, bottom)
            canvas.drawPath(path, paint)
        }
    }

    private inner class RestoreBar(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = (resolveAccent() and 0x00FFFFFF) or (style.restoreAlpha shl 24)
        }
        private val pillW = style.barPillWidth.toFloat()
        private val pillH = style.barPillHeight.toFloat()
        private val radius = pillH / 2f

        private fun resolveAccent(): Int {
            val ta = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorAccent))
            val c = ta.getColor(0, 0xFFFFFFFF.toInt())
            ta.recycle()
            return c
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val left = (width - pillW) / 2f
            val top = (height - pillH) / 2f
            canvas.drawRoundRect(left, top, left + pillW, top + pillH, radius, radius, paint)
        }
    }
}
