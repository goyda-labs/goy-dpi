#!/usr/bin/env bash
# CI only: create a disposable AVD and install a self-instrumenting test APK.
set -euo pipefail
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:?}
work=$(mktemp -d)
export ANDROID_AVD_HOME="$work/avd"
mkdir -p "$ANDROID_AVD_HOME" "$work/classes" "$work/dex"
export PATH="$sdk/emulator:$sdk/platform-tools:$sdk/cmdline-tools/latest/bin:$PATH"
cleanup() {
    if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" || true; fi
    rm -rf "$work"
}
trap cleanup EXIT
case "$1" in
    phone) image='system-images;android-35;google_apis;x86_64' ;;
    tv)
        sdkmanager --list >"$work/packages"
        image=$(awk '$1 ~ /^system-images;android-[0-9]+;(android-tv|google-tv);x86(_64)?$/ {
            split($1,p,";"); sub(/^android-/,"",p[2])
            if (p[2]+0 >= 28) print (p[4]=="x86_64"), p[2], $1
        }' "$work/packages" | sort -k1,1nr -k2,2nr | awk 'NR==1 {print $3}')
        if [[ -z "$image" ]]; then
            grep -E 'android-tv|google-tv' "$work/packages" || true
            exit 1
        fi
        ;;
    *) exit 2 ;;
esac
echo "Testing $image"
abi=${image##*;}
sdkmanager --install 'platforms;android-35' 'build-tools;36.0.0' emulator "$image"
bt="$sdk/build-tools/36.0.0"
lib="$sdk/platforms/android-35/android.jar"
echo no | avdmanager create avd --name probe --package "$image" --force
# The TV image imports the host public key during boot.
adb start-server
test -s "$HOME/.android/adbkey.pub"
emulator -avd probe -port 5554 -no-window -no-audio -no-snapshot -no-boot-anim \
    -gpu swiftshader_indirect -camera-back none -camera-front none -accel on >"$work/boot.log" 2>&1 &
pid=$!
export ANDROID_SERIAL=emulator-5554
cp Probe.java Smoke.kt ClientSmoke.kt "$work/"
cp "$GITHUB_WORKSPACE/android/app/src/rustEnabled/kotlin/RustProxy.kt" "$work/"
cd "$work"
aar=$(find "$GITHUB_WORKSPACE/aar" -name goydpi-core.aar -print -quit)
unzip -q "$aar" classes.jar "jni/$abi/*"
mv jni lib
kotlinc Smoke.kt RustProxy.kt ClientSmoke.kt -classpath classes.jar -jvm-target 1.8 -include-runtime -d test.jar
javac --release 11 -classpath "$lib:classes.jar:test.jar" -d classes Probe.java
"$bt/d8" --min-api 28 --lib "$lib" --output dex classes.jar test.jar classes/org/goydpi/probe/Probe.class
cat >AndroidManifest.xml <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.goydpi.probe">
    <uses-sdk android:minSdkVersion="28" android:targetSdkVersion="35"/>
    <uses-permission android:name="android.permission.INTERNET"/>
    <application android:extractNativeLibs="true" android:debuggable="true"/>
    <instrumentation android:name="org.goydpi.probe.Probe" android:targetPackage="org.goydpi.probe"/>
</manifest>
XML
"$bt/aapt2" link -I "$lib" --manifest AndroidManifest.xml -o base.apk
(cd dex && zip -q ../base.apk classes*.dex)
zip -qr base.apk lib
"$bt/zipalign" -f 4 base.apk probe.apk
keytool -genkeypair -keystore test.p12 -storepass android -keypass android -alias test \
    -keyalg RSA -keysize 2048 -validity 1 -dname CN=Test
"$bt/apksigner" sign --ks test.p12 --ks-pass pass:android probe.apk
if ! timeout 240 bash -c 'until [[ $(adb shell getprop sys.boot_completed 2>/dev/null | tr -d "\r") == 1 ]]; do sleep 2; done'; then
    tail -60 boot.log
    exit 1
fi
adb shell getprop ro.build.characteristics
if [[ $1 == tv ]]; then
    adb shell pm list features | grep -F 'feature:android.software.leanback'
fi
adb shell getprop ro.build.version.sdk
adb install -t probe.apk
timeout 60 adb shell am instrument -w org.goydpi.probe/.Probe | tee result.txt
grep -F 'INSTRUMENTATION_RESULT: goydpi=PASS' result.txt
grep -F 'INSTRUMENTATION_CODE: -1' result.txt
