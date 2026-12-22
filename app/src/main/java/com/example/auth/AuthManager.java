package com.example.auth;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.Credential;
import androidx.credentials.CredentialManager;
import androidx.credentials.CredentialManagerCallback;
import androidx.credentials.CustomCredential;
import androidx.credentials.GetCredentialRequest;
import androidx.credentials.GetCredentialResponse;
import androidx.credentials.exceptions.ClearCredentialException;
import androidx.credentials.exceptions.GetCredentialCancellationException;
import androidx.credentials.exceptions.GetCredentialException;

import com.example.R;
import com.google.android.libraries.identity.googleid.GetGoogleIdOption;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential;
import com.google.firebase.auth.AuthCredential;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.GoogleAuthProvider;

/**
 * Pure Java Google Sign-In handler using Jetpack Credential Manager.
 * Exclusively uses GetSignInWithGoogleOption for interactive sign-in and
 * GetGoogleIdOption (in a separate request) for silent startup sign-in.
 */
public final class AuthManager {

    private static final String TAG = "Auth";
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final FirebaseAuth firebaseAuth = FirebaseAuth.getInstance();
    private final CredentialManager credentialManager;

    public interface AuthCallback {
        void onSuccess(@NonNull FirebaseUser user);
        void onCancelled();
        void onError(@NonNull String message);
    }

    public AuthManager(@NonNull Context context) {
        this.credentialManager = CredentialManager.create(context.getApplicationContext());
    }

    @Nullable
    public FirebaseUser getCurrentUser() {
        return firebaseAuth.getCurrentUser();
    }

    @NonNull
    public String getDisplayNameOrFallback() {
        FirebaseUser user = firebaseAuth.getCurrentUser();
        if (user == null) {
            return "Android Device";
        }
        String name = user.getDisplayName();
        if (name != null && !name.trim().isEmpty()) {
            return trimMax(name.trim(), 80);
        }
        String email = user.getEmail();
        if (email != null && !email.trim().isEmpty()) {
            int at = email.indexOf('@');
            String local = at > 0 ? email.substring(0, at) : email;
            return trimMax(local, 80);
        }
        return "Verified User";
    }

