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

import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.TaskStackListener
import android.app.WindowConfiguration
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.SurfaceControl
import android.window.WindowContainerToken

/**
 * Orchestrates floating windows: it discovers freeform tasks, adopts them into the organizer root
 * task, keeps the chrome in sync and forwards gestures to the window manager.
 *
 * The class is intentionally thin: task management lives in [FloatingWindowOrganizer], views and
 * gestures in [FloatingWindowChrome], geometry and colors in [FloatingWindowStyle].
 */
class FloatingWindowShellController private constructor(private val context: Context) {

    companion object {
        private const val TAG = "FloatingWindowShell"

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

    private class SessionState(
        val chrome: FloatingWindowChrome.Session,
        var token: WindowContainerToken?,
        var leash: SurfaceControl?,
        var lastResizeAt: Long,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val style = FloatingWindowStyle(context)
    private val sessions = HashMap<Int, SessionState>()
    private val adopted = HashSet<Int>()

    private val chrome = FloatingWindowChrome(context, style, object : FloatingWindowChrome.Callbacks {
        override fun onMove(taskId: Int, bounds: Rect) = resize(taskId, bounds, false)
        override fun onMoveFinished(taskId: Int, bounds: Rect) = resize(taskId, bounds, true)
        override fun onResize(taskId: Int, bounds: Rect) = resize(taskId, bounds, false)
        override fun onResizeFinished(taskId: Int, bounds: Rect) = resize(taskId, bounds, true)
        override fun onRestore(taskId: Int) = restore(taskId)
        override fun onClose(taskId: Int) = close(taskId)
        override fun onSurfaceReady(taskId: Int) = embed(taskId)
    })

    private val organizer = FloatingWindowOrganizer(context,
        object : FloatingWindowOrganizer.Callbacks {
            override fun onLeashAvailable(taskInfo: ActivityManager.RunningTaskInfo,
                                          leash: SurfaceControl) {
                onLeash(taskInfo, leash)
            }

            override fun onLeashLost(taskId: Int) {
                destroy(taskId)
            }

            override fun onTaskChanged(taskInfo: ActivityManager.RunningTaskInfo) {
                onTaskInfoChanged(taskInfo)
            }
        }, mainHandler)

    private val atm get() = ActivityTaskManager.getService()

    private fun register() {
        try {
            Settings.Global.putInt(context.contentResolver,
                Settings.Global.DEVELOPMENT_ENABLE_FREEFORM_WINDOWS_SUPPORT, 1)
        } catch (t: Throwable) {
            Log.w(TAG, "cannot enable freeform support", t)
        }

        try {
            atm.registerTaskStackListener(object : TaskStackListener() {
                override fun onTaskStackChanged() = postRefresh()
                override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo?) =
                    postRefresh()
                override fun onTaskRemoved(taskId: Int) = mainHandler.post { destroy(taskId) }
                override fun onTaskDescriptionChanged(taskInfo: ActivityManager.RunningTaskInfo?) =
                    postRefresh()
            })
        } catch (t: Throwable) {
            Log.w(TAG, "cannot register task stack listener", t)
        }

        mainHandler.post(object : Runnable {
            override fun run() {
                refresh()
                mainHandler.postDelayed(this, style.pollMs)
            }
        })

        organizer.start()
        Log.i(TAG, "started")
    }

    private fun postRefresh() {
        mainHandler.post { refresh() }
    }

    private fun isFloatingTask(taskInfo: ActivityManager.RunningTaskInfo): Boolean {
        return taskInfo.configuration.windowConfiguration.windowingMode
            == WindowConfiguration.WINDOWING_MODE_FREEFORM
    }

    private fun refresh() {
        val tasks = try {
            atm.getTasks(Int.MAX_VALUE, false, false, -1)
        } catch (t: Throwable) {
            Log.w(TAG, "getTasks failed", t)
            return
        } ?: return

        val alive = HashSet<Int>()
        for (task in tasks) {
            if (!isFloatingTask(task)) continue
            if (organizer.isRootTask(task.taskId)) continue
            alive.add(task.taskId)

            if (!adopted.contains(task.taskId)) {
                if (organizer.isReady) organizer.adopt(task)
                continue
            }

            val state = sessions[task.taskId]
            val bounds = task.configuration.windowConfiguration.bounds
            if (state == null) {
                val session = chrome.attach(task.taskId, Rect(bounds))
                sessions[task.taskId] = SessionState(session, task.token, null, 0L)
                embed(task.taskId)
            } else {
                state.token = task.token
                if (!chrome.isDragging(state.chrome) && state.chrome.bounds != bounds) {
                    chrome.update(state.chrome, Rect(bounds))
                    embed(task.taskId)
                }
            }
        }

        for (taskId in sessions.keys.toList()) {
            if (!alive.contains(taskId)) destroy(taskId)
        }
        for (taskId in adopted.toList()) {
            if (!alive.contains(taskId)) adopted.remove(taskId)
        }
    }

    private fun onLeash(taskInfo: ActivityManager.RunningTaskInfo, leash: SurfaceControl) {
        val taskId = taskInfo.taskId
        if (organizer.isRootTask(taskId)) return
        if (!isFloatingTask(taskInfo)) return

        val state = sessions[taskId]
        if (state == null) {
            val bounds = taskInfo.configuration.windowConfiguration.bounds
            val session = chrome.attach(taskId, Rect(bounds))
            sessions[taskId] = SessionState(session, taskInfo.token, leash, 0L)
        } else {
            state.leash = leash
            state.token = taskInfo.token
        }
        organizer.applyCornerStyle(leash, style.cornerRadius, style.shadowRadius)
        embed(taskId)
        refresh()
    }

    private fun onTaskInfoChanged(taskInfo: ActivityManager.RunningTaskInfo) {
        val taskId = taskInfo.taskId
        if (!isFloatingTask(taskInfo)) {
            destroy(taskId)
            return
        }
        val state = sessions[taskId] ?: return
        state.token = taskInfo.token
        state.leash?.let { leash ->
            val bounds = taskInfo.configuration.windowConfiguration.bounds
            val sv = state.chrome.surfaceView ?: return
            val parent = try { sv.surfaceControl } catch (t: Throwable) { null } ?: return
            organizer.embed(leash, parent, bounds.width(), bounds.height(),
                style.cornerRadius, style.shadowRadius)
        }
    }

    private fun embed(taskId: Int) {
        val state = sessions[taskId] ?: return
        val leash = state.leash ?: return
        val sv = state.chrome.surfaceView ?: return
        val parent = try { sv.surfaceControl } catch (t: Throwable) { null } ?: return
        val bounds = state.chrome.bounds
        organizer.embed(leash, parent, bounds.width(), bounds.height(),
            style.cornerRadius, style.shadowRadius)
    }

    private fun resize(taskId: Int, bounds: Rect, force: Boolean) {
        val state = sessions[taskId] ?: return
        val now = System.currentTimeMillis()
        if (!force && now - state.lastResizeAt < style.resizeThrottleMs) return
        state.lastResizeAt = now
        try {
            atm.resizeTask(taskId, bounds, ActivityTaskManager.RESIZE_MODE_USER_FORCED)
        } catch (t: Throwable) {
            Log.w(TAG, "resizeTask($taskId) failed", t)
        }
    }

    private fun close(taskId: Int) {
        try {
            atm.removeTask(taskId)
        } catch (t: Throwable) {
            Log.w(TAG, "removeTask($taskId) failed", t)
        }
    }

    private fun restore(taskId: Int) {
        val state = sessions[taskId] ?: return
        val token = state.token
        val dm = context.resources.displayMetrics
        val full = Rect(0, 0, dm.widthPixels, dm.heightPixels)
        if (token != null) {
            organizer.restoreToFullscreen(token, full)
        } else {
            try {
                atm.resizeTask(taskId, full, ActivityTaskManager.RESIZE_MODE_USER_FORCED)
            } catch (t: Throwable) {
                Log.w(TAG, "restore resize failed", t)
            }
        }
        Log.i(TAG, "restore task $taskId to fullscreen")
        mainHandler.postDelayed({ destroy(taskId) }, style.restoreGraceMs)
    }

    private fun destroy(taskId: Int) {
        adopted.remove(taskId)
        sessions.remove(taskId)?.let { chrome.detach(it.chrome) }
    }
}
