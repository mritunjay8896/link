package com.example.service;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.example.core.InputPacket;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Remote control touch-injection AccessibilityService.
 * Converts normalized viewer coordinates (0.0f..1.0f) into real device pixels
 * regardless of mismatched screen sizes/aspect ratios, and dispatches native gestures
 * or global navigation actions (Back, Home, Recents).
 */
public class RemoteControlAccessibilityService extends AccessibilityService {

    private static final String TAG = "RemoteControlA11y";
    private static final long TAP_DURATION_MS = 50L;
    private static final long LONG_PRESS_DURATION_MS = 550L;
    private static final long MOVE_SEGMENT_MS = 24L;

    @Nullable private static volatile RemoteControlAccessibilityService instance;
    private static final AtomicBoolean controlAllowed = new AtomicBoolean(false);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    @Nullable private GestureDescription.StrokeDescription activeStroke;
    private float lastPixelX;
    private float lastPixelY;
    private boolean pointerDown;

    @Nullable
    public static RemoteControlAccessibilityService getInstance() {
        return instance;
    }

    public static boolean isServiceConnected() {
        return instance != null;
    }

    public static boolean isControlAllowed() {
        return controlAllowed.get();
    }

    public static void setControlAllowed(boolean allowed) {
        controlAllowed.set(allowed);
        if (!allowed) {
            RemoteControlAccessibilityService svc = instance;
            if (svc != null) {
                svc.resetStrokeState();
            }
        }
    }

    /**
     * Instant Kill Switch: synchronously blocks all further gesture dispatches and cancels active stroke.
     */
    public static void haltImmediately() {
        controlAllowed.set(false);
        RemoteControlAccessibilityService svc = instance;
        if (svc != null) {
            svc.resetStrokeState();
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "RemoteControlAccessibilityService connected.");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Least privilege: we do not inspect or capture window contents.
    }

    @Override
    public void onInterrupt() {
        resetStrokeState();
    }

    @Override
    public void onDestroy() {
        controlAllowed.set(false);
        resetStrokeState();
        if (instance == this) {
            instance = null;
        }
        super.onDestroy();
    }

    /**
     * Entry point called from WebRTC DataChannel receiver thread.
     * Drops packets immediately when control is paused or revoked by the host.
     */
    public void handleInputPacket(@NonNull InputPacket packet) {
        if (!controlAllowed.get()) {
            return;
        }
        mainHandler.post(() -> {
            if (!controlAllowed.get()) return;
            switch (packet.type) {
                case InputPacket.TYPE_TAP:
                    dispatchTap(packet.x, packet.y, TAP_DURATION_MS);
                    break;
                case InputPacket.TYPE_LONG_PRESS:
                    dispatchTap(packet.x, packet.y, LONG_PRESS_DURATION_MS);
                    break;
                case InputPacket.TYPE_DOWN:
                    onPointerDown(packet.x, packet.y);
                    break;
                case InputPacket.TYPE_MOVE:
                    onPointerMove(packet.x, packet.y);
                    break;
                case InputPacket.TYPE_UP:
                case InputPacket.TYPE_CANCEL:
                    onPointerUp(packet.x, packet.y);
                    break;
                case InputPacket.TYPE_GLOBAL_ACTION:
                    dispatchGlobalNavigation(packet.code);
                    break;
                default:
                    break;
            }
        });
    }

