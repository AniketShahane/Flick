#!/usr/bin/env python3
"""A real cast from a phone emulator to a TV emulator, step by step: pair, play, seek, skip,
subtitles, audio track, stop and resume. CI only; the release workflow publishes nothing this
fails on (.github/workflows/cast-check.yml).

The phone side is driven through the phone app's own screens by the :e2e UiAutomator phases
(e2e/src/main/java/com/flick/e2e). Every TV-side claim is checked here, from the TV itself:
its media session for what the player is doing, its log for what it was asked, and its screen
for what it drew. What the phone shows is the TV's own report, so it proves nothing alone.
"""

import argparse
import base64
import os
import tempfile
import re
import shlex
import struct
import subprocess
import sys
import threading
import time
import zlib

PHONE_PKG = "com.flick.sender"
TV_PKG = "com.flick.receiver"
E2E_PKG = "com.flick.e2e"
RUNNER = E2E_PKG + "/androidx.test.runner.AndroidJUnitRunner"
FILM = "Flick.Test.Film.2024.mp4"
SUBTITLE = "Flick.Test.Film.2024.en.srt"
# What the library shows for FILM in a build without a TMDB key (VideoNames).
FILM_TITLE = "Flick Test Film (2024)"
SEEK_FRACTION = "0.2"
PAUSED = 2
PLAYING = 3
BUFFERING = 6


class CheckFailed(Exception):
    pass


class Device:
    def __init__(self, serial, name):
        self.serial = serial
        self.name = name
        self.marks = {}
        self.capture = None

    # A device that freezes answers no adb call afterwards, so its log is kept as it is written.
    def start_capture(self, folder):
        path = os.path.join(folder, f"{self.name.lower()}-logcat.txt")
        out = open(path, "w", encoding="utf-8", errors="replace")
        subprocess.Popen(
            ["adb", "-s", self.serial, "logcat", "-v", "epoch", "FlickTV:V", "FlickPhone:V", "FlickJournal:V",
             "AndroidRuntime:E", "ActivityManager:W", "MediaCodec:E", "ExoPlayerImplInternal:E",
             "DefaultAudioSink:W", "AudioTrack:W", "MediaCodecRenderer:W", "MediaCodecVideoRenderer:W", "*:S"],
            stdout=out, stderr=subprocess.STDOUT,
        )
        self.capture = path

    def captured(self):
        if not self.capture:
            return []
        with open(self.capture, encoding="utf-8", errors="replace") as f:
            return f.read().splitlines()

    def adb(self, *args, timeout=120, check=True, binary=False):
        try:
            done = subprocess.run(
                ["adb", "-s", self.serial, *args],
                capture_output=True, timeout=timeout,
            )
        except subprocess.TimeoutExpired:
            raise CheckFailed(f"adb {' '.join(args[:3])} on the {self.name} did not answer within {timeout} s")
        if check and done.returncode != 0:
            raise CheckFailed(
                f"adb {' '.join(args[:3])} on the {self.name} failed: "
                + done.stderr.decode(errors="replace").strip()[-400:]
            )
        return done.stdout if binary else done.stdout.decode(errors="replace")

    def shell(self, command, timeout=120, check=True):
        return self.adb("shell", command, timeout=timeout, check=check)

    def flick_log(self, since=None):
        tag = "FlickTV" if self.name == "TV" else "FlickPhone"
        window = ["-T", since] if since else []
        return self.adb("logcat", "-d", "-v", "epoch", *window, "-s", f"{tag}:V", "FlickJournal:V", check=False).splitlines()

    # By the device's clock, not by line count: the log is a ring, and on these images every
    # tag logs verbosely, so a count taken earlier can point past what is left of it.
    def mark(self, key):
        now = self.shell("date +%s.%N", check=False).strip()
        if not re.fullmatch(r"\d+\.\d{3,}", now):
            raise CheckFailed(f"the {self.name}'s clock read \"{now}\"")
        self.marks[key] = now[:now.index(".") + 4]

    def log_since(self, key):
        return self.flick_log(self.marks.get(key))


def say(message):
    print(message, flush=True)


def wait_for(what, timeout, probe, interval=1.0):
    """Polls probe() -> (done, observation) until done, else fails naming the last observation."""
    deadline = time.monotonic() + timeout
    seen = None
    while True:
        done, seen = probe()
        if done:
            return seen
        if time.monotonic() >= deadline:
            raise CheckFailed(f"{what} (after {timeout} s: {seen})")
        time.sleep(interval)


