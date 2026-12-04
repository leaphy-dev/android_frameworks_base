/*
 * frameworks/base/services/core/java/com/android/server/wm/FloatingTaskTransform.java
 * Surface transform used to render a task as a floating window.
 *
 * The app keeps laying out against its own (spoofed) size and renders into the task
 * surface. We scale that surface to the physical floating rect around its center and
 * crop it to the spoofed size, so the content is never re-laid out when the window
 * is resized.
 *
 * Lives in com.android.server.wm because SurfaceControl members used here are
 * package-private or protected.
 */
package com.android.server.wm;

import android.graphics.Rect;
import android.view.SurfaceControl;

final class FloatingTaskTransform {

    private FloatingTaskTransform() {
    }

    /** Uniform scale plus a translation that keeps the surface centered. */
    static final class Transform {
        float scale;
        float positionX;
        float positionY;
    }

    /**
     * Computes a uniform scale (the smaller of the two axis ratios) that fits the
     * spoofed size into the physical rect, keeping it centered.
     *
     * @param physical on-screen rect of the floating window
     * @param spoofed  window size the app laid out against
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

    /** Applies scale, position, crop and rounded corners. */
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
     * Restores the identity transform, no crop and no rounded corners, and resets the
     * client-drawn rounded-corner flag. Mirrors {@code Transition.resetSurfaceTransform}
     * so returning to fullscreen does not leave stale scaling behind.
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

    /** Inverse scale, used to map touch coordinates. */
    static float inputScale(float surfaceScale) {
        return surfaceScale > 0f ? 1f / surfaceScale : 1f;
    }
}
