# Flick logs v2: a week of logs, a daily upload, a daily check

Status: **approved 2026-12-28** (plan: phone uploads masked phone and TV logs once a day to a
private GitHub repository; a daily check reads them, reports, and fixes what is wrong). This
is the binding contract for both modules. It extends `logs-channel.md` (v1), whose wire
protocol (`/logs`), bundle layout (§7) and masking (§8) are unchanged except where §2 and §6
below say so.

## 1. Scope

1. **Retention.** Both apps keep about eight days of logs on the device (§2).
2. **Fuller logging.** Both apps record the events in §3, so a week of normal use shows what
   went wrong and how often, with no screen recording and no computer.
3. **Daily upload (phone only).** Once a day the phone turns everything new since its last
   upload, its own lines and its copies of each paired TV's lines, into one masked batch and
   puts it in a **private** GitHub repository the person names, with a fine-grained token the
   person pastes on the phone (§4–§7). Off until a token is saved. The TV changes nothing on
   the wire: its logs reach GitHub through the phone's copies (`logs-channel.md` §6).
4. **Health check.** A scheduled session reads each day's batches, and on Mondays the whole
   week's; `docs/health-check.md` describes it. It is not part of either app.

Not in Play builds: `BuildConfig.LOG_UPLOAD` is `!playStore`, like `TV_SETUP`. Retention and
fuller logging are in every build.

## 2. Retention (both apps; replaces `logs-channel.md` §2 items 1–2 sizes)

- **Detailed log:** `flick-log/current.log` rotates at **1 MiB** into
  `flick-log/old-<UTC yyyyMMdd'T'HHmmssSSS>.log` (the rotation time). After each rotation the
  oldest `old-*.log` files are deleted while all of `flick-log/` is over the cap (**phone
  24 MiB, TV 12 MiB**) or a file was last modified more than **9 days** ago. A `previous.log`
  left by an older build is renamed to `old-<its mtime>.log` on first open, so nothing is
  lost on update. Line shape, flushing and the crash path are unchanged.
- **Journal:** keeps **4,000** lines, trimmed back to 4,000 when it reaches **5,000** (was
  600/800). Line grammar unchanged.
- **Device report (`logs-channel.md` §3):** still at most 4 MiB, newest kept. The `log`
  section reads segments newest first and stops once it has enough, so a report never reads
  the whole 24 MiB into memory. The `/logs` wire limit stays 4 MiB.

## 3. Fuller logging (both apps)

New journal events, in `IncidentLine` / `JournalLine` grammar (values are booleans, numbers
or tokens; never a name, title, path, address, id or key). Fields may be added; none may be
removed or renamed, and the health tool (`scripts/health/flick_health.py`) reads exactly the
vocabulary below, so a change here changes the tool too. A number that was never measured is
**left out**, never written as `-1` (exceptions: `tv_version` and `token_days` use `-1` for
"unknown"; `from_code`/`to_code` are `-1` on the phone and left out on the TV when unknown,
and readers take both as unknown). Existing events stay as they are.

