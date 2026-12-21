package com.cryptomeshmap.app;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Html;
import android.util.Base64;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.WebChromeClient;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import org.json.JSONObject;
import org.json.JSONException;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int STARTUP_PERMISSION_REQUEST = 101;
    private static final int GEO_PERMISSION_REQUEST = 103;
    private static final int EXPORT_CSV_REQUEST = 104;
    private static final int FIELD_GPS_PERMISSION_REQUEST = 105;
    private static final int EXPORT_PNG_REQUEST = 106;

    private FrameLayout rootLayout;
    private WebView webView;
    private BluetoothTelemetry bluetoothTelemetry;
    private WebMessagePort blePort;
    private String bleRequestId;
    private String offlineHtml;
    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeoCallback;
    private byte[] pendingCsvBytes;
    private String pendingCsvRequestId;
    private byte[] pendingPngBytes;
    private String pendingPngRequestId;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int backRequestSeq = 0;
    private String pendingBackId = null;
    private Runnable pendingBackFallback = null;
    private int notificationCounter = 0;
    private boolean bleFieldActive = false;
    private boolean bleFieldReconnecting = false;
    private boolean gpsFieldActive = false;
    private boolean fieldUkrainian = true;
    private String fieldObserverKey = "";
    private int fieldRxCount = 0;
    private int fieldVoltageMv = -1;
    private int fieldWardrivePoints = 0;
    private static final Uri SITE_ORIGIN = Uri.parse("https://cryptomeshmap.com");

    private static final String OFFLINE_HTML =
        "<!DOCTYPE html><html><head><meta charset='utf-8'>" +
        "<meta name='viewport' content='width=device-width,initial-scale=1'>" +
        "<style>" +
        "body{margin:0;background:#090d16;color:#f1f5f9;font-family:sans-serif;display:flex;align-items:center;justify-content:center;height:100vh;text-align:center;padding:24px;box-sizing:border-box}" +
        ".card{max-width:420px;background:#0f172a;border:1px solid #1e293b;border-radius:16px;padding:28px;box-shadow:0 10px 30px rgba(0,0,0,0.5)}" +
        "h2{margin:0 0 10px;color:#34d399;font-size:20px}" +
        "p{color:#cbd5e1;font-size:13px;line-height:1.5;margin-bottom:14px}" +
        "a{display:block;text-decoration:none;background:#10b981;color:#022c22;border:none;padding:12px 24px;border-radius:10px;font-weight:bold;font-size:14px;cursor:pointer;margin-top:16px}" +
        "</style></head><body><div class='card'>" +
        "<h2>📡 Crypto Mesh Map</h2>" +
        "<p>Немає з'єднання з сервером cryptomeshmap.com. Перевірте Інтернет (Wi-Fi / LTE) та спробуйте знову.</p>" +
        "<p>Cannot reach cryptomeshmap.com. Check your Wi-Fi / LTE connection and try again.</p>" +
        "<p>Версія APK / APK version: __APP_VERSION__</p>" +
        "<a href='__APP_URL__'>Повторити підключення / Retry</a>" +
        "</div></body></html>";

    private static final class Api28PackageHelper {
        @SuppressWarnings("deprecation")
        static int versionCode(PackageInfo info) {
            if (Build.VERSION.SDK_INT >= 28) {
                long code = info.getLongVersionCode();
                return code > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) code;
            }
            return info.versionCode;
        }
    }

    private String installedVersion() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return version == null ? "" : version;
        } catch (PackageManager.NameNotFoundException ignored) {
            return "";
        }
    }

    private int installedVersionCode() {
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Api28PackageHelper.versionCode(info);
        } catch (PackageManager.NameNotFoundException ignored) {
            return 0;
        }
    }

    private static String resolveStartUrl(Intent intent, String fallbackUrl) {
        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            String data = intent.getDataString();
            if (isSiteUrl(data)) return data;
        }
        return fallbackUrl;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final String version = installedVersion();
        final String appUrl = SITE_ORIGIN.buildUpon()
            .appendPath("")
            .appendQueryParameter("platform", "android")
            .appendQueryParameter("v", version)
            .build()
            .toString();
        final String startUrl = resolveStartUrl(getIntent(), appUrl);
        offlineHtml = OFFLINE_HTML
            .replace("__APP_VERSION__", version.isEmpty() ? "—" : Html.escapeHtml(version))
            .replace("__APP_URL__", Html.escapeHtml(appUrl));

        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        if (Build.VERSION.SDK_INT >= 21) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            window.setStatusBarColor(Color.parseColor("#090d16"));
            window.setNavigationBarColor(Color.parseColor("#0d1322"));
        }

        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, STARTUP_PERMISSION_REQUEST);
                }
            } catch (Exception ignored) {
                // Ignore on devices without notification permission support
            }
        }

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(Color.parseColor("#090d16"));
        rootLayout.setFitsSystemWindows(true);

        if (Build.VERSION.SDK_INT >= 23 && getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) {
            bluetoothTelemetry = new BluetoothTelemetry(this);
        }
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#090d16"));
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(false);
        settings.setGeolocationEnabled(true);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 21) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        }
        if (!version.isEmpty()) {
            settings.setUserAgentString(settings.getUserAgentString() + " CryptoMeshMapAndroid/" + version);
        }

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) {
            cookieManager.setAcceptThirdPartyCookies(webView, false);
        }

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (!isSiteUrl(origin)) {
                    callback.invoke(origin, false, false);
                    return;
                }
                if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                    if (pendingGeoCallback != null && pendingGeoOrigin != null) {
                        pendingGeoCallback.invoke(pendingGeoOrigin, false, false);
                    }
                    pendingGeoOrigin = origin;
                    pendingGeoCallback = callback;
                    requestPermissions(
                        new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
                        GEO_PERMISSION_REQUEST
                    );
                    return;
                }
                callback.invoke(origin, true, false);
            }
        });

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                openExternalSafeUrl(url);
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (Build.VERSION.SDK_INT >= 24 && !request.isForMainFrame()) return false;
                return handleNavigationUrl(request.getUrl() == null ? null : request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleNavigationUrl(url);
            }

            private boolean handleNavigationUrl(String url) {
                if (url == null) return false;
                if (isSiteUrl(url)) {
                    String path = Uri.parse(url).getPath();
                    if (path != null && (path.endsWith(".apk") || path.startsWith("/api/auth/social/continue/"))) {
                        openExternalSafeUrl(url);
                        return true;
                    }
                    return false;
                }
                openExternalSafeUrl(url);
                return true;
            }

            @Override
            public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
                closeBleBridge();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (Build.VERSION.SDK_INT >= 23 && isSiteUrl(url) && url.equals(view.getUrl())) {
                    openBleBridge(view);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (Build.VERSION.SDK_INT >= 23 && request != null && request.isForMainFrame()) {
                    String failingUrl = request.getUrl() == null ? null : request.getUrl().toString();
                    if (isSiteUrl(failingUrl)) {
                        view.loadDataWithBaseURL(null, offlineHtml, "text/html", "UTF-8", null);
                    }
                }
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                if (Build.VERSION.SDK_INT < 23 && isSiteUrl(failingUrl) && failingUrl.equals(view.getUrl())) {
                    view.loadDataWithBaseURL(null, offlineHtml, "text/html", "UTF-8", null);
                }
            }
        });

        rootLayout.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));
        setContentView(rootLayout);

        FieldForegroundService.setCallback(new FieldForegroundService.FieldCallback() {
            @Override public void onNativeLocation(double lat, double lng, float accuracyM, long timeMs) {
                postNativeLocation(lat, lng, accuracyM, timeMs);
            }

            @Override public void onNativeGpsError(String code) {
                postNativeGpsError(code);
            }

            @Override public void onStopRequested() {
                handleFieldServiceStopRequested();
            }
        });

        webView.loadUrl(startUrl);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String nextUrl = resolveStartUrl(intent, null);
        if (nextUrl != null && webView != null) {
            webView.loadUrl(nextUrl);
        }
    }

    private void openExternalSafeUrl(String url) {
        if (url == null) return;
        Uri uri = Uri.parse(url);
        String scheme = uri.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme) && !"mailto".equalsIgnoreCase(scheme)) {
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, uri);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            startActivity(intent);
        } catch (Exception ignored) {
        }
    }

    private static boolean isSiteUrl(String url) {
        if (url == null) return false;
        Uri uri = Uri.parse(url);
        return "https".equals(uri.getScheme()) && "cryptomeshmap.com".equals(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443) && uri.getUserInfo() == null;
    }

    private void openBleBridge(WebView view) {
        if (blePort != null) return;
        final boolean hasBle = bluetoothTelemetry != null && getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
        WebMessagePort[] channel = view.createWebMessageChannel();
        blePort = channel[0];
        blePort.setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort port, WebMessage message) {
                if (port != blePort || !isSiteUrl(view.getUrl())) return;
                try {
                    JSONObject request = new JSONObject(message.getData());
                    String action = request.optString("action");
                    String id = request.optString("id");
                    if ("notify".equals(action)) {
                        showLocalNotification(request.optString("title"), request.optString("body"));
                        return;
                    }
                    if ("back_result".equals(action)) {
                        if (id.equals(pendingBackId)) {
                            pendingBackId = null;
                            if (pendingBackFallback != null) {
                                uiHandler.removeCallbacks(pendingBackFallback);
                                pendingBackFallback = null;
                            }
                            if (!request.optBoolean("handled", false)) {
                                performDefaultBack();
                            }
                        }
                        return;
                    }
                    if ("export_csv".equals(action)) {
                        if (!id.matches("[0-9]{1,12}")) return;
                        String csv = request.optString("csv", "");
                        String filename = request.optString("filename", "wardrive.csv").replaceAll("[^A-Za-z0-9._-]", "_");
                        if (filename.isEmpty()) filename = "wardrive.csv";
                        if (pendingCsvBytes != null) {
                            sendActionResult(port, id, false, "busy");
                            return;
                        }
                        pendingCsvBytes = csv.getBytes(StandardCharsets.UTF_8);
                        pendingCsvRequestId = id;
                        try {
                            Intent saveIntent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            saveIntent.addCategory(Intent.CATEGORY_OPENABLE);
                            saveIntent.setType("text/csv");
                            saveIntent.putExtra(Intent.EXTRA_TITLE, filename);
                            startActivityForResult(saveIntent, EXPORT_CSV_REQUEST);
                        } catch (Exception err) {
                            pendingCsvBytes = null;
                            pendingCsvRequestId = null;
                            sendActionResult(port, id, false, "unsupported");
                        }
                        return;
                    }
                    if ("export_png".equals(action)) {
                        if (!id.matches("[0-9]{1,12}")) return;
                        String base64 = request.optString("base64", "");
                        if (base64.isEmpty() || base64.length() > 6_000_000) {
                            sendActionResult(port, id, false, "invalid_image");
                            return;
                        }
                        String filename = request.optString("filename", "cryptomeshmap-los.png").replaceAll("[^A-Za-z0-9._-]", "_");
                        if (filename.isEmpty()) filename = "cryptomeshmap-los.png";
                        if (!filename.toLowerCase(java.util.Locale.US).endsWith(".png")) {
                            filename = filename + ".png";
                        }
                        if (pendingPngBytes != null) {
                            sendActionResult(port, id, false, "busy");
                            return;
                        }
                        byte[] decoded;
                        try {
                            decoded = Base64.decode(base64, Base64.DEFAULT);
                        } catch (IllegalArgumentException err) {
                            sendActionResult(port, id, false, "invalid_image");
                            return;
                        }
                        if (decoded == null || decoded.length == 0) {
                            sendActionResult(port, id, false, "invalid_image");
                            return;
                        }
                        pendingPngBytes = decoded;
                        pendingPngRequestId = id;
                        try {
                            Intent saveIntent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                            saveIntent.addCategory(Intent.CATEGORY_OPENABLE);
                            saveIntent.setType("image/png");
                            saveIntent.putExtra(Intent.EXTRA_TITLE, filename);
                            startActivityForResult(saveIntent, EXPORT_PNG_REQUEST);
                        } catch (Exception err) {
                            pendingPngBytes = null;
                            pendingPngRequestId = null;
                            sendActionResult(port, id, false, "unsupported");
                        }
                        return;
                    }
                    if ("field_gps_start".equals(action)) {
                        fieldUkrainian = "uk".equals(request.optString("language"));
                        if (hasLocationPermission()) {
                            gpsFieldActive = true;
                            syncFieldService();
                        } else {
                            requestPermissions(
                                new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION},
                                FIELD_GPS_PERMISSION_REQUEST
                            );
                        }
                        return;
                    }
                    if ("field_gps_stop".equals(action)) {
                        gpsFieldActive = false;
                        syncFieldService();
                        return;
                    }
                    if ("field_status".equals(action)) {
                        if (request.has("rxCount")) {
                            fieldRxCount = Math.max(0, request.optInt("rxCount", fieldRxCount));
                        }
                        if (request.has("wardrivePoints")) {
                            fieldWardrivePoints = Math.max(0, request.optInt("wardrivePoints", fieldWardrivePoints));
                        }
                        if (request.has("voltageMv")) {
                            fieldVoltageMv = request.optInt("voltageMv", -1);
                        }
                        if (bleFieldActive || gpsFieldActive) {
                            syncFieldService();
                        }
                        return;
                    }
                    if ("keep_screen_on".equals(action)) {
                        boolean enabled = request.optBoolean("enabled", false);
                        if (enabled) {
                            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        } else {
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        }
                        return;
                    }
                    if ("open_battery_settings".equals(action)) {
                        openBatterySettingsScreen();
                        return;
                    }
                    if (!hasBle) {
                        if (id.matches("[0-9]{1,12}")) {
                            if ("claim".equals(action)) sendClaimResult(port, id, null, "unsupported");
                            else if ("read".equals(action)) sendBleResult(port, id, null, null, null, "unsupported");
                            else sendActionResult(port, id, false, "unsupported");
                        } else if ("observer_start".equals(action)) {
                            postBleEvent(port, "observer_closed", null, 0, 0.0, null, "unsupported");
                        }
                        return;
                    }
                    if ("observer_stop".equals(action)) {
                        bluetoothTelemetry.stopObserver();
                        return;
                    }
                    if ("trace_ping".equals(action)) {
                        String targetKey = request.optString("targetKey");
                        if (targetKey.isEmpty()) targetKey = request.optString("targetPrefix");
                        boolean ok = bluetoothTelemetry.sendTracePing(targetKey);
                        if (!id.isEmpty()) sendActionResult(port, id, ok, ok ? null : "send_failed");
                        return;
                    }
                    if ("send_public".equals(action)) {
                        if (id.isEmpty()) return;
                        bluetoothTelemetry.sendPublicMessage(request.optString("text"), new BluetoothTelemetry.ActionResult() {
                            @Override public void complete(boolean ok, String error, Integer maxBytes) {
                                if (port == blePort) {
                                    sendActionResult(port, id, ok, error, maxBytes);
                                }
                            }
                        });
                        return;
                    }
                    if ("send_advert".equals(action)) {
                        boolean ok = bluetoothTelemetry.sendSelfAdvert();
                        if (!id.isEmpty()) sendActionResult(port, id, ok, ok ? null : "send_failed");
                        return;
                    }
                    if ("get_battery".equals(action)) {
                        bluetoothTelemetry.requestObserverBattery();
                        return;
                    }
                    if ("observer_start".equals(action)) {
                        final boolean uk = "uk".equals(request.optString("language"));
                        fieldUkrainian = uk;
                        fieldRxCount = 0;
                        fieldVoltageMv = -1;
                        bluetoothTelemetry.startObserver(uk, new BluetoothTelemetry.ObserverListener() {
                            @Override public void onReady(String observerKey) {
                                bleFieldActive = true;
                                bleFieldReconnecting = false;
                                fieldObserverKey = observerKey == null ? "" : observerKey;
                                syncFieldService();
                                postBleEvent(port, "observer_ready", observerKey, 0, 0.0, null, null);
                            }
                            @Override public void onReconnecting(int attempt, int maxAttempts) {
                                bleFieldActive = true;
                                bleFieldReconnecting = true;
                                syncFieldService();
                                postReconnectEvent(port, attempt, maxAttempts);
                            }
                            @Override public void onPacket(String observerKey, int rssi, double snr, String rawHex) {
                                fieldRxCount++;
                                postBleEvent(port, "observer_packet", observerKey, rssi, snr, rawHex, null);
                            }
                            @Override public void onTraceResult(String observerKey, int rssi, double snr, String targetKey) {
                                postTraceEvent(port, observerKey, rssi, snr, targetKey);
                            }
                            @Override public void onBattery(String observerKey, int voltageMv) {
                                fieldVoltageMv = voltageMv;
                                if (bleFieldActive) syncFieldService();
                                postBleEvent(port, "observer_battery", observerKey, voltageMv, 0.0, null, null);
                            }
                            @Override public void onClosed(String error) {
                                bleFieldActive = false;
                                bleFieldReconnecting = false;
                                fieldObserverKey = "";
                                fieldVoltageMv = -1;
                                syncFieldService();
                                postBleEvent(port, "observer_closed", null, 0, 0.0, null, error);
                            }
                        });
                        return;
                    }
                    if (!id.matches("[0-9]{1,12}")) return;
                    if ("cancel".equals(action)) {
                        if (id.equals(bleRequestId)) bluetoothTelemetry.cancel();
                        return;
                    }
                    if ("claim".equals(action)) {
                        String code = request.optString("code");
                        if (!code.matches("CMM-[A-Za-z0-9]{4,16}")) {
                            sendClaimResult(port, id, null, "invalid_code");
                            return;
                        }
                        String expectedPublicKey = request.optString("expectedPublicKey", "").trim().toUpperCase();
                        if (!expectedPublicKey.isEmpty() && !expectedPublicKey.matches("[A-F0-9]{64}")) {
                            sendClaimResult(port, id, null, "invalid_key");
                            return;
                        }
                        if (bleRequestId != null) {
                            sendClaimResult(port, id, null, "busy");
                            return;
                        }
                        bleRequestId = id;
                        bluetoothTelemetry.startClaim(
                            code,
                            expectedPublicKey.isEmpty() ? null : expectedPublicKey,
                            "uk".equals(request.optString("language")),
                            new BluetoothTelemetry.ClaimListener() {
                                @Override public void complete(String publicKey, String error) {
                                    if (port == blePort && id.equals(bleRequestId)) {
                                        bleRequestId = null;
                                        sendClaimResult(port, id, publicKey, error);
                                    }
                                }
                            }
                        );
                        return;
                    }
                    if (!"read".equals(action)) return;
                    String key = request.optString("publicKey");
                    if (!key.matches("[a-fA-F0-9]{64}")) {
                        sendBleResult(port, id, null, null, null, "invalid_key");
                        return;
                    }
                    if (bleRequestId != null) {
                        sendBleResult(port, id, null, null, null, "busy");
                        return;
                    }
                    bleRequestId = id;
                    bluetoothTelemetry.start(key, "uk".equals(request.optString("language")), new BluetoothTelemetry.Result() { @Override public void complete(Integer voltage, Double temperature, CompanionTelemetryProtocol.WeatherReading weather, String error) {
                        if (port == blePort && id.equals(bleRequestId)) {
                            bleRequestId = null;
                            sendBleResult(port, id, voltage, temperature, weather, error);
                        }
                    } });
                } catch (JSONException ignored) { }
            }
        });
        view.postWebMessage(new WebMessage("cmm-ble-v1", new WebMessagePort[]{channel[1]}), SITE_ORIGIN);
        try {
            JSONObject info = new JSONObject();
            info.put("type", "bridge_info");
            info.put("bleSupported", hasBle);
            info.put("appVersion", installedVersion());
            info.put("versionCode", installedVersionCode());
            info.put("foregroundServiceSupported", true);
            info.put("nativeGpsSupported", true);
            info.put("pngExportSupported", true);
            blePort.postMessage(new WebMessage(info.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private boolean hasLocationPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void openBatterySettingsScreen() {
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception err) {
            try {
                startActivity(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())
                ));
            } catch (Exception ignored) { }
        }
    }

    private void syncFieldService() {
        try {
            if (!bleFieldActive && !gpsFieldActive) {
                stopService(new Intent(this, FieldForegroundService.class));
                return;
            }
            Intent intent = new Intent(this, FieldForegroundService.class);
            intent.setAction(FieldForegroundService.ACTION_SYNC);
            intent.putExtra(FieldForegroundService.EXTRA_BLE_ACTIVE, bleFieldActive);
            intent.putExtra(FieldForegroundService.EXTRA_BLE_RECONNECTING, bleFieldReconnecting);
            intent.putExtra(FieldForegroundService.EXTRA_GPS_ACTIVE, gpsFieldActive);
            intent.putExtra(FieldForegroundService.EXTRA_UKRAINIAN, fieldUkrainian);
            intent.putExtra(FieldForegroundService.EXTRA_OBSERVER_KEY, fieldObserverKey);
            intent.putExtra(FieldForegroundService.EXTRA_RX_COUNT, fieldRxCount);
            intent.putExtra(FieldForegroundService.EXTRA_VOLTAGE_MV, fieldVoltageMv);
            intent.putExtra(FieldForegroundService.EXTRA_WARDRIVE_POINTS, fieldWardrivePoints);
            FieldForegroundService.startCompat(this, intent);
        } catch (Exception ignored) { }
    }

    private void postReconnectEvent(WebMessagePort port, int attempt, int maxAttempts) {
        if (port != blePort) return;
        try {
            JSONObject event = new JSONObject();
            event.put("type", "observer_reconnecting");
            event.put("attempt", attempt);
            event.put("maxAttempts", maxAttempts);
            port.postMessage(new WebMessage(event.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void postNativeLocation(double lat, double lng, float accuracyM, long timeMs) {
        if (blePort == null) return;
        try {
            JSONObject event = new JSONObject();
            event.put("type", "native_gps");
            event.put("lat", lat);
            event.put("lng", lng);
            event.put("accuracy", accuracyM >= 0.0f ? Math.round(accuracyM) : JSONObject.NULL);
            event.put("at", timeMs);
            blePort.postMessage(new WebMessage(event.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void postNativeGpsError(String code) {
        if (blePort == null) return;
        try {
            JSONObject event = new JSONObject();
            event.put("type", "native_gps_error");
            event.put("error", code == null ? "unavailable" : code);
            blePort.postMessage(new WebMessage(event.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void handleFieldServiceStopRequested() {
        bleFieldActive = false;
        bleFieldReconnecting = false;
        gpsFieldActive = false;
        fieldObserverKey = "";
        fieldRxCount = 0;
        fieldVoltageMv = -1;
        fieldWardrivePoints = 0;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (bluetoothTelemetry != null) bluetoothTelemetry.stopObserver();
        if (blePort != null) {
            try {
                JSONObject event = new JSONObject();
                event.put("type", "field_stopped");
                blePort.postMessage(new WebMessage(event.toString()));
            } catch (JSONException | IllegalStateException ignored) { }
        }
    }

    private void sendActionResult(WebMessagePort port, String id, boolean ok, String error) {
        sendActionResult(port, id, ok, error, null);
    }

    private void sendActionResult(WebMessagePort port, String id, boolean ok, String error, Integer maxBytes) {
        try {
            JSONObject response = new JSONObject();
            response.put("id", id);
            response.put("ok", ok);
            if (error != null) response.put("error", error);
            if (maxBytes != null) response.put("maxBytes", maxBytes.intValue());
            port.postMessage(new WebMessage(response.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void sendBleResult(WebMessagePort port, String id, Integer voltage, Double temperature,
                               CompanionTelemetryProtocol.WeatherReading weather, String error) {
        try {
            JSONObject response = new JSONObject();
            response.put("id", id);
            if (voltage != null) response.put("voltage_mv", voltage);
            if (temperature != null) response.put("temperature_c", temperature);
            if (weather != null) {
                response.put("weather_temperature_c", weather.temperatureC);
                response.put("weather_humidity_percent", weather.humidityPercent);
                response.put("weather_pressure_hpa", weather.pressureHpa);
            }
            if (error != null) response.put("error", error);
            port.postMessage(new WebMessage(response.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void sendClaimResult(WebMessagePort port, String id, String publicKey, String error) {
        try {
            JSONObject response = new JSONObject();
            response.put("id", id);
            if (publicKey != null) response.put("publicKey", publicKey);
            if ("name_restore_pending".equals(error)) response.put("nameRestorePending", true);
            else if (error != null) response.put("error", error);
            port.postMessage(new WebMessage(response.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void postBleEvent(WebMessagePort port, String type, String observerKey, int rssi, double snr, String raw, String error) {
        if (port != blePort) return;
        try {
            JSONObject event = new JSONObject();
            event.put("type", type);
            if (observerKey != null) event.put("observerKey", observerKey);
            if ("observer_packet".equals(type) || "observer_trace".equals(type)) {
                if (rssi != Integer.MIN_VALUE) event.put("rssi", rssi);
                event.put("snr", snr);
            }
            if ("observer_battery".equals(type)) {
                event.put("voltageMv", rssi);
            }
            if (raw != null) {
                event.put("raw", raw);
            }
            if (error != null) event.put("error", error);
            port.postMessage(new WebMessage(event.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private void postTraceEvent(WebMessagePort port, String observerKey, int rssi, double snr, String targetKey) {
        if (port != blePort) return;
        try {
            JSONObject event = new JSONObject();
            event.put("type", "observer_trace");
            if (observerKey != null) event.put("observerKey", observerKey);
            if (rssi != Integer.MIN_VALUE) event.put("rssi", rssi);
            event.put("snr", snr);
            if (targetKey != null && !targetKey.isEmpty()) event.put("targetKey", targetKey);
            port.postMessage(new WebMessage(event.toString()));
        } catch (JSONException | IllegalStateException ignored) { }
    }

    private static final class Api26Notifications {
        static void ensureChannel(NotificationManager nm, String id, String name) {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(id, name, NotificationManager.IMPORTANCE_DEFAULT);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private void showLocalNotification(String title, String body) {
        if (title == null || title.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String channelId = "cmm_alerts";
            if (Build.VERSION.SDK_INT >= 26) {
                Api26Notifications.ensureChannel(nm, channelId, "Crypto Mesh Map Alerts");
            }
            Intent intent = new Intent(this, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
            PendingIntent pi = PendingIntent.getActivity(this, 0, intent, flags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, channelId)
                    : new Notification.Builder(this);
            String safeTitle = title.length() > 100 ? title.substring(0, 100) : title;
            String safeBody = body == null ? "" : (body.length() > 300 ? body.substring(0, 300) : body);
            builder.setSmallIcon(R.drawable.ic_stat_mesh)
                    .setContentTitle(safeTitle)
                    .setContentText(safeBody)
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            if (Build.VERSION.SDK_INT >= 21) {
                builder.setColor(Color.parseColor("#10b981"));
            }
            nm.notify(1000 + (++notificationCounter % 8), builder.build());
        } catch (Exception ignored) { }
    }

    private void closeBleBridge() {
        if (Build.VERSION.SDK_INT < 23) return;
        bleFieldActive = false;
        bleFieldReconnecting = false;
        gpsFieldActive = false;
        fieldObserverKey = "";
        fieldRxCount = 0;
        fieldVoltageMv = -1;
        fieldWardrivePoints = 0;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        syncFieldService();
        WebMessagePort old = blePort;
        blePort = null;
        bleRequestId = null;
        pendingCsvBytes = null;
        pendingCsvRequestId = null;
        pendingPngBytes = null;
        pendingPngRequestId = null;
        pendingBackId = null;
        if (pendingBackFallback != null) {
            uiHandler.removeCallbacks(pendingBackFallback);
            pendingBackFallback = null;
        }
        if (old != null) {
            try { old.close(); } catch (IllegalStateException ignored) { }
        }
        if (bluetoothTelemetry != null) bluetoothTelemetry.cancel();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == GEO_PERMISSION_REQUEST) {
            GeolocationPermissions.Callback cb = pendingGeoCallback;
            String origin = pendingGeoOrigin;
            pendingGeoCallback = null;
            pendingGeoOrigin = null;
            if (cb != null && origin != null) {
                boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                cb.invoke(origin, granted, false);
            }
            return;
        }
        if (requestCode == FIELD_GPS_PERMISSION_REQUEST) {
            if (hasLocationPermission()) {
                gpsFieldActive = true;
                syncFieldService();
            } else {
                gpsFieldActive = false;
                postNativeGpsError("permission");
            }
            return;
        }
        if (requestCode == BluetoothTelemetry.PERMISSION_REQUEST && bluetoothTelemetry != null) {
            bluetoothTelemetry.permissionsResult(grantResults);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == EXPORT_CSV_REQUEST) {
            byte[] bytes = pendingCsvBytes;
            String reqId = pendingCsvRequestId;
            pendingCsvBytes = null;
            pendingCsvRequestId = null;
            if (blePort == null || reqId == null || bytes == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                sendActionResult(blePort, reqId, false, "cancelled");
                return;
            }
            try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                if (out == null) {
                    sendActionResult(blePort, reqId, false, "write_failed");
                    return;
                }
                out.write(bytes);
                out.flush();
                sendActionResult(blePort, reqId, true, null);
            } catch (Exception err) {
                sendActionResult(blePort, reqId, false, "write_failed");
            }
        }
        if (requestCode == EXPORT_PNG_REQUEST) {
            byte[] bytes = pendingPngBytes;
            String reqId = pendingPngRequestId;
            pendingPngBytes = null;
            pendingPngRequestId = null;
            if (blePort == null || reqId == null || bytes == null) return;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                sendActionResult(blePort, reqId, false, "cancelled");
                return;
            }
            try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                if (out == null) {
                    sendActionResult(blePort, reqId, false, "write_failed");
                    return;
                }
                out.write(bytes);
                out.flush();
                sendActionResult(blePort, reqId, true, null);
            } catch (Exception err) {
                sendActionResult(blePort, reqId, false, "write_failed");
            }
        }
    }

    @Override
    protected void onDestroy() {
        FieldForegroundService.setCallback(null);
        closeBleBridge();
        try {
            stopService(new Intent(this, FieldForegroundService.class));
        } catch (Exception ignored) { }
        if (webView != null) {
            if (rootLayout != null) rootLayout.removeView(webView);
            webView.stopLoading();
            webView.setWebViewClient(null);
            webView.setWebChromeClient(null);
            webView.setDownloadListener(null);
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Preserve WebView state across phone/tablet rotation and split-screen resizing
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null && !bleFieldActive && !gpsFieldActive) {
            webView.onPause();
        }
        super.onPause();
    }

    private void performDefaultBack() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (Build.VERSION.SDK_INT >= 23 && blePort != null && webView != null && isSiteUrl(webView.getUrl())) {
            if (pendingBackFallback != null) {
                uiHandler.removeCallbacks(pendingBackFallback);
                pendingBackFallback = null;
            }
            final String reqId = String.valueOf(++backRequestSeq);
            pendingBackId = reqId;
            pendingBackFallback = new Runnable() {
                @Override public void run() {
                    if (reqId.equals(pendingBackId)) {
                        pendingBackId = null;
                        pendingBackFallback = null;
                        performDefaultBack();
                    }
                }
            };
            uiHandler.postDelayed(pendingBackFallback, 250L);
            try {
                JSONObject event = new JSONObject();
                event.put("type", "android_back");
                event.put("id", reqId);
                blePort.postMessage(new WebMessage(event.toString()));
                return;
            } catch (JSONException | IllegalStateException ignored) {
                if (pendingBackFallback != null) {
                    uiHandler.removeCallbacks(pendingBackFallback);
                    pendingBackFallback = null;
                }
                pendingBackId = null;
            }
        }
        performDefaultBack();
    }
}
