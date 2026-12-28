# Flick logs v1: sharing phone and TV logs without a computer

Status: **approved 2026-12-09**; retention and refresh amended by `log-upload.md` (logs v2,
2026-12-28). This is the binding contract for the in-app log bundle: what
each app keeps, how the phone fetches a TV's logs over the paired link, what the shared file
looks like, and what is masked before it leaves the phone. Both modules implement exactly
this; the fixtures in §10 are byte-for-byte test inputs.

## 1. Scope

The person opens **Settings → Diagnostics** on the phone and taps **Share logs**. The phone
builds one UTF-8 text file holding its own logs and the logs of every TV it is paired with,
masks it (§8) and hands it to Android's share sheet. Nothing is uploaded anywhere by Flick.

A TV's logs come over a **fourth WebSocket**, `/logs`, on the TV's control port, beside
`/control`, `/library` and `/update`. None of those changes. `/logs` exists in every build,
Play builds included (it installs nothing).

The phone keeps the newest copy of each paired TV's logs (§6), so a TV that is off or out of
reach at share time still contributes its last copy, marked with its age.

## 2. What each app keeps

Both apps keep, under `noBackupFilesDir` (never backed up or transferred):

1. **Journal** — the existing `IncidentJournal` file (4,000–5,000 lines since logs v2, strict
   token grammar).
2. **Detailed log** — every `FlickLog` line at I, W and E (and V/D in debug builds only), also
   written to disk under `flick-log/`. Since logs v2 (`log-upload.md` §2) `current.log` rotates
   at 1 MiB into `old-<UTC stamp>.log` segments kept for up to 9 days under a cap (phone
   24 MiB, TV 12 MiB); v1 kept `current.log` plus one `previous.log` of 512 KiB. Line shape:
   `<UTC ISO-8601 millis> <level letter> [<area>] <message>`, e.g.
   `2026-12-09T02:15:03.120Z I [ws] control lost EOFException`. The in-memory ring and its
   current users are unchanged. Writing happens on one daemon thread, buffered, flushed within
   2 s of a write, at once for W and E, and synchronously (bounded at 500 ms) by the crash
   recorder. A write failure loses lines, never the caller.
