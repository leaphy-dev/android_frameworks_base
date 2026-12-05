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
import android.app.WindowConfiguration
import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.util.Log
import android.view.SurfaceControl
import android.window.TaskAppearedInfo
import android.window.TaskCreationParams
import android.window.TaskOrganizer
import android.window.WindowContainerToken
import android.window.WindowContainerTransaction
import android.window.WindowOrganizer

/**
 * Owns the task organizer and the root task that every floating window lives in.
 *
 * Only tasks that this organizer created or adopted are ever touched; tasks of other windowing
 * modes are reported to the callback untouched so nothing in the system is disturbed.
 */
internal class FloatingWindowOrganizer(
    private val context: Context,
    private val callbacks: Callbacks,
    private val mainHandler: Handler,
) {
    interface Callbacks {
        fun onLeashAvailable(taskInfo: ActivityManager.RunningTaskInfo, leash: SurfaceControl)
        fun onLeashLost(taskId: Int)
        fun onTaskChanged(taskInfo: ActivityManager.RunningTaskInfo)
    }

    companion object {
        private const val TAG = "FloatingWindowOrganizer"
        private const val ROOT_NAME = "FloatingWindowRoot"
    }

    private val controller = WindowOrganizer()
    private var organizer: TaskOrganizer? = null
    private var rootTaskId = -1

    var rootToken: WindowContainerToken? = null
        private set

    val isReady: Boolean get() = organizer != null && rootToken != null

    fun start() {
        if (organizer != null) return
        val org = object : TaskOrganizer() {
            override fun onTaskAppeared(taskInfo: ActivityManager.RunningTaskInfo,
                                        leash: SurfaceControl) {
                mainHandler.post { callbacks.onLeashAvailable(taskInfo, leash) }
            }

            override fun onTaskVanished(taskInfo: ActivityManager.RunningTaskInfo) {
                mainHandler.post { callbacks.onLeashLost(taskInfo.taskId) }
            }

            override fun onTaskInfoChanged(taskInfo: ActivityManager.RunningTaskInfo) {
                mainHandler.post { callbacks.onTaskChanged(taskInfo) }
            }
        }
        try {
            val appeared: List<TaskAppearedInfo> = org.registerOrganizer()
            organizer = org
            for (info in appeared) callbacks.onLeashAvailable(info.taskInfo, info.leash)
            createRootTask(org)
        } catch (t: Throwable) {
            Log.w(TAG, "registerOrganizer failed", t)
        }
    }

    private fun createRootTask(org: TaskOrganizer) {
        try {
            val params = TaskCreationParams.Builder()
                .setName(ROOT_NAME)
                .setWindowingMode(WindowConfiguration.WINDOWING_MODE_FREEFORM)
                .setOnTop(true)
                .build()
            val appeared = org.createTask(params)
            rootTaskId = appeared.taskInfo.taskId
            rootToken = appeared.taskInfo.token
            SurfaceControl.Transaction().apply {
                setAlpha(appeared.leash, 1f)
                apply()
            }
            val dm = context.resources.displayMetrics
            val wct = WindowContainerTransaction()
            rootToken?.let { wct.setBounds(it, Rect(0, 0, dm.widthPixels, dm.heightPixels)) }
            controller.applyTransaction(wct)
            Log.i(TAG, "root task created id=$rootTaskId")
        } catch (t: Throwable) {
            rootTaskId = -1
            Log.w(TAG, "createRootTask failed", t)
        }
    }

    fun isRootTask(taskId: Int): Boolean = taskId == rootTaskId

    /** Moves a freeform task into our root task so its surface is handed to this organizer. */
    fun adopt(taskInfo: ActivityManager.RunningTaskInfo) {
        val root = rootToken ?: return
        val token = taskInfo.token ?: return
        try {
            val bounds = taskInfo.configuration.windowConfiguration.bounds
            val wct = WindowContainerTransaction()
            wct.reparent(token, root)
            wct.setWindowingMode(token, WindowConfiguration.WINDOWING_MODE_FREEFORM)
            wct.setBounds(token, Rect(bounds))
            controller.applyTransaction(wct)
            Log.i(TAG, "adopted task ${taskInfo.taskId}")
        } catch (t: Throwable) {
            Log.w(TAG, "adopt(${taskInfo.taskId}) failed", t)
        }
    }

    /** Sends the task back to the display as a regular fullscreen window. */
    fun restoreToFullscreen(token: WindowContainerToken, bounds: Rect) {
        try {
            val wct = WindowContainerTransaction()
            wct.reparent(token, null, true)
            wct.setWindowingMode(token, WindowConfiguration.WINDOWING_MODE_FULLSCREEN)
            wct.setBounds(token, bounds)
            controller.applyTransaction(wct)
        } catch (t: Throwable) {
            Log.w(TAG, "restoreToFullscreen failed", t)
        }
    }

    fun applyCornerStyle(leash: SurfaceControl, radius: Int, shadow: Int) {
        try {
            SurfaceControl.Transaction().apply {
                setCornerRadius(leash, radius.toFloat())
                setShadowRadius(leash, shadow.toFloat())
                apply()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "applyCornerStyle failed", t)
        }
    }

    /** Embeds a task surface under the given parent, cropped to the content size. */
    fun embed(leash: SurfaceControl, parent: SurfaceControl, width: Int, height: Int,
              radius: Int, shadow: Int): Boolean {
        return try {
            SurfaceControl.Transaction().apply {
                reparent(leash, parent)
                setPosition(leash, 0f, 0f)
                setMatrix(leash, android.graphics.Matrix(), floatArrayOf(
                    1f, 0f, 0f,
                    0f, 1f, 0f,
                    0f, 0f, 1f))
                setCrop(leash, Rect(0, 0, width, height))
                setCornerRadius(leash, radius.toFloat())
                setShadowRadius(leash, shadow.toFloat())
                apply()
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "embed failed", t)
            false
        }
    }
}
