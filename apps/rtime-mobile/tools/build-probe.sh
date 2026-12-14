#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Explicit same-signer instrumentation for isolated emulator acceptance, never a release APK.
set -euo pipefail
umask 077
OUT="${1:?build-probe.sh /private/output target.package /path/Probe.java}"
TARGET="${2:?target package}"
SOURCE="${3:?instrumentation Java source}"
[[ "$OUT" = /* && "$SOURCE" = /* ]] || { echo 'Use absolute output/source paths' >&2; exit 2; }
case "$TARGET" in site.rtime.mobile|site.rtime.mobile.control) ;; *) echo 'Unknown test target' >&2; exit 2 ;; esac
NAME="$(basename "$SOURCE" .java)"
[[ "$NAME" =~ ^[A-Za-z][A-Za-z0-9]*$ ]] || exit 2
PROVIDER_XML=''
if [[ "${4:-}" = documents-fixture && "$NAME" = AutoReturnProbe ]]; then
  PROVIDER_XML='<provider android:name=".AutoReturnProbe$Fixture" android:authorities="site.rtime.mobile.probe.documents" android:exported="true" android:grantUriPermissions="true" />'
elif [[ "${4:-}" = documents-fixture && "$NAME" = ControlExpansionProbe ]]; then
  PROVIDER_XML='<provider android:name=".ControlExpansionProbe$Fixture" android:authorities="site.rtime.mobile.probe.documents" android:exported="true" android:grantUriPermissions="true" android:permission="android.permission.MANAGE_DOCUMENTS"><intent-filter><action android:name="android.content.action.DOCUMENTS_PROVIDER" /></intent-filter></provider>'
elif [[ -n "${4:-}" ]]; then
  echo 'Unknown isolated test fixture' >&2; exit 2
fi
SDK="${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with build-tools 36.0.0 and platforms/android-36}"
STUDIO="${ANDROID_STUDIO_APP:?Set ANDROID_STUDIO_APP to an Android Studio app bundle (kotlinc and r8 are taken from it)}"
JAVA="${JAVA_HOME:?Set the existing JDK}/bin"
SIGNING="${RTIME_ANDROID_SIGNING_DIR:?Use the target signing directory}"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
mkdir -p "$OUT"
TEMP="$(mktemp -d "$OUT/probe-XXXXXX")"
trap 'rm -rf "$TEMP"' EXIT
cat > "$TEMP/AndroidManifest.xml" <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="site.rtime.mobile.probe"><uses-sdk android:minSdkVersion="30" android:targetSdkVersion="36"/><application android:label="Rtime emulator test">$PROVIDER_XML</application><instrumentation android:name=".$NAME" android:targetPackage="$TARGET"/></manifest>
XML
mkdir "$TEMP/classes"
"$JAVA/javac" -source 8 -target 8 -cp "$ANDROID_JAR" -d "$TEMP/classes" "$SOURCE"
"$JAVA/jar" cf "$TEMP/probe.jar" -C "$TEMP/classes" .
"$JAVA/java" -cp "${RTIME_D8_JAR:-$STUDIO/Contents/plugins/android/lib/r8.jar}" com.android.tools.r8.D8 --lib "$ANDROID_JAR" --min-api 30 --output "$TEMP" "$TEMP/probe.jar"
"$BT/aapt2" link -o "$TEMP/base.apk" -I "$ANDROID_JAR" --manifest "$TEMP/AndroidManifest.xml"
(cd "$TEMP" && "$JAVA/jar" uf base.apk classes.dex)
"$BT/zipalign" -f 4 "$TEMP/base.apk" "$TEMP/aligned.apk"
"$BT/apksigner" sign --ks "$SIGNING/internal.p12" --ks-pass "file:$SIGNING/password" --out "$OUT/probe-$TARGET.apk" "$TEMP/aligned.apk"
"$BT/apksigner" verify "$OUT/probe-$TARGET.apk"
echo "Emulator instrumentation APK: $OUT/probe-$TARGET.apk"
