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

/**
 * Single source of truth for the geometry, colors and timing of floating window chrome.
 * Values follow the platform flexible window proportions.
 */
internal class FloatingWindowStyle(context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(value: Int): Int = (value * density).toInt()

    val captionHeight: Int get() = dp(40)
    val buttonSize: Int get() = dp(40)
    val gripWidth: Int get() = dp(44)
    val cornerGripSize: Int get() = dp(36)
    val cornerRadius: Int get() = dp(16)
    val shadowRadius: Int get() = dp(10)
    val minWidth: Int get() = dp(280)
    val minHeight: Int get() = dp(320)

    val barWidth: Int get() = dp(96)
    val barHeight: Int get() = dp(24)
    val barPillWidth: Int get() = dp(44)
    val barPillHeight: Int get() = dp(4)
    val restoreDrag: Int get() = dp(96)

    val captionColor: Int get() = 0xE6263238.toInt()
    val captionForeground: Int get() = 0xFFFFFFFF.toInt()
    val gripColor: Int get() = 0x99FFFFFF.toInt()
    val cornerAlpha: Int get() = 0x99
    val restoreAlpha: Int get() = 0x99

    val resizeThrottleMs: Long get() = 16L
    val pollMs: Long get() = 2000L
    val restoreGraceMs: Long get() = 250L
}
