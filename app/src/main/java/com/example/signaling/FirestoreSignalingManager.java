package com.example.signaling;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.example.R;
import com.example.core.FirestoreErrorLogger;
import com.example.core.FirestoreErrorLogger.OperationType;
import com.google.firebase.Timestamp;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.DocumentChange;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.ListenerRegistration;
import com.google.firebase.firestore.QueryDocumentSnapshot;
import com.google.firebase.firestore.WriteBatch;

import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ephemeral Cloud Firestore signaling manager.
 *
 * Strictly handles:
 *  - 6-digit room pairing & mandatory host approval handshake
 *  - SDP offer/answer exchange
 *  - Trickle ICE candidate exchange (offerCandidates / answerCandidates)
 *  - Immediate deletion upon WebRTC CONNECTED or after 2 minutes of inactivity
 *
 * Video, audio, and remote control packets NEVER touch Firestore.
 */
public final class FirestoreSignalingManager {

    private static final String TAG = "SignalingMgr";
    public static final long ROOM_TTL_MILLIS = 2 * 60 * 1000L; // 2 minutes

    private final FirebaseFirestore db;
    private final FirebaseAuth auth;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Nullable private ListenerRegistration roomListener;
    @Nullable private ListenerRegistration remoteIceListener;
    @Nullable private Runnable expiryRunnable;
    @Nullable private String activeRoomId;
    @Nullable private String currentHostUid;
    @Nullable private String currentViewerUid;
    private boolean isHostRole;
    private final AtomicBoolean deleted = new AtomicBoolean(false);

    public interface RoomCallback {
        void onRoomReady(@NonNull String roomId);
        void onRoomUpdated(@NonNull RoomModels.RoomState state);
        void onRemoteIceCandidate(@NonNull RoomModels.IceCandidateData candidate);
        void onRoomClosedOrExpired(@NonNull String reason);
        void onError(@NonNull String message);
    }

    public interface ActionCallback {
        void onSuccess();
        void onError(@NonNull String message);
    }

    public FirestoreSignalingManager(@NonNull Context context) {
        String databaseId = context.getApplicationContext()
                .getString(R.string.firestore_database_id);
        this.db = FirebaseFirestore.getInstance(databaseId);
        this.auth = FirebaseAuth.getInstance();
    }

    @Nullable
    public String getActiveRoomId() {
        return activeRoomId;
    }

    @Nullable
    public String getCurrentViewerUid() {
        return currentViewerUid;
    }

    @Nullable
    public String getCurrentHostUid() {
        return currentHostUid;
    }

    private @Nullable String requireAuthenticatedUid() {
        FirebaseUser user = auth.getCurrentUser();
        if (user == null || user.getUid().trim().isEmpty()) {
            return null;
        }
        return user.getUid();
    }

    /**
     * HOST: Creates a fresh 6-digit waiting room and listens for incoming viewer requests.
     */
    public void createHostRoom(
            @NonNull String hostDisplayName,
            @NonNull RoomCallback callback
    ) {
        String uid = requireAuthenticatedUid();
        if (uid == null) {
            callback.onError("Please sign in with Google first.");
            return;
        }
        cleanupListenersOnly();
        deleted.set(false);
        isHostRole = true;
        currentHostUid = uid;
        currentViewerUid = null;

        String roomCode = RoomModels.generateRoomCode();
        activeRoomId = roomCode;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomCode;

        Map<String, Object> payload = new HashMap<>();
        payload.put(RoomModels.FIELD_HOST_UID, uid);
        payload.put(RoomModels.FIELD_HOST_NAME, clampName(hostDisplayName));
        payload.put(RoomModels.FIELD_STATUS, RoomModels.STATUS_WAITING);
        payload.put(RoomModels.FIELD_ALLOW_TOUCH, false);
        payload.put(RoomModels.FIELD_CREATED_AT, FieldValue.serverTimestamp());
        payload.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());
        payload.put(RoomModels.FIELD_EXPIRES_AT,
                new Timestamp(new Date(System.currentTimeMillis() + ROOM_TTL_MILLIS)));