| Event | App | When | Fields |
| --- | --- | --- | --- |
| `app_start` | both | first frame of MainActivity, once per process | `kind` (`cold` / `process_reused`), `first_frame_ms` (process start → first frame, **cold only**), `create_to_frame_ms` (always), `version_code`; TV adds `first` (`service`/`wake_activity`/`install_receiver`/`replaced_receiver`) when reused |
| `ui_error` | both | every error or failure the person is shown, once per appearance | `where` (screen token), `what` (string resource entry name), `cause` (`none`, an exception simple name ≤ 40 chars, an enum name, or a fixed token) |
| `cast_summary` | phone | once per cast, whichever way it ends | `outcome` (`failed` `stopped` `finished` `tv_stopped` `cancelled` `replaced` `retried` `recovered` `superseded` `abandoned` `ended`), `code`, `start_ms` (person's tap → TV playing; absent if it never played), `watched_s` (time the TV reported playing, not counting control-link outages), `served_mb`, `reconnects`, `longest_drop_ms`, `tv_version` |
| `cast_summary` | TV | once per cast, whichever way it ends | `cast`, `outcome` (`replaced` `dropped_by_phone` `forgotten` `cancelled` `stopped` `control_lost` `local_teardown` `failed`), `ttff_ms` (absent if no frame), `watched_s`, `rebuffers`, `rebuffer_ms`, `dropped_frames`, `video` (codec token; Dolby Vision as its `d???` profile token), `hdr` (`none`/`hdr10`/`hlg`/`dv`; HDR10+ reads as `hdr10`), `height`, `decoder` (`.` → `_`), `peak_kbps` and `avg_kbps` (each only if the file declares it), `startups` (players started, summed); `failed` adds `code`, `before_ready` |
| `subtitle_load` | phone | search, download, pick, send | `source` (`opensubtitles`/`sidecar`/`remembered`), `step` (`search`/`download`/`pick`/`send`), `format` (`srt`/`vtt`/`ass`/`ssa`/`ttml`/`unknown`), `result` (`ok`/`none`/`fail`/`owed`), `cause`; `via` (`phone`/`tv`: `tv` rows repeat work the TV journals itself) |
| `subtitle_load` | TV | search, download, load | `source` (`sidecar`/`embedded`/`opensubtitles`), `step` (`search`/`download`/`load`), `format`, `result` (`ok`/`none`/`fail`, one `fail` per subtitle), `cause` |
| `audio_track` | TV | a track is chosen or switching fails | `result` (`apply`/`already_selected` succeed; `unknown_index`/`unsupported`/`no_player`/`unconfirmed` fail), `via`, `codec`, `channels` |
| `update_result` | both | phone self-update, phone→TV update, TV install | `kind` (`phone_self`/`tv_push`/`tv_install`), `step`, `result` (only `fail` is a failure; `ok` `none` `available` `committed` `superseded` `stale` are not), `from_code`, `to_code`, `cause` |
| `library_sync` | both | phone pushes / TV applies the catalog / TV refresh | `step`, `items`, `ms`, `result` (`ok`; `need_full` is a normal recovery; `fail`/`violation` are failures) |
| `log_upload` | phone | each upload run (§7) | `result`, `files`, `batch_kb`, `outbox`, `token_days`, `metered` |

`ui_error` is written by one helper per app that takes the `@StringRes` id and the screen,
so a new error message cannot be shown without its line. Composition keeps running while the
app is in the background, so a message composed while the Activity is stopped is written only
once the screen is back (STARTED) with the message still on it; one that comes and goes unseen
writes nothing. Detailed-log (`FlickLog`) lines may
add context, still masked later. The detailed log's crash head is `[crash] uncaught thread=…
type=…` on the phone and `[crash] thread=… type=…` on the TV.

## 4. Settings (phone, Diagnostics sheet)

Below **Share logs**, a **Daily upload** block:

- **Off:** one line saying what it does ("Send these logs once a day to a private GitHub
  repository, so problems are found without you sharing them.") and **Set up**.
- **Set up:** two fields, **Repository** (`owner/name`) and **Token** (hidden), and **Save**.
  Save calls `GET /repos/{owner}/{name}` with the token and accepts only `200` with
  `"private": true`. Messages: public repository refused ("That repository is public. Logs
  only go to a private one."), `401` ("GitHub refused this token."), `404` ("This token can't
  see that repository."), network ("Couldn't reach GitHub."). On success the first upload
  starts at once.
- **On:** "Uploading daily to `owner/name`", the last result ("Last upload 3 h ago", "Not
  uploaded yet", or the last failure), "Token expires in N days" once N ≤ 21, **Upload now**
  and **Turn off**. Turn off deletes the token, the repository name and the outbox (named as
  `outbox batch … deleted unsent` in the next batch); it keeps the cursors, so setting up
  again never re-sends lines already sent.
- **Stopped** (token refused, repository missing, public, moved, or the token cannot write):
  the reason, **Try again** (same token), **Set up** and **Turn off**.

All text in `strings.xml`.

## 5. The token

- Stored only on the phone: AES-256-GCM under a non-exportable Android Keystore key (alias
  `flick_log_upload_v1`), random 12-byte IV, ciphertext in
  `noBackupFilesDir/log-upload/token.bin`. The repository name sits beside it in plain text.
  If the key is gone or decryption fails, the state is **needs setup**.
- Never in a build, a log line, the journal, a batch, an exception message or the UI after
  saving. Store and schedule are one non-cancellable step, so the sheet and storage agree. `LogMasker` gains a rule, applied first: `github_pat_[A-Za-z0-9_]{20,}` and
  `gh[pousr]_[A-Za-z0-9]{30,}` become `<token>`.
- Expiry: every GitHub response's `GitHub-Authentication-Token-Expiration` header (e.g.
  `2027-12-28 19:00:00 UTC`) is stored from every answer in 200–499 except `401`; absent
  means no expiry.

## 6. The batch

### 6.1 What goes in

Per device and section, a **cursor**: `lastMs` and `atLastMs` (how many lines stamped exactly
`lastMs` were already sent). A batch holds, for each section, the lines stamped after the
cursor (and the lines stamped `lastMs` past the first `atLastMs`). Stamps:

- `journal`, `log`, `exits`: `^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z`.
- `system` (logcat `-v UTC -v year`): `^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}`, UTC.
- A line with no stamp (stack frames, ANR trace lines) belongs to the stamped line before it.
- `snapshot` is always sent whole.

The phone's sections come from its own device report sources. Each paired TV's come from its
newest copy (`logs-channel.md` §6). Right before building a batch, if control v2 is
authenticated and the TV is not busy (§7), the phone fetches that TV's logs live (8 s budget)
and keeps the result as the copy. Extra refresh (amends `logs-channel.md` §6): **60 s after a
cast ends**, if control v2 is still authenticated, the TV is not busy and the copy is older
than 2 minutes, the phone fetches a copy, so playback lines reach the phone soon after a film.

**Gaps.** If a `journal` or `log` section's oldest line on hand is stamped after its cursor
(the device rotated lines away before they were copied), the batch header names the gap.
`system` and `exits` are rolling windows and never report gaps. A section that says
`(unavailable: …)` keeps that line under a cursor. Lines stamped before the cursor (a clock
stepped back) are not sent again. The very first batch has no cursor and holds everything
kept; cursors survive Turn off (§4), so setting up again sends only what is new.

**Names.** Besides the TVs paired now, the masker gets every TV name the phone saw in the
last 30 days (`tv-names.txt`, phone only, never uploaded); those become `TV (former)`.

### 6.2 Layout

UTF-8 text with the `logs-channel.md` §7 device layout, so one parser reads both:

```text
Flick log upload v1
batch: <UTC yyyyMMdd'T'HHmmss'Z'>
part: <k>/<n>
phone: Flick <versionName> (<versionCode>), Android <release>, <manufacturer> <model>
zone: <offset>
token_expires: <UTC yyyy-MM-dd> | none | unknown
TV 1: live, Flick … | copy from <UTC ISO> (<age>), Flick … | no copy yet | Flick too old to send logs
gaps: none | <device> <section> <from UTC ISO> to <to UTC ISO>; …
masked: addresses, names, links, paths, tokens

