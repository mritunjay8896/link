package com.example.webrtc;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.example.core.InputPacket;

import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.RtpSender;
import org.webrtc.RtpTransceiver;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Production-grade P2P WebRTC Engine (M150 release).
 *
 * Key engineering characteristics:
 *  - Shared EglBase + hardware-accelerated H.264 MediaCodec preference (zero B-frames via CBP SDP preference)
 *  - createVideoSource(true) (isScreencast = true) + MAINTAIN_RESOLUTION degradation preference
 *  - Network-adaptive target: 1080p@30fps (Wi-Fi, 1.5-4 Mbps) / 720p@24fps (Mobile, 1.5-2.5 Mbps)
 *  - Opus 20ms audio frames with hardware Acoustic Echo Cancellation (AEC) & Noise Suppression (NS)
 *  - Dual-lane binary DataChannels on the same PeerConnection:
 *      * "input_fast" (ordered=false, maxRetransmits=0) for continuous ACTION_MOVE deltas
 *      * "input_safe" (ordered=true) for taps, long-presses, global actions, and RTT PING/PONG
 *  - DTLS + SRTP (AES-128-GCM) encrypted direct UDP transport with Google STUN + optional TURN relay
 */
public final class WebRtcClient {

    private static final String TAG = "WebRtcClient";
    private static final String CHANNEL_FAST = "input_fast";
    private static final String CHANNEL_SAFE = "input_safe";
    private static final String VIDEO_TRACK_ID = "linkdesk_screen_v0";
    private static final String AUDIO_TRACK_ID = "linkdesk_voice_a0";
    private static final long RTT_PROBE_INTERVAL_MS = 1500L;

    public interface Listener {
        void onLocalIceCandidate(@NonNull IceCandidate candidate);
        void onOfferCreated(@NonNull String sdp);
        void onAnswerCreated(@NonNull String sdp);
        void onConnectionStateChanged(@NonNull PeerConnection.PeerConnectionState state);
        void onRemoteVideoTrack(@NonNull VideoTrack videoTrack);
        void onInputPacketReceived(@NonNull InputPacket packet, boolean fromFastLane);
        void onRttUpdated(int rttMillis);
        void onError(@NonNull String error);
    }

    private final Context appContext;
    private final Listener listener;
    private final boolean isHost;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final EglBase eglBase;
    private PeerConnectionFactory factory;
    private JavaAudioDeviceModule audioDeviceModule;
    @Nullable private PeerConnection peerConnection;
    @Nullable private SurfaceTextureHelper surfaceTextureHelper;
    @Nullable private VideoCapturer screenCapturer;
    @Nullable private VideoSource videoSource;
    @Nullable private VideoTrack localVideoTrack;
    @Nullable private AudioSource audioSource;
    @Nullable private AudioTrack localAudioTrack;
    @Nullable private RtpSender videoSender;

    @Nullable private DataChannel fastDataChannel;
    @Nullable private DataChannel safeDataChannel;

    private boolean micEnabled = true;
    private boolean rttLoopRunning = false;
    private final List<IceCandidate> pendingRemoteCandidates = new ArrayList<>();
    private boolean remoteDescriptionSet = false;

    private final Runnable rttProbeRunnable = new Runnable() {
        @Override
        public void run() {
            if (closed.get() || !rttLoopRunning) return;
            sendPing();
            mainHandler.postDelayed(this, RTT_PROBE_INTERVAL_MS);
        }
    };

    public WebRtcClient(@NonNull Context context, boolean isHost, @NonNull Listener listener) {
        this.appContext = context.getApplicationContext();
        this.isHost = isHost;
        this.listener = listener;
        this.eglBase = EglBase.create();
        initFactory();
    }

    @NonNull
    public EglBase.Context getEglBaseContext() {
        return eglBase.getEglBaseContext();
    }

