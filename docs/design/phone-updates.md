# Phone self-update from GitHub Releases

Flick on the phone (`com.flick.sender`) updates itself from this repository's GitHub releases.
Each green push to `main` becomes a release; the phone checks for it, downloads it, verifies it
and installs it with Android's `PackageInstaller`. The TV keeps updating from the phone over the
update channel ([update-channel.md](update-channel.md)), since every phone build carries the TV
build of its own commit.

§2 is normative: the release workflow writes it and the phone parses it, and both must change
together. A change the phone cannot read safely bumps `schema`.

## 1. Who gets it

`BuildConfig.SELF_UPDATE` is true only for the `release` build type of a non-Play build
(`sender/build.gradle.kts`). Only those variants merge `sender/src/updates/AndroidManifest.xml`,
which declares `REQUEST_INSTALL_PACKAGES`, `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, the
install-status receiver and the job service. Debug builds come from a computer; Play builds
(`-Pflick.store=play`) must not update themselves, and R8 removes the whole `selfupdate` package
from them because `FlickController` builds the controller only behind the flag.

The repository is `BuildConfig.UPDATE_REPO`, from the Gradle property `flick.updateRepo`
(default `AniketShahane/Flick`, shape `owner/name`).

## 2. The release manifest, `flick-phone.json`

One JSON object, UTF-8, at most 4 KiB, written by `scripts/release-manifest.py`:

```json
{"schema":1,"versionCode":1250,"versionName":"1.0.1250","commit":"<40 hex>","apk":"flick-phone.apk","size":20971520,"sha256":"<64 hex>","signer":"<64 hex>"}
```

| Member | Rule |
| --- | --- |
| `schema` | The integer `1`. Anything else is refused. |
| `versionCode` | Integer, 1..2³¹−1: the commit count of the release commit. |
| `versionName` | Exactly `"1.0.<versionCode>"`. |
| `commit` | The release commit, 40 lowercase hex characters. |
| `apk` | Exactly `"flick-phone.apk"`, the asset name. |
| `size` | The APK's length in bytes, 1..64 MiB. |
| `sha256` | The APK's SHA-256, 64 lowercase hex characters. |
| `signer` | SHA-256 of the APK's one signing certificate, 64 lowercase hex characters: the value of `FLICK_RELEASE_SIGNER_SHA256` that the workflow verified the APK against. Required. |

The phone parses strictly (`ReleaseManifestFormat`): one object, no duplicate members, no
trailing bytes, no byte-order mark, nesting capped, valid UTF-8. Unknown members are ignored;
a missing or ill-typed known member refuses the whole manifest.

`signer` lets a phone see before downloading that a release can never install over it (§4). It
is not a security check: §5 still compares the downloaded file's signer set, and Android checks
the signature again.

## 3. The release workflow

`.github/workflows/release.yml` runs after the **Build** workflow succeeds for a push to `main`,
or by hand on `main`. **Build** is green only when both apps assemble, the unit tests pass and
its emulator job has started both release builds (`scripts/release-smoke.sh`: the TV app binds
its control server and answers a `negotiate` over a WebSocket; the phone app starts and stays
up), so a minified build that cannot start is never published. It also runs the **cast check**
(`.github/workflows/cast-check.yml`, `scripts/cast-check.py`): a phone emulator and a TV
emulator on one shared virtual Wi-Fi, both on the release builds, pair, cast a ten-minute film,
seek, skip, attach a subtitle file, switch audio track, stop and resume, so a build that breaks
a cast is never published either. The phone is driven through its own screens by the `:e2e`
UiAutomator phases; every step is checked on the TV itself (its media session, log, and the
picture and subtitles on its screen) and neither app may crash, hang or restart. What it cannot
show: the "TV" is a phone system image in a 1080p TV shape (Google's Android TV images have no
Wi-Fi to share), so it has no leanback launcher and starts in touch mode; it decodes H.264 on
the emulator's goldfish decoder, never on MediaTek or Dolby Vision ones; and the builds carry no TMDB or
OpenSubtitles key and stand-in support links. On the shared four-core runner the emulator TV's
player also stalls for a fraction of a second about once a second (Media3's audio renderer
counts ready only while the AudioTrack holds unplayed audio, and the starved playback thread
lets it drain), which the real TV does not do. So the check counts a stuttering film whose
position moves as playing, repeats a phone press or drag the remote's buffering face swallowed,
and places the test subtitles at the top centre, clear of the controls every stall brings up. One release runs at a time
(`concurrency: release`). It:

1. Stops with a notice, green, when the secret `FLICK_RELEASE_KEYSTORE_B64` is empty. A run
   started by hand also fails unless **Build** succeeded on a push of that same commit, so a
   manual release is held to the same checks.
2. Checks out the built commit with full history, and stops with a notice when `build-<code>`
   already exists (re-runs are idempotent).
3. Fails unless the repository variable `FLICK_RELEASE_SIGNER_SHA256` holds the upload
   certificate's SHA-256.
4. Runs `gradle/actions/wrapper-validation`, so the wrapper jar that runs next to the secrets
   is a released Gradle one.
5. Decodes the keystore into `$RUNNER_TEMP` (mode 600), maps the secrets to the `FLICK_UPLOAD_*`
   variables Gradle reads, and runs `:sender:assembleRelease` with no Gradle cache and the API
   key variables forced empty. That task builds and carries the release TV APK too.
6. Fails unless `apksigner` reports exactly the pinned certificate for both APKs, in its default
   pass (the highest scheme that verifies) and in a pass with `--max-sdk-version 27` (the v1/v2
   signatures the oldest supported phones, API 26–27, check), the TV APK
   references `setTdlsEnabled`, and the phone's `assets/flick-tv.apk` is byte-identical to the TV
   APK. The keystore file is deleted in an always-run step.
7. Publishes release `build-<code>`, titled `Flick 1.0.<code>`, with `flick-phone.apk`,
   `flick-phone.json` (its `signer` is the verified pin) and `flick-tv.apk`, marked latest
   unless a newer build is already out.
8. Deletes `build-*` releases beyond the newest ten.

Phones read `releases/latest/download/flick-phone.json`, so a release made by hand must be
created with `--latest=false` (or not made): a hand-made release marked latest has no
`flick-phone.json`, and every phone's check answers "not published" until the next workflow
release.

Secrets (environment secrets of the `release` environment, deployment branches `main` only;
not repository secrets): `FLICK_RELEASE_KEYSTORE_B64`, `FLICK_RELEASE_STORE_PASSWORD`,
`FLICK_RELEASE_KEY_ALIAS`, `FLICK_RELEASE_KEY_PASSWORD`. Variable:
`FLICK_RELEASE_SIGNER_SHA256`. Create the environment, with its branch policy, before the
workflow first runs: a job naming an environment that does not exist creates it unprotected.

Optional owner settings for the `release` environment:

- **A required reviewer.** Each release run then waits for one approval before it can read the
  secrets; it can be given from the GitHub mobile app. Trade-off: releases are no longer
  automatic, and a run nobody approves publishes nothing.
- **Keep the release key apart from a Play upload key.** If one keystore is both, one leak hits
  both channels. A Play upload key can be reset through Play Console; sideloaded installs can
  never change key without uninstalling both apps (below).

**The key must be the one already installed.** Release builds are signed with the
`flick.upload.*` keystore when it is configured and with the debug keystore otherwise, and
Android lets an app update only with the same key. The `FLICK_RELEASE_*` secrets must
therefore be exactly the keystore that signed the phone and TV builds already installed. With
any other key, GitHub builds can never update those installs (the phone shows "signed with a
different key" and downloads nothing, and the TV refuses the TV build the phone carries), and
the only way onto the new key is to uninstall both apps, which loses pairings, watched history
and settings. Find out which key signed the installed builds before adding the secrets
(`apksigner verify --print-certs` on the APK that was installed, or the pinned digest against
`adb shell dumpsys package com.flick.sender`).

**Bootstrap.** Needed only while the `release` environment holds no API keys (§7), which was
the case until 2026-12-10. Install one release build from the Mac that has the API keys in
`local.properties` (§7) **and** is signed by that same keystore. Every later GitHub build then
updates it. `local.properties` is per checkout and not in git, so a new git worktree has none:
a build from one is keyless unless the file is copied in, and the build says which it is
(`Flick phone build: TMDB key present|absent`).

## 4. Checking and downloading

- **Manifest.** `GET https://github.com/<repo>/releases/latest/download/flick-phone.json`, a
  redirect to the newest release's asset (no API, no rate limit). Redirects are followed,
  https only (an https-to-http hop is refused and the final URL must be https), the body is
  capped at 4 KiB while it streams. 404 means nothing is published yet.
