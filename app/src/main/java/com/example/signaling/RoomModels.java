package com.example.signaling;

import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.security.SecureRandom;

/**
 * Schema constants and immutable snapshots for Firestore signaling rooms.
 * Field names and enum strings match firestore.rules 1:1.
 */
@Keep
public final class RoomModels {

    public static final String COLLECTION_ROOMS = "rooms";
    public static final String SUBCOL_OFFER_CANDIDATES = "offerCandidates";
    public static final String SUBCOL_ANSWER_CANDIDATES = "answerCandidates";

    // Strict room status enum strings (must match firestore.rules)
    public static final String STATUS_WAITING = "waiting";
    public static final String STATUS_REQUESTED = "requested";
    public static final String STATUS_APPROVED = "approved";
    public static final String STATUS_DECLINED = "declined";
    public static final String STATUS_CONNECTED = "connected";
    public static final String STATUS_CLOSED = "closed";

    // Field keys
    public static final String FIELD_HOST_UID = "hostUid";
    public static final String FIELD_HOST_NAME = "hostName";
    public static final String FIELD_VIEWER_UID = "viewerUid";
    public static final String FIELD_VIEWER_NAME = "viewerName";
    public static final String FIELD_VIEWER_WANTS_TOUCH = "viewerWantsTouch";
    public static final String FIELD_STATUS = "status";
    public static final String FIELD_ALLOW_TOUCH = "allowTouch";
    public static final String FIELD_OFFER_SDP = "offerSdp";
    public static final String FIELD_OFFER_TYPE = "offerType";
    public static final String FIELD_ANSWER_SDP = "answerSdp";
    public static final String FIELD_ANSWER_TYPE = "answerType";
    public static final String FIELD_CREATED_AT = "createdAt";
    public static final String FIELD_UPDATED_AT = "updatedAt";
    public static final String FIELD_EXPIRES_AT = "expiresAt";

    // Candidate field keys
    public static final String FIELD_SDP_MID = "sdpMid";
    public static final String FIELD_SDP_M_LINE_INDEX = "sdpMLineIndex";
    public static final String FIELD_CANDIDATE = "candidate";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private RoomModels() {
    }

    /**
     * Generates a cryptographically random 6-digit numeric pairing code (100000..999999).
     */
    @NonNull
    public static String generateRoomCode() {
        int code = 100000 + SECURE_RANDOM.nextInt(900000);
        return String.valueOf(code);
    }

    public static boolean isValidRoomCode(@Nullable String code) {
        return code != null && code.matches("^[0-9]{6}$");
    }

    @NonNull
    public static String formatRoomCode(@Nullable String code) {
        if (code == null || code.length() != 6) {
            return "— — —";
        }
        return code.substring(0, 3) + " " + code.substring(3, 6);
    }

    @Keep
    public static final class RoomState {
        public final String roomId;
        public final String hostUid;
        public final String hostName;
        @Nullable public final String viewerUid;
        @Nullable public final String viewerName;
        public final boolean viewerWantsTouch;
        public final String status;
        public final boolean allowTouch;
        @Nullable public final String offerSdp;
        @Nullable public final String answerSdp;

        public RoomState(
                String roomId,
                String hostUid,
                String hostName,
                @Nullable String viewerUid,
                @Nullable String viewerName,
                boolean viewerWantsTouch,
                String status,
                boolean allowTouch,
                @Nullable String offerSdp,
                @Nullable String answerSdp
        ) {
            this.roomId = roomId;
            this.hostUid = hostUid;
            this.hostName = hostName;
            this.viewerUid = viewerUid;
            this.viewerName = viewerName;
            this.viewerWantsTouch = viewerWantsTouch;
            this.status = status;
            this.allowTouch = allowTouch;
            this.offerSdp = offerSdp;
            this.answerSdp = answerSdp;
        }
    }

    @Keep
    public static final class IceCandidateData {
        public final String sdpMid;
        public final int sdpMLineIndex;
        public final String candidate;

        public IceCandidateData(String sdpMid, int sdpMLineIndex, String candidate) {
            this.sdpMid = sdpMid != null ? sdpMid : "";
            this.sdpMLineIndex = sdpMLineIndex;
            this.candidate = candidate;
        }
    }
}
