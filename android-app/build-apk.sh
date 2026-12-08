#!/usr/bin/env bash
set -euo pipefail
export PATH="/usr/lib/android-sdk/build-tools/debian:$PATH"

UNSIGNED_ONLY=0
if [ "${1:-}" = "--unsigned" ]; then
  UNSIGNED_ONLY=1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BUILD_DIR="$SCRIPT_DIR/build"
RES_DIR="$SCRIPT_DIR/res"

for tool in rsvg-convert aapt javac zipalign; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "Required build tool not found in PATH: $tool" >&2
    exit 1
  fi
done
if [ "$UNSIGNED_ONLY" != "1" ] && ! command -v apksigner >/dev/null 2>&1; then
  echo "Required build tool not found in PATH: apksigner" >&2
  exit 1
fi
if ! command -v d8 >/dev/null 2>&1 && ! command -v dx >/dev/null 2>&1; then
  echo "Required dex tool (d8 or dx) not found in PATH." >&2
  exit 1
fi

ANDROID_JAR="${ANDROID_JAR:-${ANDROID_HOME:-/usr/lib/android-sdk}/platforms/android-34/android.jar}"
if [ ! -r "$ANDROID_JAR" ]; then
  echo "Android SDK Platform 34 is required. Set ANDROID_JAR to its android.jar path." >&2
  exit 1
fi

KEYSTORE="${ANDROID_KEYSTORE:-$SCRIPT_DIR/cryptomeshmap-release.keystore}"
KEY_ALIAS="${ANDROID_KEY_ALIAS:-cryptomeshmap}"
KEYSTORE_PASS="${ANDROID_KEYSTORE_PASS:-}"
KEY_PASS="${ANDROID_KEY_PASS:-$KEYSTORE_PASS}"

if [ "$UNSIGNED_ONLY" != "1" ]; then
  if [ -z "$KEYSTORE_PASS" ]; then
    echo "Set ANDROID_KEYSTORE_PASS (and optionally ANDROID_KEY_PASS) in environment before signing (or pass --unsigned)." >&2
    exit 1
  fi

  if [ ! -f "$KEYSTORE" ]; then
    if [ "${ALLOW_GENERATE_KEYSTORE:-0}" != "1" ]; then
      echo "Release keystore not found at $KEYSTORE. Refusing to silently generate a new signing key (set ALLOW_GENERATE_KEYSTORE=1 to create one)." >&2
      exit 1
    fi
    ANDROID_KEYSTORE_PASS="$KEYSTORE_PASS" ANDROID_KEY_PASS="$KEY_PASS" keytool -genkeypair \
      -keystore "$KEYSTORE" \
      -alias "$KEY_ALIAS" \
      -keyalg RSA \
      -keysize 2048 \
      -validity 10000 \
      -storepass:env ANDROID_KEYSTORE_PASS \
      -keypass:env ANDROID_KEY_PASS \
      -dname "CN=cryptomeshmap.com, OU=MeshCore, O=CryptoMeshMap, L=Kyiv, S=Kyiv, C=UA"
    chmod 600 "$KEYSTORE"
  fi
fi

rm -rf "$BUILD_DIR" "$RES_DIR"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/obj" "$BUILD_DIR/apk"
mkdir -p "$RES_DIR/drawable-mdpi" "$RES_DIR/drawable-hdpi" "$RES_DIR/drawable-xhdpi" "$RES_DIR/drawable-xxhdpi" "$RES_DIR/drawable-xxxhdpi"

echo "[1/6] Generating Android Launcher & Status Bar Icons (mdpi to xxxhdpi)..."
SVG_SRC="$SCRIPT_DIR/favicon.svg"
if [ ! -f "$SVG_SRC" ]; then
  SVG_SRC="$PROJECT_ROOT/public/favicon.svg"
fi
STAT_SVG_SRC="$SCRIPT_DIR/ic_stat_mesh.svg"
rsvg-convert -w 48 -h 48 "$SVG_SRC" -o "$RES_DIR/drawable-mdpi/ic_launcher.png"
rsvg-convert -w 72 -h 72 "$SVG_SRC" -o "$RES_DIR/drawable-hdpi/ic_launcher.png"
rsvg-convert -w 96 -h 96 "$SVG_SRC" -o "$RES_DIR/drawable-xhdpi/ic_launcher.png"
rsvg-convert -w 144 -h 144 "$SVG_SRC" -o "$RES_DIR/drawable-xxhdpi/ic_launcher.png"
rsvg-convert -w 192 -h 192 "$SVG_SRC" -o "$RES_DIR/drawable-xxxhdpi/ic_launcher.png"

