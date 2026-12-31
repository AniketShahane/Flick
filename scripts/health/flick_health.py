#!/usr/bin/env python3
"""Weekly Flick health report from uploaded log batches and Share-logs bundles.

Reads the daily batches of docs/design/log-upload.md §6 (`<batch>-p<k>of<n>.txt.gz`) and the
Share-logs file of docs/design/logs-channel.md §7 (`flick-logs-*.txt`), both in the same
device layout, and writes metrics (JSON) and a short report (Markdown).

    python3 -I scripts/health/flick_health.py <dir or files...> [--since ISO] [--until ISO]
        [--baseline previous-metrics.json] [--json out.json] [--markdown out.md]

Standard library only. Never prints a raw log line: every value that leaves this tool is a
number, a timestamp it formatted itself, a version, a device label or a token-shaped field
value (anything else becomes `<redacted>`), because the report may be quoted in a public PR.
"""

from __future__ import annotations

import argparse
import bisect
import datetime as dt
import json
import os
import re
import sys
import zlib
from collections import Counter, defaultdict

SCHEMA = 1
SECTIONS = ("snapshot", "journal", "log", "exits", "system")
STAMPED = ("journal", "log", "exits", "system")

ISO_RE = re.compile(r"^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})\.(\d{3})Z")
SYS_RE = re.compile(r"^(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})")
BATCH_NAME_RE = re.compile(r"(\d{8}T\d{6}Z)-p(\d+)of(\d+)\.txt(?:\.gz)?$")
BATCH_STAMP_RE = re.compile(r"^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})Z$")
DEVICE_RE = re.compile(r"^(phone|TV \d{1,3})$")
VERSION_RE = re.compile(r"Flick ([0-9][0-9A-Za-z._-]{0,30}) \((\d{1,9})\)")
LOG_RE = re.compile(r"^\S+ ([IWEDVF]) \[([^\]\s]{1,40})\] ?(.*)$", re.S)
SYS_LINE_RE = re.compile(r"^\S+ \S+\s+\d+\s+\d+\s+([VDIWEFA]) (.*?)\s*: (.*)$", re.S)
FRAME_RE = re.compile(r"\bat (com\.flick\.[A-Za-z0-9_.$]{1,160}\([A-Za-z0-9_]{1,60}\.(?:kt|java):\d{1,6}\))")
GAP_RE = re.compile(r"^(phone|TV \d{1,3}) (snapshot|journal|log|exits|system) (\S+) to (\S+)$")
# Detailed-log crash head: phone `uncaught thread=main type=X`, TV `thread=main type=X`.
CRASH_HEAD_RE = re.compile(r"^(?:uncaught )?thread=\S+ type=\S+")
OUTBOX_RE = re.compile(r"^outbox (batch|part) (\S+) deleted (unsent|after \d+ refusals)$")
# BatchParts.MAX_LINE_CHARS: a batch cuts a longer line there and adds CUT_SUFFIX; a bundle keeps it whole.
MAX_LINE_CHARS = 16 * 1024
CUT_SUFFIX = " (cut)"

TOKEN_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_]{0,39}(?::[a-z][a-z0-9_]{0,23})?$")
NAME_RE = re.compile(r"^[a-z][a-z0-9_]{0,31}(?: [a-z][a-z0-9_]{0,31})?$")
NUMBER_RE = re.compile(r"^-?\d{1,15}(?:\.\d{1,6})?$")
VERSION_SAFE_RE = re.compile(r"^[0-9][0-9A-Za-z._-]{0,30}$")
TAG_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_.]{0,39}$")
FILE_SAFE_RE = re.compile(r"^(?:\d{8}T\d{6}Z-p\d+of\d+\.txt(?:\.gz)?|flick-logs-\d{8}-\d{4}\.txt(?:\.gz)?)$")
REDACTED = "<redacted>"

NORMAL_EXITS = {
    "EXIT_SELF", "USER_REQUESTED", "USER_STOPPED", "PACKAGE_UPDATED", "PACKAGE_STATE_CHANGE",
    "PERMISSION_CHANGE", "FREEZER", "OTHER", "UNKNOWN",
}
HIGH_EXITS = {"ANR", "CRASH", "CRASH_NATIVE"}
MEDIUM_EXITS = {"LOW_MEMORY", "EXCESSIVE_RESOURCE_USAGE", "INITIALIZATION_FAILURE", "DEPENDENCY_DIED"}
CACHED_IMPORTANCE = 400  # ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED


def background_exit(x: dict) -> bool:
    """A non-crash exit of a cached process (importance 400 and above)."""
    return x["reason"] not in HIGH_EXITS and x.get("importance") is not None and x["importance"] >= CACHED_IMPORTANCE
# Per-event vocabularies, read from the emitters (see the module docstring of each list).
# audio_track result (receiver AudioTrackPick + "unconfirmed"): only these are failures.
AUDIO_OK = {"apply", "already_selected", "ok"}
AUDIO_FAIL = {"unknown_index", "unsupported", "no_player", "unconfirmed", "fail", "failed"}
# update_result result: ok, none, fail, available, committed, superseded, owed, stale; only fail fails.
UPDATE_FAIL = {"fail", "failed"}
# library_sync result: ok, fail (phone), need_full (TV asks for a full catalog: recovery), violation.
LIBRARY_FAIL = {"fail", "failed", "violation"}
# log_upload result (log-upload.md §7).
UPLOAD_OK = {"ok", "partial", "busy"}
UPLOAD_BROKEN = {"token_refused", "repo_not_found", "stopped", "needs_setup", "repo_public", "no_permission",
                 "repo_moved"}
UPLOAD_TRANSIENT = {"rate_limited", "conflict", "server", "network", "rejected", "failed"}
# cast_summary outcomes that are not a failure to play, whatever the timing fields say.
NOT_A_FAILURE = {"cancelled", "replaced", "superseded"}
SEVERITY_RANK = {"high": 0, "medium": 1, "low": 2}

DAY_MS = 86_400_000
HOUR_MS = 3_600_000


# --------------------------------------------------------------------------------------------
# Safety: the only gate between log content and output.

def safe(value):
    """A value fit for the report, or `<redacted>`."""
    if value is None:
        return None
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return value
    text = str(value)
    if TOKEN_RE.match(text) or NAME_RE.match(text) or NUMBER_RE.match(text) or DEVICE_RE.match(text):
        return text
    return REDACTED


def safe_version(value):
    text = str(value)
    return text if VERSION_SAFE_RE.match(text) else REDACTED


def safe_frame(value):
    if value is None:
        return None
    m = FRAME_RE.search("at " + value) if not value.startswith("at ") else FRAME_RE.search(value)
    return m.group(1) if m else None


def safe_file(path):
    name = os.path.basename(path)
    return name if FILE_SAFE_RE.match(name) else "<file>"


# --------------------------------------------------------------------------------------------
# Time.

_STAMP_CACHE: dict[str, int | None] = {}


def _ms_from_match(m) -> int | None:
    key = m.group(0)[:19]
    base = _STAMP_CACHE.get(key, -1)
    if base == -1:
        try:
            y, mo, d, h, mi, s = (int(m.group(i)) for i in range(1, 7))
            base = int(dt.datetime(y, mo, d, h, mi, s, tzinfo=dt.timezone.utc).timestamp()) * 1000
        except (ValueError, OverflowError):
            base = None
        _STAMP_CACHE[key] = base
    if base is None:
        return None
    return base + int(m.group(7))


def iso_ms(text: str) -> int | None:
    m = ISO_RE.match(text)
    return _ms_from_match(m) if m else None


def sys_ms(text: str) -> int | None:
    m = SYS_RE.match(text)
    return _ms_from_match(m) if m else None


def parse_user_time(text: str) -> int:
    """`--since`/`--until`: an ISO date or date-time; naive means UTC."""
    raw = text.strip().replace("Z", "+00:00")
    if re.match(r"^\d{4}-\d{2}-\d{2}$", raw):
        raw += "T00:00:00+00:00"
    value = dt.datetime.fromisoformat(raw)
    if value.tzinfo is None:
        value = value.replace(tzinfo=dt.timezone.utc)
    return int(value.timestamp() * 1000)


def parse_loose_time(text: str) -> int | None:
    """Header times: ISO millis, ISO seconds, `yyyy-MM-dd HH:mm:ss UTC`, or a bare date."""
    if not text:
        return None
    text = text.strip()
    ms = iso_ms(text)
    if ms is not None:
        return ms
    m = BATCH_STAMP_RE.match(text)
    if m:
        try:
            return int(dt.datetime(*(int(g) for g in m.groups()), tzinfo=dt.timezone.utc).timestamp()) * 1000
        except ValueError:
            return None
    cleaned = text.replace(" UTC", "").replace("Z", "")
    for fmt in ("%Y-%m-%dT%H:%M:%S", "%Y-%m-%d %H:%M:%S", "%Y-%m-%dT%H:%M", "%Y-%m-%d"):
        try:
            return int(dt.datetime.strptime(cleaned, fmt).replace(tzinfo=dt.timezone.utc).timestamp()) * 1000
        except ValueError:
            continue
    return None


def fmt_ms(ms: int | None) -> str | None:
    if ms is None:
        return None
    value = dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc)
    return value.strftime("%Y-%m-%dT%H:%M:%S.") + "%03dZ" % (ms % 1000)


def day_of(ms: int) -> str:
    return dt.datetime.fromtimestamp(ms / 1000, dt.timezone.utc).strftime("%Y-%m-%d")


# --------------------------------------------------------------------------------------------
# Reading files.

