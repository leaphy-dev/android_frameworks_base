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

import android.app.ActivityTaskManager
import android.app.TaskInfo
import android.app.WindowConfiguration
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.window.TaskStackListener

/**
 * Chrome and gestures for freeform tasks.
 *
 * Tasks are real freeform windows: the window manager owns their bounds, the app re-lays
 * out when they change and touch input reaches the app directly. This controller only adds
 * a drag handle, a close button and a resize corner on top of every freeform task, and
 * forwards gestures to ActivityTaskManager.resizeTask() / removeTask().
 */
class FloatingWindowShellController private constructor(private val context: Context) {

    companion object {
        private const val TAG = "FloatingWindowShell"
        private const val GRAB_W_DP = 64
        private const val GRAB_H_DP = 6
        private const val CLOSE_DP = 34
        private const val CORNER_DP = 36
        private const val MIN_W_DP = 280
        private const val MIN_H_DP = 320
        private const val EDGE_INSET_DP = 6
        private const val POLL_MS = 2000L
        private const val RESIZE_THROTTLE_MS = 16L

        @Volatile
        private var sInstance: FloatingWindowShellController? = null

        /** Registers the controller once; called during SystemUI startup. */
        @JvmStatic
        fun start(context: Context) {
            if (sInstance != null) return
            synchronized(FloatingWindowShellController::class.java) {
                if (sInstance != null) return
                val c = FloatingWindowShellController(context.applicationContext)
                sInstance = c
                c.register()
            }
        }
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val entries = HashMap<Int, Entry>()

    private val atm get() = ActivityTaskManager.getService()

    private class Entry(val taskId: Int) {
        var bounds = Rect()
        var grabber: FrameLayout? = null
        var close: FrameLayout? = null
        var corner: FrameLayout? = null
        var grabLp: WindowManager.LayoutParams? = null
        var closeLp: WindowManager.LayoutParams? = null
        var cornerLp: WindowManager.LayoutParams? = null
        var dragging = false
        var lastResizeAt = 0L
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private fun register() {
        try {
            Settings.Global.putInt(context.contentResolver,
                Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT, 1)
        } catch (t: Throwable) {
            Log.w(TAG, "cannot enable freeform support", t)
        }

        try {
            atm.registerTaskStackListener(object : TaskStackListener() {
                override fun onTaskStackChanged() = refresh()
                override fun onTaskMovedToFront(taskInfo: TaskInfo?) = refresh()
                override fun onTaskRemoved(taskId: Int) = removeChrome(taskId)
                override fun onTaskDescriptionChanged(taskInfo: TaskInfo?) = refresh()
            })
        } catch (t: Throwable) {
            Log.w(TAG, "cannot register task stack listener", t)
        }

        val tick = object : Runnable {
            override fun run() {
                refresh()
                mainHandler.postDelayed(this, POLL_MS)
            }
        }
        mainHandler.post(tick)
        Log.i(TAG, "started")
    }

    private fun refresh() {
        val tasks = try {
            atm.getTasks(Int.MAX_VALUE, false)
        } catch (t: Throwable) {
            Log.w(TAG, "getTasks failed", t)
            return
        } ?: return

        val alive = HashSet<Int>()
        for (task in tasks) {
            if (task.windowingMode != WindowConfiguration.WINDOWING_MODE_FREEFORM) continue
            alive.add(task.taskId)
            val entry = entries[task.taskId]
            if (entry == null) {
                addChrome(task.taskId, Rect(task.bounds))
            } else if (!entry.dragging && entry.bounds != task.bounds) {
                moveChrome(entry, Rect(task.bounds))
            }
        }
        for (id in entries.keys.toList()) {
            if (!alive.contains(id)) removeChrome(id)
        }
    }

    private fun layoutParams(w: Int, h: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    private fun addChrome(taskId: Int, bounds: Rect) {
        if (entries.containsKey(taskId)) return

        val entry = Entry(taskId)
        entry.bounds = Rect(bounds)

        entry.grabber = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(GRAB_H_DP).toFloat() / 2
                setColor(0x99FFFFFF.toInt())
            }
        }
        entry.close = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(CLOSE_DP).toFloat() / 2
                setColor(0xCC202124.toInt())
            }
            addView(TextView(context).apply {
                text = "\u00d7"
                textSize = 18f
                setTextColor(0xFFFFFFFF.toInt())
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        entry.corner = FrameLayout(context)

        entry.grabLp = layoutParams(dp(GRAB_W_DP), dp(GRAB_H_DP))
        entry.closeLp = layoutParams(dp(CLOSE_DP), dp(CLOSE_DP))
        entry.cornerLp = layoutParams(dp(CORNER_DP), dp(CORNER_DP))

        attachDrag(entry, entry.grabber!!)
        attachResize(entry, entry.corner!!)
        entry.close!!.setOnClickListener {
            try {
                atm.removeTask(taskId)
            } catch (t: Throwable) {
                Log.w(TAG, "removeTask($taskId) failed", t)
            }
        }

        try {
            wm.addView(entry.grabber, entry.grabLp)
            wm.addView(entry.close, entry.closeLp)
            wm.addView(entry.corner, entry.cornerLp)
            entries[taskId] = entry
            positionChrome(entry, bounds)
        } catch (t: Throwable) {
            Log.w(TAG, "addChrome($taskId) failed", t)
            removeChrome(taskId)
        }
    }

    private fun positionChrome(entry: Entry, r: Rect) {
        val inset = dp(EDGE_INSET_DP)
        entry.grabLp?.let {
            it.x = r.left + (r.width() - dp(GRAB_W_DP)) / 2
            it.y = maxOf(r.top - dp(GRAB_H_DP), 0)
        }
        entry.closeLp?.let {
            it.x = r.right - dp(CLOSE_DP) - inset
            it.y = r.top + inset
        }
        entry.cornerLp?.let {
            it.x = r.right - dp(CORNER_DP)
            it.y = r.bottom - dp(CORNER_DP)
        }
        try {
            entry.grabLp?.let { wm.updateViewLayout(entry.grabber, it) }
            entry.closeLp?.let { wm.updateViewLayout(entry.close, it) }
            entry.cornerLp?.let { wm.updateViewLayout(entry.corner, it) }
        } catch (t: Throwable) {
            Log.w(TAG, "positionChrome failed", t)
        }
    }

    private fun moveChrome(entry: Entry, r: Rect) {
        entry.bounds = Rect(r)
        positionChrome(entry, r)
    }

    private fun removeChrome(taskId: Int) {
        val entry = entries.remove(taskId) ?: return
        try {
            entry.grabber?.let { wm.removeView(it) }
            entry.close?.let { wm.removeView(it) }
            entry.corner?.let { wm.removeView(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "removeChrome($taskId) failed", t)
        }
    }

    private fun attachDrag(entry: Entry, handle: View) {
        var startRawX = 0f
        var startRawY = 0f
        var startRect = Rect()

        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startRect = Rect(entry.bounds)
                    entry.dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(startRect)
                    r.offset((ev.rawX - startRawX).toInt(), (ev.rawY - startRawY).toInt())
                    clampToDisplay(r)
                    moveChrome(entry, r)
                    requestResize(entry, r)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    entry.dragging = false
                    requestResize(entry, entry.bounds, force = true)
                    true
                }
                else -> false
            }
        }
    }

