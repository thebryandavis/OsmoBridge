package com.osmobridge.om8;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Minimal pure-framework dashboard showing BLE/Accessibility status and live event log.
 */
public final class MainActivity extends Activity implements OsmoBridgeState.UiListener {
    private static final int REQ_PERMISSIONS = 42;

    private TextView statusBle;
    private TextView statusA11y;
    private TextView statusCamera;
    private TextView statusFrames;
    private TextView logView;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        OsmoBridgeState.get().setNativeCameraPkg(IntentCameraController.getNativeCameraPackage(this));
        OsmoBridgeState.get().log("OsmoBridge ready");
    }

    @Override
    protected void onResume() {
        super.onResume();
        OsmoBridgeState.get().setUiListener(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        OsmoBridgeState.get().setUiListener(null);
        super.onPause();
    }

    @Override
    public void onStateChanged() {
        refreshUi();
    }

    private void buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0F1115"));
        root.setPadding(pad, dp(42), pad, pad);

        // Header
        TextView title = new TextView(this);
        title.setText("OsmoBridge (OM8)");
        title.setTextSize(22f);
        title.setTextColor(Color.parseColor("#F5F7FA"));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("DJI Osmo Mobile 8  ->  Native Camera");
        subtitle.setTextSize(13f);
        subtitle.setTextColor(Color.parseColor("#8A94A6"));
        subtitle.setPadding(0, dp(2), 0, dp(12));
        root.addView(subtitle);

        // Status card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#181C24"));
        cardBg.setCornerRadius(dp(10));
        cardBg.setStroke(dp(1), Color.parseColor("#2A3140"));
        card.setBackground(cardBg);

        statusBle = addStatusRow(card);
        statusA11y = addStatusRow(card);
        statusCamera = addStatusRow(card);
        statusFrames = addStatusRow(card);
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Action buttons row 1
        LinearLayout row1 = makeButtonRow();
        Button btnConnect = makeButton("Connect", "#2563EB");
        btnConnect.setOnClickListener(v -> onConnectClicked());
        Button btnDisconnect = makeButton("Disconnect", "#374151");
        btnDisconnect.setOnClickListener(v -> onDisconnectClicked());
        row1.addView(btnConnect, weightedParams(0, dp(4)));
        row1.addView(btnDisconnect, weightedParams(dp(4), 0));
        root.addView(row1);

        // Action buttons row 2
        LinearLayout row2 = makeButtonRow();
        Button btnPerms = makeButton("Permissions", "#374151");
        btnPerms.setOnClickListener(v -> requestNeededPermissions());
        Button btnA11y = makeButton("Accessibility", "#374151");
        btnA11y.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        Button btnClear = makeButton("Clear Log", "#374151");
        btnClear.setOnClickListener(v -> OsmoBridgeState.get().clearLogs());
        row2.addView(btnPerms, weightedParams(0, dp(3)));
        row2.addView(btnA11y, weightedParams(dp(3), dp(3)));
        row2.addView(btnClear, weightedParams(dp(3), 0));
        root.addView(row2);

        // Log label
        TextView logHeader = new TextView(this);
        logHeader.setText("LIVE EVENT LOG");
        logHeader.setTextSize(11f);
        logHeader.setTextColor(Color.parseColor("#8A94A6"));
        logHeader.setPadding(0, dp(14), 0, dp(6));
        root.addView(logHeader);

        // Scrolling monospace log
        logScroll = new ScrollView(this);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(Color.parseColor("#0B0D11"));
        logBg.setCornerRadius(dp(8));
        logBg.setStroke(dp(1), Color.parseColor("#232936"));
        logScroll.setBackground(logBg);
        logScroll.setPadding(dp(10), dp(10), dp(10), dp(10));

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11f);
        logView.setTextColor(Color.parseColor("#C7D2E0"));
        logScroll.addView(logView);

        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(logScroll, logLp);

        setContentView(root);
    }

    private TextView addStatusRow(LinearLayout parent) {
        TextView tv = new TextView(this);
        tv.setTextSize(13f);
        tv.setTextColor(Color.parseColor("#E2E8F0"));
        tv.setPadding(0, dp(2), 0, dp(2));
        parent.addView(tv);
        return tv;
    }

    private LinearLayout makeButtonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        row.setLayoutParams(lp);
        return row;
    }

    private Button makeButton(String label, String hexBg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(hexBg));
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        b.setPadding(dp(8), dp(10), dp(8), dp(10));
        return b;
    }

    private LinearLayout.LayoutParams weightedParams(int leftMargin, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        lp.rightMargin = rightMargin;
        return lp;
    }

    private void onConnectClicked() {
        if (!hasBluetoothConnect()) {
            OsmoBridgeState.get().log("Requesting Bluetooth permission first...");
            requestNeededPermissions();
            return;
        }
        Intent svc = new Intent(this, OsmoBleService.class);
        svc.setAction(OsmoBleService.ACTION_CONNECT);
        startForegroundService(svc);
    }

    private void onDisconnectClicked() {
        Intent svc = new Intent(this, OsmoBleService.class);
        svc.setAction(OsmoBleService.ACTION_DISCONNECT);
        startService(svc);
    }

    private boolean hasBluetoothConnect() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestNeededPermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        if (needed.isEmpty()) {
            OsmoBridgeState.get().log("All runtime permissions granted");
        } else {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            for (int i = 0; i < permissions.length; i++) {
                boolean granted = i < grantResults.length && grantResults[i] == PackageManager.PERMISSION_GRANTED;
                OsmoBridgeState.get().log("PERM " + permissions[i] + ": " + (granted ? "GRANTED" : "DENIED"));
            }
        }
    }

    private void refreshUi() {
        OsmoBridgeState s = OsmoBridgeState.get();
        statusBle.setText("BLE: " + s.getBleStatus() + "  [" + s.getDeviceLabel() + "]");
        statusA11y.setText("Mode: " + (s.isAccessibilityActive()
                ? "Accessibility (full control)"
                : "Intent fallback (enable Accessibility for full control)"));
        statusCamera.setText("Native Camera: " + s.getNativeCameraPkg());
        statusFrames.setText("DUML frames: " + s.getDumlFrameCount()
                + "  (stick: " + s.getStickFrameCount() + ", crcErr: " + s.getCrcErrorCount() + ")");

        List<String> lines = s.getLogsSnapshot();
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        logView.setText(sb.toString());
        logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
