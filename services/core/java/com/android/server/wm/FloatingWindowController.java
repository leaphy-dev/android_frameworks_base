/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingWindowController.java
 * Floating window controller running in system_server.
 *
 *   - enterFloating(taskId, physicalRect): scales the task surface into physicalRect and
 *     keeps it centered; the task's own configuration is left untouched, so the app does
 *     not re-lay out
 *   - updateBounds(taskId, physicalRect): updates the physical rect while dragging
 *   - exitFloating(taskId): restores transform, position, crop and rounded corners
 *   - transition hooks: folds the steady-state transform into the transition commit and
 *     finish transactions to avoid stale transforms and one-frame jumps
 */
package com.android.server.wm;

import android.graphics.Rect;
import android.view.SurfaceControl;

import java.util.HashMap;
import java.util.Map;

final class FloatingWindowController {

    private static final String TAG = "FloatingWindow";
    private static final float DEFAULT_CORNER_RADIUS_DP = 20f;

    private static final FloatingWindowController sInstance = new FloatingWindowController();

    static FloatingWindowController get() {
        return sInstance;
    }

    /** Task id to physical bounds in screen coordinates. */
    private final Map<Integer, Rect> mPhysicalBounds = new HashMap<>();
    private final Map<Integer, Float> mCornerRadius = new HashMap<>();

    private FloatingWindowController() {
    }


    void enterFloating(int taskId, Rect physicalBounds) {
        if (physicalBounds == null || physicalBounds.isEmpty()) {
            return;
        }
        synchronized (mPhysicalBounds) {
            mPhysicalBounds.put(taskId, new Rect(physicalBounds));
            if (!mCornerRadius.containsKey(taskId)) {
                mCornerRadius.put(taskId, DEFAULT_CORNER_RADIUS_DP);
            }
        }
        FloatingWindowRegistry.get().add(taskId, physicalBounds,
                mCornerRadius.getOrDefault(taskId, DEFAULT_CORNER_RADIUS_DP));
        android.util.Slog.i(TAG, "enterFloating task=" + taskId + " bounds=" + physicalBounds);
    }

    void updateBounds(int taskId, Rect physicalBounds) {
        if (physicalBounds == null || physicalBounds.isEmpty()) {
            return;
        }
        synchronized (mPhysicalBounds) {
            mPhysicalBounds.put(taskId, new Rect(physicalBounds));
        }
        FloatingWindowRegistry.get().update(taskId, physicalBounds);
    }

    boolean isFloating(int taskId) {
        synchronized (mPhysicalBounds) {
            return mPhysicalBounds.containsKey(taskId);
        }
    }

    void exitFloating(int taskId) {
        synchronized (mPhysicalBounds) {
            mPhysicalBounds.remove(taskId);
            mCornerRadius.remove(taskId);
        }
        FloatingWindowRegistry.get().remove(taskId);
        android.util.Slog.i(TAG, "exitFloating task=" + taskId);
    }


    /** Called after Task.onConfigurationChanged. */
    void onTaskConfigurationChanged(Task task) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskSteadyState(task);
    }

    /** Called from Task.updateSurfaceSize(transaction). */
    void onTaskUpdateSurfaceSize(Task task, SurfaceControl.Transaction transaction) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskUpdateSurfaceSize(task, transaction);
    }

    /** Called after Task.resetSurfaceControlTransforms or Task.prepareSurfaces. */
    void onTaskSteadyState(Task task) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskSteadyState(task);
    }

    /** Called when the task is removed. */
    void onTaskRemoved(Task task) {
        if (task == null) {
            return;
        }
        exitFloating(task.mTaskId);
    }


    /**
     * After Transition.onTransactionReady: write the steady-state transform of floating
     * tasks into the transition's commit transaction so position and scale are committed
     * atomically with the transition instead of racing it from the outside.
     */
    void onTransitionTransactionReady(Transition transition, SurfaceControl.Transaction transaction) {
        if (transition == null || transaction == null) {
            return;
        }
        for (WindowContainer wc : transition.mParticipants) {
            final Task task = wc == null ? null : wc.asTask();
            if (task == null || !isFloating(task.mTaskId)) {
                continue;
            }
            FloatingWindowRegistry.get().onTaskUpdateSurfaceSize(task, transaction);
        }
    }

    /**
     * After Transition.finishTransition: the transition's finish transaction resets
     * surface transforms, so re-apply ours authoritatively to avoid falling back to the
     * unscaled state when the transition ends.
     */
    void onTransitionFinished(Transition transition) {
        if (transition == null) {
            return;
        }
        for (WindowContainer wc : transition.mParticipants) {
            final Task task = wc == null ? null : wc.asTask();
            if (task == null || !isFloating(task.mTaskId)) {
                continue;
            }
            FloatingWindowRegistry.get().onTaskSteadyState(task);
        }
    }


    int[] getFloatingTaskIds() {
        synchronized (mPhysicalBounds) {
            final int[] ids = new int[mPhysicalBounds.size()];
            int i = 0;
            for (Integer id : mPhysicalBounds.keySet()) {
                ids[i++] = id;
            }
            return ids;
        }
    }

    android.graphics.Rect getFloatingBounds(int taskId) {
        synchronized (mPhysicalBounds) {
            final Rect r = mPhysicalBounds.get(taskId);
            return r == null ? null : new Rect(r);
        }
    }
}
