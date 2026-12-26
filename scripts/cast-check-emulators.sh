#!/usr/bin/env bash
# Boots the two emulators the cast check runs on (scripts/cast-check.py) and leaves each with
# one network: the emulators' shared Wi-Fi. CI only.
#
# Emulator 36.5 and later put every emulator on one runner on the same virtual Wi-Fi, where NSD
# works between them, so the phone finds the TV the way it does at home. Each image also brings
# up a second interface, eth0, whose address is the same on both and reaches neither: the TV
# app serves on the first private address it finds, so eth0 is taken down before it starts.
#
# The TV is a Google APIs image shaped like a 1080p TV. Google's Android TV images join no
# shared Wi-Fi (Ethernet only, and no root to take it down), and on API 34 the emulator dropped
# off adb once the TV app started; the API 36 image runs it.
set -euo pipefail

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
PHONE_IMAGE="system-images;android-34;google_apis;x86_64"
TV_IMAGE="system-images;android-36;google_apis;x86_64"
PHONE=emulator-5554
TV=emulator-5556
export PATH="$SDK/platform-tools:$PATH"
export ANDROID_AVD_HOME="$HOME/.android/avd"

yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --licenses > /dev/null || true
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" "emulator" "platform-tools" "$PHONE_IMAGE" "$TV_IMAGE" > /dev/null || true
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n flick-phone -k "$PHONE_IMAGE" -d pixel_6 --force > /dev/null
echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n flick-tv -k "$TV_IMAGE" -d tv_1080p --force > /dev/null
# The runner has four cores, so two each keeps the guests' virtual CPUs from outnumbering
# them. The phone draws at 720x1600, the Pixel 6's 411 dp width at a third fewer pixels a
# side, because both screens are drawn in software.
set_avd() { # avd key=value...
  local ini="$ANDROID_AVD_HOME/$1.avd/config.ini"
  shift
  for kv in "$@"; do
    sed -i "/^${kv%%=*}=/d" "$ini"
    echo "$kv" >> "$ini"
  done
}
set_avd flick-phone hw.cpu.ncore=2 hw.lcd.width=720 hw.lcd.height=1600 hw.lcd.density=280 skin.name=720x1600
set_avd flick-tv hw.cpu.ncore=2
grep -H -E '^(hw\.cpu\.ncore|hw\.ramSize|hw\.lcd\.(width|height|density)|skin\.name)=' "$ANDROID_AVD_HOME"/flick-*.avd/config.ini
echo "runner: $(nproc) cores, $(free -m | awk '/^Mem:/ {print $2}') MB"
# A user-build image trusts only the host key the emulator hands it at boot, and the emulator
# hands none unless adb has already made ~/.android/adbkey.
adb start-server

# No audio device: with one, a headless emulator's audio sink, which is the TV player's clock,
# can stall. swangle_indirect, not swiftshader_indirect: with the older renderer the TV emulator
# froze or exited at the film's first frame in 5 of 6 runs, whatever the film's codec; with this
# one, in none of 6.
#
# Even so the TV's player stops for a fraction of a second about once a second: its playback
# thread runs late on these guests (gaps of 0.2-2 s), and Media3 counts the audio renderer ready
# only while the AudioTrack holds unplayed audio (363 ms here). The film's frame rate, the phone's
# cores or priority and the audio device made no difference, so the checks allow for it.
boot() { # avd port log
  nohup "$SDK/emulator/emulator" -avd "$1" -port "$2" -no-window -no-audio -no-boot-anim -no-snapshot -no-metrics \
    -gpu swangle_indirect -camera-back none -camera-front none > "$3" 2>&1 &
  echo $!
}

booted() { [ "$(adb -s "$1" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r')" = "1" ]; }

# An emulator that died leaves adb waiting for ever, so the wait watches the processes too.
await_boot() { # serial pid log
  for _ in $(seq 1 200); do
    if ! kill -0 "$2" 2> /dev/null; then echo "$1 exited while booting."; tail -n 40 "$3"; return 1; fi
    if booted "$1"; then return 0; fi
    sleep 3
  done
  echo "$1 never finished booting."; tail -n 40 "$3"; return 1
}

start_both() {
  phone_pid=$(boot flick-phone 5554 phone-emulator.log)
  tv_pid=$(boot flick-tv 5556 tv-emulator.log)
  await_boot "$PHONE" "$phone_pid" phone-emulator.log && await_boot "$TV" "$tv_pid" tv-emulator.log
}

# A failed boot is the runner's, not Flick's: one fresh try, then give up.
if ! start_both; then
  echo "::warning title=Cast check::An emulator failed to boot; trying once more."
  adb devices
  for serial in "$PHONE" "$TV"; do adb -s "$serial" emu kill > /dev/null 2>&1 || true; done
  pkill -f qemu-system || true
  sleep 10
  start_both
fi

for serial in "$PHONE" "$TV"; do
  adb -s "$serial" shell input keyevent 82
  adb -s "$serial" shell settings put global window_animation_scale 0
  adb -s "$serial" shell settings put global transition_animation_scale 0
  adb -s "$serial" shell settings put global animator_duration_scale 0
  adb -s "$serial" shell settings put global hide_error_dialogs 1
  adb -s "$serial" shell svc power stayon true
  adb -s "$serial" shell svc data disable || true
done

# adbd restarts to become root, and the request itself can report the closing connection.
for serial in "$PHONE" "$TV"; do
  for _ in $(seq 1 5); do
    adb -s "$serial" root > /dev/null 2>&1 || true
    adb -s "$serial" wait-for-device
    [ "$(adb -s "$serial" shell id -u 2> /dev/null | tr -d '\r')" = "0" ] && break
    sleep 3
  done
  if [ "$(adb -s "$serial" shell id -u 2> /dev/null | tr -d '\r')" != "0" ]; then
    echo "::error title=Cast check::adb could not become root on $serial, so its eth0 cannot be taken down."
    exit 1
  fi
  for _ in $(seq 1 30); do booted "$serial" && break; sleep 2; done
  adb -s "$serial" logcat -G 16M || true
done

ipv4s() { adb -s "$1" shell ip -4 -o addr show up 2> /dev/null | awk '$2 != "lo" {print $2 "=" $4}' | tr '\n' ' '; }

# eth0 comes up anywhere up to a minute after boot; it is taken down once it has, and stays down.
for serial in "$PHONE" "$TV"; do
  for _ in $(seq 1 60); do
    adb -s "$serial" shell ip -4 -o addr show eth0 2> /dev/null | grep -q inet && break
    sleep 2
  done
  adb -s "$serial" shell ip -4 -o addr show eth0 2> /dev/null | grep -q inet ||
    echo "::warning title=Cast check::$serial brought up no eth0 within two minutes; the cast check takes it down if it appears later."
  adb -s "$serial" shell ip link set eth0 down 2> /dev/null || true
done
sleep 5
for serial in "$PHONE" "$TV"; do
  nets=$(ipv4s "$serial")
  echo "$serial: $nets"
  # shellcheck disable=SC2086 # one word per interface
  set -- $nets
  if [ $# -ne 1 ] || [[ $1 != wlan0=* ]]; then
    echo "::error title=Cast check::$serial should have exactly one network, its Wi-Fi, and has: ${nets:-none}"
    exit 1
  fi
done