rsvg-convert -w 24 -h 24 "$STAT_SVG_SRC" -o "$RES_DIR/drawable-mdpi/ic_stat_mesh.png"
rsvg-convert -w 36 -h 36 "$STAT_SVG_SRC" -o "$RES_DIR/drawable-hdpi/ic_stat_mesh.png"
rsvg-convert -w 48 -h 48 "$STAT_SVG_SRC" -o "$RES_DIR/drawable-xhdpi/ic_stat_mesh.png"
rsvg-convert -w 72 -h 72 "$STAT_SVG_SRC" -o "$RES_DIR/drawable-xxhdpi/ic_stat_mesh.png"
rsvg-convert -w 96 -h 96 "$STAT_SVG_SRC" -o "$RES_DIR/drawable-xxxhdpi/ic_stat_mesh.png"

echo "[2/6] Running aapt (generating R.java)..."
aapt package -f -m \
  -J "$BUILD_DIR/gen" \
  -M "$SCRIPT_DIR/AndroidManifest.xml" \
  -S "$RES_DIR" \
  -I "$ANDROID_JAR"

echo "[3/6] Compiling Java sources (target Java 8 bytecode for Dalvik/ART)..."
javac -encoding UTF-8 -source 1.8 -target 1.8 \
  -bootclasspath "$ANDROID_JAR" \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD_DIR/obj" \
  "$BUILD_DIR/gen/com/cryptomeshmap/app/R.java" \
  "$SCRIPT_DIR"/src/com/cryptomeshmap/app/*.java

echo "[4/6] Converting bytecode to classes.dex..."
if command -v d8 >/dev/null 2>&1; then
  mapfile -t CLASS_FILES < <(find "$BUILD_DIR/obj" -name '*.class')
  d8 --release --min-api 23 --lib "$ANDROID_JAR" --output "$BUILD_DIR/apk" "${CLASS_FILES[@]}"
else
  dx --dex --output="$BUILD_DIR/apk/classes.dex" "$BUILD_DIR/obj"
fi

echo "[5/6] Packaging unsigned APK (uncompressed resources.arsc for Android 11-15 compatibility)..."
aapt package -f \
  -0 arsc \
  -M "$SCRIPT_DIR/AndroidManifest.xml" \
  -S "$RES_DIR" \
  -I "$ANDROID_JAR" \
  -F "$BUILD_DIR/CryptoMeshMap.unaligned.apk" \
  "$BUILD_DIR/apk"

zipalign -p -f 4 "$BUILD_DIR/CryptoMeshMap.unaligned.apk" "$BUILD_DIR/CryptoMeshMap.aligned.apk"

if [ "$UNSIGNED_ONLY" = "1" ]; then
  mv -f "$BUILD_DIR/CryptoMeshMap.aligned.apk" "$BUILD_DIR/CryptoMeshMap-unsigned.apk"
  ls -lh "$BUILD_DIR/CryptoMeshMap-unsigned.apk"
  echo "SUCCESS! Unsigned APK built at $BUILD_DIR/CryptoMeshMap-unsigned.apk."
  exit 0
fi

echo "[6/6] Signing & verifying APK (v1 + v2 + v3 schemes)..."
SIGNED_TMP="$BUILD_DIR/CryptoMeshMap.signed.apk"
ANDROID_KEYSTORE_PASS="$KEYSTORE_PASS" ANDROID_KEY_PASS="$KEY_PASS" apksigner sign \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:ANDROID_KEYSTORE_PASS \
  --key-pass env:ANDROID_KEY_PASS \
  --out "$SIGNED_TMP" \
  "$BUILD_DIR/CryptoMeshMap.aligned.apk"

apksigner verify --verbose "$SIGNED_TMP"

if [ -d "$PROJECT_ROOT/public" ]; then
  OUT_APK="$PROJECT_ROOT/public/CryptoMeshMap.apk"
else
  OUT_APK="$PROJECT_ROOT/CryptoMeshMap.apk"
fi
mv -f "$SIGNED_TMP" "$OUT_APK"
if [ -d "$PROJECT_ROOT/dist" ]; then
  cp -f "$OUT_APK" "$PROJECT_ROOT/dist/CryptoMeshMap.apk"
fi

ls -lh "$OUT_APK"
echo "SUCCESS! CryptoMeshMap.apk built, signed, and verified."
