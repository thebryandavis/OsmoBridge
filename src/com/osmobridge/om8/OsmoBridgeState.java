package com.osmobridge.om8;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Thread-safe in-process state hub, event logger, and cross-channel deduplicator.
 */
public final class OsmoBridgeState {
    public static final String TAG = "OsmoBridge";
    private static final int MAX_LOG_LINES = 150;
    private static final long DISCRETE_DEDUP_WINDOW_MS = 350L;

    public interface UiListener {
        void onStateChanged();
    }

    private static final OsmoBridgeState INSTANCE = new OsmoBridgeState();

    public static OsmoBridgeState get() {
        return INSTANCE;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);
    private final Deque<String> logs = new ArrayDeque<>(MAX_LOG_LINES);
    private final Map<OsmoEvent, Long> lastDispatchUptime = new EnumMap<>(OsmoEvent.class);

    private volatile UiListener uiListener;
    private volatile OsmoAccessibilityService accessibilityService;
    private volatile boolean bleServiceRunning = false;
    private volatile boolean bleConnected = false;
    private volatile String bleStatus = "Disconnected";
    private volatile String deviceLabel = "None";
    private volatile String nativeCameraPkg = "Unknown";
    private volatile long dumlFrameCount = 0;
    private volatile long stickFrameCount = 0;
    private volatile long crcErrorCount = 0;
    private volatile boolean notifyPending = false;

    private OsmoBridgeState() {
    }

    public void setUiListener(UiListener listener) {
        this.uiListener = listener;
    }

    public void setAccessibilityService(OsmoAccessibilityService service) {
        this.accessibilityService = service;
        log(service != null ? "Accessibility service active" : "Accessibility service inactive (Intent fallback)");
        notifyUi();
    }

    public boolean isAccessibilityActive() {
        return accessibilityService != null;
    }

    public void setBleServiceRunning(boolean running) {
        this.bleServiceRunning = running;
        notifyUi();
    }

    public boolean isBleServiceRunning() {
        return bleServiceRunning;
    }

    public void setBleState(boolean connected, String status, String deviceLabel) {
        this.bleConnected = connected;
        this.bleStatus = status != null ? status : "Unknown";
        if (deviceLabel != null) {
            this.deviceLabel = deviceLabel;
        }
        notifyUi();
    }

    public boolean isBleConnected() {
        return bleConnected;
    }

    public String getBleStatus() {
        return bleStatus;
    }

    public String getDeviceLabel() {
        return deviceLabel;
    }

    public void setNativeCameraPkg(String pkg) {
        this.nativeCameraPkg = pkg != null ? pkg : "Not found";
        notifyUi();
    }

    public String getNativeCameraPkg() {
        return nativeCameraPkg;
    }

    public void updateCounters(long validFrames, long stickFrames, long crcErrors) {
        this.dumlFrameCount = validFrames;
        this.stickFrameCount = stickFrames;
        this.crcErrorCount = crcErrors;
        if ((validFrames % 10) == 0) {
            notifyUi();
        }
    }

    public long getDumlFrameCount() {
        return dumlFrameCount;
    }

    public long getStickFrameCount() {
        return stickFrameCount;
    }

    public long getCrcErrorCount() {
        return crcErrorCount;
    }

    public synchronized void log(String message) {
        String ts = timeFmt.format(new Date());
        String line = ts + "  " + message;
        Log.i(TAG, message);
        if (logs.size() >= MAX_LOG_LINES) {
            logs.removeFirst();
        }
        logs.addLast(line);
        notifyUi();
    }

    public synchronized void clearLogs() {
        logs.clear();
        notifyUi();
    }

    public synchronized List<String> getLogsSnapshot() {
        return new ArrayList<>(logs);
    }

    /**
     * Central cross-channel deduplication for discrete buttons shared by HID and DUML.
     */
    public synchronized boolean shouldDispatch(OsmoEvent event, String source) {
        if (isDiscreteDedupEvent(event)) {
            long now = SystemClock.uptimeMillis();
            Long prev = lastDispatchUptime.get(event);
            if (prev != null && (now - prev) < DISCRETE_DEDUP_WINDOW_MS) {
                log("DEDUP " + event + " from " + source + " (" + (now - prev) + "ms)");
                return false;
            }
            lastDispatchUptime.put(event, now);
        }
        log("EVENT " + event + " <- " + source);
        return true;
    }

    /**
     * Records a discrete event as handled by the native camera itself (e.g., Volume Up shutter)
     * so DUML does not double-fire within the dedup window.
     */
    public synchronized void markHandledExternally(OsmoEvent event, String source) {
        if (isDiscreteDedupEvent(event)) {
            lastDispatchUptime.put(event, SystemClock.uptimeMillis());
        }
        log("PASS " + event + " -> native via " + source);
    }

    private static boolean isDiscreteDedupEvent(OsmoEvent event) {
        return event == OsmoEvent.SHUTTER_1X
                || event == OsmoEvent.SWITCH_1X
                || event == OsmoEvent.SWITCH_3X;
    }

    public void dispatchFromDuml(Context context, OsmoEvent event) {
        if (!shouldDispatch(event, "DUML")) {
            return;
        }
        dispatchAction(context, event);
    }

    public void dispatchFromHid(Context context, OsmoEvent event, String source) {
        if (!shouldDispatch(event, source)) {
            return;
        }
        dispatchAction(context, event);
    }

    private void dispatchAction(Context context, OsmoEvent event) {
        OsmoAccessibilityService a11y = this.accessibilityService;
        if (a11y != null) {
            a11y.handleAction(event);
            return;
        }
        // Fallback when Accessibility is unavailable / blocked by work policy
        switch (event) {
            case SHUTTER_1X:
                log("FALLBACK launch camera (Intent)");
                IntentCameraController.launchCamera(context);
                break;
            case SWITCH_1X:
                log("FALLBACK flip camera (Intent)");
                IntentCameraController.flipCamera(context);
                break;
            case SWITCH_3X:
                log("FALLBACK toggle Photo/Video (Intent)");
                IntentCameraController.togglePhotoVideo(context);
                break;
            default:
                log("UNMAPPED (no Accessibility): " + event);
                break;
        }
    }

    private void notifyUi() {
        if (uiListener == null) {
            return;
        }
        synchronized (this) {
            if (notifyPending) {
                return;
            }
            notifyPending = true;
        }
        mainHandler.post(() -> {
            synchronized (OsmoBridgeState.this) {
                notifyPending = false;
            }
            UiListener l = uiListener;
            if (l != null) {
                l.onStateChanged();
            }
        });
    }
}
