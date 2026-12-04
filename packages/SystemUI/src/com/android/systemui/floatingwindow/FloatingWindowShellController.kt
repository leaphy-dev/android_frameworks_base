/*
 * frameworks/base/libs/WindowManager/Shell/src/com/android/wm/shell/floatingwindow/FloatingWindowShellController.kt
 * Decorations and gestures for floating windows.
 *
 * This class only draws the chrome and translates gestures into window manager calls;
 * scaling the task itself is handled by FloatingWindowController in system_server.
 *
 *  - polls the window manager for the current floating task set
 *  - draws a drag handle, a button pill and a resize corner on top of each window
 *  - forwards drags and resizes to {@code IActivityTaskManager.updateFloatingBounds()}
 *  - closes a window through {@code exitFloating()} followed by {@code removeTask()}
 *
 * Self-contained: registered once from SystemUIService, no Dagger involvement.
 */
package com.android.systemui.floatingwindow

import android.app.ActivityTaskManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Slog
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

class FloatingWindowShellController private constructor(private val context: Context) {

    companion object {
        private const val TAG = "FloatingWindowShell"
        private const val GRAB_W_DP = 64
        private const val GRAB_H_DP = 16
        private const val BTN_W_DP = 88
        private const val BTN_H_DP = 34
        private const val CORNER_DP = 40
        private const val MIN_W_DP = 280
        private const val MIN_H_DP = 320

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

    private class Entry(
        val taskId: Int,
        val bounds: Rect,
        val grabber: FrameLayout,
        val buttons: FrameLayout,
        val corner: FrameLayout,
        val grabLp: WindowManager.LayoutParams,
        val btnLp: WindowManager.LayoutParams,
        val cornerLp: WindowManager.LayoutParams,
    )

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    private val known = HashSet<Int>()

    private fun register() {
        // Poll instead of using a callback: a new AIDL interface would have to be
        // added to the frozen framework AIDL surface.
        val tick = object : Runnable {
            override fun run() {
                try {
                    val atm = ActivityTaskManager.getService()
                    val ids = atm.getFloatingTaskIds()
                    val now = ids?.toHashSet() ?: HashSet()
                    for (id in now) {
                        if (!known.contains(id)) {
                            val b = atm.getFloatingBounds(id) ?: continue
                            addChrome(id, Rect(b))
                            known.add(id)
                        } else {
                            val b = atm.getFloatingBounds(id) ?: continue
                            updateChrome(id, Rect(b))
                        }
                    }
                    val gone = known.filter { !now.contains(it) }
                    for (id in gone) {
                        removeChrome(id)
                        known.remove(id)
                    }
                } catch (t: Throwable) {
                    Slog.w(TAG, "poll failed", t)
                }
                mainHandler.postDelayed(this, 500L)
            }
        }
        mainHandler.post(tick)
        Slog.i(TAG, "polling started")
    }


    private fun addChrome(taskId: Int, bounds: Rect) {
        if (entries.containsKey(taskId)) return

        val grabber = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                setColor(0x66FFFFFF.toInt())
                cornerRadius = dp(4).toFloat()
            }
        }
        val grabLp = overlayLp(dp(GRAB_W_DP), dp(GRAB_H_DP), "floating-grab-$taskId")
        grabber.setOnTouchListener(MoveTouch(taskId, bounds))

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = dp(17).toFloat()
            }
        }
        val dots = TextView(context).apply {
            text = "\u22EF"
            setTextColor(0xDDFFFFFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setOnClickListener { toggleMaximize(taskId) }
        }
        val close = TextView(context).apply {
            text = "\u00D7"
            setTextColor(0xDDFFFFFF.toInt())
            textSize = 18f
            gravity = Gravity.CENTER
            setOnClickListener { close(taskId) }
        }
        row.addView(dots, LinearLayout.LayoutParams(dp(44), dp(BTN_H_DP)))
        row.addView(close, LinearLayout.LayoutParams(dp(44), dp(BTN_H_DP)))
        val buttons = FrameLayout(context).apply { addView(row) }
        val btnLp = overlayLp(dp(BTN_W_DP), dp(BTN_H_DP), "floating-btns-$taskId")

        val cornerView = FrameLayout(context).apply {
            addView(TextView(context).apply {
                text = "\u25E2"
                setTextColor(0x88FFFFFF.toInt())
                textSize = 16f
                gravity = Gravity.CENTER
            })
        }
        val cornerLp = overlayLp(dp(CORNER_DP), dp(CORNER_DP), "floating-corner-$taskId")
        cornerView.setOnTouchListener(ResizeTouch(taskId, bounds))

        try {
            wm.addView(grabber, grabLp)
            wm.addView(buttons, btnLp)
            wm.addView(cornerView, cornerLp)
        } catch (t: Throwable) {
            Slog.e(TAG, "addView failed task=$taskId", t)
            return
        }

        val entry = Entry(taskId, bounds, grabber, buttons, cornerView, grabLp, btnLp, cornerLp)
        entries[taskId] = entry
        position(entry)
        Slog.i(TAG, "chrome added task=$taskId bounds=$bounds")
    }

    private fun updateChrome(taskId: Int, bounds: Rect) {
        val e = entries[taskId] ?: return
        e.bounds.set(bounds)
        position(e)
    }

    private fun removeChrome(taskId: Int) {
        val e = entries.remove(taskId) ?: return
        for (v in arrayOf<View>(e.grabber, e.buttons, e.corner)) {
            try {
                wm.removeViewImmediate(v)
            } catch (_: Throwable) {
            }
        }
        Slog.i(TAG, "chrome removed task=$taskId")
    }

    private fun position(e: Entry) {
        val r = e.bounds
        val inset = dp(6)
        e.grabLp.x = r.left + (r.width() - dp(GRAB_W_DP)) / 2
        e.grabLp.y = r.top + inset
        e.btnLp.x = r.right - dp(BTN_W_DP) - inset
        e.btnLp.y = r.top + inset
        e.cornerLp.x = r.right - dp(CORNER_DP)
        e.cornerLp.y = r.bottom - dp(CORNER_DP)
        try {
            wm.updateViewLayout(e.grabber, e.grabLp)
            wm.updateViewLayout(e.buttons, e.btnLp)
            wm.updateViewLayout(e.corner, e.cornerLp)
        } catch (_: Throwable) {
        }
    }

    private fun overlayLp(w: Int, h: Int, title: String): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setTitle(title)
        }


    private inner class MoveTouch(private val taskId: Int, private val bounds: Rect) :
        View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startLeft = 0
        private var startTop = 0

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startLeft = bounds.left
                    startTop = bounds.top
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val left = startLeft + (e.rawX - downX).toInt()
                    val top = startTop + (e.rawY - downY).toInt()
                    bounds.set(left, top, left + bounds.width(), top + bounds.height())
                    position(entries[taskId] ?: return true)
                    // Move locally for responsiveness; throttled update to WM.
                    thumbUpdate(taskId, bounds)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    updateBounds(taskId, bounds)
                    return true
                }
            }
            return false
        }
    }

    private inner class ResizeTouch(private val taskId: Int, private val bounds: Rect) :
        View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startRight = 0
        private var startBottom = 0

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startRight = bounds.right
                    startBottom = bounds.bottom
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val right = maxOf(bounds.left + dp(MIN_W_DP),
                        startRight + (e.rawX - downX).toInt())
                    val bottom = maxOf(bounds.top + dp(MIN_H_DP),
                        startBottom + (e.rawY - downY).toInt())
                    bounds.set(bounds.left, bounds.top, right, bottom)
                    position(entries[taskId] ?: return true)
                    thumbUpdate(taskId, bounds)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    updateBounds(taskId, bounds)
                    return true
                }
            }
            return false
        }
    }

    /** Coarse sync while dragging; the window manager applies the final transform. */
    private var lastThumbAt = 0L
    private fun thumbUpdate(taskId: Int, bounds: Rect) {
        val now = System.currentTimeMillis()
        if (now - lastThumbAt < 80L) return
        lastThumbAt = now
        updateBounds(taskId, bounds)
    }

    private fun updateBounds(taskId: Int, bounds: Rect) {
        try {
            ActivityTaskManager.getService()
                .updateFloatingBounds(taskId, Rect(bounds))
        } catch (t: Throwable) {
            Slog.e(TAG, "updateFloatingBounds failed", t)
        }
    }

    private fun toggleMaximize(taskId: Int) {
        val e = entries[taskId] ?: return
        val dm = context.resources.displayMetrics
        val b = e.bounds
        if (b.width() >= dm.widthPixels - 2 && b.height() >= dm.heightPixels - 2) {
            // Restore to the default centered 80% x 60% rect.
            val w = dm.widthPixels * 8 / 10
            val h = dm.heightPixels * 6 / 10
            val left = (dm.widthPixels - w) / 2
            val top = (dm.heightPixels - h) / 3
            b.set(left, top, left + w, top + h)
        } else {
            b.set(0, 0, dm.widthPixels, dm.heightPixels)
        }
        position(e)
        updateBounds(taskId, b)
    }

    private fun close(taskId: Int) {
        try {
            ActivityTaskManager.getService().exitFloating(taskId)
            ActivityTaskManager.getService().removeTask(taskId)
        } catch (t: Throwable) {
            Slog.e(TAG, "close failed task=$taskId", t)
        }
        removeChrome(taskId)
    }
}