    private fun attachResize(entry: Entry, handle: View) {
        var startRawX = 0f
        var startRawY = 0f
        var startRect = Rect()

        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startRect = Rect(entry.bounds)
                    entry.dragging = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val r = Rect(startRect)
                    r.right = maxOf(r.left + dp(MIN_W_DP),
                        startRect.right + (ev.rawX - startRawX).toInt())
                    r.bottom = maxOf(r.top + dp(MIN_H_DP),
                        startRect.bottom + (ev.rawY - startRawY).toInt())
                    clampToDisplay(r)
                    moveChrome(entry, r)
                    requestResize(entry, r)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    entry.dragging = false
                    requestResize(entry, entry.bounds, force = true)
                    true
                }
                else -> false
            }
        }
    }

    private fun clampToDisplay(r: Rect) {
        val dm = context.resources.displayMetrics
        val w = r.width()
        val h = r.height()
        if (r.left < 0) r.offsetTo(0, r.top)
        if (r.top < 0) r.offsetTo(r.left, 0)
        if (r.right > dm.widthPixels) r.offsetTo(dm.widthPixels - w, r.top)
        if (r.bottom > dm.heightPixels) r.offsetTo(r.left, dm.heightPixels - h)
    }

    private fun requestResize(entry: Entry, rect: Rect, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - entry.lastResizeAt < RESIZE_THROTTLE_MS) return
        entry.lastResizeAt = now
        entry.bounds = Rect(rect)
        try {
            atm.resizeTask(entry.taskId, rect, ActivityTaskManager.RESIZE_MODE_USER_FORCED)
        } catch (t: Throwable) {
            Log.w(TAG, "resizeTask(${entry.taskId}) failed", t)
        }
    }
}