    private void dispatchTap(float normX, float normY, long durationMs) {
        float[] pt = toScreenPixels(normX, normY);
        Path path = new Path();
        path.moveTo(pt[0], pt[1]);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0L, durationMs);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        dispatchGesture(gesture, null, null);
    }

    private void onPointerDown(float normX, float normY) {
        float[] pt = toScreenPixels(normX, normY);
        lastPixelX = pt[0];
        lastPixelY = pt[1];
        pointerDown = true;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Path path = new Path();
            path.moveTo(lastPixelX, lastPixelY);
            activeStroke = new GestureDescription.StrokeDescription(path, 0L, MOVE_SEGMENT_MS, true);
            dispatchGesture(new GestureDescription.Builder().addStroke(activeStroke).build(), null, null);
        }
    }

    private void onPointerMove(float normX, float normY) {
        if (!pointerDown) {
            return;
        }
        float[] pt = toScreenPixels(normX, normY);
        float targetX = pt[0];
        float targetY = pt[1];
        if (Math.hypot(targetX - lastPixelX, targetY - lastPixelY) < 2.0) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeStroke != null) {
            Path path = new Path();
            path.moveTo(lastPixelX, lastPixelY);
            path.lineTo(targetX, targetY);
            try {
                activeStroke = activeStroke.continueStroke(path, 0L, MOVE_SEGMENT_MS, true);
                dispatchGesture(new GestureDescription.Builder().addStroke(activeStroke).build(), null, null);
            } catch (Exception e) {
                Log.w(TAG, "continueStroke skipped: " + e.getMessage());
                activeStroke = null;
            }
        }
        lastPixelX = targetX;
        lastPixelY = targetY;
    }

    private void onPointerUp(float normX, float normY) {
        if (!pointerDown) {
            return;
        }
        float[] pt = toScreenPixels(normX, normY);
        float endX = pt[0];
        float endY = pt[1];
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeStroke != null) {
            Path path = new Path();
            path.moveTo(lastPixelX, lastPixelY);
            path.lineTo(endX, endY);
            try {
                GestureDescription.StrokeDescription finalStroke =
                        activeStroke.continueStroke(path, 0L, MOVE_SEGMENT_MS, false);
                dispatchGesture(new GestureDescription.Builder().addStroke(finalStroke).build(), null, null);
            } catch (Exception e) {
                Log.w(TAG, "Final stroke skipped: " + e.getMessage());
            }
        } else {
            // Fallback smooth swipe for API 24-25
            Path path = new Path();
            path.moveTo(lastPixelX, lastPixelY);
            path.lineTo(endX, endY);
            long duration = Math.hypot(endX - lastPixelX, endY - lastPixelY) < 12.0
                    ? TAP_DURATION_MS : 180L;
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0L, duration);
            dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
        }
        resetStrokeState();
    }

    /**
     * Trusted local global action triggered directly by the host's own floating overlay pill.
     * Works even when remote viewer touch control is paused.
     */
    public void performLocalGlobalAction(byte actionCode) {
        mainHandler.post(() -> dispatchGlobalNavigation(actionCode));
    }

    private void dispatchGlobalNavigation(byte actionCode) {
        int globalAction;
        switch (actionCode) {
            case InputPacket.ACTION_BACK:
                globalAction = GLOBAL_ACTION_BACK;
                break;
            case InputPacket.ACTION_HOME:
                globalAction = GLOBAL_ACTION_HOME;
                break;
            case InputPacket.ACTION_RECENTS:
                globalAction = GLOBAL_ACTION_RECENTS;
                break;
            case InputPacket.ACTION_NOTIFICATIONS:
                globalAction = GLOBAL_ACTION_NOTIFICATIONS;
                break;
            case InputPacket.ACTION_QUICK_SETTINGS:
                globalAction = GLOBAL_ACTION_QUICK_SETTINGS;
                break;
            default:
                return;
        }
        performGlobalAction(globalAction);
    }

    /**
     * Converts normalized coordinates (0.0f..1.0f) to current real screen pixels.
     */
    @NonNull
    private float[] toScreenPixels(float normX, float normY) {
        float x = InputPacket.clamp01(normX);
        float y = InputPacket.clamp01(normY);

        int width = 1080;
        int height = 2400;
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                width = Math.max(1, bounds.width());
                height = Math.max(1, bounds.height());
            } else {
                DisplayMetrics metrics = new DisplayMetrics();
                Display display = wm.getDefaultDisplay();
                if (display != null) {
                    display.getRealMetrics(metrics);
                    width = Math.max(1, metrics.widthPixels);
                    height = Math.max(1, metrics.heightPixels);
                }
            }
        }
        float px = Math.min(width - 1f, x * width);
        float py = Math.min(height - 1f, y * height);
        return new float[]{px, py};
    }

    private void resetStrokeState() {
        pointerDown = false;
        activeStroke = null;
    }
}
