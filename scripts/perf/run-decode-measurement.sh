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
#
# The path carries the applicationIdSuffix: the debug build is org.skepsun.kototoro.debug, so the
# unscoped path ../../org.skepsun.kototoro/files/... does not exist.
mkdir -p salida
for pkg in org.skepsun.kototoro.debug org.skepsun.kototoro; do
    for f in production-decode.json decode-measurement.json; do
        remote="/sdcard/Android/data/${pkg}/files/${f}"
        if adb shell test -f "$remote" 2>/dev/null; then
            adb pull "$remote" "salida/${f}"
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
