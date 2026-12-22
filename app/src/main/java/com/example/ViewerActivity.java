package com.example;

import android.annotation.SuppressLint;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.core.InputPacket;
import com.example.core.SessionBus;
import com.example.databinding.ActivityViewerBinding;
import com.example.signaling.FirestoreSignalingManager;
import com.example.signaling.RoomModels;
import com.example.webrtc.WebRtcClient;

import org.webrtc.IceCandidate;
import org.webrtc.PeerConnection;
import org.webrtc.RendererCommon;
import org.webrtc.VideoTrack;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Full-bleed Viewer session Activity rendering the host's hardware-decoded H.264 stream
 * and forwarding normalized touch gestures over Dual-Lane binary WebRTC DataChannels:
 *  - Fast Lane (ordered=false, maxRetransmits=0): continuous ACTION_MOVE deltas
 *  - Safe Lane (ordered=true): DOWN/UP/CANCEL, TAP, LONG_PRESS, Back/Home/Recents, PING/PONG
 */
public class ViewerActivity extends AppCompatActivity {

    public static final String EXTRA_MIC_ENABLED = "extra_mic_enabled";
    private static final long AUTO_FADE_DELAY_MS = 4000L;
    private static final long TAP_SLOP_PX = 18L;
    private static final long LONG_PRESS_MS = 480L;

    private ActivityViewerBinding binding;
    private FirestoreSignalingManager signalingManager;
    @Nullable private WebRtcClient webRtcClient;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean ended = new AtomicBoolean(false);

    @Nullable private String roomCode;
    private boolean remoteOfferApplied = false;
    private boolean controlEnabled = false;
    private boolean micEnabled = true;
    private boolean pillExpanded = true;
    private int videoFrameWidth = 1080;
    private int videoFrameHeight = 2400;

    // Touch gesture tracking for crisp TAP / LONG_PRESS vs smooth drag
    private float downRawX;
    private float downRawY;
    private long downTimeMs;
    private boolean movedPastSlop;

