/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingWindowRegistry.java
 * [extras] 小窗任务登记表 + 变换重施（移植自 MiFreeForm FreeformBackend 的稳态逻辑）
 *
 * 职责（刻意收敛，先做 S1）：
 *   1) 登记"哪些任务是小窗"以及它的物理矩形
 *   2) 在 WM 的锚点上对任务表面施加/释放矩阵变换
 *   3) 动画中跳过 + 延迟重试（避免与过渡抢表面）
 *
 * 不做：输入变换（S3）、过渡事务参与（S2）、宿主 UI（S4）。
 */
package com.android.server.wm;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceControl;

import java.util.HashMap;
import java.util.Map;

final class FloatingWindowRegistry {

    private static final String TAG = "FloatingWindow";
    private static final long REASSERT_DELAY_MS = 250L;
    private static final int REASSERT_MAX_ATTEMPTS = 12;

    private static final FloatingWindowRegistry sInstance = new FloatingWindowRegistry();

    static FloatingWindowRegistry get() {
        return sInstance;
    }

    static final class Entry {
        final Rect physical = new Rect();
        float cornerRadiusDp;
        boolean clearCrop = true;
        int reassertAttempts;
    }

    private final Map<Integer, Entry> mEntries = new HashMap<>();
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private FloatingWindowRegistry() {
    }

    // ------------------------------------------------------------ 登记

    void add(int taskId, Rect physical, float cornerRadiusDp) {
        final Entry e = new Entry();
        e.physical.set(physical);
        e.cornerRadiusDp = cornerRadiusDp;
        synchronized (mEntries) {
            mEntries.put(taskId, e);
        }
        android.util.Slog.i(TAG, "registry add task=" + taskId + " physical=" + physical);
    }

    void update(int taskId, Rect physical) {
        synchronized (mEntries) {
            final Entry e = mEntries.get(taskId);
            if (e == null) {
                return;
            }
            e.physical.set(physical);
            e.reassertAttempts = 0;
        }
    }

    void remove(int taskId) {
        synchronized (mEntries) {
            mEntries.remove(taskId);
        }
    }

    boolean contains(int taskId) {
        synchronized (mEntries) {
            return mEntries.containsKey(taskId);
        }
    }

    private Entry entry(int taskId) {
        synchronized (mEntries) {
            return mEntries.get(taskId);
        }
    }

    // ------------------------------------------------------------ 锚点入口

    /** Task 锚点：配置变化 / 表面尺寸重置 / prepareSurfaces 后调用 */
    void onTaskSteadyState(Task task) {
        if (task == null || !contains(task.mTaskId)) {
            return;
        }
        if (task.isAnimating()) {
            scheduleReassert(task);
            return;
        }
        applyTransform(task, task.getSyncTransaction());
    }

    /** Task 锚点：updateSurfaceSize(transaction) 内调用，直接写进同一事务（过渡原子性） */
    void onTaskUpdateSurfaceSize(Task task, SurfaceControl.Transaction transaction) {
        if (task == null || !contains(task.mTaskId) || transaction == null) {
            return;
        }
        applyTransform(task, transaction);
    }

    /** 释放：任务退出小窗时调用（务必用缓存的 Task 对象，RunningTaskInfo 上没有 surface） */
    void releaseTask(Task task) {
        if (task == null) {
            return;
        }
        remove(task.mTaskId);
        try {
            FloatingTaskTransform.release(task.getSyncTransaction(), task.mSurfaceControl);
        } catch (Throwable t) {
            android.util.Slog.w(TAG, "releaseTask failed task=" + task.mTaskId, t);
        }
    }

    // ------------------------------------------------------------ 变换

    private void applyTransform(Task task, SurfaceControl.Transaction tx) {
        final Entry e = entry(task.mTaskId);
        if (e == null || tx == null) {
            return;
        }
        if (task.mSurfaceControl == null) {
            return;
        }
        final Rect spoofed = task.getConfiguration().windowConfiguration.getBounds();
        final FloatingTaskTransform.Transform t = FloatingTaskTransform.compute(e.physical, spoofed);
        if (t == null) {
            return;
        }
        FloatingTaskTransform.apply(tx, task.mSurfaceControl, t, spoofed, e.clearCrop,
                e.cornerRadiusDp);
        clearPending(task.mTaskId);
    }

    // ------------------------------------------------------------ 动画中的延迟重试

    private void scheduleReassert(Task task) {
        final int taskId = task.mTaskId;
        final Entry e = entry(taskId);
        if (e == null) {
            return;
        }
        if (e.reassertAttempts >= REASSERT_MAX_ATTEMPTS) {
            android.util.Slog.w(TAG, "reassert give-up task=" + taskId);
            clearPending(taskId);
            return;
        }
        e.reassertAttempts++;
        mHandler.postDelayed(() -> {
            if (!contains(taskId)) {
                return;
            }
            if (task.isAnimating()) {
                scheduleReassert(task);
                return;
            }
            applyTransform(task, task.getSyncTransaction());
        }, REASSERT_DELAY_MS);
    }

    private void clearPending(int taskId) {
        final Entry e = entry(taskId);
        if (e != null) {
            e.reassertAttempts = 0;
        }
    }
}
