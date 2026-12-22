package com.example;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.example.auth.AuthManager;
import com.example.core.SessionBus;
import com.example.databinding.ActivityMainBinding;
import com.example.databinding.BottomSheetIncomingRequestBinding;
import com.example.service.RemoteControlAccessibilityService;
import com.example.service.ScreenCaptureService;
import com.example.signaling.FirestoreSignalingManager;
import com.example.signaling.RoomModels;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java MainActivity with XML ViewBinding.
 * Implements:
 *  - Google Sign-In Gate (Credential Manager)
 *  - Screen 1: Home / Connect (This Phone card + Connect card + bottom icon toggles)
 *  - Screen 2: Incoming Request Bottom Sheet (mandatory host approval)
 */
public class MainActivity extends AppCompatActivity implements SessionBus.Listener {

    private ActivityMainBinding binding;
    private AuthManager authManager;
    private FirestoreSignalingManager signalingManager;
    private FirebaseAuth firebaseAuth;

    private boolean fullControlPreferred = true;
    private boolean micEnabledPreferred = true;
    private boolean autoSignInAttempted = false;
    private boolean hostRoomStartedForUid = false;
    private boolean handingOffToService = false;
    @Nullable private String activeHostUid;
    @Nullable private String activeRoomCode;
    @Nullable private String approvedViewerUid;
    private boolean approvedAllowTouch;

    @Nullable private BottomSheetDialog incomingSheet;
    private String lastPromptedRequestKey;

    private final FirebaseAuth.AuthStateListener authStateListener = auth -> {
        FirebaseUser user = auth.getCurrentUser();
        runOnUiThread(() -> renderAuthState(user));
    };

