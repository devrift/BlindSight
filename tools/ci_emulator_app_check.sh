#!/usr/bin/env bash
# Exercise the installed APK in an Android emulator. The caller supplies the
# currently published APK and the candidate. EXPECT_COMPATIBLE=true asserts a
# real in-place upgrade; false asserts the exact signature-conflict failure so
# a future CI key change cannot silently ship a broken update path.
set -eu
trap 'rc=$?; echo "::error::emulator check failed at line $LINENO: $BASH_COMMAND (exit $rc)"; trap - ERR; exit $rc' ERR

BASELINE="$1"
CANDIDATE="$2"
PACKAGE="com.blindsight.companion"
EXPECTED_COMPATIBLE="${EXPECT_COMPATIBLE:-false}"
UI_XML=/tmp/blindsight-ui.xml

dump_ui() {
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1 || return 1
    adb shell cat /sdcard/ui.xml > "$UI_XML"
}

wait_for_boot() {
    for _ in $(seq 1 90); do
        if [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
            return 0
        fi
        sleep 2
    done
    echo "emulator did not finish booting"
    return 1
}

wait_for_boot
adb shell input keyevent KEYCODE_WAKEUP || true
adb install "$BASELINE"
BASE_VERSION="$(adb shell dumpsys package "$PACKAGE" | tr -d '\r' | grep 'versionCode' | tail -n 1)"
echo "Installed baseline: $BASE_VERSION"

# The expected signature-transition failure must not trip the ERR trap.
if UPDATE_OUTPUT="$(adb install -r "$CANDIDATE" 2>&1)"; then
    UPDATE_RC=0
else
    UPDATE_RC=$?
fi
echo "----- adb install -r output (exit $UPDATE_RC) -----"
echo "$UPDATE_OUTPUT"
echo "---------------------------------------------------"

if [ "$EXPECTED_COMPATIBLE" = "true" ]; then
    if [ $UPDATE_RC -ne 0 ]; then
        echo "expected an in-place upgrade to succeed"
        exit 1
    fi
    echo "in-place upgrade succeeded"
else
    if [ $UPDATE_RC -eq 0 ]; then
        echo "expected the known signing-key transition to be refused"
        exit 1
    fi
    if ! grep -Eq 'INSTALL_FAILED_UPDATE_INCOMPATIBLE|INSTALL_FAILED_SHARED_USER_INCOMPATIBLE|signatures do not match|INSTALL_FAILED_VERSION_DOWNGRADE' <<<"$UPDATE_OUTPUT"; then
        echo "install failed for an unexpected reason"
        exit 1
    fi
    echo "Android refused the old-key upgrade as expected; reinstalling candidate for UI checks"
    adb uninstall "$PACKAGE"
    adb install "$CANDIDATE"
fi

for permission in CAMERA RECORD_AUDIO ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION READ_CONTACTS CALL_PHONE BLUETOOTH_SCAN BLUETOOTH_CONNECT; do
    adb shell pm grant "$PACKAGE" "android.permission.$permission" 2>/dev/null || true
done

# The Kotlin package (com.example) differs from the application id
# (com.blindsight.companion), so resolving "$PACKAGE/.MainActivity" would target
# a class that does not exist. Ask Android for the launcher activity instead.
adb shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null

FOUND_READY=false
for _ in $(seq 1 30); do
    sleep 2
    dump_ui || continue
    if grep -q "Glasses not connected" "$UI_XML"; then
        FOUND_READY=true
        break
    fi
done
if [ "$FOUND_READY" != true ]; then
    echo "app did not render its connection state"
    cat "$UI_XML" 2>/dev/null || true
    exit 1
fi

echo "----- idle UI text -----"
python3 - "$UI_XML" <<'PY'
import sys
import xml.etree.ElementTree as ET
for node in ET.parse(sys.argv[1]).getroot().iter("node"):
    label = node.attrib.get("text", "") or node.attrib.get("content-desc", "")
    if label:
        print(label)
PY
echo "-------------------------"

grep -q "Glasses not connected\." "$UI_XML"
if grep -q "Hey BlindSight" "$UI_XML"; then
    echo "the UI still advertises a wake phrase"
    exit 1
fi
if grep -q "Listening… Speak your question" "$UI_XML"; then
    echo "the app opened the microphone without a tap"
    exit 1
fi

read -r TAP_X TAP_Y < <(python3 tools/ci_ui_find.py "$UI_XML" "Tap to talk or resume")
echo "Tapping the center control at $TAP_X,$TAP_Y"
adb shell input tap "$TAP_X" "$TAP_Y"
sleep 4
dump_ui
if ! grep -q "Listening" "$UI_XML"; then
    # A tap during the launch greeting first stops speech. The second tap is
    # the actual request; no tap should ever be needed to re-arm a recognizer.
    adb shell input tap "$TAP_X" "$TAP_Y"
    sleep 4
    dump_ui
fi
if ! grep -q "Listening" "$UI_XML"; then
    echo "tap did not start a recognition session"
    cat "$UI_XML"
    exit 1
fi
echo "tap started exactly one recognition session"

# The recognizer timeout is 15 s. Waiting longer proves the session ended and
# was not re-armed by a no-match/error callback.
sleep 19
dump_ui
if grep -Eq "Listening… Speak your question|Processing your words" "$UI_XML"; then
    echo "microphone is still active after the tap session should have ended"
    cat "$UI_XML"
    exit 1
fi
echo "microphone returned to idle and stayed idle"

# Camera: double-tap the same center control and require a real, hosted
# vision answer for the frame captured by the emulator. This is deliberately
# after the tap-only test so a camera response cannot hide an always-on mic.
dump_ui || true
read -r VISION_X VISION_Y < <(python3 tools/ci_ui_find.py "$UI_XML" "Tap Lower Glass to Talk")
echo "Double-tapping the lower glass at $VISION_X,$VISION_Y"
adb shell input tap "$VISION_X" "$VISION_Y"
sleep 0.20
adb shell input tap "$VISION_X" "$VISION_Y"
VISION_RESULT=""
for _ in $(seq 1 35); do
    sleep 2
    dump_ui || continue
    if grep -q "Could not analyze the camera view" "$UI_XML"; then
        VISION_RESULT="failed"
        break
    fi
    if grep -q "Using your mobile back camera: " "$UI_XML"; then
        VISION_RESULT="answered"
        break
    fi
    if grep -q "Smart glasses and mobile camera are not connected" "$UI_XML"; then
        VISION_RESULT="no_camera"
        break
    fi
done
if [ "$VISION_RESULT" != answered ]; then
    echo "camera analysis did not produce a hosted vision answer ($VISION_RESULT)"
    cat "$UI_XML" 2>/dev/null || true
    adb logcat -d -s CompanionRepository:W CameraHelper:W AndroidRuntime:E | tail -120 || true
    exit 1
fi
echo "camera frame received a hosted vision answer"

CRASH_LOG="$(adb logcat -d -s AndroidRuntime:E)"
if grep -q "FATAL EXCEPTION" <<<"$CRASH_LOG"; then
    echo "app crashed during the UI check"
    tail -80 <<<"$CRASH_LOG"
    exit 1
fi
echo "no AndroidRuntime crash"