- **Signer.** A newer manifest whose `signer` is not this installed copy's single signing
  certificate ends in **Signed differently**: nothing is downloaded, any earlier download is
  dropped, and the line is logged once per process. An installed set Android will not report
  leaves the decision to §5.
- **Ending a request.** Every early exit (a non-200 answer, including the 404 before any
  release exists; a body over its cap, announced or mid-stream; a non-OK APK answer) cancels
  the response and its body, because Ktor 3.4.4 can otherwise block until a timeout. A body cut
  short can arrive as a normal end, so length and hash are always checked. A cancelled call
  that surfaces as a CancellationException in a check nobody cancelled ends as a NETWORK or
  DOWNLOAD failure, never a phase stuck at "Downloading".
- **APK.** `GET https://github.com/<repo>/releases/download/build-<versionCode>/flick-phone.apk`,
  streamed into `noBackupFilesDir/selfupdate/flick-phone-<code>.apk.part`, hashing as it is
  written and aborting past `size`. The file is renamed only when its length and SHA-256 match;
  anything else deletes it. Before a download the directory is emptied, and it needs twice the
  size plus 64 MiB free. Only one downloaded APK ever exists.
- **When.** A JobScheduler job every 12 hours (unmetered network, battery not low, persisted;
  rescheduled only when the pending job's shape differs, since rescheduling restarts the
  period); when the Settings section comes on screen or Flick resumes under it, at most once
  per 10 minutes; and on **Check for updates**. None runs while a committed install waits for Android
  (at most 10 minutes: §6).
