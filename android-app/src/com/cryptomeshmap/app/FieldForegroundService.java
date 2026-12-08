package com.cryptomeshmap.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class FieldForegroundService extends Service {
    static final String ACTION_SYNC = "com.cryptomeshmap.app.action.FIELD_SYNC";
    static final String ACTION_STOP_ALL = "com.cryptomeshmap.app.action.FIELD_STOP_ALL";

    static final String EXTRA_BLE_ACTIVE = "bleActive";
    static final String EXTRA_BLE_RECONNECTING = "bleReconnecting";
    static final String EXTRA_GPS_ACTIVE = "gpsActive";
    static final String EXTRA_UKRAINIAN = "ukrainian";
    static final String EXTRA_OBSERVER_KEY = "observerKey";
    static final String EXTRA_RX_COUNT = "rxCount";
    static final String EXTRA_VOLTAGE_MV = "voltageMv";
    static final String EXTRA_WARDRIVE_POINTS = "wardrivePoints";

    private static final String CHANNEL_ID = "cmm_field_session";
    private static final int NOTIF_ID = 2001;
    private static final long WAKE_LOCK_TIMEOUT_MS = 4L * 60L * 60L * 1000L;
    private static final long NOTIF_THROTTLE_MS = 3000L;

    interface FieldCallback {
        void onNativeLocation(double lat, double lng, float accuracyM, long timeMs);
        void onNativeGpsError(String code);
        void onStopRequested();
    }

    private static volatile FieldCallback activeCallback;

    static void setCallback(FieldCallback callback) {
        activeCallback = callback;
    }

    static void startCompat(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            Api26Helper.startForegroundService(context, intent);
        } else {
            context.startService(intent);
        }
    }

    private static final class Api26Helper {
        static void startForegroundService(Context context, Intent intent) {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent);
            }
        }

        static void ensureLowChannel(NotificationManager nm, String id, String name) {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = new NotificationChannel(id, name, NotificationManager.IMPORTANCE_LOW);
                channel.setShowBadge(false);
                nm.createNotificationChannel(channel);
            }
        }

        static Notification.Builder createBuilder(Context context, String channelId) {
            if (Build.VERSION.SDK_INT >= 26) {
                return new Notification.Builder(context, channelId);
            }
            return new Notification.Builder(context);
        }
    }

    private static final class Api29Helper {
        static int connectedDeviceType() {
            return Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE : 0;
        }

        static int locationType() {
            return Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION : 0;
        }

        static void startForegroundWithType(Service service, int id, Notification notification, int type) {
            if (Build.VERSION.SDK_INT >= 29 && type != 0) {
                service.startForeground(id, notification, type);
            } else {
                service.startForeground(id, notification);
            }
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private LocationManager locationManager;
    private LocationListener gpsListener;
    private LocationListener networkListener;

    private boolean bleActive = false;
    private boolean bleReconnecting = false;
    private boolean gpsActive = false;
    private boolean ukrainian = true;
    private String observerKey = "";
    private int rxCount = 0;
    private int voltageMv = -1;
    private int wardrivePoints = 0;
    private int lastAccuracyM = -1;
    private long lastGpsFixMs = 0L;
    private boolean inForeground = false;
    private int activeFgsType = 0;
    private long lastNotificationUpdateMs = 0L;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP_ALL.equals(action)) {
            stopTrackingAndRelease();
            inForeground = false;
            activeFgsType = 0;
            stopForeground(true);
            stopSelf();
            final FieldCallback cb = activeCallback;
            if (cb != null) {
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        cb.onStopRequested();
                    }
                });
            }
            return START_NOT_STICKY;
        }

        if (intent != null) {
            bleActive = intent.getBooleanExtra(EXTRA_BLE_ACTIVE, false);
            bleReconnecting = intent.getBooleanExtra(EXTRA_BLE_RECONNECTING, false);
            gpsActive = intent.getBooleanExtra(EXTRA_GPS_ACTIVE, false);
            ukrainian = intent.getBooleanExtra(EXTRA_UKRAINIAN, true);
            String key = intent.getStringExtra(EXTRA_OBSERVER_KEY);
            observerKey = key == null ? "" : key;
            rxCount = Math.max(0, intent.getIntExtra(EXTRA_RX_COUNT, 0));
            voltageMv = intent.getIntExtra(EXTRA_VOLTAGE_MV, -1);
            wardrivePoints = Math.max(0, intent.getIntExtra(EXTRA_WARDRIVE_POINTS, 0));
        }

        if (!bleActive && !gpsActive) {
            stopTrackingAndRelease();
            inForeground = false;
            activeFgsType = 0;
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean hasBlePerm = Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED;
        boolean hasLocPerm = Build.VERSION.SDK_INT < 23 ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;

        int desiredFgsType = 0;
        if (Build.VERSION.SDK_INT >= 29) {
            if (bleActive && hasBlePerm) desiredFgsType |= Api29Helper.connectedDeviceType();
            if (gpsActive && hasLocPerm) desiredFgsType |= Api29Helper.locationType();
        }

        if (Build.VERSION.SDK_INT >= 34 && desiredFgsType == 0) {
            if (gpsActive && !hasLocPerm) {
                notifyGpsError("permission");
            }
            stopTrackingAndRelease();
            inForeground = false;
            activeFgsType = 0;
            stopSelf();
            return START_NOT_STICKY;
        }

        ensureWakeLock();
        if (gpsActive && hasLocPerm) {
            ensureLocationUpdates();
        } else {
            stopLocationUpdates();
            if (gpsActive && !hasLocPerm) {
                notifyGpsError("permission");
            }
        }

        updateNotification(desiredFgsType, !inForeground || desiredFgsType != activeFgsType);
        return START_NOT_STICKY;
    }

    private void ensureWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CryptoMeshMap:FieldSession");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void ensureLocationUpdates() {
        if (gpsListener != null || networkListener != null) return;
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) {
                notifyGpsError("provider_disabled");
                return;
            }
            boolean gpsEnabled = false;
            boolean netEnabled = false;
            try { gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER); } catch (Exception ignored) { }
            try { netEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER); } catch (Exception ignored) { }
            if (!gpsEnabled && !netEnabled) {
                notifyGpsError("provider_disabled");
                return;
            }
            if (gpsEnabled) {
                gpsListener = new FieldLocationListener(true);
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 2000L, 2.0f, gpsListener, Looper.getMainLooper()
                );
            }
            if (netEnabled) {
                networkListener = new FieldLocationListener(false);
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 5000L, 10.0f, networkListener, Looper.getMainLooper()
                );
            }
        } catch (SecurityException err) {
            stopLocationUpdates();
            notifyGpsError("permission");
        } catch (Exception err) {
            stopLocationUpdates();
            notifyGpsError("unavailable");
        }
    }

    private void stopLocationUpdates() {
        if (locationManager != null) {
            if (gpsListener != null) {
                try { locationManager.removeUpdates(gpsListener); } catch (SecurityException ignored) { }
                gpsListener = null;
            }
            if (networkListener != null) {
                try { locationManager.removeUpdates(networkListener); } catch (SecurityException ignored) { }
                networkListener = null;
            }
        }
        lastAccuracyM = -1;
        lastGpsFixMs = 0L;
    }

    private void stopTrackingAndRelease() {
        stopLocationUpdates();
        releaseWakeLock();
    }

    private final class FieldLocationListener implements LocationListener {
        private final boolean fromGps;

        FieldLocationListener(boolean fromGps) {
            this.fromGps = fromGps;
        }

        @Override
        public void onLocationChanged(Location location) {
            if (location == null) return;
            long nowElapsed = SystemClock.elapsedRealtime();
            if (fromGps) {
                lastGpsFixMs = nowElapsed;
            } else if (lastGpsFixMs > 0L && nowElapsed - lastGpsFixMs < 15000L) {
                return;
            }
            final double lat = location.getLatitude();
            final double lng = location.getLongitude();
            final float accuracyM = location.hasAccuracy() ? location.getAccuracy() : -1.0f;
            final long timeMs = location.getTime() > 0L ? location.getTime() : System.currentTimeMillis();
            if (accuracyM >= 0.0f) {
                lastAccuracyM = Math.round(accuracyM);
            }
            final FieldCallback cb = activeCallback;
            if (cb != null) {
                mainHandler.post(new Runnable() {
                    @Override public void run() {
                        cb.onNativeLocation(lat, lng, accuracyM, timeMs);
                    }
                });
            }
            if (inForeground) {
                updateNotification(activeFgsType, false);
            }
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) { }
        @Override public void onProviderEnabled(String provider) { }
        @Override public void onProviderDisabled(String provider) { }
    }

    private void notifyGpsError(final String code) {
        final FieldCallback cb = activeCallback;
        if (cb != null) {
            mainHandler.post(new Runnable() {
                @Override public void run() {
                    cb.onNativeGpsError(code);
                }
            });
        }
    }

    private String buildSummaryText() {
        List<String> parts = new ArrayList<>();
        if (bleActive) {
            if (bleReconnecting) {
                parts.add(ukrainian ? "BLE перепідключення..." : "BLE reconnecting...");
            } else {
                String shortKey = observerKey.length() >= 6 ? observerKey.substring(0, 6) : observerKey;
                parts.add(shortKey.isEmpty() ? "BLE" : ("BLE " + shortKey));
            }
            parts.add("RX: " + rxCount);
            if (voltageMv > 0) {
                parts.add(String.format(Locale.US, "%.2fV", voltageMv / 1000.0));
            }
        }
        if (gpsActive) {
            String gpsPart = "GPS";
            if (lastAccuracyM >= 0) {
                gpsPart += " ±" + lastAccuracyM + (ukrainian ? "м" : "m");
            }
            if (wardrivePoints > 0) {
                gpsPart += " · " + wardrivePoints + (ukrainian ? " точ." : " pts");
            }
            parts.add(gpsPart);
        }
        if (parts.isEmpty()) {
            return ukrainian ? "Польовий режим активний" : "Field session active";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(" · ");
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private void updateNotification(int desiredFgsType, boolean forceStartForeground) {
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!forceStartForeground && nowElapsed - lastNotificationUpdateMs < NOTIF_THROTTLE_MS) {
            return;
        }
        lastNotificationUpdateMs = nowElapsed;

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            Api26Helper.ensureLowChannel(
                nm,
                CHANNEL_ID,
                ukrainian ? "Польовий режим BLE / GPS" : "Field BLE / GPS Session"
            );
        }

        int piFlags = Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopIntent = new Intent(this, FieldForegroundService.class);
        stopIntent.setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags);

        String stopLabel = ukrainian ? "Стоп" : "Stop";
        String summary = buildSummaryText();

        Notification.Builder builder = Api26Helper.createBuilder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mesh)
                .setContentTitle("Crypto Mesh Map")
                .setContentText(summary)
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(0, stopLabel, stopPi).build());
        if (Build.VERSION.SDK_INT >= 21) {
            builder.setColor(Color.parseColor("#10b981"));
        }

        Notification notification = builder.build();
        if (forceStartForeground) {
            Api29Helper.startForegroundWithType(this, NOTIF_ID, notification, desiredFgsType);
            inForeground = true;
            activeFgsType = desiredFgsType;
        } else if (nm != null) {
            nm.notify(NOTIF_ID, notification);
        }
    }

    @Override
    public void onDestroy() {
        stopTrackingAndRelease();
        inForeground = false;
        activeFgsType = 0;
        super.onDestroy();
    }
}