        db.collection(RoomModels.COLLECTION_ROOMS).document(roomCode)
                .set(payload)
                .addOnSuccessListener(unused -> {
                    scheduleAutoExpiry(roomCode, callback);
                    callback.onRoomReady(roomCode);
                    attachRoomListener(roomCode, callback);
                })
                .addOnFailureListener(e -> {
                    FirestoreErrorLogger.handleFirestoreError(e, OperationType.CREATE, path);
                    callback.onError("Could not create room code. Check connection.");
                });
    }

    /**
     * HOST SERVICE: Attaches to a room already approved by the host in MainActivity,
     * after MediaProjection permission has been granted.
     */
    public void attachApprovedHostRoom(
            @NonNull String roomId,
            @NonNull String approvedViewerUid,
            @NonNull RoomCallback callback
    ) {
        String uid = requireAuthenticatedUid();
        if (uid == null) {
            callback.onError("Please sign in with Google first.");
            return;
        }
        cleanupListenersOnly();
        deleted.set(false);
        isHostRole = true;
        activeRoomId = roomId;
        currentHostUid = uid;
        currentViewerUid = approvedViewerUid;

        scheduleAutoExpiry(roomId, callback);
        attachRoomListener(roomId, callback);
        attachRemoteIceListener(roomId, true, uid, callback);
    }

    /**
     * VIEWER: Looks up an exact 6-digit waiting room and submits a join request.
     * The host MUST explicitly tap "Allow" before SDP/ICE exchange begins.
     */
    public void requestJoinRoom(
            @NonNull String rawRoomCode,
            @NonNull String viewerDisplayName,
            boolean wantsTouchControl,
            @NonNull RoomCallback callback
    ) {
        String uid = requireAuthenticatedUid();
        if (uid == null) {
            callback.onError("Please sign in with Google first.");
            return;
        }
        String roomCode = rawRoomCode.replaceAll("[^0-9]", "");
        if (!RoomModels.isValidRoomCode(roomCode)) {
            callback.onError("Enter a valid 6-digit code.");
            return;
        }

        cleanupListenersOnly();
        deleted.set(false);
        isHostRole = false;
        activeRoomId = roomCode;
        currentViewerUid = uid;
        currentHostUid = null;

        String path = RoomModels.COLLECTION_ROOMS + "/" + roomCode;
        DocumentReference roomRef = db.collection(RoomModels.COLLECTION_ROOMS).document(roomCode);

        roomRef.get()
                .addOnSuccessListener(snapshot -> {
                    if (!snapshot.exists()) {
                        callback.onError("Room not found or expired.");
                        return;
                    }
                    String hostUid = snapshot.getString(RoomModels.FIELD_HOST_UID);
                    String status = snapshot.getString(RoomModels.FIELD_STATUS);
                    if (hostUid == null || !RoomModels.STATUS_WAITING.equals(status)) {
                        callback.onError("Room is no longer accepting requests.");
                        return;
                    }
                    if (hostUid.equals(uid)) {
                        callback.onError("Cannot connect a phone to itself.");
                        return;
                    }
                    currentHostUid = hostUid;

                    Map<String, Object> requestPayload = new HashMap<>();
                    requestPayload.put(RoomModels.FIELD_VIEWER_UID, uid);
                    requestPayload.put(RoomModels.FIELD_VIEWER_NAME, clampName(viewerDisplayName));
                    requestPayload.put(RoomModels.FIELD_VIEWER_WANTS_TOUCH, wantsTouchControl);
                    requestPayload.put(RoomModels.FIELD_STATUS, RoomModels.STATUS_REQUESTED);
                    requestPayload.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());

                    roomRef.update(requestPayload)
                            .addOnSuccessListener(unused -> {
                                scheduleAutoExpiry(roomCode, callback);
                                callback.onRoomReady(roomCode);
                                attachRoomListener(roomCode, callback);
                                attachRemoteIceListener(roomCode, false, uid, callback);
                            })
                            .addOnFailureListener(e -> {
                                FirestoreErrorLogger.handleFirestoreError(e, OperationType.UPDATE, path);
                                callback.onError("Request rejected or room expired.");
                            });
                })
                .addOnFailureListener(e -> {
                    FirestoreErrorLogger.handleFirestoreError(e, OperationType.GET, path);
                    callback.onError("Unable to reach room. Check code and network.");
                });
    }

    /**
     * HOST: Approves or declines the viewer's incoming connection request.
     */
    public void respondToRequest(
            @NonNull String roomId,
            boolean approve,
            boolean allowTouch,
            @Nullable ActionCallback callback
    ) {
        String uid = requireAuthenticatedUid();
        if (uid == null) {
            if (callback != null) callback.onError("Not signed in.");
            return;
        }
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId;
        Map<String, Object> update = new HashMap<>();
        update.put(RoomModels.FIELD_STATUS,
                approve ? RoomModels.STATUS_APPROVED : RoomModels.STATUS_DECLINED);
        update.put(RoomModels.FIELD_ALLOW_TOUCH, approve && allowTouch);
        update.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());

        db.collection(RoomModels.COLLECTION_ROOMS).document(roomId)
                .update(update)
                .addOnSuccessListener(unused -> {
                    if (callback != null) callback.onSuccess();
                })
                .addOnFailureListener(e -> {
                    FirestoreErrorLogger.handleFirestoreError(e, OperationType.UPDATE, path);
                    if (callback != null) callback.onError("Failed to respond to request.");
                });
    }

    /**
     * HOST: Toggles touch control permission during an active session.
     */
    public void updateAllowTouch(@NonNull String roomId, boolean allowTouch) {
        if (requireAuthenticatedUid() == null) return;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId;
        Map<String, Object> update = new HashMap<>();
        update.put(RoomModels.FIELD_ALLOW_TOUCH, allowTouch);
        update.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());
        db.collection(RoomModels.COLLECTION_ROOMS).document(roomId)
                .update(update)
                .addOnFailureListener(e ->
                        FirestoreErrorLogger.handleFirestoreError(e, OperationType.UPDATE, path));
    }

    /**
     * HOST: Publishes SDP offer after approving the viewer.
     */
    public void publishOffer(@NonNull String roomId, @NonNull String sdp) {
        if (requireAuthenticatedUid() == null) return;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId;
        Map<String, Object> update = new HashMap<>();
        update.put(RoomModels.FIELD_OFFER_SDP, sdp);
        update.put(RoomModels.FIELD_OFFER_TYPE, "offer");
        update.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());
        db.collection(RoomModels.COLLECTION_ROOMS).document(roomId)
                .update(update)
                .addOnFailureListener(e ->
                        FirestoreErrorLogger.handleFirestoreError(e, OperationType.UPDATE, path));
    }

    /**
     * VIEWER: Publishes SDP answer after receiving host's offer.
     */
    public void publishAnswer(@NonNull String roomId, @NonNull String sdp) {
        if (requireAuthenticatedUid() == null) return;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId;
        Map<String, Object> update = new HashMap<>();
        update.put(RoomModels.FIELD_ANSWER_SDP, sdp);
        update.put(RoomModels.FIELD_ANSWER_TYPE, "answer");
        update.put(RoomModels.FIELD_UPDATED_AT, FieldValue.serverTimestamp());
        db.collection(RoomModels.COLLECTION_ROOMS).document(roomId)
                .update(update)
                .addOnFailureListener(e ->
                        FirestoreErrorLogger.handleFirestoreError(e, OperationType.UPDATE, path));
    }

    /**
     * Publishes a Trickle ICE candidate to the appropriate subcollection with denormalized UIDs.
     */
    public void sendIceCandidate(
            @NonNull String roomId,
            boolean isHostSender,
            @NonNull String sdpMid,
            int sdpMLineIndex,
            @NonNull String candidateSdp
    ) {
        String uid = requireAuthenticatedUid();
        if (uid == null || currentHostUid == null || currentViewerUid == null) {
            return;
        }
        String subCol = isHostSender
                ? RoomModels.SUBCOL_OFFER_CANDIDATES
                : RoomModels.SUBCOL_ANSWER_CANDIDATES;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId + "/" + subCol;

        Map<String, Object> payload = new HashMap<>();
        payload.put(RoomModels.FIELD_HOST_UID, isHostSender ? uid : currentHostUid);
        payload.put(RoomModels.FIELD_VIEWER_UID, isHostSender ? currentViewerUid : uid);
        payload.put(RoomModels.FIELD_SDP_MID, sdpMid.length() <= 64 ? sdpMid : sdpMid.substring(0, 64));
        payload.put(RoomModels.FIELD_SDP_M_LINE_INDEX, Math.max(0, Math.min(32, sdpMLineIndex)));
        payload.put(RoomModels.FIELD_CANDIDATE, candidateSdp);
        payload.put(RoomModels.FIELD_CREATED_AT, FieldValue.serverTimestamp());

        db.collection(RoomModels.COLLECTION_ROOMS)
                .document(roomId)
                .collection(subCol)
                .add(payload)
                .addOnFailureListener(e ->
                        FirestoreErrorLogger.handleFirestoreError(e, OperationType.CREATE, path));
    }

    /**
     * Marks connected and immediately deletes the room document + ICE subcollections.
     * Ensures zero lingering signaling metadata in Firestore.
     */
    public void onPeerConnectedAndDeleteRoom(@NonNull String roomId) {
        if (requireAuthenticatedUid() == null) return;
        if (!deleted.compareAndSet(false, true)) {
            return;
        }
        cancelExpiryTimer();
        deleteRoomAndSubcollections(roomId);
    }

    /**
     * Deletes the room document immediately (used on kill switch, decline, cancel, or 2-min TTL).
     */
    public void deleteRoomImmediately(@Nullable String roomId) {
        cancelExpiryTimer();
        cleanupListenersOnly();
        if (roomId == null || !RoomModels.isValidRoomCode(roomId)) {
            return;
        }
        if (requireAuthenticatedUid() == null) {
            return;
        }
        if (!deleted.compareAndSet(false, true)) {
            return;
        }
        deleteRoomAndSubcollections(roomId);
    }

    private void deleteRoomAndSubcollections(@NonNull String roomId) {
        String uid = requireAuthenticatedUid();
        if (uid == null) return;
        String filterField = isHostRole ? RoomModels.FIELD_HOST_UID : RoomModels.FIELD_VIEWER_UID;
        DocumentReference roomRef = db.collection(RoomModels.COLLECTION_ROOMS).document(roomId);

        deleteSubcollection(roomRef, RoomModels.SUBCOL_OFFER_CANDIDATES, filterField, uid);
        deleteSubcollection(roomRef, RoomModels.SUBCOL_ANSWER_CANDIDATES, filterField, uid);

        roomRef.delete()
                .addOnSuccessListener(unused -> {
                    Log.i(TAG, "Signaling room deleted: " + roomId);
                    if (roomId.equals(activeRoomId)) {
                        activeRoomId = null;
                    }
                })
                .addOnFailureListener(e ->
                        FirestoreErrorLogger.handleFirestoreError(
                                e, OperationType.DELETE, RoomModels.COLLECTION_ROOMS + "/" + roomId));
    }

    private void deleteSubcollection(
            @NonNull DocumentReference roomRef,
            @NonNull String subCol,
            @NonNull String filterField,
            @NonNull String uid
    ) {
        roomRef.collection(subCol)
                .whereEqualTo(filterField, uid)
                .get()
                .addOnSuccessListener(snapshots -> {
                    if (snapshots.isEmpty()) return;
                    WriteBatch batch = db.batch();
                    for (QueryDocumentSnapshot doc : snapshots) {
                        batch.delete(doc.getReference());
                    }
                    batch.commit().addOnFailureListener(e ->
                            Log.w(TAG, "ICE cleanup partial failure: " + e.getMessage()));
                })
                .addOnFailureListener(e ->
                        Log.w(TAG, "ICE cleanup query skipped: " + e.getMessage()));
    }

    private void attachRoomListener(@NonNull String roomId, @NonNull RoomCallback callback) {
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId;
        roomListener = db.collection(RoomModels.COLLECTION_ROOMS)
                .document(roomId)
                .addSnapshotListener((snapshot, error) -> {
                    if (error != null) {
                        if (!deleted.get()) {
                            FirestoreErrorLogger.handleFirestoreError(error, OperationType.GET, path);
                            callback.onError("Signaling listener lost connection.");
                        }
                        return;
                    }
                    if (snapshot == null || !snapshot.exists()) {
                        if (!deleted.get()) {
                            callback.onRoomClosedOrExpired("Room expired or closed.");
                        }
                        return;
                    }
                    RoomModels.RoomState state = parseRoomState(roomId, snapshot);
                    if (state.viewerUid != null && currentViewerUid == null) {
                        currentViewerUid = state.viewerUid;
                    }
                    if (isHostRole && remoteIceListener == null
                            && RoomModels.STATUS_APPROVED.equals(state.status)
                            && currentHostUid != null) {
                        attachRemoteIceListener(roomId, true, currentHostUid, callback);
                    }
                    callback.onRoomUpdated(state);
                });
    }

    private void attachRemoteIceListener(
            @NonNull String roomId,
            boolean isHostListening,
            @NonNull String myUid,
            @NonNull RoomCallback callback
    ) {
        if (remoteIceListener != null) {
            remoteIceListener.remove();
        }
        String subCol = isHostListening
                ? RoomModels.SUBCOL_ANSWER_CANDIDATES
                : RoomModels.SUBCOL_OFFER_CANDIDATES;
        String filterField = isHostListening
                ? RoomModels.FIELD_HOST_UID
                : RoomModels.FIELD_VIEWER_UID;
        String path = RoomModels.COLLECTION_ROOMS + "/" + roomId + "/" + subCol;

        // Rule-aligned query: matches allow list predicate (rules are not filters)
        remoteIceListener = db.collection(RoomModels.COLLECTION_ROOMS)
                .document(roomId)
                .collection(subCol)
                .whereEqualTo(filterField, myUid)
                .addSnapshotListener((snapshots, error) -> {
                    if (error != null) {
                        if (!deleted.get()) {
                            FirestoreErrorLogger.handleFirestoreError(error, OperationType.LIST, path);
                        }
                        return;
                    }
                    if (snapshots == null) return;
                    for (DocumentChange change : snapshots.getDocumentChanges()) {
                        if (change.getType() == DocumentChange.Type.ADDED) {
                            QueryDocumentSnapshot doc = change.getDocument();
                            String candidate = doc.getString(RoomModels.FIELD_CANDIDATE);
                            String mid = doc.getString(RoomModels.FIELD_SDP_MID);
                            Long lineIndexLong = doc.getLong(RoomModels.FIELD_SDP_M_LINE_INDEX);
                            if (candidate != null && lineIndexLong != null) {
                                callback.onRemoteIceCandidate(new RoomModels.IceCandidateData(
                                        mid != null ? mid : "",
                                        lineIndexLong.intValue(),
                                        candidate
                                ));
                            }
                        }
                    }
                });
    }

    private void scheduleAutoExpiry(@NonNull String roomId, @NonNull RoomCallback callback) {
        cancelExpiryTimer();
        expiryRunnable = () -> {
            if (!deleted.get()) {
                Log.i(TAG, "Room TTL expired (2m): deleting " + roomId);
                deleteRoomImmediately(roomId);
                callback.onRoomClosedOrExpired("Pairing code expired after 2 minutes.");
            }
        };
        mainHandler.postDelayed(expiryRunnable, ROOM_TTL_MILLIS);
    }

    private void cancelExpiryTimer() {
        if (expiryRunnable != null) {
            mainHandler.removeCallbacks(expiryRunnable);
            expiryRunnable = null;
        }
    }

    public void cleanupListenersOnly() {
        cancelExpiryTimer();
        if (roomListener != null) {
            roomListener.remove();
            roomListener = null;
        }
        if (remoteIceListener != null) {
            remoteIceListener.remove();
            remoteIceListener = null;
        }
    }

    @NonNull
    private static RoomModels.RoomState parseRoomState(@NonNull String roomId, @NonNull DocumentSnapshot doc) {
        String hostUid = doc.getString(RoomModels.FIELD_HOST_UID);
        String hostName = doc.getString(RoomModels.FIELD_HOST_NAME);
        String viewerUid = doc.getString(RoomModels.FIELD_VIEWER_UID);
        String viewerName = doc.getString(RoomModels.FIELD_VIEWER_NAME);
        Boolean wantsTouch = doc.getBoolean(RoomModels.FIELD_VIEWER_WANTS_TOUCH);
        String status = doc.getString(RoomModels.FIELD_STATUS);
        Boolean allowTouch = doc.getBoolean(RoomModels.FIELD_ALLOW_TOUCH);
        String offerSdp = doc.getString(RoomModels.FIELD_OFFER_SDP);
        String answerSdp = doc.getString(RoomModels.FIELD_ANSWER_SDP);

        return new RoomModels.RoomState(
                roomId,
                hostUid != null ? hostUid : "",
                hostName != null ? hostName : "Host Phone",
                viewerUid,
                viewerName,
                Boolean.TRUE.equals(wantsTouch),
                status != null ? status : RoomModels.STATUS_WAITING,
                Boolean.TRUE.equals(allowTouch),
                offerSdp,
                answerSdp
        );
    }

    @NonNull
    private static String clampName(@NonNull String name) {
        String trimmed = name.trim();
        if (trimmed.isEmpty()) return "Verified User";
        return trimmed.length() <= 80 ? trimmed : trimmed.substring(0, 80);
    }
}