3. **Crashes** — an uncaught-exception handler, chained in front of the previous one, writes
   one journal line `crash thread=<main|other> type=<SimpleClassName, cut to 40 characters>`
   and the full stack trace (each cause, at most 60 frames each, every line in the detailed
   log's own line shape) to the detailed log, flushes, then calls the previous handler. It
   never throws and never swallows the crash.

Nothing else is stored. The following are read only when a report is built (§3):

4. **Exit history** (API 30+): the newest 10 `ActivityManager.getHistoricalProcessExitReasons`
   records for the app's own package. For `REASON_ANR` the first 150 lines of the trace
   (read at most 128 KiB) follow the record.
5. **System log**: the app's own lines from Android's log, which an app without `READ_LOGS`
   may read for its own UID only: `logcat -d -v threadtime -v UTC -v year -t 3000` with filter
   `FlickPhone:S FlickTV:S FlickJournal:S *:W` (the silenced tags are already in 1–2), buffers
   `main`, `system` and `crash` (falling back to the default buffers if that fails), at most
   3 s and 512 KiB, newest kept.
6. **Snapshot**: `key: value` lines describing the device and the app's state right now
   (§4).

## 3. Device report

One device's logs, as one UTF-8 text block. Sections in this order, each starting with a line
`== <name>`; a section that has nothing says so in one line (`(none)`, `(unavailable: <why>)`).

```text
== snapshot
== journal
== log
== exits
== system
```

- `journal`: the journal file, oldest first.
- `log`: the segments then `current.log`, oldest first; read newest first and stopped once the
  4 MiB report is full, so older segments are not read at all.
- `exits`: one line per record, newest first:
  `<UTC ISO> reason=<NAME> status=<n> importance=<n> pss_kb=<n> rss_kb=<n> description=<text>`
  (`NAME` without the `REASON_` prefix; `description` as Android gives it, or `none`), then
  any ANR trace lines indented by two spaces.
- `system`: the logcat output as read.

A report is at most 4 MiB of UTF-8; past that each section is cut from its oldest end, with one
line `(… <n> older lines cut)` where the cut happened.

## 4. Snapshot keys

Values are short ASCII; a value that cannot be read is `unknown`. Never an SSID, BSSID, MAC,
account, device name chosen by the person, address or file name.

Both apps: `app` (versionName), `version_code`, `build` (debug / release / benchmark),
`android` (release), `sdk`, `device` (`Build.MANUFACTURER Build.MODEL`), `uptime_min`,
`now` (UTC ISO), `zone` (current offset, e.g. `-05:00`), `wifi_band` (2.4 / 5 / 6 / none),
`wifi_mhz`, `wifi_rssi_dbm`, `wifi_link_mbps`, `vpn` (true/false).

Phone adds: `battery_unrestricted` (ignoring battery optimizations), `battery_saver`,
`notifications`, `paired_tvs` (count), `control` (the control connection's status name),
`casting` (true/false), `tv_connect` (the person's Ask/Automatic choice) and
`auto_install_updates`, where those settings exist.

TV adds: `open_when_cast` (the opt-in), `overlay_allowed` ("Display over other apps"),
`install_allowed`, `paired_phones` (count), `display` (`<w>x<h>@<hz>`), `hdr` (supported HDR
types), `dv_decoder` (true/false), `free_storage_mb`.

## 5. The `/logs` channel

### 5.1 Transport

- Endpoint: `ws://<tv-host>:<control-port>/logs` on the TV's existing control server.
- The TV applies the same gates as `/update` before reading a frame: binding published, exact
  `Host` pin, private-IPv4 peer. It has its own pre-auth permit pool (max 2 concurrent, 1 per
  peer).
- Frames are at most 16 KiB (16384 bytes) in both directions.
- Text frames: one strict UTF-8 JSON object, read with control v2's strict reader. Every frame
  has `"t"` and `"v":1`.
- Binary frames: only TV → phone, only between `logBegin` and `logEnd`.
- An old TV has no `/logs` route: the upgrade fails with HTTP 404. The phone reads that as
  "this TV's Flick is too old to send its logs" and does not redial `/logs` to that TV until
  the next control-v2 authentication.

### 5.2 Handshake (mutual proof, six-second deadline)

Exactly update channel §3, with its own frame names and transcript label, so a logs proof can
never be replayed on another channel or the reverse:

```json
{"t":"logHello","v":1,"tvId":"<22>","keyId":"<22>","clientNonce":"<22>"}
{"t":"logChallenge","v":1,"tvId":"<22>","keyId":"<22>","clientNonce":"<echo>","serverNonce":"<22>","peerIp":"<phone-ipv4>","serverHost":"<tv-ipv4>","serverPort":42421}
{"t":"logProof","v":1,"clientNonce":"<same>","serverNonce":"<same>","proof":"<43>"}
{"t":"logReady","v":1,"serverNonce":"<same>","proof":"<43>"}
{"t":"logDenied","v":1}
```

The steps, checks, one-proof-per-challenge rule, constant-time comparisons and failure closes
(`logDenied` then 1008) are those of update channel §3, step for step. The phone dials only the
endpoint control v2 last verified, only while control v2 is authenticated, and requires
`peerIp` to equal that control session's `peerIp`. HMAC-SHA256 over the same length-prefixed
field list, with the first field `Flick-Logs-V1`:

```text
Flick-Logs-V1
client            (server proof: "server")
1
tvId
keyId
clientNonce
serverNonce
peerIp
serverHost
serverPort        (canonical decimal)
```

A logs denial never marks a pairing `needsRepair` and touches no other channel.

### 5.3 Request and transfer

After verifying `logReady` the phone sends one request:

```json
{"t":"logRequest","v":1}
```

The TV builds its device report (§3), gzips it and answers:

```json
{"t":"logBegin","v":1,"versionCode":1244,"versionName":"1.0.1244","nowMs":1765246503120,"size":81234,"rawSize":604112,"sha256":"<64 lowercase hex of the gzip bytes>"}
```

then exactly `size` bytes of gzip in binary frames of 1–16384 bytes, then

```json
{"t":"logEnd","v":1}
```

and closes with 1000. `nowMs` is the TV's wall clock read right before it sends `logBegin`; the
phone compares it with its own clock when `logBegin` arrives, to show clock skew. Limits: `rawSize` and `size` are each 1 … 4194304 (4 MiB). The phone checks
`size`, the SHA-256, that the gzip inflates to exactly `rawSize` bytes (never inflating past
4 MiB) and that the result is UTF-8; any failure discards the transfer and keeps the previous
copy. The TV sends `{"t":"logFailed","v":1}` and closes 1000 if it cannot build the report.

- The TV allows 30 s from `logRequest` to `logEnd`; the phone gives up after 15 s with no
  frame or 30 s in all.
- A second `logRequest`, a binary frame from the phone, or any other text frame after
  authentication except an unknown `t` (ignored, logged by type only) closes 1008.
- At most 2 authenticated logs sessions at a time; a third is answered `logFailed`.
- Building the report runs off the main thread and never blocks playback; it reads files and
  runs `logcat` exactly as §2 describes.

### 5.4 Errors and unknowns

As update channel §10: a malformed known frame closes 1008; an oversize frame is refused with
1009; unknown fields are ignored; a known `t` with `v` other than 1 closes; before
authentication the TV closes on the third unknown frame.

## 6. The phone's copies of TV logs

- One copy per paired TV: the gzip bytes and a small record (`copiedAtMs`, the TV's
  `versionCode`, `nowMs`) under `noBackupFilesDir/tv-logs/`. A new copy replaces the old one
  only once it has been fully verified.
- Forgetting a TV deletes its copy. Copies of TVs no longer paired are deleted when a report is
  built.
- **Refresh:** 20 s after each control-v2 authentication, the phone fetches that TV's logs if
  its copy is older than 15 minutes, or older than 2 minutes and control v2 has dropped since
  the copy was taken. A drop before the 20 s are up cancels it. While a cast is starting or
  playing, or a TV update, TV setup or phone self-update holds the TV, the fetch waits another
  20 s, at most 3 times, and is then skipped until the next authentication: a film's first
  minutes must never share the TV's CPU or the link with a report. It never retries a failed
  fetch before the next authentication.
- **On share:** if control v2 is authenticated, the phone fetches that TV's logs live (8 s
  budget); otherwise, or if that fails, it uses the copy.
- **After a cast (logs v2):** 60 s after a cast ends, if control v2 is still authenticated, the
  TV is not busy and the copy is older than 2 minutes, the phone fetches a copy; a cast start
  cancels it. The daily upload also fetches live before it builds a batch (`log-upload.md` §6).

## 7. The shared file

`flick-logs-<local yyyyMMdd-HHmm>.txt`, written under the phone's cache, shared through a
`FileProvider` with `ACTION_SEND`, `text/plain`, `EXTRA_STREAM` only (no `EXTRA_TEXT`), read
permission granted to the receiving app. Older shared files are deleted when a new one is
made. Layout:

```text
Flick logs
made: <UTC ISO> (phone zone <offset>)
phone: Flick <versionName> (<versionCode>), Android <release>, <manufacturer> <model>
TV 1: live, Flick <versionName> (<versionCode>), TV clock <+/-n s> vs phone
TV 2: copy from <UTC ISO> (<n> h ago), Flick <versionName> (<versionCode>)
TV 3: no copy yet
masked: addresses, names, links, paths

#### phone
<device report>

#### TV 1
<device report>
```

TVs are numbered in the order the phone's pairing store lists them; a TV's own name never
appears (§8). A TV whose `/logs` answered 404 says `TV n: Flick too old to send logs` (plus
its copy, if one exists).

## 8. Masking

Applied by the phone to the whole file just before it is written (the TV sends its report
unmasked; the phone's copies are kept unmasked in private storage). In this order:

1. **Known names → `TV n`**: every paired TV's stored name and the name control v2 last
   reported, longest first, exact and case-sensitive, names of 3+ characters only.
2. **URLs → scheme and host**: `scheme://host[:port]` stays, the rest of the URL (path,
   query, fragment, user info) goes. Applies to any `<scheme>://` token.
3. **IPv4 → last two numbers**: `a.b.c.d` with each part 0–255, not inside a longer dotted
   run of digits, becomes `*.*.c.d`.
4. **IPv6 → `<ipv6>`**, **MAC → `<mac>`**, **email → `<email>`**.
5. **Paths → `<path>`**: from `/storage/`, `/sdcard/`, `/mnt/media_rw/`, `/mnt/user/`,
   `/data/user/` or `/data/data/` up to the next quote character or the end of the line, since
   file names often hold spaces.
6. **Media token**: `/v/<token>` becomes `/v/<token>` literally.

The log contracts already keep pairing codes, keys, proofs, session tokens, SSIDs and BSSIDs
out of every line; masking is the second layer, for addresses and names the detailed log and
the system log may hold. A bundle is still private: it goes where the person sends it, and a
bundle or an unmasked excerpt never goes into this repository, an issue or a PR.

## 9. The Diagnostics sheet

Settings → About → Diagnostics (and the Diagnostics button on the connect screen) opens one
sheet: a title, one line on what it is for, a row for **This phone** and one per paired TV
(by its own name — this is the person's own screen) saying `Connected`, `Copied <n> h ago`,
`No copy yet` or `Update Flick on this TV`, and one **Share logs** button.
While it collects (at most the 8 s live fetch) the button says so and cannot be pressed again.
The raw scrolling log and its Copy and Clear buttons are gone.

## 10. Fixtures

Proof vectors, the same inputs as update channel §11 (the key decodes to bytes 0x00…0x1f; ids
and nonces are used as their text):

```text
key          AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8
tvId         dHYtaWQtMDAwMDAwMDAwMA
keyId        a2V5LWlkLTAwMDAwMDAwMA
clientNonce  Y2xpZW50LW5vbmNlLTAwMA
serverNonce  c2VydmVyLW5vbmNlLTAwMA
peerIp       192.168.1.20
serverHost   192.168.1.30
serverPort   42421
clientProof  TzQ8l8nXxgzMalXf0LnU2mTfXZUBZa-LQwOtuOrX7SU
serverProof  Qlvd3MqWHv6tzmXNBuOrbaUDBwQA6ZM0ViXPfZbu1sI
```

Masking vectors (input → output, TV names `Living Room`, `Den`):

```text
peer=192.168.1.20 port=8080           → peer=*.*.1.20 port=8080
connect failed 10.0.0.7:42421         → connect failed *.*.0.7:42421
version 1.0.396 build 1.2.3.4.5       → version 1.0.396 build 1.2.3.4.5
http://192.168.1.30:8080/v/abc?x=1    → http://*.*.1.30:8080
https://api.example.org/3/search?api_key=k → https://api.example.org
name=Living Room state=resolved          → name=TV 1 state=resolved
fe80::1c2b:3cff:fe4d:5e6f%wlan0       → <ipv6>
aa:bb:cc:dd:ee:ff                     → <mac>
02:15:03.120                          → 02:15:03.120
open /storage/emulated/0/Movies/a b.mkv → open <path>
GET /v/AbC123_-x status=206           → GET /v/<token> status=206
```

## 11. Logging

The TV logs `[logs] auth ok`, `[logs] sent raw=<n> gz=<n> ms=<n>` or the failure; the phone
logs `[logs] fetch outcome=<live|unsupported|denied|skipped:no_key|broken:<why>> ms=<n>` and
`[logs] share tvs=<n> bytes=<n>`. Keys, nonces and proofs never enter any log.