def read_text(path: str, problems: list) -> str | None:
    try:
        with open(path, "rb") as handle:
            data = handle.read()
    except OSError as error:
        problems.append({"file": safe_file(path), "problem": "unreadable", "cause": type(error).__name__})
        return None
    truncated = False
    if data[:2] == b"\x1f\x8b":
        out = []
        rest = data
        try:
            # One member at a time over the whole remaining buffer: a member's tail and the
            # next member's head may share a chunk, and the rest of the file follows it.
            while rest:
                inflater = zlib.decompressobj(16 + zlib.MAX_WBITS)
                pos = 0
                while pos < len(rest) and not inflater.eof:
                    chunk = rest[pos:pos + 65536]
                    pos += len(chunk)
                    out.append(inflater.decompress(chunk))
                if not inflater.eof:
                    out.append(inflater.flush())
                    truncated = True
                    break
                rest = inflater.unused_data + rest[pos:]
                if rest[:2] != b"\x1f\x8b":
                    if rest.strip(b"\x00"):
                        problems.append({"file": safe_file(path), "problem": "trailing_garbage"})
                    break
        except zlib.error:
            truncated = True
        data = b"".join(out)
        if truncated:
            problems.append({"file": safe_file(path), "problem": "truncated_gzip"})
    text = data.decode("utf-8", errors="replace")
    if "\ufffd" in text:
        problems.append({"file": safe_file(path), "problem": "invalid_utf8"})
    if truncated and text and not text.endswith("\n"):
        text = text[: text.rfind("\n") + 1]
    return text


def collect_paths(inputs: list[str], problems: list) -> list[str]:
    paths = []
    for item in inputs:
        if os.path.isdir(item):
            for root, dirs, files in os.walk(item):
                dirs[:] = sorted(d for d in dirs if not d.startswith("."))
                for name in sorted(files):
                    if name.endswith((".txt.gz", ".txt", ".gz")):
                        paths.append(os.path.join(root, name))
        elif os.path.isfile(item):
            paths.append(item)
        else:
            problems.append({"file": safe_file(item), "problem": "missing"})
    return paths


# --------------------------------------------------------------------------------------------
# Parsing one document (a batch part or a bundle).

class Doc:
    def __init__(self):
        self.kind = None  # "batch" or "bundle"
        self.header = {}
        self.tv_status = {}  # "TV 1" -> dict
        self.gaps = []
        self.gap_notes = []  # unparsed gap notes, kept only to be counted
        self.lost = []  # outbox notes: {"kind", "name", "how"}
        self.segments = []  # [device, section, lines]
        self.stray = 0
        self.unknown_devices = 0
        self.unknown_sections = 0


def parse_tv_status(text: str) -> dict:
    status = {"state": "unknown"}
    lowered = text.lower()
    if lowered.startswith("live"):
        status["state"] = "live"
    elif "too old" in lowered:
        status["state"] = "too_old"
    elif lowered.startswith("copy from"):
        status["state"] = "copy"
    elif lowered.startswith("no copy"):
        status["state"] = "no_copy"
    m = re.search(r"copy from (\S+)", text)
    if m:
        status["copied_ms"] = parse_loose_time(m.group(1))
    m = VERSION_RE.search(text)
    if m:
        status["version_name"], status["version_code"] = m.group(1), int(m.group(2))
    m = re.search(r"TV clock ([+-]?\d+) s", text)
    if m:
        status["skew_s"] = int(m.group(1))
    return status


def parse_document(text: str) -> Doc:
    doc = Doc()
    lines = text.replace("\r\n", "\n").split("\n")
    first = next((l.strip() for l in lines if l.strip()), "")
    if first.startswith("Flick log upload"):
        doc.kind = "batch"
    elif first.startswith("Flick logs"):
        doc.kind = "bundle"
    elif any(l.startswith("#### phone") or l.startswith("#### TV") for l in lines[:2000]):
        doc.kind = "bundle"
    else:
        return doc
    device = None
    section = None
    current = None
    in_header = True
    for line in lines:
        if line.startswith("#### "):
            in_header = False
            label = line[5:].strip()
            if DEVICE_RE.match(label):
                device = label
            else:
                device = None
                doc.unknown_devices += 1
            section = None
            current = None
            continue
        if in_header:
            parse_header_line(doc, line)
            continue
        if line.startswith("== ") and device is not None:
            name = line[3:].strip()
            if name in SECTIONS:
                section = name
                current = [device, section, []]
                doc.segments.append(current)
            else:
                section = None
                current = None
                doc.unknown_sections += 1
            continue
        if current is not None:
            current[2].append(line)
        elif line.strip():
            doc.stray += 1
    return doc


def parse_header_line(doc: Doc, line: str):
    if ":" not in line:
        return
    key, _, value = line.partition(":")
    key, value = key.strip(), value.strip()
    if re.match(r"^TV \d{1,3}$", key):
        doc.tv_status[key] = parse_tv_status(value)
    elif key == "gaps":
        if value and value != "none":
            for item in value.split(";"):
                item = item.strip()
                if not item:
                    continue
                m = GAP_RE.match(item)
                if m:
                    doc.gaps.append({
                        "device": m.group(1), "section": m.group(2),
                        "from_ms": parse_loose_time(m.group(3)), "to_ms": parse_loose_time(m.group(4)),
                    })
                    continue
                m = OUTBOX_RE.match(item)
                if m:
                    doc.lost.append({"kind": m.group(1), "name": m.group(2), "how": m.group(3)})
                else:
                    doc.gap_notes.append(item)
    elif key in ("batch", "part", "phone", "zone", "token_expires", "made", "masked"):
        doc.header[key] = value


# --------------------------------------------------------------------------------------------
# Records: stamped lines plus their unstamped continuation lines.

SPECIAL_RE = re.compile(r"^\((none|unavailable: .*|… (\d+) older lines cut|\.\.\. (\d+) older lines cut)\)$")


def normalize_line(line: str) -> str:
    """The same line as a batch and a bundle carry it: cut where a batch cuts, without the suffix."""
    if line.endswith(CUT_SUFFIX) and len(line) == MAX_LINE_CHARS + len(CUT_SUFFIX):
        return line[:MAX_LINE_CHARS]
    if len(line) > MAX_LINE_CHARS:
        return line[:MAX_LINE_CHARS]
    return line


def group_records(section: str, lines: list[str], marks: dict):
    """Yields (ts, text). [marks] collects `(none)`, unavailable, cut and malformed counts."""
    stamp = sys_ms if section == "system" else iso_ms
    record = None
    for line in lines:
        if not line.strip():
            continue
        line = normalize_line(line)
        special = SPECIAL_RE.match(line.strip())
        if special:
            body = special.group(1)
            if body == "none":
                marks["none"] += 1
            elif body.startswith("unavailable"):
                marks["unavailable"] += 1
            else:
                marks["cut_lines"] += int(special.group(2) or special.group(3) or 0)
            continue
        if section == "system" and line.startswith("--------- "):
            continue
        ts = stamp(line)
        if ts is not None:
            if record is not None:
                yield record[0], "\n".join(record[1])
            record = [ts, [line]]
            continue
        if section == "journal" or record is None:
            marks["malformed"] += 1
            continue
        record[1].append(line)
    if record is not None:
        yield record[0], "\n".join(record[1])


class Store:
    """Every record across sources, deduplicated.

    A record's count is the most times it occurs within any one source (a batch, all its parts
    together, or a bundle): bundles overlap each other and the batches, and after a re-setup a
    new batch re-sends what earlier ones held, so occurrences are never summed across sources.
    """

    def __init__(self):
        self.records = defaultdict(dict)  # (device, section) -> text -> [ts, order, max_in_one_source]
        self.order = 0
        self.marks = defaultdict(Counter)  # (device, section) -> Counter
        self.snapshots = []  # (device, dict, source_ms)

    def add_source(self, kind: str, segments: list, source_ms: int | None):
        joined = defaultdict(list)
        for device, section, lines in segments:
            if section == "snapshot":
                snap = {}
                for line in lines:
                    if ": " in line and not line.startswith("("):
                        key, _, value = line.partition(": ")
                        snap[key.strip()] = value.strip()
                if snap:
                    self.snapshots.append((device, snap, source_ms))
                continue
            joined[(device, section)].extend(lines)
        for (device, section), lines in joined.items():
            local = Counter()
            stamps = {}
            for ts, text in group_records(section, lines, self.marks[(device, section)]):
                local[text] += 1
                stamps.setdefault(text, ts)
            bucket = self.records[(device, section)]
            for text, count in local.items():
                entry = bucket.get(text)
                if entry is None:
                    self.order += 1
                    entry = bucket[text] = [stamps[text], self.order, 0]
                entry[2] = max(entry[2], count)

    def section(self, device: str, section: str, since: int | None, until: int | None) -> list:
        out = []
        for text, (ts, order, count) in self.records.get((device, section), {}).items():
            if since is not None and ts < since:
                continue
            if until is not None and ts >= until:
                continue
            for i in range(count):
                out.append((ts, order, i, text))
        out.sort()
        return [(ts, text) for ts, _, _, text in out]

    def devices(self) -> list[str]:
        names = {device for device, _ in self.records} | {d for d, _, _ in self.snapshots}
        return sorted(names, key=device_sort_key)


def device_sort_key(device: str):
    if device == "phone":
        return (0, 0)
    m = re.match(r"TV (\d+)", device)
    return (1, int(m.group(1))) if m else (2, 0)


# --------------------------------------------------------------------------------------------
# Loading inputs.

class Loaded:
    def __init__(self):
        self.store = Store()
        self.problems = []
        self.batches = {}  # batch id -> info
        self.bundles = []  # info
        self.header_versions = []  # (device, ms, code, name)
        self.tv_states = []  # (ms, tv, status)
        self.gaps = []
        self.gap_notes = set()  # every part repeats its batch's gaps line
        self.lost = {}  # outbox name -> how
        self.token_expires = []  # (batch_ms, raw)
        self.stray = 0
        self.unknown_devices = 0
        self.unknown_sections = 0
        self.files = 0
        self.ignored_files = 0


