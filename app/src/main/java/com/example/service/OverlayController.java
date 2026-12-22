package com.example.service;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.example.R;
import com.example.core.InputPacket;
import com.example.databinding.OverlaySessionPillBinding;

/**
 * Screen 3: Active Session Floating Overlay (Edge Pill).
 * Collapsible, draggable, auto-fading pill showing live RTT badge, Mic toggle,
 * Pause/Resume control, Back/Home/Recents quick icons, and solid red End kill switch.
 */
public final class OverlayController {

    private static final String TAG = "OverlayController";
    private static final long AUTO_FADE_DELAY_MS = 4000L;
    private static final float FADED_ALPHA = 0.42f;

    public interface OverlayListener {
        void onToggleMic();
        void onToggleControlPaused();
        void onGlobalAction(byte actionCode);
        void onKillSession();
    }

    private final Context context;
    private final OverlayListener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    @Nullable private final WindowManager windowManager;
    @Nullable private OverlaySessionPillBinding binding;
    @Nullable private WindowManager.LayoutParams params;
    private boolean expanded = true;
    private boolean attached = false;

    private final Runnable fadeRunnable = this::fadePill;

    public OverlayController(@NonNull Context context, @NonNull OverlayListener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
    }

    @SuppressLint("ClickableViewAccessibility")
    public void show() {
        if (attached || windowManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            Log.i(TAG, "Overlay permission not granted; persistent notification STOP pill remains active.");
            return;
        }
        try {
            binding = OverlaySessionPillBinding.inflate(LayoutInflater.from(context));
            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;

            params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            params.gravity = Gravity.TOP | Gravity.END;
            params.x = 16;
            params.y = 220;

            wireButtons(binding);
            wireDragHandle(binding.overlayRoot);

            windowManager.addView(binding.getRoot(), params);
            attached = true;
            scheduleFade();
        } catch (Exception e) {
            Log.w(TAG, "Failed to show floating overlay: " + e.getMessage());
            binding = null;
        }
    }

    public void updateState(int rttMillis, boolean micEnabled, boolean controlAllowed) {
        mainHandler.post(() -> {
            if (binding == null) return;
            binding.tvOverlayRtt.setText(rttMillis > 0 ? rttMillis + " ms" : "Live");
            binding.btnOverlayMic.setImageResource(
                    micEnabled ? R.drawable.ic_mic_on : R.drawable.ic_mic_off
            );
            binding.btnOverlayMic.setContentDescription(
                    context.getString(micEnabled ? R.string.cd_mic_on : R.string.cd_mic_off)
            );
            binding.btnOverlayControl.setImageResource(
                    controlAllowed ? R.drawable.ic_touch_active : R.drawable.ic_touch_paused
            );
            binding.btnOverlayControl.setContentDescription(
                    context.getString(controlAllowed ? R.string.cd_pause_control : R.string.cd_resume_control)
            );
        });
    }

    public void hide() {
        mainHandler.removeCallbacks(fadeRunnable);
        if (attached && windowManager != null && binding != null) {
            try {
                windowManager.removeView(binding.getRoot());
            } catch (Exception ignored) {
            }
        }
        attached = false;
        binding = null;
    }

    private void wireButtons(@NonNull OverlaySessionPillBinding b) {
        b.tvOverlayRtt.setOnClickListener(v -> {
            wakePill();
            expanded = !expanded;
            b.overlayActionsContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);
            scheduleFade();
        });
        b.btnOverlayMic.setOnClickListener(v -> {
            wakePill();
            listener.onToggleMic();
            scheduleFade();
        });
        b.btnOverlayControl.setOnClickListener(v -> {
            wakePill();
            listener.onToggleControlPaused();
            scheduleFade();
        });
        b.btnOverlayBack.setOnClickListener(v -> {
            wakePill();
            listener.onGlobalAction(InputPacket.ACTION_BACK);
            scheduleFade();
        });
        b.btnOverlayHome.setOnClickListener(v -> {
            wakePill();
            listener.onGlobalAction(InputPacket.ACTION_HOME);
            scheduleFade();
        });
        b.btnOverlayRecents.setOnClickListener(v -> {
            wakePill();
            listener.onGlobalAction(InputPacket.ACTION_RECENTS);
            scheduleFade();
        });
        b.btnOverlayEnd.setOnClickListener(v -> listener.onKillSession());
    }

    @SuppressLint("ClickableViewAccessibility")
    private void wireDragHandle(@NonNull View root) {
        root.setOnTouchListener(new View.OnTouchListener() {
            private int startX, startY;
            private float touchX, touchY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (params == null || windowManager == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        wakePill();
                        startX = params.x;
                        startY = params.y;
                        touchX = event.getRawX();
                        touchY = event.getRawY();
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = Math.round(touchX - event.getRawX());
                        int dy = Math.round(event.getRawY() - touchY);
                        if (Math.abs(dx) > 6 || Math.abs(dy) > 6) {
                            moved = true;
                            params.x = Math.max(0, startX + dx);
                            params.y = Math.max(48, startY + dy);
                            try {
                                windowManager.updateViewLayout(root, params);
                            } catch (Exception ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        scheduleFade();
                        return moved;
                    default:
                        return false;
                }
            }
        });
    }

    private void wakePill() {
        mainHandler.removeCallbacks(fadeRunnable);
        if (binding != null) {
            binding.getRoot().animate().alpha(1.0f).setDuration(150).start();
        }
    }

    private void fadePill() {
        if (binding != null) {
            binding.getRoot().animate().alpha(FADED_ALPHA).setDuration(260).start();
        }
    }

    private void scheduleFade() {
        mainHandler.removeCallbacks(fadeRunnable);
        mainHandler.postDelayed(fadeRunnable, AUTO_FADE_DELAY_MS);
    }
}
