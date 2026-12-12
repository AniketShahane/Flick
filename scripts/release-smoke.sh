#!/usr/bin/env bash
# Starts the release builds of both apps on the emulator adb reaches and checks they run: the
# TV app must bind its control server and answer a `negotiate`, the phone app must start and
# stay up. Release builds are minified and nothing else runs one before the phone installs it
# by itself (docs/design/phone-updates.md), so a keep rule that broke Ktor would otherwise be
# found on the TV. CI only: it installs and opens Flick on whatever device is attached.
set -euo pipefail

phone_apk=${1:?usage: release-smoke.sh <phone-release.apk> <tv-release.apk>}
tv_apk=${2:?usage: release-smoke.sh <phone-release.apk> <tv-release.apk>}
PHONE=com.flick.sender
TV=com.flick.receiver

fail() {
  echo "::error title=Release smoke test::$1"
  echo "::group::Device log"
  adb logcat -d -b crash | tail -n 80 || true
  adb logcat -d -s FlickTV:V FlickPhone:V FlickJournal:V AndroidRuntime:E | tail -n 200 || true
  echo "::endgroup::"
  exit 1
}

# The crash buffer names the process on the line after "FATAL EXCEPTION". Read whole first: a
# grep that stops at its first match would fail the pipe, and that would read as "no crash".
crashed() {
  local log
  log=$(adb logcat -d -b crash || true)
  grep -q "Process: $1" <<< "$log"
}

running() { [ -n "$(adb shell pidof "$1" | tr -d '\r')" ]; }

start() { # package
  adb shell am start -W -n "$1/.MainActivity" > /dev/null
}

echo "== TV app =="
adb logcat -c
adb logcat -b crash -c || true
adb install -r "$tv_apk"
start "$TV"

# "[bind] started host=<address> port=<port> tier=<tier>", logged at info so a release build keeps
# it. The newest one: the TV moves its server when its address changes.
bound() {
  adb logcat -d -s FlickTV:I | sed -n 's/.*\[bind\] started host=\([0-9.]*\) port=\([0-9]*\).*/\1 \2/p' | tail -n 1
}

bind=""
for _ in $(seq 1 30); do
  if crashed "$TV"; then fail "The TV app crashed while starting."; fi
  bind=$(bound)
  [ -n "$bind" ] && break
  sleep 2
done
[ -n "$bind" ] || fail "The TV app never bound its control server."
echo "The TV app bound its control server."

# One masked text frame with an all-zero mask, so the payload goes out as written. The TV pins
# the Host header to its own address and takes only private peers, so the probe runs on the
# device and dials that address.
nonce=AAAAAAAAAAAAAAAAAAAAAA
negotiate='{"t":"negotiate","v":2,"minV":2,"maxV":2,"clientNonce":"'$nonce'"}'
length=$(printf '%s' "$negotiate" | wc -c)
[ "$length" -lt 126 ] || fail "The probe frame no longer fits a short WebSocket frame."
frame_head=$(printf '\\x81\\x%02x\\x00\\x00\\x00\\x00' $((0x80 | length)))
answer=$(mktemp)
answered=false
# An emulator brings up a second interface moments after its first, and the TV then rebinds to
# it, so the binding is read again before every attempt: one read at the start dialled an
# address the server had already left.
for _ in 1 2 3 4 5; do
  bind=$(bound)
  host=${bind% *}
  port=${bind#* }
  {
    printf 'GET /control HTTP/1.1\r\nHost: %s:%s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n' "$host" "$port"
    printf 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n'
    sleep 1
    # shellcheck disable=SC2059
    printf "$frame_head"
    printf '%s' "$negotiate"
    sleep 3
  } 2> /dev/null | timeout 30 adb shell -T "toybox nc -w 5 $host $port" > "$answer" 2> /dev/null || true
  if grep -a -q '^HTTP/1.1 101' "$answer" && grep -a -q '"t":"negotiated"' "$answer" && grep -a -q "\"clientNonce\":\"$nonce\"" "$answer"; then
    answered=true
    break
  fi
  sleep 2
done
if [ "$answered" != true ]; then
  echo "The TV at $host:$port answered:"
  head -c 600 "$answer" | tr -c '[:print:]\n' '.' || true
  fail "The TV app did not answer a control handshake."
fi
echo "The TV app upgraded the socket and answered negotiate."
crashed "$TV" && fail "The TV app crashed after the handshake."
running "$TV" || fail "The TV app is not running after the handshake."

echo "== Phone app =="
adb install -r "$phone_apk"
start "$PHONE"
keys=""
for _ in $(seq 1 15); do
  if crashed "$PHONE"; then fail "The phone app crashed while starting."; fi
  keys=$(adb logcat -d -s FlickPhone:I | grep -o '\[keys\] tmdb=[a-z]* opensubtitles=[a-z]*' | tail -n 1 || true)
  [ -n "$keys" ] && break
  sleep 2
done
[ -n "$keys" ] || fail "The phone app never logged where its API keys came from."
echo "Phone: $keys"
# Long enough for the first screen, the library read and the coordinator's start-up work.
sleep 15
crashed "$PHONE" && fail "The phone app crashed after starting."
running "$PHONE" || fail "The phone app is not running after starting."
echo "Both release builds start and stay up."
