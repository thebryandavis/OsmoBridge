package com.osmobridge.om8;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/**
 * Intercepts unmapped Osmo Mobile 8 BLE HID scanCodes (241, 380) + ZOOM_IN/OUT
 * and receives DUML button actions from OsmoBleService, driving the native camera UI.
 */
public final class OsmoAccessibilityService extends AccessibilityService {
    private static final int SCAN_SWITCH_1X = 241; // KEY_VIDEO_NEXT
    private static final int SCAN_SWITCH_3X = 380; // KEY_VCR2

    private static final String PIXEL_SHUTTER_ID = "ComposeShutter";
    private static final String PIXEL_SWITCH_CAM_ID = "com.google.android.GoogleCamera:id/camera_switch_button";
    private static final String PIXEL_PHOTO_SUPERMODE_ID = "camera_supermode";
    private static final String PIXEL_VIDEO_SUPERMODE_ID = "video_supermode";
    private static final String PIXEL_VIEWFINDER_ID = "com.google.android.GoogleCamera:id/viewfinder_frame";
    private static final String PIXEL_ZOOM_ROW_ID = "zoom_toggle_row";
    private static final String PIXEL_ZOOM_SLIDER_AREA_ID = "com.google.android.GoogleCamera:id/zoom_slider_area";

    private static final String[] SHUTTER_IDS = {
            "shutter_button", "btn_shutter", "capture_button", "record_button",
            "camera_shutter", "main_shutter_button", "still_shutter", "video_shutter"
    };
    private static final String[] SHUTTER_DESCS = {
            "take photo", "take picture", "capture", "shutter",
            "start video", "stop video",
            "start recording", "stop recording", "record video", "take video"
    };

    private static final String[] SWITCH_CAM_IDS = {
            "camera_switch_button", "switch_camera", "toggle_camera",
            "front_back_switcher", "btn_switch_camera", "camera_toggle_button",
            "facing_toggle", "switch_btn"
    };
    private static final String[] SWITCH_CAM_DESCS = {
            "switch to front", "switch to back", "switch to rear",
            "switch camera", "flip camera", "change camera",
            "front camera", "rear camera", "back camera"
    };

    private static final String[] VIDEO_MODE_IDS = {
            "mode_video", "video_mode", "tab_video"
    };
    private static final String[] PHOTO_MODE_IDS = {
            "mode_photo", "photo_mode", "mode_camera", "tab_photo", "tab_camera"
    };

    private static final long ZOOM_IDLE_RELEASE_MS = 400L;
    private static final long ZOOM_MAX_HOLD_MS = 4000L;
    private static final long ZOOM_REVERSE_BOUNCE_MS = 90L;

    // Pixel Camera zoom ruler glide calibration (swipe LEFT = zoom IN, swipe RIGHT = zoom OUT)
    // Smooth 90ms segments with zero per-step IPC + progressive speed curve
    private static final float SLIDER_PRIME_PX = 30f;
    private static final long SLIDER_PRIME_MS = 90L;
    private static final long SLIDER_STEP_MS = 90L;
    private static final float SLIDER_EDGE_MARGIN_PX = 60f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile String currentPkg = "";
    private volatile String cachedCamPkg = "";
    private boolean swallowNextVolumeUpKeyUp = false;

    // Continuous DOWN-to-UP zoom session state (main thread only)
    private boolean zoomSessionActive = false;
    private boolean zoomStrokeInFlight = false;
    private boolean zoomSliderMode = false;
    private int activeZoomHoldDir = 0; // +1 ZOOM_IN, -1 ZOOM_OUT, 0 stopped
    private long zoomHoldStartMs = 0L;
    private int zoomHoldSteps = 0;
    private long lastZoomStopMs = 0L;
    private int lastZoomStopDir = 0;
    private int suppressedBounceDir = 0;
    private GestureDescription.StrokeDescription leftStroke;
    private GestureDescription.StrokeDescription rightStroke;
    private float zoomCx;
    private float zoomCy;
    private float zoomSpanBase;
    private float zoomHalfSpan;
    private float zoomMinHalfSpan;
    private float zoomMaxHalfSpan;
    private float sliderX;
    private float sliderY;
    private float sliderMinX;
    private float sliderMaxX;
    private float cachedSliderX = -1f;
    private float cachedSliderY = -1f;

