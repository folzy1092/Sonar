#!/bin/bash
# AND-09. Только тестовая установка Studio, без доступа к сети. APK самого Sonar не заменяем.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Укажи Android SDK}"
: "${ANDROID_SERIAL:?Укажи тестовый AVD Studio}"
[[ "$ANDROID_SERIAL" =~ ^emulator-[0-9]+$ ]] || exit 2
: "${JAVA_HOME:?Укажи JDK 17}"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
adb emu avd name | tr -d '\r' | grep -x 'SonarStudioV34'
[[ "$(adb shell settings get global airplane_mode_on | tr -d '\r')" = 1 ]]
[[ -z "$(adb shell ip route)" ]]
tools="$ANDROID_HOME/build-tools/${STUDIO_BUILD_TOOLS:-36.0.0}"
platform="$ANDROID_HOME/platforms/android-34/android.jar"
[[ -x "$tools/aapt2" && -x "$tools/apksigner" && -f "$platform" ]]
work="$(mktemp -d "${TMPDIR:-/tmp}/studio-update.XXXXXXXX")"
fixture="com.folzy.sonar.updatecheck.p$$"
installed=0
staged=0
cache=cache/studio-update-foreign.apk
cleanup() {
    if [[ "$installed" = 1 ]]; then adb uninstall "$fixture" >/dev/null || true; fi
    if [[ "$staged" = 1 ]]; then adb shell run-as com.folzy.sonar rm -f "$cache" || true; fi
    rm -rf "$work"
}
trap cleanup EXIT
if adb shell pm path "$fixture" | grep -q '^package:'; then exit 2; fi
export STUDIO_FIXTURE_PASS="$(openssl rand -hex 16)"
for signer in one two; do
    keytool -genkeypair -keystore "$work/$signer.p12" -alias fixture -keyalg RSA -keysize 2048 \
        -validity 2 -storepass:env STUDIO_FIXTURE_PASS -keypass:env STUDIO_FIXTURE_PASS \
        -dname "CN=Local Studio $signer" -noprompt
done
build() {
    cat > "$work/AndroidManifest.xml" <<MANIFEST
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$1" android:versionCode="$2">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="34" />
    <application android:label="Studio Update Fixture" android:hasCode="false" />
</manifest>
MANIFEST
    "$tools/aapt2" link -I "$platform" --manifest "$work/AndroidManifest.xml" -o "$work/unsigned.apk"
    "$tools/apksigner" sign --ks "$work/$3.p12" --ks-pass env:STUDIO_FIXTURE_PASS \
        --out "$work/$4.apk" "$work/unsigned.apk"
}
build "$fixture" 10 one first
build "$fixture" 11 one update
build "$fixture" 12 two incompatible
# Только файл для проверки PackageManager в каталоге теста. Не устанавливаем его.
build com.folzy.sonar 11 two foreign
unset STUDIO_FIXTURE_PASS

require_build() {
    adb shell dumpsys package "$fixture" | grep -E "versionCode=$1[[:space:]]"
}
reject() {
    local output
    if output=$(adb install -r "$work/$1.apk" 2>&1); then echo "Unexpected install $1"; exit 1; fi
    echo "$output" | grep -F "$2"
    require_build 11
}
adb install "$work/first.apk"
installed=1
require_build 10
adb install -r "$work/update.apk"
require_build 11
reject incompatible INSTALL_FAILED_UPDATE_INCOMPATIBLE
reject first INSTALL_FAILED_VERSION_DOWNGRADE
adb shell run-as com.folzy.sonar test ! -e "$cache"
staged=1
adb shell -T "run-as com.folzy.sonar sh -c 'cat > $cache'" < "$work/foreign.apk"
adb shell am instrument -w -e mode isolated-update \
    com.folzy.sonar.test/com.folzy.sonar.core.importer.ImportRecoveryCheck | tee "$work/output"
grep -F 'PASS AND-09 ' "$work/output"