def load(inputs: list[str]) -> Loaded:
    loaded = Loaded()
    paths = collect_paths(inputs, loaded.problems)
    parts = defaultdict(dict)  # batch id -> k -> (n, doc, size)
    for path in paths:
        text = read_text(path, loaded.problems)
        if text is None:
            continue
        doc = parse_document(text)
        if doc.kind is None:
            loaded.ignored_files += 1
            if path.endswith((".txt.gz", ".gz")) or os.path.basename(path).startswith("flick-logs-"):
                loaded.problems.append({"file": safe_file(path), "problem": "not_a_flick_log"})
            continue
        loaded.files += 1
        loaded.stray += doc.stray
        loaded.unknown_devices += doc.unknown_devices
        loaded.unknown_sections += doc.unknown_sections
        if doc.kind == "batch":
            name_match = BATCH_NAME_RE.search(os.path.basename(path))
            batch_id = doc.header.get("batch") or (name_match.group(1) if name_match else None)
            k, n = 1, 1
            part = re.match(r"^(\d+)\s*/\s*(\d+)$", doc.header.get("part", ""))
            if part:
                k, n = int(part.group(1)), int(part.group(2))
            elif name_match:
                k, n = int(name_match.group(2)), int(name_match.group(3))
            if not batch_id or not BATCH_STAMP_RE.match(batch_id):
                loaded.problems.append({"file": safe_file(path), "problem": "batch_without_id"})
                batch_id = "unknown-%d" % len(parts)
            previous = parts[batch_id].get(k)
            if previous is None or len(text) > previous[2]:
                parts[batch_id][k] = (n, doc, len(text))
        else:
            made = parse_loose_time(doc.header.get("made", "").split(" (")[0])
            loaded.store.add_source("bundle", doc.segments, made)
            loaded.bundles.append({"file": safe_file(path), "made_ms": made})
            note_headers(loaded, doc, made)
    for batch_id in sorted(parts):
        got = parts[batch_id]
        n = max(v[0] for v in got.values())
        batch_ms = parse_loose_time(batch_id)
        segments = []
        for k in sorted(got):
            segments.extend(got[k][1].segments)
        loaded.store.add_source("batch", segments, batch_ms)
        missing = [k for k in range(1, n + 1) if k not in got]
        loaded.batches[batch_id] = {"ms": batch_ms, "parts": n, "missing_parts": missing}
        for k in sorted(got):
            note_headers(loaded, got[k][1], batch_ms)
            if got[k][1].header.get("token_expires") is not None:
                loaded.token_expires.append((batch_ms or 0, got[k][1].header["token_expires"]))
    return loaded


def note_headers(loaded: Loaded, doc: Doc, ms: int | None):
    phone = VERSION_RE.search(doc.header.get("phone", ""))
    if phone and ms is not None:
        loaded.header_versions.append(("phone", ms, int(phone.group(2)), phone.group(1)))
    for tv, status in doc.tv_status.items():
        loaded.tv_states.append((ms, tv, status))
        when = status.get("copied_ms") if status["state"] == "copy" else ms
        if "version_code" in status and when is not None:
            loaded.header_versions.append((tv, when, status["version_code"], status["version_name"]))
    for gap in doc.gaps:
        if gap not in loaded.gaps:
            loaded.gaps.append(gap)
    loaded.gap_notes.update(doc.gap_notes)
    for note in doc.lost:
        loaded.lost.setdefault(note["name"], note)


# --------------------------------------------------------------------------------------------
# Line grammars.

class Event:
    __slots__ = ("ts", "device", "name", "f")

    def __init__(self, ts, device, name, f):
        self.ts, self.device, self.name, self.f = ts, device, name, f

    def get(self, key, default=None):
        return self.f.get(key, default)

    def num(self, key):
        """The field as a number; None when absent, not a number, or negative (an app's "never")."""
        value = self.f.get(key)
        if value is None:
            return None
        try:
            number = float(value) if "." in value else int(value)
        except ValueError:
            return None
        return number if number >= 0 else None


def parse_journal(ts: int, text: str, device: str, bad: Counter) -> Event | None:
    parts = text.split(" ")
    if len(parts) < 2 or not re.match(r"^[a-z][a-z0-9_]{0,31}$", parts[1]):
        bad[device] += 1
        return None
    name = parts[1]
    rest = parts[2:]
    if rest and "=" not in rest[0] and re.match(r"^[a-z][a-z0-9_]{0,31}$", rest[0]):
        name = name + " " + rest[0]
        rest = rest[1:]
    fields = {}
    for token in rest:
        if "=" in token:
            key, _, value = token.partition("=")
            fields[key] = value
        elif token:
            bad[device] += 1
    return Event(ts, device, name, fields)