# --- the phone, through the :e2e phases ---------------------------------------------------


def instrument(device, cls, method, args=None, timeout=210):
    extras = " ".join(f"-e {k} {shlex.quote(v)}" for k, v in (args or {}).items())
    command = f"am instrument -r -w -e class {E2E_PKG}.{cls}#{method} {extras} {RUNNER}"
    out = device.shell(command, timeout=timeout, check=False)
    statuses = dict(re.findall(r"^INSTRUMENTATION_STATUS: flick\.(\w+)=(.*?)\r?$", out, re.M))
    if re.search(r"^OK \(1 test\)", out, re.M):
        return statuses
    stack = re.search(r"INSTRUMENTATION_STATUS: stack=(.*?)(?:\n\s+at |\nINSTRUMENTATION_)", out, re.S)
    if stack:
        reason = stack.group(1).strip()
        reason = re.sub(r"^(?:com\.flick\.e2e\.StepFailure|java\.lang\.AssertionError): ", "", reason)
    else:
        crash = re.search(r"INSTRUMENTATION_RESULT: shortMsg=(.*)", out)
        reason = crash.group(1).strip() if crash else out.strip()[-600:]
    raise CheckFailed(f"{cls}.{method} on the {device.name}: {reason}")


# --- the TV, from the TV ------------------------------------------------------------------

SESSION_STATE = re.compile(
    r"state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)\)?, position=(-?\d+), buffered position=-?\d+, "
    r"speed=([-\d.]+), updated=(\d+)"
)


def tv_playback(tv):
    """(state, position ms) of the TV app's active media session, or None without one.

    A session reports its position when something changes and the time it did, so the
    position now is extrapolated from there at the reported speed, as any controller does.
    """
    out = tv.shell("cat /proc/uptime; dumpsys media_session", check=False)
    try:
        now_ms = float(out.split()[0]) * 1000.0
    except (IndexError, ValueError):
        return None
    for match in re.finditer(r"package=" + re.escape(TV_PKG) + r"\s", out):
        block = out[match.end():]
        header = re.search(r"\n\s*\S+ \S+/\S+ \(userId=\d+\)", block)
        if header:
            block = block[:header.start()]
        if not re.search(r"active=true", block):
            continue
        state = SESSION_STATE.search(block)
        if not state:
            continue
        code, position, speed, updated = int(state.group(1)), int(state.group(2)), float(state.group(3)), int(state.group(4))
        if code == PLAYING and speed > 0:
            position += int((now_ms - updated) * speed)
        return code, position
    return None


