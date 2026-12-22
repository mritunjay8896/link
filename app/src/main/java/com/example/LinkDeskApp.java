package com.example;

import android.app.Application;
import android.util.Log;

import com.google.firebase.FirebaseApp;
import com.google.firebase.appcheck.FirebaseAppCheck;
import com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory;
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory;

/**
 * Application entry point initializing Firebase and App Check.
 * Uses Play Integrity in release builds and Debug provider in debug builds.
 */
public class LinkDeskApp extends Application {
    private static final String TAG = "LinkDeskApp";

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            FirebaseApp.initializeApp(this);
            FirebaseAppCheck appCheck = FirebaseAppCheck.getInstance();
            if (BuildConfig.DEBUG) {
                appCheck.installAppCheckProviderFactory(
                        DebugAppCheckProviderFactory.getInstance()
                );
                Log.i(TAG, "Firebase App Check configured with Debug provider");
            } else {
                appCheck.installAppCheckProviderFactory(
                        PlayIntegrityAppCheckProviderFactory.getInstance()
                );
                Log.i(TAG, "Firebase App Check configured with Play Integrity provider");
            }
        } catch (Exception e) {
            Log.e(TAG, "Firebase initialization warning: " + e.getMessage(), e);
        }
    }
}