    private final Runnable fadePillRunnable = () -> {
        if (binding != null) {
            binding.viewerPill.getRoot().animate().alpha(0.42f).setDuration(260).start();
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        binding = ActivityViewerBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        ViewCompat.setOnApplyWindowInsetsListener(binding.viewerRoot, (v, insets) -> {
            Insets sys = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            binding.viewerPill.getRoot().setTranslationY(-sys.bottom);
            return insets;
        });

        roomCode = SessionBus.getPendingViewerRoomCode();
        String viewerName = SessionBus.getPendingViewerName();
        boolean wantsTouch = SessionBus.isPendingViewerWantsTouch();
        SessionBus.clearPendingViewerSession();
        micEnabled = getIntent().getBooleanExtra(EXTRA_MIC_ENABLED, true);

        if (roomCode == null || viewerName == null) {
            finish();
            return;
        }

        signalingManager = new FirestoreSignalingManager(this);
        initWebRtc();
        wirePillControls();
        wireTouchForwarding();
        schedulePillFade();

        signalingManager.requestJoinRoom(
                roomCode,
                viewerName,
                wantsTouch,
                new FirestoreSignalingManager.RoomCallback() {
                    @Override
                    public void onRoomReady(@NonNull String roomId) {
                        binding.tvViewerStatus.setText("Waiting for approval…");
                    }

                    @Override
                    public void onRoomUpdated(@NonNull RoomModels.RoomState state) {
                        if (RoomModels.STATUS_DECLINED.equals(state.status)) {
                            Toast.makeText(ViewerActivity.this, R.string.label_request_declined, Toast.LENGTH_SHORT).show();
                            endSessionAndClose();
                            return;
                        }
                        if (RoomModels.STATUS_CLOSED.equals(state.status)) {
                            endSessionAndClose();
                            return;
                        }
                        controlEnabled = state.allowTouch;
                        updatePillIcons();

                        if (RoomModels.STATUS_APPROVED.equals(state.status)) {
                            binding.tvViewerStatus.setText(R.string.status_connecting);
                            if (!remoteOfferApplied && state.offerSdp != null && webRtcClient != null) {
                                remoteOfferApplied = true;
                                webRtcClient.setRemoteOfferAndCreateAnswer(state.offerSdp);
                            }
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
                        if (!SessionBus.getSnapshot().active) {
                            Toast.makeText(ViewerActivity.this, reason, Toast.LENGTH_SHORT).show();
                            endSessionAndClose();
                        }
                    }

                    @Override
                    public void onError(@NonNull String message) {
                        Toast.makeText(ViewerActivity.this, message, Toast.LENGTH_SHORT).show();
                        endSessionAndClose();
                    }
                }
        );
    }

    private void initWebRtc() {
        webRtcClient = new WebRtcClient(this, false, new WebRtcClient.Listener() {
            @Override
            public void onLocalIceCandidate(@NonNull IceCandidate candidate) {
                if (signalingManager != null && roomCode != null) {
                    signalingManager.sendIceCandidate(
                            roomCode,
                            false,
                            candidate.sdpMid != null ? candidate.sdpMid : "",
                            candidate.sdpMLineIndex,
                            candidate.sdp
                    );
                }
            }

            @Override
            public void onOfferCreated(@NonNull String sdp) {
            }

            @Override
            public void onAnswerCreated(@NonNull String sdp) {
                if (signalingManager != null && roomCode != null) {
                    signalingManager.publishAnswer(roomCode, sdp);
                }
            }

            @Override
            public void onConnectionStateChanged(@NonNull PeerConnection.PeerConnectionState state) {
                if (state == PeerConnection.PeerConnectionState.CONNECTED) {
                    SessionBus.update(new SessionBus.Snapshot(true, false, micEnabled, controlEnabled, 0, "Live"));
                    if (signalingManager != null && roomCode != null) {
                        signalingManager.onPeerConnectedAndDeleteRoom(roomCode);
                    }
                    binding.viewerLoadingOverlay.setVisibility(View.GONE);
                } else if (state == PeerConnection.PeerConnectionState.FAILED
                        || state == PeerConnection.PeerConnectionState.CLOSED) {
                    endSessionAndClose();
                }
            }

            @Override
            public void onRemoteVideoTrack(@NonNull VideoTrack videoTrack) {
                videoTrack.addSink(binding.remoteVideoView);
                binding.viewerLoadingOverlay.setVisibility(View.GONE);
            }

            @Override
            public void onInputPacketReceived(@NonNull InputPacket packet, boolean fromFastLane) {
            }

            @Override
            public void onRttUpdated(int rttMillis) {
                binding.viewerPill.tvOverlayRtt.setText(rttMillis + " ms");
            }

            @Override
            public void onError(@NonNull String error) {
                Toast.makeText(ViewerActivity.this, error, Toast.LENGTH_SHORT).show();
                endSessionAndClose();
            }
        });

        binding.remoteVideoView.init(webRtcClient.getEglBaseContext(), new RendererCommon.RendererEvents() {
            @Override
            public void onFirstFrameRendered() {
                runOnUiThread(() -> binding.viewerLoadingOverlay.setVisibility(View.GONE));
            }

            @Override
            public void onFrameResolutionChanged(int videoWidth, int videoHeight, int rotation) {
                videoFrameWidth = (rotation == 90 || rotation == 270) ? videoHeight : videoWidth;
                videoFrameHeight = (rotation == 90 || rotation == 270) ? videoWidth : videoHeight;
            }
        });
        binding.remoteVideoView.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT);
        binding.remoteVideoView.setEnableHardwareScaler(true);
        binding.remoteVideoView.setMirror(false);

        webRtcClient.setMicEnabled(micEnabled);
        webRtcClient.createPeerConnection(null);
    }

    private void wirePillControls() {
        binding.viewerPill.tvOverlayRtt.setText(R.string.status_connecting);
        updatePillIcons();

        binding.viewerPill.tvOverlayRtt.setOnClickListener(v -> {
            wakePill();
            pillExpanded = !pillExpanded;
            binding.viewerPill.overlayActionsContainer.setVisibility(
                    pillExpanded ? View.VISIBLE : View.GONE);
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayMic.setOnClickListener(v -> {
            wakePill();
            micEnabled = !micEnabled;
            if (webRtcClient != null) {
                webRtcClient.setMicEnabled(micEnabled);
            }
            updatePillIcons();
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayControl.setOnClickListener(v -> {
            wakePill();
            controlEnabled = !controlEnabled;
            updatePillIcons();
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayBack.setOnClickListener(v -> {
            wakePill();
            sendGlobalAction(InputPacket.ACTION_BACK);
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayHome.setOnClickListener(v -> {
            wakePill();
            sendGlobalAction(InputPacket.ACTION_HOME);
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayRecents.setOnClickListener(v -> {
            wakePill();
            sendGlobalAction(InputPacket.ACTION_RECENTS);
            schedulePillFade();
        });

        binding.viewerPill.btnOverlayEnd.setOnClickListener(v -> endSessionAndClose());
    }

    private void updatePillIcons() {
        binding.viewerPill.btnOverlayMic.setImageResource(
                micEnabled ? R.drawable.ic_mic_on : R.drawable.ic_mic_off);
        binding.viewerPill.btnOverlayControl.setImageResource(
                controlEnabled ? R.drawable.ic_touch_active : R.drawable.ic_touch_paused);
    }

    private void sendGlobalAction(byte actionCode) {
        if (!controlEnabled || webRtcClient == null) return;
        webRtcClient.sendPacket(InputPacket.globalAction(actionCode));
    }

    /**
     * Maps viewer screen touch events to normalized (0.0f..1.0f) video frame coordinates
     * accounting for SCALE_ASPECT_FIT letterboxing across mismatched aspect ratios.
     */
    @SuppressLint("ClickableViewAccessibility")
    private void wireTouchForwarding() {
        binding.remoteVideoView.setOnTouchListener((v, event) -> {
            if (!controlEnabled || webRtcClient == null) {
                return false;
            }
            float[] norm = mapToNormalizedVideoCoords(event.getX(), event.getY(), v.getWidth(), v.getHeight());
            if (norm == null) {
                return false;
            }

            int action = event.getActionMasked();
            int pointerId = event.getPointerId(event.getActionIndex());

            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = event.getX();
                downRawY = event.getY();
                downTimeMs = event.getEventTime();
                movedPastSlop = false;
                return true;
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (!movedPastSlop && Math.hypot(event.getX() - downRawX, event.getY() - downRawY) > TAP_SLOP_PX) {
                    movedPastSlop = true;
                    float[] startNorm = mapToNormalizedVideoCoords(downRawX, downRawY, v.getWidth(), v.getHeight());
                    if (startNorm != null) {
                        webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_DOWN, pointerId, startNorm[0], startNorm[1]));
                    }
                }
                if (movedPastSlop) {
                    // Fast Lane: unreliable, unordered (never retransmit stale coordinates)
                    webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_MOVE, pointerId, norm[0], norm[1]));
                }
                return true;
            } else if (action == MotionEvent.ACTION_UP) {
                long heldMs = event.getEventTime() - downTimeMs;
                if (movedPastSlop) {
                    webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_UP, pointerId, norm[0], norm[1]));
                } else if (heldMs >= LONG_PRESS_MS) {
                    webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_LONG_PRESS, pointerId, norm[0], norm[1]));
                } else {
                    webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_TAP, pointerId, norm[0], norm[1]));
                }
                return true;
            } else if (action == MotionEvent.ACTION_CANCEL) {
                if (movedPastSlop) {
                    webRtcClient.sendPacket(InputPacket.touch(InputPacket.TYPE_CANCEL, pointerId, norm[0], norm[1]));
                }
                return true;
            }
            return false;
        });
    }

