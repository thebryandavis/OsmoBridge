package com.osmobridge.om8;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Foreground service (connectedDevice) connecting to the paired DJI OM8-* gimbal
 * over BLE GATT (0xfff0 -> 0xfff4 Notify) and decoding DUML v1 stick/button pushes.
 */
public final class OsmoBleService extends Service {
    public static final String ACTION_CONNECT = "com.osmobridge.om8.CONNECT";
    public static final String ACTION_DISCONNECT = "com.osmobridge.om8.DISCONNECT";

    private static final String CHANNEL_ID = "osmobridge_status";
    private static final int NOTIFICATION_ID = 1001;

    private static final UUID SERVICE_DUML = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_NOTIFY = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int TARGET_MTU = 247;
    private static final long MTU_FALLBACK_DELAY_MS = 1500L;
    private static final long[] RECONNECT_BACKOFF_MS = { 2000L, 4000L, 8000L, 15000L };

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final DumlParser dumlParser = new DumlParser(new DumlListener());

    private BluetoothAdapter btAdapter;
    private BluetoothGatt gatt;
    private BluetoothDevice targetDevice;
    private boolean userStopped = false;
    private boolean servicesDiscoveryRequested = false;
    private int reconnectAttempt = 0;
    private boolean receiverRegistered = false;
    private long lastRawLogMs = 0;

    private final Runnable discoverServicesFallback = () -> {
        if (!servicesDiscoveryRequested && gatt != null) {
            servicesDiscoveryRequested = true;
            OsmoBridgeState.get().log("MTU timeout; starting service discovery");
            safeDiscoverServices(gatt);
        }
    };

    private final Runnable reconnectRunnable = this::connectToPairedGimbal;