- **Downloading.** The job and the panel download only on an unmetered network and only when
  the phone is not busy (§6) and the TV is not using it: control connected, the library link
  open, or a dial or silent resume running. **Check for updates** downloads on an unmetered network
  even then. Anything else leaves the build **Available** with a **Download (20 MB)** button,
  so mobile data is spent only on an explicit tap.

## 5. Verification

Right after the download completes (before "Ready to install" is shown) and again right before
every install, from disk (`SelfUpdateVerification.verify`), in order:

1. Length and SHA-256 equal the manifest's. This guards against a damaged file only.
2. `getPackageArchiveInfo` with signing certificates parses the file.
3. The package is `com.flick.sender`.
4. The archive's current signer set (SHA-256 of each certificate, `apkContentsSigners`) equals
   the installed app's. Both sets non-empty. This, not the hash, is what makes the file Flick's:
   GitHub, the network and the manifest are all untrusted.
5. The archive's `versionCode` equals the manifest's and is higher than the installed one.

A failure deletes the download. A PARSE, PACKAGE, SIGNATURE or VERSION failure also records the
build's `(versionCode, sha256)` in `flick_selfupdate`, and the job and the panel never download
those bytes again; **Check for updates** may retry them. Android then enforces the signature and
refuses a downgrade on its own.

## 6. Installing

`PackageInstaller` session for this package, `INSTALL_REASON_USER`, and on Android 12+
`USER_ACTION_NOT_REQUIRED`, which Android honours for an app updating itself that holds
"Install unknown apps". The commit's status goes to `SelfUpdateInstallReceiver` through an
explicit, mutable `PendingIntent` (mutable so Android can add the status extras). Stale sessions
of this app are abandoned before a new one is staged.

- **Automatically** (switch **Auto-install updates**, default on): only when
  "Install unknown apps" is granted, no cast is live, queued, starting or reattaching, no TV
  update or TV setup runs, the TV is not using the phone (§4), and Flick is not in the
  foreground. Otherwise the next job run tries
  again. Those conditions are asked again between staging and committing; if one stopped
  holding, the session is abandoned and the build stays ready.
- **Update now** works with Flick open, whenever no cast, TV update or TV setup runs. Without
  the grant Android asks the person itself.
- **While installing** the phone starts no cast (a tap lands on Settings, and a play from the
  TV is answered busy), since the process may be replaced at any moment.
- **Sessions.** Before staging, the controller forgets its committed session and abandons every
  open one; a late failure Android delivers for a session it abandoned is ignored, so it cannot
  turn a running install into "Failed".