    private final ActivityResultLauncher<Intent> mediaProjectionLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.StartActivityForResult(),
                    result -> {
                        handingOffToService = false;
                        if (result.getResultCode() == RESULT_OK && result.getData() != null
                                && activeRoomCode != null && approvedViewerUid != null) {
                            // Hand off approved signaling room to the Android 14+ Foreground Service
                            signalingManager.cleanupListenersOnly();
                            ScreenCaptureService.startHostSession(
                                    this,
                                    result.getResultCode(),
                                    result.getData(),
                                    activeRoomCode,
                                    approvedViewerUid,
                                    approvedAllowTouch,
                                    micEnabledPreferred
                            );
                        } else if (activeRoomCode != null) {
                            signalingManager.respondToRequest(activeRoomCode, false, false, null);
                            refreshHostRoom();
                        }
                    }
            );

    private final ActivityResultLauncher<String[]> permissionsLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestMultiplePermissions(),
                    results -> {
                        // Proceed cleanly even if user declined mic; screen share still works
                    }
            );

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        applyEdgeToEdgeInsets();

        firebaseAuth = FirebaseAuth.getInstance();
        authManager = new AuthManager(this);
        signalingManager = new FirestoreSignalingManager(this);

        wireUiActions();
        renderToggleStates();
        updateAccessibilityChip();
    }

    @Override
    protected void onStart() {
        super.onStart();
        SessionBus.addListener(this);
        firebaseAuth.addAuthStateListener(authStateListener);
        renderAuthState(firebaseAuth.getCurrentUser());
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccessibilityChip();
    }

    @Override
    protected void onStop() {
        firebaseAuth.removeAuthStateListener(authStateListener);
        SessionBus.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        dismissIncomingSheet();
        if (!handingOffToService && !SessionBus.getSnapshot().active && signalingManager != null) {
            signalingManager.deleteRoomImmediately(activeRoomCode);
        }
        super.onDestroy();
    }

    private void applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootMain, (view, windowInsets) -> {
            Insets sys = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            binding.topHeader.setPadding(
                    dp(20), sys.top + dp(12), dp(8), dp(8));
            binding.bottomToggleBar.setPadding(
                    dp(20), dp(12), dp(20), sys.bottom + dp(16));
            return windowInsets;
        });
    }

    private void wireUiActions() {
        binding.btnGoogleSignIn.setOnClickListener(v -> startInteractiveSignIn());

        binding.btnSignOut.setOnClickListener(v -> {
            ScreenCaptureService.killSession(this);
            signalingManager.deleteRoomImmediately(activeRoomCode);
            activeRoomCode = null;
            activeHostUid = null;
            hostRoomStartedForUid = false;
            authManager.signOut(this, () -> {
                binding.tvRoomCode.setText("— — —");
                renderAuthState(null);
            });
        });

        binding.chipA11yStatus.setOnClickListener(v -> openSetupSettings());

        binding.btnCopyCode.setOnClickListener(v -> copyRoomCode());
        binding.btnShareCode.setOnClickListener(v -> shareRoomCode());
        binding.btnRefreshCode.setOnClickListener(v -> refreshHostRoom());

        binding.btnConnect.setOnClickListener(v -> connectToRemotePhone());
        binding.etRemoteCode.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_GO
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                connectToRemotePhone();
                return true;
            }
            return false;
        });

        binding.btnToggleControlMode.setOnClickListener(v -> {
            fullControlPreferred = !fullControlPreferred;
            renderToggleStates();
        });

        binding.btnToggleMicHome.setOnClickListener(v -> {
            micEnabledPreferred = !micEnabledPreferred;
            if (micEnabledPreferred) {
                requestRuntimePermissionsIfNeeded();
            }
            renderToggleStates();
        });

        binding.btnStopHostBanner.setOnClickListener(v -> {
            ScreenCaptureService.killSession(this);
            refreshHostRoom();
        });
    }

    private void renderAuthState(@Nullable FirebaseUser user) {
        if (user == null) {
            binding.authGateContainer.setVisibility(View.VISIBLE);
            binding.homeContainer.setVisibility(View.GONE);
            binding.tvAuthError.setVisibility(View.GONE);
            activeHostUid = null;
            hostRoomStartedForUid = false;
            if (!autoSignInAttempted) {
                autoSignInAttempted = true;
                authManager.attemptAutoSignIn(this, new AuthManager.AuthCallback() {
                    @Override
                    public void onSuccess(@NonNull FirebaseUser signedIn) {
                        renderAuthState(signedIn);
                    }

                    @Override
                    public void onCancelled() {
                        // Show interactive Sign in with Google button
                    }

                    @Override
                    public void onError(@NonNull String message) {
                        // Show interactive Sign in with Google button
                    }
                });
            }
            return;
        }

        binding.authGateContainer.setVisibility(View.GONE);
        binding.homeContainer.setVisibility(View.VISIBLE);
        binding.progressAuth.setVisibility(View.INVISIBLE);
        binding.btnGoogleSignIn.setEnabled(true);

        String uid = user.getUid();
        if (!hostRoomStartedForUid || !uid.equals(activeHostUid)) {
            activeHostUid = uid;
            hostRoomStartedForUid = true;
            requestRuntimePermissionsIfNeeded();
            refreshHostRoom();
        }
    }

    private void startInteractiveSignIn() {
        binding.btnGoogleSignIn.setEnabled(false);
        binding.progressAuth.setVisibility(View.VISIBLE);
        binding.tvAuthError.setVisibility(View.GONE);

        authManager.signInWithGoogle(this, new AuthManager.AuthCallback() {
            @Override
            public void onSuccess(@NonNull FirebaseUser user) {
                binding.progressAuth.setVisibility(View.INVISIBLE);
                binding.btnGoogleSignIn.setEnabled(true);
                renderAuthState(user);
            }

            @Override
            public void onCancelled() {
                binding.progressAuth.setVisibility(View.INVISIBLE);
                binding.btnGoogleSignIn.setEnabled(true);
            }

            @Override
            public void onError(@NonNull String message) {
                binding.progressAuth.setVisibility(View.INVISIBLE);
                binding.btnGoogleSignIn.setEnabled(true);
                binding.tvAuthError.setText(message);
                binding.tvAuthError.setVisibility(View.VISIBLE);
            }
        });
    }

    private void refreshHostRoom() {
        if (firebaseAuth.getCurrentUser() == null || SessionBus.getSnapshot().active) {
            return;
        }
        dismissIncomingSheet();
        lastPromptedRequestKey = null;
        binding.tvHostStatus.setText(R.string.status_waiting);
        binding.dotHostReady.setBackgroundResource(R.drawable.bg_dot_warn);
        binding.tvRoomCode.setText("— — —");

        String oldRoom = activeRoomCode;
        activeRoomCode = null;
        if (oldRoom != null) {
            signalingManager.deleteRoomImmediately(oldRoom);
        }

        signalingManager.createHostRoom(
                authManager.getDisplayNameOrFallback(),
                new FirestoreSignalingManager.RoomCallback() {
                    @Override
                    public void onRoomReady(@NonNull String roomId) {
                        activeRoomCode = roomId;
                        binding.tvRoomCode.setText(RoomModels.formatRoomCode(roomId));
                        binding.tvHostStatus.setText(R.string.status_ready);
                        binding.tvHostStatus.setTextColor(
                                ContextCompat.getColor(MainActivity.this, R.color.ld_ready_green));
                        binding.dotHostReady.setBackgroundResource(R.drawable.bg_dot_ready);
                    }

                    @Override
                    public void onRoomUpdated(@NonNull RoomModels.RoomState state) {
                        if (RoomModels.STATUS_REQUESTED.equals(state.status)
                                && state.viewerUid != null) {
                            String reqKey = state.roomId + ":" + state.viewerUid;
                            if (!reqKey.equals(lastPromptedRequestKey)) {
                                lastPromptedRequestKey = reqKey;
                                showIncomingRequestSheet(state);
                            }
                        } else if (RoomModels.STATUS_DECLINED.equals(state.status)
                                || RoomModels.STATUS_CLOSED.equals(state.status)) {
                            dismissIncomingSheet();
                            refreshHostRoom();
                        }
                    }

                    @Override
                    public void onRemoteIceCandidate(@NonNull RoomModels.IceCandidateData candidate) {
                        // Handled inside ScreenCaptureService after approval
                    }

                    @Override
                    public void onRoomClosedOrExpired(@NonNull String reason) {
                        dismissIncomingSheet();
                        if (!SessionBus.getSnapshot().active) {
                            binding.tvHostStatus.setText(R.string.status_code_expired);
                            binding.tvHostStatus.setTextColor(
                                    ContextCompat.getColor(MainActivity.this, R.color.ld_warn_amber));
                            binding.dotHostReady.setBackgroundResource(R.drawable.bg_dot_warn);
                        }
                    }

                    @Override
                    public void onError(@NonNull String message) {
                        binding.tvHostStatus.setText(R.string.status_waiting);
                        Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                    }
                }
        );
    }

    /**
     * Screen 2: Mandatory host approval bottom sheet displaying verified Google caller identity
     * and explicit Allow Touch switch. Never auto-connects.
     */
    private void showIncomingRequestSheet(@NonNull RoomModels.RoomState state) {
        dismissIncomingSheet();
        BottomSheetDialog dialog = new BottomSheetDialog(this);
        BottomSheetIncomingRequestBinding sheetBinding =
                BottomSheetIncomingRequestBinding.inflate(getLayoutInflater());
        dialog.setContentView(sheetBinding.getRoot());
        dialog.setCancelable(false);

        String callerName = state.viewerName != null && !state.viewerName.isEmpty()
                ? state.viewerName : "Verified Caller";
        sheetBinding.tvCallerName.setText(callerName);
        sheetBinding.tvCallerInitial.setText(
                callerName.substring(0, 1).toUpperCase(Locale.ROOT));
        // Safer default: honor viewer request only if Accessibility service is ready
        boolean a11yReady = RemoteControlAccessibilityService.isServiceConnected();
        sheetBinding.switchAllowTouch.setChecked(state.viewerWantsTouch && a11yReady);

        sheetBinding.btnDeclineRequest.setOnClickListener(v -> {
            dialog.dismiss();
            signalingManager.respondToRequest(state.roomId, false, false, null);
            Toast.makeText(this, R.string.label_request_declined, Toast.LENGTH_SHORT).show();
            refreshHostRoom();
        });

        sheetBinding.btnAllowRequest.setOnClickListener(v -> {
            boolean allowTouch = sheetBinding.switchAllowTouch.isChecked();
            dialog.dismiss();
            approvedViewerUid = state.viewerUid;
            approvedAllowTouch = allowTouch;
            signalingManager.respondToRequest(state.roomId, true, allowTouch,
                    new FirestoreSignalingManager.ActionCallback() {
                        @Override
                        public void onSuccess() {
                            launchMediaProjectionPrompt();
                        }

                        @Override
                        public void onError(@NonNull String message) {
                            Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                            refreshHostRoom();
                        }
                    });
        });

        incomingSheet = dialog;
        dialog.show();
    }

    private void launchMediaProjectionPrompt() {
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            Toast.makeText(this, "Screen capture unavailable.", Toast.LENGTH_SHORT).show();
            return;
        }
        handingOffToService = true;
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent());
    }

    private void dismissIncomingSheet() {
        if (incomingSheet != null) {
            try {
                incomingSheet.dismiss();
            } catch (Exception ignored) {
            }
            incomingSheet = null;
        }
    }

    private void connectToRemotePhone() {
        String code = binding.etRemoteCode.getText() != null
                ? binding.etRemoteCode.getText().toString().trim() : "";
        if (!RoomModels.isValidRoomCode(code)) {
            binding.etRemoteCode.setError("6 digits");
            return;
        }
        if (code.equals(activeRoomCode)) {
            binding.etRemoteCode.setError("Other phone");
            return;
        }
        SessionBus.setPendingViewerSession(
                code, authManager.getDisplayNameOrFallback(), fullControlPreferred);
        Intent intent = new Intent(this, ViewerActivity.class);
        intent.putExtra(ViewerActivity.EXTRA_MIC_ENABLED, micEnabledPreferred);
        startActivity(intent);
    }

    private void copyRoomCode() {
        if (activeRoomCode == null) return;
        ClipboardManager cb = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cb != null) {
            cb.setPrimaryClip(ClipData.newPlainText("LinkDesk Code", activeRoomCode));
            Toast.makeText(this, R.string.label_code_copied, Toast.LENGTH_SHORT).show();
        }
    }

    private void shareRoomCode() {
        if (activeRoomCode == null) return;
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_TEXT,
                getString(R.string.label_share_code_body, RoomModels.formatRoomCode(activeRoomCode)));
        startActivity(Intent.createChooser(share, getString(R.string.label_share_code_chooser)));
    }

    private void openSetupSettings() {
        if (!RemoteControlAccessibilityService.isServiceConnected()) {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Intent overlayIntent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(overlayIntent);
            return;
        }
        Toast.makeText(this, R.string.label_a11y_ready, Toast.LENGTH_SHORT).show();
    }

    private void updateAccessibilityChip() {
        boolean ready = RemoteControlAccessibilityService.isServiceConnected();
        binding.chipA11yStatus.setText(ready ? R.string.label_a11y_ready : R.string.label_a11y_setup);
        binding.chipA11yStatus.setChipStrokeColorResource(
                ready ? R.color.ld_ready_green : R.color.ld_warn_amber);
    }

    private void renderToggleStates() {
        binding.btnToggleControlMode.setText(
                fullControlPreferred ? R.string.label_full_control : R.string.label_view_only);
        binding.btnToggleControlMode.setIconResource(
                fullControlPreferred ? R.drawable.ic_touch_active : R.drawable.ic_touch_paused);

        binding.btnToggleMicHome.setText(
                micEnabledPreferred ? R.string.label_mic_on : R.string.label_mic_off);
        binding.btnToggleMicHome.setIconResource(
                micEnabledPreferred ? R.drawable.ic_mic_on : R.drawable.ic_mic_off);
    }

    private void requestRuntimePermissionsIfNeeded() {
        List<String> needed = new ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            permissionsLauncher.launch(needed.toArray(new String[0]));
        }
    }

    @Override
    public void onSessionStateChanged(@NonNull SessionBus.Snapshot snapshot) {
        if (snapshot.active && snapshot.isHost) {
            binding.cardActiveHost.setVisibility(View.VISIBLE);
            binding.tvActiveSessionInfo.setText(
                    snapshot.rttMillis > 0 ? "Live • " + snapshot.rttMillis + " ms" : snapshot.statusLabel);
        } else {
            binding.cardActiveHost.setVisibility(View.GONE);
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