    private void initFactory() {
        PeerConnectionFactory.InitializationOptions initOptions =
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions();
        PeerConnectionFactory.initialize(initOptions);

        // Hardware-accelerated H.264 encoder/decoder factory
        DefaultVideoEncoderFactory encoderFactory =
                new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true);
        DefaultVideoDecoderFactory decoderFactory =
                new DefaultVideoDecoderFactory(eglBase.getEglBaseContext());

        // Opus voice module with hardware Acoustic Echo Cancellation (AEC) & Noise Suppression (NS)
        audioDeviceModule = JavaAudioDeviceModule.builder(appContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule();

        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();

        factory = PeerConnectionFactory.builder()
                .setOptions(options)
                .setAudioDeviceModule(audioDeviceModule)
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory();
    }

    /**
     * Initializes the PeerConnection with Google STUN (+ optional TURN relay for strict CGNAT).
     */
    public void createPeerConnection(@Nullable List<PeerConnection.IceServer> customTurnServers) {
        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer());
        iceServers.add(PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer());
        if (customTurnServers != null && !customTurnServers.isEmpty()) {
            iceServers.addAll(customTurnServers);
        }

        PeerConnection.RTCConfiguration rtcConfig = new PeerConnection.RTCConfiguration(iceServers);
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        rtcConfig.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        rtcConfig.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        rtcConfig.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        rtcConfig.iceTransportsType = PeerConnection.IceTransportsType.ALL;
        rtcConfig.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED;

        peerConnection = factory.createPeerConnection(rtcConfig, new PeerConnection.Observer() {
            @Override
            public void onSignalingChange(PeerConnection.SignalingState signalingState) {
                Log.d(TAG, "Signaling state: " + signalingState);
            }

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                Log.d(TAG, "ICE connection state: " + state);
            }

            @Override
            public void onConnectionChange(PeerConnection.PeerConnectionState newState) {
                Log.i(TAG, "PeerConnection state: " + newState);
                if (newState == PeerConnection.PeerConnectionState.CONNECTED) {
                    startRttLoop();
                } else if (newState == PeerConnection.PeerConnectionState.CLOSED
                        || newState == PeerConnection.PeerConnectionState.FAILED) {
                    stopRttLoop();
                }
                mainHandler.post(() -> listener.onConnectionStateChanged(newState));
            }

            @Override
            public void onIceConnectionReceivingChange(boolean receiving) {
            }

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState state) {
            }