#### phone
== snapshot
== journal
== log
== exits
== system

#### TV 1
== snapshot
…
```

The whole text is masked (`logs-channel.md` §8, plus §5's token rule) before it is written
anywhere. A part holds whole lines only; a part that continues a device or section repeats
its `#### ` and `== ` lines. Parts are cut so each gzip is at most **700 KiB**. A part whose
header and body would only fit as two gzip members is written that way; readers must read
every member (Python's `gzip` module does; `zlib.decompress(data, 31)` stops after the first).

### 6.3 Outbox

A batch is gzipped into `noBackupFilesDir/log-upload/outbox/<batch>-p<k>of<n>.txt.gz`. The
cursors advance in the same step (state written to a temp file and renamed), so a line is in
exactly one batch. Upload drains the outbox oldest first. The outbox is capped at **32 MiB**;
past that the oldest whole batch is deleted and the next batch's `gaps:` line says so
(`outbox batch <name> deleted unsent`). Parts are written as `.tmp`, then the state (cursors
and the batch name) is written and renamed, then the parts are renamed; after a crash the
batch the state names is finished and any other `.tmp` is deleted.

Files under `noBackupFilesDir/log-upload/`: `token.bin`, `repo.txt`, `state.txt`, `outbox/`.
Cursors are keyed by device (`phone` or the TV's `tvId`, so renumbered TVs keep theirs) and
section.

## 7. Upload

- **Where:** `PUT https://api.github.com/repos/{owner}/{name}/contents/logs/<yyyy>/<MM>/<dd>/<file>`
  (UTC date of the batch), JSON `{"message":"Flick logs <batch> part <k>/<n>","content":"<base64 of the gzip>"}`,
  headers `Authorization: Bearer <token>`, `Accept: application/vnd.github+json`,
  `X-GitHub-Api-Version: 2022-11-28`, `User-Agent: Flick/<versionName>`. HTTPS only, no
  redirects followed, 30 s per request.
- **Before sending:** each run, on every path (Upload now included), first calls
  `GET /repos/{owner}/{name}`; unless it answers `200` with `"private": true` nothing is sent.
  A public repository stops as `repo_public`; `401`/`404` are asked twice before stopping as
  `token_refused`/`repo_not_found`; a `3xx` stops as `repo_moved`; an unreadable `200` or a
  `5xx` is retried later.
- **Outcomes:** `201`/`200` → delete the outbox file. `422` whose message says the file exists
  → already delivered, delete. `401`/`404` → confirmed with `GET /repos`; only if that also
  refuses does uploading stop (**token refused** / **repository not found**), otherwise the
  file counts as refused. `403` with rate limiting or `429` → stop this run. Any other `403`
  → **no permission** (stops). `3xx` → **repository moved** (stops). `409`, `5xx`, network →
  next run. Any other `4xx` is a per-file refusal; later files still go, and a file refused 5
  times is deleted and named in the next batch (`outbox part <file> deleted after 5
  refusals`). A stop lasts until **Save** or **Try again**; batches keep collecting. At most
  20 files per run; sending stops 2 minutes after the run started (building the batch is not
  time-limited, but gives way to a cast). Each delivered file is recorded as it lands.
- **When:** a `JobScheduler` periodic job (id 7302) every 24 h (flex 4 h), any connected
  non-roaming network, battery not low, persisted across reboots. A run builds a batch if the
  last batch is at least 20 h old, then drains the outbox. The network is checked before each
  file: bytes sent over a metered network (or one that cannot be read) are capped at 1 MiB of
  gzip per run; a VPN usually reports itself metered, and daily batches are far smaller. **Upload now**, **Try again** and a successful setup build a
  batch at once and send everything. Also once per process, 15 s after the app comes to the
  foreground or 90 s after a cast ends, when the last successful run (one that ended `ok` with
  the outbox empty) is over 30 h old and the network is not roaming.
- **Never while busy:** a cast is starting or playing, or a TV update, TV setup or phone
  self-update holds the TV or the network (incl. a self-update download). A busy run ends at
  once and the job retries with backoff (30 min, linear); a cast that starts mid-run cancels
  it. All parsing, masking, gzip and request building run off the main thread.
- **Recorded:** one `log_upload` journal line per run and `[upload]` detailed-log lines;
  never the token, never the repository name. `result` is one of `ok`, `partial` (file, time
  or metered limit left files), `busy`, `token_refused`, `repo_not_found`, `repo_public`,
  `no_permission`, `repo_moved` (these five stop uploading), `rate_limited`, `conflict`,
  `server`, `network`, `rejected`, `stopped`, `needs_setup`, `failed`; `token_days` is `-1`
  for unknown or no expiry; `metered` is `true`/`false`.

## 8. Tests

Unit tests cover the cursor and gap rules, part splitting at the 700 KiB bound, the batch
layout, masking (incl. tokens), every HTTP outcome, state transitions, busy gating and the
retention rules (rotation, caps, 9-day age, `previous.log` migration, report reading newest
first). Device tests (`logs-device.yml`) cover the Keystore round trip, the job scheduling
and a batch built from a real `Context` uploaded to a loopback stand-in for GitHub.
