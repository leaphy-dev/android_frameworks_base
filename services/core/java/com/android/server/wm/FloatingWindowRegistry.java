/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingWindowRegistry.java
 * Registry of floating tasks and the transforms applied to their surfaces.
 *
 * Responsibilities:
 *   1) track which tasks are floating together with their physical bounds
 *   2) apply and release the surface transform at the WM anchor points
 *   3) skip while a transition runs and retry afterwards, so we never race the
 *      transition for the same surface
 *
 * Touch mapping and host UI live in other components.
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


    /** Task anchor: called after configuration change, surface size reset or prepareSurfaces. */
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

    /** Task anchor: called inside updateSurfaceSize(transaction); writes into that transaction. */
    void onTaskUpdateSurfaceSize(Task task, SurfaceControl.Transaction transaction) {
        if (task == null || !contains(task.mTaskId) || transaction == null) {
            return;
        }
        applyTransform(task, transaction);
    }

    /** Releases the transform when a task leaves floating mode; needs the cached Task. */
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