            @Override
            public void onIceCandidate(IceCandidate iceCandidate) {
                if (iceCandidate != null && !closed.get()) {
                    mainHandler.post(() -> listener.onLocalIceCandidate(iceCandidate));
                }
            }

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] iceCandidates) {
            }

            @Override
            public void onAddStream(MediaStream mediaStream) {
            }

            @Override
            public void onRemoveStream(MediaStream mediaStream) {
            }

            @Override
            public void onDataChannel(DataChannel dataChannel) {
                attachDataChannel(dataChannel);
            }

            @Override
            public void onRenegotiationNeeded() {
            }

            @Override
            public void onTrack(RtpTransceiver transceiver) {
                MediaStreamTrack track = transceiver.getReceiver().track();
                if (track instanceof VideoTrack) {
                    VideoTrack videoTrack = (VideoTrack) track;
                    videoTrack.setEnabled(true);
                    mainHandler.post(() -> listener.onRemoteVideoTrack(videoTrack));
                }
            }
        });

        if (peerConnection == null) {
            listener.onError("Failed to create WebRTC PeerConnection.");
            return;
        }

        // Voice channel on the same PeerConnection (Opus + AEC/NS)
        setupLocalAudioTrack();

        // Host creates the Dual-Lane DataChannels in the SDP offer
        if (isHost) {
            createDualLaneDataChannels();
        }
    }

    private void setupLocalAudioTrack() {
        if (peerConnection == null) return;
        MediaConstraints audioConstraints = new MediaConstraints();
        audioConstraints.mandatory.add(
                new MediaConstraints.KeyValuePair("googEchoCancellation", "true"));
        audioConstraints.mandatory.add(
                new MediaConstraints.KeyValuePair("googAutoGainControl", "true"));
        audioConstraints.mandatory.add(
                new MediaConstraints.KeyValuePair("googNoiseSuppression", "true"));
        audioConstraints.mandatory.add(
                new MediaConstraints.KeyValuePair("googHighpassFilter", "true"));

        audioSource = factory.createAudioSource(audioConstraints);
        localAudioTrack = factory.createAudioTrack(AUDIO_TRACK_ID, audioSource);
        localAudioTrack.setEnabled(micEnabled);
        peerConnection.addTrack(localAudioTrack, Collections.singletonList("linkdesk_stream"));
    }

    /**
     * HOST: Starts ScreenCapturerAndroid inside MediaProjection Foreground Service.
     * Targets 1080p@30fps on Wi-Fi / 720p@24fps on mobile data with MAINTAIN_RESOLUTION.
     */
    public void startScreenCapture(@NonNull Intent mediaProjectionData, int maxWidth, int maxHeight) {
        if (peerConnection == null || closed.get()) {
            return;
        }
        boolean onWifi = isOnUnmeteredWifi();
        int targetWidth = onWifi ? Math.min(1080, maxWidth) : Math.min(720, maxWidth);
        int targetHeight = onWifi ? Math.min(2400, maxHeight) : Math.min(1600, maxHeight);
        // Keep aspect ratio and even dimensions for H.264 MediaCodec compatibility
        if (maxWidth > 0 && maxHeight > 0) {
            float scale = onWifi ? Math.min(1.0f, 1080f / Math.min(maxWidth, maxHeight))
                    : Math.min(1.0f, 720f / Math.min(maxWidth, maxHeight));
            targetWidth = Math.max(2, ((int) (maxWidth * scale)) & ~1);
            targetHeight = Math.max(2, ((int) (maxHeight * scale)) & ~1);
        }
        int targetFps = onWifi ? 30 : 24;

        // isScreencast = true for crisp text rendering & fast delta updates
        videoSource = factory.createVideoSource(true);
        surfaceTextureHelper = SurfaceTextureHelper.create("LinkDeskCaptureThread", eglBase.getEglBaseContext());

        screenCapturer = new ScreenCapturerAndroid(
                mediaProjectionData,
                new android.media.projection.MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        Log.i(TAG, "MediaProjection stopped by user or system.");
                        mainHandler.post(() -> listener.onConnectionStateChanged(
                                PeerConnection.PeerConnectionState.CLOSED));
                    }
                }
        );

        screenCapturer.initialize(surfaceTextureHelper, appContext, videoSource.getCapturerObserver());
        screenCapturer.startCapture(targetWidth, targetHeight, targetFps);

        localVideoTrack = factory.createVideoTrack(VIDEO_TRACK_ID, videoSource);
        localVideoTrack.setEnabled(true);
        videoSender = peerConnection.addTrack(localVideoTrack, Collections.singletonList("linkdesk_stream"));
        applyVideoEncoderParameters(onWifi);

        Log.i(TAG, "ScreenCapture started: " + targetWidth + "x" + targetHeight + "@" + targetFps + "fps (wifi=" + onWifi + ")");
    }

    private void applyVideoEncoderParameters(boolean onWifi) {
        if (videoSender == null) return;
        RtpParameters params = videoSender.getParameters();
        if (params == null) return;
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION;
        if (params.encodings != null && !params.encodings.isEmpty()) {
            RtpParameters.Encoding encoding = params.encodings.get(0);
            encoding.minBitrateBps = 1_500_000;
            encoding.maxBitrateBps = onWifi ? 4_000_000 : 2_500_000;
            encoding.maxFramerate = onWifi ? 30 : 24;
        }
        videoSender.setParameters(params);
    }

    private void createDualLaneDataChannels() {
        if (peerConnection == null) return;

        // Fast Lane: unreliable, unordered (never retransmit stale drag/swipe coordinates)
        DataChannel.Init fastInit = new DataChannel.Init();
        fastInit.ordered = false;
        fastInit.maxRetransmits = 0;
        DataChannel fast = peerConnection.createDataChannel(CHANNEL_FAST, fastInit);
        attachDataChannel(fast);

        // Safe Lane: reliable, ordered (taps, long-presses, global actions, RTT probes)
        DataChannel.Init safeInit = new DataChannel.Init();
        safeInit.ordered = true;
        DataChannel safe = peerConnection.createDataChannel(CHANNEL_SAFE, safeInit);
        attachDataChannel(safe);
    }

    private void attachDataChannel(@NonNull DataChannel channel) {
        String label = channel.label();
        boolean isFast = CHANNEL_FAST.equals(label);
        if (isFast) {
            fastDataChannel = channel;
        } else if (CHANNEL_SAFE.equals(label)) {
            safeDataChannel = channel;
        }
        channel.registerObserver(new DataChannel.Observer() {
            @Override
            public void onBufferedAmountChange(long previousAmount) {
            }

            @Override
            public void onStateChange() {
                Log.i(TAG, "DataChannel [" + label + "] state: " + channel.state());
            }

            @Override
            public void onMessage(DataChannel.Buffer buffer) {
                if (buffer == null || !buffer.binary || buffer.data == null) {
                    return;
                }
                InputPacket packet = InputPacket.decode(buffer.data);
                if (packet == null) return;

                if (packet.type == InputPacket.TYPE_PING) {
                    sendPacket(InputPacket.pongFromPing(packet));
                    return;
                }
                if (packet.type == InputPacket.TYPE_PONG) {
                    long sentMs = packet.extractTimestampMillis();
                    long nowMs = SystemClock.elapsedRealtime();
                    if (sentMs > 0 && nowMs >= sentMs) {
                        int rtt = (int) Math.min(9999L, nowMs - sentMs);
                        mainHandler.post(() -> listener.onRttUpdated(rtt));
                    }
                    return;
                }
                listener.onInputPacketReceived(packet, isFast);
            }
        });
    }

    /**
     * Routes binary InputPackets to the optimal DataChannel lane.
     */
    public boolean sendPacket(@NonNull InputPacket packet) {
        if (closed.get()) return false;
        DataChannel target = packet.isFastLane() ? fastDataChannel : safeDataChannel;
        if (target == null || target.state() != DataChannel.State.OPEN) {
            return false;
        }
        ByteBuffer payload = packet.encode();
        return target.send(new DataChannel.Buffer(payload, true));
    }

    public void setMicEnabled(boolean enabled) {
        this.micEnabled = enabled;
        if (localAudioTrack != null) {
            localAudioTrack.setEnabled(enabled);
        }
    }

    public boolean isMicEnabled() {
        return micEnabled;
    }

    public void createOffer() {
        if (peerConnection == null || closed.get()) return;
        MediaConstraints constraints = new MediaConstraints();
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));

        peerConnection.createOffer(new SimpleSdpObserver("createOffer") {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                if (closed.get() || peerConnection == null) return;
                String tunedSdp = tuneSdpForZeroLatency(sdp.description);
                SessionDescription tuned = new SessionDescription(sdp.type, tunedSdp);
                peerConnection.setLocalDescription(new SimpleSdpObserver("setLocalOffer") {
                    @Override
                    public void onSetSuccess() {
                        mainHandler.post(() -> listener.onOfferCreated(tunedSdp));
                    }
                }, tuned);
            }
        }, constraints);
    }

    public void setRemoteOfferAndCreateAnswer(@NonNull String remoteOfferSdp) {
        if (peerConnection == null || closed.get()) return;
        SessionDescription offer = new SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp);
        peerConnection.setRemoteDescription(new SimpleSdpObserver("setRemoteOffer") {
            @Override
            public void onSetSuccess() {
                remoteDescriptionSet = true;
                drainPendingCandidates();
                createAnswer();
            }
        }, offer);
    }

    private void createAnswer() {
        if (peerConnection == null || closed.get()) return;
        MediaConstraints constraints = new MediaConstraints();
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"));

        peerConnection.createAnswer(new SimpleSdpObserver("createAnswer") {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
                if (closed.get() || peerConnection == null) return;
                String tunedSdp = tuneSdpForZeroLatency(sdp.description);
                SessionDescription tuned = new SessionDescription(sdp.type, tunedSdp);
                peerConnection.setLocalDescription(new SimpleSdpObserver("setLocalAnswer") {
                    @Override
                    public void onSetSuccess() {
                        mainHandler.post(() -> listener.onAnswerCreated(tunedSdp));
                    }
                }, tuned);
            }
        }, constraints);
    }

    public void setRemoteAnswer(@NonNull String remoteAnswerSdp) {
        if (peerConnection == null || closed.get()) return;
        SessionDescription answer = new SessionDescription(SessionDescription.Type.ANSWER, remoteAnswerSdp);
        peerConnection.setRemoteDescription(new SimpleSdpObserver("setRemoteAnswer") {
            @Override
            public void onSetSuccess() {
                remoteDescriptionSet = true;
                drainPendingCandidates();
            }
        }, answer);
    }

    public void addRemoteIceCandidate(@NonNull String sdpMid, int sdpMLineIndex, @NonNull String candidateSdp) {
        IceCandidate candidate = new IceCandidate(sdpMid, sdpMLineIndex, candidateSdp);
        if (peerConnection != null && remoteDescriptionSet) {
            peerConnection.addIceCandidate(candidate);
        } else {
            synchronized (pendingRemoteCandidates) {
                pendingRemoteCandidates.add(candidate);
            }
        }
    }

    private void drainPendingCandidates() {
        if (peerConnection == null) return;
        List<IceCandidate> copy;
        synchronized (pendingRemoteCandidates) {
            copy = new ArrayList<>(pendingRemoteCandidates);
            pendingRemoteCandidates.clear();
        }
        for (IceCandidate c : copy) {
            peerConnection.addIceCandidate(c);
        }
    }

    private void startRttLoop() {
        if (rttLoopRunning || closed.get()) return;
        rttLoopRunning = true;
        mainHandler.post(rttProbeRunnable);
    }

    private void stopRttLoop() {
        rttLoopRunning = false;
        mainHandler.removeCallbacks(rttProbeRunnable);
    }

    private void sendPing() {
        sendPacket(InputPacket.ping(SystemClock.elapsedRealtime()));
    }

    /**
     * Prioritizes H.264 Constrained Baseline (zero B-frames) in m=video and
     * tunes Opus fmtp for low-latency 20ms frames with in-band FEC.
     */
    @NonNull
    private static String tuneSdpForZeroLatency(@NonNull String sdp) {
        String withH264 = preferH264Codec(sdp);
        return tuneOpusFmtp(withH264);
    }

    @NonNull
    private static String preferH264Codec(@NonNull String sdp) {
        String[] lines = sdp.split("\r\n");
        int videoMLineIndex = -1;
        List<String> h264Payloads = new ArrayList<>();
        List<String> cbpPayloads = new ArrayList<>();

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.startsWith("m=video ")) {
                videoMLineIndex = i;
            } else if (videoMLineIndex != -1 && line.startsWith("a=rtpmap:") && line.toUpperCase().contains("H264/90000")) {
                int sp = line.indexOf(' ');
                if (sp > "a=rtpmap:".length()) {
                    h264Payloads.add(line.substring("a=rtpmap:".length(), sp));
                }
            } else if (videoMLineIndex != -1 && line.startsWith("a=fmtp:")) {
                String lower = line.toLowerCase();
                if (lower.contains("profile-level-id=42e0")) {
                    int sp = line.indexOf(' ');
                    if (sp > "a=fmtp:".length()) {
                        cbpPayloads.add(line.substring("a=fmtp:".length(), sp));
                    }
                }
            }
        }

        if (videoMLineIndex == -1 || h264Payloads.isEmpty()) {
            return sdp;
        }

        String[] mParts = lines[videoMLineIndex].split(" ");
        if (mParts.length <= 3) return sdp;

        List<String> ordered = new ArrayList<>();
        ordered.addAll(Arrays.asList(mParts).subList(0, 3));

        List<String> originalPayloads = Arrays.asList(mParts).subList(3, mParts.length);
        // 1. H.264 Constrained Baseline (zero B-frames) first
        for (String pt : cbpPayloads) {
            if (originalPayloads.contains(pt) && !ordered.contains(pt)) ordered.add(pt);
        }
        // 2. Remaining H.264 payloads
        for (String pt : h264Payloads) {
            if (originalPayloads.contains(pt) && !ordered.contains(pt)) ordered.add(pt);
        }
        // 3. Fallback codecs
        for (String pt : originalPayloads) {
            if (!ordered.contains(pt)) ordered.add(pt);
        }

        lines[videoMLineIndex] = String.join(" ", ordered);
        return String.join("\r\n", lines) + "\r\n";
    }

    @NonNull
    private static String tuneOpusFmtp(@NonNull String sdp) {
        String[] lines = sdp.split("\r\n");
        String opusPt = null;
        for (String line : lines) {
            if (line.startsWith("a=rtpmap:") && line.toLowerCase().contains("opus/48000")) {
                int sp = line.indexOf(' ');
                if (sp > "a=rtpmap:".length()) {
                    opusPt = line.substring("a=rtpmap:".length(), sp);
                    break;
                }
            }
        }
        if (opusPt == null) return sdp;
        String fmtpPrefix = "a=fmtp:" + opusPt + " ";
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].startsWith(fmtpPrefix)) {
                String existing = lines[i];
                if (!existing.contains("ptime=")) {
                    existing += ";ptime=20;minptime=10";
                }
                if (!existing.contains("useinbandfec=")) {
                    existing += ";useinbandfec=1";
                }
                lines[i] = existing;
                break;
            }
        }
        return String.join("\r\n", lines) + "\r\n";
    }

    private boolean isOnUnmeteredWifi() {
        ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        if (active == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(active);
        return caps != null
                && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    /**
     * Instant Kill Switch teardown: releases capturer, tracks, DataChannels, PeerConnection, and EglBase.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        stopRttLoop();
        try {
            if (fastDataChannel != null) {
                fastDataChannel.close();
                fastDataChannel.dispose();
                fastDataChannel = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (safeDataChannel != null) {
                safeDataChannel.close();
                safeDataChannel.dispose();
                safeDataChannel = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (screenCapturer != null) {
                screenCapturer.stopCapture();
                screenCapturer.dispose();
                screenCapturer = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (localVideoTrack != null) {
                localVideoTrack.dispose();
                localVideoTrack = null;
            }
            if (videoSource != null) {
                videoSource.dispose();
                videoSource = null;
            }
            if (surfaceTextureHelper != null) {
                surfaceTextureHelper.dispose();
                surfaceTextureHelper = null;
            }
            if (localAudioTrack != null) {
                localAudioTrack.dispose();
                localAudioTrack = null;
            }
            if (audioSource != null) {
                audioSource.dispose();
                audioSource = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (peerConnection != null) {
                peerConnection.close();
                peerConnection.dispose();
                peerConnection = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (audioDeviceModule != null) {
                audioDeviceModule.release();
                audioDeviceModule = null;
            }
        } catch (Exception ignored) {
        }
        try {
            if (factory != null) {
                factory.dispose();
                factory = null;
            }
        } catch (Exception ignored) {
        }
        try {
            eglBase.release();
        } catch (Exception ignored) {
        }
    }

    private static class SimpleSdpObserver implements SdpObserver {
        private final String op;

        SimpleSdpObserver(String op) {
            this.op = op;
        }

        @Override
        public void onCreateSuccess(SessionDescription sdp) {
        }

        @Override
        public void onSetSuccess() {
        }

        @Override
        public void onCreateFailure(String error) {
            Log.e(TAG, op + " create failure: " + error);
        }

        @Override
        public void onSetFailure(String error) {
            Log.e(TAG, op + " set failure: " + error);
        }
    }
}