    private final BroadcastReceiver btReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (userStopped || intent == null || intent.getAction() == null) {
                return;
            }
            String action = intent.getAction();
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON) {
                    OsmoBridgeState.get().log("Bluetooth ON; reconnecting...");
                    reconnectAttempt = 0;
                    scheduleReconnect(500L);
                } else if (state == BluetoothAdapter.STATE_OFF) {
                    closeGatt();
                    updateState(false, "Bluetooth OFF", null);
                }
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                BluetoothDevice dev = getDeviceExtra(intent);
                if (dev != null && isMatchingGimbalName(safeDeviceName(dev)) && gatt == null) {
                    OsmoBridgeState.get().log("ACL connected: " + safeDeviceName(dev) + "; opening GATT");
                    reconnectAttempt = 0;
                    scheduleReconnect(300L);
                }
            }
        }
    };

    private final class DumlListener implements DumlParser.Listener {
        @Override
        public void onButtonEvent(OsmoEvent event) {
            OsmoBridgeState.get().dispatchFromDuml(OsmoBleService.this, event);
        }

        @Override
        public void onStickUpdate(int joyX, int joyY, int flags0, int flags1) {
            OsmoBridgeState.get().updateCounters(
                    dumlParser.getValidFrameCount(),
                    dumlParser.getStickFrameCount(),
                    dumlParser.getCrcErrorCount());
        }

        @Override
        public void onRawFrame(int cmdSet, int cmdId, byte[] payload) {
            if (cmdSet == DumlParser.CMD_SET_GIMBAL
                    && cmdId == DumlParser.CMD_ID_HANDHELD_STICK_STATE) {
                return;
            }
            long now = System.currentTimeMillis();
            if (now - lastRawLogMs > 2000L) {
                lastRawLogMs = now;
                if (cmdSet == 0x04 && cmdId == 0x38) {
                    StringBuilder hex = new StringBuilder();
                    int n = Math.min(payload.length, 8);
                    for (int i = 0; i < n; i++) {
                        if (i > 0) hex.append(' ');
                        hex.append(String.format(Locale.US, "%02x", payload[i] & 0xFF));
                    }
                    OsmoBridgeState.get().log(String.format(Locale.US,
                            "DUML frame 0x%02x/0x%02x len=%d [%s]", cmdSet, cmdId, payload.length, hex));
                } else {
                    OsmoBridgeState.get().log(String.format(Locale.US,
                            "DUML frame 0x%02x/0x%02x len=%d", cmdSet, cmdId, payload.length));
                }
            }
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectAttempt = 0;
                servicesDiscoveryRequested = false;
                dumlParser.reset();
                String label = formatDevice(g.getDevice());
                updateState(true, "Connected (MTU...)", label);
                OsmoBridgeState.get().log("GATT connected to " + label);
                handler.removeCallbacks(discoverServicesFallback);
                handler.postDelayed(discoverServicesFallback, MTU_FALLBACK_DELAY_MS);
                try {
                    boolean requested = g.requestMtu(TARGET_MTU);
                    if (!requested) {
                        handler.removeCallbacks(discoverServicesFallback);
                        servicesDiscoveryRequested = true;
                        safeDiscoverServices(g);
                    }
                } catch (SecurityException e) {
                    OsmoBridgeState.get().log("ERR requestMtu denied: " + e.getMessage());
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                handler.removeCallbacks(discoverServicesFallback);
                OsmoBridgeState.get().log("GATT disconnected (status=" + status + ")");
                closeGatt();
                if (!userStopped) {
                    long delay = nextReconnectDelay();
                    updateState(false, "Disconnected (retry " + (delay / 1000L) + "s)", null);
                    scheduleReconnect(delay);
                } else {
                    updateState(false, "Disconnected", null);
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            OsmoBridgeState.get().log("MTU changed: " + mtu + " (status=" + status + ")");
            handler.removeCallbacks(discoverServicesFallback);
            if (!servicesDiscoveryRequested) {
                servicesDiscoveryRequested = true;
                safeDiscoverServices(g);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                OsmoBridgeState.get().log("Service discovery failed: status=" + status);
                return;
            }
            BluetoothGattService svc = g.getService(SERVICE_DUML);
            if (svc == null) {
                OsmoBridgeState.get().log("WARN DUML service 0xfff0 not found on device");
                updateState(true, "Connected (no 0xfff0)", formatDevice(g.getDevice()));
                return;
            }
            BluetoothGattCharacteristic notifyChar = svc.getCharacteristic(CHAR_NOTIFY);
            if (notifyChar == null) {
                OsmoBridgeState.get().log("WARN DUML notify char 0xfff4 not found");
                updateState(true, "Connected (no 0xfff4)", formatDevice(g.getDevice()));
                return;
            }
            enableNotifications(g, notifyChar);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (UUID_CCCD.equals(descriptor.getUuid())) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    updateState(true, "Streaming DUML", formatDevice(g.getDevice()));
                    OsmoBridgeState.get().log("Notifications enabled on 0xfff0/0xfff4");
                } else {
                    OsmoBridgeState.get().log("ERR CCCD write failed: status=" + status);
                }
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (CHAR_NOTIFY.equals(ch.getUuid()) && value != null && value.length > 0) {
                dumlParser.feed(value);
            }
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            if (Build.VERSION.SDK_INT < 33) {
                byte[] value = ch.getValue();
                if (CHAR_NOTIFY.equals(ch.getUuid()) && value != null && value.length > 0) {
                    dumlParser.feed(value);
                }
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        btAdapter = bm != null ? bm.getAdapter() : null;
        registerBtReceiver();
        OsmoBridgeState.get().setBleServiceRunning(true);
        OsmoBridgeState.get().setNativeCameraPkg(IntentCameraController.getNativeCameraPackage(this));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_CONNECT;
        if (ACTION_DISCONNECT.equals(action)) {
            userStopped = true;
            handler.removeCallbacks(reconnectRunnable);
            closeGatt();
            updateState(false, "Disconnected", null);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        userStopped = false;
        if (!startForegroundCompat("Waiting for OM8...")) {
            updateState(false, "Missing BT permission", null);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (gatt == null) {
            connectToPairedGimbal();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        userStopped = true;
        handler.removeCallbacksAndMessages(null);
        closeGatt();
        unregisterBtReceiver();
        OsmoBridgeState.get().setBleServiceRunning(false);
        OsmoBridgeState.get().setBleState(false, "Stopped", null);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void connectToPairedGimbal() {
        if (userStopped) {
            return;
        }
        if (btAdapter == null || !btAdapter.isEnabled()) {
            updateState(false, "Bluetooth disabled", null);
            OsmoBridgeState.get().log("Bluetooth is disabled");
            return;
        }
        if (!hasConnectPermission()) {
            updateState(false, "Need BT permission", null);
            OsmoBridgeState.get().log("BLUETOOTH_CONNECT not granted");
            return;
        }

        BluetoothDevice found = findPairedGimbal();
        if (found == null) {
            long delay = nextReconnectDelay();
            updateState(false, "No paired OM8* found", "None");
            OsmoBridgeState.get().log("No paired OM8*/Osmo* device found; retry in " + (delay / 1000L) + "s");
            scheduleReconnect(delay);
            return;
        }

        targetDevice = found;
        String label = formatDevice(found);
        updateState(false, "Connecting...", label);
        OsmoBridgeState.get().log("Connecting GATT to " + label);
        closeGatt();
        try {
            gatt = found.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) {
                long delay = nextReconnectDelay();
                updateState(false, "connectGatt null", label);
                scheduleReconnect(delay);
            }
        } catch (SecurityException e) {
            updateState(false, "BT permission denied", label);
            OsmoBridgeState.get().log("ERR connectGatt: " + e.getMessage());
        }
    }

    private BluetoothDevice findPairedGimbal() {
        try {
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded == null || bonded.isEmpty()) {
                return null;
            }
            BluetoothDevice fallback = null;
            for (BluetoothDevice dev : bonded) {
                String name = safeDeviceName(dev);
                if (name == null) {
                    continue;
                }
                String upper = name.toUpperCase(Locale.US);
                if (upper.startsWith("OM8") || upper.contains("OM8-")) {
                    return dev;
                }
                if (fallback == null && (upper.contains("OSMO") || upper.startsWith("OM"))) {
                    fallback = dev;
                }
            }
            return fallback;
        } catch (SecurityException e) {
            OsmoBridgeState.get().log("ERR getBondedDevices: " + e.getMessage());
            return null;
        }
    }

    private void enableNotifications(BluetoothGatt g, BluetoothGattCharacteristic ch) {
        try {
            boolean ok = g.setCharacteristicNotification(ch, true);
            if (!ok) {
                OsmoBridgeState.get().log("ERR setCharacteristicNotification returned false");
                return;
            }
            BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
            if (cccd == null) {
                updateState(true, "Streaming (no CCCD)", formatDevice(g.getDevice()));
                OsmoBridgeState.get().log("WARN CCCD 0x2902 not found; relying on local notify");
                return;
            }
            byte[] enableVal = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            if (Build.VERSION.SDK_INT >= 33) {
                int rc = g.writeDescriptor(cccd, enableVal);
                OsmoBridgeState.get().log("writeDescriptor(CCCD) rc=" + rc);
            } else {
                writeDescriptorLegacy(g, cccd, enableVal);
            }
        } catch (SecurityException e) {
            OsmoBridgeState.get().log("ERR enableNotifications: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void writeDescriptorLegacy(BluetoothGatt g, BluetoothGattDescriptor cccd, byte[] val) {
        cccd.setValue(val);
        boolean ok = g.writeDescriptor(cccd);
        OsmoBridgeState.get().log("writeDescriptor(CCCD, legacy) ok=" + ok);
    }

    private void safeDiscoverServices(BluetoothGatt g) {
        try {
            g.discoverServices();
        } catch (SecurityException e) {
            OsmoBridgeState.get().log("ERR discoverServices: " + e.getMessage());
        }
    }

    private void closeGatt() {
        BluetoothGatt current = this.gatt;
        this.gatt = null;
        if (current != null) {
            try {
                current.disconnect();
            } catch (Exception ignored) {
            }
            try {
                current.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void scheduleReconnect(long delayMs) {
        handler.removeCallbacks(reconnectRunnable);
        if (!userStopped) {
            handler.postDelayed(reconnectRunnable, delayMs);
        }
    }

    private long nextReconnectDelay() {
        int idx = Math.min(reconnectAttempt, RECONNECT_BACKOFF_MS.length - 1);
        reconnectAttempt++;
        return RECONNECT_BACKOFF_MS[idx];
    }

    private void registerBtReceiver() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(btReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(btReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterBtReceiver() {
        if (!receiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(btReceiver);
        } catch (Exception ignored) {
        }
        receiverRegistered = false;
    }

    @SuppressWarnings("deprecation")
    private static BluetoothDevice getDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        }
        return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    }

    private String safeDeviceName(BluetoothDevice dev) {
        if (dev == null) {
            return null;
        }
        try {
            return dev.getName();
        } catch (SecurityException e) {
            return null;
        }
    }

    private String formatDevice(BluetoothDevice dev) {
        if (dev == null) {
            return "Unknown";
        }
        String name = safeDeviceName(dev);
        return (name != null ? name : "BLE Device") + " (" + dev.getAddress() + ")";
    }

    private static boolean isMatchingGimbalName(String name) {
        if (name == null) {
            return false;
        }
        String upper = name.toUpperCase(Locale.US);
        return upper.startsWith("OM8") || upper.contains("OSMO");
    }

    private void updateState(boolean connected, String status, String deviceLabel) {
        OsmoBridgeState.get().setBleState(connected, status, deviceLabel);
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            String text = deviceLabel != null ? (status + " - " + deviceLabel) : status;
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private boolean startForegroundCompat(String text) {
        Notification notification = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (SecurityException e) {
            OsmoBridgeState.get().log("ERR startForeground(connectedDevice): " + e.getMessage());
            return false;
        }
    }

    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "OsmoBridge Status", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Shows connection state for the DJI Osmo Mobile 8 gimbal");
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("OsmoBridge")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }
}
