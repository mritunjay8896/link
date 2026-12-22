package com.example;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;

import androidx.test.core.app.ApplicationProvider;

import com.example.core.SessionBus;
import com.example.service.RemoteControlAccessibilityService;
import com.example.service.ScreenCaptureService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Scenario 5: SessionBus, Kill Switch, Manifest/FGS/Play-Policy & Config Security Audit.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {36})
public class LinkDeskManifestAuditTest {

    @Test
    public void sessionBusAndKillSwitchWorkSynchronously() {
        SessionBus.setPendingViewerSession("654321", "Audit User", true);
        assertEquals("654321", SessionBus.getPendingViewerRoomCode());
        assertTrue(SessionBus.isPendingViewerWantsTouch());
        SessionBus.clearPendingViewerSession();
        assertNull(SessionBus.getPendingViewerRoomCode());
        assertFalse(SessionBus.isPendingViewerWantsTouch());

        SessionBus.update(new SessionBus.Snapshot(true, true, true, true, 38, "38 ms"));
        assertTrue(SessionBus.getSnapshot().active);
        assertEquals(38, SessionBus.getSnapshot().rttMillis);

        RemoteControlAccessibilityService.setControlAllowed(true);
        assertTrue(RemoteControlAccessibilityService.isControlAllowed());
        RemoteControlAccessibilityService.haltImmediately();
        assertFalse(RemoteControlAccessibilityService.isControlAllowed());
    }

    @Test
    public void manifestAndConfigMeetAndroid14AndPlayPolicyRules() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        String appName = context.getString(R.string.app_name);
        assertTrue("App name must be <= 30 chars", appName.length() <= 30);

        String dbId = context.getString(R.string.firestore_database_id);
        assertFalse("Database ID must not be blank", dbId.trim().isEmpty());
        assertNotEquals("Database ID must never be (default)", "(default)", dbId);

        PackageManager pm = context.getPackageManager();
        ServiceInfo fgs = pm.getServiceInfo(
                new ComponentName(context, ScreenCaptureService.class), 0);
        assertFalse("ScreenCaptureService must not be exported", fgs.exported);
        assertTrue("Must declare mediaProjection FGS type",
                (fgs.getForegroundServiceType() & ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) != 0);

        ServiceInfo a11y = pm.getServiceInfo(
                new ComponentName(context, RemoteControlAccessibilityService.class), 0);
        assertFalse("AccessibilityService must not be exported", a11y.exported);
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", a11y.permission);

        // Ensure no prohibited broad storage permissions are declared
        PackageInfo pkg = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_PERMISSIONS);
        assertNotNull(pkg.requestedPermissions);
        List<String> perms = Arrays.asList(pkg.requestedPermissions);
        assertFalse(perms.contains("android.permission.READ_EXTERNAL_STORAGE"));
        assertFalse(perms.contains("android.permission.WRITE_EXTERNAL_STORAGE"));
        assertFalse(perms.contains("android.permission.READ_MEDIA_IMAGES"));
        assertFalse(perms.contains("android.permission.READ_MEDIA_VIDEO"));
        assertTrue(perms.contains("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"));
        assertTrue(perms.contains("android.permission.RECORD_AUDIO"));
    }
}
