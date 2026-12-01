#!/usr/bin/env bash
# Release smoke run (Plan 9): installs an APK on the EMULATOR ONLY and drives the app through
# an "Open with" import, a workflow with a SCRIPT step and a form step, and its History record. It proves that R8 left
# what the release build needs (scripts, serialization, Room, Compose). Exit 0 = every check passed.
#
#   tools/release-smoke.sh [apk]     (default: app/build/outputs/apk/release/app-release.apk)
#
# The app's data on the emulator is deleted (uninstall first; on success the release build is uninstalled again, since
# its signature would block installing the debug build). Never point it at a real device.
set -euo pipefail

SERIAL=emulator-5554
export MSYS_NO_PATHCONV=1
ADB="${ADB:-$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
winpath() { if command -v cygpath >/dev/null; then cygpath -w "$1"; else echo "$1"; fi; } # adb.exe needs Windows paths
APK="${1:-$ROOT/app/build/outputs/apk/release/app-release.apk}"
WF="$ROOT/tools/release-smoke/Release_Smoke.WFmaster"
PKG=com.trajectorypro.solo
TMP="$(mktemp -d)"

fail() { echo "SMOKE FAIL: $*" >&2; "$ADB" -s $SERIAL exec-out screencap -p > "$TMP/fail.png" 2>/dev/null && echo "screenshot: $TMP/fail.png" >&2; exit 1; }
a() { "$ADB" -s $SERIAL "$@"; }

[ "$(a get-state 2>/dev/null)" = "device" ] || fail "$SERIAL is not connected"
[ -f "$APK" ] || fail "no APK at $APK"

dump() { a shell uiautomator dump /data/local/tmp/smoke-ui.xml >/dev/null 2>&1; a shell cat /data/local/tmp/smoke-ui.xml 2>/dev/null; }

# Centre of the first node whose text or content-desc is exactly $1 ("desc:X": content-desc only), or empty.
find_node() {
  dump | python -I -c '
import re, sys
x = sys.stdin.read(); t = sys.argv[1]
desc_only = t.startswith("desc:"); t = t[5:] if desc_only else t
for m in re.finditer(r"<node [^>]*>", x):
    n = m.group(0)
    if (not desc_only and f"text=\"{t}\"" in n) or f"content-desc=\"{t}\"" in n:
        a, b, c, d = map(int, re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", n).groups())
        print((a + c) // 2, (b + d) // 2); break
' "$1"
}

# wait_for TEXT [seconds]: until a node shows TEXT.
wait_for() {
  local t="$1" s="${2:-20}"
  for _ in $(seq 1 "$s"); do [ -n "$(find_node "$t")" ] && return 0; sleep 1; done
  fail "\"$t\" did not appear within ${s}s"
}

# wait_for_part TEXT [seconds]: until some node's text contains TEXT.
wait_for_part() {
  local t="$1" s="${2:-20}"
  for _ in $(seq 1 "$s"); do dump | grep -qF "$t" && return 0; sleep 1; done
  fail "no text containing \"$t\" within ${s}s"
}

tap() { wait_for "$1" "${2:-20}"; local xy; xy=$(find_node "$1"); a shell input tap $xy; sleep 1; }
tap_if() { local xy; xy=$(find_node "$1"); [ -n "$xy" ] && { a shell input tap $xy; sleep 1; }; return 0; }

echo "1. install $(basename "$APK")"
a uninstall $PKG >/dev/null 2>&1 || true
a install "$(winpath "$APK")" >/dev/null || fail "install"
a logcat -c
a shell pm grant $PKG android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true

echo "2. open the smoke workflow with the app (VIEW intent)"
a push "$(winpath "$WF")" /data/local/tmp/Release_Smoke.WFmaster >/dev/null
a shell chmod 644 /data/local/tmp/Release_Smoke.WFmaster
a shell am start -a android.intent.action.VIEW -d file:///data/local/tmp/Release_Smoke.WFmaster -t application/json -n $PKG/.MainActivity >/dev/null
tap "Import" 30
tap "OK"

echo "3. start it: the SCRIPT step runs, then the form shows"
tap "Release Smoke"
tap "Start"
tap "Start"
wait_for "Smoke Note" 30
tap "desc:Smoke Note"   # the field itself (its content-desc), not the label above it
a shell input text "release-ok"
a shell input keyevent 111 >/dev/null 2>&1 || true
tap "Continue"
wait_for_part "This run has finished: Completed" 30

echo "4. History shows the script's output and the entered value"
tap "View in History"
wait_for_part "Smoke.Greeting = smoke-42" 20
wait_for_part "Entered: Smoke Note = release-ok" 20

echo "5. no crash, no stripped class"
a logcat -d > "$TMP/logcat.txt"
if grep -E "FATAL EXCEPTION|ClassNotFoundException|NoSuchMethodError|NoSuchFieldError|SerializationException" "$TMP/logcat.txt" | grep -q .; then
  grep -E -A5 "FATAL EXCEPTION|ClassNotFoundException|NoSuchMethodError|NoSuchFieldError|SerializationException" "$TMP/logcat.txt" | head -40 >&2
  fail "the log shows a crash or a stripped class ($TMP/logcat.txt)"
fi
# The release build's signature blocks the debug build and its device tests: leave the emulator without it.
a uninstall $PKG >/dev/null 2>&1 || true
echo "SMOKE OK"
