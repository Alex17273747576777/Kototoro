#!/usr/bin/env bash
# Runs the decode measurements on the emulator the caller already booted.
#
# Kept as a file rather than an inline `script:` block because android-emulator-runner executes that
# block with the same shell as this container's /bin/sh, and the first attempt died with exit code 2
# right after "Emulator booted" - before running anything - which is the signature of a parse
# failure, not a test failure.
#
# Why install and instrument by hand instead of `./gradlew connectedDebugAndroidTest`:
#   - AGP uninstalls the APKs when the task finishes, so by the time anything could read the result
#     files out of internal storage, `run-as` answers "unknown package" (run 47009472224);
#   - `getExternalFilesDir()` returns null on the ATD image, so the harness writes to context.filesDir
#     and only `run-as` can read it back;
#   - connectedAndroidTest also refuses an x86_64 emulator unless the ABI set is widened (that fix is
#     kept in app/build.gradle regardless, because it is a real bug).
# Driving adb directly keeps the device alive between the measurement and the copy, which is the only
# requirement that actually matters here.

set -euo pipefail

cd "$GITHUB_WORKSPACE"
WHICH="${WHICH:-both}"
ITERATIONS="${ITERATIONS:-5}"
PKG=org.skepsun.kototoro.debug
RUNNER=org.skepsun.kototoro.HiltTestRunner

echo "device:"
adb shell getprop ro.product.model
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abi

adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
# Measurement runs must not compete with the platform's own background churn.
adb shell cmd package compile -m speed -f "$PKG" >/dev/null 2>&1 || true

app_apk="$(find app/build/outputs/apk/debug -name '*x86_64*.apk' | head -1)"
test_apk="$(find app/build/outputs/apk -path '*androidTest*' -name '*.apk' | head -1)"
if [ -z "$app_apk" ] || [ -z "$test_apk" ]; then
    echo "APKs not found (app='$app_apk' test='$test_apk')" >&2
    find app/build/outputs -name '*.apk' >&2 || true
    exit 1
fi
echo "app apk:  $app_apk"
echo "test apk: $test_apk"

adb install -r -t "$app_apk"
adb install -r -t "$test_apk"

# Note that both harnesses write files with the same names; the caller collects after each one.
run_class() {
    local class_name="$1"
    echo "=== running $class_name"
    adb shell am instrument -w \
        -e class "$class_name" \
        -e iterations "$ITERATIONS" \
        "${PKG}.test/${RUNNER}" | tr -d '\r'
}

collect() {
    mkdir -p salida
    # The progress log and the error file are the difference between "the test passed" and "the test
    # measured something": on run 47012096965 both harnesses reported OK in seconds and left nothing.
    for name in production-decode.json decode-measurement.json tiled-decode.json encode-cost.json \
        auxiliary-decode.json auxiliary-measure-progress.log auxiliary-measure-error.txt \
        measure-progress.log measure-error.txt; do
        # Redirect stderr away from the file: on an earlier attempt it was captured into it, which made
        # a failed run-as look like a successful read of 52 bytes.
        if adb exec-out run-as "$PKG" cat "files/$name" > "salida/$name" 2>/dev/null \
            && [ -s "salida/$name" ]; then
            echo "collected $name"
        else
            rm -f "salida/$name"
            echo "no $name on the device"
        fi
    done
    adb logcat -d -v time -s AndroidRuntime:E TestRunner:I '*:S' > salida/logcat-test.txt 2>/dev/null || true
}

if [ "$WHICH" = "both" ] || [ "$WHICH" = "production" ]; then
    run_class org.skepsun.kototoro.perf.ProductionDecodeMeasurementTest
    collect
    # Rename, or the control run overwrites the production numbers: the two harnesses use the same
    # file names and this script runs them one after the other.
    for f in salida/*; do
        [ -e "$f" ] || continue
        mv "$f" "${f%.*}.production.${f##*.}"
    done
fi
if [ "$WHICH" = "both" ] || [ "$WHICH" = "synthetic" ]; then
    run_class org.skepsun.kototoro.perf.PageDecodeMeasurementTest
    collect
    # Its own names again; rename before the tiled run overwrites them.
    for f in salida/*; do
        [ -e "$f" ] || continue
        mv "$f" "${f%.*}.control.${f##*.}"
    done
fi
if [ "$WHICH" = "both" ] || [ "$WHICH" = "tiled" ]; then
    run_class org.skepsun.kototoro.perf.TiledDecodeMeasurementTest
    collect
    for f in salida/*; do
        [ -e "$f" ] || continue
        mv "$f" "${f%.*}.tiled.${f##*.}"
    done
fi
if [ "$WHICH" = "both" ] || [ "$WHICH" = "encode" ]; then
    run_class org.skepsun.kototoro.perf.EncodeCostMeasurementTest
    collect
    for f in salida/*; do
        [ -e "$f" ] || continue
        mv "$f" "${f%.*}.encode.${f##*.}"
    done
fi
if [ "$WHICH" = "both" ] || [ "$WHICH" = "auxiliary" ]; then
    run_class org.skepsun.kototoro.perf.AuxiliaryViewDecodeMeasurementTest
    collect
fi

echo "=== collected:"
ls -l salida/ || true
for f in salida/*.json; do
    [ -e "$f" ] || continue
    echo "--- $f"
    cat "$f"
done
