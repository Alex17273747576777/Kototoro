#!/usr/bin/env bash
# Runs the decode measurements on the emulator the caller already booted.
#
# Kept as a file rather than an inline `script:` block because android-emulator-runner executes that
# block with /usr/bin/sh (dash), and the first attempt died with exit code 2 right after "Emulator
# booted" - before running anything - which is the signature of a parse failure, not a test failure.
# Bash is what the commands are written for, so bash is what runs them.

set -euo pipefail

WHICH="${WHICH:-both}"
ITERATIONS="${ITERATIONS:-5}"

cd "$GITHUB_WORKSPACE"
echo "device:"
adb shell getprop ro.product.model
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abi

adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0

run_class() {
    local class_name="$1"
    echo "=== running $class_name"
    ./gradlew :app:connectedDebugAndroidTest \
        -Pandroid.testInstrumentationRunnerArguments.class="${class_name}" \
        -Pandroid.testInstrumentationRunnerArguments.iterations="${ITERATIONS}" \
        -Pkototoro.abi=x86_64 \
        --no-daemon --stacktrace
}

# Production first: it is the one that answers the question this whole harness exists for.
if [ "$WHICH" = "both" ] || [ "$WHICH" = "production" ]; then
    run_class org.skepsun.kototoro.perf.ProductionDecodeMeasurementTest
fi
if [ "$WHICH" = "both" ] || [ "$WHICH" = "synthetic" ]; then
    run_class org.skepsun.kototoro.perf.PageDecodeMeasurementTest
fi

# Collect here, while the emulator is still up. A later workflow step cannot do it: the action kills
# the emulator as soon as this script returns, so `adb pull` after it fails with "device offline" and
# the artifact ends up with no measurements in it (run 47001672190).
mkdir -p salida
echo "=== what the device actually has"
adb shell ls -l /sdcard/Android/data/ || true
adb shell 'for d in /sdcard/Android/data/*/files; do echo "$d"; ls -l "$d" 2>/dev/null; done' || true
echo "=== pulling any measurement file found"
# /sdcard/Android/data is empty on the ATD image, which means getExternalFilesDir() returned null and
# the harness fell back to context.filesDir (run 47007093961). Internal storage is read through
# `run-as`, which works because the debug build is debuggable.
for remote in $(adb shell 'find /sdcard/Android/data -name "*-decode.json" -o -name "decode-measurement.json" 2>/dev/null' | tr -d '\r'); do
    echo "external: $remote"
    adb pull "$remote" "salida/$(basename "$remote")" || true
done
for pkg in org.skepsun.kototoro.debug org.skepsun.kototoro; do
    echo "run-as $pkg:"
    adb shell run-as "$pkg" ls -l files 2>/dev/null || true
    for name in production-decode.json decode-measurement.json; do
        [ -e "salida/$name" ] && continue
        if adb exec-out run-as "$pkg" cat "files/$name" > "salida/$name" 2>/dev/null && [ -s "salida/$name" ]; then
            echo "internal: ${pkg}/files/${name}"
        else
            rm -f "salida/$name"
        fi
    done
done
echo "=== collected:"
ls -l salida/ || true
for f in salida/*.json; do
    [ -e "$f" ] || continue
    echo "--- $f"
    cat "$f"
done
