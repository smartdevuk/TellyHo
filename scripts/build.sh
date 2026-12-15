#!/usr/bin/env bash
set -euo pipefail
umask 077
mkdir -p /signing dist
if [ ! -f /signing/tellyho-iptv.jks ]; then
    openssl rand -base64 32 > /signing/password
    keytool -genkeypair -keystore /signing/tellyho-iptv.jks -storepass:file /signing/password -keypass:file /signing/password -alias tellyho -dname "CN=Telly Ho!" -keyalg RSA -keysize 3072 -validity 10000 >/dev/null 2>&1
fi
export TELLYHO_KEYSTORE=/signing/tellyho-iptv.jks
export TELLYHO_SIGNING_PASSWORD_FILE=/signing/password
bash scripts/build-audio-decoder.sh
if [ ! -f gradlew ]; then
    mkdir -p /tmp/tellyho-wrapper
    printf 'rootProject.name = "Wrapper"\n' > /tmp/tellyho-wrapper/settings.gradle
    gradle -p /tmp/tellyho-wrapper wrapper --gradle-version 8.13 --distribution-type bin --no-daemon --console plain
    cp /tmp/tellyho-wrapper/gradlew /tmp/tellyho-wrapper/gradlew.bat .
    cp -r /tmp/tellyho-wrapper/gradle .
fi
# Release the compiler and lint heaps between phases on shared Docker hosts.
run_gradle() {
    gradle "$@" --no-daemon --console plain
}
run_gradle :app:testMobileDebugUnitTest :app:testFireTvDebugUnitTest --tests '*FireTv*' --tests '*AppUpdateSourceTest*'
run_gradle :app:lintMobileDebug :app:lintFireTvDebug
run_gradle :app:assembleMobileRelease
run_gradle :app:assembleFireTvRelease
mobile_apk=app/build/outputs/apk/mobile/release/app-mobile-release.apk
fire_tv_apk=app/build/outputs/apk/fireTv/release/app-fireTv-release.apk
signer="$ANDROID_HOME/build-tools/35.0.0/apksigner"
"$signer" verify "$mobile_apk"
"$signer" verify "$fire_tv_apk"
# Checking across the Nougat boundary exercises both the JAR and whole-APK signatures.
fire_tv_signatures=$("$signer" verify --verbose --min-sdk-version 23 --max-sdk-version 25 "$fire_tv_apk")
for scheme in v1 v2; do
    if ! grep -q "^Verified using $scheme scheme .*: true$" <<< "$fire_tv_signatures"; then
        echo "Missing Fire TV $scheme signature." >&2
        exit 1
    fi
done
cp "$mobile_apk" dist/Telly-Ho.apk
cp "$fire_tv_apk" dist/Telly-Ho-Fire-TV.apk
sha256sum dist/Telly-Ho.apk > dist/Telly-Ho.apk.sha256
sha256sum dist/Telly-Ho-Fire-TV.apk > dist/Telly-Ho-Fire-TV.apk.sha256
(cd dist && sha256sum Telly-Ho.apk Telly-Ho-Fire-TV.apk Telly-Ho-audio-sources.zip > SHA256SUMS)
if [ -f app/build/previews/telly-ho-launcher.png ]; then
    cp app/build/previews/telly-ho-launcher.png dist/Telly-Ho-icon.png
fi