    private final Runnable zoomReleaseRunnable = this::releaseZoomSession;
    private final Runnable zoomWatchdogRunnable = () -> {
        if (activeZoomHoldDir != 0) {
            OsmoBridgeState.get().log("WARN zoom hold watchdog stop");
            stopZoomHold(activeZoomHoldDir);
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        String camPkg = IntentCameraController.getNativeCameraPackage(this);
        cachedCamPkg = camPkg != null ? camPkg : "";
        OsmoBridgeState.get().setNativeCameraPkg(camPkg);
        OsmoBridgeState.get().setAccessibilityService(this);
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        mainHandler.post(this::resetZoomSession);
        OsmoBridgeState.get().setAccessibilityService(null);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(zoomReleaseRunnable);
        resetZoomSession();
        OsmoBridgeState.get().setAccessibilityService(null);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && event.getPackageName() != null) {
            String newPkg = event.getPackageName().toString();
            currentPkg = newPkg;
            String camPkg = IntentCameraController.getNativeCameraPackage(this);
            if ((activeZoomHoldDir != 0 || zoomSessionActive)
                    && (camPkg == null || !camPkg.equals(newPkg))) {
                mainHandler.post(this::resetZoomSession);
            }
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) {
            return false;
        }
        int action = event.getAction();
        int scanCode = event.getScanCode();
        int keyCode = event.getKeyCode();

        // Switch 1x: unmapped KEY_VIDEO_NEXT (scanCode 241)
        if (scanCode == SCAN_SWITCH_1X) {
            if (action == KeyEvent.ACTION_DOWN) {
                OsmoBridgeState.get().dispatchFromHid(this, OsmoEvent.SWITCH_1X, "HID:sc241");
            }
            return true;
        }

        // Switch 3x: commented out KEY_VCR2 (scanCode 380)
        if (scanCode == SCAN_SWITCH_3X) {
            if (action == KeyEvent.ACTION_DOWN) {
                OsmoBridgeState.get().dispatchFromHid(this, OsmoEvent.SWITCH_3X, "HID:sc380");
            }
            return true;
        }

        // Side Wheel Zoom: OM8 holds ACTION_DOWN for the entire turn and sends ACTION_UP when stopped.
        // Android Accessibility delivers rep=0 only, so we drive a continuous ruler glide from DOWN to UP.
        if (keyCode == KeyEvent.KEYCODE_ZOOM_IN || keyCode == KeyEvent.KEYCODE_ZOOM_OUT) {
            int dir = (keyCode == KeyEvent.KEYCODE_ZOOM_IN) ? 1 : -1;
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0 || activeZoomHoldDir != dir) {
                    mainHandler.post(() -> startZoomHold(dir));
                }
            } else if (action == KeyEvent.ACTION_UP) {
                mainHandler.post(() -> stopZoomHold(dir));
            }
            return true;
        }

        // Shutter 1x / Hold arrives as VOLUME_UP ONLY from the OM8 HID device.
        // Never hijack the phone's physical volume buttons!
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP && isGimbalInputDevice(event.getDevice())) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() > 0) {
                    return swallowNextVolumeUpKeyUp;
                }
                if (!isNativeCameraForeground()) {
                    swallowNextVolumeUpKeyUp = true;
                    OsmoBridgeState.get().dispatchFromHid(this, OsmoEvent.SHUTTER_1X, "HID:VOL_UP(launch)");
                    return true;
                }
                // Camera is open: try clicking shutter via Accessibility; if not found, let camera handle Volume Up
                if (OsmoBridgeState.get().shouldDispatch(OsmoEvent.SHUTTER_1X, "HID:VOL_UP")) {
                    boolean clicked = clickShutterInActiveWindow();
                    if (clicked) {
                        swallowNextVolumeUpKeyUp = true;
                        return true;
                    }
                    swallowNextVolumeUpKeyUp = false;
                    OsmoBridgeState.get().markHandledExternally(OsmoEvent.SHUTTER_1X, "HID:VOL_UP");
                    return false;
                } else {
                    // Already fired via DUML within dedup window — swallow duplicate Volume Up
                    swallowNextVolumeUpKeyUp = true;
                    return true;
                }
            } else if (action == KeyEvent.ACTION_UP) {
                boolean swallow = swallowNextVolumeUpKeyUp;
                swallowNextVolumeUpKeyUp = false;
                return swallow;
            }
        }

        return false;
    }

    public void handleAction(OsmoEvent event) {
        mainHandler.post(() -> performActionOnMain(event));
    }

    private void performActionOnMain(OsmoEvent event) {
        switch (event) {
            case SHUTTER_1X:
                if (!isNativeCameraForeground()) {
                    OsmoBridgeState.get().log("ACTION launch native camera");
                    IntentCameraController.launchCamera(this);
                } else if (!clickShutterInActiveWindow()) {
                    OsmoBridgeState.get().log("WARN shutter node not found or tap failed");
                }
                break;

            case SWITCH_1X:
                if (isNativeCameraForeground() && clickSwitchCameraInActiveWindow()) {
                    OsmoBridgeState.get().log("ACTION flipped front/back camera (UI)");
                } else {
                    OsmoBridgeState.get().log("ACTION flip camera fallback (Intent)");
                    IntentCameraController.flipCamera(this);
                }
                break;

            case SWITCH_3X:
                if (isNativeCameraForeground() && togglePhotoVideoInActiveWindow()) {
                    OsmoBridgeState.get().log("ACTION toggled Photo/Video (UI)");
                } else {
                    OsmoBridgeState.get().log("ACTION Photo/Video fallback (Intent)");
                    IntentCameraController.togglePhotoVideo(this);
                }
                break;

            case ZOOM_IN:
                if (isNativeCameraForeground()) {
                    startZoomHold(1);
                } else {
                    resetZoomSession();
                }
                break;

            case ZOOM_OUT:
                if (isNativeCameraForeground()) {
                    startZoomHold(-1);
                } else {
                    resetZoomSession();
                }
                break;

            default:
                break;
        }
    }

    private boolean isGimbalInputDevice(InputDevice device) {
        if (device == null || device.getName() == null) {
            return false;
        }
        String upper = device.getName().toUpperCase(Locale.US);
        return upper.contains("OM8") || upper.contains("OSMO");
    }

    private boolean isCameraPackageCached() {
        return !cachedCamPkg.isEmpty() && cachedCamPkg.equals(currentPkg);
    }

    private boolean isNativeCameraForeground() {
        String camPkg = IntentCameraController.getNativeCameraPackage(this);
        if (camPkg == null || camPkg.isEmpty()) {
            return false;
        }
        cachedCamPkg = camPkg;
        String activePkg = currentPkg;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            try {
                if (root.getPackageName() != null) {
                    activePkg = root.getPackageName().toString();
                    currentPkg = activePkg;
                }
            } finally {
                recycleQuietly(root);
            }
        }
        return camPkg.equals(activePkg);
    }

    private boolean clickShutterInActiveWindow() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        try {
            AccessibilityNodeInfo node = findNodeByExactId(root, PIXEL_SHUTTER_ID);
            if (node == null) {
                node = findClickableMatch(root, SHUTTER_IDS, SHUTTER_DESCS);
            }
            if (node != null) {
                try {
                    CharSequence resIdCs = node.getViewIdResourceName();
                    CharSequence descCs = node.getContentDescription();
                    String resId = resIdCs != null ? resIdCs.toString() : "";
                    String desc = descCs != null ? descCs.toString() : "";
                    boolean isPixelComposeShutter = PIXEL_SHUTTER_ID.equals(resId)
                            || resId.endsWith(":id/" + PIXEL_SHUTTER_ID)
                            || (node.getPackageName() != null
                                && "com.google.android.GoogleCamera".equals(node.getPackageName().toString()));
                    if (isPixelComposeShutter) {
                        boolean tapped = tapNodeCenter(node);
                        if (tapped) {
                            OsmoBridgeState.get().log("ACTION shutter tap (" + resId + " / '" + desc + "')");
                            return true;
                        }
                        boolean clicked = clickNodeOrParent(node);
                        if (clicked) {
                            OsmoBridgeState.get().log("ACTION shutter click fallback (" + resId + " / '" + desc + "')");
                        }
                        return clicked;
                    } else {
                        boolean clicked = clickNodeOrParent(node);
                        if (clicked) {
                            OsmoBridgeState.get().log("ACTION shutter click (" + resId + " / '" + desc + "')");
                            return true;
                        }
                        boolean tapped = tapNodeCenter(node);
                        if (tapped) {
                            OsmoBridgeState.get().log("ACTION shutter tap fallback (" + resId + " / '" + desc + "')");
                        }
                        return tapped;
                    }
                } finally {
                    recycleQuietly(node);
                }
            }
            return false;
        } finally {
            recycleQuietly(root);
        }
    }

    private boolean tapNodeCenter(AccessibilityNodeInfo node) {
        if (node == null) {
            return false;
        }
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (bounds.isEmpty()) {
            return false;
        }
        if (activeZoomHoldDir != 0 || zoomSessionActive || zoomStrokeInFlight) {
            resetZoomSession();
        }
        Path tap = new Path();
        tap.moveTo(bounds.exactCenterX(), bounds.exactCenterY());
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(tap, 0, 55))
                .build();
        return dispatchGesture(gd, null, mainHandler);
    }

    private boolean clickSwitchCameraInActiveWindow() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        try {
            AccessibilityNodeInfo node = findNodeByExactId(root, PIXEL_SWITCH_CAM_ID);
            if (node == null) {
                node = findClickableMatch(root, SWITCH_CAM_IDS, SWITCH_CAM_DESCS);
            }
            if (node != null) {
                try {
                    return clickNodeOrParent(node);
                } finally {
                    recycleQuietly(node);
                }
            }
            return false;
        } finally {
            recycleQuietly(root);
        }
    }

    private boolean togglePhotoVideoInActiveWindow() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        try {
            // Pixel Camera uses checkable supermode toggles (camera_supermode / video_supermode)
            AccessibilityNodeInfo photoSuper = findNodeByExactId(root, PIXEL_PHOTO_SUPERMODE_ID);
            AccessibilityNodeInfo videoSuper = findNodeByExactId(root, PIXEL_VIDEO_SUPERMODE_ID);
            if (photoSuper != null || videoSuper != null) {
                try {
                    boolean currentlyVideo = (videoSuper != null && (videoSuper.isChecked() || videoSuper.isSelected()))
                            || (photoSuper != null && !(photoSuper.isChecked() || photoSuper.isSelected()));
                    AccessibilityNodeInfo target = currentlyVideo ? photoSuper : videoSuper;
                    if (target != null) {
                        boolean ok = clickNodeOrParent(target);
                        if (ok) {
                            IntentCameraController.setVideoMode(!currentlyVideo);
                        }
                        return ok;
                    }
                } finally {
                    recycleQuietly(photoSuper);
                    recycleQuietly(videoSuper);
                }
            }

            boolean currentlyVideo = detectVideoMode(root);
            String[] targetIds = currentlyVideo ? PHOTO_MODE_IDS : VIDEO_MODE_IDS;
            String[] targetLabels = currentlyVideo
                    ? new String[] { "photo", "camera" }
                    : new String[] { "video" };

            AccessibilityNodeInfo target = findModeTab(root, targetIds, targetLabels);
            if (target != null) {
                try {
                    boolean ok = clickNodeOrParent(target);
                    if (ok) {
                        IntentCameraController.setVideoMode(!currentlyVideo);
                    }
                    return ok;
                } finally {
                    recycleQuietly(target);
                }
            }
            return false;
        } finally {
            recycleQuietly(root);
        }
    }

    private boolean detectVideoMode(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo videoTab = findModeTab(root, VIDEO_MODE_IDS, new String[] { "video" });
        if (videoTab != null) {
            try {
                if (videoTab.isChecked() || videoTab.isSelected()) {
                    return true;
                }
            } finally {
                recycleQuietly(videoTab);
            }
        }
        AccessibilityNodeInfo photoTab = findModeTab(root, PHOTO_MODE_IDS, new String[] { "photo", "camera" });
        if (photoTab != null) {
            try {
                if (photoTab.isChecked() || photoTab.isSelected()) {
                    return false;
                }
            } finally {
                recycleQuietly(photoTab);
            }
        }
        // Fallback heuristic: inspect shutter content-description
        AccessibilityNodeInfo shutter = findClickableMatch(root, SHUTTER_IDS, SHUTTER_DESCS);
        if (shutter != null) {
            try {
                CharSequence desc = shutter.getContentDescription();
                if (desc != null) {
                    String lower = desc.toString().toLowerCase(Locale.US);
                    if (lower.contains("video") || lower.contains("record")) {
                        return true;
                    }
                    if (lower.contains("photo") || lower.contains("picture")) {
                        return false;
                    }
                }
            } finally {
                recycleQuietly(shutter);
            }
        }
        return IntentCameraController.isVideoMode();
    }

    private AccessibilityNodeInfo findModeTab(AccessibilityNodeInfo node, String[] ids, String[] exactLabels) {
        if (node == null) {
            return null;
        }
        String resId = lowerOrEmpty(node.getViewIdResourceName());
        if (containsAny(resId, ids)) {
            return AccessibilityNodeInfo.obtain(node);
        }
        String desc = lowerOrEmpty(node.getContentDescription());
        String text = lowerOrEmpty(node.getText());
        for (String label : exactLabels) {
            if (text.equals(label) || desc.equals(label) || desc.equals(label + " mode")
                    || desc.equals("switch to " + label) || desc.equals("switch to " + label + " mode")) {
                return AccessibilityNodeInfo.obtain(node);
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            try {
                AccessibilityNodeInfo match = findModeTab(child, ids, exactLabels);
                if (match != null) {
                    return match;
                }
            } finally {
                recycleQuietly(child);
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findNodeByExactId(AccessibilityNodeInfo node, String exactId) {
        if (node == null || exactId == null || exactId.isEmpty()) {
            return null;
        }
        String resId = node.getViewIdResourceName();
        if (resId != null && (resId.equals(exactId) || resId.endsWith(":id/" + exactId))) {
            if (node.isVisibleToUser()) {
                return AccessibilityNodeInfo.obtain(node);
            }
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            try {
                AccessibilityNodeInfo match = findNodeByExactId(child, exactId);
                if (match != null) {
                    return match;
                }
            } finally {
                recycleQuietly(child);
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findClickableMatch(AccessibilityNodeInfo node, String[] idHints, String[] descHints) {
        if (node == null) {
            return null;
        }
        String resId = lowerOrEmpty(node.getViewIdResourceName());
        String desc = lowerOrEmpty(node.getContentDescription());
        boolean selfMatches = (containsAny(resId, idHints) || containsAny(desc, descHints))
                && node.isVisibleToUser();
        if (selfMatches && node.isClickable()) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            try {
                AccessibilityNodeInfo match = findClickableMatch(child, idHints, descHints);
                if (match != null) {
                    return match;
                }
            } finally {
                recycleQuietly(child);
            }
        }
        if (selfMatches) {
            return AccessibilityNodeInfo.obtain(node);
        }
        return null;
    }

    private boolean clickNodeOrParent(AccessibilityNodeInfo node) {
        if (node.isClickable()) {
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        AccessibilityNodeInfo parent = node.getParent();
        int depth = 0;
        while (parent != null && depth < 3) {
            try {
                if (parent.isClickable()) {
                    return parent.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }
                AccessibilityNodeInfo next = parent.getParent();
                recycleQuietly(parent);
                parent = next;
                depth++;
            } catch (Exception e) {
                recycleQuietly(parent);
                return false;
            }
        }
        if (parent != null) {
            recycleQuietly(parent);
        }
        // Last resort: tap center of node bounds
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!bounds.isEmpty()) {
            Path tap = new Path();
            tap.moveTo(bounds.exactCenterX(), bounds.exactCenterY());
            GestureDescription gd = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(tap, 0, 50))
                    .build();
            return dispatchGesture(gd, null, null);
        }
        return false;
    }

    private void startZoomHold(int dir) {
        long now = SystemClock.uptimeMillis();
        // Suppress OM8's mechanical reverse-bounce snapback (1-13ms after wheel stop)
        if (activeZoomHoldDir == 0 && lastZoomStopDir != 0 && dir == -lastZoomStopDir) {
            long dt = now - lastZoomStopMs;
            if (dt >= 0L && dt < ZOOM_REVERSE_BOUNCE_MS) {
                suppressedBounceDir = dir;
                OsmoBridgeState.get().log("BOUNCE ignored reverse "
                        + (dir > 0 ? "IN" : "OUT") + " (" + dt + "ms after stop)");
                return;
            }
        }
        if (!isNativeCameraForeground()) {
            resetZoomSession();
            return;
        }
        suppressedBounceDir = 0;
        mainHandler.removeCallbacks(zoomReleaseRunnable);
        mainHandler.removeCallbacks(zoomWatchdogRunnable);
        activeZoomHoldDir = dir;
        zoomHoldStartMs = now;
        zoomHoldSteps = 0;
        mainHandler.postDelayed(zoomWatchdogRunnable, ZOOM_MAX_HOLD_MS);
        OsmoBridgeState.get().log("ZOOM START " + (dir > 0 ? "IN" : "OUT"));
        pumpContinuousZoom();
    }

    private void stopZoomHold(int dir) {
        if (suppressedBounceDir == dir) {
            suppressedBounceDir = 0;
            return;
        }
        if (activeZoomHoldDir != dir) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        long heldMs = Math.max(0L, now - zoomHoldStartMs);
        int steps = zoomHoldSteps;
        long avgMs = steps > 0 ? (heldMs / steps) : 0L;
        lastZoomStopMs = now;
        lastZoomStopDir = dir;
        activeZoomHoldDir = 0;
        mainHandler.removeCallbacks(zoomWatchdogRunnable);
        OsmoBridgeState.get().log("ZOOM STOP (held " + heldMs + "ms, steps=" + steps + ", avg=" + avgMs + "ms)");
        if (!zoomStrokeInFlight && zoomSessionActive) {
            mainHandler.removeCallbacks(zoomReleaseRunnable);
            mainHandler.postDelayed(zoomReleaseRunnable, ZOOM_IDLE_RELEASE_MS);
        }
    }

    private void pumpContinuousZoom() {
        if (zoomStrokeInFlight) {
            return;
        }
        int dir = activeZoomHoldDir;
        if (dir == 0) {
            if (zoomSessionActive) {
                mainHandler.removeCallbacks(zoomReleaseRunnable);
                mainHandler.postDelayed(zoomReleaseRunnable, ZOOM_IDLE_RELEASE_MS);
            }
            return;
        }
        if (!isCameraPackageCached()) {
            resetZoomSession();
            return;
        }

        if (!zoomSessionActive || leftStroke == null || (!zoomSliderMode && rightStroke == null)) {
            if (initSliderZoomGeometry()) {
                zoomSliderMode = true;
                float startX = sliderX;
                // Pixel Camera zoom ruler: drag LEFT (-dx) to zoom IN, RIGHT (+dx) to zoom OUT
                float endX = clamp(startX - (dir * SLIDER_PRIME_PX), sliderMinX, sliderMaxX);

                Path p = new Path();
                p.moveTo(startX, sliderY);
                p.lineTo(endX, sliderY);

                zoomHoldSteps++;
                GestureDescription.StrokeDescription next =
                        new GestureDescription.StrokeDescription(p, 0, SLIDER_PRIME_MS, true);
                dispatchSliderZoomStroke(next, endX, true);
                return;
            }

            zoomSliderMode = false;
            initPinchZoomGeometry();
            float startHalf = zoomHalfSpan;
            float primeStep = zoomSpanBase * 0.025f;
            float endHalf = clamp(startHalf + (dir * primeStep), zoomMinHalfSpan, zoomMaxHalfSpan);

            Path pLeft = new Path();
            pLeft.moveTo(zoomCx - startHalf, zoomCy);
            pLeft.lineTo(zoomCx - endHalf, zoomCy);

            Path pRight = new Path();
            pRight.moveTo(zoomCx + startHalf, zoomCy);
            pRight.lineTo(zoomCx + endHalf, zoomCy);

            zoomHoldSteps++;
            GestureDescription.StrokeDescription nextLeft =
                    new GestureDescription.StrokeDescription(pLeft, 0, SLIDER_PRIME_MS, true);
            GestureDescription.StrokeDescription nextRight =
                    new GestureDescription.StrokeDescription(pRight, 0, SLIDER_PRIME_MS, true);

            dispatchZoomStrokes(nextLeft, nextRight, endHalf, true);
            return;
        }

        if (zoomSliderMode) {
            float stepPx = sliderStepPx(zoomHoldSteps + 1);
            float proposedX = sliderX - (dir * stepPx);
            if (proposedX < sliderMinX || proposedX > sliderMaxX) {
                releaseZoomSession();
                return;
            }

            Path p = new Path();
            p.moveTo(sliderX, sliderY);
            p.lineTo(proposedX, sliderY);

            zoomHoldSteps++;
            GestureDescription.StrokeDescription next =
                    leftStroke.continueStroke(p, 0, SLIDER_STEP_MS, true);
            dispatchSliderZoomStroke(next, proposedX, true);
            return;
        }

        float step = zoomSpanBase * 0.008f;
        float proposedHalf = zoomHalfSpan + (dir * step);
        if (proposedHalf < zoomMinHalfSpan || proposedHalf > zoomMaxHalfSpan) {
            releaseZoomSession();
            return;
        }

        float startHalf = zoomHalfSpan;
        float endHalf = proposedHalf;

        Path pLeft = new Path();
        pLeft.moveTo(zoomCx - startHalf, zoomCy);
        pLeft.lineTo(zoomCx - endHalf, zoomCy);

        Path pRight = new Path();
        pRight.moveTo(zoomCx + startHalf, zoomCy);
        pRight.lineTo(zoomCx + endHalf, zoomCy);

        zoomHoldSteps++;
        GestureDescription.StrokeDescription nextLeft =
                leftStroke.continueStroke(pLeft, 0, SLIDER_STEP_MS, true);
        GestureDescription.StrokeDescription nextRight =
                rightStroke.continueStroke(pRight, 0, SLIDER_STEP_MS, true);

        dispatchZoomStrokes(nextLeft, nextRight, endHalf, true);
    }

    private void releaseZoomSession() {
        mainHandler.removeCallbacks(zoomReleaseRunnable);
        if (!zoomSessionActive || leftStroke == null || (!zoomSliderMode && rightStroke == null)) {
            zoomSessionActive = false;
            leftStroke = null;
            rightStroke = null;
            return;
        }
        if (zoomStrokeInFlight) {
            return;
        }

        if (zoomSliderMode) {
            Path p = new Path();
            p.moveTo(sliderX, sliderY);
            p.lineTo(sliderX, sliderY);
            GestureDescription.StrokeDescription end =
                    leftStroke.continueStroke(p, 0, 15, false);
            dispatchSliderZoomStroke(end, sliderX, false);
            return;
        }

        Path pLeft = new Path();
        pLeft.moveTo(zoomCx - zoomHalfSpan, zoomCy);
        pLeft.lineTo(zoomCx - zoomHalfSpan, zoomCy);

        Path pRight = new Path();
        pRight.moveTo(zoomCx + zoomHalfSpan, zoomCy);
        pRight.lineTo(zoomCx + zoomHalfSpan, zoomCy);

        GestureDescription.StrokeDescription endLeft =
                leftStroke.continueStroke(pLeft, 0, 15, false);
        GestureDescription.StrokeDescription endRight =
                rightStroke.continueStroke(pRight, 0, 15, false);

        dispatchZoomStrokes(endLeft, endRight, zoomHalfSpan, false);
    }

    private void dispatchSliderZoomStroke(GestureDescription.StrokeDescription stroke,
                                          float endX,
                                          boolean keepActive) {
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(stroke)
                .build();

        zoomStrokeInFlight = true;
        leftStroke = stroke;
        rightStroke = null;
        sliderX = endX;
        zoomSessionActive = keepActive;

        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                zoomStrokeInFlight = false;
                if (!keepActive) {
                    leftStroke = null;
                    rightStroke = null;
                    zoomSessionActive = false;
                }
                if (activeZoomHoldDir != 0) {
                    pumpContinuousZoom();
                } else if (zoomSessionActive) {
                    mainHandler.removeCallbacks(zoomReleaseRunnable);
                    mainHandler.postDelayed(zoomReleaseRunnable, ZOOM_IDLE_RELEASE_MS);
                }
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                OsmoBridgeState.get().log("WARN zoom slider gesture cancelled");
                resetZoomSession();
            }
        }, mainHandler);

        if (!dispatched) {
            OsmoBridgeState.get().log("WARN zoom slider dispatchGesture returned false");
            resetZoomSession();
        }
    }

    private void dispatchZoomStrokes(GestureDescription.StrokeDescription nextLeft,
                                     GestureDescription.StrokeDescription nextRight,
                                     float endHalf,
                                     boolean keepActive) {
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(nextLeft)
                .addStroke(nextRight)
                .build();

        zoomStrokeInFlight = true;
        leftStroke = nextLeft;
        rightStroke = nextRight;
        zoomHalfSpan = endHalf;
        zoomSessionActive = keepActive;

        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                zoomStrokeInFlight = false;
                if (!keepActive) {
                    leftStroke = null;
                    rightStroke = null;
                    zoomSessionActive = false;
                }
                if (activeZoomHoldDir != 0) {
                    pumpContinuousZoom();
                } else if (zoomSessionActive) {
                    mainHandler.removeCallbacks(zoomReleaseRunnable);
                    mainHandler.postDelayed(zoomReleaseRunnable, ZOOM_IDLE_RELEASE_MS);
                }
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                OsmoBridgeState.get().log("WARN zoom gesture cancelled");
                resetZoomSession();
            }
        }, mainHandler);

        if (!dispatched) {
            OsmoBridgeState.get().log("WARN zoom dispatchGesture returned false");
            resetZoomSession();
        }
    }

    private void resetZoomSession() {
        mainHandler.removeCallbacks(zoomReleaseRunnable);
        mainHandler.removeCallbacks(zoomWatchdogRunnable);
        zoomSessionActive = false;
        zoomStrokeInFlight = false;
        zoomSliderMode = false;
        activeZoomHoldDir = 0;
        leftStroke = null;
        rightStroke = null;
    }

    private boolean initSliderZoomGeometry() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            try {
                AccessibilityNodeInfo row = findNodeByExactId(root, PIXEL_ZOOM_ROW_ID);
                if (row != null) {
                    try {
                        Rect r = new Rect();
                        row.getBoundsInScreen(r);
                        if (!r.isEmpty()) {
                            cachedSliderX = r.exactCenterX();
                            cachedSliderY = r.exactCenterY();
                            sliderX = cachedSliderX;
                            sliderY = cachedSliderY;
                            sliderMinX = SLIDER_EDGE_MARGIN_PX;
                            sliderMaxX = Math.max(sliderMinX + 100f, dm.widthPixels - SLIDER_EDGE_MARGIN_PX);
                            return true;
                        }
                    } finally {
                        recycleQuietly(row);
                    }
                }
            } finally {
                recycleQuietly(root);
            }
        }
        // When Pixel Camera's zoom ruler is already expanded during edge re-anchor,
        // zoom_toggle_row may be absent; reuse cached ruler anchor instead of switching to pinch.
        if ("com.google.android.GoogleCamera".equals(cachedCamPkg) && cachedSliderY > 0f) {
            sliderX = cachedSliderX;
            sliderY = cachedSliderY;
            sliderMinX = SLIDER_EDGE_MARGIN_PX;
            sliderMaxX = Math.max(sliderMinX + 100f, dm.widthPixels - SLIDER_EDGE_MARGIN_PX);
            return true;
        }
        return false;
    }

    private void initPinchZoomGeometry() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float vfTop = dm.heightPixels * 0.08f;
        float sliderTop = dm.heightPixels * 0.38f;
        zoomCx = dm.widthPixels * 0.5f;
        zoomSpanBase = Math.min(dm.widthPixels, dm.heightPixels);

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            try {
                AccessibilityNodeInfo vf = findNodeByExactId(root, PIXEL_VIEWFINDER_ID);
                if (vf != null) {
                    try {
                        Rect r = new Rect();
                        vf.getBoundsInScreen(r);
                        if (!r.isEmpty()) {
                            zoomCx = r.exactCenterX();
                            vfTop = r.top;
                            zoomSpanBase = Math.min(r.width(), r.height());
                        }
                    } finally {
                        recycleQuietly(vf);
                    }
                }
                AccessibilityNodeInfo sliderArea = findNodeByExactId(root, PIXEL_ZOOM_SLIDER_AREA_ID);
                if (sliderArea != null) {
                    try {
                        Rect sr = new Rect();
                        sliderArea.getBoundsInScreen(sr);
                        if (!sr.isEmpty() && sr.top > vfTop + 120f) {
                            sliderTop = sr.top;
                        }
                    } finally {
                        recycleQuietly(sliderArea);
                    }
                }
            } finally {
                recycleQuietly(root);
            }
        }

        // Stay strictly in the unobstructed upper viewfinder (above zoom_slider_area)
        zoomCy = vfTop + (sliderTop - vfTop) * 0.50f;
        zoomMinHalfSpan = zoomSpanBase * 0.11f;
        zoomMaxHalfSpan = zoomSpanBase * 0.42f;
        zoomHalfSpan = zoomSpanBase * 0.24f;
    }

    private static float sliderStepPx(int stepIndex) {
        if (stepIndex <= 3) {
            return 12f; // ~133 px/s gentle fine control
        } else if (stepIndex <= 6) {
            return 20f; // ~222 px/s medium speed
        } else {
            return 32f; // ~355 px/s smooth fast sweep
        }
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String lowerOrEmpty(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim().toLowerCase(Locale.US);
    }

    private static boolean containsAny(String haystack, String[] needles) {
        if (haystack.isEmpty()) {
            return false;
        }
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private static void recycleQuietly(AccessibilityNodeInfo node) {
        if (node != null && Build.VERSION.SDK_INT < 34) {
            node.recycle();
        }
    }
}
