/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingWindowController.java
 * [extras] 小窗控制器（system_server 侧，移植自 MiFreeForm FreeformBackend/FreeformSurfaceMath）
 *
 * 能力：
 *   - enterFloating(taskId, physicalRect)：把小窗任务的表面按 physicalRect 缩放并居中
 *     （任务自身 configuration 仍是原尺寸 → 应用不重排，内容保持原大小）
 *   - updateBounds(taskId, physicalRect)：拖动/缩放时更新物理矩形
 *   - exitFloating(taskId)：还原矩阵/位移/crop/圆角
 *   - 过渡参与：把稳态变换并入 Transition 提交事务与 finish 事务（避免残影/错位）
 *
 * 反射全部替换为直接成员访问（同类包内可见），见 staging/NOTES.md 的映射表。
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

    /** taskId → 物理矩形（屏幕坐标，含标题栏之外的窗口内容区） */
    private final Map<Integer, Rect> mPhysicalBounds = new HashMap<>();
    private final Map<Integer, Float> mCornerRadius = new HashMap<>();

    private FloatingWindowController() {
    }

    // ---------------------------------------------------------------- 对外 API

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

    // ---------------------------------------------------------------- Task 锚点

    /** Task.onConfigurationChanged 之后 */
    void onTaskConfigurationChanged(Task task) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskSteadyState(task);
    }

    /** Task.updateSurfaceSize(transaction) 内 */
    void onTaskUpdateSurfaceSize(Task task, SurfaceControl.Transaction transaction) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskUpdateSurfaceSize(task, transaction);
    }

    /** Task.resetSurfaceControlTransforms / prepareSurfaces 之后 */
    void onTaskSteadyState(Task task) {
        if (task == null || !isFloating(task.mTaskId)) {
            return;
        }
        FloatingWindowRegistry.get().onTaskSteadyState(task);
    }

    /** 任务被移除时 */
    void onTaskRemoved(Task task) {
        if (task == null) {
            return;
        }
        exitFloating(task.mTaskId);
    }

    // ---------------------------------------------------------------- 过渡参与（S2）

    /**
     * Transition.onTransactionReady 之后：把小窗任务的稳态变换写进过渡的提交事务，
     * 让位置/缩放随过渡原子提交，不再从外部与过渡抢表面。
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
     * Transition.finishTransition 之后：WM 的 finish 事务会 resetSurfaceTransform（矩阵归位），
     * 这里权威重施一次，避免"过渡结束回到未缩放状态"。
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

    // ---------------------------------------------------------------- 查询（供 SystemUI 轮询）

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
