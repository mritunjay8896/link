package com.example.core;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight, leak-free in-process session state bus shared between
 * ScreenCaptureService, OverlayController, RemoteControlAccessibilityService, and Activities.
 */
public final class SessionBus {

    public interface Listener {
        void onSessionStateChanged(@NonNull Snapshot snapshot);
    }

    public static final class Snapshot {
        public final boolean active;
        public final boolean isHost;
        public final boolean micEnabled;
        public final boolean controlAllowed;
        public final int rttMillis;
        @NonNull public final String statusLabel;

        public Snapshot(
                boolean active,
                boolean isHost,
                boolean micEnabled,
                boolean controlAllowed,
                int rttMillis,
                @NonNull String statusLabel
        ) {
            this.active = active;
            this.isHost = isHost;
            this.micEnabled = micEnabled;
            this.controlAllowed = controlAllowed;
            this.rttMillis = rttMillis;
            this.statusLabel = statusLabel;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile Snapshot current = new Snapshot(false, false, true, false, 0, "Ready");
    @Nullable private static volatile String pendingViewerRoomCode;
    @Nullable private static volatile String pendingViewerName;
    private static volatile boolean pendingViewerWantsTouch;

    private SessionBus() {
    }

    public static void addListener(@NonNull Listener listener) {
        if (!LISTENERS.contains(listener)) {
            LISTENERS.add(listener);
        }
        listener.onSessionStateChanged(current);
    }

    public static void removeListener(@NonNull Listener listener) {
        LISTENERS.remove(listener);
    }

    @NonNull
    public static Snapshot getSnapshot() {
        return current;
    }

    public static void update(@NonNull Snapshot snapshot) {
        current = snapshot;
        MAIN.post(() -> {
            for (Listener l : LISTENERS) {
                l.onSessionStateChanged(snapshot);
            }
        });
    }

    public static void setPendingViewerSession(@NonNull String roomCode, @NonNull String viewerName, boolean wantsTouch) {
        pendingViewerRoomCode = roomCode;
        pendingViewerName = viewerName;
        pendingViewerWantsTouch = wantsTouch;
    }

    @Nullable
    public static String getPendingViewerRoomCode() {
        return pendingViewerRoomCode;
    }

    @Nullable
    public static String getPendingViewerName() {
        return pendingViewerName;
    }

    public static boolean isPendingViewerWantsTouch() {
        return pendingViewerWantsTouch;
    }

    public static void clearPendingViewerSession() {
        pendingViewerRoomCode = null;
        pendingViewerName = null;
        pendingViewerWantsTouch = false;
    }
}
