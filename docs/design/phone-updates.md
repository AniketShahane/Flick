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
{"schema":1,"versionCode":1250,"versionName":"1.0.1250","commit":"<40 hex>","apk":"flick-phone.apk","size":20971520,"sha256":"<64 hex>"}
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

The phone parses strictly (`ReleaseManifestFormat`): one object, no duplicate members, no
trailing bytes, no byte-order mark, nesting capped, valid UTF-8. Unknown members are ignored;
a missing or ill-typed known member refuses the whole manifest.

## 3. The release workflow

`.github/workflows/release.yml` runs after the **Build** workflow succeeds for a push to `main`,
or by hand on `main`. One release runs at a time (`concurrency: release`). It:

1. Stops with a notice, green, when the secret `FLICK_RELEASE_KEYSTORE_B64` is empty.
2. Checks out the built commit with full history, and stops with a notice when `build-<code>`
   already exists (re-runs are idempotent).
3. Fails unless the repository variable `FLICK_RELEASE_SIGNER_SHA256` holds the upload
   certificate's SHA-256.
4. Decodes the keystore into `$RUNNER_TEMP` (mode 600), maps the secrets to the `FLICK_UPLOAD_*`
   variables Gradle reads, and runs `:sender:assembleRelease` with no Gradle cache and the API
   key variables forced empty. That task builds and carries the release TV APK too.
5. Fails unless `apksigner` reports exactly the pinned certificate for both APKs, the TV APK
   references `setTdlsEnabled`, and the phone's `assets/flick-tv.apk` is byte-identical to the TV
   APK. The keystore file is deleted in an always-run step.
6. Publishes release `build-<code>`, titled `Flick 1.0.<code>`, with `flick-phone.apk`,
   `flick-phone.json` and `flick-tv.apk`, marked latest unless a newer build is already out.
7. Deletes `build-*` releases beyond the newest ten.

Secrets (in the `release` environment, deployment branches `main` only):
`FLICK_RELEASE_KEYSTORE_B64`, `FLICK_RELEASE_STORE_PASSWORD`, `FLICK_RELEASE_KEY_ALIAS`,
`FLICK_RELEASE_KEY_PASSWORD`. Variable: `FLICK_RELEASE_SIGNER_SHA256`.

## 4. Checking and downloading

- **Manifest.** `GET https://github.com/<repo>/releases/latest/download/flick-phone.json`, a
  redirect to the newest release's asset (no API, no rate limit). Redirects are followed,
  https only (an https-to-http hop is refused and the final URL must be https), the body is
  capped at 4 KiB while it streams. 404 means nothing is published yet.
- **APK.** `GET https://github.com/<repo>/releases/download/build-<versionCode>/flick-phone.apk`,
  streamed into `noBackupFilesDir/selfupdate/flick-phone-<code>.apk.part`, hashing as it is
  written and aborting past `size`. The file is renamed only when its length and SHA-256 match;
  anything else deletes it. Before a download the directory is emptied, and it needs twice the
  size plus 64 MiB free. Only one downloaded APK ever exists.
- **When.** A JobScheduler job every 12 hours (unmetered network, battery not low, persisted);
  when the Settings section comes on screen or Flick resumes under it, at most once per 10
  minutes; and on **Check now**. Downloads start by themselves only on an unmetered network;
  **Check now** downloads on any network.

## 5. Verification

Right before every install, from disk (`SelfUpdateVerification.verify`), in order:

1. Length and SHA-256 equal the manifest's. This guards against a damaged file only.
2. `getPackageArchiveInfo` with signing certificates parses the file.
3. The package is `com.flick.sender`.
4. The archive's current signer set (SHA-256 of each certificate, `apkContentsSigners`) equals
   the installed app's. Both sets non-empty. This, not the hash, is what makes the file Flick's:
   GitHub, the network and the manifest are all untrusted.
5. The archive's `versionCode` equals the manifest's and is higher than the installed one.

A failure deletes the download. Android then enforces the signature and refuses a downgrade on
its own.

## 6. Installing

`PackageInstaller` session for this package, `INSTALL_REASON_USER`, and on Android 12+
`USER_ACTION_NOT_REQUIRED`, which Android honours for an app updating itself that holds
"Install unknown apps". The commit's status goes to `SelfUpdateInstallReceiver` through an
explicit, mutable `PendingIntent` (mutable so Android can add the status extras). Stale sessions
of this app are abandoned before a new one is staged.

- **Automatically** (switch **Install updates automatically**, default on): only when
  "Install unknown apps" is granted, no cast is live, queued, starting or reattaching, no TV
  update or TV setup runs, and Flick is not in the foreground. Otherwise the next job run tries
  again. Those conditions are asked again between staging and committing; if one stopped
  holding, the session is abandoned and the build stays ready.
- **Update now** works with Flick open, whenever no cast, TV update or TV setup runs. Without
  the grant Android asks the person itself.
- **Android asks for confirmation** (`STATUS_PENDING_USER_ACTION`): with Flick in front its
  prompt is started directly; otherwise a notification on the `flick_updates` channel says
  "Tap to finish updating Flick" (only when notifications are allowed).
- **After the update** the new process finds a pending build whose `versionCode` is not above
  its own, deletes the file, clears the pending state and withdraws the notification. Ready mode
  restarts through `TvReadyBootReceiver` on `MY_PACKAGE_REPLACED`.

## 7. API keys

GitHub builds never contain the TMDB or OpenSubtitles keys, and CI never gets them. `ApiKeys`
stores a key a build brought (one from the owner's machine) in the private `flick_api_keys`
preferences, excluded from backup and device transfer, and a keyless build uses the stored one.
So **the first build with self-update must be installed once from the Mac, with the keys in
`local.properties`**; every later GitHub build keeps using them. Since the release never holds a
key, nothing needs sealing.

## 8. The person's view

Settings › **Flick updates**: this phone's build, the latest build, one status line (Checking,
Up to date, Downloading NN%, Ready to install, Installing, or "Failed:" with the reason),
**Check now**, **Update now** when a verified download is ready, the automatic switch, and, while
"Install unknown apps" is off, **Allow Flick to install updates**, which opens that Android page
for Flick.

Logs use the area `selfupdate`: version codes, sizes, fixed reasons, exception class names;
never a path beyond a file name.
