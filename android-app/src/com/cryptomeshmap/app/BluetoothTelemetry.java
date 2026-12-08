
package com.cryptomeshmap.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class BluetoothTelemetry {
    static final int PERMISSION_REQUEST = 102;
    private static final String SCAN_PERMISSION = "android.permission.BLUETOOTH_SCAN";
    private static final String CONNECT_PERMISSION = "android.permission.BLUETOOTH_CONNECT";
    private static final UUID SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NOTIFICATIONS = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    interface Result {
        void complete(Integer voltageMv, Double temperatureC, CompanionTelemetryProtocol.WeatherReading weather, String error);
    }

    interface ObserverListener {
        void onReady(String observerKey);
        void onReconnecting(int attempt, int maxAttempts);
        void onPacket(String observerKey, int rssi, double snr, String rawHex);
        void onTraceResult(String observerKey, int rssi, double snr, String targetKey);
        void onBattery(String observerKey, int voltageMv);
        void onClosed(String error);
    }

    interface ActionResult {
        void complete(boolean ok, String error, Integer maxBytes);
    }

    interface ClaimListener {
        void complete(String publicKey, String error);
    }

    private enum Mode { NONE, TELEMETRY, OBSERVER, CLAIM }
    private enum ClaimStage { NONE, SELF_INFO, SET_NAME, SEND_ADVERT, WAIT_RESTORE, RESTORE_NAME, RESTORE_ADVERT }

    private static final int MAX_OBSERVER_RECONNECTS = 5;
    private static final long[] RECONNECT_BACKOFF_MS = new long[]{3000L, 6000L, 12000L, 20000L, 30000L};

    private final Activity activity;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Candidate> devices = new LinkedHashMap<>();
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private AlertDialog chooser;
    private BluetoothGatt gatt;
    private BluetoothGatt closingGatt;
    private BluetoothGattCharacteristic rx;
    private CompanionTelemetryProtocol protocol;
    private Runnable timeout;
    private Runnable mtuFallback;
    private Runnable observerReconnectRunnable;
    private BluetoothDevice lastObserverDevice;
    private int observerReconnectAttempts = 0;
    private boolean observerHadConnected = false;
    private boolean userStoppedObserver = false;
    private final Runnable writeWatchdog = new Runnable() {
        @Override public void run() {
            if (writing) fail("connection");
        }
    };
    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private boolean writing;
    private boolean servicesDiscovered;
    private int mtu = 23;
    private String publicKey;
    private String claimCode;
    private String expectedClaimKey;
    private String claimOriginalName;
    private boolean claimAdvertSent;
    private ClaimStage claimStage = ClaimStage.NONE;
    private String observerKey;
    private final Map<Integer, String> pendingTraceTargets = new LinkedHashMap<>();
    private ActionResult pendingPublicSend;
    private Runnable pendingPublicSendTimeout;
    private boolean ukrainian;
    private Mode mode = Mode.NONE;
    private Result result;
    private ObserverListener observerListener;
    private ClaimListener claimListener;

    private static final class Candidate {
        final BluetoothDevice device;
        String name;
        boolean paired;
        boolean advertisedService;

        Candidate(BluetoothDevice device) {
            this.device = device;
            name = device.getName();
        }

        boolean likelyCompanion() {
            return advertisedService || (name != null &&
                    name.toLowerCase(Locale.ROOT).contains("meshcore"));
        }
    }

    BluetoothTelemetry(Activity activity) {
        this.activity = activity;
    }

    void start(String key, boolean uk, Result completion) {
        if (mode != Mode.NONE) {
            completion.complete(null, null, null, "busy");
            return;
        }
        mode = Mode.TELEMETRY;
        result = completion;
        publicKey = key;
        ukrainian = uk;
        startWithPermissions();
    }

    void startObserver(boolean uk, ObserverListener listener) {
        if (mode != Mode.NONE) {
            listener.onClosed("busy");
            return;
        }
        mode = Mode.OBSERVER;
        observerListener = listener;
        observerKey = null;
        observerHadConnected = false;
        userStoppedObserver = false;
        observerReconnectAttempts = 0;
        lastObserverDevice = null;
        observerReconnectRunnable = null;
        ukrainian = uk;
        startWithPermissions();
    }

    void stopObserver() {
        if (mode == Mode.OBSERVER) {
            userStoppedObserver = true;
            lastObserverDevice = null;
            observerHadConnected = false;
            if (observerReconnectRunnable != null) {
                handler.removeCallbacks(observerReconnectRunnable);
                observerReconnectRunnable = null;
            }
            finish(null, null, null, null);
        }
    }

    boolean sendTracePing(String targetHexKey) {
        if (mode != Mode.OBSERVER || gatt == null || rx == null || observerKey == null) return false;
        if (targetHexKey == null || !targetHexKey.matches("[0-9a-fA-F]{2,64}")) return false;
        int targetByte = Integer.parseInt(targetHexKey.substring(0, 2), 16);
        int tag;
        do {
            tag = secureRandom.nextInt();
        } while (tag == 0 || pendingTraceTargets.containsKey(tag));
        while (pendingTraceTargets.size() >= 16) {
            Integer oldest = pendingTraceTargets.keySet().iterator().next();
            pendingTraceTargets.remove(oldest);
        }
        pendingTraceTargets.put(tag, targetHexKey.toUpperCase(Locale.ROOT));
        byte[] frame = new byte[]{
            0x24,
            (byte) (tag & 0xff), (byte) ((tag >> 8) & 0xff), (byte) ((tag >> 16) & 0xff), (byte) ((tag >> 24) & 0xff),
            0, 0, 0, 0,
            0x00,
            (byte) (targetByte & 0xff)
        };
        sendFrame(frame, 0);
        return true;
    }

    void sendPublicMessage(String text, ActionResult callback) {
        if (callback == null) return;
        if (mode != Mode.OBSERVER || gatt == null || rx == null || observerKey == null) {
            callback.complete(false, "not_connected", null);
            return;
        }
        if (pendingPublicSend != null) {
            callback.complete(false, "busy", null);
            return;
        }
        String trimmed = text == null ? "" : text.trim();
        byte[] msgBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        if (msgBytes.length == 0) {
            callback.complete(false, "empty", null);
            return;
        }
        if (msgBytes.length > 140) {
            callback.complete(false, "message_too_long", 140);
            return;
        }
        int maxFrameBytes = Math.max(0, mtu - 3);
        int maxMsgBytes = Math.min(140, Math.max(0, maxFrameBytes - 7));
        byte[] frame = new byte[7 + msgBytes.length];
        if (frame.length > maxFrameBytes) {
            callback.complete(false, "mtu_too_small", maxMsgBytes);
            return;
        }
        long ts = System.currentTimeMillis() / 1000L;
        frame[0] = 3; // CMD_SEND_CHANNEL_TXT_MSG
        frame[1] = 0; // TXT_TYPE_PLAIN
        frame[2] = 0; // channel_idx 0 (#Public)
        frame[3] = (byte) (ts & 0xff);
        frame[4] = (byte) ((ts >> 8) & 0xff);
        frame[5] = (byte) ((ts >> 16) & 0xff);
        frame[6] = (byte) ((ts >> 24) & 0xff);
        System.arraycopy(msgBytes, 0, frame, 7, msgBytes.length);
        pendingPublicSend = callback;
        pendingPublicSendTimeout = new Runnable() {
            @Override public void run() {
                completePendingPublicSend(false, "timeout", null);
            }
        };
        handler.postDelayed(pendingPublicSendTimeout, 6000L);
        sendFrame(frame, 0);
    }

    private void completePendingPublicSend(boolean ok, String error, Integer maxBytes) {
        if (pendingPublicSendTimeout != null) {
            handler.removeCallbacks(pendingPublicSendTimeout);
            pendingPublicSendTimeout = null;
        }
        ActionResult callback = pendingPublicSend;
        pendingPublicSend = null;
        if (callback != null) {
            callback.complete(ok, error, maxBytes);
        }
    }

    boolean sendSelfAdvert() {
        if (mode != Mode.OBSERVER || gatt == null || rx == null || observerKey == null) return false;
        sendFrame(new byte[]{7, 1}, 0);
        return true;
    }

    boolean requestObserverBattery() {
        if (mode != Mode.OBSERVER || gatt == null || rx == null || observerKey == null) return false;
        sendFrame(new byte[]{20}, 0);
        return true;
    }

    void startClaim(String code, String expectedKey, boolean uk, ClaimListener completion) {
        if (mode != Mode.NONE) {
            completion.complete(null, "busy");
            return;
        }
        mode = Mode.CLAIM;
        claimListener = completion;
        claimCode = code;
        expectedClaimKey = expectedKey != null && !expectedKey.isEmpty() ? expectedKey.toUpperCase(Locale.ROOT) : null;
        claimOriginalName = null;
        claimStage = ClaimStage.SELF_INFO;
        ukrainian = uk;
        startWithPermissions();
    }

    private void startWithPermissions() {
        if (Build.VERSION.SDK_INT < 23 ||
                !activity.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            fail("unsupported");
            return;
        }
        String[] permissions = Build.VERSION.SDK_INT >= 31
                ? new String[]{SCAN_PERMISSION, CONNECT_PERMISSION}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        for (String permission : permissions) {
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                activity.requestPermissions(permissions, PERMISSION_REQUEST);
                return;
            }
        }
        scan();
    }

    void permissionsResult(int[] grants) {
        if (mode == Mode.NONE) return;
        if (grants.length == 0) {
            fail("permission");
            return;
        }
        for (int grant : grants) {
            if (grant != PackageManager.PERMISSION_GRANTED) {
                fail("permission");
                return;
            }
        }
        scan();
    }

    private void scan() {
        try {
            BluetoothManager manager = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                fail("bluetooth_off");
                return;
            }
            devices.clear();
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice device : bonded) {
                    if (device.getType() != BluetoothDevice.DEVICE_TYPE_CLASSIC) {
                        candidate(device).paired = true;
                    }
                }
            }
            if (Build.VERSION.SDK_INT < 31 && Settings.Secure.getInt(
                    activity.getContentResolver(), Settings.Secure.LOCATION_MODE,
                    Settings.Secure.LOCATION_MODE_OFF) == Settings.Secure.LOCATION_MODE_OFF) {
                showDevices("location_off");
                return;
            }
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                showDevices("scan_failed");
                return;
            }
            scanCallback = newScanCallback();
            scanner.startScan(null,
                    new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    scanCallback);
            schedule(new Runnable() { @Override public void run() { showDevices("not_found"); } }, 8000);
        } catch (SecurityException error) {
            fail("permission");
        } catch (IllegalStateException error) {
            fail("bluetooth_off");
        }
    }

    private Candidate candidate(BluetoothDevice device) {
        String address = device.getAddress();
        Candidate entry = devices.get(address);
        if (entry == null) {
            entry = new Candidate(device);
            devices.put(address, entry);
        }
        return entry;
    }

    private ScanCallback newScanCallback() {
        return new ScanCallback() {
            @Override public void onScanResult(int callbackType, ScanResult scanResult) {
                ScanCallback source = this;
                handler.post(new Runnable() { @Override public void run() {
                    if (scanCallback != source) return;
                    try {
                        Candidate entry = candidate(scanResult.getDevice());
                        ScanRecord record = scanResult.getScanRecord();
                        if (record == null) return;
                        String name = record.getDeviceName();
                        if (name != null && !name.isEmpty()) entry.name = name;
                        List<ParcelUuid> services = record.getServiceUuids();
                        if (services != null && services.contains(new ParcelUuid(SERVICE))) {
                            entry.advertisedService = true;
                        }
                    } catch (SecurityException error) {
                        fail("permission");
                    }
                } });
            }

            @Override public void onScanFailed(int errorCode) {
                ScanCallback source = this;
                handler.post(new Runnable() { @Override public void run() {
                    if (scanCallback == source) showDevices("scan_failed");
                } });
            }
        };
    }

    private void showDevices(String emptyError) {
        if (timeout != null) handler.removeCallbacks(timeout);
        timeout = null;
        stopScan();
        if (devices.isEmpty()) {
            fail(emptyError);
            return;
        }
        List<Candidate> choices = new ArrayList<>(devices.values());
        Collections.sort(choices, new Comparator<Candidate>() {
            @Override public int compare(Candidate first, Candidate second) {
                int byCompanion = Boolean.compare(second.likelyCompanion(), first.likelyCompanion());
                return byCompanion != 0 ? byCompanion : Boolean.compare(second.paired, first.paired);
            }
        });
        String[] labels = new String[choices.size()];
        for (int i = 0; i < choices.size(); i++) {
            Candidate entry = choices.get(i);
            String name = entry.name == null ? (ukrainian ? "Без назви" : "Unnamed") : entry.name;
            String paired = entry.paired ? (ukrainian ? " · спарено" : " · paired") : "";
            labels[i] = name + paired + "\n" + entry.device.getAddress();
        }
        if (activity.isFinishing() || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) {
            fail("cancelled");
            return;
        }
        chooser = new AlertDialog.Builder(activity)
                .setTitle(ukrainian ? "Виберіть MeshCore Companion" : "Choose a MeshCore Companion")
                .setItems(labels, new DialogInterface.OnClickListener() { @Override public void onClick(DialogInterface dialog, int index) {
                    chooser = null;
                    connect(choices.get(index).device);
                } })
                .setNegativeButton(ukrainian ? "Скасувати" : "Cancel", new DialogInterface.OnClickListener() { @Override public void onClick(DialogInterface dialog, int which) { fail("cancelled"); } })
                .setOnCancelListener(new DialogInterface.OnCancelListener() { @Override public void onCancel(DialogInterface dialog) { fail("cancelled"); } })
                .show();
    }

    private void connect(BluetoothDevice device) {
        try {
            if (mode == Mode.OBSERVER && device != null) {
                lastObserverDevice = device;
            }
            if (closingGatt != null) {
                try { closingGatt.close(); } catch (SecurityException ignored) { }
                closingGatt = null;
            }
            mtu = 23;
            servicesDiscovered = false;
            mtuFallback = null;
            gatt = device.connectGatt(activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) fail("connection");
            else schedule(new Runnable() { @Override public void run() { fail("connection"); } }, 20000);
        } catch (SecurityException error) {
            fail("permission");
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt connection, int status, int state) {
            handler.post(new Runnable() { @Override public void run() {
                if (connection == closingGatt) {
                    if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                        closingGatt = null;
                        try { connection.close(); } catch (SecurityException ignored) { }
                    }
                    return;
                }
                if (connection != gatt) return;
                if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("connection");
                } else if (state == BluetoothProfile.STATE_CONNECTED) {
                    try {
                        if (!connection.requestMtu(185)) {
                            discover(connection);
                        } else {
                            if (mtuFallback != null) handler.removeCallbacks(mtuFallback);
                            mtuFallback = new Runnable() {
                                @Override public void run() {
                                    mtuFallback = null;
                                    if (connection == gatt && !servicesDiscovered) {
                                        discover(connection);
                                    }
                                }
                            };
                            handler.postDelayed(mtuFallback, 2500);
                        }
                    } catch (SecurityException error) {
                        fail("permission");
                    }
                }
            } });
        }

        @Override public void onMtuChanged(BluetoothGatt connection, int negotiated, int status) {
            handler.post(new Runnable() { @Override public void run() {
                if (mtuFallback != null) {
                    handler.removeCallbacks(mtuFallback);
                    mtuFallback = null;
                }
                if (connection != gatt) return;
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = negotiated;
                discover(connection);
            } });
        }

        @Override public void onServicesDiscovered(BluetoothGatt connection, int status) {
            handler.post(new Runnable() { @Override public void run() {
                if (connection != gatt) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("protocol");
                    return;
                }
                try {
                    BluetoothGattService service = connection.getService(SERVICE);
                    rx = service == null ? null : service.getCharacteristic(RX);
                    BluetoothGattCharacteristic tx = service == null ? null : service.getCharacteristic(TX);
                    BluetoothGattDescriptor descriptor = tx == null ? null : tx.getDescriptor(NOTIFICATIONS);
                    if (rx == null || descriptor == null) {
                        fail("not_companion");
                        return;
                    }
                    if (!connection.setCharacteristicNotification(tx, true)) {
                        fail("protocol");
                        return;
                    }
                    boolean notify = (tx.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                    byte[] enableValue = notify ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                    if (Build.VERSION.SDK_INT >= 33) {
                        if (connection.writeDescriptor(descriptor, enableValue) != BluetoothGatt.GATT_SUCCESS) {
                            fail("protocol");
                        }
                    } else {
                        descriptor.setValue(enableValue);
                        if (!connection.writeDescriptor(descriptor)) fail("protocol");
                    }
                } catch (SecurityException error) {
                    fail("permission");
                }
            } });
        }

        @Override public void onDescriptorWrite(BluetoothGatt connection, BluetoothGattDescriptor descriptor, int status) {
            handler.post(new Runnable() { @Override public void run() {
                if (connection != gatt || !NOTIFICATIONS.equals(descriptor.getUuid())) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    fail("protocol");
                    return;
                }
                if (mode == Mode.OBSERVER || mode == Mode.CLAIM) {
                    sendFrame(new byte[]{1, 0, 0, 0, 0, 0, 0, 0, 'C', 'M', 'M'}, 8000);
                    return;
                }
                protocol = new CompanionTelemetryProtocol(publicKey, new CompanionTelemetryProtocol.Link() {
                    @Override public void send(byte[] frame, long timeoutMs) {
                        extendTimeout(timeoutMs);
                        enqueueWrite(frame);
                    }

                    @Override public void extendTimeout(long timeoutMs) {
                        schedule(new Runnable() { @Override public void run() { if (protocol != null) protocol.timeout(); } }, timeoutMs);
                    }

                    @Override public void askPassword() {
                        showPasswordPrompt();
                    }

                    @Override public void finished(Integer voltageMv, Double temperatureC, CompanionTelemetryProtocol.WeatherReading weather, String error) {
                        finish(voltageMv, temperatureC, weather, error);
                    }
                });
                protocol.start();
            } });
        }

        @Override public void onCharacteristicWrite(BluetoothGatt connection, BluetoothGattCharacteristic characteristic, int status) {
            handler.post(new Runnable() { @Override public void run() {
                handler.removeCallbacks(writeWatchdog);
                if (connection != gatt || !RX.equals(characteristic.getUuid())) return;
                writing = false;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    completePendingPublicSend(false, "connection", null);
                    fail("connection");
                } else if (!writeQueue.isEmpty()) {
                    byte[] next = writeQueue.poll();
                    if (next != null) write(next);
                }
            } });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt connection, BluetoothGattCharacteristic characteristic, byte[] value) {
            dispatchIncomingFrame(connection, characteristic, value);
        }

        @Override public void onCharacteristicChanged(BluetoothGatt connection, BluetoothGattCharacteristic characteristic) {
            if (Build.VERSION.SDK_INT >= 33) return;
            dispatchIncomingFrame(connection, characteristic, characteristic.getValue());
        }

        private void dispatchIncomingFrame(BluetoothGatt connection, BluetoothGattCharacteristic characteristic, byte[] value) {
            if (value == null || !TX.equals(characteristic.getUuid())) return;
            byte[] frame = value.clone();
            handler.post(new Runnable() { @Override public void run() {
                if (connection != gatt) return;
                if (mode == Mode.TELEMETRY && protocol != null) {
                    protocol.receive(frame);
                } else if (mode == Mode.OBSERVER) {
                    handleObserverFrame(frame);
                } else if (mode == Mode.CLAIM) {
                    handleClaimFrame(frame);
                }
            } });
        }
    };

    private void enqueueWrite(byte[] frame) {
        if (writing) {
            if (writeQueue.size() < 32) writeQueue.addLast(frame);
        } else {
            write(frame);
        }
    }

    private void sendFrame(byte[] frame, long timeoutMs) {
        if (timeoutMs > 0) {
            schedule(new Runnable() { @Override public void run() { fail("timeout"); } }, timeoutMs);
        } else if (timeout != null) {
            handler.removeCallbacks(timeout);
            timeout = null;
        }
        enqueueWrite(frame);
    }

    private static String toHex(byte[] data, int offset, int end) {
        StringBuilder sb = new StringBuilder((end - offset) * 2);
        for (int i = offset; i < end; i++) {
            sb.append(String.format(Locale.ROOT, "%02X", data[i] & 0xff));
        }
        return sb.toString();
    }

    private void handleObserverFrame(byte[] frame) {
        if (frame.length == 0) return;
        int type = frame[0] & 0xff;
        if (claimStage == ClaimStage.RESTORE_NAME || claimStage == ClaimStage.RESTORE_ADVERT) {
            if (type == 1) {
                fail("name_restore_pending");
            } else if (type == 0 && claimStage == ClaimStage.RESTORE_NAME) {
                claimStage = ClaimStage.RESTORE_ADVERT;
                sendFrame(new byte[]{7, 1}, 4000);
            } else if (type == 0) {
                clearNameRecovery(observerKey);
                claimStage = ClaimStage.NONE;
                finishObserverHandshake();
            }
            return;
        }
        if (observerKey == null) {
            if (type == 5 && frame.length >= 36) {
                observerKey = toHex(frame, 4, 36);
                String recovery = activity.getSharedPreferences("ble_name_recovery", 0).getString(observerKey, null);
                String currentName = extractSelfInfoName(frame);
                if (recovery != null && currentName != null) {
                    int separator = recovery.indexOf('\n');
                    if (separator > 0) {
                        String originalName = recovery.substring(separator + 1);
                        if (currentName.equals(recovery.substring(0, separator))) {
                            claimStage = ClaimStage.RESTORE_NAME;
                            sendAdvertName(originalName, 4000);
                            return;
                        }
                        if (currentName.equals(originalName)) {
                            claimStage = ClaimStage.RESTORE_ADVERT;
                            sendFrame(new byte[]{7, 1}, 4000);
                            return;
                        }
                    }
                    clearNameRecovery(observerKey);
                }
                finishObserverHandshake();
            }
            return;
        }
        if (pendingPublicSend != null && (type == 0 || type == 6 || type == 1)) {
            if (type == 1) {
                completePendingPublicSend(false, "companion_rejected", null);
            } else {
                completePendingPublicSend(true, null, null);
            }
            return;
        }
        if (type == 12 && frame.length >= 3 && observerListener != null) {
            int voltageMv = (frame[1] & 0xff) | ((frame[2] & 0xff) << 8);
            if (voltageMv > 0) observerListener.onBattery(observerKey, voltageMv);
        } else if (type == 0x88 && frame.length >= 4 && observerListener != null) {
            double snr = ((byte) frame[1]) / 4.0;
            int rssi = (byte) frame[2];
            String rawHex = toHex(frame, 3, frame.length);
            observerListener.onPacket(observerKey, rssi, snr, rawHex);
        } else if (type == 0x89 && frame.length >= 13 && observerListener != null) {
            int pathLen = frame[2] & 0xff;
            int flags = frame[3] & 0xff;
            int respTag = (frame[4] & 0xff) | ((frame[5] & 0xff) << 8)
                    | ((frame[6] & 0xff) << 16) | ((frame[7] & 0xff) << 24);
            String matchedTarget = pendingTraceTargets.remove(respTag);
            if (matchedTarget != null && (flags & 0x03) == 0 && frame.length >= 12 + 2 * pathLen + 1) {
                double traceSnr = ((byte) frame[12 + 2 * pathLen]) / 4.0;
                observerListener.onTraceResult(observerKey, Integer.MIN_VALUE, traceSnr, matchedTarget);
            }
        }
    }

    private void finishObserverHandshake() {
        observerHadConnected = true;
        observerReconnectAttempts = 0;
        if (timeout != null) {
            handler.removeCallbacks(timeout);
            timeout = null;
        }
        if (observerListener != null) observerListener.onReady(observerKey);
        sendFrame(new byte[]{20}, 0);
    }

    private void sendAdvertName(String name, long timeoutMs) {
        byte[] bytes = name.getBytes(StandardCharsets.UTF_8);
        byte[] command = new byte[1 + bytes.length];
        command[0] = 8; // CMD_SET_ADVERT_NAME
        System.arraycopy(bytes, 0, command, 1, bytes.length);
        sendFrame(command, timeoutMs);
    }

    private void clearNameRecovery(String key) {
        activity.getSharedPreferences("ble_name_recovery", 0).edit().remove(key).apply();
    }

    private static String extractSelfInfoName(byte[] frame) {
        if (frame == null || frame.length <= 58) return null;
        int end = 58;
        while (end < frame.length && frame[end] != 0) end++;
        if (end <= 58) return null;
        String raw = new String(frame, 58, end - 58, StandardCharsets.UTF_8);
        if (raw.trim().isEmpty() || raw.indexOf('\uFFFD') >= 0 || raw.getBytes(StandardCharsets.UTF_8).length > 31) return null;
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) < 0x20) return null;
        }
        return raw;
    }

    private void handleClaimFrame(byte[] frame) {
        if (frame.length == 0) return;
        int type = frame[0] & 0xff;
        if (type == 5 && frame.length >= 36 && claimStage == ClaimStage.SELF_INFO && claimCode != null) {
            final String foundKey = toHex(frame, 4, 36);
            if (expectedClaimKey != null && !expectedClaimKey.equalsIgnoreCase(foundKey)) {
                fail("wrong_node");
                return;
            }
            observerKey = foundKey;
            claimOriginalName = extractSelfInfoName(frame);
            if (claimOriginalName == null || claimOriginalName.matches("(?i)^CMM-[A-F0-9]{16}$")) {
                fail("original_name_unavailable");
                return;
            }
            if (!activity.getSharedPreferences("ble_name_recovery", 0).edit()
                    .putString(observerKey, claimCode + "\n" + claimOriginalName).commit()) {
                fail("name_recovery_storage");
                return;
            }
            claimStage = ClaimStage.SET_NAME;
            final String codeToSend = claimCode;
            claimCode = null;
            sendAdvertName(codeToSend, 6000);
        } else if (type == 0) {
            if (claimStage == ClaimStage.SET_NAME) {
                claimStage = ClaimStage.SEND_ADVERT;
                sendFrame(new byte[]{7, 1}, 6000); // CMD_SEND_SELF_ADVERT
            } else if (claimStage == ClaimStage.SEND_ADVERT) {
                claimAdvertSent = true;
                claimStage = ClaimStage.WAIT_RESTORE;
                schedule(new Runnable() {
                    @Override public void run() {
                        if (mode != Mode.CLAIM || claimStage != ClaimStage.WAIT_RESTORE) return;
                        claimStage = ClaimStage.RESTORE_NAME;
                        sendAdvertName(claimOriginalName, 4000);
                    }
                }, 3000L);
            } else if (claimStage == ClaimStage.RESTORE_NAME) {
                claimStage = ClaimStage.RESTORE_ADVERT;
                sendFrame(new byte[]{7, 1}, 4000); // CMD_SEND_SELF_ADVERT
            } else if (claimStage == ClaimStage.RESTORE_ADVERT) {
                clearNameRecovery(observerKey);
                claimStage = ClaimStage.NONE;
                finish(null, null, null, null);
            }
        } else if (type == 1) {
            fail("protocol");
        }
    }

    private void discover(BluetoothGatt connection) {
        if (servicesDiscovered) return;
        servicesDiscovered = true;
        try {
            if (!connection.discoverServices()) fail("protocol");
        } catch (SecurityException error) {
            fail("permission");
        }
    }

    private void showPasswordPrompt() {
        if (activity.isFinishing() || (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed())) {
            fail("cancelled");
            return;
        }
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(ukrainian ? "Пароль ноди MeshCore" : "MeshCore node password");
        chooser = new AlertDialog.Builder(activity)
                .setTitle(ukrainian ? "Вхід до ноди MeshCore" : "MeshCore node login")
                .setMessage(ukrainian
                        ? "Нода не підтвердила гостьовий вхід. Введіть пароль, який використовуєте для цієї ноди в MeshCore."
                        : "The node did not confirm guest login. Enter the password you use for this node in MeshCore.")
                .setView(input)
                .setPositiveButton(ukrainian ? "Опитати ноду" : "Read node", null)
                .setNegativeButton(ukrainian ? "Скасувати" : "Cancel", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) { fail("cancelled"); }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override public void onCancel(DialogInterface dialog) { fail("cancelled"); }
                })
                .show();
        AlertDialog dialog = chooser;
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                byte[] password = input.getText().toString().getBytes(StandardCharsets.UTF_8);
                try {
                    if (password.length < 1 || password.length > 15) {
                        input.setError(ukrainian ? "Пароль має містити від 1 до 15 байтів." : "Enter a password of 1 to 15 bytes.");
                        return;
                    }
                    input.getText().clear();
                    chooser = null;
                    dialog.dismiss();
                    if (protocol != null) protocol.providePassword(password);
                } finally {
                    Arrays.fill(password, (byte) 0);
                }
            }
        });
    }

    private void write(byte[] frame) {
        if (gatt == null || rx == null) {
            fail("connection");
            return;
        }
        if (frame.length > mtu - 3) {
            if (mode == Mode.OBSERVER) {
                if (frame.length > 0 && frame[0] == 3) {
                    int maxMsgBytes = Math.min(140, Math.max(0, mtu - 10));
                    completePendingPublicSend(false, "mtu_too_small", maxMsgBytes);
                }
                // Skip oversized observer command instead of tearing down active BLE Observer link.
                if (!writeQueue.isEmpty()) {
                    byte[] next = writeQueue.poll();
                    if (next != null) write(next);
                }
                return;
            }
            fail("mtu");
            return;
        }
        try {
            int properties = rx.getProperties();
            int writeType = (properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            if (Build.VERSION.SDK_INT >= 33) {
                writing = gatt.writeCharacteristic(rx, frame, writeType) == BluetoothStatusCodes.SUCCESS;
            } else {
                rx.setWriteType(writeType);
                rx.setValue(frame);
                writing = gatt.writeCharacteristic(rx);
            }
            if (!writing) {
                fail("connection");
            } else {
                handler.removeCallbacks(writeWatchdog);
                handler.postDelayed(writeWatchdog, 5000);
            }
        } catch (SecurityException error) {
            fail("permission");
        }
    }

    private void schedule(Runnable next, long delay) {
        if (timeout != null) handler.removeCallbacks(timeout);
        timeout = next;
        handler.postDelayed(next, delay);
    }

    private void stopScan() {
        ScanCallback callback = scanCallback;
        scanCallback = null;
        if (scanner != null) {
            if (callback != null) {
                try { scanner.stopScan(callback); } catch (SecurityException | IllegalStateException ignored) { }
            }
            scanner = null;
        }
    }

    void cancel() {
        userStoppedObserver = true;
        lastObserverDevice = null;
        observerHadConnected = false;
        if (observerReconnectRunnable != null) {
            handler.removeCallbacks(observerReconnectRunnable);
            observerReconnectRunnable = null;
        }
        if (mode != Mode.NONE) fail("cancelled");
    }

    private void fail(String error) {
        if (mode == Mode.OBSERVER && ("connection".equals(error) || "timeout".equals(error))
                && tryScheduleObserverReconnect()) {
            return;
        }
        if (mode == Mode.CLAIM && claimAdvertSent) {
            finish(null, null, null, "name_restore_pending");
            return;
        }
        finish(null, null, null, error);
    }

    private void closeActiveGattAsync() {
        final BluetoothGatt connection = gatt;
        gatt = null;
        if (connection != null) {
            if (closingGatt != null && closingGatt != connection) {
                try { closingGatt.close(); } catch (SecurityException ignored) { }
            }
            closingGatt = connection;
            try {
                connection.disconnect();
            } catch (SecurityException ignored) {
                try { connection.close(); } catch (SecurityException ignored2) { }
                if (closingGatt == connection) closingGatt = null;
            }
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (closingGatt == connection) {
                        closingGatt = null;
                        try { connection.close(); } catch (SecurityException ignored) { }
                    }
                }
            }, 600);
        }
        rx = null;
        protocol = null;
        writing = false;
        writeQueue.clear();
    }

    private boolean tryScheduleObserverReconnect() {
        if (mode != Mode.OBSERVER || userStoppedObserver || !observerHadConnected
                || lastObserverDevice == null || observerReconnectAttempts >= MAX_OBSERVER_RECONNECTS) {
            return false;
        }
        if (observerReconnectRunnable != null) {
            return true;
        }
        if (timeout != null) {
            handler.removeCallbacks(timeout);
            timeout = null;
        }
        if (mtuFallback != null) {
            handler.removeCallbacks(mtuFallback);
            mtuFallback = null;
        }
        handler.removeCallbacks(writeWatchdog);
        servicesDiscovered = false;
        observerKey = null;
        claimStage = ClaimStage.NONE;
        pendingTraceTargets.clear();
        completePendingPublicSend(false, "connection", null);
        closeActiveGattAsync();

        observerReconnectAttempts++;
        long delayMs = RECONNECT_BACKOFF_MS[Math.min(observerReconnectAttempts - 1, RECONNECT_BACKOFF_MS.length - 1)];
        if (observerListener != null) {
            observerListener.onReconnecting(observerReconnectAttempts, MAX_OBSERVER_RECONNECTS);
        }
        final BluetoothDevice targetDevice = lastObserverDevice;
        observerReconnectRunnable = new Runnable() {
            @Override public void run() {
                observerReconnectRunnable = null;
                if (mode == Mode.OBSERVER && !userStoppedObserver && targetDevice != null) {
                    connect(targetDevice);
                }
            }
        };
        handler.postDelayed(observerReconnectRunnable, delayMs);
        return true;
    }

    private void finish(Integer voltageMv, Double temperatureC, CompanionTelemetryProtocol.WeatherReading weather, String error) {
        Mode finishedMode = mode;
        mode = Mode.NONE;
        claimStage = ClaimStage.NONE;
        Result completion = result;
        result = null;
        ObserverListener obs = observerListener;
        observerListener = null;
        ClaimListener claim = claimListener;
        claimListener = null;
        String claimedKey = observerKey;
        observerKey = null;
        claimCode = null;
        expectedClaimKey = null;
        claimOriginalName = null;
        claimAdvertSent = false;
        pendingTraceTargets.clear();
        completePendingPublicSend(false, "connection", null);
        servicesDiscovered = false;
        mtuFallback = null;
        observerReconnectRunnable = null;
        observerReconnectAttempts = 0;
        observerHadConnected = false;
        lastObserverDevice = null;
        handler.removeCallbacksAndMessages(null);
        timeout = null;
        stopScan();
        if (chooser != null) {
            try { chooser.dismiss(); } catch (Exception ignored) { }
            chooser = null;
        }
        closeActiveGattAsync();
        if (finishedMode == Mode.TELEMETRY && completion != null) {
            completion.complete(voltageMv, temperatureC, weather, error);
        } else if (finishedMode == Mode.OBSERVER && obs != null) {
            obs.onClosed(error);
        } else if (finishedMode == Mode.CLAIM && claim != null) {
            claim.complete(error == null || "name_restore_pending".equals(error) ? claimedKey : null, error);
        }
    }
}