def percentiles(values: list) -> dict:
    """Nearest rank. Negative values are the apps' "never" (-1) and are left out."""
    values = sorted(v for v in values if v is not None and v >= 0)
    if not values:
        return {"n": 0, "p50": None, "p90": None, "max": None}

    def rank(p):
        index = max(0, min(len(values) - 1, int(-(-p * len(values) // 100)) - 1))
        return values[index]

    return {"n": len(values), "p50": rank(50), "p90": rank(90), "max": values[-1]}


# --------------------------------------------------------------------------------------------
# Versions.

class Versions:
    def __init__(self):
        self.points = defaultdict(list)  # device -> [(ms, code)]
        self.names = {}

    def add(self, device, ms, code, name=None):
        if ms is None or code is None:
            return
        try:
            code = int(code)
        except (TypeError, ValueError):
            return
        self.points[device].append((ms, code))
        if name and VERSION_SAFE_RE.match(name):
            self.names[code] = name

    def finish(self):
        for device in self.points:
            self.points[device] = sorted(set(self.points[device]))

    def at(self, device, ms):
        points = self.points.get(device)
        if not points:
            return None
        index = bisect.bisect_right(points, (ms, float("inf"))) - 1
        # Before the first known point the build is unknown: an older build wrote no version.
        return points[index][1] if index >= 0 else None

    def label(self, code):
        if code is None:
            return None
        name = self.names.get(code)
        return "%s (%d)" % (name, code) if name else str(code)

    def summary(self, since, until):
        out = {}
        for device, points in sorted(self.points.items(), key=lambda kv: device_sort_key(kv[0])):
            seen = {}
            for ms, code in points:
                if (since is None or ms >= since - 8 * DAY_MS) and (until is None or ms < until):
                    first, last = seen.get(code, (ms, ms))
                    seen[code] = (min(first, ms), max(last, ms))
            out[device] = [
                {"version": self.label(code), "code": code, "first": fmt_ms(a), "last": fmt_ms(b)}
                for code, (a, b) in sorted(seen.items(), key=lambda kv: kv[1][0])
            ]
        return out


# --------------------------------------------------------------------------------------------
# Analysis.

class Finding:
    def __init__(self, severity, key, title, hits, versions, detail=None):
        hits = sorted(hits, key=lambda h: (h[1] if h[1] is not None else 0))
        self.severity = severity
        self.key = key
        self.title = title
        self.count = len(hits)
        timed = [h for h in hits if h[1] is not None]
        self.first = fmt_ms(timed[0][1]) if timed else None
        self.last = fmt_ms(timed[-1][1]) if timed else None
        self.devices = sorted({h[0] for h in hits if h[0]}, key=device_sort_key)
        codes = sorted({versions.at(d, ms) for d, ms in timed if versions.at(d, ms) is not None})
        self.versions = [versions.label(c) for c in codes]
        picks = []
        if timed:
            for index in (0, len(timed) // 2, len(timed) - 1):
                if timed[index] not in picks:
                    picks.append(timed[index])
        self.pointers = ["%s %s" % (d, fmt_ms(ms)) for d, ms in picks]
        self.detail = detail or {}

    def as_json(self):
        return {
            "severity": self.severity, "key": self.key, "title": self.title, "count": self.count,
            "first": self.first, "last": self.last, "devices": self.devices,
            "versions": self.versions, "pointers": self.pointers, "detail": self.detail,
        }


def by(events, *keys):
    counter = Counter()
    for e in events:
        counter["/".join(str(safe(e.get(k, "none"))) for k in keys)] += 1
    return dict(counter.most_common())


def update_attempts(results: list, offers: list) -> list:
    """Failed update rows grouped into attempts.

    One failed TV update writes the phone's `update_result kind=tv_push`, the TV's
    `kind=tv_install` and the TV's legacy `update outcome=failed:*`. Rows aim at the same build
    (`to_code`, legacy `offer`) on the same side within 30 minutes are one attempt.
    """
    rows = []
    for e in results:
        target = "phone" if e.get("kind") == "phone_self" else "tv"
        rows.append((target, e.get("to_code"), e))
    for e in offers:
        rows.append(("tv", e.get("offer"), e))
    rows.sort(key=lambda r: r[2].ts)
    attempts = []
    for target, code, e in rows:
        for attempt in reversed(attempts):
            if attempt["target"] == target and e.ts - attempt["last"] <= 30 * 60_000 and (
                    code in (None, "-1") or attempt["code"] in (None, "-1") or code == attempt["code"]):
                attempt["rows"].append(e)
                attempt["last"] = e.ts
                if attempt["code"] in (None, "-1"):
                    attempt["code"] = code
                break
        else:
            attempts.append({"target": target, "code": code, "last": e.ts, "rows": [e]})
    return attempts


def analyze(loaded: Loaded, since: int | None, until: int | None, ref_ms: int, baseline: dict | None,
            top_n: int = 10):
    store = loaded.store
    devices = store.devices()
    versions = Versions()
    for device, ms, code, name in loaded.header_versions:
        versions.add(device, ms, code, name)
    for device, snap, source_ms in store.snapshots:
        ms = parse_loose_time(snap.get("now", "")) or source_ms
        versions.add(device, ms, snap.get("version_code"), snap.get("app"))

    sections = {(d, s): store.section(d, s, since, until) for d in devices for s in STAMPED}
    bad_journal = Counter()
    events = []
    for device in devices:
        for ts, text in sections[(device, "journal")]:
            event = parse_journal(ts, text, device, bad_journal)
            if event is not None:
                events.append(event)
                if event.name == "app_start" and event.get("version_code"):
                    versions.add(device, ts, event.get("version_code"))
                if event.name == "cast_summary" and device == "phone" and event.get("tv_version"):
                    pass  # The TV's own lines are its version source; the phone's view is advisory.
    versions.finish()
    events.sort(key=lambda e: e.ts)
    ev = defaultdict(list)
    for e in events:
        ev[(e.device, e.name)].append(e)

    def on(device_kind, name):
        if device_kind == "phone":
            return ev.get(("phone", name), [])
        if device_kind == "tv":
            return [e for d in devices if d.startswith("TV") for e in ev.get((d, name), [])]
        return [e for d in devices for e in ev.get((d, name), [])]

    metrics = {"schema": SCHEMA}
    findings: list[Finding] = []
    add = findings.append

    def hit(events_):
        return [(e.device, e.ts) for e in events_]

    # ---- window and sources
    all_ts = [ts for rows in sections.values() for ts, _ in rows]
    metrics["window"] = {
        "since": fmt_ms(since), "until": fmt_ms(until),
        "data_first": fmt_ms(min(all_ts)) if all_ts else None,
        "data_last": fmt_ms(max(all_ts)) if all_ts else None,
        "reference": fmt_ms(ref_ms),
    }
    metrics["devices"] = devices
    metrics["versions"] = versions.summary(since, until)

    # ---- casts
    phone_starts = on("phone", "cast_start")
    phone_new = [e for e in phone_starts if e.get("retry", "none") == "none"]
    phone_ready = on("phone", "cast_ready")
    phone_failed = on("phone", "cast_failed")
    summaries_phone = on("phone", "cast_summary")
    summaries_tv = on("tv", "cast_summary")
    tv_ends = on("tv", "cast_end")

    def reason_of(outcome, code):
        outcome = str(safe(outcome or "ended"))
        code = code if code not in (None, "none") else None
        return outcome + (":" + str(safe(code)) if code else "")

    # Phone view first: one cast_summary per cast id (log-upload §3). A start_ms that is
    # absent or negative means the TV never reported a first frame.
    never_phone = []  # (event, reason)
    unresolved_phone = 0
    if summaries_phone:
        phone_view = "cast_summary"
        for index, e in enumerate(summaries_phone):
            outcome = e.get("outcome", "ended")
            if e.num("start_ms") is not None or outcome in NOT_A_FAILURE:
                continue
            if outcome == "retried":
                following = summaries_phone[index + 1] if index + 1 < len(summaries_phone) else None
                if following is not None and following.ts - e.ts <= 10 * 60_000:
                    continue  # The retry's own summary carries the verdict.
            never_phone.append((e, reason_of(outcome, e.get("code"))))
    else:
        phone_view = "cast_start/cast_ready/cast_failed"
        timeline = sorted(phone_new + phone_ready + phone_failed, key=lambda e: e.ts)
        open_start = None
        for e in timeline:
            if e.name == "cast_start":
                if open_start is not None:
                    never_phone.append((open_start, "abandoned"))
                open_start = e
            elif e.name == "cast_ready":
                open_start = None
            elif e.name == "cast_failed":
                # After cast_ready the cast played: a later failure (the TV left Flick) is not a start.
                if open_start is not None:
                    never_phone.append((e, "failed:" + str(safe(e.get("code", "none")))))
                open_start = None
        if open_start is not None:
            unresolved_phone = 1

    tv_cast = defaultdict(dict)
    for d in devices:
        if not d.startswith("TV"):
            continue
        for name in ("cast_start", "cast_ready", "cast_end", "cast_orphaned", "cast_fail", "cast_summary"):
            for e in ev.get((d, name), []):
                slot = tv_cast[(d, e.get("cast", "none"))]
                if name == "cast_orphaned":
                    slot["orphaned"] = slot.get("orphaned", 0) + 1
                else:
                    slot.setdefault(name, e)
    phone_marks = sorted(e.ts for e in phone_starts + phone_ready + phone_failed + summaries_phone)
    tv_last = {d: max((e.ts for e in events if e.device == d), default=None) for d in devices}

    def phone_saw(start_ts, end_ts):
        i = bisect.bisect_left(phone_marks, start_ts - 120_000)
        return i < len(phone_marks) and phone_marks[i] <= end_ts + 120_000

    never_tv_all = []  # every TV start that never played, for the TV's own metrics
    never_tv = []  # those the phone has no record of: the only ones added to the phone's count
    for (device, cid), slot in tv_cast.items():
        start = slot.get("cast_start")
        if start is None:
            continue
        summary = slot.get("cast_summary")
        if "cast_ready" in slot or (summary is not None and summary.num("ttff_ms") is not None):
            continue
        end = summary or slot.get("cast_end")
        if summary is not None:
            outcome = summary.get("outcome", "ended")
        elif slot.get("cast_end") is not None:
            outcome = slot["cast_end"].get("reason", "ended")
        else:
            last = tv_last.get(device)
            if last is not None and last - start.ts < 30 * 60_000:
                continue  # Still starting when the logs end.
            outcome = "unresolved"
        if outcome in NOT_A_FAILURE:
            continue
        fail = slot.get("cast_fail")
        code = (fail.get("code") if fail is not None else None) or (summary.get("code") if summary is not None else None)
        reason = reason_of(outcome, code)
        never_tv_all.append((start, reason))
        end_ts = end.ts if end is not None else start.ts + 60_000
        if not phone_saw(start.ts, end_ts):
            never_tv.append((start, reason))

    phone_started = len(phone_new) or len(summaries_phone)
    never_total = len(never_phone) + len(never_tv)
    metrics["casts"] = {
        "phone": {
            "started": phone_started,
            "startup_retries": len(phone_starts) - len(phone_new),
            "reached_playing": len(phone_ready),
            "failed": len(phone_failed),
            "failed_by_code": by(phone_failed, "code"),
            "failed_by_origin": by(phone_failed, "origin"),
            "never_played": len(never_phone),
            "never_played_by_reason": dict(Counter(r for _, r in never_phone).most_common()),
            "never_played_source": phone_view,
            "unresolved_at_end": unresolved_phone,
            "summary_outcomes": by(summaries_phone, "outcome"),
            "finished_timeouts": len(on("phone", "cast_finished_timeout")),
        },
        "tv": {
            "started": len(on("tv", "cast_start")),
            "reached_playing": len(on("tv", "cast_ready")),
            "ended_by_reason": by(tv_ends, "reason"),
            "failed_by_code": by(on("tv", "cast_fail"), "code"),
            "never_played": len(never_tv_all),
            "never_played_by_reason": dict(Counter(r for _, r in never_tv_all).most_common()),
            "never_played_unseen_by_phone": len(never_tv),
            "orphaned": len(on("tv", "cast_orphaned")),
            "summary_outcomes": by(summaries_tv, "outcome"),
            "by_hdr": by(summaries_tv, "hdr"),
            "by_decoder": by(summaries_tv, "decoder"),
        },
        "never_played": never_total,
    }
    started = phone_started or metrics["casts"]["tv"]["started"]
    metrics["casts"]["never_played_rate"] = round(never_total / started, 3) if started else None

    # ---- latency
    start_summary = [e.num("start_ms") for e in summaries_phone]
    start_ready = [e.num("startup_ms") for e in phone_ready]
    ttff_summary = [e.num("ttff_ms") for e in summaries_tv]
    tv_ready = [e.num("startup_ms") for e in on("tv", "cast_ready")]
    start_values, start_source = (start_summary, "cast_summary.start_ms") if any(
        v is not None for v in start_summary) else (start_ready, "phone cast_ready.startup_ms")
    ttff_values, ttff_source = (ttff_summary, "cast_summary.ttff_ms") if any(
        v is not None for v in ttff_summary) else (tv_ready, "TV cast_ready.startup_ms")
    metrics["latency"] = {
        "start_ms": dict(percentiles(start_values), source=start_source),
        "ttff_ms": dict(percentiles(ttff_values), source=ttff_source),
        "phone_cast_ready_ms": percentiles(start_ready),
        "tv_cast_ready_ms": percentiles(tv_ready),
    }

    # ---- playback
    watched_tv = [e.num("watched_s") for e in summaries_tv if e.num("watched_s") is not None]
    watched_phone = [e.num("watched_s") for e in summaries_phone if e.num("watched_s") is not None]
    if watched_tv:
        watched_s, watch_source = sum(watched_tv), "TV cast_summary"
    elif watched_phone:
        watched_s, watch_source = sum(watched_phone), "phone cast_summary"
    else:
        watched_s = 0
        for cid, slot in tv_cast.items():
            ready, end = slot.get("cast_ready"), slot.get("cast_end")
            if ready is not None and end is not None and end.ts >= ready.ts:
                watched_s += (end.ts - ready.ts) / 1000
        watch_source = "TV cast_ready to cast_end"
    hours = watched_s / 3600
    rebuffer_starts = on("tv", "rebuffer_start")
    rebuffer_ends = on("tv", "rebuffer_end")
    rebuffer_ms = sum(e.num("held_ms") or 0 for e in rebuffer_ends)
    rebuffer_count = len(rebuffer_starts)
    if not rebuffer_starts and summaries_tv:
        rebuffer_count = sum(e.num("rebuffers") or 0 for e in summaries_tv)
        rebuffer_ms = sum(e.num("rebuffer_ms") or 0 for e in summaries_tv)
    metrics["playback"] = {
        "watched_hours": round(hours, 3),
        "watch_source": watch_source,
        "rebuffers": rebuffer_count,
        "rebuffer_s": round(rebuffer_ms / 1000, 1),
        "rebuffers_per_hour": round(rebuffer_count / hours, 2) if hours >= 0.05 else None,
        "rebuffer_s_per_hour": round(rebuffer_ms / 1000 / hours, 1) if hours >= 0.05 else None,
        "rebuffer_held_ms": percentiles([e.num("held_ms") for e in rebuffer_ends]),
        "starvations": len(on("tv", "starvation_begin")),
        "load_errors_by_error": by(on("tv", "load_error"), "error"),
        "player_recoveries_by_code": by(on("tv", "player_recovery"), "code"),
        "dropped_frames": sum(e.num("dropped_frames") or 0 for e in summaries_tv),
        "peak_kbps": percentiles([e.num("peak_kbps") for e in summaries_tv]),
    }

    # ---- control link
    phone_lost = on("phone", "control_lost")
    longest = [e.num("longest_drop_ms") for e in summaries_phone]
    metrics["control"] = {
        "phone_drops": len(phone_lost),
        "phone_drops_while_serving": sum(1 for e in phone_lost if e.get("serving") == "true"),
        "tv_drops_by_reason": by(on("tv", "control_lost"), "reason"),
        "redials_by_outcome": by(on("phone", "redial"), "outcome"),
        "reconnects": sum(e.num("reconnects") or 0 for e in summaries_phone) or
        sum(1 for e in on("phone", "redial") if e.get("outcome") == "resumed"),
        "longest_drop_ms": max([v for v in longest if v is not None], default=None),
        "reattach_gave_up": len(on("phone", "reattach_gave_up")),
        "reattach_gave_up_by_reason": by(on("phone", "reattach_gave_up"), "reason"),
        "drops_per_cast": round(len(phone_lost) / started, 2) if started else None,
        "tdls": {name: len(on("all", name)) for name in sorted({e.name for e in events if e.name.startswith("tdls")})},
        "http_busy": len(on("phone", "http_busy")),
        "http_evict": len(on("phone", "http_evict")),
        "knock_by_outcome": by(on("phone", "knock"), "outcome"),
        "prompt_unavailable": len(on("phone", "prompt_unavailable")),
    }

    # ---- crashes (journal + detailed log heads) and exits
    crash_blocks = defaultdict(list)  # device -> [(ts, thread, type, frame)]
    log_levels = defaultdict(Counter)  # device -> Counter[(level, area)]
    for device in devices:
        rows = sections[(device, "log")]
        index = 0
        while index < len(rows):
            ts, text = rows[index]
            m = LOG_RE.match(text)
            if m:
                level, area, message = m.group(1), m.group(2), m.group(3)
                if level in "WEF":
                    log_levels[device][(level, area)] += 1
                if area == "crash" and CRASH_HEAD_RE.match(message):
                    info = dict(re.findall(r"(\w+)=(\S+)", message.split("\n")[0]))
                    frame = None
                    look = index + 1
                    while look < len(rows) and rows[look][0] - ts <= 2000 and look - index < 400:
                        mm = LOG_RE.match(rows[look][1])
                        if mm and mm.group(2) == "crash":
                            if CRASH_HEAD_RE.match(mm.group(3)):
                                break
                            if frame is None:
                                frame = safe_frame(mm.group(3).strip())
                        look += 1
                    if frame is None:
                        frame = safe_frame(text)
                    crash_blocks[device].append((ts, info.get("thread"), info.get("type"), frame))
            index += 1
    crashes = []
    for e in on("all", "crash"):
        frame = None
        for ts, _, ctype, cframe in crash_blocks.get(e.device, []):
            if abs(ts - e.ts) <= 5000:
                frame = cframe
                break
        crashes.append({"device": e.device, "ts": e.ts, "thread": e.get("thread"), "type": e.get("type"), "frame": frame})
    for device, blocks in crash_blocks.items():
        for ts, thread, ctype, frame in blocks:
            if not any(c["device"] == device and abs(c["ts"] - ts) <= 5000 for c in crashes):
                crashes.append({"device": device, "ts": ts, "thread": thread, "type": ctype, "frame": frame})

    exits = []
    for device in devices:
        seen = {}
        for ts, text in sections[(device, "exits")]:
            reason = re.search(r"\breason=([A-Z0-9_]+)", text)
            reason = reason.group(1) if reason else "UNPARSED"
            key = (ts, reason)
            if key not in seen or len(text) > len(seen[key]):
                seen[key] = text
        for (ts, reason), text in sorted(seen.items()):
            frame = None
            trace = text.split("\n")[1:]
            main_at = next((i for i, l in enumerate(trace) if l.strip().startswith('"main"')), 0)
            for line in trace[main_at:] + trace[:main_at]:
                frame = safe_frame(line.strip())
                if frame:
                    break
            importance = re.search(r"\bimportance=(\d+)", text)
            exits.append({"device": device, "ts": ts, "reason": reason, "frame": frame,
                          "importance": int(importance.group(1)) if importance else None})

    system = defaultdict(lambda: {"fatal": [], "anr": [], "errors": Counter()})
    for device in devices:
        for ts, text in sections[(device, "system")]:
            m = SYS_LINE_RE.match(text)
            if not m:
                continue
            level, tag, message = m.group(1), m.group(2).strip(), m.group(3)
            tag_safe = tag if TAG_RE.match(tag) else REDACTED
            if "ANR in " in message:
                system[device]["anr"].append(ts)
            elif level in "FA" or (tag == "AndroidRuntime" and "FATAL EXCEPTION" in message):
                system[device]["fatal"].append(ts)
            if level in "EFA":
                system[device]["errors"][tag_safe] += 1

    anrs = [x for x in exits if x["reason"] == "ANR"]
    for device, info in system.items():
        for ts in info["anr"]:
            if not any(a["device"] == device and abs(a["ts"] - ts) <= 60_000 for a in anrs):
                anrs.append({"device": device, "ts": ts, "reason": "ANR", "frame": None, "from": "system"})
    metrics["stability"] = {
        "crashes": len(crashes),
        "crashes_by_type": dict(Counter("%s/%s/%s" % (c["device"], safe(c["type"]), safe(c["thread"])) for c in crashes).most_common()),
        "crash_frames": dict(Counter(c["frame"] for c in crashes if c["frame"]).most_common()),
        "anrs": len(anrs),
        "anr_frames": dict(Counter(a["frame"] for a in anrs if a.get("frame")).most_common()),
        "exits_by_reason": {d: dict(Counter(x["reason"] for x in exits if x["device"] == d).most_common()) for d in devices},
        # A cached process reclaimed in the background is Android's normal housekeeping, not a failure.
        "abnormal_exits": sum(1 for x in exits if x["reason"] not in NORMAL_EXITS and not background_exit(x)),
        "background_exits": sum(1 for x in exits if x["reason"] not in NORMAL_EXITS and background_exit(x)),
        "system_fatal_lines": {d: len(system[d]["fatal"]) for d in devices if d in system},
        "system_anr_lines": {d: len(system[d]["anr"]) for d in devices if d in system},
        "system_error_tags": {d: dict(system[d]["errors"].most_common(top_n)) for d in devices if d in system},
    }

    # ---- ui errors, subtitles, audio, updates, library, app start, uploads
    ui = on("all", "ui_error")
    metrics["ui_errors"] = {
        "total": len(ui),
        "by_what": by(ui, "what"),
        "by_where": by(ui, "where"),
        "by_device_what_where": dict(Counter("%s/%s/%s" % (e.device, safe(e.get("what", "none")), safe(e.get("where", "none"))) for e in ui).most_common()),
    }
    subs_all = on("all", "subtitle_load")
    # A search or download the TV asks for is journaled on the phone with via=tv and again on the TV.
    subs = [e for e in subs_all if not (e.device == "phone" and e.get("via") == "tv")]
    sub_fail = [e for e in subs if e.get("result") == "fail"]
    metrics["subtitles"] = {
        "events": len(subs),
        "phone_rows_for_tv": len(subs_all) - len(subs),
        "by_result": by(subs, "result"),
        "fail": len(sub_fail),
        "fail_by_source_step_cause": by(sub_fail, "source", "step", "cause"),
        "fail_by_format": by(sub_fail, "format"),
    }
    audio = on("all", "audio_track")
    audio_fail = [e for e in audio if e.get("result") in AUDIO_FAIL]
    metrics["audio"] = {
        "events": len(audio), "by_result": by(audio, "result"), "fail": len(audio_fail),
        "fail_by_result_codec": by(audio_fail, "result", "codec"),
        "by_via": by(audio, "via"),
    }
    updates = on("all", "update_result")
    update_fail = [e for e in updates if e.get("result") in UPDATE_FAIL]
    legacy = on("all", "update")
    legacy_fail = [e for e in legacy if (e.get("outcome") or "").startswith("failed")]
    attempts = update_attempts(update_fail, legacy_fail)
    metrics["updates"] = {
        "results": by(updates, "kind", "result"),
        "fail": len(attempts),
        "fail_rows": len(update_fail) + len(legacy_fail),
        "fail_by_kind_step_cause": by(update_fail, "kind", "step", "cause"),
        "tv_offers_by_outcome": by(legacy, "outcome"),
    }
    sync = on("all", "library_sync")
    metrics["library_sync"] = {
        "events": len(sync),
        "by_result": by(sync, "result"),
        "by_step": {step: dict(percentiles([e.num("ms") for e in sync if e.get("step") == step and e.get("result") == "ok"]),
                               fail=sum(1 for e in sync if e.get("step") == step and e.get("result") in LIBRARY_FAIL))
                    for step in sorted({str(safe(e.get("step", "none"))) for e in sync})},
        "fail": sum(1 for e in sync if e.get("result") in LIBRARY_FAIL),
    }
    starts = on("all", "app_start")
    # first_frame_ms is process start to first frame and means something only for kind=cold;
    # create_to_frame_ms (TV) is written for every kind.
    metrics["app_start"] = {
        d: dict(percentiles([e.num("first_frame_ms") for e in starts if e.device == d and e.get("kind") == "cold"]),
                cold_starts=sum(1 for e in starts if e.device == d and e.get("kind") == "cold"),
                by_kind=by([e for e in starts if e.device == d], "kind"),
                create_to_frame_ms=percentiles([e.num("create_to_frame_ms") for e in starts if e.device == d]))
        for d in devices
    }
    uploads = on("phone", "log_upload")
    token_days = [e.num("token_days") for e in uploads if e.num("token_days") is not None]
    metrics["log_upload_runs"] = {
        "runs": len(uploads), "by_result": by(uploads, "result"),
        "last_result": str(safe(uploads[-1].get("result"))) if uploads else None,
        "by_metered": by(uploads, "metered"),
        "last_token_days": token_days[-1] if token_days else None,
    }

    # ---- FlickLog levels
    metrics["flicklog"] = {}
    for d in devices:
        counts = log_levels.get(d, Counter())
        metrics["flicklog"][d] = {
            "E": sum(c for (lvl, _), c in counts.items() if lvl in "EF"),
            "W": sum(c for (lvl, _), c in counts.items() if lvl == "W"),
            "E_by_area": dict(Counter({str(safe(a)): c for (lvl, a), c in counts.items() if lvl in "EF"}).most_common(top_n)),
            "W_by_area": dict(Counter({str(safe(a)): c for (lvl, a), c in counts.items() if lvl == "W"}).most_common(top_n)),
        }

    # ---- events and volume
    metrics["events"] = {d: dict(Counter(e.name for e in events if e.device == d).most_common()) for d in devices}
    volume = {}
    for d in devices:
        per_day = defaultdict(Counter)
        for s in STAMPED:
            for ts, _ in sections[(d, s)]:
                per_day[day_of(ts)][s] += 1
        volume[d] = {day: dict(c) for day, c in sorted(per_day.items())}
    metrics["volume"] = volume

    # ---- upload health
    batch_ms = sorted(info["ms"] for info in loaded.batches.values() if info["ms"] is not None)
    in_window = [ms for ms in batch_ms if (since is None or ms >= since) and (until is None or ms < until)]
    window_start = since if since is not None else (min(all_ts) if all_ts else None)
    window_end = until if until is not None else ref_ms
    days_with = sorted({day_of(ms) for ms in in_window})
    # A day is covered by any batch made that UTC day, inside the window or not (the window's
    # first day starts at the run's time of day). Days before the first batch ever, and a last
    # day whose batch may simply not be due yet, are not missing.
    any_day = {day_of(ms) for ms in batch_ms}
    missing_days = []
    if window_start is not None and window_end is not None and batch_ms:
        first = max(window_start, batch_ms[0])
        day = first - first % DAY_MS
        last_day = window_end - 1 - (window_end - 1) % DAY_MS
        while day <= last_day:
            name = day_of(day)
            partial_end = day == last_day and window_end - day < DAY_MS
            if name not in any_day and not partial_end:
                missing_days.append(name)
            day += DAY_MS
    intervals = []
    # The window's start counts only when uploads were already running before it: a first
    # batch carries everything kept, so a fresh setup has no gap ahead of it.
    lead = [since] if since is not None and len(batch_ms) > len(in_window) and batch_ms[0] < since else []
    points = lead + in_window + [window_end]
    for a, b in zip(points, points[1:]):
        if a is not None and b is not None:
            intervals.append(b - a)
    longest_gap_h = round(max(intervals) / HOUR_MS, 1) if intervals and loaded.batches else None
    token = None
    if loaded.token_expires:
        token = sorted(loaded.token_expires)[-1][1]
    token_ms = parse_loose_time(token) if token and token not in ("none", "unknown") else None
    token_days_left = (token_ms - ref_ms) // DAY_MS if token_ms is not None else None
    incomplete = sorted(bid for bid, info in loaded.batches.items() if info["missing_parts"])
    gaps_in = [g for g in loaded.gaps if g["to_ms"] is None or since is None or g["to_ms"] >= since]
    lost = loaded.lost
    metrics["upload"] = {
        "batches": len(in_window),
        "batches_total": len(loaded.batches),
        "bundles": len(loaded.bundles),
        "days_with_batches": len(days_with),
        "missing_days": missing_days,
        "longest_gap_hours": longest_gap_h,
        "last_batch": fmt_ms(batch_ms[-1]) if batch_ms else None,
        "incomplete_batches": [b if BATCH_STAMP_RE.match(b) else REDACTED for b in incomplete],
        "gaps": [{"device": g["device"], "section": g["section"], "from": fmt_ms(g["from_ms"]), "to": fmt_ms(g["to_ms"])} for g in gaps_in],
        "unparsed_gap_notes": len(loaded.gap_notes),
        "outbox_lost": {"batches": sum(1 for n in loaded.lost.values() if n["kind"] == "batch"),
                        "parts": sum(1 for n in loaded.lost.values() if n["kind"] == "part")},
        "token_expires": fmt_ms(token_ms)[:10] if token_ms else (token if token in ("none", "unknown") else (REDACTED if token else None)),
        "token_days_left": token_days_left,
    }
    tv_latest = {}
    for ms, tv, status in sorted(loaded.tv_states, key=lambda x: (x[0] or 0)):
        tv_latest[tv] = (ms, status)
    metrics["tv_links"] = {
        tv: {"state": status["state"], "as_of": fmt_ms(ms),
             "copy_age_h": round((ms - status["copied_ms"]) / HOUR_MS, 1) if status.get("copied_ms") and ms else None,
             "skew_s": status.get("skew_s")}
        for tv, (ms, status) in sorted(tv_latest.items(), key=lambda kv: device_sort_key(kv[0]))
    }

    # ---- snapshot (allow-listed keys, token values)
    snap_keys = ("app", "version_code", "build", "android", "sdk", "wifi_band", "vpn", "battery_unrestricted",
                 "battery_saver", "notifications", "paired_tvs", "tv_connect", "auto_install_updates",
                 "open_when_cast", "overlay_allowed", "install_allowed", "paired_phones", "dv_decoder", "free_storage_mb")
    latest_snap = {}
    for device, snap, source_ms in store.snapshots:
        ms = parse_loose_time(snap.get("now", "")) or source_ms or 0
        if until is not None and ms >= until:
            continue
        if device not in latest_snap or ms >= latest_snap[device][0]:
            latest_snap[device] = (ms, snap)
    metrics["snapshot"] = {
        d: dict({"as_of": fmt_ms(ms)}, **{k: (safe_version(v) if k == "app" else safe(v)) for k, v in snap.items() if k in snap_keys})
        for d, (ms, snap) in sorted(latest_snap.items(), key=lambda kv: device_sort_key(kv[0]))
    }

    # ---- input health
    marks = {}
    for (d, s), counter in loaded.store.marks.items():
        if any(counter.values()):
            marks["%s/%s" % (d, s)] = dict(counter)
    metrics["input"] = {
        "files": loaded.files,
        "ignored_files": loaded.ignored_files,
        "problems": loaded.problems,
        "malformed_journal_lines": dict(bad_journal),
        "section_marks": marks,
        "stray_lines": loaded.stray,
        "unknown_devices": loaded.unknown_devices,
        "unknown_sections": loaded.unknown_sections,
    }

    # ---- vocabulary (for "new since last week")
    metrics["vocabulary"] = {
        "events": sorted({"%s:%s" % ("phone" if e.device == "phone" else "TV", e.name) for e in events
                          if NAME_RE.match(e.name)}),
        "cast_failed_codes": sorted({str(safe(e.get("code", "none"))) for e in phone_failed}),
        "tv_end_reasons": sorted({str(safe(e.get("reason", "none"))) for e in tv_ends}),
        "ui_errors": sorted({str(safe(e.get("what", "none"))) for e in ui}),
        "crash_types": sorted({str(safe(c["type"])) for c in crashes}),
        "exit_reasons": sorted({x["reason"] for x in exits if re.match(r"^[A-Z0-9_]+$", x["reason"])}),
        "subtitle_failures": sorted(metrics["subtitles"]["fail_by_source_step_cause"]),
        "load_errors": sorted(metrics["playback"]["load_errors_by_error"]),
        "flicklog_e_areas": sorted({"%s:%s" % ("phone" if d == "phone" else "TV", safe(a))
                                    for d in devices for (lvl, a) in log_levels.get(d, {}) if lvl in "EF"}),
    }

    # ================================ findings
    tvs = [d for d in devices if d.startswith("TV")]
    # crashes
    groups = defaultdict(list)
    for c in crashes:
        groups[(c["device"], str(safe(c["type"])), str(safe(c["thread"])))].append(c)
    for (device, ctype, thread), items in groups.items():
        frames = Counter(c["frame"] for c in items if c["frame"])
        add(Finding("high", "crash:%s:%s" % (device, ctype), "Crash %s on the %s thread (%s)" % (ctype, thread, device),
                    [(c["device"], c["ts"]) for c in items], versions,
                    {"top_frame": frames.most_common(1)[0][0] if frames else None}))
    # system FATAL not explained by a journal crash
    for device, info in system.items():
        loose = [ts for ts in info["fatal"] if not any(c["device"] == device and abs(c["ts"] - ts) <= 10_000 for c in crashes)]
        if loose:
            add(Finding("high", "system_fatal:%s" % device, "System log FATAL lines with no journal crash (%s)" % device,
                        [(device, ts) for ts in loose], versions))
    # ANRs
    anr_groups = defaultdict(list)
    for a in anrs:
        anr_groups[a["device"]].append(a)
    for device, items in anr_groups.items():
        frames = Counter(a["frame"] for a in items if a.get("frame"))
        add(Finding("high", "anr:%s" % device, "App not responding (ANR) on %s" % device,
                    [(a["device"], a["ts"]) for a in items], versions,
                    {"top_frame": frames.most_common(1)[0][0] if frames else None}))
    # other abnormal exits
    exit_groups = defaultdict(list)
    for x in exits:
        if x["reason"] in NORMAL_EXITS or x["reason"] == "ANR":
            continue
        if x["reason"] == "CRASH" and any(c["device"] == x["device"] and abs(c["ts"] - x["ts"]) <= 30_000 for c in crashes):
            continue
        exit_groups[(x["device"], x["reason"])].append(x)
    for (device, reason), items in exit_groups.items():
        # IMPORTANCE_CACHED (400) and above: Android reclaiming a background process, which is normal.
        background = all(background_exit(x) for x in items)
        severity = "high" if reason in HIGH_EXITS else \
            "medium" if reason in MEDIUM_EXITS and not background else "low"
        title = ("Crash exit with no journal crash line (%s)" % device) if reason == "CRASH" else \
            "Abnormal exit %s (%s)" % (safe(reason), device)
        add(Finding(severity, "exit:%s:%s" % (device, reason), title, [(x["device"], x["ts"]) for x in items], versions))
    # casts that never played
    # Each cast once: the phone's view, plus TV starts the phone has no record of.
    if never_phone or never_tv:
        reasons = Counter(["phone:" + r for _, r in never_phone] + ["tv:" + r for _, r in never_tv])
        add(Finding("high", "never_played", "Casts that never reached playing",
                    [(e.device, e.ts) for e, _ in never_phone + never_tv], versions,
                    {"by_reason": dict(reasons.most_common()), "of_started": started,
                     "tv_only": len(never_tv)}))
    # ui errors
    ui_groups = defaultdict(list)
    for e in ui:
        ui_groups[(e.device, str(safe(e.get("what", "none"))), str(safe(e.get("where", "none"))))].append(e)
    for (device, what, where), items in ui_groups.items():
        causes = by(items, "cause")
        # A cast or playback error face (error_*_title) is high at once; any other message when seen often.
        severity = "high" if len(items) >= 5 or re.match(r"^error_[a-z0-9_]+_title$", what) else "medium"
        add(Finding(severity, "ui_error:%s:%s:%s" % (device, what, where),
                    "Error shown: %s on %s (%s)" % (what, where, device), hit(items), versions, {"causes": causes}))
    # upload health
    if not loaded.batches and not loaded.bundles:
        add(Finding("high", "upload:no_logs", "No logs found in the input", [], versions))
    elif not loaded.batches:
        add(Finding("medium", "upload:no_batches", "No daily upload batches in the input (bundles only)", [], versions))
    else:
        if not in_window:
            add(Finding("high", "upload:none_in_window", "No upload batches in the window", [], versions))
        elif longest_gap_h is not None and longest_gap_h > 48:
            add(Finding("high", "upload:gap", "Daily upload stalled: %s h without a batch" % longest_gap_h, [], versions,
                        {"missing_days": missing_days}))
        elif longest_gap_h is not None and longest_gap_h > 30:
            add(Finding("medium", "upload:late", "Daily upload late: %s h between batches" % longest_gap_h, [], versions,
                        {"missing_days": missing_days}))
        if incomplete:
            add(Finding("medium", "upload:incomplete", "Batches with missing parts", [], versions,
                        {"batches": metrics["upload"]["incomplete_batches"]}))
    if token_days_left is not None and token_days_left <= 21:
        add(Finding("high" if token_days_left <= 7 else "medium", "upload:token", "Upload token expires in %d days (%s)" % (token_days_left, metrics["upload"]["token_expires"])
                    if token_days_left >= 0 else "Upload token expired (%s)" % metrics["upload"]["token_expires"], [], versions))
    upload_bad = [e for e in uploads if (e.get("result") or "").split(":")[0] in UPLOAD_BROKEN]
    if upload_bad:
        add(Finding("high", "upload:refused", "Upload stopped: token, repository or setup", hit(upload_bad), versions,
                    {"results": by(upload_bad, "result")}))
    upload_fail = [e for e in uploads if (e.get("result") or "").split(":")[0] not in UPLOAD_OK and e not in upload_bad]
    if len(upload_fail) >= 3:
        add(Finding("medium", "upload:failing", "Upload runs failing", hit(upload_fail), versions, {"results": by(upload_fail, "result")}))
    # missing TV logs
    if loaded.batches or loaded.bundles:
        if not tvs and not any(info["state"] == "too_old" for info in metrics["tv_links"].values()):
            add(Finding("high", "tv:missing", "No TV logs at all in the input", [], versions,
                        {"tv_states": {tv: s["state"] for tv, s in metrics["tv_links"].items()}}))
        too_old = {tv for tv, info in metrics["tv_links"].items() if info["state"] == "too_old"}
        for tv in tvs:
            if tv not in too_old and not sections[(tv, "journal")] and not sections[(tv, "log")]:
                add(Finding("high", "tv:empty:%s" % tv, "No TV journal or log lines in the window (%s)" % tv, [], versions))
        for tv, info in metrics["tv_links"].items():
            if info["state"] == "too_old":
                add(Finding("medium", "tv:too_old:%s" % tv, "Update Flick on the TV: too old to send logs (%s)" % tv, [], versions))
            elif info["state"] == "no_copy":
                add(Finding("high", "tv:state:%s" % tv, "Latest batch has no TV logs: %s (%s)" % (info["state"], tv), [], versions))
            elif info["copy_age_h"] is not None and info["copy_age_h"] > 48:
                add(Finding("medium", "tv:stale:%s" % tv, "TV log copy %s h old in the latest batch (%s)" % (info["copy_age_h"], tv), [], versions))
            if info["skew_s"] is not None and abs(info["skew_s"]) > 120:
                add(Finding("low", "tv:skew:%s" % tv, "TV clock %+d s off the phone (%s)" % (info["skew_s"], tv), [], versions))
    gap_groups = defaultdict(list)
    for g in gaps_in:
        gap_groups[(g["device"], g["section"])].append(g)
    for (device, section), items in gap_groups.items():
        # system and exits are read fresh from Android each time; a gap there loses nothing Flick kept.
        severity = "low" if section in ("system", "exits") else "medium"
        add(Finding(severity, "gap:%s:%s" % (device, section),
                    "Lines lost before upload: %s %s (%d gaps)" % (device, section, len(items)),
                    [(device, g["from_ms"]) for g in items] + [(device, g["to_ms"]) for g in items], versions,
                    {"gaps": len(items)}))
    if lost:
        add(Finding("medium", "upload:lost", "Upload lost data: outbox files deleted unsent", [], versions,
                    {"batches": sum(1 for n in lost.values() if n["kind"] == "batch"),
                     "parts": sum(1 for n in lost.values() if n["kind"] == "part"),
                     "names": [name for name in sorted(lost)
                               if BATCH_STAMP_RE.match(name) or re.fullmatch(r"\d{8}T\d{6}Z-p\d+of\d+\.txt\.gz", name)][:8]}))
    # control link
    gave_up = on("phone", "reattach_gave_up")
    if gave_up:
        add(Finding("medium", "control:gave_up", "Phone gave up reconnecting to the TV mid-cast", hit(gave_up), versions,
                    {"by_reason": metrics["control"]["reattach_gave_up_by_reason"]}))
    if phone_lost:
        add(Finding("medium" if len(phone_lost) >= 5 else "low", "control:drops", "Control link drops (phone)",
                    hit(phone_lost), versions, {"drops_per_cast": metrics["control"]["drops_per_cast"]}))
    # playback
    if rebuffer_count:
        rate = metrics["playback"]["rebuffers_per_hour"]
        severity = "medium" if rate is not None and rate > 1 else "low"
        add(Finding(severity, "playback:rebuffer", "Rebuffering during playback", hit(rebuffer_starts) or [], versions,
                    {"per_hour": rate, "total_s": metrics["playback"]["rebuffer_s"], "count": rebuffer_count}))
    for name, label in (("load_error", "Player load errors"), ("player_recovery", "Player recoveries")):
        items = on("tv", name)
        if items:
            add(Finding("medium" if len(items) >= 3 else "low", "playback:%s" % name, label, hit(items), versions,
                        {"by": by(items, "error" if name == "load_error" else "code")}))
    starving = on("tv", "starvation_begin")
    if starving:
        add(Finding("low", "playback:starvation", "Mid-film starvation episodes", hit(starving), versions))
    # subtitles / audio / updates / library
    sub_groups = defaultdict(list)
    for e in sub_fail:
        sub_groups[(str(safe(e.get("source", "none"))), str(safe(e.get("step", "none"))))].append(e)
    for (source, step), items in sub_groups.items():
        add(Finding("medium", "subtitle:%s:%s" % (source, step), "Subtitle %s failed (%s)" % (step, source), hit(items), versions,
                    {"causes": by(items, "cause"), "formats": by(items, "format")}))
    if audio_fail:
        add(Finding("medium", "audio:fail", "Audio track switch failed", hit(audio_fail), versions,
                    {"by": by(audio_fail, "result", "codec")}))
    upd_groups = defaultdict(list)
    for attempt in attempts:
        upd_groups[attempt["target"]].append(attempt)
    for target, items in upd_groups.items():
        rows = [e for a in items for e in a["rows"]]
        add(Finding("medium", "update:%s" % target, "Update failed (%s)" % target,
                    [(a["rows"][0].device, a["rows"][0].ts) for a in items], versions,
                    {"by_kind_step_cause": by([e for e in rows if e.name == "update_result"], "kind", "step", "cause"),
                     "tv_offer_outcomes": by([e for e in rows if e.name == "update"], "outcome")}))
    sync_fail = [e for e in sync if e.get("result") in LIBRARY_FAIL]
    if sync_fail:
        add(Finding("medium", "library:fail", "Library sync failed", hit(sync_fail), versions, {"by": by(sync_fail, "step", "result")}))
    for step, stats in metrics["library_sync"]["by_step"].items():
        if stats["p90"] is not None and stats["p90"] > 5000 and stats["n"] >= 3:
            slow = [e for e in sync if str(safe(e.get("step"))) == step and e.get("result") == "ok" and (e.num("ms") or 0) > 5000]
            add(Finding("low", "library:slow:%s" % step, "Library sync slow at %s (p90 %d ms)" % (step, stats["p90"]), hit(slow), versions))
    for d, stats in metrics["app_start"].items():
        limit = 1500 if d == "phone" else 3000
        if stats["p90"] is not None and stats["p90"] > limit and stats["n"] >= 3:
            slow = [e for e in starts if e.device == d and e.get("kind") == "cold" and (e.num("first_frame_ms") or 0) > limit]
            add(Finding("low", "app_start:%s" % d, "Slow cold start on %s (p90 %d ms)" % (d, stats["p90"]), hit(slow), versions))
    # input problems
    unreadable = [p for p in loaded.problems if p["problem"] in ("unreadable", "truncated_gzip", "not_a_flick_log", "batch_without_id", "missing")]
    if unreadable:
        add(Finding("medium", "input:unreadable", "Input files unreadable or cut short", [], versions,
                    {"files": dict(Counter("%s:%s" % (p["file"], p["problem"]) for p in unreadable))}))
    noisy = sum(bad_journal.values()) + loaded.stray + loaded.unknown_devices + loaded.unknown_sections
    if noisy:
        add(Finding("low", "input:malformed", "Malformed or unknown lines skipped", [], versions,
                    {"journal": dict(bad_journal), "stray": loaded.stray, "unknown_devices": loaded.unknown_devices,
                     "unknown_sections": loaded.unknown_sections}))
    for key, counter in marks.items():
        if counter.get("unavailable"):
            section = key.split("/")[1]
            add(Finding("medium" if section in ("journal", "log") else "low", "input:unavailable:%s" % key,
                        "Section unavailable: %s" % key, [], versions, {"times": counter["unavailable"]}))
        if counter.get("cut_lines"):
            add(Finding("low", "input:cut:%s" % key, "Lines cut by the report size limit: %s" % key, [], versions,
                        {"lines": counter["cut_lines"]}))

    # ---- baseline
    metrics["key_metrics"] = key_metrics(metrics)
    if baseline:
        for f in compare(metrics, baseline):
            add(f)

    findings.sort(key=lambda f: (SEVERITY_RANK[f.severity], not f.key.startswith(("crash:", "anr:", "system_fatal:", "exit:")),
                                 -f.count, -(parse_loose_time(f.last or "") or 0), f.key))
    metrics["findings"] = [f.as_json() for f in findings]
    high = sum(1 for f in findings if f.severity == "high")
    medium = sum(1 for f in findings if f.severity == "medium")
    metrics["headline"] = "All good" if not high and not medium else (
        "%d high, %d medium: %s" % (high, medium, "; ".join(
            f.title for f in [f for f in findings if f.severity in ("high", "medium")][:3])))
    return metrics


# --------------------------------------------------------------------------------------------
# Baseline comparison.

def key_metrics(m: dict) -> dict:
    casts_phone, casts_tv = m["casts"]["phone"], m["casts"]["tv"]
    started = casts_phone["started"] or casts_tv["started"]
    return {
        "casts_started": started,
        "watched_hours": m["playback"]["watched_hours"],
        "crashes": m["stability"]["crashes"],
        "anrs": m["stability"]["anrs"],
        "abnormal_exits": m["stability"]["abnormal_exits"],
        "never_played_rate": m["casts"]["never_played_rate"],
        "never_played": m["casts"]["never_played"],
        "rebuffers_per_hour": m["playback"]["rebuffers_per_hour"],
        "rebuffer_s_per_hour": m["playback"]["rebuffer_s_per_hour"],
        "start_ms_p90": m["latency"]["start_ms"]["p90"],
        "ttff_ms_p90": m["latency"]["ttff_ms"]["p90"],
        "drops_per_cast": m["control"]["drops_per_cast"],
        "reattach_gave_up": m["control"]["reattach_gave_up"],
        "ui_errors": m["ui_errors"]["total"],
        "subtitle_fail": m["subtitles"]["fail"],
        "audio_fail": m["audio"]["fail"],
        "update_fail": m["updates"]["fail"],
        "library_sync_fail": m["library_sync"]["fail"],
        "phone_app_start_p90": (m["app_start"].get("phone") or {}).get("p90"),
        "flicklog_E_phone": (m["flicklog"].get("phone") or {}).get("E", 0),
        "flicklog_E_tv": sum(v["E"] for d, v in m["flicklog"].items() if d.startswith("TV")),
    }


# name -> (kind, high?, floor)
RULES = {
    "crashes": ("count", True, 1),
    "anrs": ("count", True, 1),
    "abnormal_exits": ("count", False, 2),
    "never_played": ("count", True, 2),
    "never_played_rate": ("rate", True, 0.05),
    "rebuffers_per_hour": ("rate", False, 0.5),
    "rebuffer_s_per_hour": ("rate", False, 5),
    "start_ms_p90": ("latency", False, 500),
    "ttff_ms_p90": ("latency", False, 500),
    "drops_per_cast": ("rate", False, 0.5),
    "reattach_gave_up": ("count", False, 1),
    "ui_errors": ("count", False, 2),
    "subtitle_fail": ("count", False, 2),
    "audio_fail": ("count", False, 2),
    "update_fail": ("count", False, 1),
    "library_sync_fail": ("count", False, 2),
    "phone_app_start_p90": ("latency", False, 200),
    "flicklog_E_phone": ("count", False, 20),
    "flicklog_E_tv": ("count", False, 20),
}


def compare(m: dict, baseline: dict) -> list:
    out = []
    now, before = m["key_metrics"], baseline.get("key_metrics") or {}
    versions = Versions()
    cast_ok = (now.get("casts_started") or 0) >= 3 and (before.get("casts_started") or 0) >= 3
    watch_ok = (now.get("watched_hours") or 0) >= 0.5 and (before.get("watched_hours") or 0) >= 0.5
    regressions = {}
    for name, (kind, high, floor) in RULES.items():
        cur, prev = now.get(name), before.get(name)
        if cur is None or prev is None:
            continue
        if name in ("never_played_rate", "drops_per_cast", "start_ms_p90", "ttff_ms_p90") and not cast_ok:
            continue
        if name in ("rebuffers_per_hour", "rebuffer_s_per_hour") and not watch_ok:
            continue
        worse = cur - prev >= floor and (cur > prev * (1.25 if kind == "latency" else 1.5) or prev == 0)
        if worse:
            regressions[name] = {"now": cur, "before": prev}
            out.append(Finding("high" if high else "medium", "regression:%s" % name,
                               "Worse than last week: %s %s -> %s" % (name, prev, cur), [], versions,
                               {"now": cur, "before": prev}))
    m["regressions"] = regressions
    m["baseline_key_metrics"] = {k: v for k, v in before.items() if isinstance(v, (int, float)) or v is None}
    new_vocab = {}
    for name, items in (m.get("vocabulary") or {}).items():
        old = set((baseline.get("vocabulary") or {}).get(name) or [])
        if not old and name not in (baseline.get("vocabulary") or {}):
            continue
        fresh = [x for x in items if x not in old and x != REDACTED]
        if fresh:
            new_vocab[name] = fresh
            out.append(Finding("low", "new:%s" % name, "New this week in %s: %s" % (name, ", ".join(fresh[:8])),
                               [], versions, {"items": fresh}))
    m["new_vocabulary"] = new_vocab
    return out


# --------------------------------------------------------------------------------------------
# Markdown.

def md_value(value):
    if value is None:
        return "-"
    if isinstance(value, float):
        return ("%.2f" % value).rstrip("0").rstrip(".")
    return str(value)


def render_markdown(m: dict) -> str:
    out = []
    w = m["window"]
    out.append("# Flick weekly health")
    out.append("")
    out.append("**%s**" % m["headline"])
    out.append("")
    out.append("Window %s to %s (data %s to %s), %d files, %d batches, %d bundles." % (
        md_value(w["since"]), md_value(w["until"]), md_value(w["data_first"]), md_value(w["data_last"]),
        m["input"]["files"], m["upload"]["batches"], m["upload"]["bundles"]))
    for device, rows in m["versions"].items():
        if rows:
            out.append("- %s versions: %s" % (device, ", ".join(r["version"] for r in rows)))
    out.append("")
    out.append("## Findings")
    out.append("")
    if not m["findings"]:
        out.append("None.")
    for f in m["findings"]:
        line = "- **%s** %s" % (f["severity"].upper(), f["title"])
        if f["count"]:
            line += " - %d" % f["count"]
        if f["first"]:
            line += ", %s to %s" % (f["first"], f["last"])
        if f["devices"]:
            line += ", %s" % "/".join(f["devices"])
        if f["versions"]:
            line += ", versions %s" % ", ".join(f["versions"])
        out.append(line)
        if f["pointers"]:
            out.append("  - look at: %s" % "; ".join(f["pointers"]))
        detail = f["detail"]
        if detail:
            bits = []
            for key, value in detail.items():
                if value in (None, {}, []):
                    continue
                if isinstance(value, dict):
                    value = ", ".join("%s %s" % (k, v) for k, v in list(value.items())[:6])
                elif isinstance(value, list):
                    value = ", ".join(str(v) for v in value[:8])
                bits.append("%s: %s" % (key, value))
            if bits:
                out.append("  - %s" % "; ".join(bits))
    out.append("")
    out.append("## Metrics")
    out.append("")
    out.append("| Metric | This week | Last week |")
    out.append("| --- | --- | --- |")
    regressions = m.get("regressions", {})
    before = m.get("baseline_key_metrics")
    for key, value in m["key_metrics"].items():
        last = md_value(before.get(key)) if before is not None else ""
        mark = " (worse)" if key in regressions else ""
        out.append("| %s | %s%s | %s |" % (key, md_value(value), mark, last))
    up = m["upload"]
    out.append("| upload days with batches | %s | |" % up["days_with_batches"])
    out.append("| upload longest gap h | %s | |" % md_value(up["longest_gap_hours"]))
    out.append("| upload token days left | %s | |" % md_value(up["token_days_left"]))
    lat = m["latency"]
    out.append("| start ms p50/p90/max | %s/%s/%s | |" % tuple(md_value(lat["start_ms"][k]) for k in ("p50", "p90", "max")))
    out.append("| ttff ms p50/p90/max | %s/%s/%s | |" % tuple(md_value(lat["ttff_ms"][k]) for k in ("p50", "p90", "max")))
    out.append("")
    text = "\n".join(out) + "\n"
    return scrub_markdown(text)


def scrub_markdown(text: str) -> str:
    """Last guard: a line that still looks like a log line is dropped."""
    kept = []
    for line in text.split("\n"):
        stripped = line.lstrip("-|* ")
        if re.match(r"^\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}\.\d{3}Z? +(?:[IWEDVF] \[|\S+ \S+=|reason=|\d+ +\d+ )", stripped):
            kept.append("(line removed)")
        else:
            kept.append(line)
    return "\n".join(kept)


# --------------------------------------------------------------------------------------------

def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Flick weekly health report from log batches and bundles.")
    parser.add_argument("inputs", nargs="+", help="directories or files (*.txt.gz batch parts, flick-logs-*.txt)")
    parser.add_argument("--since", help="window start, ISO (inclusive)")
    parser.add_argument("--until", help="window end, ISO (exclusive); also the reference time for token expiry")
    parser.add_argument("--baseline", help="metrics JSON from the previous week")
    parser.add_argument("--json", help="write metrics JSON here")
    parser.add_argument("--markdown", help="write the Markdown report here")
    parser.add_argument("--top", type=int, default=10, help="top N areas and tags")
    args = parser.parse_args(argv)
    try:
        since = parse_user_time(args.since) if args.since else None
        until = parse_user_time(args.until) if args.until else None
    except ValueError:
        parser.error("--since/--until must be ISO dates or date-times")
    baseline = None
    if args.baseline:
        try:
            with open(args.baseline, encoding="utf-8") as handle:
                baseline = json.load(handle)
        except (OSError, ValueError) as error:
            print("baseline unreadable: %s" % type(error).__name__, file=sys.stderr)
    ref_ms = until if until is not None else int(dt.datetime.now(dt.timezone.utc).timestamp() * 1000)
    loaded = load(args.inputs)
    metrics = analyze(loaded, since, until, ref_ms, baseline, top_n=args.top)
    markdown = render_markdown(metrics)
    if args.json:
        with open(args.json, "w", encoding="utf-8") as handle:
            json.dump(metrics, handle, indent=2, sort_keys=False)
            handle.write("\n")
    if args.markdown:
        with open(args.markdown, "w", encoding="utf-8") as handle:
            handle.write(markdown)
    if not args.json and not args.markdown:
        sys.stdout.write(markdown)
    return 0


if __name__ == "__main__":
    sys.exit(main())
