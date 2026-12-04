/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingTaskTransform.java
 * [extras] 小窗任务表面变换（移植自 MiFreeForm FreeformSurfaceMath + applyTaskTransform）
 *
 * 原理：应用按自己的"逻辑尺寸"(spoofed) 布局并渲染到 task surface；
 *       我们把这个 surface 用 matrix 缩放到小窗的"物理矩形"(physical) 并居中，
 *       crop 到 spoofed，从而实现「窗口大小变化而内容不重排」。
 *
 * 必须放在 com.android.server.wm 包内：SurfaceControl 等成员是包内/受保护可见。
 */
package com.android.server.wm;

import android.graphics.Rect;
import android.view.SurfaceControl;

final class FloatingTaskTransform {

    private FloatingTaskTransform() {
    }

    /** 一次变换的参数：等比缩放 + 居中偏移 */
    static final class Transform {
        float scale;
        float positionX;
        float positionY;
    }

    /**
     * 物理矩形与逻辑矩形做等比缩放（取较小比例）并居中。
     *
     * @param physical 小窗在屏幕上的实际区域
     * @param spoofed  应用自己认为的窗口尺寸（Configuration.windowConfiguration.bounds）
     */
    static Transform compute(Rect physical, Rect spoofed) {
        if (physical == null || spoofed == null) {
            return null;
        }
        if (physical.width() <= 0 || physical.height() <= 0) {
            return null;
        }
        if (spoofed.width() <= 0 || spoofed.height() <= 0) {
            return null;
        }
        final float scale = Math.min(
                physical.width() / (float) spoofed.width(),
                physical.height() / (float) spoofed.height());
        if (scale <= 0f) {
            return null;
        }
        final float scaledWidth = spoofed.width() * scale;
        final float scaledHeight = spoofed.height() * scale;

        final Transform t = new Transform();
        t.scale = scale;
        t.positionX = physical.left + (physical.width() - scaledWidth) / 2f;
        t.positionY = physical.top + (physical.height() - scaledHeight) / 2f;
        return t;
    }

    /** 施加：matrix 缩放 + 位置 + crop + 圆角 */
    static void apply(SurfaceControl.Transaction tx, SurfaceControl sc, Transform t,
            Rect spoofed, boolean clearCrop, float cornerRadiusDp) {
        if (tx == null || sc == null || t == null || spoofed == null) {
            return;
        }
        tx.setMatrix(sc, t.scale, 0f, 0f, t.scale);
        tx.setPosition(sc, t.positionX, t.positionY);
        if (clearCrop) {
            tx.setWindowCrop(sc, new Rect(0, 0, spoofed.width(), spoofed.height()));
        }
        if (cornerRadiusDp > 0f) {
            tx.setCornerRadius(sc, cornerRadiusDp);
        }
    }

    /**
     * 释放：恢复单位矩阵/零位移/无 crop/零圆角，并恢复客户端自绘圆角开关。
     * 与 WM `Transition.resetSurfaceTransform` 的语义对齐，避免"回全屏仍是缩放残影"。
     */
    static void release(SurfaceControl.Transaction tx, SurfaceControl sc) {
        if (tx == null || sc == null) {
            return;
        }
        tx.setMatrix(sc, 1f, 0f, 0f, 1f);
        tx.setPosition(sc, 0f, 0f);
        tx.setWindowCrop(sc, null);
        tx.setCornerRadius(sc, 0f);
        tx.toggleClientDrawnRoundedCornersOpt(sc, true);
    }

    /** 触摸坐标映射用的反比例（1/scale） */
    static float inputScale(float surfaceScale) {
        return surfaceScale > 0f ? 1f / surfaceScale : 1f;
    }
}