- **Watchdog.** A commit Android leaves unanswered for 10 minutes is abandoned: the phase is
  "Failed" (install), casts are allowed again, and the download stays for **Update now**. Any
  later answer for that session is dropped by the status receiver before it shows anything (no
  confirmation prompt, no "Tap to finish" notification), and the session is abandoned again.
  Android 8–10 ignore an abandon once a session is committed, so on those versions Android can
  still install it after the watchdog gave up; that is harmless, since it is the verified build.
- **"A Flick update is ready".** An automatic install held only because "Install unknown apps" is
  missing, with Flick not in front, posts one notification per downloaded build on the same
  channel and id ("A Flick update is ready", "Tap to allow Flick to install it"); a notice Android could not
  show is tried again at the next run. Its tap opens Flick's Settings, where **Allow Flick to
  install updates** is (§8); a recreated activity does not act on the tap again. Other holds
  (switch off, a cast or TV work, Flick open) post nothing.
- **Android asks for confirmation** (`STATUS_PENDING_USER_ACTION`): with Flick in front its
  prompt is started directly; otherwise a notification on the `flick_updates` channel says
  "Tap to finish updating Flick" (only when notifications are allowed; id 44, below the
  connect prompt's range). A restart that keeps a pending build keeps the notification too.
- **After the update** the new process finds a pending build whose `versionCode` is not above
  its own, deletes the file, clears the pending state and withdraws the notification. Ready mode
  restarts through `TvReadyBootReceiver` on `MY_PACKAGE_REPLACED`.

## 7. API keys

A GitHub build carries the TMDB key, the OpenSubtitles key and the support links only when the
owner has put them in the `release` environment, beside the signing secrets:
`FLICK_TMDB_API_KEY`, `FLICK_OPENSUBTITLES_API_KEY` and `FLICK_SUPPORT_STRIPE_3_URL` /
`_8_URL` / `_15_URL`. Pull-request builds never see them, and nothing is committed. They are
then inside a public APK and can be read out of it, as they can from any app that ships them;
that is the owner's call, and each one left unset is simply empty.

The owner made that call on 2026-12-10: the keys are in the `release` environment, so every
GitHub build from then on brings its own. Which ones a given build carries is in its Release
run's log (`Flick phone build: TMDB key present|absent, …`) and on the phone's `[keys]` line
(`bundled` for a key the build brought).

Without them a GitHub build is keyless. `ApiKeys` stores a key a build brought in the private
`flick_api_keys` preferences, excluded from backup and device transfer, and a keyless build
uses the stored one. So a phone on keyless builds needs **one keyed build installed first**
(§3, Bootstrap), and loses posters, synopses and online subtitles again with its data: an
uninstall, Clear storage, or a new phone. The support links have no stored copy.

A phone with no key says so: Settings › Library shows Film posters as off with the reason, and
every process start logs where each key came from (`[keys] tmdb=<bundled|stored|none>
opensubtitles=<…>`, and on the journal's `process_start`), never the key.

## 8. The person's view

Settings › **Updates**, one card shared with the TV's row: **This phone** with one status line
(the build and "not checked yet" or "Up to date", Checking, "Build N is out", Downloading NN%, "Build N is
ready to install", Installing, "Builds on GitHub are signed with a different key than this copy of
Flick, so it can't update itself", or "Failed:" with the reason) and under it **Download (size)**
while a build is available but not downloaded or **Update now** when a verified download is
ready; while "Install unknown apps" is off, **Allow Flick to install updates**, which opens that
Android page for Flick; the automatic switch; and **Check for updates**. Android 11 kills an
app when that grant is given (later versions only on revoke), so the row is hidden during a
cast, TV update or TV setup, on Android 11 also while the TV uses the phone, and on Android 11
it says Flick restarts. The grant is read on resume
and when the section shows, not on every state change.

Outside Flick the person sees at most two notifications, both id 44 on `flick_updates`, each
replacing the other: "A Flick update is ready" (once per build, while the grant is missing; tap opens
Settings) and "Tap to finish updating Flick" (Android wants a confirmation). An install Android
never answers ends as "Failed" after 10 minutes, with **Update now** offered again.

Logs use the area `selfupdate`: version codes, sizes, fixed reasons, exception class names;
never a path beyond a file name.
