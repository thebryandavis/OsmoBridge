package com.osmobridge.om8;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.MediaStore;

import java.util.List;

/**
 * Fallback camera controller using standard Android camera intents and facing extras.
 * Works even when Accessibility Services are disabled or blocked by a work profile.
 */
public final class IntentCameraController {
    private static final String EXTRA_CAMERA_FACING = "android.intent.extras.CAMERA_FACING";
    private static final String EXTRA_LENS_FACING_FRONT = "android.intent.extras.LENS_FACING_FRONT";
    private static final String EXTRA_USE_FRONT_CAMERA = "android.intent.extra.USE_FRONT_CAMERA";
    private static final String EXTRA_ASSISTANT_FRONT_CAMERA = "com.google.assistant.extra.USE_FRONT_CAMERA";

    private static volatile boolean frontCamera = false;
    private static volatile boolean videoMode = false;
    private static volatile String cachedCameraPkg = null;

    private IntentCameraController() {
    }

    public static synchronized String getNativeCameraPackage(Context context) {
        if (cachedCameraPkg != null) {
            return cachedCameraPkg;
        }
        PackageManager pm = context.getPackageManager();
        String selfPkg = context.getPackageName();

        Intent probe = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        ResolveInfo best = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
        if (best != null && best.activityInfo != null) {
            String pkg = best.activityInfo.packageName;
            if (!selfPkg.equals(pkg) && !"android".equals(pkg)) {
                cachedCameraPkg = pkg;
                return pkg;
            }
        }

        List<ResolveInfo> candidates = pm.queryIntentActivities(probe, 0);
        String fallbackPkg = null;
        for (ResolveInfo ri : candidates) {
            if (ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName;
            if (selfPkg.equals(pkg)) {
                continue;
            }
            ApplicationInfo ai = ri.activityInfo.applicationInfo;
            boolean isSystem = ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            if (isSystem) {
                cachedCameraPkg = pkg;
                return pkg;
            }
            if (fallbackPkg == null) {
                fallbackPkg = pkg;
            }
        }

        cachedCameraPkg = fallbackPkg;
        return fallbackPkg;
    }

    public static void setVideoMode(boolean video) {
        videoMode = video;
    }

    public static boolean isVideoMode() {
        return videoMode;
    }

    public static boolean isFrontCamera() {
        return frontCamera;
    }

    public static void launchCamera(Context context) {
        startCameraIntent(context, videoMode, frontCamera, false);
    }

    public static void flipCamera(Context context) {
        frontCamera = !frontCamera;
        OsmoBridgeState.get().log("Intent flip -> " + (frontCamera ? "FRONT" : "REAR"));
        startCameraIntent(context, videoMode, frontCamera, true);
    }

    public static void togglePhotoVideo(Context context) {
        videoMode = !videoMode;
        OsmoBridgeState.get().log("Intent mode -> " + (videoMode ? "VIDEO" : "PHOTO"));
        startCameraIntent(context, videoMode, frontCamera, true);
    }

    private static void startCameraIntent(Context context, boolean video, boolean front, boolean includeFacingExtras) {
        String action = video
                ? MediaStore.INTENT_ACTION_VIDEO_CAMERA
                : MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA;
        Intent intent = new Intent(action);
        String pkg = getNativeCameraPackage(context);
        if (pkg != null && !pkg.isEmpty()) {
            intent.setPackage(pkg);
        }
        if (includeFacingExtras) {
            int facing = front ? 1 : 0;
            intent.putExtra(EXTRA_CAMERA_FACING, facing);
            intent.putExtra(EXTRA_LENS_FACING_FRONT, facing);
            intent.putExtra(EXTRA_USE_FRONT_CAMERA, front);
            intent.putExtra(EXTRA_ASSISTANT_FRONT_CAMERA, front);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            // Retry without explicit package restriction
            intent.setPackage(null);
            try {
                context.startActivity(intent);
            } catch (Exception ex) {
                OsmoBridgeState.get().log("ERR launching camera: " + ex.getMessage());
            }
        } catch (Exception e) {
            OsmoBridgeState.get().log("ERR launching camera: " + e.getMessage());
        }
    }
}
