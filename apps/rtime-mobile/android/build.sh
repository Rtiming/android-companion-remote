#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Companion APK, explicit output root. No source-tree cleanup or dependency download.
set -euo pipefail
umask 077
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
LANE="admin_bridge"
SOURCE_HERE="$HERE/../admin-bridge"
OUT="${1:?Usage: build.sh /absolute/private/build-directory}"
[[ "$OUT" = /* ]] || { echo 'Output directory must be absolute' >&2; exit 2; }
SDK="${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with build-tools 36.0.0 and platforms/android-36}"
STUDIO="${ANDROID_STUDIO_APP:?Set ANDROID_STUDIO_APP to an Android Studio app bundle (kotlinc and r8 are taken from it)}"
export JAVA_HOME="${JAVA_HOME:-$STUDIO/Contents/jbr/Contents/Home}"
COMPILER="$STUDIO/Contents/plugins/Kotlin/kotlinc/bin/kotlinc"
D8_JAR="${RTIME_D8_JAR:-$STUDIO/Contents/plugins/android/lib/r8.jar}"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
for required in "$COMPILER" "$JAVA_HOME/bin/java" "$BT/aapt2" "$D8_JAR" "$BT/apksigner" "$ANDROID_JAR"; do
  [[ -f "$required" ]] || { echo "Missing tool: $required" >&2; exit 1; }
done
python3 "$ROOT/scripts/check-mobile-module-contracts.py"
mkdir -p "$OUT"
TEMP="$(mktemp -d "$OUT/build-XXXXXX")"
trap 'rm -rf "$TEMP"' EXIT

# Sources, manifest permissions and packaged contracts share the same discovery.
python3 "$HERE/assemble.py" --out "$TEMP" --lane "$LANE"
SOURCES=()
while IFS= read -r source; do SOURCES+=("$source"); done < "$TEMP/sources.txt"
python3 "$HERE/dependencies.py" --lane "$LANE" --cache "${RTIME_ANDROID_DEPENDENCIES:-$OUT/dependencies}" --out "$TEMP" > "$TEMP/dependencies.txt"
DEPENDENCIES=()
COMPILE_CP="$ANDROID_JAR"
while IFS= read -r dependency; do DEPENDENCIES+=("$dependency"); COMPILE_CP="$COMPILE_CP:$dependency"; done < "$TEMP/dependencies.txt"
echo "Compile companion Android shell (${#SOURCES[@]} sources)"
if "$COMPILER" -jvm-target 1.8 -classpath "$COMPILE_CP" -d "$TEMP/classes.jar" "${SOURCES[@]}" > "$TEMP/compiler.log" 2>&1; then
  cat "$TEMP/compiler.log"
else
  cat "$TEMP/compiler.log" >&2
  exit 1
fi
if "$JAVA_HOME/bin/java" -cp "$D8_JAR" com.android.tools.r8.D8 --lib "$ANDROID_JAR" --min-api 26 --output "$TEMP" \
    "$TEMP/classes.jar" "$STUDIO/Contents/plugins/Kotlin/kotlinc/lib/kotlin-stdlib.jar" ${DEPENDENCIES[@]+"${DEPENDENCIES[@]}"} > "$OUT/latest-dex.log" 2>&1; then
  if grep -Eq 'Unexpected error|error occurred when parsing|malformed kotlin.Metadata' "$OUT/latest-dex.log"; then
    echo "Incompatible Kotlin/D8 metadata; see $OUT/latest-dex.log" >&2
    exit 1
  fi
else
  tail -n 60 "$OUT/latest-dex.log" >&2
  exit 1
fi
RESOURCES=()
if [[ -d "$SOURCE_HERE/res" ]]; then
  "$BT/aapt2" compile --dir "$SOURCE_HERE/res" -o "$TEMP/resources.zip"
  RESOURCES+=("$TEMP/resources.zip")
fi
"$BT/aapt2" link -o "$TEMP/base.apk" -I "$ANDROID_JAR" --manifest "$TEMP/AndroidManifest.xml" -A "$TEMP/assets" ${RESOURCES[@]+"${RESOURCES[@]}"}
(cd "$TEMP" && "$JAVA_HOME/bin/jar" uf base.apk classes*.dex)
"$BT/zipalign" -f 4 "$TEMP/base.apk" "$TEMP/aligned.apk"
SIGNING="${RTIME_ANDROID_SIGNING_DIR:-$OUT/signing}"
mkdir -p "$SIGNING"
if [[ ! -f "$SIGNING/internal.p12" ]]; then
  # 首次构建生成本机签名；之后的静默更新只接受同一签名，丢失后只能卸载重装。
  echo "No signing key in $SIGNING; generating a new one. Back it up: updates must be signed with the same key." >&2
  python3 - "$SIGNING/password" <<'PY'
import secrets, sys
from pathlib import Path
Path(sys.argv[1]).write_text(secrets.token_urlsafe(32))
PY
  "$JAVA_HOME/bin/keytool" -genkeypair -storetype PKCS12 -keystore "$SIGNING/internal.p12" \
    -storepass:file "$SIGNING/password" -alias rtime-mobile -keyalg RSA -keysize 3072 -validity 3650 \
    -dname 'CN=Android Companion Remote' >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$SIGNING/internal.p12" --ks-pass "file:$SIGNING/password" \
  --out "$TEMP/rtime-mobile-internal.apk" "$TEMP/aligned.apk"
"$BT/apksigner" verify "$TEMP/rtime-mobile-internal.apk"
APK="$OUT/rtime-mobile-${LANE//_/-}.apk"
cp "$TEMP/rtime-mobile-internal.apk" "$APK.new"
mv "$APK.new" "$APK"
echo "APK: $APK"
