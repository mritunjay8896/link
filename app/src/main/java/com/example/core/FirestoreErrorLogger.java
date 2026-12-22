package com.example.core;

import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.auth.UserInfo;
import com.google.firebase.firestore.FirebaseFirestoreException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Structured JSON logger for all Firestore errors.
 */
public final class FirestoreErrorLogger {

    private static final String TAG = "FirestoreError";

    public enum OperationType {
        CREATE("create"),
        UPDATE("update"),
        DELETE("delete"),
        LIST("list"),
        GET("get"),
        WRITE("write");

        public final String value;

        OperationType(String value) {
            this.value = value;
        }
    }

    private FirestoreErrorLogger() {
    }

    @NonNull
    public static String handleFirestoreError(
            @NonNull Throwable exception,
            @NonNull OperationType operationType,
            @Nullable String path
    ) {
        Throwable rootError = findRootFirestoreError(exception);
        JSONObject errorJson = new JSONObject();
        try {
            FirebaseUser currentUser = FirebaseAuth.getInstance().getCurrentUser();
            JSONArray providerArray = new JSONArray();
            if (currentUser != null) {
                for (UserInfo info : currentUser.getProviderData()) {
                    JSONObject p = new JSONObject();
                    p.put("providerId", info.getProviderId());
                    p.put("email", info.getEmail());
                    providerArray.put(p);
                }
            }
            JSONObject authInfo = new JSONObject();
            authInfo.put("userId", currentUser != null ? currentUser.getUid() : JSONObject.NULL);
            authInfo.put("email", currentUser != null ? currentUser.getEmail() : JSONObject.NULL);
            authInfo.put("emailVerified", currentUser != null ? currentUser.isEmailVerified() : JSONObject.NULL);
            authInfo.put("tenantId", currentUser != null ? currentUser.getTenantId() : JSONObject.NULL);
            authInfo.put("providerInfo", providerArray);

            String message = rootError.getMessage();
            errorJson.put("error", message != null ? message : rootError.toString());
            errorJson.put("operationType", operationType.value);
            errorJson.put("path", path != null ? path : JSONObject.NULL);
            errorJson.put("authInfo", authInfo);
        } catch (JSONException e) {
            Log.e(TAG, "Failed to serialize Firestore error JSON", e);
        }

        String json = errorJson.toString();
        Log.e(TAG, "Firestore Error: " + json);
        return json;
    }

    @NonNull
    private static Throwable findRootFirestoreError(@NonNull Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof FirebaseFirestoreException) {
                return current;
            }
            current = current.getCause();
        }
        return throwable;
    }
}
