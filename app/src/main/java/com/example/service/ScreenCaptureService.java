package com.example.service;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.example.MainActivity;
import com.example.R;
import com.example.core.InputPacket;
import com.example.core.SessionBus;
import com.example.signaling.FirestoreSignalingManager;
import com.example.signaling.RoomModels;
import com.example.webrtc.WebRtcClient;

import org.webrtc.IceCandidate;
import org.webrtc.PeerConnection;
import org.webrtc.VideoTrack;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android 14+ compliant Foreground Service running MediaProjection + ScreenCapturerAndroid
 * + WebRTC PeerConnection + persistent STOP kill-switch notification + floating overlay pill.
 */
public class ScreenCaptureService extends Service implements OverlayController.OverlayListener {

    private static final String TAG = "ScreenCaptureService";
    private static final String CHANNEL_ID = "linkdesk_screen_share";
    private static final int NOTIFICATION_ID = 4201;

    public static final String ACTION_START_HOST = "com.example.action.START_HOST";
    public static final String ACTION_KILL_SESSION = "com.example.action.KILL_SESSION";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";
    public static final String EXTRA_ROOM_ID = "extra_room_id";
    public static final String EXTRA_VIEWER_UID = "extra_viewer_uid";
    public static final String EXTRA_ALLOW_TOUCH = "extra_allow_touch";
    public static final String EXTRA_MIC_ENABLED = "extra_mic_enabled";

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    @Nullable private WebRtcClient webRtcClient;
    @Nullable private FirestoreSignalingManager signalingManager;
    @Nullable private OverlayController overlayController;
    @Nullable private PowerManager.WakeLock wakeLock;

    @Nullable private String activeRoomId;
    private boolean micEnabled = true;
    private boolean controlAllowed = false;
    private boolean remoteAnswerApplied = false;
    private int currentRtt = 0;