    /**
     * Silent auto sign-in using a single GetGoogleIdOption per request.
     */
    public void attemptAutoSignIn(@NonNull Context context, @NonNull AuthCallback callback) {
        FirebaseUser existing = firebaseAuth.getCurrentUser();
        if (existing != null) {
            callback.onSuccess(existing);
            return;
        }
        Activity activity = findActivity(context);
        if (activity == null) {
            callback.onCancelled();
            return;
        }
        String clientId = readWebClientId(context);
        if (clientId == null) {
            callback.onCancelled();
            return;
        }

        GetGoogleIdOption option = new GetGoogleIdOption.Builder()
                .setFilterByAuthorizedAccounts(true)
                .setServerClientId(clientId)
                .setAutoSelectEnabled(true)
                .build();

        GetCredentialRequest request = new GetCredentialRequest.Builder()
                .addCredentialOption(option)
                .build();

        credentialManager.getCredentialAsync(
                activity,
                request,
                new CancellationSignal(),
                ContextCompat.getMainExecutor(activity),
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    @Override
                    public void onResult(@NonNull GetCredentialResponse response) {
                        handleCredentialResponse(response.getCredential(), callback);
                    }

                    @Override
                    public void onError(@NonNull GetCredentialException e) {
                        callback.onCancelled();
                    }
                }
        );
    }

    /**
     * Interactive Google Sign-In using a single GetSignInWithGoogleOption per request.
     */
    public void signInWithGoogle(@NonNull Context context, @NonNull AuthCallback callback) {
        Activity activity = findActivity(context);
        if (activity == null) {
            callback.onError("Unable to launch Google Sign-In without an Activity context.");
            return;
        }
        String clientId = readWebClientId(context);
        if (clientId == null) {
            callback.onError("Google Sign-In configuration missing: default_web_client_id not found.");
            return;
        }

        GetSignInWithGoogleOption signInOption =
                new GetSignInWithGoogleOption.Builder(clientId).build();

        GetCredentialRequest request = new GetCredentialRequest.Builder()
                .addCredentialOption(signInOption)
                .build();

        credentialManager.getCredentialAsync(
                activity,
                request,
                new CancellationSignal(),
                ContextCompat.getMainExecutor(activity),
                new CredentialManagerCallback<GetCredentialResponse, GetCredentialException>() {
                    @Override
                    public void onResult(@NonNull GetCredentialResponse response) {
                        handleCredentialResponse(response.getCredential(), callback);
                    }

                    @Override
                    public void onError(@NonNull GetCredentialException e) {
                        if (e instanceof GetCredentialCancellationException) {
                            Log.w(TAG, "Google Sign-In flow cancelled or dismissed: " + e.getMessage(), e);
                            mainHandler.post(callback::onCancelled);
                        } else {
                            Log.e(TAG, "Google Sign-In failed", e);
                            String msg = e.getLocalizedMessage();
                            mainHandler.post(() -> callback.onError(msg != null ? msg : "Sign-in failed"));
                        }
                    }
                }
        );
    }

    public void signOut(@NonNull Context context, @Nullable Runnable onComplete) {
        credentialManager.clearCredentialStateAsync(
                new ClearCredentialStateRequest(),
                new CancellationSignal(),
                ContextCompat.getMainExecutor(context.getApplicationContext()),
                new CredentialManagerCallback<Void, ClearCredentialException>() {
                    @Override
                    public void onResult(Void unused) {
                        firebaseAuth.signOut();
                        if (onComplete != null) {
                            mainHandler.post(onComplete);
                        }
                    }

                    @Override
                    public void onError(@NonNull ClearCredentialException e) {
                        Log.w(TAG, "Failed to clear credential state: " + e.getMessage());
                        firebaseAuth.signOut();
                        if (onComplete != null) {
                            mainHandler.post(onComplete);
                        }
                    }
                }
        );
    }

    private void handleCredentialResponse(@NonNull Credential credential, @NonNull AuthCallback callback) {
        if (credential instanceof CustomCredential
                && GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL.equals(credential.getType())) {
            try {
                GoogleIdTokenCredential tokenCred =
                        GoogleIdTokenCredential.createFrom(credential.getData());
                AuthCredential firebaseCred =
                        GoogleAuthProvider.getCredential(tokenCred.getIdToken(), null);
                firebaseAuth.signInWithCredential(firebaseCred)
                        .addOnSuccessListener(result -> {
                            FirebaseUser user = result.getUser();
                            if (user != null) {
                                mainHandler.post(() -> callback.onSuccess(user));
                            } else {
                                mainHandler.post(() -> callback.onError("No user returned by Firebase Auth."));
                            }
                        })
                        .addOnFailureListener(err -> {
                            Log.e(TAG, "Firebase credential exchange failed", err);
                            String msg = err.getLocalizedMessage();
                            mainHandler.post(() -> callback.onError(msg != null ? msg : "Authentication failed."));
                        });
            } catch (Exception e) {
                Log.e(TAG, "Invalid Google ID token credential", e);
                mainHandler.post(() -> callback.onError("Invalid Google credential."));
            }
        } else {
            mainHandler.post(() -> callback.onError("Unexpected credential type."));
        }
    }

    @Nullable
    private String readWebClientId(@NonNull Context context) {
        try {
            String value = context.getString(R.string.default_web_client_id);
            return (value != null && !value.trim().isEmpty()) ? value.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    @Nullable
    public static Activity findActivity(@Nullable Context context) {
        Context current = context;
        while (current != null) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            if (current instanceof ContextWrapper) {
                Context base = ((ContextWrapper) current).getBaseContext();
                if (base == current) {
                    return null;
                }
                current = base;
            } else {
                return null;
            }
        }
        return null;
    }

    @NonNull
    private static String trimMax(@NonNull String input, int maxLen) {
        return input.length() <= maxLen ? input : input.substring(0, maxLen);
    }
}