def fmt(ms):
    if ms is None:
        return "nothing"
    s = int(ms // 1000)
    return f"{s // 60}:{s % 60:02d}"


def await_tv_playing(tv, what, timeout=60):
    """The TV's player is playing and the picture on its screen is moving.

    The session's position is extrapolated between player events, so it moves with the clock
    whatever the picture does; the moving pattern in the film's top corner is what shows frames
    are really being drawn. The emulator TV stops to refill its audio about once a second (see
    scripts/cast-check-emulators.sh), so a session caught buffering counts too, as long as the
    film moved on between the two readings."""
    def probe():
        first = tv_playback(tv)
        if not first or first[0] not in (PLAYING, BUFFERING):
            return False, f"the TV's player state is {describe(first)}"
        changed = picture_change(tv)
        second = tv_playback(tv)
        if not second or second[0] not in (PLAYING, BUFFERING):
            return False, f"the TV's player state is {describe(second)}"
        if changed < 0.10:
            return False, f"the TV says it is {describe(second)} but its picture is still ({changed:.1%} of the film's moving corner changed)"
        if second[0] != PLAYING and second[1] <= first[1]:
            return False, f"the TV's player state is {describe(second)}, and its position did not move"
        return True, second[1]
    return wait_for(what, timeout, probe, interval=1.0)


def picture_change(tv):
    """The share of the film's moving corner that differs between two screens a second apart.

    The film is 640x360 with its moving pattern at (16, 16)-(176, 106), drawn full screen."""
    def corner():
        width, height, px = raw_screen(tv)
        scale = width / 640.0
        x0, x1 = int(20 * scale), int(172 * scale)
        y0, y1 = int(20 * scale), int(102 * scale)
        return [bytes(px[(y * width + x0) * 4:(y * width + x1) * 4]) for y in range(y0, y1, 4)]
    a = corner()
    time.sleep(1.0)
    b = corner()
    total = changed = 0
    for row_a, row_b in zip(a, b):
        for i in range(0, min(len(row_a), len(row_b)) - 3, 16):
            total += 1
            if abs(row_a[i] - row_b[i]) + abs(row_a[i + 1] - row_b[i + 1]) + abs(row_a[i + 2] - row_b[i + 2]) > 60:
                changed += 1
    return changed / total if total else 0.0


STATE_NAMES = {0: "none", 1: "stopped", 2: "paused", 3: "playing", 6: "buffering", 7: "error", 8: "connecting"}


def describe(playback):
    if playback is None:
        return "no active media session"
    return f"{STATE_NAMES.get(playback[0], playback[0])} at {fmt(playback[1])}"


def raw_screen(device):
    """(width, height, RGBA bytes) from a raw screencap: no PNG to decode."""
    data = device.adb("exec-out", "screencap", timeout=45, binary=True)
    if len(data) < 16:
        raise CheckFailed(f"the {device.name}'s screencap returned {len(data)} bytes")
    width, height, pixel_format = struct.unpack_from("<III", data, 0)
    pixels = width * height * 4
    header = len(data) - pixels
    if pixel_format != 1 or header not in (12, 16):
        raise CheckFailed(f"the {device.name}'s screencap is not RGBA_8888 ({width}x{height} format {pixel_format})")
    return width, height, memoryview(data)[header:]


def bright_in_subtitle_area(tv):
    """Grey to white pixels in the top centre of the TV screen, where the test SRT places its cues
    (scripts/cast-check-media.sh), sampled every other pixel and row. A cue is white (255), about
    156 while the TV's controls dim the picture and about 100 while the buffering card dims it
    further; the film there is a flat 24 or darker. The phone's name ends to the left of this area
    and the Wi-Fi note starts to the right."""
    width, height, px = raw_screen(tv)
    count = 0
    for y in range(int(height * 0.05), int(height * 0.20), 2):
        row = px[(y * width) * 4:(y * width + width) * 4]
        for x in range(int(width * 0.42) * 4, int(width * 0.61) * 4, 8):
            if row[x] >= 56 and row[x + 1] >= 56 and row[x + 2] >= 56:
                count += 1
    return count


def swinging(counts):
    """The test SRT alternates a long line and a dot at irregular intervals, so drawn subtitles
    make the bright area go high, low and high again (or low, high, low) whenever the screen is
    read. A notice, the TV's controls fading out or anything else on screen swings at most once."""
    top = max(counts)
    if top < 400:
        return False
    marks = ["H" if c >= 0.6 * top else "L" if c <= 0.35 * top else "?" for c in counts]
    levels = [m for m in marks if m != "?"]
    return sum(1 for a, b in zip(levels, levels[1:]) if a != b) >= 2


def subtitle_swings(tv, readings=5):
    counts = [bright_in_subtitle_area(tv) for _ in range(readings)]
    return swinging(counts), counts


def await_subtitles_drawn(tv, what, timeout=120):
    """Reads the screen until the swings show. One reading of the emulator TV can take five
    seconds, and its stuttering player can hold one cue for many seconds, so the swings are
    counted across the whole wait."""
    deadline = time.monotonic() + timeout
    counts = []
    while True:
        counts.append(bright_in_subtitle_area(tv))
        if swinging(counts):
            return counts
        if time.monotonic() >= deadline:
            raise CheckFailed(f"{what} (after {timeout} s, {len(counts)} readings: {counts[-12:]})")
        time.sleep(0.3)


# --- failure evidence ---------------------------------------------------------------------


def png_quarter(device):
    """The screen at a quarter of its size as a PNG, for a person reading a failed run."""
    width, height, px = raw_screen(device)
    w, h = width // 4, height // 4
    rows = bytearray()
    for y in range(h):
        rows.append(0)
        base = (y * 4) * width * 4
        for x in range(w):
            i = base + x * 16
            rows += px[i:i + 3]
    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xFFFFFFFF)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(rows), 9)) + chunk(b"IEND", b""))


def screen_text(device):
    out = device.shell("uiautomator dump /data/local/tmp/flick-ui.xml > /dev/null 2>&1; cat /data/local/tmp/flick-ui.xml", timeout=45, check=False)
    texts = re.findall(r'(?:text|content-desc)="([^"]+)"', out)
    return " | ".join(t for t in texts if not re.fullmatch(r"\d| ", t))[:3000] or "(nothing readable)"


