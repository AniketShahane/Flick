# Flick logs v2: a week of logs, a daily upload, a weekly check

Status: **approved 2026-12-28** (plan: phone uploads masked phone and TV logs once a day to a
private GitHub repository; a weekly check reads them, reports, and fixes what is wrong). This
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
4. **Weekly check.** A scheduled session reads the week's batches; `docs/health-check.md`
   describes it. It is not part of either app.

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
or tokens; never a name, title, path, address, id or key). Each module may add fields; none
may remove one. Existing events stay as they are.

| Event | App | When | Fields (at least) |
| --- | --- | --- | --- |
| `app_start` | both | first frame after a cold process start | `kind=cold`, `first_frame_ms` (process start → first frame), `version_code` |
| `ui_error` | both | every error or failure the person is shown: snackbar, toast, dialog, inline error state, failure notification | `where` (screen token), `what` (the string resource's entry name, e.g. `subtitle_load_failed`), `cause` (exception simple name or `none`) |
| `cast_summary` | both | once per cast, when it ends for any reason | phone: `outcome`, `start_ms` (tap → TV playing), `watched_s`, `served_mb`, `reconnects`, `longest_drop_ms`, `tv_version`; TV: `outcome`, `ttff_ms`, `watched_s`, `rebuffers`, `rebuffer_ms`, `dropped_frames`, `video` (codec token), `hdr` (`none`/`hdr10`/`hdr10plus`/`hlg`/`dv`), `height`, `decoder` (dots → `_`), `peak_kbps` where known |
| `subtitle_load` | both | a subtitle is searched, downloaded, picked, sent or loaded | `source` (`sidecar`/`embedded`/`opensubtitles`), `step` (`search`/`download`/`pick`/`send`/`load`), `format` (`srt`/`vtt`/`ass`/`ssa`/`ttml`/`unknown`), `result` (`ok`/`none`/`fail`), `cause` |
| `audio_track` | TV | a track is chosen or switching fails | `result`, `codec` token, `channels` |
| `update_result` | both | phone self-update, phone→TV update, TV self-install finish or fail | `kind` (`phone_self`/`tv_push`/`tv_install`), `step`, `result`, `from_code`, `to_code`, `cause` |
| `library_sync` | both | phone pushes the catalog / TV applies it / TV refresh finishes | `step`, `items`, `ms`, `result` |
| `log_upload` | phone | each upload run (§7) | `result`, `files`, `batch_kb`, `outbox`, `token_days` (`-1` unknown) |

`ui_error` is written by one helper per app that takes the `@StringRes` id and the screen,
so a new error message cannot be shown without its line. Detailed-log (`FlickLog`) lines may
add context, still masked later.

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
  and **Turn off**. Turn off deletes the token, the outbox and the cursors.

All text in `strings.xml`.

## 5. The token

- Stored only on the phone: AES-256-GCM under a non-exportable Android Keystore key (alias
  `flick_log_upload_v1`), random 12-byte IV, ciphertext in
  `noBackupFilesDir/log-upload/token.bin`. The repository name sits beside it in plain text.
  If the key is gone or decryption fails, the state is **needs setup**.
- Never in a build, a log line, the journal, a batch, an exception message or the UI after
  saving. `LogMasker` gains a rule, applied first: `github_pat_[A-Za-z0-9_]{20,}` and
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

**Gaps.** If a section's oldest line on hand is stamped after its cursor (the device rotated
lines away before they were copied), the batch header names the gap. The first batch after
setup has no cursor and holds everything kept.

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
- **Outcomes:** `201` → delete the outbox file. `422` whose message says the file exists →
  already delivered, delete. `401` → **token refused**: stop uploading until the person sets
  up again (batches keep collecting). `404` → **repository not found**: same. `403`/`429`
  with rate limiting → stop this run. `409`, `5xx`, network → next run. Any other `4xx`
  (e.g. a `403` because the token lacks Contents: write, or a `422` that is not "file exists")
  is **rejected** and retried next run. At most 20 files per run; sending stops 2 minutes
  after the run started (building the batch is not time-limited, but gives way to a cast).
- **When:** a `JobScheduler` periodic job (id 7302) every 24 h (flex 4 h), unmetered network,
  battery not low, persisted across reboots. A run builds a batch if the last batch is at
  least 20 h old, then drains the outbox. Also: **Upload now** and a successful setup (always
  build a batch), and once per process, 15 s after the app comes to the foreground or 90 s
  after a cast ends, when the last successful run is over 30 h old and the network is
  unmetered.
- **Never while busy:** a cast is starting or playing, or a TV update, TV setup or phone
  self-update holds the TV or the network (incl. a self-update download). A busy run ends at
  once and the job retries with backoff (30 min, linear); a cast that starts mid-run cancels
  it.
- **Recorded:** one `log_upload` journal line per run (§3) and `[upload]` detailed-log lines;
  never the token, never the repository name. `result` is one of `ok`, `partial` (file or time
  limit left files), `busy`, `token_refused`, `repo_not_found`, `rate_limited`, `conflict`,
  `server`, `network`, `rejected`, `stopped`, `needs_setup`, `failed`; `token_days` is `-1`
  for unknown or no expiry.

## 8. Tests

Unit tests cover the cursor and gap rules, part splitting at the 700 KiB bound, the batch
layout, masking (incl. tokens), every HTTP outcome, state transitions, busy gating and the
retention rules (rotation, caps, 9-day age, `previous.log` migration, report reading newest
first). Device tests (`logs-device.yml`) cover the Keystore round trip, the job scheduling
and a batch built from a real `Context` uploaded to a loopback stand-in for GitHub.
