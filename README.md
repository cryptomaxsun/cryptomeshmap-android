# Crypto Mesh Map — Android App

Official open-source Android client and APK releases for **[Crypto Mesh Map](https://cryptomeshmap.com)** — interactive live map of the **MeshCore (LoRa 868 MHz)** mesh network, real-time packet analyzer, `#Public` channel decoder, and Line-of-Sight (LoS / Fresnel) calculator.

- **Live Web Map:** https://cryptomeshmap.com
- **Line-of-Sight (LoS) Calculator:** https://cryptomeshmap.com/los/ | https://cryptomeshmap.com/en/los/
- **User Guide (UA / EN):** https://cryptomeshmap.com/guide/ | https://cryptomeshmap.com/en/guide/
- **Latest APK Download:** [Releases → Latest](https://github.com/cryptomaxsun/cryptomeshmap-android/releases/latest)

## Features
- Interactive live map of MeshCore LoRa nodes and repeaters (UA / EN)
- Native Bluetooth LE connection to Companion nodes (`Heltec`, `T114`, `SX1262`, etc.)
- Pocket BLE Observer with live battery HUD, RX counter, 200-packet offline buffer, 1-tap ADVERT, and `#Public` LoRa send with MTU/ack verification
- Background GPS wardriving (`FieldForegroundService`) with BLE auto-reconnect, tag-matched TRACE pings (`10/20/30/60 s`), and SAF CSV export
- One-Click BLE Claim (`CMM-...`) with automatic Companion name restore
- Device & external sensor telemetry (`BMP280` / `BME280` via Cayenne LPP)
- Line-of-Sight (LoS) & 60% first Fresnel zone calculator (Copernicus DEM GLO-90) with native SAF PNG export
- Unified mobile bottom-bar Tools menu (LoS, Battery Autonomy, Solar Repeater, Node Builder)
- Universal signed APK for Android 6.0+ (API 23–34+)

## Native Android Architecture
The Android client lives in [`android-app/`](android-app/) and consists of four standalone Java modules (zero proprietary analytics/ad SDKs):
- `MainActivity.java` — WebView host, JS bridge, BLE & permission flow, SAF CSV/PNG export, and Back-button handling
- `BluetoothTelemetry.java` — Native Android BLE GATT client for MeshCore Companion telemetry, Pocket Observer, TRACE pings, and `CMM-...` claims
- `CompanionTelemetryProtocol.java` — Binary MeshCore Companion protocol parser & encoder
- `FieldForegroundService.java` — Foreground service keeping GPS and BLE sessions alive during screen-off wardriving

## Building from Source
Requires Android SDK Platform 34 (`android.jar`), Android Build-Tools (`aapt`, `d8`/`dx`, `zipalign`, `apksigner`), `javac` (JDK 8+ target), and `rsvg-convert`:

```bash
# Build an unsigned APK (for testing or F-Droid style builds)
./android-app/build-apk.sh --unsigned

# Build and sign a release APK
ANDROID_KEYSTORE=/path/to/release.keystore \
ANDROID_KEYSTORE_PASS="your-password" \
  ./android-app/build-apk.sh
```

## Automatic Updates with Obtainium
You can track and install updates directly from GitHub Releases using [Obtainium](https://obtainium.imranr.dev/):
1. Open **Obtainium** → **Add App**
2. Paste `https://github.com/cryptomaxsun/cryptomeshmap-android`
3. Tap **Add** to install and receive future APK updates automatically.

## License
Licensed under the **GNU General Public License v3.0 (GPL-3.0)** — see [LICENSE](LICENSE).