    @Nullable
    private float[] mapToNormalizedVideoCoords(float viewX, float viewY, int viewW, int viewH) {
        return mapVideoCoords(viewX, viewY, viewW, viewH, videoFrameWidth, videoFrameHeight);
    }

    /**
     * Maps view pixel coordinates into normalized [0.0f..1.0f] video frame coordinates,
     * accounting for SCALE_ASPECT_FIT letterboxing. Returns null if touch hits black bars.
     */
    @Nullable
    public static float[] mapVideoCoords(
            float viewX, float viewY, int viewW, int viewH, int videoW, int videoH) {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) {
            return null;
        }
        float viewRatio = (float) viewW / viewH;
        float videoRatio = (float) videoW / videoH;

        float contentW, contentH, offsetX, offsetY;
        if (viewRatio > videoRatio) {
            contentH = viewH;
            contentW = viewH * videoRatio;
            offsetX = (viewW - contentW) / 2f;
            offsetY = 0f;
        } else {
            contentW = viewW;
            contentH = viewW / videoRatio;
            offsetX = 0f;
            offsetY = (viewH - contentH) / 2f;
        }

        float normX = (viewX - offsetX) / contentW;
        float normY = (viewY - offsetY) / contentH;
        if (normX < 0f || normX > 1f || normY < 0f || normY > 1f) {
            return null;
        }
        return new float[]{normX, normY};
    }

    private void wakePill() {
        mainHandler.removeCallbacks(fadePillRunnable);
        binding.viewerPill.getRoot().animate().alpha(1f).setDuration(150).start();
    }

    private void schedulePillFade() {
        mainHandler.removeCallbacks(fadePillRunnable);
        mainHandler.postDelayed(fadePillRunnable, AUTO_FADE_DELAY_MS);
    }

    private void endSessionAndClose() {
        if (!ended.compareAndSet(false, true)) {
            return;
        }
        mainHandler.removeCallbacks(fadePillRunnable);
        if (signalingManager != null) {
            signalingManager.deleteRoomImmediately(roomCode);
            signalingManager = null;
        }
        if (webRtcClient != null) {
            webRtcClient.close();
            webRtcClient = null;
        }
        try {
            binding.remoteVideoView.release();
        } catch (Exception ignored) {
        }
        SessionBus.update(new SessionBus.Snapshot(false, false, micEnabled, false, 0, "Ready"));
        finish();
    }

    @Override
    protected void onDestroy() {
        endSessionAndClose();
        super.onDestroy();
    }
}