REBUFFER = re.compile(r"\[player\] rebuffer (start|end)|FlickJournal: \S+ rebuffer_(start|end)")


def say_group(title, body):
    say(f"::group::{title}")
    try:
        say(body() if callable(body) else body)
    except Exception as problem:  # evidence is best effort, one piece at a time
        say(f"(unavailable: {problem})")
    say("::endgroup::")


def rebuffer_context(lines):
    shown = []
    for i, line in enumerate(lines):
        if "[player] rebuffer start" in line:
            shown += lines[max(0, i - 4):i + 1] + ["--"]
            if len(shown) > 20 * 6:
                break
    return "\n".join(shown)


def busiest(device):
    """The device's busiest processes over two seconds (toybox top's second frame)."""
    frames = device.shell("top -b -n 2 -d 2 -m 12", timeout=30, check=False)
    return frames[frames.rfind("Tasks:"):] if "Tasks:" in frames else frames


def evidence(phone, tv, marks):
    say_group("Runner", lambda: subprocess.run(
        "uptime; free -m; ps -eo pid,pcpu,pmem,etime,comm --sort=-pcpu | head -12; adb devices -l",
        shell=True, capture_output=True, text=True, timeout=30).stdout)
    for device in (tv, phone):
        say_group(f"{device.name}: busiest processes", lambda: busiest(device))
    say_group("TV: the first 20 rebuffers, each with the four lines before it", lambda: rebuffer_context(tv.captured()))
    for device in (tv, phone):
        lines = device.captured()
        quiet = [line for line in lines if not REBUFFER.search(line)]
        rebuffers = sum(1 for line in lines if "[player] rebuffer start" in line)
        say_group(f"{device.name}: Flick log, last 400 lines without the {rebuffers} rebuffers",
                  lambda: "\n".join(quiet[-400:]))
        start = marks.get(device.name)
        if start:
            say_group(f"{device.name}: Flick log from the cast's start",
                      lambda: "\n".join([l for l in quiet if l.split()[:1] and l.split()[0] >= start][:200]))
    for device in (tv, phone):
        say_group(f"{device.name}: crashes", lambda: device.adb("logcat", "-d", "-b", "crash", timeout=30, check=False)[-6000:])
        say_group(f"{device.name}: screen text", lambda: screen_text(device))
        say_group(f"{device.name}: screenshot (base64 PNG, a quarter of the size)", lambda: base64.b64encode(png_quarter(device)).decode())
    say_group("TV media session", lambda: tv.shell("dumpsys media_session", timeout=30, check=False)[-4000:])
    for device in (phone, tv):
        try:
            listing = device.shell(f"ls /sdcard/Android/data/{E2E_PKG}/files/ 2>/dev/null", timeout=30, check=False).split()
        except CheckFailed as failure:
            say(f"{device.name}: {failure}")
            continue
        for name in listing:
            if name.endswith(".xml"):
                say_group(f"{device.name}: UiAutomator hierarchy at the failure ({name})",
                          lambda: device.shell(f"cat /sdcard/Android/data/{E2E_PKG}/files/{name}", timeout=30, check=False)[-20000:])


# --- the check ----------------------------------------------------------------------------


def wlan_address(device):
    out = device.shell("ip -4 -o addr show wlan0", check=False)
    match = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", out)
    if not match:
        raise CheckFailed(f"the {device.name} has no Wi-Fi address")
    return match.group(1)


def tv_bound(tv):
    for line in reversed(tv.flick_log()):
        match = re.search(r"\[bind\] started host=([\d.]+) port=(\d+)", line)
        if match:
            return match.group(1), match.group(2)
    return None


def crashed(device):
    return f"Process: {PHONE_PKG if device.name == 'phone' else TV_PKG}" in device.adb("logcat", "-d", "-b", "crash", check=False)


def lines_with(lines, needle):
    return [line for line in lines if needle in line]


def last_audio_listing(lines):
    listed = lines_with(lines, "audioTracks emit")
    return listed[-1] if listed else None


def eth0_address(device):
    """eth0's address while eth0 is up; a link that is down keeps its address but carries nothing."""
    match = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", device.shell("ip -4 -o addr show dev eth0 up 2>/dev/null", check=False))
    return match.group(1) if match else None


def app_pid(device):
    pids = device.shell(f"pidof {PHONE_PKG if device.name == 'phone' else TV_PKG}", check=False).split()
    return " ".join(pids) or None