    public static void startHostSession(
            @NonNull Context context,
            int projectionResultCode,
            @NonNull Intent projectionData,
            @NonNull String roomId,
            @NonNull String viewerUid,
            boolean allowTouch,
            boolean micEnabled
    ) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_START_HOST);
        intent.putExtra(EXTRA_RESULT_CODE, projectionResultCode);
        intent.putExtra(EXTRA_RESULT_DATA, projectionData);
        intent.putExtra(EXTRA_ROOM_ID, roomId);
        intent.putExtra(EXTRA_VIEWER_UID, viewerUid);
        intent.putExtra(EXTRA_ALLOW_TOUCH, allowTouch);
        intent.putExtra(EXTRA_MIC_ENABLED, micEnabled);
        ContextCompat.startForegroundService(context, intent);
    }

    public static void killSession(@NonNull Context context) {
        Intent intent = new Intent(context, ScreenCaptureService.class);
        intent.setAction(ACTION_KILL_SESSION);
        context.startService(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureNotificationChannel();
        overlayController = new OverlayController(this, this);
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        if (intent == null) {
            killEverythingAndStop();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_KILL_SESSION.equals(action)) {
            killEverythingAndStop();
            return START_NOT_STICKY;
        }
        if (ACTION_START_HOST.equals(action)) {
            int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
            Intent projectionData = getParcelableIntent(intent, EXTRA_RESULT_DATA);
            String roomId = intent.getStringExtra(EXTRA_ROOM_ID);
            String viewerUid = intent.getStringExtra(EXTRA_VIEWER_UID);
            controlAllowed = intent.getBooleanExtra(EXTRA_ALLOW_TOUCH, false);
            micEnabled = intent.getBooleanExtra(EXTRA_MIC_ENABLED, true);

            if (resultCode != Activity.RESULT_OK || projectionData == null
                    || roomId == null || viewerUid == null) {
                Log.e(TAG, "Invalid start parameters for ScreenCaptureService.");
                killEverythingAndStop();
                return START_NOT_STICKY;
            }

            // CRITICAL (Android 14+): promote to foreground BEFORE creating MediaProjection
            startAsForeground();
            acquireWakeLock();
            beginHostSession(projectionData, roomId, viewerUid);
        }
        return START_NOT_STICKY;
    }

    private void startAsForeground() {
        Notification notification = buildNotification("Sharing screen • DTLS/SRTP P2P");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            boolean hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPerm) {
                fgsType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            startForeground(NOTIFICATION_ID, notification, fgsType);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void beginHostSession(
            @NonNull Intent projectionData,
            @NonNull String roomId,
            @NonNull String viewerUid
    ) {
        shuttingDown.set(false);
        this.remoteAnswerApplied = false;
        this.activeRoomId = roomId;
        RemoteControlAccessibilityService.setControlAllowed(controlAllowed);
        SessionBus.update(new SessionBus.Snapshot(true, true, micEnabled, controlAllowed, 0, "Connecting P2P"));

        if (overlayController != null) {
            overlayController.show();
            overlayController.updateState(0, micEnabled, controlAllowed);
        }

        signalingManager = new FirestoreSignalingManager(this);
        webRtcClient = new WebRtcClient(this, true, new WebRtcClient.Listener() {
            @Override
            public void onLocalIceCandidate(@NonNull IceCandidate candidate) {
                if (signalingManager != null && activeRoomId != null) {
                    signalingManager.sendIceCandidate(
                            activeRoomId,
                            true,
                            candidate.sdpMid != null ? candidate.sdpMid : "",
                            candidate.sdpMLineIndex,
                            candidate.sdp
                    );
                }
            }

            @Override
            public void onOfferCreated(@NonNull String sdp) {
                if (signalingManager != null && activeRoomId != null) {
                    signalingManager.publishOffer(activeRoomId, sdp);
                }
            }

            @Override
            public void onAnswerCreated(@NonNull String sdp) {
            }

            @Override
            public void onConnectionStateChanged(@NonNull PeerConnection.PeerConnectionState state) {
                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                    // Delete ephemeral signaling room immediately once direct P2P connects
                    if (signalingManager != null && activeRoomId != null) {
                        signalingManager.onPeerConnectedAndDeleteRoom(activeRoomId);
                    }
                    updateNotification("Live P2P session active");
                    publishBus("Live");
                } else if (state == PeerConnection.PeerConnectionState.FAILED
                        || state == PeerConnection.PeerConnectionState.CLOSED) {
                    killEverythingAndStop();
                }
            }

            @Override
            public void onRemoteVideoTrack(@NonNull VideoTrack videoTrack) {
            }

            @Override
            public void onInputPacketReceived(@NonNull InputPacket packet, boolean fromFastLane) {
                if (!controlAllowed) return;
                RemoteControlAccessibilityService a11y = RemoteControlAccessibilityService.getInstance();
                if (a11y != null) {
                    a11y.handleInputPacket(packet);
                }
            }

            @Override
            public void onRttUpdated(int rttMillis) {
                currentRtt = rttMillis;
                if (overlayController != null) {
                    overlayController.updateState(currentRtt, micEnabled, controlAllowed);
                }
                publishBus(rttMillis + " ms");
            }

            @Override
            public void onError(@NonNull String error) {
                Log.e(TAG, "WebRTC host error: " + error);
                killEverythingAndStop();
            }
        });

        int[] dims = readDisplayDimensions();
        webRtcClient.setMicEnabled(micEnabled);
        webRtcClient.createPeerConnection(null);
        webRtcClient.startScreenCapture(projectionData, dims[0], dims[1]);

        signalingManager.attachApprovedHostRoom(roomId, viewerUid, new FirestoreSignalingManager.RoomCallback() {
            @Override
            public void onRoomReady(@NonNull String rId) {
            }

            @Override
            public void onRoomUpdated(@NonNull RoomModels.RoomState state) {
                if (RoomModels.STATUS_CLOSED.equals(state.status)
                        || RoomModels.STATUS_DECLINED.equals(state.status)) {
                    killEverythingAndStop();
                    return;
                }
                if (!remoteAnswerApplied && state.answerSdp != null && webRtcClient != null) {
                    remoteAnswerApplied = true;
                    webRtcClient.setRemoteAnswer(state.answerSdp);
                }
            }

            @Override
            public void onRemoteIceCandidate(@NonNull RoomModels.IceCandidateData candidate) {
                if (webRtcClient != null) {
                    webRtcClient.addRemoteIceCandidate(
                            candidate.sdpMid, candidate.sdpMLineIndex, candidate.candidate);
                }
            }

            @Override
            public void onRoomClosedOrExpired(@NonNull String reason) {
                // Ignore room deletion once WebRTC is already live
                if (!SessionBus.getSnapshot().active) {
                    killEverythingAndStop();
                }
            }

            @Override
            public void onError(@NonNull String message) {
                Log.w(TAG, "Signaling warning: " + message);
            }
        });

        // Kick off SDP offer creation (H.264 Constrained Baseline + Opus 20ms)
        webRtcClient.createOffer();
    }

    @Override
    public void onToggleMic() {
        micEnabled = !micEnabled;
        if (webRtcClient != null) {
            webRtcClient.setMicEnabled(micEnabled);
        }
        if (overlayController != null) {
            overlayController.updateState(currentRtt, micEnabled, controlAllowed);
        }
        publishBus(currentRtt > 0 ? currentRtt + " ms" : "Live");
    }

    @Override
    public void onToggleControlPaused() {
        controlAllowed = !controlAllowed;
        RemoteControlAccessibilityService.setControlAllowed(controlAllowed);
        if (overlayController != null) {
            overlayController.updateState(currentRtt, micEnabled, controlAllowed);
        }
        publishBus(currentRtt > 0 ? currentRtt + " ms" : "Live");
    }

    @Override
    public void onGlobalAction(byte actionCode) {
        RemoteControlAccessibilityService a11y = RemoteControlAccessibilityService.getInstance();
        if (a11y != null) {
            a11y.performLocalGlobalAction(actionCode);
        }
    }

    @Override
    public void onKillSession() {
        killEverythingAndStop();
    }

    private void killEverythingAndStop() {
        if (!shuttingDown.compareAndSet(false, true)) {
            stopSelf();
            return;
        }
        Log.i(TAG, "Instant Kill Switch triggered.");
        RemoteControlAccessibilityService.haltImmediately();

        if (overlayController != null) {
            overlayController.hide();
        }
        if (signalingManager != null) {
            signalingManager.deleteRoomImmediately(activeRoomId);
            signalingManager = null;
        }
        if (webRtcClient != null) {
            webRtcClient.close();
            webRtcClient = null;
        }
        activeRoomId = null;
        releaseWakeLock();

        SessionBus.update(new SessionBus.Snapshot(false, false, micEnabled, false, 0, "Ready"));
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void publishBus(@NonNull String statusLabel) {
        SessionBus.update(new SessionBus.Snapshot(
                true, true, micEnabled, controlAllowed, currentRtt, statusLabel));
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel_name),
                    NotificationManager.IMPORTANCE_LOW
            );
            channel.setDescription(getString(R.string.notification_channel_desc));
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(channel);
            }
        }
    }

    @NonNull
    private Notification buildNotification(@NonNull String statusText) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent contentPending = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, ScreenCaptureService.class);
        stopIntent.setAction(ACTION_KILL_SESSION);
        PendingIntent stopPending = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_linkdesk_stat)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(statusText)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setContentIntent(contentPending)
                .addAction(R.drawable.ic_stop_session, getString(R.string.action_stop_caps), stopPending)
                .setColor(ContextCompat.getColor(this, R.color.ld_kill_red))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void updateNotification(@NonNull String statusText) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(statusText));
        }
    }

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LinkDesk:ScreenShare");
            wakeLock.acquire(60 * 60 * 1000L);
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
            wakeLock = null;
        }
    }

    @NonNull
    private int[] readDisplayDimensions() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                return new int[]{Math.max(2, bounds.width()), Math.max(2, bounds.height())};
            } else {
                DisplayMetrics metrics = new DisplayMetrics();
                Display display = wm.getDefaultDisplay();
                if (display != null) {
                    display.getRealMetrics(metrics);
                    return new int[]{Math.max(2, metrics.widthPixels), Math.max(2, metrics.heightPixels)};
                }
            }
        }
        return new int[]{1080, 2400};
    }

    @SuppressWarnings("deprecation")
    @Nullable
    private static Intent getParcelableIntent(@NonNull Intent src, @NonNull String key) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return src.getParcelableExtra(key, Intent.class);
        }
        return src.getParcelableExtra(key);
    }

    @Override
    public void onDestroy() {
        if (!shuttingDown.get()) {
            killEverythingAndStop();
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