def not_responding(device):
    events = device.adb("logcat", "-d", "-b", "events", check=False).splitlines()
    return [line for line in events if "am_anr" in line and re.search(r"com\.flick\.(sender|receiver)\b", line)]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--phone", default="emulator-5554")
    parser.add_argument("--tv", default="emulator-5556")
    parser.add_argument("--phone-apk", required=True)
    parser.add_argument("--tv-apk", required=True)
    parser.add_argument("--e2e-apk", required=True)
    parser.add_argument("--media", required=True, help="directory holding the film and its subtitle")
    opts = parser.parse_args()

    phone = Device(opts.phone, "phone")
    tv = Device(opts.tv, "TV")
    results = []
    facts = {}
    cast_marks = {}
    logs = tempfile.mkdtemp(prefix="flick-cast-logs-")

    def health():
        """What must hold after every step, whatever the step was about."""
        problems = []
        for device in (phone, tv):
            wired = eth0_address(device)
            if wired:
                problems.append(f"the {device.name} emulator has a wired address ({wired}) again, which the apps cannot be reached on")
            pid = facts.get(device.name + "Pid")
            if pid:
                now = app_pid(device)
                if now != pid:
                    problems.append(f"the {device.name} app died or restarted (process {pid}, now {now or 'none'})")
            hung = not_responding(device)
            if hung:
                problems.append(f"the {device.name} app stopped responding: {hung[-1].split('am_anr', 1)[-1].strip(' :')[:300]}")
        if "TVPid" in facts:
            bound = tv_bound(tv)
            if bound is None or bound[0] != facts["tvIp"]:
                problems.append(f"the TV app now listens on {bound[0] if bound else 'nothing'}, not on its Wi-Fi address {facts['tvIp']}")
        if problems:
            raise CheckFailed("; ".join(problems))

    def step(name, body):
        say(f"== {name}")
        started = time.monotonic()
        try:
            note = body()
            health()
        except CheckFailed as failure:
            results.append(("✗", name, str(failure)))
            raise
        except Exception as problem:  # a bug in this script or an adb surprise still fails the step, with its cause
            failure = CheckFailed(f"the check itself failed: {type(problem).__name__}: {problem}")
            results.append(("✗", name, str(failure)))
            raise failure from problem
        took = time.monotonic() - started
        results.append(("✓", name, f"{note or ''} ({took:.0f} s)".strip()))
        rebuffers = sum(1 for line in tv.captured() if "[player] rebuffer start" in line)
        say(f"   ok: {note or ''} [runner load {os.getloadavg()[0]:.1f}, TV rebuffers so far {rebuffers}]")

    def setup():
        for device in (phone, tv):
            # The emulator brings its wired network up late; the emulator script took it down,
            # and it must still be down before an app picks the address it listens on.
            if eth0_address(device):
                device.shell("ip link set eth0 down", check=False)
                if eth0_address(device):
                    raise CheckFailed(f"the {device.name} emulator's wired network would not go down")
        for device, apk in ((tv, opts.tv_apk), (phone, opts.phone_apk)):
            device.adb("install", "-r", apk, timeout=240)
            device.adb("install", "-r", "-t", opts.e2e_apk, timeout=240)
        for permission in ("READ_MEDIA_VIDEO", "READ_MEDIA_VISUAL_USER_SELECTED", "POST_NOTIFICATIONS"):
            phone.shell(f"pm grant {PHONE_PKG} android.permission.{permission}", check=False)
        phone.shell(f"cmd deviceidle whitelist +{PHONE_PKG}", check=False)
        phone.shell("mkdir -p /sdcard/Movies /sdcard/Download")
        phone.adb("push", os.path.join(opts.media, FILM), f"/sdcard/Movies/{FILM}", timeout=240)
        phone.adb("push", os.path.join(opts.media, SUBTITLE), f"/sdcard/Download/{SUBTITLE}")
        for path in (f"/sdcard/Movies/{FILM}", f"/sdcard/Download/{SUBTITLE}"):
            phone.shell(f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://{path}", check=False)
        wait_for("The phone's media library listing the film", 60, lambda: (
            FILM in (seen := phone.shell("content query --uri content://media/external/video/media --projection _display_name", check=False)),
            seen.strip()[-200:] or "no videos",
        ), interval=2.0)
        for device in (phone, tv):
            device.start_capture(logs)
        facts["phoneIp"], facts["tvIp"] = wlan_address(phone), wlan_address(tv)
        if facts["phoneIp"] == facts["tvIp"]:
            raise CheckFailed(f"both devices have the address {facts['tvIp']}")
        return f"phone {facts['phoneIp']}, TV {facts['tvIp']}"

    def tv_starts():
        tv.mark("start")
        phone.mark("start")
        tv.shell(f"am start -W -n {TV_PKG}/.MainActivity", timeout=90)
        bound = wait_for("The TV app listening for phones", 60, lambda: ((b := tv_bound(tv)) is not None, b))
        if bound[0] != facts["tvIp"]:
            raise CheckFailed(f"the TV app listens on {bound[0]}, not on its Wi-Fi address {facts['tvIp']}")
        pairing = instrument(tv, "TvScreen", "readPairing")
        if not re.fullmatch(r"\d{4}", pairing.get("code", "")):
            raise CheckFailed("the TV's pairing screen showed no four-digit code")
        facts["tvName"] = pairing.get("tvName", "Flick TV")
        facts["TVPid"] = app_pid(tv)
        return f"listening on {bound[0]}:{bound[1]}, showing a pairing code, named {facts['tvName']}"

    def phone_starts():
        shown = instrument(phone, "PhoneCast", "prepare")
        facts["phonePid"] = app_pid(phone)
        return f"opened on {shown.get('screen')}"

    def pair():
        # A code lasts five minutes (PairingManager.CODE_TTL_MS), so the one typed is read now.
        pairing = instrument(tv, "TvScreen", "readPairing")
        if not re.fullmatch(r"\d{4}", pairing.get("code", "")):
            raise CheckFailed("the TV's pairing screen showed no four-digit code")
        facts["code"] = pairing["code"]
        tv.mark("pair")
        # The TV declines by itself 30 s after the right code arrives, so its side is waiting first.
        allow = {}
        def answer():
            try:
                allow["result"] = instrument(tv, "TvScreen", "allowPhone")
            except CheckFailed as failure:
                allow["error"] = failure
        on_tv = threading.Thread(target=answer)
        on_tv.start()
        time.sleep(4)
        try:
            instrument(phone, "PhoneCast", "pair", {"flickTvName": facts["tvName"], "flickCode": facts["code"]})
        finally:
            on_tv.join(timeout=240)
        if "error" in allow:
            raise allow["error"]
        paired = instrument(phone, "PhoneCast", "awaitPaired", {"flickTvName": facts["tvName"]})
        log = tv.log_since("pair")
        if not lines_with(log, "[pair] confirmation outcome=ALLOWED"):
            raise CheckFailed("the TV never logged that its viewer allowed the phone")
        if not lines_with(log, "[auth] ok mode=pair"):
            raise CheckFailed("the TV never authenticated the phone with the pairing it allowed")
        return f"paired with {paired.get('pairedTv')}; Allow reached by {allow['result'].get('focusLanding')} focus"

    def cast():
        tv.mark("cast")
        cast_marks["TV"] = tv.marks["cast"]
        phone.mark("cast")
        cast_marks["phone"] = phone.marks["cast"]
        shown = instrument(phone, "PhoneCast", "cast", {"flickFilmTitle": FILM_TITLE})
        position = await_tv_playing(tv, "The TV playing the film")
        log = tv.log_since("cast")
        if not lines_with(log, "frame in cmd=loadMedia"):
            raise CheckFailed("the TV never received the film")
        if not lines_with(log, "[cast] stage=active"):
            raise CheckFailed("the TV never reported its first picture")
        facts["durationMs"] = int(shown.get("durationMs", "0") or 0)
        for device in (tv, phone):
            say_group(f"{device.name}: busiest processes while the film plays", lambda: busiest(device))
        return f"TV playing at {fmt(position)}; the phone shows a {fmt(facts['durationMs'])} film"

    def seek():
        clock = time.monotonic()
        shown = instrument(phone, "PhoneCast", "seek", {"flickSeekFraction": SEEK_FRACTION})
        target = int(shown["targetMs"])
        # The drag lands inside the phase, so the film has played at most the phase's length since.
        landed = tv_playback(tv)
        latest = target + (time.monotonic() - clock) * 1000 + 5000
        if landed is None or not target - 5000 <= landed[1] <= latest:
            raise CheckFailed(f"the phone dragged to {fmt(target)} and the TV is {describe(landed)}")
        position = await_tv_playing(tv, "The TV playing after the seek")
        return (f"dragged to {fmt(target)}; TV at {fmt(landed[1])}, then playing at {fmt(position)} "
                f"(drags: {shown.get('drags', '?')})")

    def paused_position(what):
        """The TV's paused position, once two reads a second apart agree."""
        def probe():
            first = tv_playback(tv)
            time.sleep(1.0)
            second = tv_playback(tv)
            steady = first and second and first[0] == second[0] == PAUSED and first[1] == second[1]
            return steady, second[1] if steady else describe(second)
        return wait_for(what, 30, probe, interval=0.5)

    def skip():
        # Paused, so the two skips are all that moves the TV's position, however long they take.
        pressed = [instrument(phone, "PhoneCast", "pause").get("presses", "?")]
        before = paused_position("The TV pausing")
        pressed.append(instrument(phone, "PhoneCast", "skip").get("skipPresses", "?"))
        after = wait_for("The TV landing 20 s on", 30, lambda: (
            (p := tv_playback(tv)) is not None and p[0] == PAUSED and p[1] >= before + 19000, describe(p)))
        after = paused_position("The TV holding its new position")
        if not 19000 <= after - before <= 21000:
            raise CheckFailed(f"two 10 s skips moved the paused TV from {fmt(before)} to {fmt(after)}")
        pressed.append(instrument(phone, "PhoneCast", "play").get("presses", "?"))
        position = await_tv_playing(tv, "The TV playing again")
        return (f"paused at {fmt(before)}, skipped to {fmt(after)}, playing again at {fmt(position)} "
                f"(presses: pause {pressed[0]}, skips {pressed[1]}, play {pressed[2]})")

    def subtitles():
        # The detector must see no swing before there is a subtitle, or it can prove nothing after.
        quiet, counts = subtitle_swings(tv)
        if quiet:
            raise CheckFailed(f"the TV's screen already swings like subtitles before any is attached ({counts})")
        before = await_tv_playing(tv, "The TV playing before the subtitle")
        tv.mark("subtitles")
        instrument(phone, "PhoneCast", "subtitles", {"flickSubtitleFile": SUBTITLE})
        counts = await_subtitles_drawn(tv, "The TV drawing the attached subtitle")
        position = await_tv_playing(tv, "The TV playing after the subtitle reload")
        if position < before - 10000:
            raise CheckFailed(f"the subtitle reload restarted the film: {fmt(before)} before, {fmt(position)} after")
        dropped = [l for l in tv.log_since("subtitles") if "continuing without external subtitle" in l or "external track unsupported" in l]
        if dropped:
            raise CheckFailed("the TV dropped the subtitle: " + dropped[-1].split(": ", 1)[-1])
        return f"subtitle lines drawn (bright pixels {min(counts)}..{max(counts)}); TV at {fmt(position)}"

    def audio():
        tv.mark("audio")
        shown = instrument(phone, "PhoneCast", "audio")
        log = tv.log_since("audio")
        if not lines_with(log, "frame in cmd=setAudioTrack"):
            raise CheckFailed("the TV never received the audio track choice")
        dropped = lines_with(log, "audioTrack drop")
        if dropped:
            raise CheckFailed("the TV refused the audio track: " + dropped[-1].split(": ", 1)[-1])
        listing = wait_for("The TV reporting the second audio track as playing", 20, lambda: (
            "n=2 sel=1 " in ((last := last_audio_listing(tv.log_since("audio"))) or "") + " ", last or "no listing"))
        position = await_tv_playing(tv, "The TV playing after the audio switch")
        return f"switched to {shown.get('audioTrack')}; TV at {fmt(position)}"

    def stopped(playback):
        return playback is None or playback[0] in (0, 1)

    def stop():
        last = await_tv_playing(tv, "The TV playing before the stop")
        tv.mark("stop")
        clock = time.monotonic()
        shown = instrument(phone, "PhoneCast", "stop", {"flickFilmTitle": FILM_TITLE})
        wait_for("The TV stopping", 30, lambda: (stopped(p := tv_playback(tv)), describe(p)))
        if not lines_with(tv.log_since("stop"), "frame in cmd=stop"):
            raise CheckFailed("the TV stopped without being told to")
        resume = int(shown["resumeMs"])
        expected = last + (time.monotonic() - clock) * 1000
        if not last - 5000 <= resume <= expected + 5000:
            raise CheckFailed(f"the phone offers to resume at {fmt(resume)}, and the TV was at {fmt(last)} when Stop was pressed")
        facts["resumeMs"] = resume
        return f"TV stopped; the phone offers \"{shown.get('resumeText')}\""

    def resume():
        tv.mark("resume")
        clock = time.monotonic()
        instrument(phone, "PhoneCast", "resume", {"flickFilmTitle": FILM_TITLE})
        resume_at = facts["resumeMs"]
        landed = tv_playback(tv)
        latest = resume_at + (time.monotonic() - clock) * 1000 + 5000
        if landed is None or not resume_at - 5000 <= landed[1] <= latest:
            raise CheckFailed(f"the film should have resumed at {fmt(resume_at)} and the TV is {describe(landed)}")
        position = await_tv_playing(tv, "The TV playing the resumed film")
        await_subtitles_drawn(tv, "The resumed film drawing the remembered subtitle")
        wait_for("The resumed film keeping the second audio track", 20, lambda: (
            "n=2 sel=1 " in ((last := last_audio_listing(tv.log_since("resume"))) or "") + " ", last or "no listing"))
        log = tv.log_since("resume")
        dropped = [l for l in log if "continuing without external subtitle" in l or "external track unsupported" in l or "audioTrack drop" in l]
        if dropped:
            raise CheckFailed("the resumed film dropped a choice: " + dropped[-1].split(": ", 1)[-1])
        return f"TV resumed at {fmt(position)} (stopped at {fmt(resume_at)}), same subtitle and audio track"

    def stop_final():
        instrument(phone, "PhoneCast", "stopFinal")
        wait_for("The TV stopping", 30, lambda: (stopped(p := tv_playback(tv)), describe(p)))
        return "TV stopped"

    def no_crash():
        for device in (phone, tv):
            if crashed(device):
                raise CheckFailed(f"the {device.name} app crashed during the check")
        return "neither app crashed, hung or restarted"

    steps = [
        ("Install both apps and the film on two devices on one Wi-Fi", setup),
        ("TV app starts, listens on Wi-Fi and shows a pairing code", tv_starts),
        ("Phone app starts", phone_starts),
        ("Phone finds the TV, the code is typed and Allow is pressed on the TV", pair),
        ("Cast starts and the TV plays the film", cast),
        ("Seek by dragging the progress bar", seek),
        ("Pause, skip forward twice and play", skip),
        ("Attach a subtitle file; the TV draws it", subtitles),
        ("Switch to the second audio track", audio),
        ("Stop casting; the phone offers a resume", stop),
        ("Resume where it stopped, with the same subtitle and audio track", resume),
        ("Stop again", stop_final),
        ("Neither app crashed, hung or restarted", no_crash),
    ]

    failed = None
    for name, body in steps:
        try:
            step(name, body)
        except CheckFailed as failure:
            failed = (name, failure)
            break

    rtts = sorted(int(m.group(1)) for line in phone.captured() if (m := re.search(r"\[ws\] pong rttMs=(\d+)", line)))
    rebuffers = sum(1 for line in tv.captured() if "[player] rebuffer start" in line)
    held = sorted(int(m.group(1)) for line in tv.captured() if (m := re.search(r"\[player\] rebuffer end heldMs=(\d+)", line)))
    if held:
        rebuffers = f"{rebuffers} (held median {held[len(held) // 2]} ms, max {held[-1]} ms)"
    health = f"TV rebuffers {rebuffers}; phone-to-TV round trip " + (
        f"median {rtts[len(rtts) // 2]} ms, max {rtts[-1]} ms over {len(rtts)} pings" if rtts else "not measured")
    say(f"Playback health: {health}; runner load {os.getloadavg()[0]:.1f}")

    summary = ["### Cast check: phone to TV", "", "| | Step | Result |", "| --- | --- | --- |"]
    for mark, name, note in results:
        summary.append(f"| {mark} | {name} | {note.replace('|', '/')} |")
    for name, _ in steps[len(results):]:
        summary.append(f"| · | {name} | not reached |")
    summary += ["", f"Playback health: {health}."]
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as out:
            out.write("\n".join(summary) + "\n")
    say("\n".join(summary))

    if failed:
        name, failure = failed
        say(f"::error title=Cast check failed::{name}: {failure}")
        try:
            evidence(phone, tv, cast_marks)
        except Exception as problem:  # the evidence is best effort; the verdict already stands
            say(f"Collecting evidence failed: {problem}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
