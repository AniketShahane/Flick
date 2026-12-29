# Flick — implementation reference

This document describes the implemented v2 pair-to-play path. The binding schemas and timing rules are in [control-channel.md](design/control-channel.md), with executable reference bytes in [control-v2-fixtures.md](design/control-v2-fixtures.md). Direct-play remains the product invariant: Flick never transcodes or screen-mirrors.

## Validation status

Both modules are synchronized at `versionCode=3` / `versionName=0.2.1`.

### Automated build, JVM, and lint gate

As of 2026-07-21, the final automated gate passed:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew test :sender:assembleDebug :receiver:assembleDebug :sender:assembleDebugAndroidTest :receiver:assembleDebugAndroidTest :sender:lintDebug :receiver:lintDebug
```

Gradle completed 170 tasks (11 executed and 159 up-to-date). All 86 JVM tests passed—33
sender and 53 receiver—with zero failures or errors. Both app debug APKs and both
instrumentation-test APKs assembled. Sender lint reported 0 errors, 73 warnings, and 1 hint;
receiver lint reported 0 errors, 62 warnings, and 6 hints. The lint warnings/hints remain
non-blocking review inventory; a zero-error lint result is not a claim that every warning has
been remediated.

**The zero-error lint line above is no longer true of the tree, and the drift is not this
feature's.** Re-run on 2026-08-03 for the audio-delay/resume-UI work, the same gate passes
`test`, both debug APKs and both instrumentation-test APKs, and reports 3 sender and 10
receiver lint **errors** — all of them in files that change touched nothing of
(`NsdDiscovery`, `NowPlayingScreen`'s pre-existing `VolumeRow` formatters, `PairScreen`,
`PlaybackScreen`, `SubtitlesPanel`, `MainActivity`, one androidTest). The counts were
confirmed identical by running `:sender:lintDebug` and `:receiver:lintDebug` against the
unmodified checkout, so they are toolchain drift: `NonObservableLocale`,
`LocalContextGetResourceValueCall`, `RememberInComposition` and `ConfigurationScreenWidthHeight`
are Compose lint checks that did not exist when the 2026-07-21 figure was taken. **`lintDebug`
therefore fails on `main` today**, and any gate that treats it as blocking needs those errors
adjudicated on their own terms rather than as a side effect of a feature branch. The only new
finding this feature adds is four `PluralsCandidate` warnings on the audio-delay accessibility
strings, a category the file already carries five of, and unreachable in practice because the
nudge is quantised to 25 ms and can never read "1 millisecond".

Those two paragraphs each describe the branch they were written on. On the merged tree — the
A/V nudge and resume UI joined to the picture-orientation and media-notification work — the
gate was re-run on 2026-08-03 after deleting both `build/test-results` directories:
`--rerun-tasks :sender:testDebugUnitTest :receiver:testDebugUnitTest` passed **618 sender and
503 receiver JVM tests, 0 failures and 0 errors**, counted from the JUnit XML. That is the
exact union of the two branches: 564/412 at their common base, plus 34/72 from orientation and
notifications and 20/19 from audio delay and resume. Both debug APKs, both **release** APKs
and both instrumentation-test APKs assembled. Lint was **not** re-run for the merge, so the
error counts above remain the last measured figures and still stand as a pre-existing `main`
failure rather than a merged-tree measurement.

For the mid-film link repairs, the echo watch, the transfer eviction and the incident journal,
the gate run on 2026-11-17 was `:sender:testDebugUnitTest :receiver:testDebugUnitTest` with both
debug and both **release** APKs assembled: **1,193 sender and 1,084 receiver JVM tests, 0
failures and 0 errors**. Lint was not run. **None of those repair paths has run on hardware.**
Four things only a device can settle are open: whether the TV answers a TCP connect to port 7
with a reset (without it the phone's echo watch never gains trust and only observes), which
echo mode the phone gets with its VPN up (`echo_mode` in the journal; `none` leaves the ping
paths alone), whether the phone answers the TV's echo with its screen off (without it the
TV's mid-film guard stays unarmed), and how long the TV takes to recover after its own
teardown.

For the battery changes (the two-rate state feed and the phone's playhead, the resting echo
watch, the discovery lifecycle, the echo probe's network cache and the renewed wake lock), the
gate run on 2026-11-18 was `:sender:testDebugUnitTest :receiver:testDebugUnitTest` with both
debug and both **release** APKs assembled: **1,280 sender and 1,105 receiver JVM tests, 0
failures and 0 errors**. Lint was not run beyond `lintVitalRelease`. **None of it has run on
hardware, and no battery figure has been measured.** What only a device can settle: how much
the phone actually saves over a playing and a paused cast with its screen off
(`dumpsys batterystats`), whether the scrubber and both time labels read as smooth at the
once-a-second rhythm, that a cast still re-attaches after a Wi-Fi blip now that discovery is
stopped behind a screen-off cast, and that the Connect screen drops a TV that left while Flick
was in the background.

For the TV library (the `/library` socket, the phone's catalog and ready window, the TV's
library screens and Up next), the gate run on 2026-11-19 on the branch with `main` merged in
(so including the seeking change) was `:sender:testDebugUnitTest :receiver:testDebugUnitTest`
with both debug and both **release** APKs assembled: **1,391 sender and 1,285 receiver JVM
tests, 0 failures and 0 errors**, and `lintVitalRelease` clean on both. **None of it has run on
hardware.** What only the devices can settle: that the phone's ready window holds the library
after a cast with the phone pocketed (and what Android does when battery optimisation is on),
that Up next appears on a real episode end and its autoplay starts the next cast, how the
library screens feel on the D-pad at the TV's real frame rate, and how long a full catalog of
the phone's ~1,000 videos takes to arrive.

### Connected instrumentation and TV smoke

On a connected, awake Google TV Streamer running API 34 at 1920×1080, the receiver Compose
suite passed 10/10 and the sender component-level Compose suite passed 8/8. The TV Idle and
Settings visual/D-pad smoke verified the then-current cyan focus treatment, Back/navigation
behavior, safe-area layout, and focus-driven Settings scrolling. That smoke exposed a Settings
clipping defect; the defect was fixed and the affected path was re-verified.

That smoke predates the Material Expressive receiver redesign. The receiver focus treatment is
now the amber ring described under [Receiver validation and playback](#receiver-validation-and-playback),
so the connected TV pass must be re-run against the new chrome before it counts as acceptance
evidence for it.

The sender instrumentation suite ran on the TV device, **not on an Android phone**. Its 8/8
result validates the exercised component semantics and behavior in that host environment; it
does not establish phone viewport, touch ergonomics, camera/deep-link integration, or phone
accessibility acceptance.

### Open hardware acceptance

No phone was connected for this validation pass. Actual phone↔TV pairing and resume,
camera/deep-link entry, first-frame direct-play, lifecycle and LAN transitions, and sustained
4K HDR/Dolby Vision playback remain open hardware acceptance gates. Successful JVM tests,
lint, APK assembly, and TV-hosted instrumentation must not be presented as evidence that those
cross-device paths passed.

### Material Expressive toolchain baseline

The Material Expressive redesign pins AGP `9.3.0`, Gradle `9.5.0`, the Compose
compiler plugin `2.3.21`, and `compileSdk=37`; `targetSdk` remains `36` during
the UI migration. AGP 9's built-in Kotlin replaces the external
`org.jetbrains.kotlin.android` plugin, while the Compose compiler plugin remains
explicit. The project continues to launch Gradle with the repository-required
JDK 21 command. AGP 9.3 supports API 37 and requires Gradle 9.5.0.

The sender pins `androidx.compose.material3:material3:1.5.0-alpha24`, the line
that exposes `MaterialExpressiveTheme` and `MotionScheme.expressive()`. Its
transitive metadata requires Compose `1.12.0-beta01`. The shared Compose BOM is
therefore pinned at `2026.06.01` for the stable receiver stack and common
artifacts, while the sender's direct alpha dependency is intentionally allowed to
select the newer Compose 1.12 family. This is a deliberate, isolated alpha risk;
the toolchain gate must be green before any sender theme code adopts those APIs.

The receiver remains TV-native: it uses `androidx.tv:tv-material:1.1.0` and the
stable BOM-selected phone Material3 only for its single text field. It must never
wrap its UI in the sender's `MaterialExpressiveTheme`.

The receiver's Expressive redesign was gated on `:receiver:assembleDebug`,
`:receiver:testDebugUnitTest` (103 JVM tests, zero failures), `:receiver:assembleDebugAndroidTest`,
and `:sender:assembleDebug`, all green. That gate is compile-and-JVM only: it ran no lint task and
no connected instrumentation, so it is not device acceptance evidence for the new chrome.

The JVM tests cover focused pure/helper seams; they do not execute the production
`SharedPreferences` stores, Ktor client/server sockets, Activity intent/lifecycle integration,
or a Media3 hardware decoder. The connected Compose results above cover only their stated UI
scope. Earlier manual direct-play measurements remain a transport/tuning baseline, not current
cross-device acceptance evidence.

### Build types, R8, and baseline profiles

Both apps declare three authored build types plus two synthesized by the baseline-profile
plugin.

| Type | `isMinifyEnabled` | `isDebuggable` | Signing | Role |
| --- | --- | --- | --- | --- |
| `debug` | false | true | debug | development; interpreted/JIT, no profile |
| `release` | **true** (+ `isShrinkResources`) | false | debug keystore | shipped shape; packages the baseline profile |
| `benchmark` | false | false | debug keystore | macrobenchmark target: AOT-compiled but symbol-readable |
| `nonMinifiedRelease` | false | false | debug keystore | plugin-synthesized profile-capture target |
| `benchmarkRelease` | inherits `release` | false | debug keystore | plugin-synthesized comparison target |

The `release` signing config points at the **debug** keystore. That is a local-testing
identity so a release APK can be installed for performance measurement; it is not a
distribution identity, and no keystore file, password, or credential is stored in the
repository.

Everything the project previously exercised was a debug build, which ART never compiles
ahead of time. Both apps now depend on `androidx.profileinstaller` so a packaged profile is
actually handed to ART on first run, and `:baselineprofile:sender` / `:baselineprofile:receiver`
(`com.android.test` modules on `androidx.benchmark:benchmark-macro-junit4`) generate those
profiles. One test module can name exactly one `targetProjectPath`, which is why there are
two of them.

Declaring those plugins costs one online build. Gradle resolves a plugin marker and the
whole classpath behind it at configuration time even under `apply false`, so the
`androidx.baselineprofile` and `com.android.test` chains are fetched before any task is
selected — a cold cache therefore fails `:sender:assembleDebug` as surely as it fails a
profile run. The configuration-time set is
`androidx.baselineprofile:androidx.baselineprofile.gradle.plugin:1.5.0-alpha07`,
`androidx.benchmark:benchmark-baseline-profile-gradle-plugin:1.5.0-alpha07`,
`com.google.testing.platform:core-proto:0.0.8-alpha08` and
`com.android.test:com.android.test.gradle.plugin:9.3.0`; the marker's own
`com.android.tools.build:gradle:9.3.0` is already present because the application plugin
pulls it. Compiling `:baselineprofile:*` additionally needs `benchmark-macro-junit4`,
`benchmark-macro`, `benchmark-common` and `benchmark-traceprocessor` at `1.5.0-alpha07`,
`androidx.test.uiautomator:uiautomator:2.4.0`, `androidx.test:rules:1.5.0`, and
`com.squareup.wire:wire-runtime:6.4.0` — the one coordinate here that comes from Maven
Central rather than Google's Maven. All of it is current and resolvable; nothing is
yanked. After the first successful resolve the build is `--offline`-clean again.

The generators exercise the journeys that dominate first-run cost: on the phone, cold start
(walked on to Library and its first read, because a paired phone opens there and the generating
phone is usually unpaired and opens on Devices), the library grid fling, the film detail page
and, on the first of its round trips, the story card behind its poster (a no-op on a library
with no TMDB-matched synopsis), the Now Playing remote, and the metrics and subtitles sheets;
on the TV, cold start, the idle/pair focus graph, Settings, playback chrome
show/hide, and the subtitles and metrics panels. Every interaction is best-effort — the TV's
playback routes only exist while a phone is casting, and a generator run cannot arrange that,
so those steps are attempted and skipped silently rather than failing the run.

Generation is off the assemble path (`automaticGenerationDuringBuild = false`), so
`assembleDebug` and `assembleRelease` never require a connected device; they package whatever
profile is committed under `src/release/generated/baselineProfiles/`. Refreshing a profile is
an explicit, device-attached task:

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :sender:generateReleaseBaselineProfile
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :receiver:generateReleaseBaselineProfile
```

The generator cannot reach a cast, so the receiver's playback and stage motion
(`PlaybackScreenKt`, `TvScrubBarKt`, `TransportKt`, `GlassPanelKt`, `FlickLoaderKt`, and the
house lights, display-cadence, presence, swap and ink helpers, plus the stream-metrics,
subtitles and orientation side panels) had no profile entries. Those are hand rules in
`receiver/src/main/baselineProfiles/flick-motion-rules.txt`, merged with the generated profile
at build time, so the first cast after install runs AOT on the MediaTek CPU instead of JIT.
Every rule carries a method part (`HSPL…;->**(**)**`): a bare class rule only preloads the
class and compiles none of its methods. The nested coroutine and lambda classes of
`HouseLightsKt`, `DisplayCadenceKt`, `PlaybackScreenKt`, `TvScrubBarKt`, `PresenceKt`,
`TransportKt`, `GlassPanelKt` and `InkKt` (the stage-move state machine and its resync waits,
the playback effects) are covered by `…Kt$*;->**(**)**` rules, and the display-mode listener
`DisplayModeCadence`, a top-level class of its own, by its own method rule; one `*` also
matches deeper `$` nesting. Nothing is added for a benchmark-only activity or a debug cast
intent. The same file carries the snapshot zoom (`FilmSnapshots`, `FilmSnapshotsKt` and their
nested classes) and the whole TV library (`ui/library/**` and `library/**`; `**` crosses `/`
and `$`), which appears only while a paired phone is reachable. After a change to the stage or playback motion, regenerate the receiver's profile on
the TV with `:receiver:generateReleaseBaselineProfile`, check that the rules are present (still
as wildcards) in `receiver/build/intermediates/merged_art_profile/release/mergeReleaseArtProfile/baseline-prof.txt`,
and see them expanded in
`receiver/build/intermediates/r8_art_profile/release/expandReleaseArtProfileWildcards/baseline-prof.txt`
— the nested classes must appear there with method (`->`) entries, not as class lines alone.

The same file also covers the rest of the cast path the generator cannot reach: the `player`,
`session`, `net` and `summon` packages, `StageFilmLayers` and `PlayerSurface` in `ReceiverAppKt`
(with their `$lambda$…` methods), `PillsKt`, `TvRevealKt`, `IdleScreenKt`, `MetricsOverlayKt`,
`UpdateServer`, `LogsServer`, `DetailedLog`, `IncidentJournal` and `CrashRecorder`. The phone's
`sender/src/main/baselineProfiles/flick-phone-rules.txt` does the same for its cast service, media
server, remote player, notification, `net/**`, detail page, flick pad, tiles and settings. Media3
and Ktor are deliberately not wildcarded: real generation is what captures their hot paths.

The phone has the same gap: its generator runs with no TV, so nothing a cast opens is reached,
and the story card needs a TMDB-matched film it cannot count on.
`sender/src/main/baselineProfiles/flick-phone-rules.txt` holds hand rules, merged the same way,
for the TV library channel (`library/**`), the story card (`SynopsisIntertitleKt`, `ReelClock`,
`SynopsisReveal`, `SynopsisMotion`, the intertitle art, `PosterImage`, `FilmFactChipsKt`), the
cast path (the connecting screen and its hyperspace / light-speed warp, the Now Playing remote,
its transport cluster, morph, scrub bar and volume slider), the remote's four sheets and the
pairing QR scanner. `*` stops at `/` but crosses `$`, so `FooKt*` covers a file's lambdas and
coroutines.

`dexLayoutOptimization = true` is set on both consumers so R8 lays startup classes
contiguously. The sibling `baselineProfileRulesRewrite` flag is deliberately left unset:
it writes the `android.experimental.art-profile-r8-rewriting` module property, which AGP
9.3.0 no longer defines.

Turning R8 on made two name-based dependencies load-bearing. `PlaybackFailureClassifier`
compares `cause.javaClass.name` against the literal
`androidx.media3.exoplayer.source.UnrecognizedInputFormatException`, so the receiver's
`proguard-rules.pro` pins that name; renaming it would silently reclassify every container
rejection as `MALFORMED_MEDIA`. Both modules also keep all `Throwable` names, because
`FlickLog` records `e.javaClass.simpleName` and the phone's shared log bundle carries those
lines. Everything else is left to the rules the libraries ship in their own jars,
with a few named exceptions:

- **TV:** no blanket keep for Ktor, kotlinx-coroutines or ZXing. Ktor's `ktor.pro`, the
  coroutines rules and `kotlin-reflect.pro` cover what the CIO WebSocket server reaches by name
  (AtomicFU field updaters, `KType` tokens behind plugin attribute keys); its other lookups (config
  loading and module discovery, `ModuleParametersInjector`, `BlockingBridge`'s `PollersKt`) are
  unused or fall back. ZXing is reached through `QRCodeWriter` by direct reference. slf4j is
  still kept whole (`org.slf4j.**`), since slf4j-simple is found only through its service file.
- **Phone:** Ktor is kept whole on purpose — its shipped rules cover only AtomicFU fields and the
  ServiceLoader client engines, and every path through it (media range GETs, the control
  WebSocket, the library link, OpenSubtitles) is the app; a narrower rule waits for a release
  build smoke-tested end to end on a device. kotlinx-coroutines has no keep (a blanket one
  would defeat the main-dispatcher ServiceLoader shortcut its own rules enable). slf4j keeps only
  `org.slf4j.simple.SimpleServiceProvider`'s public constructor. ML Kit has no blanket keep: its
  AARs keep the JNI-read `@UsedByNative` fields, native method names and bundled protobuf fields;
  the one gap is the component registrars, which ML Kit instantiates by name from manifest
  metadata through a no-argument constructor, and firebase-components' own
  `-keep class * implements ComponentRegistrar` keeps the class but, in full mode, not that
  constructor — so `-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }`
  is load-bearing, and a release pairing-QR scan is the smoke test that proves it.
- **Neither** module carries kotlinx-serialization keeps: every wire format is hand-rolled on
  `org.json`, and the runtime ships its own rules should that change.

The `-dontwarn` lines silence the JVM-only classpath references that Guava, CameraX, Coil/OkHttp
and ML Kit drag in.

The phone's release build packages native code for `arm64-v8a` and `armeabi-v7a` only
(`ndk.abiFilters`). The QR scanner's barhopper library is its only native code, and ML Kit ships
it for four ABIs stored uncompressed at minSdk 26 — about 12 MB of x86 and x86_64 no phone runs.
Debug is unfiltered, so it still installs on an x86_64 emulator; `benchmark`,
`nonMinifiedRelease` and `benchmarkRelease` inherit the filter through `initWith`, and a Play
bundle built from here would leave out x86 devices too. ML Kit's own `MlKitInitProvider` is
removed from the merged manifest (`tools:node="remove"`), so a process started with no screen (a
TV knock, a reboot) does not initialise ML Kit; the QR scanner initialises it just before it
builds its client (`MlKitStartup` in `QrScanner.kt`). The TV does not depend on
`material-icons-extended`.

### Phone frame pacing and GPU cost

The verified phone runs an adaptive panel with a 120 Hz peak, and its platform "high" frame-rate
category resolves to 90 Hz there, so motion asks for the rate itself. `ui/motion/FrameRate.kt`
reads the peak from the display's modes at the current resolution, and `animatingFrameRate(active)`
votes it with `Modifier.preferredFrameRate` only while something moves: the route
`AnimatedContent` and the library ⇄ detail stack while their transitions run, the shell while
any shared element is in flight (the window takes the highest vote, so this covers the
overlay), the dock's morph, the
connecting screen's light-speed jump, the flick pad's poster from the finger going down until it is
back at rest (and through a throw), and the card flip. Always-running slow loops vote 30 Hz
(`ambientFrameRate`): the remote's ambient glow, the pad's chevron ripple and the dock's progress
hairline. The connecting field has one vote (`loopFrameRate`) that is the peak during the jump
and 60 Hz for the wait after it (`WaitFrameRateHz`): its streaks cross tens of pixels a frame
at 30 Hz and strobe. The platform resolves to the highest vote in the
window, so a low vote only lowers the rate while nothing else is moving.

The flick's release lands in the jump's first frames, so the cast start keeps blocking work off
the main thread there: `startCast`'s interface walks (`getSiteLocalIpv4`, `isOwnedLanIpv4`,
`interfaceOwning`) run on `Dispatchers.Default` in the same order and with the same outcomes,
and `CastServerService` builds the notification's five `PendingIntent`s once per cast id rather
than on every rebuild. A TV log refresh already fetching when a cast starts is dropped
(`TvLogRefresh.onCastStarting`) and, like a skipped one, waits for the next authentication.

GPU work per frame was over the 8.3 ms budget, so the costly effects are bounded:

- **No full-screen live blur.** The detail page's ground is the backdrop (else the poster, else
  the film's own frame) blurred once on Coil's decode thread by `SoftBlurTransformation`
  (`ui/SoftBlur.kt`: a three-pass box blur, about a gaussian, edges clamped) into a bitmap
  200 px wide with the viewport's aspect, drawn `Crop`/`TopCenter` under the unchanged scrim
  (0.60 / 0.70 / 0.92 / 1.0). The library tile's poster-on-ground wash is the same treatment at
  72 × 49 px. The blur is a pure function over an `IntArray` and is unit-tested (`SoftBlurTest`).
- **Glass samples a third of the pixels.** The nav pill and the dock pass
  `HazeInputScale.Fixed(0.33)`: the backdrop is downsampled before it is blurred, which a
  blurred backdrop cannot show.
- **Gradients are built once per size** (`drawWithCache`), not per frame: the pad poster's glow
  and the warp's rings, which share one stroke paint.
- **No warm is unsized.** The image loader's memory cache is shared with the grid and capped
  (a third of the heap up to 96 MB, 8 MB on low-RAM phones): enough for the 2.5 screens of
  tiles the grid keeps composed — a backdrop tile holds about 1.4 MB — and the detail page over
  them, so neither evicts the other. The app never clears it: only Coil's own trims touch it
  (half at `TRIM_MEMORY_RUNNING_LOW` / `RUNNING_CRITICAL`, all of it at `TRIM_MEMORY_BACKGROUND`
  and above, nothing at `UI_HIDDEN`). A foreground service (a cast, or the TV library's ready
  mode) keeps the process alive for hours with no screen, and that is deliberate, because the
  library must come back already decoded after a film or a locked screen. PR #44 added a timer
  that cleared the cache a minute after the UI hid; every tile drawn after a return then decoded
  again, and every film still, which Coil holds in no other cache, faded in again as if it were
  loading. It was removed. TMDB art fades in only when it came over the network
  (`FetchedArtFade`); read back from disk after an eviction it lands without a fade, so a tile
  scrolled back to never looks as if it were loading again. Decodes run two at a time; the
  soft blur runs one at a time on a dispatcher of its own, so it never queues behind them. The card flip's small poster (w342) is warmed into memory at
  114 × 171 px while its tile is on screen and at 228 × 342 px at the tap; the detail poster
  is warmed at the tap to disk only, and the detail card decodes it at its own size. The detail
  poster and title logo ask TMDB for the smallest listed width that covers their seat at the
  display's density, else `original` (`FilmPosterPolicy.heroPosterWidth` / `heroLogoWidth`:
  the poster seat is at most 260 dp wide — its 390 dp height cap over 2:3, which `DetailScreen`
  derives from the same constant — and the logo slot 200 dp); the seat, the tap's warm and the
  story card all ask through that one function, so they are one url and one cache entry. TMDB
  refuses an unlisted width rather than rounding it, so only `poster_sizes` / `logo_sizes`
  widths are used. The detail backdrop stays `w1280`. The card's
  front asks for its art at the size the tile drew it, so it is the tile's own decode. An unsized warm decodes at the display's
  size and evicted the very tiles the card lands back on, which then re-showed their ground.
  Only a backdrop tile warms the small poster: a poster tile already holds it under the same
  key at its own size, and a smaller warm racing that decode left the tile's copy too small to
  reuse.
- **The entrance never outlives its first second.** The grid's first tiles rise in on a stagger
  (`ui/screens/LibraryEntrance.kt`), and a tile composed while that window is open waits its turn
  invisible, up to 420 ms. The window opens once, on the first paint after MediaStore resolves,
  and closes after 1.2 s or at the first scroll, whichever comes first; a scroll also shows every
  tile still waiting at once. Its effect is keyed on the screen's state holder alone: keyed on the
  library's loading flag, a read landing inside the window (a resume, a pull, the TV's refresh)
  cancelled it while it was open, it never closed, and from then on every tile scrolled into view
  was held invisible and faded in late, which read as the library losing its cache (Dec 2026).
  `LibraryEntranceTest` draws the real grid motion under Robolectric and checks every frame of a
  fling for undrawn tiles; `LibraryImageCacheRuleTest` fails the build on any app call that empties
  the image memory cache.
- **A prefetch never decodes.** Library-wide art prefetch and the tap's detail-poster warm
  go to disk through a no-op decoder (`diskOnly()` in `ui/FilmPosterArt.kt`); with the memory
  cache merely turned off Coil still decoded every one, three full-size decodes per film queued
  ahead of the grid's. The no-op decode runs on the fetch's own thread, not the grid's two decode
  threads. The library-wide prefetch runs off the main thread, two requests at a time inside its
  own job (enqueueing it whole put hundreds of fetches on the disk cache's single lock, which it
  holds through journal writes, and outlived a cancel), and skips any url this process has
  already put on disk. On a metered default network (neither `NOT_METERED` nor, API 30+,
  `TEMPORARILY_NOT_METERED`) only the TMDB lookups run — a few kilobytes of JSON each — and the
  three images per film are held back; the first validated unmetered network after that moves
  `FilmPosters.unmeteredArrivals` and the walk runs again. On-screen loads are never held back.
- **An unchanged library read publishes nothing.** Every resume re-queries MediaStore (Selected
  Photos Access can change while the app is away), but `LibraryReloadPolicy.worthPublishing`
  publishes a read, and re-walks the film art for it, only when its rows (compared whole, so a
  rename counts) or its completeness verdict differ from the last published read; an art walk
  that an earlier read left unfinished still re-runs on an unchanged one: at once when it was
  cancelled, and ten minutes on (the lookups' own back-off) when it ended with a lookup or an
  image failed, which nothing else fetches for a title nobody scrolls to
  (`LibraryReloadPolicy.artWalkDue`). The resume right behind
  `onCreate` skips its read only while the creation-time read for the same access is still in
  flight (`resumeReadRedundant`); any other read in flight never stands in for it. `VideoNames.parse`
  is memoised (an access-ordered LRU of 2,048 names, synchronised), since the library walk, the
  art prefetch, the TV catalog, search and every tile parse the same names. The TMDB poster cache's
  preferences file starts loading first thing in `FlickApplication.onCreate` (`FilmPosters.warm`),
  so the first tile's read in composition finds it parsed, and once per process the entries under
  a retired cache-key version (anything not starting `v3|`) are dropped off the main thread.
- **The grid keeps rows around it.** Its state takes a `LazyLayoutCacheWindow`: half a screen
  ahead is composed early, so its art is decoded before the row shows, and a screen behind stays
  composed and measured, so a fling back places rows instead of composing them.
- **A video still is cached as final.** `VideoStillFetcher` reports its stills as not sampled:
  every request for a key asks the same box, so a still smaller than that box on both axes (a
  portrait or low-resolution film, a provider thumbnail under the hero's box) is a memory hit
  rather than a fresh search each time it is asked for.
- **A one-colour frame is never a still.** A phone's decoder can fail on a stream without
  throwing and hand back a zeroed frame, which reads as flat green (seen on a 10-bit HEVC
  WEBRip whose MediaStore thumbnail was a single #005F01). `FrameStats.uniform` (luma spread
  under 2) marks it; neither the provider thumbnail nor a search candidate that is uniform is
  kept even as a last resort. When that is all the file gives, `VideoStills.still` answers
  `Still.NoPicture`, the fetcher fails the request rather than falling through to Coil's
  `VideoFrameDecoder` (the same decoder, the same green), and the seat's ground shows. The
  verdict is remembered, re-reading only the provider thumbnail on later binds.
- **The library is never rebuilt by another route.** The stack is composed beside the route
  switch (`LibraryHosts` in `FlickApp.kt`), recorded into a graphics layer and drawn only by its
  entry in the switch, so it takes that entry's transitions unchanged. With another route up it
  is not drawn, sits under the switch for touches, is cleared from semantics and focus, and its
  lifecycle is held at STARTED so its loops stop. Once it is not the route its sort menu closes
  and its sheets neither evict the nav and dock nor take Back; hidden, its folder sheet closes
  and it stops taking library reloads and the playback clock, so no new art or still loads
  start under a cast. Its grid
  takes no touch until the route switch has settled on it. Left with its page up (a cast from
  Detail), the page is closed unseen once the entry is gone, so the remote returns to the same
  grid with no flip; only a return while that entry is still leaving builds a new stack.
- **Bitmap pipelines are warmed.** Once per process, once the library has stayed settled (no
  route, flip or shared transition, no page, no scroll) for a second and a half,
  `ArtPipelineWarmup` draws for one frame a few ground-coloured pixels of each
  bitmap draw the grid makes (software and hardware, opaque and translucent, full and modulated
  alpha, on and off the pixel grid), straight and inside an offscreen layer. Otherwise the GPU
  compiled each pipeline mid-fling the first time a new kind of tile passed under the glass.
- **The dock's glass is one number.** While the dock grows into the remote, `p` is how far the
  card has grown (0 at the bar, 1 once the corner has resolved): the card's travel, animated on
  the dock's own enter/exit transition on the morph's spring and mapped by `dockGrowthAt`
  (`travel / 0.7`, clamped). The dock's travelling clip and its draw and Haze blocks all read
  that one value, so the morph never recomposes the bar, the glass never trails its clip by a
  frame, and a minimize's first frame is already the card's glass rather than the bar's.
  The blur radius scales by `1 − smoothstep(0, 0.25, p)` and the blur turns off below 1%; the
  fill makes up the coverage the blur no longer hides, so the glass tint plus the fill always
  hide `lerp(tint, 0.9, 1 − glass)` of the backdrop, and the fill's hue turns from the glass
  tint to the remote's ground between `p` 0.15 and 0.6. The sheen, rim and shadow fade by
  `1 − smoothstep(0.6, 1, p)`. Minimizing is the same function read backwards. `p` is not read
  from the layout because the morph's default resize measures the bar at its resting size and
  scales it, so nothing in its layout ever sees the card's height; and it is not written by the
  clip, which is only asked during draw, so a value it wrote reached the glass a frame late.

### TV composition cost

The TV's MediaTek CPU is the tighter budget, so the receiver keeps work behind a film to events:

- **The root does not read the 10 Hz feed.** `ReceiverApp` collects the playback frame as state
  and reads only the fields that change on an event (`phase`, `playing`, `volume`, `durationMs`,
  each through `derivedStateOf`, and the snapshot's frame rate and HDR type the same way). The
  position, buffered amount, seek target, diagnostics snapshot and throughput reach
  `PlaybackScreen` as providers (`() -> Long`, `() -> DiagnosticsSnapshot`, …), read only by the
  composables that draw them; the buffering plate, the Wi-Fi pill and the metrics label each
  derive their one field. A film with its chrome down recomposes nothing at the root between
  events.
- **The idle wash steps at 12 Hz.** The idle screen's one loop advances its phase every
  `IDLE_DRIFT_STEP_MS` (83 ms) on the same `FlickMotion.idleDrift` curve rather than every frame:
  its fastest pixel moves at most 0.59 of an 8-bit step a second, so a 12 Hz step is at most 0.05
  of one, and each step is one redraw of the full-screen bed and no recomposition. It honours the
  animator duration scale, treats a gap over 250 ms as one step (so it resumes rather than jumps
  after a pause), and runs on infinite-animation frames so it waits out a stopped window.
- **A cast-free start builds no player.** `PlayerController.onStart` restores a backgrounded film
  on a fresh player and does nothing for an empty stage: `playStartup` always builds its own and
  releases whatever it finds on the main thread, so an idle instance would cost a construction at
  start and a blocking release at the next cast.

## Architecture

```text
phone (:sender)                                           TV (:receiver)
content:// media ── CastServerService ── HTTP ranges ──> Media3 hardware decoder
       ^                   :8080 /v/<token>                    ^
       |             (+ :8080 /s/<token> subtitle)             |
       |                  exact owned peer IP                   |
       └──── application CastCoordinator <── WebSocket v2 ──────┘
       |                                            control server
       └──── TvLibrary (catalog, play) <──── /library WebSocket ──┘
       |                                      (same port, own proof)
       └──── TvUpdateController (one APK) ──> /update WebSocket ──┘
       |                                      (same port, own proof)
       └──── TvLogs (TV's logs, a copy) <──── /logs WebSocket ────┘
                                              (same port, own proof)
```

The sender's Ktor CIO media server reads directly from a `ParcelFileDescriptor`/`FileChannel`; it does not cache or copy the whole file. The TV's Ktor CIO WebSocket server carries pairing/control/state on `/control`, the phone's display catalog on `/library` (see [The TV library](#the-tv-library)), one offered TV build on `/update` (see [Updating the TV from the phone](#updating-the-tv-from-the-phone)), and the TV's own logs to a paired phone on `/logs` (see [Sharing logs from the phone](#sharing-logs-from-the-phone)); no route can browse files or request arbitrary URLs.

## Optional one-time tips

Flick can offer three fixed, flat-price, one-time Stripe Payment Links: $3, $8, and $15.
They are voluntary tips for the Flick app already provided; no app feature or service is
included and nothing unlocks. The three URLs are read at build time from local properties or
the dedicated environment variables:

| Tier | `local.properties` | CI environment |
|---|---|---|
| $3 | `support.stripe3Url` | `FLICK_SUPPORT_STRIPE_3_URL` |
| $8 | `support.stripe8Url` | `FLICK_SUPPORT_STRIPE_8_URL` |
| $15 | `support.stripe15Url` | `FLICK_SUPPORT_STRIPE_15_URL` |

The catalog is strict all-or-nothing: every URL must be an exact validated
`https://buy.stripe.com/...` link with no credentials, port, query, or fragment, or Flick
renders neither the Settings entry nor the earned Library invitation.

The prompt count advances only at the sender's first-frame commit after the current cast
generation guard. After the threshold, the invitation is claimed synchronously and can appear
only when that same Active cast ends normally and returns to Library (local stop, matching TV
`stopped`, or matching source-server stop). It is never automatic during playback, pairing,
cancellation, failure, generic navigation, or first launch. The claim is persisted before the
transient Library card is shown, so rotation keeps the card through the application-scoped
controller while process death cannot repeat it.

Each option opens its configured URL without parameters, identity, analytics, cast data, or
payment state. Flick launches a Custom Tab first and falls back to a browsable browser intent;
it neither receives payment results nor stores payment data. Stripe must be configured with
three one-time fixed-price links, optional personal-information, shipping-address, and custom
collection switched off, and its support, privacy, and refund policies completed before a link
is supplied to the app. A Payment Link token does not encode its price or recurrence in a form
the APK can verify. Release verification must therefore open all three final links and confirm
that they are live, one-time USD checkouts for exactly $3, $8, and $15 respectively, with no
optional items or upsells, before those URLs are used for a distribution build.

## Media HTTP contract

`CastServerService` creates a fresh 128-bit URL-safe token per start and binds port 8080 on the exact currently owned RFC1918 address observed by the authenticated TV. `MediaHttpServer` publishes URI and token as one immutable atomic session so retargeting cannot mix an old authorization token with a new source.

| Endpoint | Implemented behavior |
|---|---|
| `GET /v/{token}` | Bound-host `Host` check, constant-time token check, identical `404` for absent/wrong session, MIME/length headers, full or single-range streaming, `206`/`416`, malformed-range fallback to full `200`, and at most four concurrent response bodies. A fifth request evicts the transfer that has moved no bytes for longest, if that one has been still for 5 s; otherwise it is answered `503`. |
| `HEAD /v/{token}` | Same Host/token and range semantics, headers only, outside the body-transfer cap. |
| `GET/HEAD /s/{token}` | The sideloaded external subtitle, under a token independent of the video's. Same bound-host `Host` check, same constant-time compare, same identical `404`. Whole-file `200` only — no `Range` support and no range parser. |
| `GET /o/{token}/search`, `POST /o/{token}/fetch` | Finding and attaching an OpenSubtitles subtitle from the TV ([contract](design/tv-subtitle-search.md)), under the **video** token. Same bound-host `Host` check (`403`), same constant-time compare, same identical `404` for every miss. After that, `200` `application/json; charset=utf-8` for every outcome. No transfer permit; the broker behind them bounds itself (40 s, newest search per token wins, two searches, one fetch). Each request marks rest activity (`tv_subtitles`) before and after it runs. |

**The cap evicts before it refuses.** A media connection whose TV end vanished in a Wi-Fi blip does not fail on the phone: its write sits in a full socket buffer until TCP gives up, many minutes later. Four of those used to hold every slot, the TV's next range request got `503`, and the receiver treated that as a refusal and ended the film. `TransferSlots` now stamps each body transfer with the time of its last written chunk, and a request that finds all four slots taken evicts the transfer with the **oldest** progress when that one has moved nothing for `EVICT_IDLE_MS` (5 s). The newcomer takes the slot at once; the evicted transfer's own release is a no-op whenever its thread unwinds. Oldest-first is what keeps the live stream safe, not the idle test: a TV with a full buffer leaves its one live connection unread for many seconds, and for minutes when paused, but every stale connection stopped moving before the live one did. If a live transfer were ever evicted, the TV's read fails and its player reconnects on its own retry delay. `503` remains for a genuine burst (four transfers that all moved bytes in the last 5 s), and the receiver now retries it instead of ending the film.

Eviction has to end a write that is blocked on a dead peer, and Ktor's `respondOutputStream` cannot: its `OutputStream` adapter writes through its own `runBlocking`, which no cancellation of the call reaches. The video body is therefore an `OutgoingContent.WriteChannelContent` that writes the response `ByteWriteChannel` with suspending `writeFully` — the same channel, flush threshold and backpressure the adapter used, minus the adapter — so eviction can cancel the channel and the request's own job. CIO's writer for that connection still holds the dead socket until TCP gives up; nothing in Ktor's API closes it sooner, and its slot is what mattered. Logged as `[http] evict idleMs=… active=…`.

### A parked transfer costs nothing

A cast spends most of its life with nothing to send. ExoPlayer loads until its buffer is full and then stops reading with the connection open, so the phone's write sits in a full socket buffer until the TV wants more. Through Ktor 3.1.3 that was not rest: CIO's socket writer re-called `write()` at once whenever the kernel took nothing and never reached the `select` that would have parked it (KTOR-9959), so one `Dispatchers.IO` thread ran flat out for as long as a response was in flight — a whole core for the length of every film, and for the whole of a pause. Measured on the JVM against a reader that stops for 3 s: 3,040 ms of process CPU on 3.1.3, 30 ms on 3.4.4. It fits what the phone's own battery page showed for one evening's film: nearly two hours of background CPU.

The fault was the library's, so the dependency carries a floor: **Ktor 3.4.4**, the oldest release whose published artifact has both that fix and the one for an accept loop that spun, uncancellable, on a listener the platform had destroyed (KTOR-9992 — the state `relisten()` exists for, and before the fix stopping the old engine could not end its accept coroutine). The version number proves nothing by itself: the 3.2.4 on Maven Central was published before the fix and still spins, and the 3.1.4 and 3.3.4 the changelog names were never published there. `MediaEngineBackpressureTest` therefore runs the real artifact over loopback sockets: a player that stops reading must cost less CPU than half the stalled window, the film must arrive whole once it reads on, a seek must end its transfer, and a stop mid-film must end the transfer and leave the port free to listen again. It measures the writer fault alone. The accept-loop fix is read in the published sources and has no test — nothing on a JVM makes the platform destroy a listening socket — so a move to another release has to read that release's sources for it.

Before the move, what a cast depends on was run against both versions and came out the same: a seek's close ends the handler (`ClosedByteChannelException`), a stall longer than the idle timeout neither ends nor damages the transfer, keep-alive serves a second request whole, a half-closed client still gets its body, and the control client sees the same throwable for a silent peer (`IOException("Ping timeout")`), a reset, a clean close, a Close frame, a refused or unanswered dial, a non-101 answer, an illegal opcode and an oversize frame — the shapes `ControlTransportFailure` classifies.

Four things are known to have changed between the two versions. This is what was found, not a proof that there is nothing else:

- **Stopping waits.** From Ktor 3.2 the engine waits out its whole grace period for a transfer still in flight before cancelling it, where 3.1.3 cancelled at once whatever it was asked. The stop runs on the service's main thread, and a film stopped mid-stream always has a transfer in flight, so the grace period is now `0` (`engine.stop(0, 300)`): 4 ms measured, against 119 ms with the old 100 ms of grace.
- **WebSocket frame queues are unbounded unless asked.** 3.1.3 fixed them at 8 frames each way, so a peer that sent faster than the app read was held back by TCP. Left at the new default, the client took all 400,000 frames (about 390 MB) of a peer nobody was reading into memory; 3.1.3 took about 7,600, the socket buffers' worth. Both clients — control (`ControlClient`) and library (`LibraryLink`) — therefore install `boundFrameQueues()` (`net/FrameQueues.kt`, 8 each way, suspending): about 10,000 frames measured, none lost or reordered once reading resumed, and every failure shape above unchanged. It matters most to the library link, whose own 512-slot send queue closes the socket on overflow (contract §3) only if `send` can suspend. `FrameQueuesTest` proves the bound on a client of its own against a plain-socket peer, and reads the app's source so that no WebSocket client is written without it. The control client's `HttpClient` is built on first use (`BuiltOnFirstUse`), off the main thread and before the dial's timeout window opens, so a first dial keeps its whole window: `ControlClient` is constructed in `Application.onCreate` for every process start — launcher, boot receiver, notification receivers — and most never dial, so building it there paid for Ktor's plugin setup and slf4j's `ServiceLoader` scan for nothing. `LibraryLink`'s client is built the same way, on its first dial on `Dispatchers.Default`, for the same reason: it is constructed inside `TvLibrary` inside the coordinator, in `Application.onCreate`.
- **The client asks the platform for a proxy.** With none configured, CIO now consults `ProxySelector.getDefault()` for every dial, and has no setting that refuses. Android's selector works from a fixed list of schemes that `ws` is not on and answers DIRECT for it, so a manual or VPN proxy leaves the control and library dials on the LAN where they belong. A network configured with a PAC script is the exception: its script is asked about the TV's address and can send the dial to a proxy that will not reach the TV. The OpenSubtitles calls are `https` and now follow the system proxy.
- **An unhandled handler failure is answered with its message.** The engine's default `500` now carries the exception's message as its body. Every provider and file call in `MediaHttpServer`'s handlers catches its own failures and answers a fixed body, so nothing is known to reach that default.

The receiver is on **Ktor 3.4.4** too (`ktor-server-core`, `-cio`, `-websockets`): it had both faults, its writer spinning once a peer that stopped reading let a send buffer fill, and its accept loop on a destroyed listener. Its one engine, `/control` and `/library` both, is built in one place, `controlEngine` in `net/ControlEngine.kt`, so the engine-level tests (`ControlEngineTest`, `CloseBehindEmitsTest`, `LatestFrameSenderTest`) exercise exactly what ships. It answers the same version changes:

- **Stopping does not wait.** `shutdownGracePeriod = 0` and `shutdownTimeout = 800` ms, and `stopControlEngine()` stops with the same pair: a control socket is open whenever a paired phone is near, and 3.2's default 5 s grace would otherwise be waited out in full on every stop and every `relisten` after a Wi-Fi blip. Whatever is owed the peer first is the caller's to await: a revoked lease's `GOING_AWAY` close runs behind every frame already queued on that socket's emit lock (`launchBehindEmits`; the mutex is fair, and the queueing launch starts undispatched so it is ordered against the call that made it), so a terminal result (`stopped`, a cast failure) sent just before a revoke reaches the phone ahead of the close, and the stop waits up to `CLOSE_HANDOFF_MS` (250 ms) for the phone to **answer** that close before cancelling (`closeGoingAwayAnswered`). A returned `close()` only means the frame reached the CIO pipeline's own buffers (the response channel, then the socket's write channel, each drained by its own coroutine), which a zero-grace stop discards: under load a stop right behind a returned close lost the frame 5 times in 300. The phone's answering close ends the session, which proves the close and everything queued before it arrived. `relisten` after a blip does not wait for an answer, since its socket went with the address.
- **Frame queues are bounded.** `boundFrameQueues()` sets 8 frames each way, suspending (never closing), so a phone that sends faster than the TV reads is held back by TCP and a send to a phone that stopped reading waits. The decoded frame cap stays 16 KiB (`CONTROL_MAX_FRAME_BYTES`).
- **A refused frame's close is waited for.** For a frame past `maxFrameSize`, or one that breaks RFC 6455, Ktor offers its writer a close of its own (1009, 1002) and fails `incoming` in the same step. A handler that lets that failure escape has its socket cancelled, writer included, and the cancel can reach the writer before the queued close does: the phone then sees a bare end of stream instead of the code the contracts name. With every core busy that happened 15 times in 400, and once in a main build's unit run (`ControlEngineTest`, build 403, which was therefore never published). All four sockets (`/control`, `/library`, `/update`, `/logs`) are routed through `tvSocket` in `net/ControlEngine.kt`, which catches those two failures after the handler's own cleanup has run, logs `[ws] refused path=… kind=too_big|protocol` (the failure no longer reaches Ktor's handler-failed line), and waits up to `REFUSAL_CLOSE_MS` (2 s) for the writer (`flush()`) and for the session to end behind it; past that, for a phone that stopped reading, the failure escapes and the socket is cancelled as before. The wait proves the close reached the socket's write channel, not the phone. Ktor drops its close when the outgoing queue of 8 is already full, and that phone gets a plain end or 1000. `ControlEngineTest` pins both halves without relying on timing luck: a writer parked inside one 16 MiB frame for a phone that is not reading must still deliver that frame and then the close (it failed every run before `tvSocket`), and a phone that never reads is given up on at the bound. `UpdateServerTest` and `LogsServerTest` route through `tvSocket` as `ControlServer` does.
- **State frames are conflated.** With bounded queues a send to a dead peer suspends until TCP gives up, and the `state` feed produces up to ten frames a second meanwhile. It therefore goes through one writer per socket, `LatestFrameSender`, which holds at most one frame waiting behind the one being sent and replaces it with a newer one. Only `state` uses it — each frame restates the whole playback state; an ack or error replaced that way would be lost.

### External subtitles

Android has no way to enumerate sidecar `.srt` files: `READ_MEDIA_VIDEO` does not cover them, MediaStore does not index them, and `MANAGE_EXTERNAL_STORAGE` is Play-policy restricted and is not requested. No subtitle is ever discovered from the filesystem. There are two sources, and the local one is therefore a user grant: a one-shot `ACTION_OPEN_DOCUMENT` pick.

A persisted `ACTION_OPEN_DOCUMENT_TREE` folder grant, matched by filename, used to be a third. It was retired because two local sources asked the viewer to understand the difference between granting a file and granting a folder to get the same subtitle attached. Retiring it is not only a UI deletion: that grant persists and nothing expires it, so with the tab gone no surface could hand it back. Releasing it is therefore the application's job and not a screen's: `FlickApplication.onCreate` starts `releaseRetiredSubtitleFolder` once per process, which hands the tree back and then forgets the preference naming it — in that order, because afterwards there is no URI left to release. It runs on `Dispatchers.IO`, so nothing about it is on the path to the first frame, and on a phone that never granted a folder the whole cost is one preference read answering null. Leaving it on the sheet made expiry conditional on opening a screen that no longer has anything to say about it.

**A pick's own grant is handed back at the next launch too.** The sheet takes a persistable read on every subtitle the user chooses and nothing expires one, so the same objection applies once per pick rather than once ever: a permanent standing read on every subtitle file the app has ever been pointed at, held by an app with no screen that admits to holding any of them. `FlickApplication.onCreate` therefore also starts `releaseInheritedUriGrants`, which releases every persisted grant this app is still holding — with the modes each one actually carries, since releasing READ from a read/write grant would leave the write standing. Nothing needs a grant across a process boundary since the subtitle memory landed: the selection does not survive process death and a recalled subtitle resolves to Flick's own copy under `filesDir`, so a grant is worth holding only for the life of the selection actually being served. What makes the sweep safe is `UriPermission.getPersistedTime()` and not its timing: it releases only grants stamped **before this process started**, so a viewer who picks a subtitle while it is still enumerating cannot have that grant — the read on the file about to be served — taken out from under them, in whatever order the two happen to run. It is a blanket sweep rather than a list of URIs to release, because such a list would have to be written by the same pick that takes the grant and would then be the thing that goes missing; the picker is this app's only caller of `takePersistableUriPermission`, and the library folder chooser persists a MediaStore relative path rather than a tree. Neither a URI nor a file name is ever logged — a subtitle path names the film and the user's storage layout — so the count is the whole record.

The other is an OpenSubtitles download (`net/OpenSubtitlesClient.kt`, wire rules in `net/OpenSubtitlesWire.kt`, surfaced by `ui/screens/SubtitlesSheet.kt`). A search runs two `/subtitles` queries and merges them: one on a hash of the video file itself (`media/MovieHash.kt`) where the file can be read, one on the title plus optional `season_number`/`episode_number`. Hash answers rank first, because the hash names *this* file and a hit is therefore already in sync with it; the hash half is also the one allowed to fail quietly, so a hash the server has never seen leaves the text results untouched. The video never leaves the phone — the hash is computed locally and the hash string is the only thing derived from the file that is sent.

The API key identifies the *app*, and it is the only credential this client holds: one bundled key from `BuildConfig.OPENSUBTITLES_API_KEY`, whose daily allowance is shared across everyone using Flick. Sign-in and user-supplied keys were removed before launch — they were the wrong first thing to ask of a viewer who only wants subtitles, and per-account quota is a problem worth having later rather than a screen worth shipping now. Nothing in the client can attach an `Authorization` header, and `OpenSubtitlesKeyStore` opens no preferences file at all; the `flick_subtitles_online` backup exclusions stay only because a phone that ran an older build still has that file. `download` resolves a link, requires it to be on OpenSubtitles' own domains (`downloadLinkIsAllowed` — an address anywhere else is a distinct refused outcome, never a fetch, so the API cannot bounce the download to an arbitrary host), and writes the file into this app's `cacheDir`. The `/download` body always asks for `"sub_format":"srt"`: without it the API may answer in the uploader's original format, MicroDVD `.sub` among them, which no Media3 parser reads. The bytes are then normalised before they are written (`media/SubtitleText.kt`), because the TV picks its parser by the extension the phone sends and then trusts the content. Decoding honours a BOM, then BOM-less UTF-16, then strict UTF-8, then UTF-8 that is overwhelmingly valid with a stray byte, and only then the legacy code page of the subtitle's language (windows-1252 when there is none). The format is read from the content (a `WEBVTT` first line, an SSA section with `Dialogue:` lines, or SubRip timing lines), the file is named after it whatever the server called it, and SubRip is re-emitted in the exact shape Media3's strict parser accepts: a bare integer index, `HH:MM:SS,mmm` with exactly three fraction digits, and a blank line between cues. A file that is none of the three, or a SubRip with no cue left, is refused as its own outcome (`Unreadable`) rather than attached as a track that draws nothing; that download has still come out of the day's allowance, and the sheet says so. The client's read caps (2 MiB for the API's JSON, 5 MiB for the file) bound what it keeps, not what it downloads: Ktor's `get` and `post` return only once the whole body is in memory (an endless body cost about 2 GB of heap in 3 s, on Ktor 3.1.3 and 3.4.4 alike), so the cap is asked after everything has arrived and the transfer is bounded by time alone, the engine's request timeout of 15 s. The hosts are OpenSubtitles' own, over TLS. Bounding the transfer itself means Ktor's streaming `execute`, which is not a drop-in: measured, it hands over a body the host cut short as though it were complete, and can hold a call whose body was abandoned until that same timeout. What it returns is an ordinary `file://` Uri, so a downloaded subtitle rejoins the picked-file path at exactly the point a picked file does and gets no privileged treatment: same `ServedSession` publish, same independent token, same 5 MiB `/s/{token}` ceiling, same extension-keyed content type, same `MediaUrlValidator` check on the receiver.

The subtitle `(uri, token)` pair lives **inside** the same atomically published immutable `ServedSession` as the video's, so a retarget can never be observed half-applied and a subtitle can never be observed paired with a different video. `MediaHttpServer.setSubtitle` mutates that session under the same lock as `start`/`stop` and lands as one atomic publish, so attaching, swapping or revoking a subtitle never interrupts the video stream. The subtitle token is minted by the same `SecureRandom` 128-bit URL-safe generator as the video token; a new selection mints a new one and revoking or tearing down the socket retires it, so a leaked `/s/{token}` stops resolving.

`/s/{token}` is capped at 5 MiB and refuses anything larger — and anything whose size the provider will not report — with the same byte-identical `404`, so the route cannot be turned into a bulk file-exfiltration path. The ceiling is re-checked against the bytes actually produced, not just the declared size. Content type is keyed off the file's own extension (`.srt` → `application/x-subrip`, `.vtt`/`.webvtt` → `text/vtt`, everything else `text/plain`) because DocumentsProviders routinely declare `application/octet-stream` for both and Media3 selects its parser from what the sender sends.

`loadMedia` gains three optional fields, present **only** when the user actually selected an external subtitle:

```json
{"t":"loadMedia","v":2,"castId":"<id>","url":"http://<phone-ip>:8080/v/<token>",
 "title":"<title>","durationMs":0,"startMs":0,
 "subUrl":"http://<phone-ip>:8080/s/<token>","subLabel":"<label>","subLang":"<bcp-47>"}
```

`subUrl` is always the same host and port as `url` — the sender checks the shared origin before emitting it and omits it otherwise. `subLabel` goes through the same `normalizedLabel(…, 200)` canonicalization as every other wire label. `subLang` is omitted entirely unless the tag is well-formed BCP-47; the sender never guesses one. With no subtitle selected the frame is **byte-identical** to what it has always been, which is what keeps an un-updated receiver playing ordinary media and keeps `v=2` honest. If the optional fields would push the frame past the frozen 16 KiB cap, the sender drops the fields, never the frame.

The receiver validates `subUrl` through the same `MediaUrlValidator` rules as the media URL (same host, same port, no redirect, no scheme change) and fails the cast on a bad one rather than silently fetching or dropping it. It attaches the file as a real Media3 `SubtitleConfiguration`, so it surfaces as an ordinary text track that the existing `subtitleTracksFrom` mapping and the TV subtitles panel already handle. External text loads do not inherit the video's roughly 100-second LAN retry budget: after Media3's ordinary fatal classification they get one 250 ms retry, then stop. The video and audio paths retain the full direct-play retry policy.

Selecting or clearing a subtitle mid-cast re-arms the capability and re-issues `loadMedia` for the **same** `castId` at the position the TV last confirmed. Control ownership classifies a repeat of the live cast as a duplicate, which is otherwise answered from the retained result; the receiver therefore compares the frame's validated subtitle triple against what the running session was prepared with and, only when it differs, re-prepares with the new (or removed) `SubtitleConfiguration` instead of replaying. An identical repeat still replays, so an ordinary retransmit never costs a re-buffer, and a reload is only ever taken from the lease that already owns the cast. Only a generation that still owns the socket may repoint the capability, so a late intent from a superseded cast cannot re-arm a revoked one.

**A reload of a cast that is already Active is not a load transaction.** `SessionController.onReloadMedia` holds the stage at `Active` and calls `PlayerController.reloadInPlace`, which re-prepares the **same** ExoPlayer instance — `setMediaItem(item, resetPosition = false)`, seek to the player's own current position, `prepare()` — and restores `playWhenReady`. The instance, the surface it is presenting to, the `MediaSession` that owns platform media buttons and the track-selection parameters all survive, so the swap costs a re-buffer and nothing else. The one selection state it does overrule is a suppressed text renderer: a sideloaded track arrives under `SELECTION_FLAG_DEFAULT`, which the panel's Off row and any earlier per-group override both outrank, so attaching a subtitle clears text overrides and re-enables the text track type — a fresh player used to discard those along with everything else, and reusing one must not turn a just-attached subtitle into a track that draws nothing.

**The attached subtitle is selected explicitly.** `SELECTION_FLAG_DEFAULT` alone loses to the film's own text tracks more often than it wins: `DefaultTrackSelector` ranks a DEFAULT tie by container order, so any embedded DEFAULT track (Matroska's FlagDefault is 1 unless written otherwise) comes first, and an embedded FORCED track outranks it outright — checked against Media3 1.10.1's own selector. `DefaultMediaSourceFactory` builds the sideloaded file as a lazily loaded single-track source, and one that is not selected is never loaded, so the reload deadline used to wait out its cap for a file nothing had asked for and drop it as one that "wouldn't load". The `SubtitleConfiguration` therefore carries the id `flick-external-subtitle` (Media3 lists it as `<n>:flick-external-subtitle` after merging), and the first `onTracksChanged` that lists it after an attach, or after a fresh player is built around one, applies a text `TrackSelectionOverride` for it. It happens once per attach: a choice on the TV's own subtitles panel outranks it, and a panel tap that no longer resolves changes nothing. The `subtitle selected=…` log line says `external=true` when the drawn track is the attached one.

The in-place reload has a 12-second subtitle watchdog, deliberately shorter than the control socket's missing-pong floor. A reload is healthy only after the same generation reaches `STATE_READY`, the exact rebuilt `MediaItem` renders a first frame on the existing surface, and Media3 reports the current subtitle URI fully loaded. This applies while paused too: `playWhenReady` remains false, but `READY` alone is not proof that the picture survived. If those three signals never converge, the receiver re-prepares that same player once at its current position without the optional subtitle; it never spends the video's recovery budget or enters a second loop.

**The deadline extends, in one shape only.** When the first two signals have landed and the text source is the only one outstanding, the watchdog re-checks every 3 s instead of rolling back, up to 30 s from the arm. The distinction is between a stall and a slow arrival, and the deadline used to conflate them: measured on the verified hardware, a 4K reload became `READY`, drew its frame, and had its subtitle report loaded **751 ms after** the 12-second deadline had already dropped it — and the rollback's re-prepare of a healthy player cost a **2 231 ms** freeze, where every other rebuffer in that session was 16–18 ms. So the rollback is an order of magnitude more expensive than the wait it was avoiding, and it fired on the one shape that had already proved the film was fine. A reload that has *not* resumed is still rolled back at the first deadline, because that is the stall the watchdog exists for, and a subtitle that never arrives is still dropped — at the cap rather than at the first pass. **A subtitle that has loaded is never dropped.** If the film is what is late at the deadline (a slow refill, a seek sent during the reload), the subtitle is a proven-good file, a rollback would only re-prepare the film again under a notice blaming the subtitle, and the film keeps the ordinary recovery it has without one. Picking Off or another track on the TV's panel during the window stands the deadline down too, since the attached file will then never load. A drop's log line says whether the attached track was ever listed and selected. The rollback is reported back to `SessionController` with the media generation and exact subtitle, so only the still-current prepared subtitle is cleared: the same selection may be retried, while a late callback cannot rewrite a newer subtitle or cast.

Routing that through `beginLoad` instead is what made attaching *or removing* a subtitle kill the cast, reproduced on a Google TV Streamer. `beginLoad` arms the 18 s startup deadline and sets the stage to `Checking`, which `playerSurfaceMode` maps to `CoveredConnecting` — so the UI rebuilt the `PlayerView`'s `SurfaceView` (four surface handles inside 250 ms) at the same moment `playStartup` released the player that was presenting. The replacement's video renderer landed on a surface that never presented, `onRenderedFirstFrame` never fired at all, and since that frame is the deadline's **only** disarm path, a healthy cast died 18 s later reporting `startup_timeout`. Staying `Active` is therefore the fix rather than an optimisation: the surface mode never leaves `VisiblePlayback` and no startup deadline is armed. A subtitle reload that fails explicitly or silently is handled by the subtitle-only rollback above; other steady-state playback failures retain the ordinary bounded recovery and classified `error` path with `beforeReady=false`. The full load stays reserved for a genuinely new cast, and for the contradictory case of a reload arriving with no live player at all, where the startup transaction is the correct one.

A sideloaded subtitle belongs to the title it was picked for. A live cast owns the file it is serving, so browsing the library mid-cast cannot clear the selection; the sender instead re-checks that ownership when the next cast starts and drops a selection made for a different item, rather than attaching one film's cues to another under `SELECTION_FLAG_DEFAULT`.

**The phone remembers which subtitle a film was watched with and puts it back before anything is cast.** `media/SubtitleMemory.kt` keeps up to 100 records in a third Preferences DataStore, `flick_subtitle_memory`, keyed by the same `PlaybackMediaFingerprint` the resume checkpoint and the [A/V nudge](#av-sync-nudge-audio-delay) are filed under — one film, one identity across all three, so a re-encode costs all three together. What it remembers is a **copy**, at `filesDir/subtitle_memory/<fingerprint>.<ext>`, and the copy is the design rather than an implementation detail. A downloaded subtitle lands in `cacheDir` under a name derived from the *server's* file name alone (`cacheFileName`), so every film whose subtitle is called `English.srt` resolves to one path — and `pruneCache` keeps only the newest few files anyway. A remembered pointer there is not merely impermanent, it is capable of silently attaching a **different film's cues**, and no existence check can tell those two apart. A picked document is held instead by a persistable grant, which dies when the user moves, renames or deletes their own file. Copying answers both with one mechanism, and it is why the directory sits under `filesDir` rather than the `cacheDir` the platform may evict at any moment. The copy is bounded **while reading** at the same 5 MiB `/s/{token}` ceiling — a DocumentsProvider's SIZE column is a claim, and that route already refuses to trust it — and **in time** at the same 20 s that route allows for reading the same pick, since a SAF document can be backed by a cloud provider whose read blocks for minutes. The blocking read cannot be interrupted, so that clock bounds the caller and not the thread; what actually stops a stalled provider from taking the feature down with it is that the copy runs **outside** the store's mutation lock. It is written through a `.part` sibling carrying the attempt's own ticket — two picks for one film can now be reading at once, and a shared temp name would have them writing into each other's bytes — and that sibling is moved into place with one `rename(2)` rather than written straight at the target, so a read that fails halfway leaves the previous memory intact rather than truncating it. The record is made durable **before** that move and taken back out again if the move fails, because the move is what destroys the previous copy: persisting afterwards would mean a write that exhausted its three attempts had already deleted the old bytes and left the old record naming a file no longer on disk. Order between two gestures for one film is kept by that same ticket rather than by waiting — a mutation that reaches the lock behind a newer one for the same film abandons itself — so an attach whose read took a minute cannot write its record back over the detach the viewer made while waiting for it.

The copy is for memory only. `selectSubtitle` hands the original URI down the serving path untouched and only a *recalled* selection ever points at Flick's own file: the working path carries a 4K direct-play and reads a source the picker or OpenSubtitles already proved readable, and putting this feature's IO in front of it would risk the one thing the app exists to do for the sake of a convenience. Records are `extension|displayName|language|sizeBytes|updatedAtEpochMs` with each field percent-encoded through `java.net.URLEncoder`, rather than the `:`-joined pair the other two stores use — those encode two integers, this one encodes a display name that may contain any character a provider or OpenSubtitles chose, the delimiter included. There is deliberately **no path in a record**: the copy's location is derived from the film's identity, so a record cannot name a file this feature never wrote. `/s/{token}` serves whatever the selection points at, and a stored path is the one field that could ever have aimed it at this app's own prefs. Reads are **validated rather than repaired**, exactly as the nudge's are: the label and the tag must be what `normalizedLabel`/`languageTag` would themselves produce, the extension must be one of the four Media3 can sideload, the size must be inside the route's ceiling, and anything else reads as no memory at all.

Two bounds, because a count alone does not bound a store of *files*: the same 100 records the other two keep, and a 24 MiB total, evicting oldest-attached first until both fit. `MaxSubtitleBytes` lets one copy weigh 5 MiB, so a count-only rule has a 500 MB ceiling on somebody's phone; an ordinary subtitle is 40–150 KB, so a hundred remembered films is nearer 10 MB and never meets the byte budget at all — it exists for the pathological store, a library of styled `.ass` files, where the count is what stops binding first. An eviction removes the record **first** and the file second: an orphaned file is harmless and gets swept, while a record naming a file that is gone is a broken recall. A one-shot orphan sweep runs on IO once per process from the store's own init, after its first read, deleting everything in the directory no live record names — which is what makes the directory self-healing after a failed delete, an interrupted copy, or the corruption handler replacing the records with nothing. It skips files at least as new as its own start, so a pick made while it runs cannot lose the copy still being written.

The recall happens in two places, because one of them cannot see every cast. `openDetail` covers browsing, and it is the one with time to spare: the copy is proven on disk while the user is still reading the sheet. It deliberately does nothing while a cast is live, since that cast owns the served selection — which leaves the ordinary way of switching films (cast one, open Library, open the next, press Flick) reaching `startCast` with a memory nobody read. So `startCast` recalls too, and only when the film it is casting carries no live selection of its own. It resolves that **before** `CastServerService.start`, so a remembered subtitle rides the first `loadMedia` rather than arriving as a retarget the TV pays for with a re-buffer; the IO it adds to the startup path is a stat and a length on an app-private file, not the provider round-trip the no-IO rule exists to keep out of it. Both read the record from the StateFlow **without waiting**, for the nudge's reason, and both publish only if the film is still the one in hand, the cast has not been superseded, and nothing else has attached a subtitle in the meantime. Detaching one through `clearSubtitle` forgets it, which is the direct analogue of in-sync being stored as the *absence* of a record: a viewer who takes the subtitle off is saying do not bring it back. `openDetail` and `startCast` clear the selection by direct assignment rather than through `clearSubtitle`, which is exactly why browsing to another film erases nothing. Both the store and the directory are excluded from cloud backup and device transfer — the keys name MediaStore revisions that exist only on this phone, and the directory holds verbatim copies of the user's own subtitle files.

**Detail says so when a film is carrying one.** The recall happens on that screen, and the only other surface that names a selection is the subtitles sheet — reachable from Now Playing alone — so a remembered subtitle attached in silence and was flicked to the TV without the viewer ever being shown it, while the resume checkpoint on the same page announces itself under the flick pad. The row sits with the file's own facts, names the language when the record carries one and the file's own name when it does not, and is drawn only when `subtitleOwnerKey` matches the film the sheet is showing. That key is the identity of the film the selection belongs to, published from the same assignment that sets the owner so the two cannot drift; a live cast owns the selection, so browsing the library mid-cast is the ordinary way to reach Detail while another film's subtitle is attached, and `startCast` drops such a selection rather than send it. The row is read-only: detaching also forgets the memory behind it, and that decision stays on the sheet where attaching lives rather than becoming a destructive control on a page whose one action starts a cast. The file name is shown on the device and, like the URI, is never logged.


**The TV can search and attach too, through the phone.** `GET /o/{token}/search` and `POST /o/{token}/fetch` ([contract](design/tv-subtitle-search.md)) are answered by `net/TvSubtitleSearch.kt`'s `TvSubtitleBroker`, which `CastCoordinator` owns and `CastServerService` hands to `MediaHttpServer` as an `OnlineSubtitleRoutes`. It runs the sheet's own search for the cast being served: the query, year, season and episode from `VideoNames.parse` of the file name, plus the file's `MovieHash`, computed once per cast. The language comes from the TV's tag (`OpenSubtitlesSearchPolicy.resolveLanguage`). The newest search for a token wins: it cancels an older one still running (the TV hung up on it when it asked again, and Ktor CIO does not cancel a handler whose client left), whose results are then never kept and whose answer is `unavailable`. It keeps the results of the cast's last four searches, and a fetch accepts only a `fileId` among them. The download goes through the same `OpenSubtitlesClient.download`, and the file is adopted through `selectSubtitle` on main, as a tap on the sheet is, so the memory, the sheet's attached row and the TV's in-place reload follow unchanged. Adoption happens only while the request's token and file are still the coordinator's current cast; otherwise the answer is `stale`. There is one client, created on first use and closed when the cast ends. Logs carry only `tvsubs search status=… lang=… results=… ms=…` and `tvsubs fetch status=… ms=…`.

### Readable names and online search

Phone Settings › Library has a default-on **Readable names** preference. It changes presentation only: Flick never renames, moves, or rewrites a video. Every phone surface that presents a `MediaItem` title and the `title` sent to the TV on a new or subtitle-triggered reload use the same live preference. Serving, URI identity, folder scope, sidecar matching, and filename parsing continue to use MediaStore's original display name. Turning the preference off restores that original filename for display, after unsafe control/bidirectional characters are removed; the only persisted value is the boolean choice, never a filename or parsed title.

`VideoNames` is the single pure parser for display and online search. It NFC-normalizes ordinary Unicode without ASCII folding, removes control and filename-spoofing bidi/invisible characters while retaining meaningful script joiners, and strips the final recognized video extension. A release name is a title followed by metadata, so the title ends at the first token that can only be metadata and everything after it goes, release groups no list could name included: resolution, bit depth, codec, HDR and Dolby Vision (profiles too), source, audio and channels, size, frame rate, language, streaming service, repack/proper, release group, and banners at the front (`www.site.tld -`, `[group]`, `@channel -`, `Join @channel`). One tag is enough: `Interstellar 10bit` shows `Interstellar`. Two-word tags (`Full HD`, `Dolby Atmos`, `BR Rip`, `60 fps`, `HBO Max`) are read as one once a title has begun (`Full Movie (2019)` and `Ultra HD Planet` are titles), and a bracket holding only release words (`(Hindi)`, `[English]`) goes whole, save a language before an episode (`The Killing (Danish) S01E01`). A bare frame height is a resolution only beside a frame rate (`1080 60fps`; `Room 1080 (2019)` keeps it). Words that are also title words end the title only where what follows proves they are tags: `Web` (`Charlotte's Web 1080p`; only `WEB` in capitals in a title that uses both letter cases, and never before the year, is the source), `3D` and `Clean` (`Piranha 3D 1080p`; `3D Half-SBS` is the release's), a language's name (`Johnny English 1080p` keeps it; `German DL`, `English Dubbed` or capitals `GERMAN` cut it), release words (`The Rip (2026)` and `Get Real S01E01` keep theirs: a year or an episode after the word places the title's end after it, unless the word is in release capitals), and editions. Letter case is judged on the title's own words, before any tag, year or bracket, so `MADAME WEB (2024) Hindi 1080p` is an all-capitals name; an all-lowercase title is title-cased. A year is the release year when bracketed, when tags follow it, or when it ends a dot- or underscore-separated name (`Home video 2024` keeps its year as a word); a year after a connector or before another year stays in the title (`Blade Runner 2049 (2017)`, `Class of 1984`). A leading `2019 - Movie Name` gives its year from the front, unless a year or an episode comes later (`2001 - A Space Odyssey (1968)`, `1883 - Season 1 Episode 1`). Episodes are `SxxEyy` and its variants (ranges, `S01.E.01`, `S01EP01`), `NxM`, `Temporada N`, ordinal seasons, `Season N Episode M`, and anime ` - 01` (also before `END`, or before ` - Title` when a fansub group leads the name). Films that look like shows stay films: `Star Wars Episode 4 (1977)` (word-form episodes without a season need two digits and no year next), `Rocky - 2 (1979)`, `Open Season 2 1080p` (a season in words needs `Complete`, a dash or brackets around it), `Galaxy S23 4K`, and a marker that leads the name (`E3.2019`). A bare number is a title only beside a year, an episode or a tag (`1917 (2019)`). Known editions are retained with conservative expansion such as `DC` to `Director's Cut`, and only a release word or edition at the cut drops a dangling `The` (`Friends - The Complete Series`, never `Plan A`). A name spaced by hand keeps its punctuation (`Monsters, Inc. (2001)`, `Ready or Not... (2019)`, `#Alive`, `K.G.F`), though a dot joining two words is still a separator (`Kill Bill Vol.1`) and a trailing dot stays only on an abbreviation, initials or an ellipsis; dots and underscores are separators in scene names, and hashtags throughout a name (`Jawan #2023 #Hindi #720p`) are its separators. A kebab-case release name (`the-matrix-1999-1080p`) reads all its hyphens as separators, so `Spider-Man-1080p` shows `Spider Man`; every other title hyphen stays. Camera/messaging timestamps and counters, UUIDs and generated IDs are shown as they are; other names with no release structure (home videos) only have their separators read as spaces, and nothing is guessed. A name the rules throw on is shown as that fallback rather than failing the library. `VideoNamesCorpusTest` pins about 400 names (real release names from the Radarr, Sonarr, parse-torrent-name and parse-torrent-title test corpora plus every case an adversarial review found), a combination test of every title × tag style × separator × year form × letter case (about 21,000 names) that must show only the title, and 30,000 random names that must neither throw nor show nothing.

The library's own search box searches both of those spellings at once — the name on disk and the title the tile shows — because the user searches for what they were shown. A query is read as words rather than as a substring: `The.Wailing.2016.1080p.BluRay.x265-GRP.mkv` is a tile reading `The Wailing (2016)`, so typing that matched nothing while the dots the user replaced with spaces were still in the string being searched, and no contiguous run of characters reaches across the release junk between `Wailing` and `2016` either. Every word of the query must be found, in any order, anywhere inside the row's text: a half-typed `wail` narrows to `Wailing`, and with the row's word boundaries dropped and the query cut at them, a separator present on one side only cannot make two different videos — `spiderman` reaches `Spider.Man` and `spider man` reaches a file named `Spiderman`. The looser of the two rules is deliberate: in a filter box over one person's own library, failing to show a video they have is the expensive mistake and showing one extra is not, and every further word typed is an AND that tightens the query again. The cost is that a very short word narrows less than it appears to. Titles in scripts written without spaces, which nothing breaks into words at all, are searchable past their opening character for the same reason. The parsed title is indexed beside the raw name, so an `S1E2` on disk answers the `S01E02` on the tile and the release details the tile hides stay searchable. Words are folded by `media/FoldedText.kt` — case with `Locale.ROOT`, NFKD compatibility forms, Latin diacritics and the stroked letters, every non-Latin mark kept — which is one routine shared with the subtitle matcher rather than two that could answer differently about the same film. A query with no words in it returns the scoped list instance itself, and the fold of every name is computed once per library rather than once per keystroke, because Unicode normalization and a filename parse for every row on every character typed is a phone dropping frames under its own typing.

The grid is dealt in one of five orders — **Recently added**, **Name (A–Z)**, **Name (Z–A)**, **Longest first**, **Shortest first**. A direction is offered where both of them are a question somebody asks of their own films: the title being looked for sits at the end of the alphabet as often as at the start, and the clip is found by being brief exactly as the feature is found by being long. Newest-first is the one cell with no reverse, because nobody opens their library looking for the thing they have had longest, and how large a file is has no cell at all — that is a fact about storage rather than about films, and **Largest first** was removed rather than kept for symmetry. A stored `LARGEST` from before that removal names an order no build offers, so it falls back to the default like any unrecognized record. Recently added is the default and is what MediaStore already hands the library over in; `DATE_ADDED` is now read as a column rather than only sorted on, so the order survives a re-deal into another and back. The choice is persisted in the library preference file beside the folder scope and read at construction, so the first grid a launch paints is already the one the user chose rather than one that visibly re-deals itself. Sorting is applied by the grid and **after** the search filter, never before it: filtering preserves the order it was handed, so the two compose either way round, but sorting the scoped list first would hand the search index a new list on every change of order — and rebuilding that index refolds every name in the library on the frame a menu is dismissing over it. Ties keep the places the library arrived in, because the sort is stable and what it is stable about is MediaStore's newest-first cursor; a withheld measurement sorts last under every order that reads one, since MediaStore reports a `0` duration for a file it never managed to scan and the bottom of the grid is where a row nothing is known about belongs. Descending orders get that free, because a `0` is already the smallest number there is. **Shortest first** does not, and is the one order that has to buy it: read ascending, an unscanned row would open the grid claiming to be the briefest film in the library, so a withheld duration is weighed as `Long.MAX_VALUE` instead — every silence takes the same key, which leaves those rows in the order the library arrived in rather than inventing one among rows there is nothing to tell apart. The two name orders are one comparator with its arguments swapped, and both are checked over the exhaustive short-name set, because `sortedWith` is TimSort and it throws mid-merge on a self-contradicting comparator once a list reaches 32 — an ordinary number of films. Alphabetical order sorts on the folded parsed title rather than the name on disk, so `[Group] The Wailing.mkv` files under W in a list where nothing on screen says G, and `Amelie` and `Amélie` land together; digit runs inside a name are weighed as magnitudes, so `Episode 2` precedes `Episode 10` and leading zeros are not a difference, and nothing is parsed into a number so a forty-digit hash in a filename is compared rather than overflowed. That fold is paid only by a phone that actually chooses a name order, once per library rather than once per visit, and is held above the route switch for the same measured reason the search index is. Which orders need it is a property on the order itself rather than a comparison against one of them at the folding site: with two name orders, such a comparison would silently hand Z–A an empty title map, tie every row, and deal the grid in library order without failing anywhere.

The control is a 64×48 dp pill immediately left of the 48 dp search target, carrying the current order's glyph at 15 dp in front of the sort mark at 20 dp and no words at all — the folder chip already spends most of that row, and what two glyphs cannot carry the menu and the spoken label do. It reads *[what][which way]*: a clock, a letter or an hourglass for the quantity being ordered, then three equal bars under an arrow pointing the way the grid runs. The bars used to descend in length and to be the whole mark, on the rule that direction must be stated exactly once and the glyph beside them already named the order. Two name orders and two duration orders ended that — A–Z and Z–A wear the same letter, longest and shortest the same hourglass — so the arrow now states the direction and the bars were levelled precisely so they cannot make a second claim about it and disagree. The arrow rather than a mirrored staircase because it is what survives being glanced at: rendered side by side at 20 dp on both palettes, mirrored staircases differ only in where their mass sits, and that is the first difference to go. The direction is read off the order's own `ascending` property, declared beside the comparator that implements it, so the arrow on the pill and the grid behind it cannot disagree — a test sorts under every order and checks the direction each one claims is the direction it ran in. The menu shows the type glyph only and lets the words carry the direction, which puts the same mark against both halves of a pair and shows at a glance that they are one question asked from opposite ends. It has no chevron: the sort mark is itself the affordance, and a third glyph in 64 dp is what would make the control read as furniture. The folder chip's width cap now leaves both controls and a gap on each side of them, which is what keeps a long folder name from being drawn over them. When search takes the row the control fades and draws down in place rather than travelling, because the field arriving over it is opaque and this row already spends its one flourish on the search target changing seats; while it is leaving it is neither tappable nor reachable by a screen reader, and any menu it had open goes with it.

OpenSubtitles search parses the original filename independently of the display toggle, while the subtitles-sheet header uses the current display preference. The complete online pane is keyed by the content URI: changing the cast item disposes its client and coroutine scope, cancels in-flight hash/search/download work, and reconstructs query, numeric fields, English language selection, results, quota and errors for the new media identity. Editing any search field cancels the active search, clears its feedback, and increments a generation guard so even a late response cannot populate a newer set of inputs.

The title remains editable, and parsed year (1870–2099), season (1–99), and episode (1–999) are editable, bounded structured parameters. Search language is a non-persisted selector backed by the complete static catalog from OpenSubtitles' `/infos/languages` endpoint; English (`en`) is the default, current regional codes such as `pt-br`, `pt-pt`, `zh-cn`, and `zh-tw` are sent verbatim, and every hash or text request carries the selected language rather than silently broadening to all languages. Search text is NFC-normalized, whitespace-collapsed, and stripped of control/spoofing marks while preserving punctuation, diacritics, and meaningful script joiners. OpenSubtitles' three-code-point minimum is enforced before the wire; a shorter title can still run a hash-only search when a fingerprint exists. Invalid numeric fields disable Search and are never sent.

The movie fingerprint remains the first request. It exists only when Flick has both a valid hash and the positive size used to calculate it; `moviehash_match=only` keeps this first pass exact. The hash and size are one immutable value: descriptor `statSize` wins, MediaStore size is only a fallback, and the search cannot pair a hash with a stale hint or send a hash without `moviebytesize`. A renamed or imperfectly parsed title is deliberately **not** attached to that request, so text can never filter out an exact-file match. An exact answer is authoritative and skips the weaker text request; an empty answer falls back to the normalized text query. The fallback adds `type=episode` only when both season and episode are valid — a year alone does not prove that a file is a movie — then merges and deduplicates with hash results first. An episode request omits year: the year in `Doctor.Who.2005.S14E01` identifies the series incarnation, while OpenSubtitles' `year` filter means the episode's air year and would exclude the correct S14 result. Text results are then judged on *which work they are about*, because OpenSubtitles' own guidance is that `query` is error-prone and that an id — the one thing a phone holding nothing but a filename lacks — should be sent in its place. `feature_details` already carries the answer and was previously discarded: the catalogue title, the decorated `movie_name`, an episode's `parent_title`, the feature type and the year. `OpenSubtitlesMatchPolicy` (`net/OpenSubtitlesMatchPolicy.kt`) compares the normalized query against those names with case, accents, compatibility forms, punctuation, joiners and a leading article folded away, while keeping every non-Latin mark, because an Indic vowel sign or virama is a letter of its title rather than decoration on it. Three foldings exist because release names and catalogue entries disagree three specific ways: words are also compared with every boundary between them removed, since a scene name drops the apostrophe of `Ocean's Eleven` and keeps the hyphen of `Spider-Man` that the catalogue may not; roman numerals fold to arabic, since `Rocky.2` and `Rocky II` are one film; and the Latin letters carrying their mark inside the glyph (`ø ł đ ð ħ ŧ ı ß æ œ þ`), which no decomposition separates, fold explicitly. A parent title answers only an episode query: comparing a series name against a film's filename is exactly how a long-running series' download counts buried the 2008 film that shares its name. Agreement on the work outranks agreement on the kind of work, which outranks year/season/episode agreement, which outranks every quality signal — and `type=movie` is still never sent, so the film-versus-episode preference stays a ranking decision that cannot filter a badly named episode off the wire. A text result naming a different work is dropped, but **only beside a positive identification** — a result that actually agrees, never one that merely failed to conflict. A row naming no feature at all, or sharing only a leading word, is evidence of nothing: gating on those would delete `Rambo.2`, filed as `Rambo: First Blood Part II`, in favour of the 2008 `Rambo`. Whole classes of title disagree innocently — transliterations, original-language names, numbering conventions — and losing a search to one would be a worse failure than the one being fixed. Exact-file results do not second-guess their stronger hash with fallible catalog metadata, and are never judged on a title that may be a rename. Each class then prefers complete subtitles, human translations and trusted sources before using rating, votes and downloads to finish otherwise equal ties. Missing feature metadata is neutral and an explicit conflict ranks last. A page is parsed past the thirty-row cap and ranked before it is cut, so a fuzzy answer that leads with the wrong work can no longer push the right one off the end. Rows state the work each subtitle is filed under alongside the exact-file, trusted, AI/machine, foreign-only, SDH, feature, rating and download signals, instead of hiding why one result ranks above another. The request normalizer still sorts parameters by name, lower-cases with `Locale.ROOT`, and leaves spaces for the caller's canonical `+` encoding. Opaque generated/camera/messaging IDs and names made only of technical tags do not auto-fill a low-signal text title, but their file hash may still search them. No search is sent until the user presses Search: the exact pass sends selected language plus the optional atomic hash/positive size, while the fallback sends only the normalized parsed title, valid non-episode year or season/episode, inferred episode type and selected language. A raw filename or path never leaves the device.

### Synopsis on the detail page

The detail page asks one more question of the internet than the library does (two for an episode: its show's details and its season), and asks only when that page opens — never per library tile. It is gated on the same Film art setting that governs TMDB posters (it is the user's word on whether titles leave the phone at all) and on the TMDB build key; with no key nothing is requested and nothing is drawn in its place.

**TMDB details** (`net/FilmDetailsStore.kt`, parsing in `media/FilmDetailsPolicy.kt`): by the TMDB id the film's art was matched to, so the synopsis is that very film's — two films of one name (a remake, a re-release) can swap places in TMDB's popularity order between two searches. The art cache records that id as a fifth field (`<poster>|<backdrop>|<logo>|<epoch ms>|<id>`); the four-field entries written before it still read, with no id, and only then does the details lookup run its own search with the poster's query and match rule (`FilmPosterPolicy.queryFor` / `searchUrl` / `pickMatch`, so only a name the parser judged a title is ever sent). Then one `GET /3/{movie|tv}/{id}`. Kept: overview, tagline and year — what the intertitle shows, nothing more. Cached in `flick_film_details` as a versioned JSON entry (format 2; the version is in the key, so format-1 entries with credits are simply never read again) keyed by query and id: a hit for 90 days, a miss for a week, a failure — including any request after the key was refused — never written and backed off for two minutes in-process. A stale hit is still shown while a refresh is asked for.
Settings → Film posters says the synopsis comes from TMDB too.

**An episode's own premise** (`ui/FilmDetailsState.kt` `rememberEpisodeLookup`, card text in `media/SynopsisContent.kt`): a file whose name carries a season and episode (`Show (2022) - S02E01`) reads that episode, not its show. The season is asked of the show the art was matched to, by id — `GET /3/tv/{id}/season/{n}`, through `TvSeasons`, the same store, cache (`flick_tv_seasons`, a week, newest 50 seasons, a failure backed off ten minutes) and parse the TV's library uses, so opening one episode on either surface makes the whole season known to both, offline too. Only the TMDB id and the season number go out; the title went out once, in the art's search. Kept per episode: number, name, overview, still. The card puts "Season 2 · Episode 1" where a film's year goes, keeps the show's name as its title (it is the show's poster on the strip), sets the episode's name beneath it and reads the episode's own overview without the show's tagline. TMDB's stand-ins for an unnamed episode ("Episode 4"; "TBA") and a pilot named after its show are not shown as names. An episode TMDB has no overview for — too new, untranslated, or numbered differently from the file — falls back to the show's overview and tagline under the same lines, headed "About the show" so it is not read as the episode's. When the show is already known as the page opens (its art cached, as it is for any tile that drew it), the story waits for the season: a stored one, however old, answers at once (and is asked again behind it); with nothing stored it waits at most 2.5 s for TMDB before offering the show's premise, and an answer that lands later still takes its place.

None of these stores logs a title, a URL or a key: a failure logs its own status or the exception's class name only, because an exception's message can carry the URL and the URL carries both.

The page shows them in two places. Under the heading — TMDB's logo, else the **simplified** name whatever the Readable names setting says, since that heading stands in for a logo — the chips are two rows: the file's resolution, range and size, then its running time alone (the em dash when unscanned). All four are read off the file, so they are there from the first frame and nothing that arrives later — art, synopsis — changes the identity block's height or moves the poster sized beneath it. The old meta line (duration · MediaStore folder name) is gone: the folder is usually a raw release name and was the page's noisiest line. The synopsis itself is drawn in by pushing the poster left, as a silent-film intertitle in the poster's own colours: the poster flies onto a film strip of itself down the leading edge and a title card, framed and lit in the poster's brightest colour over a once-blurred copy of the poster, fades up beside it. The colours are read once per poster off the main thread from the decode the page already holds (`ui/IntertitleArt.kt`, palette in `ui/components/PosterPalette.kt`, JVM-tested against the prototype). Numbers and gesture rules in `docs/flick-hyperspace-phone.md` §1a.

The service uses `WIFI_MODE_FULL_HIGH_PERF` and a partial wake lock while it owns the source. The wake lock is not reference-counted, so every acquire replaces its pending timed release. It is taken for two hours and renewed every hour (`WakeLockCeiling`) for as long as the serving generation owns the locks **and a video byte has been served within the last four hours**, the cast's start counting as one: a film or a marathon that keeps serving keeps its CPU lock however long it runs, where the single six-hour acquire it replaces lapsed silently under a cast that outlived it, and a cast that never settles stops being renewed and loses the lock at most about six hours after its last served byte — the old ceiling, measured from the last byte rather than from the start. That ceiling is not the usual way out: a cast settled in pause lets both locks go after fifteen minutes and takes them back on the first sign it is needed (see [A paused cast lets the phone sleep](#a-paused-cast-lets-the-phone-sleep)); what `WakeLockCeiling` still bounds is a finished film, which never rests, and a feed gone quiet, which is not evidence of a pause. A finished film does not wait for the ceiling either: its cast ends once the TV has reported it ended for ten unbroken minutes, which releases the lock with the service (see [A finished film ends its cast](#a-finished-film-ends-its-cast)). Bytes served after a lapse re-acquire the lock for the generation that still owns it (the 1 Hz sampler is what notices them), and nothing is acquired for a generation that has released. Its foreground notification is the phone's media notification — see [The phone's media notification](#the-phones-media-notification) — and every intent it carries is unique and immutable per `castId`. Latest-start/resource ownership gates prevent delayed A startup/failure/stop from publishing, releasing, or stopping B. `START_NOT_STICKY` and unknown intents never reconstruct a cast.

## Control port selection

The control port is durable, persisted, and has a fixed default. An ephemeral port (`0`) meant every restart bound a different number: the port printed on the pairing screen went stale before the user finished typing it, the phone's persisted `port_<host>` was dead on every resume, and cached mDNS SRV records named a closed port.

`DEFAULT_CONTROL_PORT = 47654` sits in the dynamic range and is deliberately clear of Cast's 8008/8009/8010 and of the sender's media port 8080. `ControlServer.start(host, ports)` walks the ladder in order:

1. the port persisted from the last **successful** bind;
2. `47654`;
3. `47655..47663`, on `BindException`;
4. `0` (ephemeral), as an absolute last resort so a hostile or unlucky collision on every fixed port can never make the TV undiscoverable.

The receiver persists, advertises and renders the port that **actually bound**, never the one requested, and logs which tier won (`[bind] started host=<tv-lan-ip> port=<port> tier=persisted|default|ladder|ephemeral`). A failed candidate is logged at `w` rather than swallowed — silently absorbing `BindException` is exactly what would make a fixed-port strategy fail invisibly.

`reuseAddress = true` is set on the CIO engine (`net/ControlEngine.kt`). Ktor leaves it **false**, so a same-port rebind throws `EADDRINUSE` while a prior peer socket lingers in `TIME_WAIT` — which a durable fixed port hits on every restart. The bind host remains the specific site-local IPv4 from `LanAddress.current()`, never `0.0.0.0`, and the anti-rebinding `Host` pin still compares the exact bound `host:port`.

The binding is one immutable `(engine, host, port)` tuple published only after the engine has started; a socket accepted inside that publication window waits up to two seconds for it rather than being rejected. Engine start/stop run on `Dispatchers.IO` via `startSuspend`/`stopSuspend`; the blocking `start(Boolean)`/`stop(Long, Long)` bridges would hold the caller. A stop (`stopControlEngine`) uses a zero grace period and an 800 ms timeout. Before it, a stop that revokes a live lease waits up to 250 ms (`CLOSE_HANDOFF_MS`) for the phone to answer that lease's `GOING_AWAY` close, since a zero grace cancels frames still in the engine's buffers; a `relisten` waits only for the close to be handed over. The bound covers a peer that stopped reading or never answers.

Connectivity callbacks are re-sample triggers, not rebind events. `LanBindingMonitor` reports an **address**; `onCapabilitiesChanged` fires for RSSI, link speed, validation and `NOT_SUSPENDED` on a link that never changed address, and those updates carry no address at all. A single reconciler owns bind state, is woken by the distinct address flow with a slow 10 s safety-net tick, and resolves a capability burst on an unchanged address to "do nothing".

A visibility change (screensaver, Home, a system dialog) no longer tears anything down. `ON_STOP` releases the decoder, publishes an idle frame, sends the `tv_backgrounded` terminal and closes the pairing surface, then **re-advertises with TXT `state=sleeping` while keeping the socket bound and the service registered**. `ReceiverBindingGate` only stops rebinding and advertising while backgrounded; it does not refuse `loadMedia`. A cast that still arrives is refused by the check after the probe (`tv_backgrounded`), unless the TV is armed for "Open when you cast", in which case the advertisement is `state=ready` and the cast brings Flick forward — see [Casting opens Flick on the TV](#casting-opens-flick-on-the-tv). `ON_START` re-advertises `state=ready` on the still-live port. NSD has no update primitive, so a state flip re-registers under the **same service name and the same port**; the sender must treat a same-name re-registration as an update, never as a loss.

## Launch and initial pairing

The TV QR payload is

```text
flick://pair?v=4&h=<tv-lan-ip>&p=<port>&c=<four-digit-code>
```

with exactly the parameter set `{v,h,p,c}` in any order, no user-info, no URI port, no path and no fragment. **The four-digit code IS in the QR**, as of 2026-07-28 and by the product owner's explicit decision — see `docs/design/control-channel.md` §2 for the reasoning and for what it costs. The short version: the TV already prints the code beside the QR, so line of sight always sufficed; what is new is that a browsable deep link can now hand a live code to a system scanner. The code's five-minute TTL, its validity only while the pairing surface is rendered, and the five-failure lockout are therefore load-bearing.

Because the payload carries the code, the QR is re-encoded on every code rotation rather than being emitted once. The QR is emitted only while a real binding exists (host non-blank and port in `1..65535`); there is never an `h=`/`p=` placeholder. `flick://pair?v=3` remains valid as an endpoint prefill whose code is still typed, and the bare `flick://pair?v=2` as a launch-only envelope, so neither an un-updated TV nor an un-updated phone is stranded.

**A `c=` is honoured only from Flick's own camera.** The two ingresses are not equivalent and the asymmetry is structural, not a flag: `PairLaunchParseResult.Valid` — what any externally delivered URI resolves to — has no field for a code, and `ScannedPairLaunch`, which does, is built solely by `PairLaunch.parseScanned`, whose only caller is the in-app scanner. See `docs/design/control-channel.md` §2 for the local-impostor attack this closes.

The sender's `singleTask` activity routes both `onCreate` and `onNewIntent` through one ingress on the **untrusted** parser. It copies the URI locally, clears both incoming and stored intent data synchronously, parses only the copy, and publishes an unsaved process-local event. It validates `h` with `isCanonicalIpv4`, `p` with `isCanonicalPort` and `c` as exactly four ASCII digits, treating any failure as an invalid QR — a malformed `v=4` is rejected whole rather than salvaged into a prefill. An Intent-delivered `v=4` is then **demoted to a `v=3` prefill**: host and port fill the manual form, the code is dropped in the parser, and the four digits are typed as before.

Only a payload the in-app scanner read reaches the confirmation card, where the TV is named and **only that explicit action dials** — a scan still never auto-connects. The ingress logs the scheme and host and nothing else: with `c` present, a log line that echoed the URI would be a disclosed credential, and `ScannedPairLaunch` overrides `toString` for the same reason.

Host entry accepts canonical dotted-decimal RFC1918 IPv4 only; port is canonical decimal `1..65535`; code is exactly four ASCII digits. Manual Connect uses the same full form, pre-filled with `47654` as a default only — it is never dialed blind and never overrides a QR- or NSD-supplied port. Unpaired NSD results are advisory and cannot supply a target.

The sender opens the typed endpoint and sends `negotiate(v=2,minV=2,maxV=2)` with a fresh nonce. It sends `pair` only after the exact strict `negotiated` response, so an old receiver cannot consume the code during version detection. A valid `paired` result is durable before routing away.

`PairingManager` is the receiver's sole authorization/UI source. An Open code is stable for five minutes, and it is never left valid across a surface that does not render it: closing or hiding the pairing surface drops the code in the same call, and a path that opens one — including a per-phone forget that empties the store — obliges its caller to route the screen to Pair. Four global failures retain it; failure five begins a 30-second lockout, with rounds doubling to an eight-minute maximum. The global round/deadline survives process restart; per-host state is bounded to 32 records and throttles a host for 10 seconds after three failures. Pair success atomically commits key/keyId/date/label plus the last-paired key id, consumes the code, shows 1.5 seconds of Success, then returns to Standby without exposing a replacement code.

**Record encoding.** Credentials live in one `SharedPreferences` StringSet, `pairing_records_v2`. A record is `v3|keyId|key|pairedAtMs|label` — label last, so it may still contain `|`, which label normalization does not strip. The leading `v3` is a version sentinel rather than a field count, because a count cannot tell the shapes apart: the legal v2 label `12345|home` splits into four fields whose third parses as a number, and a migration trusting the count would read a phone called "home" paired in 1970. A keyId is always 22 base64url characters, so no v2 record can begin `v3|`. Legacy `keyId|key|label` records are read in place with an **unknown** date — never a guessed one — and the UI says so rather than inventing one; they are never rewritten, so an existing pairing survives the upgrade without re-pairing. A v3 record whose date is corrupt keeps its credential and loses only the date. The set has no order, so the Settings list sorts dated records newest-first, then undated ones by label, with the key id as a final tiebreak, giving a total order that is identical on every read.

### Peer identity

The authenticated peer is read from `call.request.local.remoteAddress`, never `call.request.origin.remoteHost`.

`remoteHost` resolves `InetSocketAddress.getHostName()` — a **synchronous reverse-DNS (PTR) query** on the LAN. Most consumer and ISP routers run dnsmasq and answer PTR for DHCP clients, so on those networks it returns a hostname such as `some-phone.lan`. That value failed the private-IPv4 gate and closed every legitimate phone's socket before one protocol frame was read, with no log and no `denied` frame; it was also published as `peerIp` in `paired`/`resumeChallenge`/`resumed` and is field 8 of the resume HMAC transcript, which the sender validates as an IPv4 literal. `remoteAddress` uses `getHostString()` and never resolves. `local` is used rather than `origin` because `origin` is overridable by a `Forwarded`/`XForwardedHeaders` plugin, while `local` is always the CIO connection point derived from the accepted socket. When the socket address is null Ktor returns the literal `"unknown"`, which correctly fails the gate — fail-closed is intended.

Using a non-resolving, non-header-derived identity strengthens the posture: `remoteHost` was a resolver-controlled string feeding per-host pairing throttling and the HMAC transcript.

The receiver caps unauthenticated WebSockets at four and applies a six-second auth deadline. Malformed pre-auth input has a three-frame budget. Both sides enforce the 16 KiB decoded frame cap, unfragmented UTF-8 text/object input, duplicate/trailing-data rejection, exact fields/types/ranges, and no unknown v2 message types. Device, TV, and title labels are normalized to canonical single-line values before sending; the receiver rejects noncanonical control/format/whitespace variants rather than silently changing an authorization transcript or command.

A `denied` frame carries a coarse diagnostic reason: `{"t":"denied","v":2,"reason":"<enum>"}` over exactly `code`, `expired`, `surface`, `locked`, `busy`, `storage`, `proof`, `unknown`. Only `code` and `expired` are code-derived, so the frame stays non-enumerating — it is no oracle for guessing a key id, a device, or whether a TV has ever been paired. The sender accepts both the legacy two-key form (an un-updated receiver) and the three-key form, and maps each reason to distinct copy.

Closing/hiding the pairing surface invalidates its open generation immediately; a late pair attempt is denied with `reason=surface`. TV Settings implements confirmed **Forget all phones**: it stops/revokes the active controller, clears credentials only after the durable write succeeds, resets throttle/lockout state, and reopens visible first-run pairing.

TV Settings also lists each paired phone by name and pairing date and offers a per-phone **Forget**, likewise two-press confirmed — armed per key id, and disarmed the moment the D-pad leaves that row. `PairingManager.forget(keyId)` removes exactly one record on the same durable-write-first discipline and returns false when nothing was removed, so the UI can never report a forget that did not happen. Removing one phone deliberately does **not** open a pairing code: a code is an authorization surface, and removing one of several phones is not a request to admit a new one. Reaching zero records is the exception and takes the Forget-all path exactly, lockout reset included, so a TV cannot be left with no phones and no way to re-pair while a lockout still runs — and because that path opens a code, `ReceiverApp` closes Settings when the last phone goes, exactly as Forget all does. It has to: the surface router gives Settings priority over Pair, so leaving it open would leave a code that is valid, rotating and accepting attempts while nothing on screen renders it. With no phones there is no list left to show either, and the router then falls to `pairedCount == 0 → Pair`, which renders the code. `last_device` — what Idle renders as "Paired with …" — is recomputed whenever the forgotten phone was the one it named, promoting the newest remaining phone or clearing the name outright; a store written before v3 has no last-paired key id and falls back to matching the bare label, which clears a name when two phones share one rather than showing a wrong one. The UI is handed `PairedPhone` (keyId, label, date) and **never** the pairing key. `findKey` reads the same set, so a forgotten phone's next `resumeInit` is denied `unknown_key` — but a resume already past that point is not, which is what the challenge sweep below exists for.

TV and paired-phone renaming share one ordinary single-line Compose text field, so Android TV Gboard supplies both the on-screen keyboard and its built-in voice input; Flick requests no microphone permission and runs no speech recognizer. The editor selects the current name, uses a text keyboard with word capitalization and IME Done, and asks the TV IME for centred placement. That selection is seeded but not trusted: the TV IME collapses it to a caret at the end of the name as soon as it connects, so the first edit is instead applied as though the whole field were still selected — typing replaces the name outright and a delete clears it, after which the field is an ordinary editor and a name can be amended rather than retyped. The buttons are reachable with a remote: the editor consumes DirectionDown as a cursor move, so the field claims that key-down ahead of the editor and moves focus to Cancel, while up from either button returns to the field and left/right stay cursor movement inside the text. Input and saved names share the 80-Unicode-code-point wire ceiling, and the cap uses code-point offsets so a surrogate pair is never split — including the run recovered from that first edit. Blank canonical input cannot save; Cancel and Back do not write. A failed save is only cleared by a real text change, never by the IME session ending as the save is made. Opening the editor from Pair first closes that authorization surface, then reopens it on exit, so neither a live code nor an on-TV confirmation can be hidden under the modal. A successful TV rename updates the durable preference, the visible state, and the active NSD registration. A paired-phone save calls `PairingManager.rename`, whose record rewrite preserves key id, key, pairing date, last-device tracking, and any live authenticated session.

Forgetting the focused row also has to say where the D-pad goes, because a `LazyColumn` item that is disposed takes focus with it. The landing is the row below, the row above when it was the last, and **Device name** when there was no other phone at all — one paired phone is the common state, not an edge case, and a landing of "nowhere" leaves the remote steering a screen it cannot move on, recoverable only with Back. It is expressed as a state (`SettingsFocusReturn.Phone` / `DeviceName`) rather than as a nullable key id precisely so that fallback is reachable instead of collapsing into "nothing owed". The request is driven off the ARRIVAL of the new list rather than off the press, and repeated across frames (`landTvFocus`), because the replacement row is not attached and placed in the frame that removed the old one.

**Forgetting the connected phone.** `ControlServer.forget(keyId)` also ends that phone's live session, but only that phone's: `Connection` carries the key id it authenticated with, and the revoke is gated on it, so forgetting phone B never drops phone A off a running film. The identity test and the lease clear happen under one hold of `serverLock` and compare the connection **object**, not the key id — `active` is `@Volatile` and an idle replacement can install a different socket between any test and any separate mutation, so a single early read followed by an unconditional clear would still drop that replacement. A live cast is stopped through the player before the socket closes, because the revoke invalidates the lease and a film left decoding past that point has no owner left to stop it and no socket to report `stopped` on; a phone that is merely connected has no cast and needs only the revoke.

The order is deliberately the **inverse** of Forget-all: the durable write goes first, then the socket work. Forget-all is all-or-nothing and closes the screen, so revoking first costs nothing; per-phone forget returns a value that drives a row which stays on screen, and revoking first would let a rejected write report "nothing happened" to a user whose casting phone had in fact just been cut off. Writing first makes `false` mean nothing happened. The cost is the microseconds between the write and the revoke, in which an already authenticated socket stays authenticated — it gains no capability it did not already hold, and a cast started in that window is still caught because the lease is read after the write.

**Removing the record is not by itself enough to stop re-authentication.** `authenticate` reads the credential once, at `resumeInit`, and validates `resumeProof` against that cached copy; the store is never read again, and nothing re-checks a live connection's key id afterwards. A phone whose `resumeInit` landed before the write therefore completes its proof afterwards against a record the TV no longer has, and installs itself as the controller — for the whole `resumeInit → resumeProof` round trip, up to the six-second auth deadline, and deterministically for a hostile paired phone, which may keep spare half-finished handshakes open within the four-connection pre-auth cap and complete one after each Forget. So each forget marks the handshakes instead: a `resumeInit` registers a `@Volatile` ticket for the key id it claims **before** `findKey` is called, `ControlServer.forget` sweeps that registry **after** the durable write and **before** it reads the lease, and the lease install reads the ticket under `serverLock`. The four orderings are exhaustive — a handshake already registered is marked; one registered after the sweep reads a store the write has already changed; one that installs in between is found by the lease read; and the `pair` path carries no ticket at all, so a record `attemptPair` has just committed still installs. Forget-all runs the same sweep after its clear, and re-reads the lease behind it, because a durable commit is not instantaneous.

The sweep touches no lock, and that is a requirement rather than an optimization: `ControlServer.forget` acquires the `PairingManager` monitor and then `serverLock`, so re-reading `PairingManager` from inside the install block — the obvious fix — would acquire `serverLock` → manager monitor and give the control server an AB-BA deadlock. A refused install answers `denied reason=proof`, which is what the phone's next connection would get from the missing record anyway, so the frame enumerates nothing new; `busy` is deliberately not reused, because `busy` is an invitation to retry.

## Resume, discovery, and persistence

The receiver persists a random non-secret `tvId` and advertises `_flick._tcp.` with actual port plus TXT `v=2`, `id`, model, and state. The sender treats all resolved values as candidates. It tries the last mutually verified endpoint first, then at most three same-`tvId` candidates in deterministic host/port order.

Resume uses fresh 128-bit client/server nonces and HmacSHA256 over the frozen versioned, role-separated, length-prefixed transcript. The receiver consumes one challenge and compares the client proof in constant time. The sender verifies the server proof before marking the socket authenticated or committing endpoint/name changes. The 256-bit pairing key is transmitted only by initial `paired`, never by resume.

Renaming the TV on the TV re-registers its `_flick._tcp.` service under the new name, and that advertisement is the only cue the phone gets: the control wire carries no name change and is frozen, and its session is not dropped when the phone is backgrounded, so nothing re-proves an idle link on its own. The phone therefore treats a resolved record whose `id` matches the stored pairing but whose service name differs from the name it is showing as a **trigger only** — it re-runs the ordinary authenticated resume and takes the name from the signed transcript. mDNS is unauthenticated, so the advertised name is never shown, never persisted, and never leaves `TvNameRefreshGate`. The refresh dials the last mutually verified endpoint alone rather than the candidate sweep, so an advertiser claiming the paired `id` cannot redirect it; it runs only with no cast live, none queued and no pairing in flight; it is silent on every failure (no `needsRepair`, no error face, no route change); and it refuses to re-act on the hint it acted on last, under a per-process budget, whatever the resume that followed returned. One remembered hint rather than all of them is deliberate: a repeat is the loop — a resume may fail, or succeed and still answer a name the advertisement disagrees with — while a rename back to a name seen earlier is ordinary and still owed its refresh.

An unauthenticated denial cannot erase key bytes. If all bounded candidates fail authentication/protocol verification, the record is marked `needsRepair` and automatic retry is suppressed; transport-only failure retains it for explicit retry. Replacing a v2 key tombstones the superseded key ID.

Legacy v1 host records are handled conservatively. The sender can identify a canonical stored host and derive the deterministic non-secret legacy key ID locally, but it sends no legacy key or proof and performs no automatic challenge migration because the receiver has no safe legacy TV-ID lookup. The user re-pairs with current TV-displayed values. Only a successful visible v2 pair at the exact stored host writes the migration marker and retires that legacy record; a changed host always requires visible re-pairing and leaves no proof spray across discovery candidates.

After either initial pairing or resume, the sender waits 250 ms for the receiver's immediate `busy(active_cast)` disposition. A busy result after a successful initial pair is represented internally as `PairedBusy` so the newly issued key/endpoint is durably preserved before the user sees the busy failure. Accepted residual P2: v2 has no positive `available` frame, so silence after 250 ms is treated as available. A late busy can cause brief sender UI/foreground-service churn, but receiver ownership is decided independently under its mutex and the second phone cannot take the cast. A future protocol revision may add an explicit `available|busy` result.

NSD failures clear listener state and schedule one bounded retry with the error code logged; stop cancels it. On TV, connectivity callbacks re-sample the address and the reconciler tears down control/cast/NSD only when the site-local IPv4 is actually **lost or different**, then binds and advertises a fresh endpoint while foregrounded. An unchanged address produces no rebind, whatever the callback said.

## Cast ownership and sender startup

`FlickApplication` owns one main-immediate application scope and one `CastCoordinator`. Activities/Composables observe its flows and forward events; they do not own the cast/control socket. One pairing-attempt generation and one cast job prevent stale completions from committing.

Each Flick action creates a random 128-bit `castId` and:

1. Uses an authenticated v2 socket, resuming the saved pairing first if necessary.
2. Confirms receiver-observed `peerIp` is still owned by an up, non-loopback phone interface.
3. Requires a `content:` item with positive known size; starts the source service for that cast and waits up to nine seconds for matching RUNNING/ERROR.
4. Registers `loadAccepted`/`loadReady` waiters, sends `loadMedia`, waits up to ten seconds for acceptance (`CastStartupPolicy.ACCEPT_TIMEOUT_MS`), then up to 18 more seconds for first-frame readiness (`FIRST_FRAME_TIMEOUT_MS`).
5. Enters Now Playing only when the matching current-generation `loadReady` arrives.

**A stalled TV is waited for, then re-dialed once, before it is shown as a failure.** The acceptance budget used to be two seconds, and a real Streamer missed it with nothing wrong but load: booted four minutes earlier, load average ~8 on four cores, and the platform freezing and full-compacting another app's process in the very second the load arrived. It answered the pre-cast ping in 23 ms, returned nothing at all to `loadMedia` inside two seconds (a healthy one finishes in ~2 ms), and the next tap nine seconds later played normally — while the phone showed "The TV didn't start in time / accepted the cast but never reached its first frame", false on both counts. Acceptance is the receiver's main thread adopting the load, which is the first thing a system-wide stall delays, so the wait is now ten seconds; the connecting screen, with Cancel under the viewer's thumb, stays up throughout. An acceptance slower than the old two seconds is logged (`[cast] accept waitedMs=…`) so the new margin can be measured.

On top of that, **one silent retry per user cast** (`CastStartupPolicy.retries`). Two failures indict the link or a momentarily stalled TV rather than the film: an accept wait that expires having heard **nothing** on the socket since the load (`ACCEPT_SILENT`), and the control socket dropping before the cast reached `Active` (`CONTROL_LOST` — a TV whose main thread misses its own adoption budget answers the load by closing the socket, which `ControlRecoveryPolicy` does not recover because `reachedActive` is false). Either one tears the attempt down behind the connecting screen (`ConnectingControl`, route unchanged, no face, no haptic) and re-runs the **same** request — same `startMs`, same `startOver` — through `flickToTv`, whose resume path dials afresh: the silent line is hung up first, and a dropped one is already gone. The budget is `startupRetries`, spent by `beginStartupRetry` and returned **only** by `beginUserCast`, so a control-recovery re-cast or a block-wait dial inherits it and a TV that fails the same way twice is shown rather than hidden behind a third dial. The retry is skipped where the resume could not run (no trusted pairing) or where the phone holds no LAN address (the no-LAN face is the honest one). Nothing the receiver reported is ever retried — every `loadFailed`/`error` code, `busy`, and every fault this phone raised about its own server or file go straight to their face — and nothing after the viewer's Cancel, Stop or next film is either, structurally: each of those clears the current cast before it touches the socket, so neither trigger can fire for it. Ordering is the recovery path's: `currentCastId` is null before any line is retired so the teardown is not read as a loss, the accept-stage re-dial runs only after the cast job's `finally` cleanup, and the dropped-socket path cancels the cast job before its cleanup.

A third reason, `LINK_RELEASED`, is the one exception to "nothing the receiver reported is ever retried", and it is narrow. When this startup released a direct link (any reason — see [A direct link the phone holds alone](#a-direct-link-the-phone-holds-alone-cleared-from-the-phone)) and then failed the way a TV that never received the film fails — the phone's own first-frame wait expiring (`startup_timeout`), or the receiver reporting `startup_timeout` or `media_unreachable` in a `loadFailed` — the release has since given the TV a path the first attempt never had, so the same request is re-run once, at once, on the line that is still alive. `sender_not_serving` is deliberately not in that set: a refusal is the TV reaching this phone, and a read past the end of a file is about the file. A fault this phone recorded about its own source for that cast cancels the retry. It spends the same `startupRetries` budget as the other two reasons, so it can never be a second retry.

The accept-stage re-dial is **held for five seconds** (`CastStartupPolicy.REDIAL_HOLD_MS`) behind the connecting screen; the dropped-socket one goes at once. A silent accept is a TV whose socket worker has not run for ten seconds, so the `loadMedia`, `stop` and close this phone sent are still queued on it; when it catches up it reads the load first and holds ownership for up to its own 4-second adoption budget before it reaches the stop, and a resume landing inside that window would be answered `busy` over this phone's own abandoned load. The hold is a pairing attempt with the film queued in `pendingCast`, exactly as the pre-cast liveness check is, so Cancel, Stop and a new film end it through `invalidatePairingAttempt`. A `busy` that still reaches the retry's dial — before its load is accepted — is shown as the original failure (`CastStartupPolicy.busyFaceCode`: `load_unanswered` or `control_disconnected`), never as "another phone is casting", and logged `[cast] startup retry met busy face=…`. Both the retry and a control recovery leave the connecting face on a cast id they have already torn down; any dial that then ends without starting a cast — Cancel or Stop mid-dial, a failed resume, `busy`, a pairing marked needs-repair — publishes `Idle` (`CastStartupPolicy.orphanedStart`), because every Flick button reads a committing state as a cast still on its way and would otherwise stay disabled until the process died.

An accept timeout that survives the retry raises `load_unanswered`, a **phone-local** code that never goes on the wire (the inbound allow-list still rejects it), with its own face: "_TV_ didn't answer in time / It was reachable a moment ago but didn't take the film. It may have been busy — try again." It is raised retryable so the face leads with **Try again**, it never marks the file, and it hangs up the silent line exactly as the old accept-stage `startup_timeout` did. `startup_timeout` is now raised locally only by the 18-second first-frame wait, where "accepted the cast but never reached its first frame" is true.

The sender keeps up to 100 device-local playback checkpoints in one Preferences DataStore. A checkpoint is keyed by a hash of the content URI and MediaStore source revision, is written only from matching Active-cast TV-confirmed state, and is coalesced to five-second position intervals with pause/cleanup flushes. Positions before 10 seconds, inside the finish zone (the last 30 seconds or the last 5 % of a known duration, whichever is longer — `PlaybackResumePolicy.inFinishZone`, the same zone that counts the item watched), or reported as ended are cleared, and a stored checkpoint already inside the zone offers no resume. Detail waits for the initial DataStore read, then names **Picks up at _time_** under the flick pad (and "Resume … from _time_" in its TalkBack action) when a checkpoint is eligible. Detail has no **Start over** action any more; `FlickController.startOver` remains but nothing calls it. Both the selected start and its item travel as one cast request through control reconnect and retry. Retrying a cast that had reached Active resumes from the latest TV-confirmed position — there only the last 30 seconds count as over (`PlaybackResumePolicy.livePosition`), so a drop during the end credits returns to them rather than to the top — clamped to the MediaStore duration the retry's own `loadMedia` carries rather than to the container duration that decided eligibility — the two disagree on a mis-scanned or VFR file, and the receiver answers `startMs > durationMs` by closing the control socket, turning a retryable failure into a dead cast. Start over retains the old checkpoint until `loadReady` proves its first frame, so a failed restart cannot destroy a valid resume point. A failed read retries on a doubling backoff capped at a minute rather than ending the flow, because a `catch` would pin the state at its fail-open empty value for the life of the process and silently retire the feature; the first failure still publishes that empty value so Detail's actions stop waiting. Every queued write is acknowledged exactly once whatever the store does — an unacknowledged write would hold the recorder's single-flight slot and stop all later checkpoints. The DataStore is excluded from backup and device transfer because its hashed identities still describe media revisions on this phone.

That eligibility rule is now **one function**, `media/ResumeProgress.kt`'s `resumePositionMs(state, fingerprint, durationMs)`, because it has two surfaces rather than one: Detail's resume note under the flick pad and the amber line the library tile draws along the bottom edge of its still. `CastCoordinator.resumePosition` delegates to it and `resumeProgress` adds exactly one further guard, so a tile that draws a line for a resume the sheet would not offer is unrepresentable rather than merely untested. **The one asymmetry is deliberate and is the whole of that guard**: a file MediaStore never measured a duration for still *offers* a resume — a checkpoint is a position and a position needs no denominator — but draws no line, because a fraction against an unknown duration would be a guess. Denying the resume instead would cost a real feature over a MediaStore quirk. The tile's line is `spark` on a white 30% track rather than a dark one, for the same reason the tile's ripple is `spark`: the poster scrim already lays 62% black under that edge, so a dark track would vanish on exactly the near-black stills it has to survive. The grid is kept off the checkpoint clock by never unwrapping the progress `State` at grid scope — `LibraryScreen` threads the `State` itself into each tile, which derives its own `ResumeProgress` under `structuralEqualityPolicy`, so a five-second checkpoint republish invalidates only the tile whose own value moved.

Detail has no send button. **Start over** and **Play on this phone** were removed with the cinematic redesign, and the full-width **Flick to _TV_** CTA after it: the flick pad (swipe the poster up) is the page's one send, in every state — with no TV connected it bounces to pairing exactly as the CTA did, and under a refusal it stays live because the refusal note invites another try. A plain tap on the poster never sends; TalkBack and switch access get the send as the pad's click action. The link advisory keeps its **Cast anyway**, which runs the same action under the same guard. Layout and numbers: `docs/flick-hyperspace-phone.md`.

Every non-ready path invalidates the cast generation, cancels waiters, best-effort sends `cancelLoad`, and sends a cast-correlated service Stop. The service clears its atomic media session and releases its socket/locks only when that generation still owns them. Retry creates a new cast ID/token, and is user initiated except for the one silent startup retry above.

Once Active, phone navigation is independent from cast ownership. The explicit downward minimize action and system Back route Now Playing to Library without sending `stop`, cancelling the cast job, or releasing the source service. Library renders a cast-backed mini-player that restores controls only while the same current `castId` remains Active. Android partial video access exposes a persistent user-triggered **Add videos** action; full MediaStore access exposes **Refresh**. Media queries are cancellation- and generation-gated so a stale result cannot republish videos after reselection or revocation.

### The phone's media notification

The foreground-service notification is a real media notification: it lands in the Android media-controls area with a working seek bar, −10s / play-pause / +10s in the collapsed row, and Stop, and it drives playback **on the TV**. This is a phone-side change only — no wire frame, no capability, no receiver code.

`CastServerService` remains the foreground service. It is deliberately **not** converted to a `MediaSessionService`: `LatestStartGate`, `GenerationResourceOwnership`, `teardownGuard` and the rule that a stale generation may never remove the notification or stop a newer cast are the most delicate code in the module, and a second lifecycle owner over the same instance would have to reproduce all of it. The service instead builds one `MediaSession` (`androidx.media3:media3-session:1.10.1`, the version the receiver already runs) over `CastRemotePlayer` and styles the notification with `MediaStyleNotificationHelper.MediaStyle`.

`CastRemotePlayer` is a `SimpleBasePlayer`, which exists for exactly this shape of app — a controller with no decoder of its own. **It re-implements no transport.** `handleSetPlayWhenReady`, `handleSeek` and `handleStop` forward to the same `PlaybackSession` the on-screen remote spends, so the coalescing of a ±10s run (see [Dragging the phone's progress bar](#dragging-the-phones-progress-bar)), the optimistic play/pause hold against stale in-flight `state` frames, and the idempotent absolute seek are single-sourced. `handleSeek` branches on the *command tag* rather than on the position: `COMMAND_SEEK_BACK`/`COMMAND_SEEK_FORWARD` (both 10 s) reach `PlaybackSession.skip(±10_000)` and therefore still join a run — five taps in the shade cost the TV at most two seeks, not five — while a scrubber landing, which has no run to join, reaches the new `PlaybackSession.seekTo`. That verb is the `beginSeek` the drag's `scrubTo`/`scrubEnd` pair already ends on, taken once instead of twice; `SeekPolicy.seekTarget` clamps it like a drag (below), stopping short of the end by the same guard, and leaves an unknown duration to the receiver rather than guessing one.

Main-confinement is structural rather than conventional: the player's application looper **is** the main looper, Media3 raises on a `Player` touched from any other thread, and the session those verbs reach is main-confined for the same reason. A notification or binder thread cannot reach `PlaybackSession`'s plain fields.

`CastTransportState` is the process-wide bridge, the same idiom as `ServerStateHolder` and `SubtitleServingState`: the coordinator publishes a `CastTransportSnapshot` and registers the verbs; the service and the player read it. Nothing reaches into `FlickApplication` from the service. The coordinator republishes **synchronously inside every verb**, because the player reads the snapshot back the instant a hook returns — a value arriving one dispatch later would hand the platform the pre-command state and flicker the play/pause button back to what it was.

What the scrubber needs is specific and all of it is supplied: `COMMAND_GET_CURRENT_MEDIA_ITEM` and `COMMAND_GET_METADATA` (without them Media3 withholds duration and metadata from the platform session, and the Android 13+ media controls draw no bar at all without a duration), a `MediaItemData` carrying `durationUs` and `isSeekable`, and `COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM`, which is what Media3 converts into `PlaybackStateCompat.ACTION_SEEK_TO` and what makes the bar draggable. The position reported is the **optimistic head**, not the TV-confirmed position, for the same reason the remote's scrub bar draws it. It is extrapolated forward only while the TV says PLAYING and no gesture is holding the head — a BUFFERING frame carries the position the player is filling *toward*, and a held head is where the user is pointing. One `State` is built per snapshot and cached: `PositionSupplier.getExtrapolating` measures from the instant it is constructed, so a fresh one per `getState()` call would restart its clock on every read and leave the scrubber frozen.

The ±10s buttons are Media3 **media-button preferences** backed by `Player.COMMAND_SEEK_BACK`/`COMMAND_SEEK_FORWARD`, not plain notification actions, because that is the only shape the Android 13+ media controls render: that surface builds its own five-slot layout out of the session's playback state, and only `PlaybackStateCompat` custom actions can fill the slots either side of play/pause. Media3 converts a player-command button in the BACK/FORWARD slot into exactly such a custom action and executes it back through `Player.seekBack`/`seekForward`, so a shade tap and a headset button land in the same hook. It also disables a button whose player command the session does not currently offer, which is what makes them disappear on their own while a cast is still connecting. The explicit notification actions (`ACTION_PLAY_PAUSE`, `ACTION_SKIP_BACK`, `ACTION_SKIP_FORWARD`, `ACTION_STOP`, all delivered as ordinary start commands like the existing Stop, and legal from the shade for the same reason it is — the service is already foreground) are the compatibility path for releases whose shade still draws a `MediaStyle` notification itself. The `castId` is in each intent's data URI as well as its extra, because `Intent.filterEquals` — what the platform keys a `PendingIntent` on — never looks at extras.

**Transport is offered only where it does something.** The gate is one predicate: the control socket is CONNECTED *and* the cast has reached `Active`. Before that the receiver has adopted no media; after a terminal there is no cast left to command. Play/pause, ±10s and the scrubber are all withheld outside it — during startup the notification reads "Connecting to *TV*" and offers Stop alone — and the same predicate is re-checked inside each verb, because a hardware media key does not consult a button. Stop is the deliberate exception: it is a local intent to the source service and tears the cast down whether or not the TV is still listening, so it is offered in every state including ENDED and ERROR. A file with no known duration keeps play/pause and ±10s and loses only the bar, since a bar over an unknown length is a fiction. `PlaybackPhase.ERROR` reports IDLE rather than a player error, which also satisfies Media3's rule that a player error is legal only in `STATE_IDLE`.

Re-posting is driven off `CastNotificationPolicy.Shape` — title, TV name, playing, status line, control set — and never off the position: `state` frames arrive up to ten times a second, and the platform advances the scrubber from the session on its own, so re-posting on each one would repaint the shade continuously for nothing. The post itself happens under `teardownGuard`, which is what already serializes the foreground notification with the generation transition, and only while `startGate` still holds a generation; a frame arriving beside a teardown therefore cannot resurrect a notification `STOP_FOREGROUND_REMOVE` has just removed. Every existing removal path is untouched. The `MediaSession` is released in `onDestroy` before its scope, because a live platform session outliving the cast is what leaves a dead transport card on the lock screen; when nothing is casting the player reports `STATE_IDLE` with an empty playlist and no available commands.

**No manifest entry is needed for media buttons, and adding one would break them.** With no manifest `ACTION_MEDIA_BUTTON` receiver and no `MediaSessionService` in the package, Media3 registers its own runtime receiver and points the session's media-button `PendingIntent` at it, so hardware and Bluetooth keys reach the session for exactly as long as the session exists — which is exactly as long as a cast does. `androidx.media3.session.MediaButtonReceiver` is the wrong tool here: it resolves a `MediaSessionService`/`MediaLibraryService` and finds none.

The channel stays `IMPORTANCE_LOW`. The media-controls surface keys on a `MediaStyle` notification carrying a platform session token, never on importance, so raising it would buy the transport nothing and cost an ongoing, silent-by-nature row a sound and heads-up eligibility — and the platform keeps the user's own setting for a channel that already exists, so the change would only ever reach fresh installs. The category becomes `CATEGORY_TRANSPORT`, and visibility `VISIBILITY_PUBLIC` so the controls work from the lock screen. Runtime `POST_NOTIFICATIONS` was already requested at first composition in `MainActivity`, so the notification is visible on API 33+; a refusal costs the notification and never the cast.

**The artwork is the film, and the card's colour comes with it.** A `MediaStyle` notification carrying a session is not drawn as a notification at all — SystemUI lifts it into the media panel, and `MediaControlPanel.bindArtworkAndColors` builds that panel's entire palette from the artwork bitmap via `WallpaperColors.fromBitmap` and Monet's `ColorScheme`: the card's gradient, the transport and progress tints, the text, even the app-icon tint. The notification's own `color` is read nowhere in that path. The still used to be matted on a 448×448 `Spark` square for exactly that reason — the only way to make the panel come out amber was to make the picture amber. **That mat is gone, deliberately.** The card is now painted out of the film, which is the trade taken in exchange for showing the frame at its own aspect ratio instead of shrunk into a ground. `setColorized` is still not set — it buys nothing on a surface that does not draw the notification row, and would paint the session-less fallback row solid amber, which the palette forbids — and `setColor(Spark)` stays, where it still tints the small icon on that fallback path.

`artworkCrop` in `CastArtworkCrop.kt` is the whole geometry, and it is pure arithmetic so the rule is unit-tested without a device. A still keeps its own shape between two aspect bounds and is centre-cropped past them: wider than **16:9** is trimmed to 16:9, taller than **4:3** is trimmed to 4:3, and everything between passes untouched. The band is therefore **landscape end to end** — nothing this composes is ever taller than it is wide. Both bounds exist because every surface that draws this bitmap fills a slot with it and crops the overflow, and none of them can be told not to: the scale type is hard-coded `centerCrop` in the platform's own layouts, and nothing between here and the screen crops to a shape on the app's behalf — `Icon.scaleDownIfNecessary`, `SizeLimitedBitmapLoader` and `MediaMetadata.Builder.scaleBitmap` all scale *uniformly* and never crop. The slots run from square (a notification's right-hand icon at `notification_right_icon_size`, a car head unit) to roughly 2:1 (the shade's media card, `match_parent` by 184dp expanded): pixels outside that band are spent on rows and columns nothing displays, out of a fixed budget, so the waste comes out of the resolution of the part that is seen. Scope (2.39:1) gives up a quarter of its width and a flat 1.85:1 frame 4%. **The tall bound was 3:4 and is now 4:3**, which is the one change with a visible consequence: what a frame keeps of its own height in that ~2:1 card is its aspect over 2, so a 3:4 still showed **37%** of itself where a 4:3 one shows **67%** — the old bound was buying rows the only surface with any size to it always discarded, and leaving the viewer a sliver through the middle of their own clip. It costs the tallest case the most: a 9:16 phone clip now keeps 42% of its height, rows that were being carried rather than seen. The **size** is no longer constant, but the **cost** is: every shape is scaled to fit 448×448 worth of pixels (200,704 px, 802,816 bytes at ARGB_8888) and never upscaled, which is at most what the old square cost and leaves at least 240 KiB of the ~1 MiB Binder ceiling for the rest of the notification. That still matters because the bitmap is parcelled to SystemUI twice — once as the large icon and once in the session metadata, where `LegacyConversions` puts it into `METADATA_KEY_ALBUM_ART` and it outranks the large icon. 16:9 spends the budget as 597×336 and 4:3 — now the most expensive shape there is, since a square still is cropped to the tall bound before it is scaled — as 517×388. Nothing reaches the full 448×448 any more, so the Binder margin only grew. Both shapes outside the band land *inside* the budget rather than on it, because the crop takes them below it and nothing here is ever scaled up to spend one: 2.39:1 arrives as 476×268 and 9:16 as 360×270. The still is decoded into a 640 px square box first — square so the long edge is the bound whichever way the film was shot, and larger than any edge finally drawn because the crop only ever removes pixels. Rounding the scaled edges can carry a pair past the budget, so the long edge gives one back until it fits; `CastArtworkSizeTest` reads the byte cost off the production geometry for every named shape and sweeps 58,400 more.

A Media3 session the device refuses to create costs the transport and never the cast: the service falls back to the plain ongoing notification and the serving socket behind it is unaffected. `CastNotificationPolicy` holds every decision above as pure JVM code and is unit-tested without a device, alongside `SeekPolicy.seekTarget`.

### Dragging the phone's progress bar

A drag is a run of ordinary `seek` frames (at most one per 50 ms) and ends with an ordinary `play` or `pause`; nothing about it is in the wire grammar or the capability list (see [control-channel.md](design/control-channel.md) §4).

**Phone.** A touch within 24 dp of the drawn thumb is a grab: it sends nothing until the finger has travelled `touchSlop` sideways, and a grab that lifts before that sends no seek at all. Past the slop `ScrubGrab` maps x piecewise-linearly from the point the slop was crossed, stretching each side to its own bar end, so there is no jump at the anchor and both ends stay reachable even from a thumb grabbed off-centre near the end. A touch away from the thumb keeps tap-to-seek. The 48 dp hit row carries `systemGestureExclusion()`, because it spans nearly the screen width and a drag begun near either end of the film otherwise started inside the gesture-navigation Back zone. Drag targets and notification-scrubber landings stop `SeekPolicy.scrubEndGuardMs` short of the end — `min(10 s, 5 % of the duration)`, never under the receiver's own 1 s end clamp — because an overshoot used to seek to the duration itself, so the TV played one second, reported ENDED, showed "Finished" and the phone dropped the resume point. The ±10s buttons are unguarded. Haptics follow the bar's 36 notches (`SeekPolicy.SCRUB_DETENTS`, shared with the ripple) instead of every 10 s of film, which was ~720 ticks across a two-hour bar; `ScrubFeel` drops a tick that comes within 45 ms of the last cue rather than replaying it, and plays `HapticCue.EDGE` once when the target arrives at either end.

**Release.** `SeekPolicy.scrubRelease` decides what letting go owes. Nothing (no seek, no marker, no snap) when no seek left during the gesture and the head is still where it was grabbed, unless the touch cancelled a ±10s run whose seek had not left yet, which is still owed. Otherwise the final `seek`, left out when it would repeat the last one sent, then the end-of-drag marker. The head waits for the TV to report the landing only if a seek just left: a release that repeats a seek sent `RELEASE_FRESH_MS` (1 s) or more ago follows the TV instead, because a held tap-to-seek has the TV playing on from that point and waiting for it would freeze the head for the 12 s seek deadline. The marker restates `PlaybackSession.intendsPlaying`, not `PlaybackUiState.playing`: the TV reports `playing = isPlaying`, which is false while buffering, so restating that would end a drag begun during a rebuffer by pausing the film. `intendsPlaying` moves on `loadMedia`, `togglePlayPause` and `clear()`, and otherwise on a TV frame with no play/pause pending: PLAYING → true, PAUSED → false, any other phase leaves it. The TV's phase follows `playWhenReady`, never the scrubbing hold, so a pause pressed on the TV remote mid-drag is kept. The marker is not a viewer command: it touches neither the optimistic `playing` value nor the play-pending hold and emits no confirm haptic. A gesture that ends after the cast was cleared sends nothing, since a frame without a `castId` is malformed and the receiver closes the socket on it.

**±10s runs (phone).** A run of ±10s taps is one intent: the head and timecode move on every tap, and the run ends `SeekPolicy.QUIET_WINDOW_MS` (350 ms) after the last tap (`SkipBurstTimer`). A run that opens **backward** sends nothing until then and commits one absolute seek, because −10 s falls outside the TV's few seconds of back buffer and every seek there is a refill. A run that opens **forward** sends its first tap's seek at once (`SkipRun`, the leading edge), because +10 s lands inside the forward buffer, where there is no refill to hide the wait behind; the taps after it coalesce into one trailing seek at the window's end, sent only if they moved the head off the leading target. A leading seek's landing reported mid-run settles the pending seek then, so the head is not left waiting out the seek deadline. The leading edge is skipped — the run waits like a backward one — under a drag, with no cast id, or within `LEADING_SEEK_SPACING_MS` (500 ms) of any seek this session put on the wire (`SeekPolicy.seekedRecently`): the TV reads two wire seeks inside its 250 ms window as a drag, and two of those windows keep Wi-Fi jitter from squeezing the pair into one. The run's own commit keeps the same spacing: a trailing seek, or the commit a screen leaving spends (`commitPendingSkip`), that falls inside it waits for the rest of it (`SeekPolicy.spacingLeftMs`). A drag that cancels a run owes its seek only if the run's taps moved the head off the leading target.

**TV.** `ScrubCadence` calls a wire `seek` a drag when the previous wire `seek` came within 250 ms, and any wire seek that arrives while the player is still scrubbing stays in the drag; the local Replay seek and every skip stay ordinary seeks. The first seek of a drag is an ordinary exact `seekTo`; later ones go to `PlayerController.scrubTo`, which enables Media3 scrubbing mode with audio left enabled (re-enabling a disabled track on the way out forces a reload unless its sample queue can seek within its buffer) and a before-only tolerance of `ScrubPolicy.TOLERANCE_BEFORE_MS` (15 s, which covers x265's default 250-frame GOP at 24 fps). Media3 keeps only the newest queued seek and starts it when the previous one has a frame about to render, so the TV shows the keyframe at or before each target during the drag instead of resetting the decoder twenty times a second. The decode-only flag and the codec operating-rate boost are turned off: neither is proven on the MediaTek Dolby Vision decoder and keyframe seeks leave them little to speed up. Media3's skipped codec flush and keyframe reset do not apply here either (B-frame HEVC always flushes, and the audio renderer cannot skip the reset). After `ScrubPolicy.QUIET_MS` (1 s) without a scrub seek the player seeks exactly to the held target but stays in the mode, so a finger resting on the bar shows the exact frame without restarting the film. The drag lands on the phone's marker (`SessionController` calls `landScrub()` before `resume()`/`pause()`, and the TV remote's toggle lands too): exact parameters, `seekTo(lastTarget)` unless the hold already made it, then `setScrubbingModeEnabled(false)` — in that order because Media3 runs the queued seek before it leaves the mode. `ScrubPolicy.SAFETY_MS` (6 s) after the last scrub seek it lands anyway, which only matters if the marker is lost. Any other seek, a stop, a re-prepare, a release or a player error abandons the run without a landing seek and hands over the drag's last target, not the player's position, and a run never outlives the ExoPlayer instance it started on. While a run is active `readPlaybackState` reports the drag's last target as `posMs` (the player's own position reads the masked target and then a keyframe up to 15 s short of it) and `playing` by intent (scrubbing suppresses playback), the turn watchdog expects no frames, and `syncTick` keeps the pending seek in flight and restarts its clocks from the end of the drag, so the "syncing" dim and the heard ring follow the exact landing rather than a keyframe. Every scrub seek is a `SEEK` discontinuity, so no drag opens a stall window. Logs, `[player]` at `i`: `scrub start`, `scrub hold targetMs=…`, `scrub end seeks=… heldMs=… targetMs=… how=landed|safety|superseded|stopped|reprepared|error`, and `scrub dropped=…` (seeks Media3 coalesced).

### Link capacity

Direct play never transcodes, so when the home Wi-Fi cannot carry a file's bitrate the cast dies of `startup_timeout` — a code that names the TV and implicates the file, when neither is at fault. Link capacity exists to put a correct face on that one failure. **It changes only sender protocol/runtime code: no capability, wire frame, or receiver runtime behavior changes.** Receiver launcher-resource changes in this visual refresh are unrelated. `net/LinkCapacityPolicy.kt` holds every threshold and every rule as pure JVM code; `net/LinkCapacityMonitor.kt` holds the state that policy needs and cannot keep. Both are unit-tested without a device.

**The measurement is sender-side, and that is what makes it sound.** The phone is the HTTP server, so it can measure the real path directly: `TransferTelemetry.recordBytes` sits on the socket write path in `MediaHttpServer`, and `CastServerService` folds it at 1 Hz into a `LinkSample` (bytes, elapsed, in-flight transfers). A server never writes faster than the client pulls, so an observed rate is a rate the path **demonstrably sustained**. The proof is therefore one-sided by construction: a fast reading can never be a false alarm, and the only thing the measurement can do is under-report a fast link — which it does routinely, because the TV stops pulling once its buffer is full. Every rule below is built around that asymmetry. `inFlight` is what separates the two directions of quiet: a link carrying nothing because nobody is asking is not a slow link, and any window containing an idle sample returns `Unknown` rather than a verdict. A reading that spans more than `MAX_SAMPLE_SPAN_MS` (5 s) is dropped and clears the window: the sampler's ticks stop while the CPU sleeps (a cast resting through a long pause lets its wake lock go — see [A paused cast lets the phone sleep](#a-paused-cast-lets-the-phone-sleep)), so the first reading after waking spans the whole sleep and its average would read as starvation.

The required rate is container bitrate — file bytes over container duration, because container bytes are what cross the wire. It is `null` outside a plausible band (100 kbps–400 Mbps), and a `null` is a permanent "say nothing", never a guess: MediaStore under-reporting duration on a long remux would otherwise manufacture a 500 Mbps requirement and libel a perfect link.

**`HEADROOM` is 1.25, and it is not the VBR peak ratio.** The tempting figure is peak-to-average — UHD Blu-ray runs 30–60 Mbps average against 128 Mbps peaks, i.e. 2.1x–4.3x — and anyone "fixing" this constant to 2.8x will start refusing casts that play perfectly. Content peaks are the **buffer's** job and the receiver's buffer is already sized for them: `BufferBudget.protectionSecondsAt` yields 39.5 s of cushion at 40 Mbps, 25.5 s at 60 and 14.3 s at 100, so a 2x excursion lasting 10 s costs 10 s against a 25 s reserve. Raising the headroom would be paying twice for the same peak. What 1.25 covers is measurement error and link variability, and nothing else.

Verdicts resolve in a fixed order, and the order is the design. A single sample at or above 1.25x real time returns `Proven` before any starvation test runs — that sample is proof the path carried the film, and no later throttling can unprove it. `Proven` is sticky across windows for the same reason: on a healthy link the buffer fills in seconds and throughput then drops to the *content* rate, which is exactly what a starvation test would misread. Only then: a window shorter than 6 s is a moment rather than a trend and returns `Unknown`; the first 2 s after the first byte are TCP slow start and the TV's opening range probes and are discarded; below 1.0x aggregate the buffer can only shrink, which is arithmetic rather than a heuristic, and returns `Starved`; between 1.0x and 1.25x returns `Marginal`, which is logged and **deliberately drives no UI anywhere in the app**.

**Nothing this feature introduces is terminal.** There is no pre-flight refusal and no gate. Before the first byte moves the phone knows only the negotiated Wi-Fi PHY rate, which over-reports usable throughput by 2–4x, so a gate built on it would refuse casts that work; the pre-cast card discounts PHY to 45% and is an advisory whose second button is the cast itself. Playback is never paused, stopped, sought or downgraded, quality is never reduced, and every card is dismissible. The only outcome that changes is a cast that was already going to fail.

`startup_timeout` is re-faced **locally, on the phone, with no wire change**. The coordinator freezes the verdict at the terminal into `failureLinkVerdict` (teardown resets the live monitor, so the error screen must not read the live one), and `castErrorFace` maps `startup_timeout` to `SLOW_LINK` instead of `SLOW_START` when that frozen verdict is `Starved`. Same wire code, same retry semantics, different copy — and the phone leads with "play on this phone", the one move that provably works. The stalling card during playback escalates on the rebuffer **count alone** (three in two minutes, excluding refills within 5 s of a seek or a subtitle reload, which cost one on any link); the verdict only chooses whether the copy quotes numbers, so a VBR-peak starvation the average-bitrate arithmetic cannot see still reaches the user, and a link that proved itself and stalled anyway gets a title that claims only the stalls rather than a bitrate verdict its own measurement contradicts.

## Receiver validation and playback

Before adopting media, `ControlServer` strictly validates `loadMedia` and the canonical URL: HTTP, port 8080, raw `/v/<22-character-token>`, authenticated numeric peer host, and no user-info/query/fragment/percent encoding. `loadAccepted` is the synchronous adoption boundary and duplicates replay the retained accepted/ready/failed result.

`PreflightProbe` has one absolute monotonic six-second deadline. It spends at most two seconds on a raw TCP connect, then at most three seconds per HTTP blocking phase while a scheduled disconnect enforces the absolute end. It sends `Range: bytes=0-1023`, disables redirects, requires 206 plus exact `Content-Range`/`Content-Length`, reads exactly the advertised bytes, and performs one EOF read. Drip-feed, early/extra body, 200, all 3xx, 4xx/5xx, and incoherent range data fail safely.

For playback, each Media3 `DataSpec` creates one `HttpURLConnection` with `instanceFollowRedirects=false`; every 3xx is rejected before any second request. The video codec selector filters software codecs and extension renderers are disabled. It filters on Media3's own `MediaCodecInfo.hardwareAccelerated`, which carries a usable verdict at **every** API level: on 29+ it is the platform's `isHardwareAccelerated()` flag, and below that Media3 derives it by naming the software/reference namespaces (`OMX.google.*`, `OMX.ffmpeg.*`, `OMX.SEC.*.sw.*`, `omx.qcom.video.decoder.hevcswvdec`, `c2.android.*`, `c2.google.*`, and anything outside `omx.`/`c2.` entirely, with `arc.*` excepted as hardware). `HardwareDecoderPolicy` mirrors that inversion as its fallback for a caller with no `MediaCodecInfo` to ask. An earlier `>= 29` gate discarded the pre-29 verdict and fell back to a MediaTek-only allow-list, which refused to play at all on the Amlogic, Realtek, Broadcom, Qualcomm and Samsung silicon that most of the API 26-28 Android TV installed base runs. An empty filtered list still deliberately makes Media3 report an unsupported video format rather than dropping to software.

Closing a body that was not read to its end disconnects first and only then closes the stream, swallowing the stream's own close failure. Every media request is an open `bytes=N-` range, so on a seek outside the buffer, a resumed cast or a moov-at-end file the body is always abandoned part-read, and Android's OkHttp-backed stream would otherwise read and discard the remainder for up to 100 ms on close: time Media3 spends on its loading thread before it starts the replacement load. A body read to its end still closes, then disconnects. Connections are never reused, so cutting the socket loses nothing.

About two seconds after `MainActivity` is created, a daemon thread (`DecoderWarmup`) asks `MediaCodecUtil.getDecoderInfos` once for each key the renderers will ask on the first cast: Dolby Vision, HEVC and AVC with tunneling off and on (the video renderer's format check asks both even though playback never tunnels), E-AC-3 JOC, E-AC-3, AC-3 and AAC, never secure. The first cast after the TV app starts then does not pay the cold codec-list walk on the playback thread on its way to first frame. It runs at normal priority because the cache is one synchronized lock a cast may queue behind, and logs `player decoderWarmup ms=… lookups=… decoders=…`.

The current cast/generation first-frame callback is installed before media/prepare. A single movable `PlayerSurface` stays attached to Media3 throughout Checking/Preparing behind the house-lights veil (see [Stage motion](#stage-motion-house-lights-and-the-resync-wait)), then the same surface is revealed for Active playback; this preserves the real video output needed for the first-frame callback. A fresh start prepares with `playWhenReady = false`: Media3 still renders the first frame paused, so `loadReady` goes out on time, and `PictureHold` starts the film only when the stage hands over the picture (see the stage-motion section). Only `Player.Listener.onRenderedFirstFrame` transitions `Preparing` to `Active` and emits `loadReady`; `STATE_READY` alone is insufficient. The receiver's adoption-to-first-frame deadline is 18 seconds. Startup permits only two short transient-network retries (250 ms, then 500 ms) within that deadline; format/parser/decoder errors fail without entering the four-attempt steady-state recovery policy.

The budget answers exactly one question — can this link carry this file — and `StartupDeadlinePolicy` names the one thing it does not charge for. A picture-orientation re-prepare (see [Picture orientation](#picture-orientation)) is the receiver deciding on its own initiative to configure the decoder a second time; it discards the fill and re-fetches it, and charging that to the link would fail a sideways-filed film on a marginal link with `startup_timeout` — identically on every retry, because the automatic verdict recomputes the same, turning "the film looks sideways" into "the film will not cast". The grant is **6 seconds, at most once per cast**, sized on what the re-prepare has to buy back: `bufferForPlaybackMs`, which `BufferBudgetPolicy` caps at 1 s on every device tier, plus a codec teardown/configure and one byte-range round trip. That covers the re-fetch down to well under half the file's bitrate, and a link delivering less than half cannot direct-play the file at all — so a genuinely slow link still fails, at 24 s rather than 18. A cast with no correction is untouched: same deadline, same timing, same failure. The grant is unchanged in size by the move to a view turn, and it is now charged strictly less often: `onRotationRePrepare` fires from `rePrepareForRotation` alone, so it is spent only by the films whose container declares a rotation and whose codec therefore has to be taken back to 0 — a film that merely earns a turn on a container of 0 issues no re-prepare and asks for nothing. The more expensive thing this used to cover as well, a whole new `ExoPlayer` instance to start the effects graph, no longer exists, so six seconds buys a strictly smaller piece of work than it was sized against. Extending re-arms the **timer**, not merely the timestamp `startPlayer` and `StartupRetryPolicy` read — a `delay(18_000)` job left running would otherwise still tear the cast down on the original schedule — and the grant is cleared with the rest of the startup transaction, so a re-target starts from a clean budget. `startupMs` is deliberately left alone: the real time to first frame from the single epoch is the honest number.

After first frame, the load-control tuning is **derived from the heap the process was actually granted**, not fixed. The previous fixed tuning was a live out-of-memory bug on the very device it was measured on, not merely an unportable one, and two facts about Media3 1.10.1's `DefaultLoadControl` are why (both read off the shipped AAR's bytecode):

- `shouldContinueLoading` compares against **`getTotalBufferBytesAllocated`** — every allocation the player holds. Retained back-buffer samples are allocated bytes, so `setBackBuffer` and the forward buffer spend **one** budget.
- Below `minBufferMs` it computes `isLoading = prioritizeTimeOverSizeThresholds || !targetBufferSizeReached`. With that flag set the byte target is ignored outright, so **no byte budget can bound the min-buffer allocation.**

Together: 30 s of back buffer plus a 15 s forward floor is 45 s of media resident whenever the byte target is reached first (rate ≥ ~47.7 Mbps), and 45 s is unbounded in rate — 429 MiB at 80 Mbps, **536 MiB at 100 Mbps against a 512 MB grant.** A genuine UHD remux could exhaust the heap; it survived only because the DV 8.1 test material sat lower.

`prioritizeTimeOverSizeThresholds` is therefore **false at every tier**. That is the correction that makes the byte target bind at every instant and every bitrate, and it is also what lets the load floor below sit above what the budget holds: under the builder's `minBufferMs` the byte target, not the floor, decides when loading stops. Turning it off also cannot wedge startup — `shouldStartPlayback` will start on the byte target being reached instead of on `bufferForPlaybackMs` of media, but only in the branch guarded by the flag being false, so the escape hatch exists exactly where the budget is tight enough to need it.

`bufferBudgetFor(Runtime.getRuntime().maxMemory())` takes 40% of the grant as the byte target, floored at 32 MiB and capped at **210239488 bytes (200.5 MiB) — Media3's own `DEFAULT_MAX_BUFFER_SIZE`**, the largest total the library will ever compute for itself. The old 256 MiB was above what Media3 considers safe, on hardware weaker than a phone. `maxMemory()` rather than `ActivityManager.memoryClass`/`largeMemoryClass` because `android:largeHeap="true"` is ignored on `isLowRamDevice()` hardware — exactly the class of TV at risk — and only `maxMemory()` reports the grant that happened rather than the one the manifest requested.

Durations follow from the budget, expressed as milliseconds *of 100 Mbps content* (`PLANNED_PEAK_BITRATE_BPS`, covering 4K remux VBR peaks). The forward buffer is allocated first because it is what rides out an outage; the back buffer takes a 15% share, capped at 10 s, and then only as much of it as genuine headroom allows. What the forward buffer can sustain at the planned peak is `sustainableForwardMs` (capped at 15 s), and that part of the configuration is **satisfiable** — `backBufferMs + sustainableForwardMs <= plannedPeakFitMs` at every tier — which the previous one was not: it asked to hold 45 s inside a 21 s budget. The two playback thresholds are a **third** of that cushion rather than merely capped by it, which is a second freeze closed: the cushion at bitrate *r* is `(target - backBytes) / r`, which equals `sustainableForwardMs` exactly at the planned peak and is *smaller above it*, so a resume threshold equal to the cushion leaves the player permanently at the level it resumes from — and above the peak the cushion falls under the threshold and playback can never resume at all. A third keeps the cushion at 3x the resume threshold at the peak and 8x at 40 Mbps, and pushes the point where the cushion drops under it out to ~231 Mbps, past UHD Blu-ray's 128 Mbps ceiling. On a device that can only hold 2.7 s, waiting 5 s to resume would mean never resuming.

The builder's `minBufferMs` is **not** that cushion but a separate **load floor**, `loadFloorMs = max(sustainableForwardMs, min(30 s, maxBufferMs))` — 30 s on every tier. Between `minBufferMs` and the byte target `shouldContinueLoading` leaves the loading state unchanged, so once the target is reached nothing refills until the buffer falls under the floor; with the floor at the cushion a 40 Mbps film swung from 39.5 s down to 14.3 s before a byte was fetched, and a connection that died while loading was parked was noticed only then, with the 8 s read timeout spending part of what was left (about 6 s to reconnect in). From 30 s over 20 s remain, and at 40 Mbps one 25-second refill becomes ten-second top-ups. Because the priority flag is off, a floor larger than the budget can hold still allocates nothing past the byte target: it decides *when* loading resumes, never how much is held. `bufferForPlaybackMs` is Media3's own default, **1 s** (capped by the post-rebuffer threshold): a seek clears the rebuffer flag, so it — not the after-rebuffer threshold — is what every seek outside the buffer waits for, the 10 s step back included. At a 512 MB grant: 200.5 MiB target, 30 s load floor, 14.3 s sustainable cushion, 2.5 s back buffer, 1 s initial and 4.8 s post-rebuffer thresholds. At 256/128/96 MB: 102.4/51.2/38.4 MiB target, 30 s floor, 7.3/3.7/2.7 s cushion, 1.3/0.6/0.5 s back buffer, 1.0/1.0/0.9 s initial and 2.4/1.2/0.9 s post-rebuffer thresholds. Unchanged around it: 180 s `maxBufferMs` as a ceiling that only binds below ~9.3 Mbps, and four bounded fatal-transient recovery attempts at 2/4/8/15 seconds. Changed on 2026-11-17 (see [A stalled stream fails fast](#a-stalled-stream-fails-fast)): up to 34 load retries at 0.5/1/2 s and then 3 s each, about 100 s of quiet retrying as before. The budget and its ride-out are logged at player construction: `[player] loadControl targetMiB=… floorMs=… cushionMs=… backMs=… maxMs=… startMs=… resumeMs=… rideOut40MbpsSec=<floor>-<peak> rideOut60MbpsSec=<floor>-<peak> rideOut100MbpsSec=…`.

The back buffer is small deliberately, and 30 s was the second half of the bug. Back-buffer retention is **passive** — not gated by the byte target — so it does not merely compete with the forward buffer, it crowds it out: let it reach the whole target and `targetBufferSizeReached` is permanently true, forward loading never resumes, and the player rebuffers forever with no error raised. A 15% share keeps that impossible up to ~667 Mbps. The 10 s ceiling deliberately does not try to serve the 10 s `seekBack` from memory: that would cost 125 MiB at the planned peak, 60% of the budget, paid out of outage protection. What it does buy is `retainBackBufferFromKeyframe` re-anchoring a step back inside the current GOP.

**Ride-out is `BufferBudget.protectionSecondsAt(bitrate)` and nothing else** — the forward buffer at the file's own bitrate, with the back buffer's share deducted. At a 512 MB grant that is 39.5 s at 40 Mbps, 25.5 s at 60, 18.5 s at 80 and 14.3 s at 100. That is the refill cycle's high point; its low point is `guaranteedSecondsAt(bitrate) = min(loadFloorMs, protectionSecondsAt)`, the level a steady stream never falls below because loading resumes under the floor: 30 s at 40 Mbps (so the buffer rides between 30 and 39.5 s), and the whole budget at 60 Mbps and above, where the budget holds less than the floor. There was no 180-second property to preserve: `MAX_BUFFER_MS = 180_000` was reachable only below ~10 Mbps, so at 60 Mbps the receiver rode out 15 s and the ~70 s wireless outage the old comment cited as the *reason* for the tuning would have stalled anyway. The new numbers are strictly better on both axes — longer ride-out at every real 4K bitrate, and resident memory hard-bounded at 200.5 MiB instead of unbounded.

An unplayable video no longer waits out the startup deadline. When the codec selector hands back an empty list the track selector marks the video `FORMAT_UNSUPPORTED_SUBTYPE` and simply **does not select it** — so no `PlaybackException` is raised at all, the audio track plays on over a black screen, and the only thing that eventually fires is the 18-second deadline reporting `STARTUP_TIMEOUT` with `retryable = true`: "didn't start in time" plus a Retry that can never succeed. `videoTrackShortfall` reads the selection instead. A video group present with nothing selected is the signal; the **best** support level across the group decides the reason (a best of `FORMAT_HANDLED` returns null, because something other than capability declined to select it and refusing there would refuse a playable film). `PlayerController` raises `UnplayableVideoTrackException` through the existing error path, skipping the transient recovery budget outright — no amount of re-preparing gives a TV a decoder it does not have.

That is what finally emits `unsupported_video_codec` and `unsupported_hdr_profile`, both of which were already in the v2 vocabulary with sender-side copy and were previously never produced by anything. No wire change is involved. Dolby Vision is separated from the generic codec answer because `video/dolby-vision` as an unsupported subtype means precisely that the TV has no DV pipeline; an `EXCEEDS_CAPABILITIES` verdict stays generic, because a 4K DV file rejected by a 1080p decoder is a resolution fault and blaming HDR would be inventing a cause. `ERROR_CODE_DECODER_QUERY_FAILED`, `ERROR_CODE_DECODING_RESOURCES_RECLAIMED` and the four `AUDIO_TRACK_*` codes now map to `DECODER_INIT` rather than `UNKNOWN` (the vocabulary has no audio-specific code and adding one would need a matched release of both apps), and `ERROR_CODE_DECODING_FAILED` maps to `MALFORMED_MEDIA` — a decoder that accepted the format and then failed on samples is reporting the bitstream, not the TV.

`ErrorKind` has a third value. Everything that was not `Unreachable` used to collapse to `NotServing`, which put *"Your phone stopped serving… battery saver paused it"* on the TV screen for a decoder failure, blaming a phone that was serving perfectly. `errorKindFor` routes the media/decode verdicts — malformed, unsupported container/format/codec/HDR profile, and `DECODER_INIT` — to `ErrorKind.Unplayable`, which never blames the phone or offers a retry.

`ErrorKind` is now the wire-facing summary and **no longer what the TV screen reads**. `MediaStage.Error` exposes `face` alongside it — `receiverErrorFace(code, detail)` — and `ErrorScreen` renders one sentence per `ReceiverErrorFace` through `errorCopyFor`, from `res/values/strings_errors.xml`. Three values could never say which of a dozen faults happened; the face grain is what lets the TV name an audio-output refusal as one while the wire still carries the `decoder_init` the vocabulary is frozen at.

Decoder fallback is **on**. It does not weaken the hardware-only claim: the selector has already removed every software decoder from the candidate list and fallback can only walk to the next entry of that list, so there is nothing software left to fall back to. What it buys is the retry to a second *hardware* decoder on a TV that ships more than one.

**`decoder_init` twice running is a verdict on the file; once is not.** The sender's `FileFaultCodes` deliberately excludes `DECODER_INIT`, because the usual cause is another app still holding the codec and a file marked on that evidence would be libelled for something that was never about it. The cost of that exclusion was that nothing could ever change the sheet's mind: the detail sheet's old direct-play card rendered whenever there was no remembered refusal, so a file that had never once played kept being promised *"Will direct-play at full quality"* on every visit, for the life of the process and every process after. `DecoderFaultLedger` closes it with the cheapest evidence available: whatever the cause, a fault that repeats identically on a fresh attempt is telling you something about this file on this TV, and one that does not repeat was a moment. Detail no longer prints a direct-play promise at all, so the **first** fault changes nothing on the page, and the **second consecutive** fault, with no first frame between them, marks the file through the existing `UnplayableMemory` and earns a refusal card that says so. A first frame clears both.

### `DECODER_INIT` is usually not the decoder — it is AC-3 passthrough on a Bluetooth route

The file that exposed the promise bug turned out not to be a video problem at all, and the investigation is worth recording because the failure is common and the error text points at the wrong subsystem.

When the Streamer's media audio is routed to a **Bluetooth speaker**, that route accepts PCM 16-bit stereo only. The platform nevertheless keeps advertising AC-3 direct playback, because the advertisement is derived from the HDMI EDID rather than from the route actually in use — `AudioManager.getDirectProfilesForAttributes`, which media3 1.10.1 trusts exclusively on API 33+, is documented to reflect only the active route and does not on this device. media3 therefore selects **passthrough bypass** for an AC-3 track — no audio decoder is instantiated at all — and AudioFlinger refuses the track:

```
E AudioFlinger: createTrack_l() Bad parameter: format 0x9000000 for output ... with format 0x1
E AudioTrack:   createTrack_l(0): AudioFlinger could not create track, status: -22
E MediaCodecAudioRenderer: AudioSink$InitializationException: AudioTrack init failed 0
                           Config(48000, 252, 5, 16416) Format(..., audio/ac3, ..., [6, 48000])
```

`0x9000000` is `AUDIO_FORMAT_AC3`; `0x1` is PCM. After three retries the renderer raises `ERROR_CODE_AUDIO_TRACK_INIT_FAILED`, which `PlaybackFailureClassifier` folds into `DECODER_INIT` — the fold is deliberate and documented there, but it means an **audio** route problem is reported to the viewer as *"The TV couldn't start a decoder"*.

The video was never the problem, and the logs say so outright: the 4K H.264 file reached first frame before the audio killed the cast — `firstFrame decoder=c2.mtk.avc.decoder res=3840x2160 mime=video/avc`, `stage=active startupMs=718`. Six controlled casts pin it, each changing one thing:

| Cast | Video | Audio | Result |
| --- | --- | --- | --- |
| Original | 4K H.264 High@L5.1 | MP3 + AC-3 5.1 | fail |
| Video copied bit-for-bit, audio stripped | 4K, untouched | none | **pass** |
| Video copied bit-for-bit | 4K, untouched | AAC-LC stereo | **pass** |
| Re-encoded down | 1080p | MP3 + AC-3 5.1 | fail |
| Known-good video remuxed | 1080p, untouched | AC-3 5.1 | fail |
| Sintel | 1080p H.264 High@L4.1 | single AC-3 5.1 | fail |

AC-3 selected ⇔ failure, in both directions; resolution, level, container and the dual-track layout are all exonerated. Tunneling was never engaged (`output.tunnel-start-render.value = 0`) — the receiver configures no `DefaultTrackSelector`, and media3 defaults tunneling off.

**Blast radius is wide**: most film rips and broadcast recordings carry AC-3 or E-AC-3, and the same files play normally when audio routes over HDMI. It survives a reboot because the speaker re-pairs, which is why it presents as a property of the file.

**The TV can decode it.** `media_codecs_c2.xml` declares `c2.dolby.ac3.decoder`; media3 simply never falls back from a failed bypass to decode-to-PCM. Same class as ExoPlayer#10227 and jellyfin-androidtv#4705, the latter on this exact device.

**The fix reacts rather than predicts.** `AudioOutputPolicy` names the four codes that mean the output refused the track, and `PlayerController.recoverFromAudioOutputRefusal` answers the first of them by swapping in a player whose sink will not accept a compressed bitstream, which sends `MediaCodecAudioRenderer` looking for a decoder instead. The film, position, subtitle and play state carry across; only the sink changes.

**Where the refusal has to live — `PcmOnlyAudioSink`, not `AudioCapabilities`.** Handing `DefaultAudioSink.Builder` a PCM-only `AudioCapabilities` does not hold, and this was proven on hardware before it was understood. In media3 1.10.1 the builder forwards those capabilities into an `AudioTrackAudioOutputProvider`, which registers an `AudioCapabilitiesReceiver` and overwrites the field with the receiver's answer the moment it starts — `audioCapabilitiesReceiver.register()` → `putfield audioCapabilities`, read off the 1.10.1 bytecode. The asserted value survives only until the provider asks the platform, and the platform's answer *is* the defect. A sink built that way still selected passthrough and still died: `Config(48000, 252, 5, 40000)`, encoding 5 being `ENCODING_AC3`, logged *after* the rebuild had supposedly disabled it.

`FlickRenderersFactory` therefore wraps what `super.buildAudioSink` returns in `PcmOnlyAudioSink`, a `ForwardingAudioSink` that answers `getFormatSupport` and `supportsFormat` itself. Those are the two questions `MediaCodecAudioRenderer` actually asks before choosing passthrough — the first gates `getDecoderInfos`, the second gates the `FORMAT_HANDLED` fast path — and nothing downstream can overwrite them. Wrapping also keeps every media3 default (buffer sizing, offload support, the audio-track provider) rather than restating them.

Four decisions in that are load-bearing:

- **No pre-emption.** Guessing "Bluetooth route ⇒ decode" would take surround passthrough away from every HDMI viewer it works for, and would still be a guess about a route that can change mid-film. Reacting to the actual refusal is never wrong.
- **Only the encoding is refused, never the channel count.** A decoded 5.1 track is six channels of linear PCM and is forwarded untouched; AudioFlinger downmixes it to whatever the route has. Refusing width would throw away the surround this exists to deliver. PCM is detected exactly as `DefaultAudioSink` detects it, `Util.isEncodingLinearPcm(pcmEncoding)`, so the two agree on the boundary.
- **The latch is per process, not per cast.** The refusal is a property of the TV's current audio route, so resetting it per film would spend a failed cast and a rebuild on every AC-3 file in the library instead of the first one. A receiver restart is the amnesty.
- **A format with no decoder is unplayable either way.** DTS on the verified TV has neither a decoder nor a usable passthrough route, so its audio track is disabled and the picture runs silent — the same outcome media3 reaches unaided.

A rebuild costs one player swap and shows in the diagnostics overlay as `audioSinkRebuildCount`. It is bounded at one per cast: a refusal that survives it is not about passthrough and falls through to the ordinary diagnosis.

The full eight-clip matrix, verified on the Google TV Streamer with media audio on a
Bluetooth speaker — the route that exposed the defect. The receiver's own log names the
decoder that actually ran, so none of this is inferred from "the picture appeared":

| Clip | Video decoder | Audio decoder |
| --- | --- | --- |
| H.264 + AC-3 5.1 | `c2.mtk.avc.decoder` @ 1920×1080 | `c2.dolby.ac3.decoder` |
| H.264 + E-AC-3 5.1 | `c2.mtk.avc.decoder` @ 1920×1080 | `c2.dolby.eac3.decoder` (sink rebuilt) |
| H.264 + AAC stereo | `c2.mtk.avc.decoder` @ 1920×1080 | `c2.android.aac.decoder` |
| HEVC + AAC stereo | `c2.mtk.hevc.decoder` @ 1920×1080 | `c2.android.aac.decoder` |
| HEVC 10-bit 4K + AC-3 5.1 | `c2.mtk.hevc.decoder` @ 3840×2160 | `c2.dolby.ac3.decoder` |
| VP9 + Opus | `c2.mtk.vp9.decoder` @ 1920×1080 | `c2.android.opus.decoder` |
| AV1 + Opus | `c2.mtk.av1.decoder` @ 1920×1080 | `c2.android.opus.decoder` |
| H.264 + DTS 5.1 | `c2.mtk.avc.decoder` @ 1920×1080 | none — plays silent, see below |

Exactly one sink rebuild across the whole run, on the first compressed-audio clip of the
process. Every later AC-3 and E-AC-3 file decoded from the first frame, which is the
per-process latch doing its job.

DTS logged `audioSilent mime=audio/vnd.dts reason=noSupportedAudioTrack` and kept the
picture running, as designed.

#### Silence is the one failure the picture cannot show

A DTS film plays with a perfect picture and nothing to hear, and every reading a viewer
can reach for says the cast is healthy — because it is. The transport, the metrics panel
and the picture itself are all telling the truth; the fact simply exists nowhere they can
see it. So the TV says it, and saying it is the whole of what can be done: **nothing here
restores the sound, and nothing reads this state to make a playback decision.**
`reportSilentAudio` never aborts, never pauses and never re-prepares. A film with no sound
is still the film.

The split is `TurnNote`'s. `PlayerController` publishes `silentAudioMimeType`, a MIME
string carrying no user-facing text, and the screen owns the words through
`audioSilentFormatLabel`. Only DTS and DTS-HD are named; anything else takes the sentence
that names no format at all, because `audio/vnd.dts.uhd;profile=p2` is a true answer and
not one anybody wants from ten feet.

The notice lands in the band the orientation hint lives in, and the two are one queue
rather than two cards: notice (6 s) → hint (6 s). The band opens 4.5 s after a new film's picture settles (`BAND_START_HOLD_MS`), once the chrome that rises with the film has auto-hidden, so no card lands under it.
`SilentAudioPolicy.kt` mirrors `OrientationHintPolicy`, and `orientationHintPhase` gained
one condition so the hint waits the notice out. The notice goes first because it is the
one a viewer can do nothing about. One rule differs on purpose: an open side panel
**spends** the hint, because the panel is the control it was pointing at, but only
**delays** the notice, because nothing in any panel says a word about missing sound.

#### The phone is told once per cast, and remembers it until relaunch

The frame is `{"t":"audio_silent","v":2,"castId":"<id>","mime":"audio/vnd.dts"}` —
specified in [control-channel.md](design/control-channel.md) — routed the way every other
player-originated report is, and dropped silently when no control connection holds the
cast. It is a courtesy and never a requirement.

Two latches are needed rather than one. The player's is per **media item** and is cleared
by every reload, so an external subtitle attached mid-watch re-raises the identical
reading for the identical film; `SessionController` holds the per-**cast** half. The frame
can arrive **before `loadReady`**, because `onTracksChanged` is delivered before the first
frame — holding it back until Active would lose it entirely for a cast that never gets
there.

`silentAudioMimeReading` bounds what can reach the wire at all: a short plain ASCII token
or the literal `unknown`, nothing else. This is strictly tighter than the phone's
`ascii(mime, 64)` on purpose — the phone closes the control socket on any frame its schema
refuses, and a crafted container must not be able to kill the control link of a film that
is still playing.

On the phone, `SilentAudioMemory` is a bounded (64, oldest evicted first) `uriKey` → mime
map that is deliberately **not** persisted. `UnplayableMemory`'s argument applies
unchanged, and one more on top of it: sound is the half of this verdict most easily
changed by something outside the app — a soundbar plugged in, a Bluetooth speaker left
behind, a different TV entirely. A file's mark is cleared when a fresh cast of it
**starts**, which is the one thing this cannot borrow from the refusal path: `audio_silent`
arrives before `loadReady`, so clearing at first frame would erase the mark that same cast
had just earned.

The library tile carries it as a `NO SOUND` pill in the **withheld** register —
`MetadataBadge`'s treatment, not `RefusedBadge`'s. Dim ink, a hairline outline, no crimson,
no icon, and none of the `RefusedSaturation` hold-back on the still, because the film is
watchable and nothing about this may discourage casting. A remembered refusal suppresses it
outright, on the chip and on the tile's single TalkBack state line alike: a file that will
not play at all has nothing to say about its audio.

`docs/store/push-codec-clips.sh` stages an eight-clip matrix (H.264/HEVC/VP9/AV1 against AAC/AC-3/E-AC-3/DTS/Opus, including 4K HEVC 10-bit) and `docs/store/codec-matrix-test.sh` casts each one and reads the verdict out of the TV's own log.

### A/V sync nudge (audio delay)

The remote's middle segment adjusts audio against picture for the running cast. **What the receiver actually moves is the picture**, and that is the whole design rather than an implementation detail. Media3 1.10.1 exposes no audio-offset API — `AudioSink.setOutputStreamOffsetUs` is a gapless-transition hook, not a sync control — and the only offset a player could grow on the audio side is an `AudioProcessor` padding or dropping PCM, which `DefaultAudioSink` bypasses entirely when encoded audio is passed through to the HDMI sink. That is exactly the E-AC3 / DTS / TrueHD content this product exists to direct-play, so an audio-side implementation would have silently done nothing for the files most likely to need it. Advancing the picture by the same amount is indistinguishable to a viewer and touches the audio path not at all.

`FlickRenderersFactory` — the receiver's single renderers factory, described in full under [Picture orientation](#picture-orientation) — wraps every `C.TRACK_TYPE_VIDEO` renderer `createRenderers` produced in an `AudioDelayVideoRenderer`, a `ForwardingRenderer` that adds a µs shift to `render(positionUs, …)` and to `getDurationToProgressUs`. The offset is one `@Volatile` field on an `AudioDelayShift` owned by `PlayerController` and handed to the factory, so unlike `lastVolume` there is nothing to re-apply after a background/foreground rebuild — the replacement renderers read the same instance. Nothing is pushed into the player, so there is no re-prepare, no seek and no re-buffer. **The media clock is untouched**: it belongs to the audio renderer, so reported position, the scrub bar, the `state` frames and the resume checkpoints all stay exactly as honest as they were.

The wire is one new command, `setAudioDelay {t,v,castId,delayMs}`, specified in [control-channel.md](design/control-channel.md); the capability list gained a fifth entry, `audio-delay`, which changes the pairing HMAC transcript and is why the fixtures were regenerated. A positive `delayMs` is audio heard **later** than the picture — VLC's and mpv's convention — and nothing in either app prints the offset without also stating the direction in words, because the sign alone reads either way round to most people. The range is ±5000 ms on a 25 ms grid; the receiver **refuses** anything outside it rather than clamping, so a widened sender is a frame the TV drops on the floor and the two move together or not at all. What the receiver does clamp is what it can actually *render*: five seconds of forward buffer is 62.5 MB of 100 Mbps content, which fits the 14,297 ms a 512 MB heap grant buys and does not fit the 2,282 ms of `BufferBudgetPolicy`'s smallest tier, so the applied shift is capped against the budget that device was built with and logged beside the commanded one. Legality is a wire rule and is device-independent; renderability is not, and confusing the two would let a small heap kill the control socket. The value is per cast and lives on the phone: no `state` frame carries it and the TV never reports it back, so both sides independently drop it to zero on a genuinely new cast and neither touches it for anything else. The receiver's reset is the single line in `SessionController.onLoadMedia` after the replay-result early return — control ownership routes a repeat `castId` to `onReloadMedia`, so a subtitle swap, a startup retry, a seek and a player rebuild all keep the nudge the viewer dialled in.

**The phone remembers the offset per film and puts it back**, which is the one thing that survives that reset — and only on the phone: the wire, the receiver and the per-cast reset are all unchanged. `media/AudioDelayMemory.kt` keeps up to 100 records in a **second** Preferences DataStore, `flick_audio_delay`, keyed by `PlaybackMediaFingerprint` — literally the identity the resume checkpoint is filed under, so one film has one identity and a re-encode costs the nudge exactly as it costs the resume position. It is a separate file from the checkpoints because Preferences DataStore rewrites the whole file per edit and serialises those edits, so sharing one would make each writer wait behind the other and would put both features behind one corrupt file. Records are `"<delayMs>:<updatedAtEpochMs>"`, pruned oldest-settled-first at the hundredth, and **validated rather than repaired on read**: a value out of range, off the 25 ms grid, or equal to in-sync is treated as absent, because a bound the viewer never chose silently in force on a film is worse than no memory. In-sync is stored as the *absence* of a record — dialling the nudge back out removes it — so a film that needs no offset leaves no trace and the hundred records are spent on the films that do. Writes are debounced by `AudioDelayMemoryPolicy.SETTLE_QUIET_MS` (400 ms, ten walk hops) through `collectSettledAudioDelay`, so a drag and a 40-hop walk each cost one write for the value the viewer stopped on rather than 25 a second for values they passed through; every value restarts the window, so what it has to outlast is one hop and not the whole 1.56 s walk, and the cast's own teardown flushes whatever the window did not. The `AudioDelayRecorder` mirrors the checkpoint recorder exactly — one write in flight per cast, acknowledged exactly once through the same `drainStoreWrites` loop, a failed write re-offered rather than assumed. On a new cast, `startCast` reads the memory without waiting (the store starts reading at launch and fails open to `Ready`; a cast is not held up for a decoration) and applies it **after** `loadMedia`, which is what resets both ends to zero, as a **single frame** through `PlaybackSession.applyRememberedAudioDelay` rather than a walk: the walk exists to protect a picture already on screen from the drop-to-keyframe branch, and a cast that has decoded nothing yet has no such picture. The recorder is armed with that same value as already-durable, so watching a film at the offset it was left at rewrites nothing. The store is excluded from backup and device transfer for the checkpoints' reason: its hashed keys name MediaStore revisions that exist only on this phone.

The nudge is instrumented as **two halves of one claim**, for the same reason rotation is: no frame carries the value back, so "the phone sent it" and "the picture moved" are separate facts. `[player] audioDelay ms=75` is written on the main thread before the player is touched at all, and says only that a frame arrived and was accepted. `[player] audioDelayShift us=75000` is written from the thread that releases frames, by the renderer that is actually in the array — so the two together separate a command the TV took from a command that reached the picture, and the second appearing under a `ForwardingRenderer` that was never wrapped is the failure it exists to catch. It compares and returns on every other tick; a viewer stepping the value changes it a few times a second at most. The two `command drop` lines listed under [Picture orientation](#picture-orientation) cover `setAudioDelay` too.

**The steady state is free in both directions; a discontinuity is not, and there are two of them.** Media3 holds a frame that lands more than 50 ms early, drops one more than 30 ms late, and past 500 ms late abandons decoded buffers forward to the next keyframe — a visible skip that takes a GOP to recover. So a *change* of shift is paid for once by the picture in proportion to the size of the change, and, less obviously, **every seek at a non-zero delay re-pays it**: after a seek to P the decoder can only supply frames from P while the shifted clock already sits at P±D, so a scrub or a ±10 s tap costs roughly |delay| of dropped frames catching up, or of held picture, depending on the sign. Both are bounded by |delay| and self-correcting, and neither is fixable within this approach — a renderer cannot show frames it does not have. At the far end of the range that seek cost is the whole five seconds, and it is the price of the range rather than a defect in it. It is also why the phone never puts a large jump on the wire: `AudioDelayPolicy.approach` caps any single frame at 250 ms of picture — exactly half the keyframe branch — and `PlaybackSession` walks anything larger as a run of absolute values at 40 ms a hop, so a bound-to-bound slam, a blade tap on the far end of the track, a screen reader setting the value outright and a Reset from a bound all land in 40 hops over 1.56 s at 25 frames a second, which is the rate the channel is already sized for under a scrub. The text renderer is deliberately **not** wrapped, so subtitles stay on the unshifted audio clock and drift against the picture by up to the delay; subtitles transcribe dialogue, so tracking the audio is the right side to be on.

The receiver's committed profile has since caught up: `FlickRenderersFactory`, `AudioDelayVideoRenderer` and `RotationCorrectingVideoRenderer` all appear in both `baseline-prof.txt` and `startup-prof.txt`, as does the sender's `VideoTile`. The residual gap is now on the phone's notification path — `CastMediaNotification`, `CastRemotePlayer` and `CastArtworkCrop` are in neither sender profile, so the first artwork decode and the first notification post run interpreted on `release` until `:sender:generateReleaseBaselineProfile` is re-run with a phone attached. `release` still assembles and still packages the profile already committed; generation is never part of `assemble*` (`automaticGenerationDuringBuild = false`), so a stale profile costs startup AOT coverage, not a build.

`SubtitleTooLargeException` is in the load-error fail-fast set alongside `RedirectRejectedException`. It is not an HTTP verdict but it is just as final — the body has already exceeded the cap, so every retry re-fetches the same oversized file. Media3 routes the subtitle `SingleSampleMediaSource` through the same load policy as the film, so the receiver first preserves those fatal classifications, then gives other text-track failures only one 250 ms retry. The 20-attempt capped LAN policy remains exclusive to non-text media loads.

Panel capability is recorded, never enforced. `DisplayCapabilityPolicy` compares the decoded format against the display's advertised HDR types and its physical mode and logs any shortfall (`panelShortfall hdr:DolbyVision`, `downscaled:3840x2160`) when the video input format becomes known. It does not refuse playback: there is no transcode and no downscale here, so the only alternative to presenting the film anyway is refusing it, and `Display.HdrCapabilities` is under-reported often enough on Android TV that refusing on it would break films that play correctly today. An empty HDR-type list is read as unknown rather than as a shortfall for the same reason. This is separate from the decoder question above, which is enforced.

Refresh-rate matching is **derived state, never a latch**. `preferredWindowRefreshRate(presentingVideo, contentFrameRate)` is the single decision: while the player surface is actually presenting a film and the decoder reports a real cadence, that cadence is applied to both `WindowManager.LayoutParams.preferredRefreshRate` and `Surface.setFrameRate` (`FIXED_SOURCE`, `CHANGE_FRAME_RATE_ALWAYS`), which is what removes 3:2 judder on 23.976/24/25 fps material. In every other state — pairing, idle, settings, an error, and any frame rate that is 0/NaN/infinite — both hints are released by re-applying the platform's `0` sentinel, and the release also runs when the receiver composable leaves composition. Two states neither pin nor release at once. One is the moment a presenting film drops to `None`: the phone's re-cast sends `stop` as its own step before `loadMedia`, so `refreshRateHintDelayMs(filmJustStopped = true)` defers that release by the same 2-second settle, and a re-cast never blanks the panel between films (a real stop releases 2 s late). The other is the **handshake**: a cast arriving over a running film — the next episode — passes through Checking/Preparing while the old film is still decoding under the connecting cover, so `refreshRateHintDelayMs` defers a release by a 2-second settle there. A subtitle change no longer reaches that settle at all: an in-place reload never leaves `Active`, so the hint is simply never released, which is the correct answer for a re-prepare of the very same film. Probe plus prepare on a LAN file lands far inside it, and the ordinary re-cast therefore costs zero mode switches instead of a release and an immediate re-pin at the same cadence — two visible HDMI resyncs for a hint that never changed. It is a settle rather than a hold because the adoption deadline is 18 seconds and a stalled handshake may not keep the panel pinned to a finished film. The pin itself still lands at the first frame and can blank the panel while the Flick card is up; the stage waits that switch out, the card's least time restarts from its settle (see [Stage motion](#stage-motion-house-lights-and-the-resync-wait)), and the film is held at its first frame meanwhile, so the switch costs no film. The previous one-way apply was guarded by `if (fps > 0)`, so when playback ended and the reported frame rate fell to 0 the branch was skipped and the film's hint survived it: the TV was measured sitting on the **pairing** screen with `preferredRefreshRate=24.000002` and a 41.67 ms vsync period, rendering every spring, fade and focus lift in the whole Compose UI in 24 discrete steps a second, for the rest of the process. The rate is deliberately **not** released for interactive chrome over a running film: a display-mode switch on the verified hardware costs a visible resync, and two of them per chrome reveal is worse than chrome animating at the film's own cadence.

### Audio tracks

A film with more than one audio track — dual-language releases, a commentary — can be switched mid-film from the phone or from the TV remote without restarting the cast, and the phone remembers the choice. Before this the TV silently played whatever Media3 picked by default (the container's default flag, then the device language).

**Wire.** Two frames, no capability and no version change, specified in [control-channel.md](design/control-channel.md) §7 with fixtures in [control-v2-fixtures.md](design/control-v2-fixtures.md): TV → phone `audioTracks {t,v,castId,tracks[]}` (each entry exactly `index,lang,name,mime,ch,ok,sel`, at most 16) and phone → TV `setAudioTrack {t,v,castId,index}`. `index` is the track's ordinal among **every** audio track in Media3 `Tracks` order, supported or not, and is the only handle that crosses the wire or survives a reload. `capabilities` stays frozen because it is inside the resume HMAC; safety comes from the phone sending `setAudioTrack` only to a cast it holds a listing for, only for an `ok:true` entry, and from release ordering (phone first, which the in-app update path guarantees), with a bounded reattach resend for the case where an older phone meets a newer TV anyway.

**TV: the listing.** `player/AudioTrackInfo.kt` is pure: `audioTracksFrom(Tracks)` reads every `(group, track)` of `C.TRACK_TYPE_AUDIO`, and the wire builder in `ControlServer.kt` (`audioTrackWireEntries`, `audioTracksFrameFields`) canonicalises it — a language tag not of the shape `[A-Za-z0-9-]{1,35}` becomes `und`; the title goes through the same `normalizeLabel` the wire uses for titles, capped at 60 code points with any trailing space the cap leaves trimmed (the phone compares the value with its own normalisation and refuses the frame on a mismatch) and lone surrogates dropped; a MIME that is not printable ASCII ≤ 64 becomes `unknown`; a channel count outside `0..32` becomes `0`. `controlFrameJson` now builds nested maps as `JSONObject`s by `put` in the map's own order: the platform `org.json` keeps insertion order, so both levels leave in the fixture's key order, and it escapes `/` as `\/`, which every JSON parser reads back unchanged. The JVM unit tests run against the reference `org.json` (added to the receiver's unit-test classpath, as the sender already had), which keeps keys in a `HashMap`, so key order is asserted from the frame's own maps and byte-exactly on the device (`ControlWireSerializationTest`).

**TV: when the listing is sent.** `SessionController` holds the current cast's last listing and offers it to `ControlServer.sendAudioTracks` only once the stage is Active — i.e. after `loadReady` — and then on every change; `ControlServer`'s `AudioTracksFeed` dedupes by full content per cast, always sends a forced listing, and resends the current listing on every reattach answer — an up-to-date phone may have lost the last one with a socket that died silently (a TV-remote pick queued on it, say). The exception is an un-updated phone, which closes its socket on the unknown frame and redials at once: a reattach answered less than 8 s after a listing went out on a *previous* lease is "suspicious", and once a cast has seen two suspicious reattaches every later one resends only a listing that changed since the last emission (so such a phone costs at most three drops per cast: the ready listing plus two resends). Emissions are recorded with the lease they went out on. Every listing is remembered even when no lease can carry it, so the reattach after a dropped socket delivers what changed meanwhile. `loadReady` and the listing are queued on the socket's fair send lock in call order (`emitInOrder`). A socket whose `loadMedia` may be a reattach is held deaf to listings (`Connection.listingsHeld`) from the moment it adopts the cast — the adoption, the hold and the spend of a takeover's inherited cast are one step under `serverLock` and then the feed's monitor, the monitor every listing is decided under — until its answer is on the way; the answer sends `loadAccepted` and `loadReady` and then, in the same coroutine and under the feed's monitor that also releases the hold, reads the feed's CURRENT listing and queues it — so no listing reaches the socket before its `loadReady`, none is lost in the gap, and an older one can never queue behind a newer one. The phone, for its part, treats the next listing after a reattach as a baseline only for about 3 s, so a TV that sends none (the restrained case, or an older TV) never leaves it waiting. An empty listing (a reload's transient `Tracks.EMPTY`, or a film with no audio) is never sent. Every `setAudioTrack` is answered: a pick that changes nothing (already playing, unknown index, unsupported) with an immediate forced listing, an applied one by the listing its own `onTracksChanged` publishes — or, if Media3 publishes none within 1.5 s, by a forced one.

**TV: selection and its lifetime.** `PlayerController.selectAudioTrack` resolves the ordinal against the LIVE `currentTracks`, refuses an unresolvable or unsupported one, and otherwise sets `setTrackTypeDisabled(AUDIO,false)`, `setOverrideForType(TrackSelectionOverride(group, track))` and `setPreferredAudioLanguages(lang)` (not for `und`). The choice belongs to the **cast**: it lives on `PlayerController`, which outlives every ExoPlayer it builds, and the session clears it exactly where it resets the A/V nudge — a genuinely new cast in `onLoadMedia` — and when the session ends (`stop()` also clears the override and the preferred language on the stopped player). A player rebuilt within the cast (the decoded-audio sink rebuild) is built with the chosen language preferred. Backgrounding the TV is not such a rebuild but the end of the cast: `ON_STOP` runs `forceLocalTeardown`, whose `controller.stop()` clears the choice, and sends `tv_backgrounded` with `retryable:false`, so the phone ends the cast (`FlickController.terminal`) instead of reattaching. The track comes back only when the viewer casts the film again, from the phone's per-film memory below, and only if that pick was the viewer's own (recorded). A reattach that finds the film restarted — the hold expired, a network teardown, the TV process died — is where the phone's `finishReattach(restarted = true)` re-sends its `setAudioTrack` (`PlaybackSession.reassertAudioTrack`), as it does the delay and rotation. A pick whose track has no usable language (`und`, blank) clears the preferred language rather than leaving the previous pick's, so a rebuild or reload never opens on the old language and blips back. Media3 keys overrides by `TrackGroup` **equality**, and a reload that adds a sideloaded subtitle wraps the film in a `MergingMediaSource` whose `MergingMediaPeriod` renames every group (`"0:" + id`, and the formats' ids likewise), so an override made before the reload silently stops matching after it. `reconcileAudioChoice` therefore runs on every `onTracksChanged`: a chosen ordinal that resolves, is supported and is not the selected track is re-applied against the current groups (`audioTrack reapply`); one that turned unsupported (the audio route changed) is forgotten, its override and preferred language cleared and Media3 left to pick (`audioTrack forget`). It re-applies only while the selection differs, and setting equal parameters is a no-op in ExoPlayer, so it cannot loop. A listing that is about to be overridden is not published: the phone reads a selection change between two listings as the remote's pick, and would remember a default nobody chose.

**Switching mid-film does not re-buffer.** Verified against the Media3 1.10.1 sources: `ProgressiveMediaPeriod` loads every track into its own `SampleQueue` (unless `ProgressiveMediaSource.Factory.setLoadOnlySelectedTracks`, which the receiver does not set), and `discardBuffer` trims a disabled track's queue only up to the playback position. When the reselection enables the new audio track, `selectTracks` keeps the video stream (`mayRetainStreamFlags`), and for the new stream `seekRequired` stays false because `oldEnabledTrackCount` is non-zero and `SampleQueue.seekTo(positionUs, allowTimeBeyondBuffer = true)` succeeds inside the queue's buffered range; it returns the same position, so `ExoPlayerImplInternal.reselectTracksInternal` sees no discontinuity and only the audio renderer is reset onto the new stream. The audio sink is flushed, so the audio drops out for a moment; the picture, the buffer and the position are untouched. The receiver never seeks or re-prepares for a switch. `AudioDelayRenderer` is unaffected (it shifts the video clock), `audio_silent` is still reported once per cast for a film whose every audio track is unsupported (an unsupported track is never selected by a pick), and the subtitle, rotation and video-support work in `onTracksChanged` is unchanged.

**TV remote.** An **Audio** key — glyph-only, to keep the left pair inside its weighted half of the control row so the play key stays on the screen's centre line — sits next to Subtitles and appears only for a film with two or more audio tracks. It opens `AudioPanel`, the subtitles panel's sibling at the same width, reveal, focus and Back rules: rows are the language's endonym (else the track's title, else "Track N"), a meta line of title (when the headline is the language, so two tracks in one language differ) · format · channels, and a check on the playing track; a track this TV cannot play is dimmed, says "Not supported on this TV" and is out of the focus order. A pick goes through `SessionController.onSelectAudioTrack`, so it becomes the cast's choice and reaches the phone as a listing.

**Phone.** `ControlFrameSchema` validates `audioTracks` strictly at both levels (exact keys, every bound, `index` equal to position, at most one `sel`, a non-empty `name` equal to `ControlProtocolV2.normalizedLabel(name, 60)`), and `StrictControlJson` now refuses a duplicate key in any object at any depth (Android's `org.json` silently keeps the last one). `PlaybackSession` exposes the current cast's listing plus a pending pick, kept across a reattach of the same cast and cleared for a new cast; `setAudioTrack` is sent only with a listing for the current cast and only for an `ok` entry, and a pick unconfirmed after 4 s clears with a short message that the TV did not switch. After a reattach on which the TV restarted the film, a chosen track is re-sent, as the delay and rotation are. The Now Playing **Audio** segment opens the same sheet, now titled "Audio", with a **Track** section above the sync controls when the listing has two or more entries. The choice is remembered in its own DataStore — per film by the audio-delay memory's fingerprint (`index, lang, name, mime, ch`) and per show by language — recorded only when a listing confirms a selection change (a phone pick, or a change the TV remote made between two listings; not the TV's initial default and not a change forced by the old track turning `ok:false`), and applied once per cast on its first listing when nobody has picked yet.

**Logs to read.** TV: `[player] audioTracks n=… sel=… ok=…` (listing changed), `[player] audioTrack select index=… via=phone|remote lang=… mime=… ch=…`, `[player] audioTrack drop reason=unknown_index|unsupported|already_selected|no_player`, `[player] audioTrack reapply …` / `audioTrack forget … reason=unsupported`, `[cast] audioTrack answer reason=unconfirmed`, `[ws] audioTracks emit n=… sel=… ok=… forced=false|true|reattach castIdFp=…` , `[ws] audioTracks drop reason=no_lease|reattaching` `[ws] audioTracks skip reason=reattach_unchanged` (a restrained reattach) and `[ws] audioTracks skip reason=no_listing` (a reattach to a cast with no listing yet, such as a film without audio tracks or one still loading). Track titles are file metadata, like film titles, and are never logged. On the device, `AudioTracksDeviceTest` (CI: `.github/workflows/audio-tracks-device.yml`) plays a 5-second two-AAC-track MP4 through a real ExoPlayer, switches tracks mid-play and proves the choice survives an in-place merging reload through `reconcileAudioChoice`'s re-apply (the pick's preferred language is taken off the player first, so nothing else could restore it); it fails on a player left buffering, idle or in error, tolerating only the emulator's audio-clock stall (READY with the position frozen).

### Stage motion: house lights, the tunnel and the resync wait

Every stage seam — launch, a cast arriving, the first frame, a cast ending, a fault — is
drawn as the light of a projection room. The handshake itself is the **tunnel**: the room
falls into a blue hyperspace tunnel with a glowing window at its far end that keeps
approaching while the cast arrives; the film starts playing behind that window, which becomes
a porthole onto it, and the porthole then flies open to fill the screen. `ReceiverApp`'s root
box stacks, bottom to top:

1. `StageFilmLayers`: the player surface, hosted **once** for the whole cast — composed at one
   place from `Checking` to the end of `Active`, never moved — and, at `Active`, the
   `PlaybackScreen` over it (with `drawsCanvas = false`, since the film is beneath it) plus the
   metrics overlay. The video's view is never scaled, moved or faded: it is always the
   full-size film.
2. The non-video shell: `None` and `Error` as one `AnimatedContent` (Standby ↔ Fault
   crossfades, no travel), composed only while a live or retained face exists. A retained face
   covers the freshly made, still-black player view until the tunnel is over it.
3. `HouseLights` (`ui/components/HouseLights.kt`), bottom to top: the tunnel (an
   `AndroidView`, opaque but for its porthole), the draw-only curtain, and the tunnel's overlay
   (the bezel round the porthole, the copy and the flash).
4. The rename dialog, in its own window. A cast arriving removes it from composition outright,
   so its own drawn exit never runs. The dialog window therefore keeps a platform exit
   animation (`Animation.Flick.RenameDialog`: no enter, a 150 ms alpha-only `decelerate_quad`
   fade out); under reduced motion it has none.

**One surface per cast.** The player surface used to be `movableContentOf`, moved from the
handshake's `ConnectingScreen` into `PlaybackScreen` at `Active`. Moving an `AndroidView` to
another parent detaches it from the window, and a detached `SurfaceView` destroys its surface:
on the emulator the move logs `destroyed, detached, attached, created, changed`, and on the TV
it showed as two or three `MediaCodec: setting surface generation` within 250 ms of the first
frame on every cast — a dropped picture, and for Dolby Vision a re-bound pipeline, just as the
film arrives. `StageFilmLayers` keeps the surface's composition group in one place across
Checking → Preparing → Active (`StageFilmHostTest`), and `PlayerSurface` logs its life under
`[surface]` (`view attached`, `created`, `changed w=… h=…`, `destroyed`, `view detached`): a
healthy cast shows one creation and nothing more until it ends.

The root box's background is the lit room only at `None` and `Error`; from the handshake on it
is `FlickColor.Canvas`, the dark a summoned tunnel rises out of.

**The curtain** is two numbers per move: aperture `p` (1 = open, nothing drawn; 0 = closed)
and density `d`, the alpha of `FlickColor.Canvas`. With `d ≤ 0.004` or `p ≥ 0.999` nothing is
drawn; with `p ≤ 0.001` it is one uniform rect at `d`; in between it is a screen-shaped radial
hole — a framework `RadialGradient` with a clear core to `APERTURE_CORE` 0.35 and then a
smoothstep ramp (`3t² − 2t³`, 8 even steps) from the core to full density at 1, drawn scaled by
`apertureScale(p) = 4.2 p` and painted with `isDither = true`, because a dark gradient that wide
bands; the smoothstep leaves no Mach-band knee at the core or the rim, which linear stops did. At full open the core reaches the corners (0.35 × 4.2 ≥ √2); as `p → 0` the lit pool
shrinks to nothing rather than popping. `houseMove(from, to, …)` seeds every stage's curtain
from wherever the outgoing one actually is, so an interrupted move continues instead of
restarting:

| Seam | Move | What is seen |
| --- | --- | --- |
| first composition at Room | Launch | seeded closed (identical to the window background), opens from the centre on `pictureUp()` 640 ms |
| Room/Fault → Handshake | LightsDown | the outgoing face is retained, frozen and non-interactive, under the tunnel; the tunnel fades in over it (`TUNNEL_FADE_IN_MS` 360), and a curtain still drawing anything (a launch not yet open, a fault still dissolving, or an offstage seam's opaque Canvas) gives way to it over the same span; then `onLightsDown` drops the retained face and the curtain rests empty and closed `(0, 0)`. A seam seeded closed and fully dense (offstage, or a first composition into the handshake) calls `onLightsDown` at once |
| Handshake → Film | PictureUp | the resync wait and the tunnel's least time on screen, in parallel; then the film is released, and once its frames reach the screen the porthole's pane gives way to it; the porthole flies open after the dwell (see *The tunnel* below) |
| Film → Handshake | VeilIn (re-cast) | the tunnel closes in on the paused, full-size film — the porthole shrinking from the whole screen to the window over `tunnelShrink()` 600 ms — while the curtain, seeded at `d = max(the dim PlaybackScreen drew over the last Active frame, a mid-lift veil)`, clears to nothing over the same span; the pane then lights over the old film (`TUNNEL_FILM_IN_MS` 240) |
| Handshake/Film → Room | LightsUpRoom | the live standby composes interactive under a closed curtain; the tunnel's overlay leaves on `filmExit()` over it and the show is retired; the resync wait; `p` 0 → 1 on `pictureUp()`. From a handshake still rising it seeds from the live aperture, so a cancel in its first frames starts at `p` ≈ 1 and draws nothing |
| Handshake/Film → Fault | LightsUpFault | same seeding, exit and wait, then a uniform `d` 1 → 0 on `crossDissolve()` — the aperture never moves for a fault |
| Room ↔ Fault | Rest | none; the shell crossfades |

**The tunnel.** All of its constants are in `FlickMotion` (motion) and `HouseLights.kt`
(geometry). The stage is the 960 × 540 dp screen with the vanishing point at
`TUNNEL_VANISH_Y` 0.42 of its height; the window is `TUNNEL_WINDOW_FRACTION` 0.3 of the stage
on each axis (288 × 162 dp), centred across it on the vanishing point, with a corner of
`TUNNEL_WINDOW_CORNER` 4 % of its width.

*What it is drawn with.* One draw lambda (`TunnelBackdrop`: `drawWithCache` + `onDrawBehind`
on a `graphicsLayer()` of its own) of plain GPU ops, reading the tunnel's frame clock and
animatables only in the draw phase, so a frame of it re-records that one lambda and nothing
recomposes:

- the wash: one full-screen rect with a cached radial `Brush` (`TunnelWashCore` #1F3AA8 →
  `TunnelWashMid` #0B1640 at 0.45 → Canvas at 0.75 of the stage width), and the glow 2.2 × the
  window (`TunnelGlow*`), a radial-gradient circle squashed to 16:9;
- a halo of two soft outlines breathing round the window (scale 1 ↔ 1.05 over 900 ms each way);
- seven 16:9 rounded-rect ring strokes growing as `1 + 4.2 q²` over a 3.1 s life, alpha rising
  over the first 12 % of `q` and falling linearly to 0, stroke 1.5 → 3, one ring amber;
- ten round-capped streak lines squashed `y × 0.7` about the vanishing point, travelling with
  `q²`, 20 → 72 long, white / #9FC0FF / amber;
- the porthole's pane before the film shows: an opaque `TunnelPortholeBase` rounded rect, one unit
  larger than the porthole all round, lit by a `TunnelPortholeLight` radial gradient.

Lengths are in stage units (the 960 × 540 dp screen) scaled to pixels at draw. Each ring and
streak loops on its own period from its own phase (`tunnelLoopAt`), wrapping where its alpha is
0, so the tunnel is full from its first frame; everything fades in over `TUNNEL_FADE_IN_MS` 360,
decelerating, from the tunnel's first drawn frame. Every alpha is per op: no `saveLayer`, no
offscreen layer, no bitmap, no vector drawable.

*Why not on the RenderThread.* The tunnel was first a set of `AnimatedVectorDrawable`s, the one
public animation that keeps running on the RenderThread while the main thread is blocked. On
the Google TV Streamer that cost more than it saved: a vector drawable animating on the
RenderThread is re-rasterised on the CPU and re-uploaded every frame (`VectorDrawable repaint
960x540` 3.5 ms and two `Texture upload` of 2.3 ms each per frame in the dwell, more in the
wait), so the RenderThread ran at 13–18 ms a frame and backed up the main thread into
`postAndWait`. The main thread is quiet during the show (3.6 ms a frame in the dwell), so the
tunnel now draws on it, with GPU-native ops only. On the API 36 emulator, traced through a
real-time show (`atrace gfx view`): no `VectorDrawable`, no per-frame `Texture upload` and no
`flush layers` from the cue to the settle; RenderThread work per frame (`DrawFrame` less the
swap) about 1–2 ms on average, UI `doFrame` work about 2–3 ms (p90 about 3 ms), GPU p50 2 ms
and p90 3 ms, with spikes only at the stage seams' compositions. The chrome's scrims fading in
after the settle are the show's first `flush layers`.

- **The approach.** The window grows from `TUNNEL_APPROACH_FROM` 0.55 of its size toward its
  whole as `1 − e^(−t/1.6 s)` (`tunnelApproach`), never stopping on a long handshake; rings,
  halo, streaks, pane, porthole and bezel all read the same value off the frame clock. The copy
  sits under the window's full size, which the approach never exceeds, and it has faded before
  the expansion takes the window past it.
- **The porthole is a clip** (the fallback window; see *The snapshot window* below). Once the film is released, the wash and the loop are drawn under
  `clipOutPath` of one rounded rect (`tunnelCutout`, rebuilt in a reused path), so nothing of
  the tunnel is drawn inside it and the film's view shows through exactly as it is: its
  surface or, for a turned film, its texture inside the window, with its letterbox and its
  captions. A rounded-rect difference clip is applied analytically (traced: no clip mask, no
  per-frame upload). A `BlendMode.Clear` hole was tried and dropped: it erased a turned film's
  texture, the captions and the letterbox inside the porthole. The bezel is one analytic stroked
  rounded rect, concentric with the porthole (an even-odd path bezel was rendered to a mask and
  uploaded every frame). The draw allocates nothing per frame: strokes and lines go through one
  reused `Paint`, the cutout through one reused array.
- **Nothing heavy composes during the show.** `StageFilmLayers` holds the `PlaybackScreen` back
  until the show has handed the screen over (`playbackReady = !FilmStaging.staged`), so the
  Active seam's frame recomposes only the stage change: traced on the emulator's debug build it
  fell from 16.6 ms (11.4 ms of recomposition) to 9.0 ms (3.3 ms). The playback screen then
  composes at the settle, with the chrome it brings up anyway, after the film has the screen.
- **Everything else** — the pane giving way, the dwell, the expansion, the tunnel rushing past,
  the flash and the copy — is main-thread motion on Compose's clock, started only once the
  seam's own composition has landed (the first frame waits two frames after `Active`). The
  bezel and the flash each sit on a `graphicsLayer()` of their own, so their per-frame redraws
  stop there instead of re-recording the copy or the rest of the tree. The stage tests drive
  all of it on a paused clock.

*Why a porthole.* On the Google TV Streamer a video layer at any scale but 1 leaves the
hardware composer for the MediaTek MDP blitter (`hwcomposer: [DP] layer[N] use MDP: 1`): the
first scaled Dolby Vision frame waited a second (`wait_release … [1001.1 ms]`), then about 20 fps,
so a scaled film showed as a black window and its growth landed as a snap. The film is
therefore never transformed: it plays full-size behind the tunnel.

*The snapshot window.* The window shows the film's **whole** frame, letterbox and all, shrunk
— not a crop. `FilmSnapshots` copies the live film with `PixelCopy.request(SurfaceView, …)` on a
thread of its own (`flick-snapshot`) every `SNAPSHOT_INTERVAL_MS` 83 ms (about 12 a second) into
three reused bitmaps `SNAPSHOT_WIDTH` 640 wide at the surface's own aspect (640 × 267 for a
scope film; the one constant to tune on the TV), never writing the one on screen or the one
before it, and dropped when the show is retired. Each copy is placed at the surface's rect
within the player's view — kept in step by a layout listener, so a later re-layout cannot
misalign the letterbox — and the player's black fills the frame around it, never under it. The tunnel is opaque everywhere during the
show; the draw clips one rounded rect (the window, on today's approach and expansion curve) and
draws the latest copy into it with filtering, so the main thread's cost is one `drawBitmap`;
the RenderThread uploads the ~1.5 MB copy when it changes. The lit pane gives way over 240 ms
only when the first copy has landed, so the window is never empty. The tunnel round the window
fades on the expansion's time, so it is gone at the landing (`e` = 1); there the copy covers
the screen and fades over the live film right behind it over `TUNNEL_HANDOVER_MS` 120, with
per-op alpha, and copying stops. It also stops on every other way out (retire, dismiss,
re-cast, reduced motion, dispose), and after `SNAPSHOT_LOST_AFTER` 3 failed copies in a row (the
surface gone, a turn, a stop), when the window carries on as a porthole. It is started once the
film is released and its frames are flowing. An SDR film's first copy is taken whatever it
shows — films and logo cards open on black, and a black window zooming in is the truth. An
HDR10/HLG film keeps the pane up and keeps copying until a copy has a mean luma over
`SNAPSHOT_HDR_LUMA` 0.01 (each is logged until then); the time that takes comes out of the
dwell, so the show's length is bounded. It is decided once a cast, falling back to the porthole
below when:

- the film is Dolby Vision (`PictureColour.DolbyVision`): its picture is in the display's video
  layer and a readback is not its colours;
- HDR10/HLG and `SNAPSHOT_HDR` is false (true for now: the readback may tone-map, and the first
  copy's mean luma is logged to judge it on the TV);
- the film plays on a texture (a turned film): `TextureView.getBitmap` is a synchronous GPU
  readback on the main thread, 2.6 ms on average and 3.9 ms at worst on the emulator, on the
  thread the tunnel animates on;
- there is no surface or view to copy, the first copy fails, an SDR film's first copy takes
  longer than `SNAPSHOT_FIRST_WAIT_MS` 250 ms, or an HDR film shows no picture within the dwell.

`PixelCopy` reads the surface back on the app's RenderThread (`copySurfaceInto`). Traced on the
emulator at 640 wide: the readback averaged 0.95 ms (max 3.9 ms), the copy's upload 0.07 ms,
and the RenderThread's work on a frame carrying a copy 0.92 ms on average (p90 0.94 ms) against
0.65 ms on the others; the main thread's stayed about 2 ms. The log carries `[snapshot] copy
latencyMs=… tookMs=… luma=… size=… hdr=… accepted=…`, `[snapshot] fallback reason=…`, `[snapshot] lost after … failed copies` and `[snapshot]
stop copies=… avgMs=… maxMs=… failures=…`, and `[stage] tunnel film shown window=snapshot|porthole`.

| Phase | Motion |
| --- | --- |
| cue (`Checking` composed) | once the window is on screen (`awaitOnScreen`, `WindowEntrance`), the tunnel starts and its first drawn frame is stamped; the window starts its approach at 0.55 of its size; the copy (headline + `connecting_detail`, 560 dp wide, 28 dp under the window's full size) fades in 300 ms later over 400 ms |
| waiting | the loop and the approach run for as long as the TV takes; the lit pane fills the porthole |
| first frame (`Active`) | the resync wait and the tunnel's least time on screen (`TUNNEL_MIN_SHOWN_MS` 1 100 from its first frame), in parallel |
| film released | `onPictureUp` releases the held film, which **plays**, with sound, behind the pane |
| film in | once the film has rendered two more frames (`awaitFilmFlowing`: the decoder's `renderedOutputBufferCount`, polled each frame, at most 500 ms) and, in a snapshot window, its first copy has landed, the pane crossfades to the film over `TUNNEL_FILM_IN_MS` 240 and the bezel comes in; the copy leaves over 400 |
| dwell | `TUNNEL_DWELL_MS` 1 200 with the film playing in the porthole and the window still approaching; any key ends it |
| expansion | `tunnelExpand()` 640 ms, `cubic-bezier(.5,0,.85,.75)`, laid over the approach: it leaves with no speed of its own, so the window carries on at the approach's speed, then accelerates toward the screen's edges, its centre gliding from the vanishing point to the screen's and its corners squaring. Its final slope of 5/3 keeps the last frames to about 17 dp of edge travel each at 60 Hz (`HouseLightsPlanTest` bounds the last 150 ms at 25 dp a frame, and the 24 Hz equivalent), so it never jumps onto the screen's edges. The tunnel's rush (scale 1 → 2.6 about the vanishing point) and fade run on the expansion's **time**, not the porthole's eased travel, fading over its last 30 % (192 ms); a white flash snaps to 0.35 and decays over the first half; the bezel leaves in 180 ms. `TUNNEL_SETTLE_MS` 80 later the show is retired and `onPictureSettled` runs |
| cancel, fault, lights up, Rest | the overlay leaves on `filmExit()` and the show is retired under the curtain |
| re-cast (VeilIn) | the porthole closes in on the old film (above), then waiting as from the cue |

**The show belongs to the tunnel, not to the seam.** Starting the loop and stamping its first
frame run in `HouseLights`' own `rememberCoroutineScope()` (`Tunnel.entrance`), so a first frame
landing while the tunnel is still waiting for the window joins it instead of restarting it, and a
first frame that beat the cue starts it there. A seam that cuts a show short — a re-cast in
its hold, dwell or expansion, or a stop and re-cast before its exit fade ends — leaves the loop
running, and the next handshake takes it on whole (`resumeTunnel`): presence back to 1 and the
flash to 0, the copy faded in again; LightsDown closes the porthole and lights the pane at
once, and VeilIn closes it from wherever it had opened to, so it never widens on the way back.
The least time counts from the first **drawn** frame (`withFrameMillis`), not the cue, because
the main thread can be held between the two by the previous player's synchronous release; and
it counts only while the panel is showing: a display-mode change that lands after the tunnel
started, or whose `RESYNC_GRACE_MS` was still running when it did, restarts it from that
change's settle (`tunnelShownSinceMs`), and the wait re-reads it on every change. The pin made
at the first frame is the usual case, so a hold that already had its time and then saw the
reveal wait out a switch checks again before the film appears, unless a key ended that wait.
All of it stays inside `STAGE_HOLD_CAP_MS` from the seam, and any key ends it. A re-cast whose
first frame lands while the porthole is still closing finishes that leg (240 ms) and lights the
pane before waiting, so the new film's held first frame is never shown before its time. While
the show is up the house lights are staging the film (`FilmStaging.staged`, set by the tunnel
itself, so a settle fallback firing mid-show cannot end it): `PlaybackScreen(staged = true)`
draws no dim (which eases in afterwards rather than stepping), no buffering plate and no seek
burst, and `ReceiverApp` keeps the chrome and the metrics HUD down, because the tunnel over them
would leave them showing only through the porthole.

**No film is spent before the window.** The hold would otherwise cost the opening second or two of
the film: `playStartup` used to prepare with `playWhenReady = true`, so the audio played and
the film's clock ran unseen while the tunnel had its time. It now prepares **paused**.
The first frame still renders and still fires `onRenderedFirstFrame` — the renderer of the
playing period is enabled with `mayRenderStartOfStream`, which releases that frame before the
renderer starts, exactly as a paused seek shows its frame — so `loadReady`, `startupMs`, the
Active stage and the phone's own animation all happen at the same moment as before. The film
sits at its decoded first frame, at exactly the requested start position (a resume included),
and keeps filling its buffer. `HouseLights`' `onPictureUp` calls `PlayerController.onPictureUp`,
which starts it as it appears in the window; every path into Film calls it, including the reduced-motion, offstage and
lit-to-Film snaps. `PictureHold` is the state: while held, the viewer's play, pause and toggle
(the remote, the phone's `play`/`pause`, and a media button reaching the `MediaSession`, which
is caught in `onPlayWhenReadyChanged`) are recorded rather than applied, so a pause pressed
during the tunnel is honoured at release. A steady-state recovery or a frozen-picture re-prepare
inside the hold keeps the film at its frame (`gate`), and an audio-sink rebuild, a rotation
re-prepare, a subtitle drop or an in-place subtitle reload carries the player's own paused state
across, so each of them stays held too. `readPlaybackState` reports a held, READY film by that intent — `playing` and phase
`Playing` unless paused — so the remote's toggle and the phone read the film as starting, not
paused. A film in the middle of a phone drag reports `playing` by intent the same way (see
[Dragging the phone's progress bar](#dragging-the-phones-progress-bar)). A paused, READY player opens no stall window and is not sampled by the frozen-picture
or turn watchdogs, so the hold is never counted as buffering. The safety net is
`PICTURE_HOLD_CAP_MS` 3 500 from the first frame (`playbackMayStart`): a second past the stage's
own cap, so it only fires when the release was lost (a composition not drawing, a seam cancelled
under it), and playback can never hang. `onStop` inside the hold ends it and keeps the viewer's
intent for `onStart`; `stop`, `play` and `release` clear it, and the next `playStartup` re-arms
it. `reloadInPlace` outside the hold is untouched and never pauses. The log carries
`[player] pictureHold release reason=pictureUp|cap play=… heldMs=…`.

The phone re-casts as `stop` then `loadMedia`, so a re-cast usually reaches the TV as
Film → Room → Handshake within a few hundred milliseconds. Film → Room seeds closed and fully
dense, so the tunnel rises over the dark at once. The refresh-rate release at that `None` is
deferred by the same 2-second settle as a handshake (`refreshRateHintDelayMs(filmJustStopped = true)`),
so the tunnel is not thrown into an HDMI resync at the stop and a second one when the next film
re-pins; the settle runs on into the handshake. A stop with nothing behind it releases 2 s late.
The startup itself is unchanged: the previous player is still released synchronously in
`playStartup`, before the new one prepares, because the hardware Dolby Vision decoder is not
known to allow a second instance and the rotation reset after it needs the old playback thread
joined; `[main] playStartup` logs what that costs.

The tunnel logs its life alongside the hold line, all under `[stage]` (`move` once per seam):

```
[stage] move from=Room to=Handshake kind=LightsDown
[stage] tunnel start sinceSeamMs=18
[stage] move from=Handshake to=Film kind=PictureUp
[stage] tunnel pictureUp up=true running=true shownMs=840
[stage] hold kind=Reveal rateWaitMs=0 waitedMs=0 reason=NoSwitch requestedHz=60.0 physicalHz=60.0 restHz=60.0
[stage] tunnel hold reason=shown waitedMs=262
[player] pictureHold release reason=pictureUp play=true heldMs=290
[stage] tunnel film released sinceSeamMs=268
[stage] film flowing frames=2 waitedMs=84 timedOut=false
[stage] tunnel film shown sinceSeamMs=352
[stage] tunnel dwell end reason=time sinceSeamMs=1470
[stage] tunnel expand start sinceSeamMs=1470
[stage] tunnel expand done tookMs=722
```

`tunnel waited for window waitedMs=…` marks a summoned cast that waited out the open animation;
`tunnel film withdrawn` the end of a re-cast's leg back into the window; `tunnel dismiss
covered=…` any other exit. `tunnel hold` ends `shown`, `key` or `cap`; `tunnel dwell end`
`time` or `key`. `HouseLights(leastShownMs = 0)` drops the least time; only `StageMotionTest`
uses it, to judge the resync hold on its own.

The aperture is drawn only with no film visible, and lights-up opens it only after the resync
hold, so it normally runs at the rest rate. It can still run at the film's cadence, or into the
switch's blank, when a key, `STAGE_HOLD_CAP_MS` or an unseen switch (`NoChangeSeen`) ends that
hold first. Launch is never held and runs at whatever rate the panel is in. The film's dwell and
expansion run after the switch to the film's cadence, so a 24p film's window takes the screen at
24 Hz, as the old handshake card's expansion did; only the loop before the first frame runs at the rest rate.
Under reduced motion there is no tunnel: every move is a snap to `houseRest(stage)` — for
Handshake the 82 % veil over the film's view, full screen, with the copy shown — and the
callbacks the destination needs fire at once — `onLightsDown` for Handshake; `onLightsDown`,
`onPictureUp` and `onPictureSettled` for Film; none for Room or Fault — exactly the old cut.

**The resync wait.** Pinning the film's cadence can make the panel blank for an HDMI mode
switch; revealing into that blank throws the lift away. `rememberDisplayCadence(window)` is a
passive `DisplayListener` that reports the physical mode (`display.mode.refreshRate`, never
`getRefreshRate()`), the unpinned rest rate, and each mode change; it never writes a hint and
never polls. A reveal is pending when a change landed within `RESYNC_GRACE_MS` 500 of the seam,
or when the display cannot show the content cadence as it stands and `switchBlanks` says the
switch to one that can is not seamless (the user's match-content preference of *never* or
*seamless only*, or a seamless alternative mode, all mean no blank). A lights-up is pending when a
change landed within `RESYNC_GRACE_MS` of the seam, or while the physical rate differs from the
rest rate. The film's rate reaches the stage up to one 2 Hz snapshot period after `Active`, so
a reveal whose rate is still unknown first waits up to `RATE_KNOWN_WAIT_MS` 600 (key-cancellable)
for a known rate before it decides whether to hold; a rate that never arrives reveals at the end
of that wait. The rate the reveal decides on is a `RateSample` — the cast id under
`Preparing`/`Active` plus the frame rate, written in the same 2 Hz tick as the snapshot — read
through `freshRevealRate`, so a rate left over from the previous film, or sampled before this
cast went `Active`, counts as unknown. A re-cast whose rate never arrives still holds over a
switch made at the seam (the old pin released): with no rate, a change within
`RESYNC_GRACE_MS` of the seam is still pending. A reveal whose rate was unknown at the seam
also holds when the release made at the seam (the panel was still pinned off its rest rate)
has not been reported by the time the rate lands, and likewise when the pin is given up on the
first tick after the seam, because the snapshot at the seam still held the previous film's rate
and the new film reports none. Whether the seam released the pin is keyed on the pin actually
requested of the window (HouseLights' `pinnedRate`, read once at the edge and again after the
rate wait), not on the cast-tagged rate being unknown: a same-cadence re-cast whose window
stays pinned releases nothing, so a late rate reveals at once. When the pin was released, the
release is treated as pending, so the
`Settled` → `switchStillOwed` → `awaitOwedSwitch` chain waits out both the release and the
re-pin, within the cap. `stageHold` then waits until the observed change
+ `RESYNC_GRACE_MS`, or `SWITCH_EXPECT_WINDOW_MS` 500 — counted from when the rate became known,
because that is when the pin is written — for a change that has not been seen yet, and never
past `STAGE_HOLD_CAP_MS` 2 500 from the seam, which includes the rate wait. Any remote key ends it at once (the key
is still dispatched as normal). Only pixels and the film's clock wait: the stage, the first
frame, `loadReady`, the 18 s deadline and every key are untouched, and the film itself is held
paused at its first frame until the release (see above), so nothing of it plays unseen. A re-cast can switch twice — release the old pin
at the seam, re-pin once the rate lands — so a hold that ends `Settled` checks again
(`switchStillOwed`): while the panel still cannot show the film's rate and the pin would blank,
`awaitOwedSwitch` waits once more, up to `SWITCH_EXPECT_WINDOW_MS` for a newer switch and then
out its `RESYNC_GRACE_MS`, all within the cap and ended by any key; the whole wait logs as one
line. `NoChangeSeen`, `Cap` and `KeyPressed` holds are never extended. Each hold logs one line:

```
[stage] hold kind=Reveal rateWaitMs=0 waitedMs=512 reason=Settled requestedHz=23.976 physicalHz=24.0 restHz=60.0
```

`kind` is `Reveal` or `Rest`; `reason` is `NoSwitch`, `Settled`, `NoChangeSeen`, `Cap` or
`KeyPressed`; `rateWaitMs` is how long the reveal waited for the film's rate before that. To tune the constants, film the TV at 240 fps through a cast start and a cast end
and step it against the log: `RESYNC_GRACE_MS` must cover the gap between the mode-change
callback and the panel's first stable frame, and `SWITCH_EXPECT_WINDOW_MS` the gap between the
seam and the callback. A `Cap` or `NoChangeSeen` reason on a switch that did happen means one of
them is short.

**Accepted cuts**, named so nobody fixes them by touching the surface. At cast end and on a
fault the film cuts to Canvas on the first frame, because the surface is dropped with the
stage; the curtain then holds the room dark through the wait and lights it. At a re-cast over a
running film the old chrome and scrims dispose on the first frame while the curtain carries the
outgoing dim.

**The picture settles before the chrome speaks.** `onPictureUp` bumps `pictureUpEpoch`, which
re-arms the 4-second auto-hide so the chrome's countdown starts as the picture appears rather
than while it was still in the tunnel, and settling re-arms it once more. `onPictureSettled`
marks the cast's picture settled (with a `REVEAL_SETTLE_FALLBACK_MS` 6 000 fallback, past the
stage hold's cap, the dwell and the expansion), and only then do
the silent-audio notice, band notice and orientation hint become eligible (`filmVisible`).

**The retained face.** While the tunnel rises the outgoing Idle, Pair, Settings or Error face
stays composed under it so the room falls into the tunnel instead of vanishing. It is
provided `LocalShellRetained = true`: its loops freeze in place, it issues no focus request,
and its host has `canFocus = false` and cleared semantics. The host's `canFocus` stops at the
first focus group beneath it: a `LazyColumn` or any scroll container is one, so rows inside it
would still take focus and DPAD_CENTER would fire a control the viewer no longer sees. So the
host also provides `LocalShellInteractive = false`, both to a retained face and to any face whose
exit transition is running, and every focusable control on a shell face must read it where it
takes focus, and may only ever clear it: read the local during composition
(`val shellInteractive = LocalShellInteractive.current`, since the `focusProperties` lambda is
not composable), then gate with `Modifier.focusProperties { if (!shellInteractive) canFocus = false }`.
focusProperties blocks run from the focus target outward and the outermost assignment wins, so
a `canFocus = true` write, including `canFocus = LocalShellInteractive.current`, would undo an
inner guard's `false`, such as a disabled key's or the outgoing Pair action row's. `FlickTvButton`
uses this clear-only form, and `FlickTvRow` and `FlickTvIconButton` inherit it; a control that
bypasses them must do it itself (see
`SettingsScreenFocusTest.settings_rows_let_go_of_focus_once_a_cast_stage_takes_the_shell` and
`StandbyExitFocusTest`).
`onLightsDown` releases the retained face once the tunnel is opaque over it,
with `RETAINED_SHELL_LIMIT_MS` 1 500 as a safety net, so a pairing code on screen at the seam
is exposed for at most that long, dimming, and is never interactive. A return to standby always
composes a fresh face.

**Offstage compositions.** A composition made while the app is stopped (`ON_STOP` until the
first composition after `ON_START`) is offstage: nothing is on screen to carry across, and
frames are paused, so a transition started then would freeze at its first frame. The shell
retains no face and rebuilds without a transition, keyed so a crossfade begun while stopped is
thrown away. A cast planned offstage — a summoned one — opens dark: the curtain is seeded closed
and fully dense, `onLightsDown` fires at once, and once the window is on screen the tunnel rises
as the curtain clears.

**The heard ring.** When `seeking` falls on the scrub bar, one amber ring radiates from the
playhead — born at 11 dp at alpha 0, about 13 dp and lit by 158 ms, gone by 720 ms on
`tvBurstAlpha()`; its radius runs 11 → 17 dp on `tvBurstReach()` (720 ms, `chromeFade`), so it
is still growing as it fades — but only if the seek really landed. `seekLandingConfirmed(target,
origin, confirmed)` is a local mirror of `SeekReconciler`'s private predicate: the confirmed
clock is within `SeekReconciler.TOLERANCE_MS` of the target latched while the seek was in
flight, or has passed it in the seek's direction. The 1.5 s deadline and teardown also end
`seeking` without a report, and they draw nothing. Two alternating slots mean a quick second
landing retires the first ring on `fastStateEffects` instead of cutting it. Reduced motion
draws no ring. When the scrub bar holds focus its own §3 ring occupies out to 14.5 dp, so a
ring fired then starts at 16.5 dp (`FocusedLandingRingStart` = 8 dp knob +
`FlickFocusRingOffset` 4.5 + ring half-width 1 + contour 1 + landing half-stroke 1 + landing
contour 1) and travels the same 6 dp, 16.5 → 22.5 dp. The offset is fixed per ring when it
fires, so a focus change mid-ring cannot make its radius jump.

Playback chrome is a glass transport panel anchored inside the 5% TV-safe inset, not a full-width bottom bar: the media title is a single ellipsized 34sp line, timecode is 20sp tabular mono, transport targets are 52dp/66dp with 26dp/35dp seek and play glyphs, and the movie frame stays visible behind lighter pause/seek/buffering dimming. The top and bottom scrims are gradients that fade in and out with the chrome rather than permanently overlaying the film. The panel is **glass without a blur**: the film is on a `SurfaceView`, which no backdrop effect can sample, and a live blur over 4K on the verified MediaTek GPU is exactly the frame budget direct-play exists to protect — so `glassChrome` keeps the 34% fill and buys the other three things that make the phone's chrome read as glass, a 168° raking sheen, an 18dp uncoloured drop shadow (black lifts the pane off a bright frame and costs nothing over a dark one) and the cool hairline. The sheen's stops are fractions of **its own axis**, not of the panel's height: `angledSheen` lays its gradient line corner to corner along the 168° direction, so on a panel 864dp wide and ~207dp tall the horizontal term is nearly half that line's length and a stop is a distance from the top-left corner. `CHROME_SHEEN_LIP_END` and `CHROME_SHEEN_FOOT_START` are what hold the two bright stops inside the panel's own 21/18dp padding under that reading; what is left to fall on ink is the single constant `ChromeSheenOverInk`, which `PlaybackContrastTest` composites over every row of the panel before measuring it. Focus is a detached amber ring drawn outside the element bounds, so focusing a control never reflows its row; the play key takes the white ring because amber on amber would vanish, and the scrub bar draws its ring around the knob rather than around a 700dp span. **The play key sits on the screen's exact centre line**: the control row is three children — a weighted box holding the subtitles card and the orientation tile, the transport cluster, and an equally weighted box holding volume and the glyph-only stream-metrics key — so the two equal weights put the internally symmetric cluster on the row's centre, which the symmetric panel padding and safe area make the screen's. It is the same centre the resting pause key is drawn on, so summoning the chrome does not slide the key sideways; nothing unweighted may sit beside the cluster again. The metrics key carries no lockup at all — the throughput figure it used to print is not something a viewer reads from across a room mid-film, so it moves into the key's content description and into the panel the key opens, and dropping it is what buys the width that centring needs. **The control row is traversed the way it is drawn**: left/right step through `subtitles → orientation → back-10 → play → forward-10 → volume → stream metrics`, up from any of them reaches the scrub bar, down from the scrub bar returns to the row, and up from the scrub bar reaches `END SESSION`. Revealing the chrome still lands focus on play; after a side panel closes it lands on the card that opened it. Because both handoffs compose the arriving surface in the same frame that removes the departing one, entry focus is requested across several frames (`landTvFocus`) rather than once — a `FocusRequester` whose node has not been placed yet throws, and there would be nothing else on screen to steer with. **The chrome's first arrival is an entrance, not a cut**: at `Active` the scrims and both chrome groups start from invisible under the house-lights veil and fade in on `chromeFadeIn()`, so the chrome is already arriving as the picture comes up. The chrome groups, the resting key, the buffering plate and the FINISHED chip leave into bare film on `filmExit()`, 250 ms: the shortest pure-alpha exit that still spans six vsyncs at the 24 Hz pin, where `fastStateEffects` is two frames and reads as a cut. The metrics panel's health pill uses the same `presenceOut(overFilm)` but leaves into the panel's glass, not bare film. Two overlays keep their own exits: the blind-seek burst on `tvBurstExit()` (180 ms, so it has cleared before `SEEK_DELTA_CLEAR_MS`), and the band cards on `chromeFadeOut()` plus a 1.02 scale-out. The chrome's 250 ms exit clears the film before the 500 ms scrim lift.

Only **FINISHED** still draws a centred state chip. The paused chip was cut: a viewer who has just pressed pause is being told what they did themselves, over the frame they paused to look at. Paused instead auto-hides the chrome on the same 4-second countdown as playing, and leaves the amber play key resting at the foot of the frame. That key is a state signal, not a control — not focusable, no click action, and DPAD center/up/down restore the full chrome. Left and right stay the blind seek they are under any hidden chrome: the paused-rest state does not get its own key model, and a paused film is exactly when stepping through it without a panel in the way is wanted. Its bright amber gradient carries **80% opacity**, its ink stays solid, and it reuses the primary key's small amber shadow. An explicit top sibling z-index keeps the state signal above Media3 subtitles and every playback overlay without adding a full-screen layer or per-frame effect.

**No measurement goes over the film unless the viewer asks for one** (the owner's call, December 2026). The start-of-cast quality card (resolution, decoder, throughput, Wi-Fi bars for 4.5 s) is gone: it showed at every film start and again after every control-lease move, because its effect was keyed on the `MediaStage.Active` value and a phone reconnecting mid-film replaces that value. Its readings live in the Stream metrics panel, which gained a WI-FI SIGNAL cell (dBm, amber when weak) so the signal strength is still there for a viewer who asks. The band it used to hold for 4.5 s still waits that long at film start, so the band cards keep landing after the chrome has gone. The top chrome's Wi-Fi pill is a warning rather than a readout: `netLinkStrained` raises it only for a 2.4 GHz radio or an RSSI at or below −70 dBm, and once raised it stays for the rest of that reveal so a signal at the threshold cannot blink it. The spec chips stay, because they name the film's format rather than measure the link. The opt-in dev HUD from Settings is the one measurement surface that may sit over bare film. `FilmStaysClearTest` (device test, run by `playback-chrome-device.yml`) hands `PlaybackScreen` the verified TV's full telemetry and fails if any text is drawn over a playing film with the chrome down, or if a healthy link puts a reading in the chrome; it covers `PlaybackScreen` only, not overlays `ReceiverApp` draws beside it.

Three side panels **replace** the transport bar rather than stacking on it, and are the only chrome that suspends the 4-second auto-hide: **Subtitles** lists Media3's live text tracks with the format its sample MIME actually names, plus the Small/Medium/Large caption size; **Orientation** carries the picture-orientation cells described under [Picture orientation](#picture-orientation); **Stream metrics** shows a 40-bar throughput histogram over the rolling peak and a ten-cell stat grid. Subtitle focus follows an explicit `Off → live tracks → selected size` chain, with the size row the final rank that Down cannot leave through; a live track refresh preserves the focused logical track when it survives and otherwise re-lands on the current selection or Off, and focus resting on a size cell is never moved by a track appearing or disappearing around it. All three panels read only measured fields — an unavailable value renders as an em-dash or is omitted, never as a plausible number, so file size and any synthesized countdown are absent by construction. The panel is a sibling of the transport in the layout, not a child of it, which is what lets it outlive the bar; opening one hides the bar, closing one brings it back with focus on the card that summoned it, and Back dismisses the panel before it can hide the chrome or end the cast. The countdown stays suspended while a panel is open precisely because the bar is gone — firing it would take away the surface the viewer expects to return to. The opt-in `Playback metrics overlay` dev HUD from Settings paints only while the chrome is hidden, because the redesigned chrome owns the corners it used to occupy.

Resolution is classified in exactly one place, `videoResolutionClass(width, height)`, used by the transport's spec chip. It reads the frame's **long edge**, not its height: a 2.39:1 feature is encoded 1920×804 with the letterbox baked out, so a height-only ladder found 804, cleared the 720 rung and labelled every scope film on the drive "720p SDR" while the phone, reading the same file, said 1080p. The short edge is kept as a second test so portrait and rotated capture — 720×1280 — is still read by the dimension that carries its scale.

Media3 **text** subtitles retain their viewport-derived/user-scaled baseline minus exactly 2sp, then multiply it by the panel's caption-size choice (0.85 / 1.0 / 1.25, floored at 1sp); the platform caption-manager scale still governs the baseline and the existing caption/layout/configuration listeners are unchanged. They use white text with a drop shadow, and ignore embedded cue styling/font sizes that would override this treatment. Because embedded styles are disabled, the cue typeface is set explicitly to the bundled Geist SemiBold `res/font` face rather than left null: a null typeface renders cues in the platform default (Roboto Regular 400), below the receiver's ten-foot weight floor and in a different family from the rest of the UI. The per-glyph background is fully transparent; a single 55%-opaque black Media3 cue window supplies the visibly translucent plate without overlapping glyph/run backgrounds becoming effectively opaque. Disabling embedded styles clears source cue-window overrides, so Media3 falls back to this `CaptionStyleCompat.windowColor`. Caption font-scale changes are applied in place without recreating the Activity or tearing down the cast. Bitmap subtitle cues (for example PGS/VobSub) have styling baked into their pixels, so Media3 renders them unchanged as the non-destructive fallback; the metrics overlay reports selected subtitle MIME plus `text`/`bitmap`/`mixed` cue shape without retaining cue text or bitmap payloads.

**Placement.** A film wider than the screen is letterboxed by `RESIZE_MODE_FIT`, and a plain text cue (one with no line of its own: SubRip without an `{\an}` tag, WebVTT without a line setting) moves into the bottom band the TV adds when one line fits there whole, with 20% of a line of clearance from the picture and its bottom 5% of the screen height above the edge (the TV safe area); a 2.39:1 film is the usual case. Otherwise it keeps Media3's own 8% of the picture above the picture's bottom edge. A taller cue keeps that bottom line and grows up over the picture. To make this possible `configureSubtitles` (`player/SubtitleViewSetup.kt`) moves `exo_subtitles` out of `exo_content_frame` to sit directly above it in the `PlayerView`, and keeps its output's padding on the picture rect, which Media3 uses as the cue box; positioned cues (tx3g, SSA/ASS, `{\an}`-tagged SRT, CEA-608), bitmap cues and every text size are laid out in the same box as before. The rule is `subtitlePlacement` in `player/SubtitlePlacement.kt`; if the Media3 layout is not the expected one, nothing moves. Bars baked into the video file are not detected.

Android TV remote input is routed first at `Activity.dispatchKeyEvent`, independent of Compose focus. During Active playback with no side panel open, DPAD left/right are a **playback gesture in exactly two states** — the chrome is hidden, or the scrub bar itself holds focus — and are ordinary Compose focus navigation everywhere else. That is the corrected model: while horizontal keys were captured unconditionally, a transport row laid out horizontally could only be walked with up and down, which is what the product owner rejected on the device. A tap seeks exactly ten seconds; a held key emits every fourth repeat and progresses through capped 10/20/30-second pulses (1×/2×/3×). While playback gestures are enabled, the Activity consumes the full gesture through key-up, and the captured gesture outranks both chrome visibility and scrub focus, so a chrome auto-hide or a focus move landing mid-hold cannot split one physical press into two meanings. It outranks the other DPAD keys too: while a gesture is held, a second direction — a thumb rocking the ring — is swallowed rather than allowed to take the capture, because the held key's key-up would then match nothing and the gesture would never end. The burst state is derived from the capture rather than credited to whichever key released one, so no path can leave it frozen over the film; and because only the holder's own key-up releases it during playback, a capture that outlives its release (a window-focus loss swallows the key-up) is cleared by pressing that same direction again rather than by a different one. Dedicated media keys are excluded from all of this and keep falling through. A burst on the seeked half of the frame shows the gesture's accumulated signed delta and acceleration, holds for 700 ms after release, then fades and clears; it is shown only for a **blind** seek, because with the chrome up the scrub bar is already drawing the target, the ghost and both timecodes. A blind seek deliberately does **not** summon the chrome — quick-seek without bringing up UI is the TV-player convention, and revealing it would make the second tap of a double-tap a focus move rather than another ten seconds. With chrome hidden, DPAD center/Enter toggles play-pause once per press and up/down reveal the chrome; with chrome visible those non-horizontal keys fall through to the transport focus graph. An open side panel hands the whole DPAD to Compose: the receiver reports `playbackActive = false` to the policy, which clears any stale playback capture and passes the event through unconsumed. There is no longer a volume-engagement latch at the Activity boundary — volume reads left/right through its own key handler while it holds focus, and horizontal keys can only bypass Compose when the scrub bar holds focus, so the two can no longer claim the same key. Dedicated play, pause, play-pause, rewind, and fast-forward buttons are never consumed by the Activity policy: Android delivers them to a Media3 `MediaSession`, whose ten-second seek increments match the on-screen transport. Media Stop and unsupported Next/Previous are consumed/rejected by the session callback because raw `Player.stop()` or playlist navigation would bypass cast ownership and terminal-state bookkeeping. The platform session switches to a replacement ExoPlayer before the prior instance is released, is released before decoder teardown or terminal cast stop, and is rebound before any later playback. Outside Active playback custom DPAD keys fall through to normal Compose/system navigation.

The player surface deliberately leaves media3's API 34 Compose workaround **off** (`PlayerView.setEnableComposeSurfaceSyncWorkaround(false)`, the media3 default; [androidx/media#1237](https://github.com/androidx/media/issues/1237), [#2811](https://github.com/androidx/media/issues/2811)). On every video-surface resize the workaround wraps the whole window's root surface in a `SurfaceSyncGroup` that only `PlayerView.dispatchDraw` releases. On the Google TV Streamer (API 34) the film's second `videoSize`, which lands just after picture-up, left that group waiting out the platform's 1000 ms timeout (`SurfaceSyncGroup: Failed to receive transaction ready in 1000ms`). The whole window froze for that second, and the handshake's expansion played inside it, so the viewer saw it snap to the film. If a stretched or cropped picture ever shows on API 34, that is the bug the workaround targets; fix it without holding the window.

The tunnel waits for the window to be on screen (`WindowEntrance`, fed by `MainActivity.onStart` and `onEnterAnimationComplete`, with a 1 s fallback after ON_START). A cast that summons Flick from the background otherwise ran its whole entrance under the system's open animation, where nobody could see it.

### Picture orientation

Some landscape films are filed sideways and play as a tall strip on the TV. That is not a layout fault: ExoPlayer is faithfully honouring `Format.rotationDegrees` from the container's display matrix, and the metadata is simply wrong. Confirmed against the shipped media3 1.10.1 bytecode — `MediaCodecVideoRenderer.getMediaFormat` copies `rotationDegrees` into `MediaFormat.KEY_ROTATION`, and `onOutputFormatChanged` unconditionally swaps width/height and inverts the sample aspect for a 90/270 turn while building a three-argument `VideoSize`, so the **decoder** applies the rotation while rendering to the surface and `unappliedRotationDegrees` is always 0.

The cheap half of the fix rewrites the one number the decoder is configured with, and nothing else. `RotationCorrectingVideoRenderer` overrides `onInputFormatChanged` and rebuilds `formatHolder.format` with a corrected `rotationDegrees` — the same seam media3 itself uses in `BaseRenderer.readSource`. Where the display pipeline honours it that is as cheap as today's behaviour for the same content, because it *is* today's path: no extra surface, no extra pass. The hardware overlay, tunneling, Dolby Vision, HDR and the tuned `DefaultLoadControl` are untouched. It is still the only mechanism used when the picture does not have to move.

**On the verified hardware it is not enough, and that was confirmed on the device rather than deduced.** `KEY_ROTATION` is not a decoder feature: the platform turns it into a buffer transform on the codec's output surface (`SurfaceUtils::setNativeWindowRotation` → `native_window_set_buffers_transform`), and the display pipeline is expected to apply it while compositing the video layer. The Google TV Streamer's does not. Every software hop succeeded and the picture still did not turn — `rotation choice=Quarter extraDegrees=90 rePrepared=true`, then `rotationToDecoder container=0 decoder=90 … applied=90`, then `videoSize w=1080 h=1920` — because media3 transposes the reported size from `Format.rotationDegrees` on its own assumption that the transform landed. The result is a picture whose BOX turns while the pixels inside it stay flat, letterboxed into a portrait window. Re-confirmed on the device since: a viewer pressed rotate four times in a row and the log recorded the decoder being handed 90, then 180, then 270, then 0, with nothing on screen moving between them — which is what four presses of a key that does nothing looks like from the inside. It is flaky across Android TV generally rather than particular to this unit ([google/ExoPlayer#11038](https://github.com/google/ExoPlayer/issues/11038), still unresolved upstream), so nothing further is invested in this route. Google's Android TV team has said of the same failure on other panels that it "cannot be fixed retroactively" ([google/ExoPlayer#11038](https://github.com/google/ExoPlayer/issues/11038)); media3's own answer there is `ExoPlayer.setVideoEffects`, which is the mechanism this receiver tried next and then removed — see **Mechanisms rejected** below.

**So a turn that has to actually happen is carried by the video surface's own transform, and only then.** The film is rendered into a `TextureView` and the turn lives in that view's matrix. This is the one mechanism that cannot fail the way the other two did, and the reason is worth stating: nothing outside the app is asked to rotate anything, and no separate compositor layer is involved. A `SurfaceView` is its own SurfaceFlinger layer, which is exactly why a view transform cannot reach its contents and why it can never carry this; a `TextureView` is drawn through the ordinary hardware canvas and is transformable like any other view. `PlayerView` fixes its surface type in its constructor and exposes no setter, so the turned player is a second `PlayerView` inflated from `res/layout/player_view_turned.xml` with `app:surface_type="texture_view"`, composed under a Compose `key` on whether a turn is in force. Changing a turn already in force keys the same, so the view, its surface and the player's binding all survive it.

**The turned picture has to fill the screen without distorting, and the captions must not move.** A `TextureView` always draws its texture stretched across its whole bounds, so the geometry is a fit as well as a rotation: `surfaceTurnTransform` in `player/PictureTurnGeometry.kt` returns the rotation, the two scale factors and the pivot as plain numbers, and `TurnedVideoSurface` in `ReceiverApp.kt` puts them into a `Matrix` and onto the view. It is pure and unit-tested against the picture that comes out — its proportions, its size and which way up it is — because every way this can be wrong is silent. media3 used to do a narrower version of it in a helper called `applyTextureViewRotation`, paired with `PlayerView` swapping its content frame's aspect ratio; that pairing is not available here, and not because of an API. The cue box of `PlayerView`'s `SubtitleView` **follows the same `exo_content_frame`** as the video surface (the subtitle view's output is padded to that frame, see Placement above), so sizing that frame to a portrait aspect would squeeze the captions into a portrait column with it. The turned player is `RESIZE_MODE_FILL` instead — content frame, texture and captions all full-bleed — and the matrix does the whole fit: the largest centred rect of the turned aspect that fits the panel, with the two scale factors derived from the picture's own proportions rather than from the view's. That is strictly more general than media3's helper, reduces to it when the view already has the turned aspect, and it also dissolves the trap in the other approach, since `PlayerView` re-applies its own aspect ratio on every `onVideoSizeChanged` and under FILL that value is ignored rather than fought over. It is also visibly better on a film whose own shape is not the panel's: a 21:9 film's content frame is letterboxed to 1920×823 before any turn, so fitting the turned picture into it would lose a quarter of the height it can have.

`pictureTurnFor` in `player/PictureTurnPolicy.kt` is the whole decision, pure and unit-tested. **The gate is the TOTAL turn, not Flick's share of it**, and the two cases that separates are the point. A total of zero — every ordinary cast, *and* an Auto correction where the container's 90 and Flick's 270 cancel — reaches the decoder as rotation 0, which is not a transform at all, so no display pipeline can fail to honour it and the film never leaves the `SurfaceView`. **An untouched 4K Dolby Vision cast is therefore byte-identical to having no rotation feature.** A non-zero total means a transform has to happen somewhere, and the view takes it: the decoder is then given **0** rather than the total, both because two mechanisms applying the same turn would land 180 out on hardware where the codec's transform does work, and because a zero keeps media3's reported `VideoSize` equal to the coded size — which is the shape the frames actually arrive in, and therefore the shape the surface transform has to be computed from. `Format.rotationDegrees` is clockwise and so is `Matrix.postRotate` on a screen whose y axis points down, so the number handed to the view is the total exactly as resolved; the effects graph this replaced took the opposite sense and needed a conversion.

**The turn is resolved once per film, as soon as the tracks are known — not only when Auto changes its mind.** That distinction was a real bug and it is worth naming, because the case it broke is the commonest one there is. A video shot on a phone is stored as a landscape coded frame with a 90° display matrix, and `autoRotation` deliberately answers `LooksLikeACameraClip` with **0** extra degrees for it — correctly, because the container is right and Flick must not overrule it. But the resolution used to be reached only when Auto's answer *differed from the previous film's*, and 0 never differs from the 0 a reset leaves behind. So `pictureTurnFor` was never asked, the picture was never moved onto a surface that could turn it, and the decoder was configured with the container's own 90 — which this TV drops. Every clip the user had ever shot played sideways from the first frame, with no key pressed and nothing in the log to say why. Resolving unconditionally on the first delivery fixes it, and the total-turn gate is what keeps that free: a film whose container declares nothing still resolves to a total of zero, still stays on the `SurfaceView`, and still issues no re-prepare.

**What a turn costs, stated rather than hidden.** A `TextureView` is not free and it is not lossless. Its frames stop being a video layer and become a texture composited into the app's own window, and both tunneling and an HDR transfer are things the display applies to a video layer. So:

- **SDR** — turned, at no cost to the picture.
- **HDR10 / HLG** — turned, and shown in SDR for as long as the turn is in force. Unconditionally, and that is a documented platform behaviour rather than a property of this panel: Android's media guidance states that from API 33 a `TextureView` transcodes HDR to SDR, "resulting in playback with possible loss of detail including clipped colors and video banding", and recommends a `SurfaceView` for HDR playback wherever possible. The effects graph lost the grade only where the panel's EGL could not present BT.2020, so probing for it was worth doing; there is now no capability to probe, and `GlColourOutput` with its `hdrSurvivesFrameProcessing` rule is gone with the graph that asked.
- **Dolby Vision** — never turned. The RPU is dynamic metadata the display applies to the video layer, so a DV film drawn through the view hierarchy arrives as an uninterpreted base layer: washed out where that layer is HDR10-compatible, and not the film's colours at all where it is not. The turn stays with the decoder, which on this TV means the picture does not move.

One more cost falls on every turned film and has no note, because there is nothing to choose. Media3's own surface guidance gives a `SurfaceView` "full resolution of the display on Android TV devices that upscale the UI layer", and a turned film is drawn in that UI layer — so on such a TV a turned 4K picture may reach the panel upscaled from whatever the UI layer runs at. It is not said out loud to the viewer because the only alternative on offer is not turning the picture, and someone who pressed the key has answered that.

The two lossy answers in that list are the reason the panel has a note. `TurnNote.ShownInSdr` and `TurnNote.NotOnThisTv` replace the `AUTO · 90°` eyebrow in the orientation panel for as long as there is something to say — *TURNED · SHOWN IN SDR* and *THIS TV CAN'T TURN THIS FILM* — because what a turn could not do to the picture is legible from nowhere else, while what Auto settled on is already legible from the selected row. A refusal is never silent.

**A turn costs the player nothing, and that is the largest change from the mechanism it replaced.** The effects graph could only be built while a renderer was first enabled and could never be taken away, so starting or stopping one was a whole new `ExoPlayer` instance. A surface is not like that: media3 swaps an output surface on a live instance through `MediaCodec.setOutputSurface` — `MediaCodecVideoRenderer.setOutput`, which only releases and re-initialises the codec where that call is unavailable — so there is no re-prepare and no re-buffer. `rebuildPlayerForTurn` is gone. What a turn can still owe is the **decoder's** own configuration: `KEY_ROTATION` is read once at codec configuration, so a film whose codec was configured with the container's 90 has to be taken back to 0 by one re-prepare of the live player. A film whose container declares nothing — the common one — was already at 0, so asserting a turn on it costs a matrix on a view and nothing else at all. That is what `needsDecoderReconfigure` is for; see below.

**A turn must never cost the viewer the film**, and the hard part is that a picture can stop without raising anything. Two routes reach one `failTurn`, which latches the film as un-turnable, hands it back as filed at the last good position, and shows *THIS TV CAN'T TURN THIS FILM* instead of ending the cast on a diagnosis screen:

- **A raised playback error** — a decoder that will not configure against a `SurfaceTexture`. `ERROR_CODE_DECODER_INIT_FAILED`, `…_DECODING_FAILED` and `…_DECODING_FORMAT_UNSUPPORTED` are in the set because a `TextureView`'s surface is backed by a `SurfaceTexture` rather than by the panel's own buffer queue, and media3 carries a `c2.mtk.*` workaround for exactly that family of problems. The per-film latch is what stops this swallowing a genuine decoder shortfall: the fallback plays the film untouched, and a second failure takes the ordinary route.
- **`TurnWatchdog`** — the case with no error to catch. A turned picture that goes a whole 12 s without a frame is condemned. The frame signal is `setVideoFrameMetadataListener`, which `MediaCodecVideoRenderer` calls immediately before it releases every buffer to the output surface; it is one volatile write per frame from the playback thread and is installed only while a turn is in force, so an untouched cast never reaches it. **It is deliberately not one-shot.** The version that watched only the engagement took the first rendered frame as proof and cancelled itself forever, which is exactly how the worst failure hid: one frame reached the panel and the picture then froze for the rest of the film with nothing left watching. The deadline now re-arms after every verdict and asks the same question of each window. `STATE_ENDED` and `STATE_IDLE` are excused — neither renders anything ever again — and `STATE_BUFFERING` is excused **only once the turn has rendered something**: before any frame a wedged turn leaves the renderer un-ready, which is indistinguishable from a rebuffer, while after one the receiver's own ~100 s retry policy means condemning a turn for a stalled LAN would take the picture off a viewer already watching a spinner. What the signal cannot see is a surface that accepts frames and draws none of them; that is left to the errors media3 does raise, and is stated rather than claimed away.

The hand-back gets its **own** `PendingWork` slot rather than sharing `pendingRecovery`: an error already queued on the main thread would otherwise run first, see the latch, schedule an ordinary recovery, and cancel the hand-back on its way — leaving the film condemned, the turn still in force and the fallback never run. Errors raised in that one main-thread turn are absorbed, because the hand-back is itself a full re-prepare and the error belongs to the turn being abandoned. The verdict is remembered for the film's URL in a bounded, session-only `FilmsWithoutTurn`, so the receiver's own startup-retry ladder cannot re-engage a turn that has already proved dead and fail identically every time; a phone-initiated re-cast mints a fresh token and does get one more attempt, caught by one more deadline. A second failure takes the ordinary route. `reportUnplayableVideoTrack` is deliberately **not** routed here any more: a shortfall is `getTrackSupport`'s answer, decided by the codec's own capability check, and which view the frames are presented in does not enter it — handing a genuinely unplayable film back "as filed" first would spend a re-prepare out of the startup budget and show a note about orientation before the real diagnosis.

**Mechanisms rejected, and why.** `View.setRotation` on the `SurfaceView` — AOSP's `SurfaceView.onSetSurfacePositionAndScale` passes position and axis-aligned scale to the layer and hardcodes the two skew terms to `0f`, so rotation is not representable; the documented guarantee covers "translating and scaling" only. Rotating a parent `ViewGroup` — identical code path, so the box rotates and the buffer does not. `Modifier.graphicsLayer` from Compose — worse than useless: it composites offscreen by default and a `SurfaceView` punches a hole through the hierarchy to be composited separately by SurfaceFlinger, so the buffer that gets rotated contains no video pixels at all. It does not look slow; it looks like nothing happened. A transform on `SurfaceView.getSurfaceControl()` — the javadoc states it is "effectively read-only" and that the SurfaceView "may mutate" its properties "at any time", `Transaction.setMatrix` is `@hide`, and the returned control is a bufferless container layer. And **media3's effects graph**, which this used to use: on the verified hardware it consumed frames and presented none — the decoder ran at full rate for the whole of a 12 s deadline, the app's video buffer pool recycled ~30 buffers a second throughout, no EGL error was raised anywhere, and the viewer was left with a frozen picture over a healthy player. That is a known failure class and not this project's bad luck. [androidx/media#1139](https://github.com/androidx/media/issues/1139): `ExternalTextureManager.maybeExecuteAfterFlushTask()` can skip invoking `onFlushComplete` when frames were dropped, so `DefaultVideoFrameProcessor.flush()` hangs forever on a latch — maintainer-confirmed, fixed May 2024. [androidx/media#1535](https://github.com/androidx/media/issues/1535), filed *after* that fix: a `flush()` landing between `codec.releaseOutputBuffer()` and the `SurfaceTexture.onFrameAvailable` callback drops the queued buffer silently and `onFrameAvailable` never fires again — maintainer-confirmed as valid, then closed by a stale bot with no release named, so it cannot be confirmed to have landed. Both present exactly as observed: a permanent stall with nothing thrown. Two structural facts finish it. `setVideoEffects` builds a graph only if effects were set before the video renderer's **first** enable — `MediaCodecVideoRenderer.onEnabled` says as much in its own comment — so effects handed to a renderer that had none are stored and silently never applied, which is why engaging a turn used to mean a whole new player. And a graph is incompatible with tunneling by definition: AOSP defines tunnel mode as compressed data reaching the display "without being processed by app code or Android framework code", which is exactly the `SurfaceTexture` access a graph exists to have. media3 1.10.1 is the newest stable release, so there was no upgrade out of any of it. `androidx.media3:media3-effect` came off the receiver's dependencies with it; nothing reaches `androidx.media3.effect` without `setVideoEffects`, because `MediaCodecVideoRenderer.onEnabled` builds its `PlaybackVideoGraphWrapper` only when `videoEffects` is non-null and `media3-exoplayer` declares no dependency on the module.

**One factory carries both video customisations**, because ExoPlayer accepts exactly one and orientation and the [A/V sync nudge](#av-sync-nudge-audio-delay) both customise the video renderer. `FlickRenderersFactory` composes them by hooking two different levels of `DefaultRenderersFactory`: `buildVideoRenderers` **constructs** the rotation-aware renderer, and `createRenderers` — which is what calls it, so `super` runs that override — then **wraps** the result in the audio-delay shift. Rotation lands in the decoder's configuration and is settled once; the shift lands in the frame-release decision and moves live. Neither can observe the other, and with no rotation asserted and a zero delay the factory builds what `DefaultRenderersFactory` builds.

Overriding `buildVideoRenderers` costs less than it appears to, and the trade-off is worth stating exactly. The hardware-only `MediaCodecSelector` and the decoder-fallback flag are **parameters** of that method — media3 reads them off its own fields in `createRenderers` and hands them down — so forwarding them loses nothing the caller configured. What is genuinely forfeited is the four settings media3 1.10.1 forwards from factory fields the parameter list does not carry: `parseAv1SampleDependencies`, `lateThresholdToDropDecoderInputUs`, `setEnableDurationToProgressUs`, and on API 34+ the buffer-decode-only flag. This module sets none of them, and each factory default was checked against the shipped bytecode to be the value `MediaCodecVideoRenderer.Builder` already defaults to on its own (`true`, 15000 µs, `false`, `false`), so reproducing them would change nothing today. The real forfeit is future construction logic added there, which reaches this renderer only when someone updates the chain. The extension-renderer branch is dropped rather than reproduced, because the receiver pins `EXTENSION_RENDERER_MODE_OFF`.

`createSecondaryRenderer` is overridden but **unreachable in this build, for two independent reasons**, and the second is a consequence of combining the features. `buildSecondaryVideoRenderer` returns null unless `enableMediaCodecVideoRendererPrewarming` is set — it is opt-in and `experimentalSetEnableMediaCodecVideoRendererPrewarming` is never called anywhere in this project — *and* unless the primary's class is exactly `MediaCodecVideoRenderer`, compared by class identity rather than `instanceof`. The primary is now `RotationCorrectingVideoRenderer`, a subclass, so that second gate fails even if pre-warming is ever switched on. Unwrapping the primary before delegating therefore no longer preserves pre-warming the way it did before orientation existed; nothing can, and the practical behaviour is unchanged only because pre-warming was already off. The override is kept for shape: `super` is handed the renderer rather than the wrapper, and any secondary it did return gets the same shift, because `RendererHolder` drives primary and secondary from one `rendererPositionUs` and a pre-warm swap into an unshifted secondary would step the picture back by the whole delay.

The turn the DECODER carries is read once at codec configuration, so a change to it is only real after the codec has been configured again. Applying one therefore re-prepares the **live** player exactly as an in-place subtitle reload does — same instance, same `MediaSession`, same sideloaded subtitle, same track-selection parameters, resumed at the player's own position with `playWhenReady` restored — and costs a re-buffer and nothing else. Media3 agrees from the other side: `MediaCodecInfo.canReuseCodec` names a rotation change as a discard reason. A rotation change during a subtitle attach's watchdog window cancels that watchdog, because the rebuilt item carries no attempt tag and the deadline could then only fire against a subtitle that is fine. A re-prepare that fires while a cast is still starting is reported to the cast transaction through the startup callbacks — non-null for exactly as long as the first frame is outstanding, so the condition is structural rather than checked — and buys the one bounded startup-budget grant described under [Receiver validation and playback](#receiver-validation-and-playback).

**A re-prepare is spent only when the DECODER's configuration still has to change** — deliberately not the question "did the commanded number move?", because the two part company in both directions and each mistake costs the viewer something. The common direction is now the cheap one: handing a turn from the codec to the video surface on a film whose container declares nothing changes the command and changes the codec's configuration by nothing at all, so re-preparing for it would spend seconds of 4K re-buffer to reach the configuration already in force. The opposite reading is worse in the other way: a phone re-asserting the choice it already holds is the only way to take a picture back from the TV's own panel, since the phone's selection is optimistic and nothing echoes back, so a plain dedupe on degrees strands a decoder that a re-prepare never reached — and re-issuing on every repeat restarts an unbounded re-buffer whose only visible symptom is a picture that has *not* turned, which is exactly what invites the next press.

`VideoRotationOverride` answers it by comparing the configuration the current command resolves to against the one the decoder's own last format read actually took, and by recording a **serial** with each command so a repeat can be told from a change. Which mechanism is carrying the turn is part of the command — it decides what the codec is given — but is never by itself a reason to re-prepare. Three answers are "no re-prepare", and each is a re-buffer not spent: the decoder is already configured that way (which covers both a command it has consumed and the container off the quarter-turn grid that no command can move, since `effectiveRotationDegrees` resolves such a file to the container's own value); the decoder has read no format at all yet, because the film's first codec configuration is about to carry the commanded value anyway; or a re-prepare for this exact command is already in flight, so every repeat arriving during one stall is absorbed. Re-commanding an identical turn does not mint a new serial, which is what makes a repeat the same request rather than a fresh one. Only a command that was committed and never carried re-prepares — the repair case, and it is one re-prepare rather than one per press. This is what makes the sender's non-deduped `setRotation` free: re-asserting an unchanged choice costs a comparison on the TV and nothing else.

**The path is instrumented end to end**, because nothing on this verb comes back — no ack, no `state` field, no readout — so a turn that fails to arrive has to be diagnosable from the TV's own log in a single install-and-test pass, per command and never per frame:

- `[ws] send drop t=setRotation reason=no_session|oversize|write …` and `[cast] setRotation drop castIdFp=… choice=… degrees=…` — the PHONE's half, and the reason `PlaybackSession` records the optimistic turn only after the frame has reached a live socket. Every verb goes out through the same `ControlClient.send`, so the first line exists for all of them; the second names the turn the first one only names a reason for. Successes are deliberately not logged — a scrub and a walked audio delay each put 20-25 frames a second on this channel — so a `[cast] setRotation castIdFp=…` line is a frame that reached the socket, and its absence under a press is a frame that did not.
- `[ws] command drop cmd=setRotation reason=superseded …` — the frame validated on the Ktor worker, then lost the cast between there and the main thread. Silent to the phone by design; said out loud here so "phone sent, TV did nothing" is not ambiguous with a socket that never delivered.
- `[cast] command drop cmd=setRotation reason=not_current …` — same shape, one layer in: the session no longer owns that `castId`. `setAutoRotation` and `setAudioDelay` say the same thing, and for the same reason — these are the verbs with no echo.
- `[player] rotation choice=Quarter extraDegrees=90 via=view viewDegrees=90 note=none carried=true decoderExtraDegrees=0` — the receiver's half: what was asked, what it resolved to in degrees, which mechanism owns it, what that costs the picture, and whether any work went out or the turn was already there. `carried=false` is the deliberate no-op above, not a failure; `note=NotOnThisTv` is the refusal the panel is also showing.
- `[player] rotationToDecoder container=0 decoder=0 extraDegrees=90 applied=0 via=view command=3` — the decoder's half, written on the playback thread from a single read of the command, so the pair can never be two different commands spliced together. `command=` is part of the key it de-duplicates on, so every re-prepare's read appears beside the `rotation` line that caused it. `via=view` is what makes `decoder=0` under a non-zero `extraDegrees=` correct rather than a dropped command — the surface is carrying the whole turn, including the container's own. Under `via=decoder`, a `decoder=` equal to `container=` on a non-zero `extraDegrees=` is the off-grid container, stated rather than left as silence that reads like a media3 failure.
- `[player] turnMechanism via=view viewDegrees=90 decoderDegrees=0 colour=Sdr note=none rePrepared=false` — written once per resolution that actually changes something, at the moment it changes it. `rePrepared=false` beside a non-zero `viewDegrees=` is the common case and the whole saving: the picture turned and the decoder was left alone. `[player] turn failed …` precedes it when a hand-back is what caused the change.
- `[player] videoSize w=1920 h=1080 par=1.0 decoderExtraDegrees=0 via=view` — what the renderer thinks the picture's shape is, which is a different claim under the two mechanisms. Under `via=decoder` it is **not** proof the codec obeyed: media3 1.10.1 swaps these dimensions and inverts the sample aspect from `Format.rotationDegrees` on its own assumption that it did, and this TV's display pipeline does not — a box that changed shape over a picture that stayed sideways is exactly the failure that put the view turn here. Under `via=view` these stay the **coded** dimensions, landscape for a film turned on end, and that is correct rather than a symptom: they are the shape the frames arrive in and the shape the surface transform is computed from, so a new one is republished to it.

The automatic half is `autoRotation` in `player/VideoOrientationPolicy.kt`, pure and unit-tested. The trap it exists for is that a genuine portrait phone recording is stored **exactly** like a mis-tagged landscape film — a 1920×1080 coded frame with a 90° display matrix, because the sensor reads out landscape and the container records how the phone was held. Nothing in the video track separates them, so a rule written on the video track alone would turn every portrait clip in the user's gallery on its side: a rare annoyance traded for a common one. What separates them is everything around the picture. A released title is assembled — more than one audio track, or a surround/broadcast codec no phone records (AC-3, E-AC-3, E-AC-3 JOC, AC-4, TrueHD, DTS and its variants) or a channel count of six or more, or subtitle tracks the container itself declares — while a camera clip carries one stereo AAC track and nothing else. The correction fires only on positive evidence of assembly, above a 10-minute duration floor, on a coded frame that is landscape (sample aspect included, so 1440×1080 at 4:3 counts) with a container rotation of exactly 90 or 270. Everything else honours the container, and the default when the rule does not fire is byte-identical to the previous behaviour. Coded aspect ratio wider than 16:9 and cinema frame rates are deliberately **not** used as evidence: some phones record 21:9, and 24 fps is an option on the phones whose clips this must not touch. A film whose coded frame is portrait with no rotation at all is not detectable as an error and is left to the manual override.

`Tracks` is the earliest place that evidence exists — the audio and text tracks are invisible to a video renderer — so the verdict is read on the main thread in `onTracksChanged`, where it arrives before the first frame: the playback thread publishes the selection in an earlier pass than the one that can produce a decoded frame, and both reach the main thread through the same Looper queue. A verdict that landed late would cost a re-buffer rather than a wrong answer. A sideloaded subtitle is subtracted from the text-track count, because a `.srt` the viewer picked on their phone says nothing about how the film was authored. The verdict and its reason are logged (`autoRotation extraDegrees=270 verdict=LandscapeFilmFiledSideways`).

The manual half is the transport's own **orientation tile** and the panel it opens: `AUTO`, `0°`, `90°`, `180°`, `270°`, in the same cell vocabulary as the caption sizes. The control is a single-line key carrying the turn currently on screen as a **mark** beside one word — the same lockup as the captions key next to it, which is what puts the two marks and the two words on one centre line and holds both plates to the row's 48dp floor. The mark is `FlickIcons.PictureTurn` — a knocked-out picture frame with the edge that is currently its bottom cut into it, because a bare rectangle cannot separate 0° from 180° or 90° from 270° — rotated to the applied turn on a spatial spring that always takes the short way round, so 270° → 0° travels +90 rather than unwinding −270. Because the mark states the angle, the word beside it is free to state where the angle came from: `AUTO` while Auto is chosen, the degrees otherwise. The precise value under Auto stays in the key's content description (`AUTO · 90°`) and in the panel the key opens. The sign that sends a viewer to this key (`OrientationHintCard`) draws the same mark at the same turn and names the key by the word it actually prints, rather than by degrees it may not be showing. It sits beside the captions key, which prints no state at all: while captions are running the **whole key inverts** to the transport's own `Spark` with `OnSpark` ink on it — the same gold as the play key, so one colour means "running" across the bar — and at rest it is the ordinary control plate with white ink. That is deliberately colour as the only visual channel, bought back in the semantics: the state is spoken through the key's content description (`Subtitles: ON`), which is what a screen reader reads and what a viewer who cannot separate gold from white still gets. A translucent gold was tried first and composites to a warm brown over this panel's blue glass, which reads as *something happened to this key* rather than as the transport's gold. The panel behind it remains the only surface with room for a track name. The degrees are the turn Flick adds **on top of** the container's own, which is the only reading under which every presentation is reachable — a file tagged 90 and a file tagged 0 need different absolute answers to look the same, and the viewer looking at a sideways film knows only what they can see. `0°` is therefore the row that means "honour the file exactly", and it is what corrects an Auto that read the file wrong. While Auto is chosen the section's eyebrow states what it decided (`AUTO · 90°`); every other choice already says so by being the selected cell. The choice is owned by `PlayerController`, survives a background/foreground cycle with the player, and resets to Auto for every new cast.

The control protocol carries the same choice from the phone under a `setRotation` verb with **two** accepted shapes, validated in `net/RotationCommand.kt` and dispatched under the same cast-ownership rules as `setVolume`:

- `{"t":"setRotation","v":2,"castId":"<id>","degrees":<0|90|180|270>}` — the phone **asserting** an orientation. Quarter turns only, because `MediaFormat.KEY_ROTATION` accepts nothing else, so a value off that grid is a malformed frame rather than one to snap.
- `{"t":"setRotation","v":2,"castId":"<id>","auto":true}` — the phone giving the reading **back**. It lands on `setAutoVideoRotation()`, which selects `VideoRotation.Auto` and therefore re-applies `autoVideoRotationDegrees` — the verdict `onTracksChanged` holds for the film that is playing, not the degrees Auto resolved to when it loaded.

Two `o.exactly(...)` field sets, never a permissive check — the construction `denied` uses for its 2-key and 3-key forms and `loadFailed`/`error` for their with- and without-`httpStatus` forms. Auto is deliberately **not** a sentinel inside `degrees`: a mode living in the value domain of a numeric field is what would stop a value off the quarter-turn grid from being malformed on sight. `auto` accepts only `true`, because there is no "not auto" to command — the other shape carries the degrees. Without the second shape the control would be one-way: a viewer who rotated once could never hand the decision back. `ControlProtocolV2.capabilities` is deliberately **unchanged** — capabilities are compared for exact equality, so widening them would force every paired phone to re-pair, and a frame the peer refuses is a per-command failure rather than a pairing one.

On the phone the same five choices are reached by **one key on the Now Playing poster**, not by a row of cells. It is a square wearing the turn currently in force, in the corner of the still it turns, and each press advances a quarter — `Auto → 90° → 180° → 270° → 0° → Auto`. The walk deliberately does not follow `VideoRotation.ALL`'s order, which opens on 0°: a control that only moves forwards has to spend every press on a turn, and on the very film the key exists for — the sideways one whose container declares nothing, which Auto therefore reads as 0° — a first press asserting 0° would change no degrees and the picture would stand still. The circle closes on Auto because Auto is the receiver reading the file for itself, and a forward-only control must be able to hand that reading back.

The sheet's five cells were where this used to live. A single key replaced them because the two surfaces were the same control twice, and because a stepper states the current turn in the place the viewer is already looking rather than in a sheet they have to raise. The key is dimmed rather than hidden unless `castCommandable` holds — an **Active** cast on a **CONNECTED** socket, the same guard that arms the media notification's transport — since a control that vanishes mid-film is a worse answer than one that says it cannot act. It is not deduped against the held selection: that selection is optimistic, no frame carries the TV's own reading back, and re-asserting is how a viewer takes the picture back from a panel that moved it.

The control is signed now, but it is still not on screen: the chrome auto-hides four seconds into a film, which is about when a viewer decides the picture is wrong. So the TV — the only side that knows the picture turned, or that it is presenting a tall strip on a landscape panel, since no frame carries that reading to the phone — says so once per cast, over the film, for `ORIENTATION_HINT_MS` (6 s). It leads with the transport's orientation tile **in miniature** — the same square, the same unfocused control fill and hairline, the same degrees — because that is the thing it is sending the viewer to look for, and it names the control by what it wears rather than by the name of a panel. It is a silhouette and not a copy: the hint only ever shows while the choice is Auto, so the real tile carries an `AUTO` eyebrow over those degrees that the 38 dp square has no room for, and the degrees are what the line beside it names anyway: *"Turned this film upright / CHANGE IT ON THE 90° TILE"* and *"Showing this film as filed / TURN IT ON THE 0° TILE"*. The degrees in the sign and the degrees on the tile are one resolved value passed to both, so they cannot disagree. It is a drawn silhouette rather than the control itself: this is a sign, and a sign that could be pressed would be a second control appearing over the film.

The decision is `player/OrientationHintPolicy.kt`, pure and unit-tested; the screen renders it and decides nothing. It fires for exactly two readings, both of them cases where the viewer might want the control and cannot currently find it: **Auto corrected the film** (the picture is right, but they were shown something other than what the file asked for, and are owed the way back), and **the presented picture is portrait and Flick did not correct it** — which covers a mis-tagged film the evidence rule was too conservative to touch *and* a genuine portrait recording, the two the video track cannot separate. The presented shape is derived from the container by `presentedShape` rather than read back off a decoded frame, because the only reason to ask is to say something at the start of a film, and because the reported `VideoSize` no longer answers it under both mechanisms — a turned film's decoder is configured at 0, so media3 transposes nothing and reports the coded shape. `presentedShape` is pure geometry over the container's turn plus Flick's, so it states what the viewer is looking at whichever mechanism produced it, one step sooner than any frame; a turn off the quarter-turn grid is "say nothing". A rotation the viewer chose themselves never fires it — `VideoRotation.Auto` is the gate, and it is the honest one, because an explicit choice is the only way the picture moves without Flick having decided anything. Someone holding the control does not need to be told where it is.

Three placement rules, two of them from the hardware. It is **not** a centred state chip: the middle of the frame carries FINISHED alone, and this is a pointer to a control rather than a state. It stays out of the bottom third entirely, where the transport panel, the resting pause key and media3's `SubtitleView` all land. That leaves the band under the top pill row, centred, which clears END SESSION on the left and the clock on the right in every chrome state — and it does not move when the chrome falls away at 4 s, which is what says it is not chrome. An **open side panel spends it rather than hiding it**: a viewer with any panel open has the chrome up and the tile in front of them, so they no longer need the sign, and 200 dp to 488 dp of panel glass reaches up through the frame it would otherwise sit on. It is never focusable, never clickable and never in the accessibility graph as a control, so the chrome's own 4 s countdown, `TvRemoteKeyPolicy` and the panels' focus vetoes all see exactly what they saw before; enter and exit are `fadeIn`/`scaleIn` + `fadeOut`/`scaleOut`, which are `graphicsLayer` properties, so nothing over the decoder is re-laid-out while it moves. The reading is published from `onTracksChanged` beside the verdict — the case it exists for is the one the correction does *not* act on, so it cannot ride on a change of degrees — logged as `orientationHint=ShownAsFiled verdict=LooksLikeACameraClip`, and cleared with the rest of the rotation state, so it never survives a cast ending or a re-target. The phone is unchanged and no frame grows a field: the hint is the TV stating its own reading of the file, which is the one thing the wire deliberately does not carry.

The phone's selection is **optimistic**. It is seeded to Auto by `loadMedia`, which is the same reset the receiver performs per cast, so the two genuinely agree at the start of every film; a press records the choice and sends the verb, exactly as a local play/pause holds its commanded value. Nothing echoes it back, and deliberately so: the `state` frame is validated against an exact field set on *both* sides, so a rotation field added to it would be rejected by every phone or TV not updated in lockstep — the entire playback UI traded for one readout. The consequence is stated rather than papered over: **if the viewer also uses the TV's own panel mid-cast, the phone's displayed selection can disagree with what the TV is applying until the next cast reseeds both.** The phone therefore shows no `AUTO · 90°` readout — that verdict is the receiver's reading of the file and no frame carries it, so the phone states the choice it made and claims nothing about the answer.

## Lifecycle and structured failure

Control connection, cast ID, and receiver cast generation guard every queued mutation. A new cast supersedes the old generation; stale callbacks/commands cannot mutate the new player. A WebSocket close calls the lease-guarded `onControlLost(generation)`, so a displaced/stale socket cannot tear down its successor. Activity background, LAN loss/change, and endpoint rebind use `forceLocalTeardown()` before server teardown because those local-authority events must clear the current cast regardless of socket lease. While preparing/active, a resumed phone receives proof-bearing `resumed` then `busy(active_cast)`; a newly paired phone receives `paired` then `busy`, preserving the key through the internal `PairedBusy` result. Neither can displace the owner.

`stop(castId)` is the canonical terminal command for the current Checking/Preparing or Active cast. The receiver clears player/session ownership, sends cast-correlated `stopped`, and replays that retained result for a duplicate stop. The sender reducer treats matching `stopped` as terminal, runs cast-correlated foreground-service cleanup, and returns to Library; local cleanup never waits indefinitely for the acknowledgement. `cancelLoad` remains the sender's best-effort pre-ready cancellation path; local TV Back uses the same stopped terminal path rather than silently clearing an active cast.

TV background, LAN loss/change, control stop/loss, cancellation, and terminal failure invalidate the session before stopping/clearing media items, URL, title, startup callback, retry state, and decoder ownership. While backgrounded the TV stays bound and advertised as `state=sleeping`, and the check after the probe refuses a new cast with `tv_backgrounded` (`ReceiverBindingGate` only stops rebinding and advertising). An armed TV instead advertises `state=ready` and brings Flick forward for a cast — see [Casting opens Flick on the TV](#casting-opens-flick-on-the-tv). Foreground return requires a fresh authenticated cast; v2 has no background playback resume. The phone reads that advertisement beside a live link as Flick closed on the TV, and checks the socket before trusting a cast to it — see [A held socket is checked before it is trusted](#a-held-socket-is-checked-before-it-is-trusted).

### Casting opens Flick on the TV

"Open when you cast" is a TV-side, opt-in setting (TV **Settings › Open when you cast**, off by default). When it is on and the TV allows it, a cast from a paired phone to a TV where Flick is in the background, or where the TV is asleep, brings Flick to the front by itself (waking the box if needed) and plays. Nothing about it is on the wire: the phone sends the same `loadMedia`, and a TV that cannot open itself answers with the same `tv_backgrounded` it always has. A TV that is off, lacks access or refuses at cast time (R0–R2 and the R3 refusals below) answers at the same instant, through the same `fail(...)` call; a launch the platform silently dropped (R3b) answers up to 8 s later, through `fail(..., rendered = false)`, with stage `None` rather than `Error`. That wait is the feature's main cost.

Two things stopped a backgrounded TV taking a cast, and each has one fix:

- **The process drops to cached, then gets frozen or killed.** `CastReadyService` is a `connectedDevice` foreground service. It keeps the paired phone's control connection (the Ktor listener in this process) reachable while Flick is in the background, so a cast can open the app. It is started only while `MainActivity` is `STARTED` (from `ON_START` or the Settings row), is `START_NOT_STICKY`, and has no boot or package-replaced receiver.
- **The refusal after the probe.** `SessionController` now asks a `ForegroundRequest` seam (`ForegroundSummoner`) to bring the Activity forward and then waits for `STARTED`. A background launch can be dropped silently, so success is judged only by `MainActivity`'s own Lifecycle reaching `STARTED` — never by `startActivity` returning.

**The ladder**, decided on main inside `request()`, after a probe `Ok`. Access comes from `SummonPolicy.overlayAccess`: `NotNeeded` below API 29 (no background-launch restriction), `Granted` when "Display over other apps" is on, `Unavailable` on a low-RAM TV, a TV whose overlay settings screen does not resolve, or a Fire TV, and `Grantable` otherwise.

| Rung | When | Outcome |
| --- | --- | --- |
| R0 Off | the default | exactly today: `sleeping` on `ON_STOP`, `tv_backgrounded` right after the probe, stage `Error`, screen always on; no service, watcher or wake lock, and no binder call on the cast path |
| R1 Unavailable | access `Unavailable` | as R0; the Settings row is hidden (a Fire TV granted by `adb` reads `Granted`) |
| R2 Needs permission | access `Grantable`, including a permission revoked after enabling | as R0; the row reads "Turn on Flick in Display over other apps". Pressing it saves the choice and opens that list in Flick's own task, so Back returns to Flick; an `ON_START` that still finds no grant (the viewer declined, or revoked it later) turns the choice off again, so a grant made later for any other reason never arms it unasked. A TV where that list fails to open hides the row for the rest of the process and turns the choice off |
| R3 Armed | enabled, access `NotNeeded` or `Granted`, not blocked | cast-time refusals (`stale_address`, `locked`, `latched`, or no budget) end in today's immediate `tv_backgrounded`; otherwise the summon runs and either opens (R3a) or misses (R3b) |
| R4 Unreachable | process killed, force-stopped or updated; composition disposed; after a reboot until Flick is opened; network down in deep standby | no TV code runs; the phone's liveness ping and unreachable faces apply, exactly today |

A secure lock screen is refused (`locked`) before any launch; the TV is never woken to one. A LAN address that the next `ON_START` reconcile would replace is refused (`stale_address`), so the TV is not woken just to send `no_compatible_lan`. A probe failure sends the probe's own code as today: the TV is never woken for a cast that cannot play.

**Budgets.** Nothing summon-related runs inside the 4 s `MainHandoff` adoption: the hold and the request both run in the probe coroutine after `onLoadMedia` has returned `Accepted`.

| Budget | Owner | Effect |
| --- | --- | --- |
| `MainHandoff` 4 s | TV | untouched |
| Phone accept wait 10 s | phone | untouched; accept precedes the probe |
| TV startup deadline 18 s | TV | the wait is `min(8 s, deadline − now − 8 s)`, floored at 0, so it ends at least 8 s before the deadline and `startup_timeout` can never beat the `tv_backgrounded` verdict; after a successful summon 10–14 s remain for the first frame |
| Phone first-frame wait 18 s | phone | same epoch, same bound |
| Probe 6 s | TV | serial, before the summon, under the probe-time wake lock |
| Wake lock `flick:summon` | TV | taken at probe start only when armed, stopped and unlatched; released in the probe coroutine's `finally` on every branch; 12 s backstop |

The probe-time wake lock exists because the phone's 10 s and 18 s waits run in real time: the TV's startup deadline and the summon wait are `delay()`s, which run on uptime and stall while the CPU is suspended, while `elapsedRealtime` (and the phone's clocks) keep running. That is why `sleptMs` is the growth of `elapsedRealtime − uptimeMillis`. The `summon request` and `summon missed` lines log `sleptMs` to show whether it ever did.

**The trampoline.** `request()` starts `WakeActivity` — a translucent, non-exported, Compose-free Activity with its own `taskAffinity` — with `NEW_TASK | CLEAR_TASK | NO_ANIMATION`. `CLEAR_TASK` only ever replaces a previous wake task; it is never used on `MainActivity`'s task. `WakeActivity` turns the screen on and shows when locked (window flags on API 26), dismisses a non-secure keyguard, and once it has focus hops to `MainActivity` with `NEW_TASK | CLEAR_TOP | SINGLE_TOP | NO_ANIMATION`, which brings the existing task and the same `MainActivity` instance forward, then finishes. It gives up `WAKE_GIVE_UP_MS` (10 s) after the request, not after its own `onCreate`.

**Cancellation abandons.** `cancelLoad`, `stop`, a superseding `loadMedia` (including a subtitle reload before `Active`), control loss, LAN teardown and composition disposal cancel the probe job; the cancellation passes through `awaitStarted`, which abandons the attempt. A `WakeActivity` not yet created finishes in `onCreate` without turning the screen on; one already created gives up at focus. The TV does not switch to Flick, and no second terminal is sent. `fail()` from any path now also cancels the probe job, so a wait never outlives its cast.

**Misses.** When the wait ends without `STARTED`, the TV sends the same `tv_backgrounded` and returns to Idle (stage `None`, not `Error`), and the background period is latched: every further cast before Flick is next opened is refused instantly. A miss is classified:

- **Late** — the `WakeActivity` resumed, so the launch was allowed but did not finish in time. No strike.
- **Asleep** — it never resumed and the TV was not interactive when asked. No strike.
- **Blocked** — it never resumed on an interactive TV. A strike. Two in a row set `blocked`: the service stops, the TV advertises `sleeping`, and the row reads "This TV didn't let Flick open · press to try again" until the viewer presses it or the OS fingerprint or app version changes.

A Blocked miss whose `WakeActivity` resumes later is corrected to Late: the strikes reset, and `blocked` is cleared if that strike set it. A missed (not cancelled) attempt stays wanted, so a trampoline that arrives late still opens Flick on Idle, and that `ON_START` clears the latch for the phone's retry.

**Leaving during a cast latches too.** An `ON_STOP` while a cast is live latches the background period when the feature is on: `reason=bounced` within 5 s of `summon opened` and before `Active` (a launcher or profile picker taking the screen on wake), otherwise `reason=left_during_cast` (Home or Back during a cast, a film that has ended included). A stop while the TV is not interactive (sleep, HDMI-CEC standby, the sleep timer) does not latch: it left no app in front to protect. Either way the stop sends the `tv_backgrounded` terminal for a live cast, as it always has. While latched the TV advertises `sleeping` and refuses casts, so a phone Retry never pushes Flick back over the app the viewer chose.

**Back at the root.** An armed TV moves its task to the back on Back from the idle root, on every Android version and every launch path. Unarmed, the platform decides as before: on 12+ it moves a root task back only when the home app launched it.

**NSD while backgrounded.** `ON_STOP` advertises `ready` when the TV is armed, unlatched, on its bound address, and not in Low Power Standby with the screen off; otherwise `sleeping`. A collector re-decides that while stopped (arming, latch, screen, Low Power Standby, address) and re-registers only on a change. `ON_START` skips its `ready` re-registration when the TV already advertised `ready` while stopped and the advertiser is still live, so NSD is not re-registered in the middle of a summoned cast. No TXT key or `state` value was added.

**Keep-screen-on.** `MainActivity` no longer sets `FLAG_KEEP_SCREEN_ON` for its whole life; `ReceiverApp` applies `keepScreenOnWhilePresenting`. Unarmed, the screen is always on, as before. Armed, idle, Settings and error surfaces may dim or fall into the screensaver, because a cast can wake the TV; a film (playing, paused or ended, for as long as the cast is `Active`), the connecting handshake and a pairing code keep it on, since a screensaver over a live cast stops the Activity and ends the cast as `tv_backgrounded`. With Low Power Standby on, or with G1 off, a sleeping TV cannot hear a cast, so `ForegroundSummoner.idleMayRest` stays false and the screen stays on as when unarmed.

**Ship gates.**

- **G1** — the "even if the TV is asleep" summary and `SummonPolicy.ADVERTISE_READY_WHILE_SCREEN_OFF = true` ship only if casts to a TV asleep for 90 s, 10 min and 1 h all open and play. Otherwise the constant becomes `false`, the summary becomes "Casting opens Flick here", and every screen-off advertises `sleeping`. Outcome: _to be recorded from the device run_.
- **G2** — `idleMayRest = summonIdleMayRest` ships only if a cast over the screensaver opens Flick and the 1 h asleep cast passes. Otherwise `ReceiverApp` passes `idleMayRest = false` (today's always-on screen). Outcome: _to be recorded from the device run_.

**Measured results.** _To be recorded from the device run_: `waitedMs` awake over Home and over another app, asleep at 90 s / 10 min / 1 h, and over the screensaver; `sleptMs`; whether the control socket survived the Wi-Fi re-association on wake; the Android 16 emulator background-launch data point.

**Notes.**

- The phone's automatic re-casts (control recovery, at most two in 60 s, and the block-wait re-cast) are ordinary `loadMedia` and will also open Flick unless latched. This is accepted.
- An app update, a force-stop or any process death turns the feature off until Flick is next opened: `START_NOT_STICKY` and no boot or package-replaced receiver means nothing restarts it without a server.
- A `locked` refusal does not change the advertisement, so the phone may show "Ready" while every cast is refused.
- The choice and the strike record (`flick_open_for_casts`) are excluded from cloud backup and device transfer, like `flick_pairing`: below Android 10 no grant stands between a restored choice and a TV that opens itself, so a restore would switch the feature on for a TV whose owner never chose it.
- `POST_NOTIFICATIONS` is not requested, so on Android 13+ the service's notification is not shown; the Settings row is the visible state.
- Pairing a new phone still needs Flick in front: a `Checking` stage never mints a code.

### Control-socket transport failures

Ktor runs the WebSocket ping/pong watchdog as a coroutine of the session, not of the code that opened it. On timeout it does not merely close the socket: it closes the session's `incoming` channel **with** `IOException("Ping timeout")` as the channel's cause, so the phone's authenticated reader loop receives a throw rather than an end of iteration. That reader is a plain `applicationScope.launch`, and `SupervisorJob()` stops a child's failure from reaching its siblings but not from reaching the thread's default uncaught handler — so with no `CoroutineExceptionHandler` anywhere in that context the process died and the user was dropped to the launcher mid-film. `ControlClient.open`'s try/catch could never catch it: the watchdog is a sibling of the `action(socket)` call and had long since returned.

The reader now runs its loop inside `absorbingTransportFailure`, which classifies anything that escapes through the pure `ControlTransportFailure` and takes its logging and teardown as parameters so the disposition — not just the predicate — is exercised by a JVM test against a channel closed exactly the way the watchdog closes it. The reader also carries a `CoroutineExceptionHandler` **on its own `launch`** as the backstop for anything that escapes the shell itself — a handler is consulted only on the context of the coroutine whose failure reaches a root, and under a supervisor that root is the reader itself, so a handler installed on any scope that did not launch it would never run. `FlickApplication.applicationScope` deliberately stays handler-free: it also carries the library load, the subtitle job, frame collection and every pairing job, and a blanket handler there would hide genuine defects in all of them.

Classification is an allow-list of what the control socket's coroutines can actually observe — `IOException` and its subtypes, the closed-channel exceptions, `FrameTooBigException`, `ProtocolViolationException` — matched on the throwable itself and never through its cause chain or through a supertype: `ClosedSendChannelException` *is* an `IllegalStateException` and `ClosedReceiveChannelException` *is* a `NoSuchElementException`, so a supertype rule would swallow ordinary defects. Cancellation is re-raised so `reader?.cancel()` keeps meaning something, and everything else — including every `Error` — is re-raised unchanged and still crashes. An absorbed failure lands on `ConnectionStatus.DISCONNECTED` through the same identity-guarded teardown a close uses (`session === socket`, so a late failure from a prior socket cannot tear down its successor), which the reducer already reports as `control_disconnected`. The dial-time taxonomy is untouched: a transport failure after authentication is not an `Unreachable`/`TimedOut`/`RejectedByTv`/`ProtocolError` dial result.

The ping interval is 15 s, and it buys two different numbers that must not be confused. Ktor derives the pong deadline as exactly twice the interval and offers no separate setting, and its pinger spends a whole interval draining stale pongs *before* it puts the next ping on the wire: a stalled link is therefore tolerated for **2× = 30 s** of missing pong once a ping is out, while a TV that dies is noticed only **between 2× and 3×, i.e. 30–45 s** later — the phone reads CONNECTED over a dead cast for that whole window, so a hardware check of a pulled-power TV should expect the Failure route at up to 45 s, not 30. The tolerance floor is what the value is chosen for: the previous 5 s tolerated 10 seconds, which an ordinary home-Wi-Fi stall under a 4K VBR peak exceeds, and past that point the receiver's lease is released and the cast is gone; the 45-second detection ceiling is the price. No idle timeout constrains the value: CIO's connection-idle timeout applies only between HTTP requests on a connection, never to an established WebSocket (an earlier revision of this paragraph said the ping kept the session inside a 45-second idle timeout; it does not need to). The receiver is unaffected in both directions: the server WebSockets plugin's `pingPeriod` defaults to zero and `ControlServer` never sets it, so the TV installs no pinger and cannot raise this failure at all, and the pong is answered by Ktor's own ponger rather than by `ControlServer`, so single-controller ownership never sees it. The TV is structurally protected as well — Ktor's `WebSocketUpgrade` runs the handler inside a `catch (Throwable)` that converts any escape into a scope cancellation, so a throw out of the receiver's read loop still runs its lease-releasing `finally` and can never reach an uncaught handler.

**A quiet control link is not an absent TV.** The phone is the byte server, so it knows independently whether the TV is still pulling the film, and that second witness now decides what a lost control socket costs. `ControlRecoveryPolicy.mediaPathServing` reads the newest `LinkSample` that carried bytes — the same 1 Hz readings the capacity verdict is measured on, stamped monotonically in the coordinator — and calls the media path live if one landed inside `SERVING_WINDOW_MS` (10 s). The window is bounded above by the watchdog it second-guesses: a lost link cannot be reported sooner than 30 s of missing pong, so a TV that vanished has already fallen out of it. It is bounded below by `DefaultLoadControl`, which stops reading once the receiver's byte target is reached and leaves the phone's writes blocked for seconds at a time with nothing wrong. **Where the media socket is idle too, the behaviour is unchanged and the cast goes terminal** — that is a TV that really has gone.

Where it is live and the cast had reached `Active`, the phone re-establishes rather than failing: `onControlLost` publishes `ConnectingControl`, tears the dead cast down in full, and re-enters `flickToTv` with the position clamped through the same `CastRetryPolicy.start` the Retry button uses. Recovery is a **re-cast and not a bare reconnect**, and it has to be — `SessionController.onControlLost` invalidates the receiver's session the moment the socket closes, so there is no playback on the far end for a re-established link to re-adopt. It costs the viewer the re-buffer a seek costs. Attempts are bounded at `MAX_ATTEMPTS` (2) inside a decaying `STREAK_WINDOW_MS` (60 s), so two losses a minute apart stop the run while two an hour apart are two incidents; a cast the user starts themselves resets the run. `control_disconnected` is now raised **retryable** on every path, so the error face that does appear offers the film back — which it previously could not, and the cast simply ended.

The face that appears is split on what the terminal can prove about the drop, because the recovery gate above sends both phases here: a loss before the cast reached `Active` fails the `reachedActive` test and lands on the same code as a loss mid-film, so the copy is chosen on the phase rather than on the code, and the "the film played fine up to that point" sentence is withheld both there and where the capacity monitor had already measured the link under the film's bitrate. Where `getSiteLocalIpv4` returns null at the moment the terminal is raised, the code becomes `control_disconnected_no_lan`: this phone is the side that left, which is the one variant of this failure with a control behind it (Wi-Fi settings).

### A held socket is checked before it is trusted

Back on the TV does not finish the receiver's root activity on Android 12+ when the home screen launched it: it moves the task to the back (an armed TV moves its task to the back on every version and every launch path), and `ON_STOP` deliberately keeps the control socket open (sending `tv_backgrounded` only if a cast was live) and re-advertises `state=sleeping`. Once the platform freezes or kills that backgrounded app nothing reads the socket, and the phone's only detector was the watchdog above — 30–45 s, and only while the phone process is awake. `flickToTv` re-dialed only when no authenticated endpoint existed, so a cast in that window handed `loadMedia` to a dead socket (`send()` answers *queued*, not *delivered*), failed two seconds later as `startup_timeout`, and every retry reused the same socket until the watchdog fired — the user-visible "after a while it can't cast".

The phone now uses the authenticated `ping`/`pong` pair v2 has always carried. **No frame, field, capability or failure code was added and the receiver is unchanged** — the wire is frozen. The receiver answers `ping` from its Ktor worker rather than its main thread, so a TV busy decoding still answers and one whose app is frozen does not.

- **The gate (`ControlClient.confirmAlive`).** `ControlClient.Line` is one authenticated socket: the monotonic stamp of its last inbound frame (seeded at install, because the handshake is itself the TV answering), a count of inbound frames, its ping budget and the one ping it may have outstanding. `ControlLiveness.step` decides: a frame inside `FRESH_MS` (2 s) is trusted without asking — a live cast's `state` feed answers for the socket (at least one frame about every 1.1 s, or every ~10 s once a pause or finished film has rested a minute, see [The state feed's two rhythms](#the-state-feeds-two-rhythms)), so replacing a film costs nothing it did not cost before, and a frame delayed past the window costs one ping round trip rather than a failure — and otherwise a ping is sent and its pong awaited for `PONG_TIMEOUT_MS` (1.5 s). The pong is matched by the reader itself, ahead of `frames`, whose lack of replay would otherwise let a fast pong beat its subscriber; it still reaches `onFrame`, where a frame with no `castId` is inert. Verdicts are bound to the `Line`: `retire(line)` acts only while that socket is still current, so a check that straddles a reconnect can never hang up its successor.
- **Budget.** The receiver's `PingGate` allows five pings per ten-second window per connection and answers the sixth by **closing the socket**. The phone holds its own ceiling, `PingBudget`, at three per rolling ten seconds, and keeps pings strictly sequential — an unanswered ping is awaited rather than repeated, and an overdue one is itself the verdict — so each ping reaches the TV before the next leaves the phone and at most four can land in any window the receiver draws. With the budget spent the check answers `UNKNOWN` and the cast proceeds exactly as it did before the gate existed.
- **Dead means re-dial.** `flickToTv` runs the check only when a socket is held and has not spoken inside the freshness window. It runs as a pairing attempt with the request queued in `pendingCast`, exactly as a resume does, so Cancel (`invalidatePairingAttempt`) and every other dial cancel it; a second tap while it runs replaces the queued request and spends no second ping; Stop drops a queued cast as well. `ALIVE` or `UNKNOWN` → `startCast` as before. `DEAD` → any live cast is ended locally first (no remote stop — its socket is the dead one), the line is retired, and `flickToTv` is re-entered, which takes the resume path with its unpaired and `needsRepair` handling unchanged. `onControlLost` ends a cast quietly — no recovery re-cast, no face — whenever another cast is queued behind it, because that cast is being replaced. The check draws no UI of its own, like the resume it may lead into, and is bounded at 1.5 s. The recovery re-cast and the block-wait retry are not gated: both run only after the old socket is already gone, so they take the resume path directly.
- **A queued flick reads as sent.** The check above, and a resume when no line is held at all, leave `castStart` Idle for up to seconds. `castQueued` names the film (its `uriKey`) while it waits in `pendingCast` on a live `pairingJob`, or while a check runs (`CastQueuePolicy`; refreshed from both fields' setters, `pairingJob`'s setter and its completion, so a run that ends without clearing the film — superseded, or a resume ending on the repair face — clears the flag with it). That film's detail page reads it as committing (another film's page does not, and flicking it replaces the queued one): "Sending…" shows, the pad is disabled — so a second flick cannot restart the dial — and the pad keeps its poster in the sent state until it is enabled again, returning it to its seat only when the send ended without leaving the page (a page on its way out is still drawn through its exit, so the pad also waits while it leaves).
- **A line that just proved dead is hung up.** A startup that fails with `load_not_sent`, or with `load_unanswered` from the ten-second `loadAccepted` wait — never the 18-second `loadReady` wait, which an accept already proved — **and** heard nothing on the socket since `loadMedia` retires that socket after the terminal is published, or after the silent retry's teardown (`ControlLiveness.hangsUpAfterStartupFailure`). That cleanup has already cleared the current cast, so the teardown is not read as a loss to recover from, and neither the paired TV nor its pairing's trust is touched. The next dial — the silent retry's, or the next tap's — goes out afresh.
- **Foreground check.** `onStart()` (the activity's first composition and the Connect screen) and `onForeground()` (the activity's `ON_START`) check a held socket once, and only when no cast is live, starting or queued, no dial is in flight and no check is already running (`ControlLiveness.checksHeldLine`) — the two callers overlap, and a second check would spend budget to learn nothing. A dead socket is retired **quietly**: no route change, no face, no haptic, no re-dial. The Connect row stops calling the TV connected and the next cast resumes. Nothing probes on a timer; a router block (research/03) is not shortened by asking it more often.
- **The Connect row tells the truth about a closed TV.** A connected TV that advertises `sleeping` is Flick closed on the TV: the socket still answers, but every new cast gets `tv_backgrounded`. `DeviceRow` therefore no longer lets the link overrule that advertisement (`deviceRowFace`): the row drops the Connected badge for the asleep outline and reads "Flick is closed · open it on the TV". `ready` from a backgrounded TV means it is armed and a cast will open Flick; `sleeping` still means it will not, including while the TV is latched after a miss or after the viewer left a cast. NSD is a hint and can be stale, so nothing blocks a cast on it — the gate and the receiver's `tv_backgrounded` answer stay authoritative. The library pill and the detail page's flick pad are deliberately unchanged: they name the paired TV, have never claimed anything about the socket, and read no advertisement.

### Waiting out a router that has stopped forwarding

The measured home-LAN fault (research/03) is not something the app can repair, so it is something the app waits out. The router installs a **pair-scoped layer-2 block** between phone and TV: each device reaches the gateway and every other host at full speed, link-local ICMPv6 fails both ways, multicast still crosses — so mDNS goes on advertising a TV no socket can open — and it clears itself, at 13 m 43 s in one measurement and around 20 m in another. Every dial through one returns `EHOSTUNREACH` in about 40 ms warm, so the four-candidate resume sweep spent roughly a second and surrendered; against a fourteen-minute outage the app quit after one second and the viewer had to notice and restart the film by hand.

`ControlRecoveryPolicy` now carries a second window for exactly that fault. `waitsOutLoss` captures the film and the `CastRetryPolicy`-clamped position **above** the terminal in `onControlLost` — `cleanup()` nulls the current request and `retryCast()` spends the retry slot, so nothing later still names either — and `waitsOn` keeps the window open only on the two facts that make up the measured fingerprint: a completed sweep that ended on `DialFault.NO_ROUTE` — the only place a finished dial still holds the fault at all — **and** a paired record that answered a re-resolve in that same sweep. Both, because at socket level a pair-scoped block and a TV that has gone are the same errno: a receiver unplugged mid-film loses its neighbour entry on the phone, and from then on the kernel answers `connect()` with the block's own `EHOSTUNREACH`, while multicast keeps crossing a real block — so mDNS is the only thing that tells the two apart, and the fault alone would leave a face promising the film back from a TV that is off. It is the same evidence `dialPlacesTv` gates the copy on, and the promise and the wait behind it rest on the same of it. A receiver that is not listening answers with an RST and is never waited on. The cadence is capped exponential backoff, 5 s doubling to a **30 s** plateau with jitter that only ever shortens a wait, inside a **20-minute** window: Matter plateaus at 32 s, while pychromecast's 300 s and Jellyfin's 5 minutes would both be sitting at their plateau at the moment a fourteen-minute block ends. `nsd.start()` is re-armed on every tick because `SWEEP_BUDGET` at `SWEEP_PERIOD_MS` is five minutes of re-resolution and this window is twenty.

Four properties hold the window to being a background action rather than a second controller. It owns a **separate `Job`** — never `pairingJob`, which `resume()`, `refreshTvName()` and `runPairing()` share and `invalidatePairingAttempt()` cancels, including from inside the dial the window itself asks for (`blockDialing` is what keeps that one cancellation from ending every wait at its first tick). It is **invisible**: it moves no route, fires no haptic, and spends a dial only while the error face its own loss raised is still on screen — the same discipline `idleForNameRefresh` holds for the same reason, that a dial nobody asked for arrives on the Connect screen as a pairing and buzzes at nobody. That test is taken before the dial and a sweep against a block runs for seconds, so every navigation a person can make goes through `navigate`: leaving the face abandons a sweep in flight through the pairing generation, rather than letting it publish its own ending — the error face again, or the film starting on the TV — over the screen the viewer just chose. `routeIdleForNameRefresh` holds the same line from the other side, because the name refresh is a background caller too: cued by an unauthenticated advertisement, cancelling the window on its way through `beginPairingAttempt`, and silent by design, one let through on the error face would end a twenty-minute wait milliseconds after it armed and re-arm nothing. It **holds no locks**: `cleanup()` released the Wi-Fi and wake locks with the cast and no battery exemption is requested, so Doze defers these waits and the loop is written against an `elapsedRealtime` deadline it re-checks rather than against the delay it asked for. And it stands down on `cancelCast`, `stopCast`, `beginUserCast` (which `retryCast` routes through) and any other pairing attempt.

What it does at the end is a **new cast, not a reconnect** — the receiver tore its session down when the socket closed — so the viewer pays a re-buffer, and no user-facing string pretends otherwise.

Two hazards around it are handled rather than hoped about. A retry that lands minutes later reaches `CastServerService.start`, and from API 31 a foreground-service start made from the background throws `ForegroundServiceStartNotAllowedException`, which kills the **process**; the start path now answers `false` the way the stop path already swallowed `BackgroundServiceStartNotAllowedException`, and the coordinator raises `media_start_refused` — its own face, because nothing was bound and the bind failure's "another app may be holding the port" would be a cause invented for a refusal that named itself. The window also asks `foregroundStartAllowed` before spending an attempt at all, so in the ordinary background case it skips the tick and keeps waiting instead of burning it on a start that cannot succeed. **The practical consequence is that on API 31+ the automatic resume lands when the app is foreground (or during the visible window around it); backgrounded, the window keeps checking but defers the re-cast, because nothing short of a new permission can start a foreground service from the background.**

The blocking face itself is gated on freshness. `NsdDiscovery.advertisedNow` re-queries the paired record on the same 900 ms budget `refresh` uses and answers whether **this name** was re-stamped in this pass, and only then may `dialPlacesTv` let the copy place the two devices relative to each other; a resolve answered out of the platform's cache would otherwise let a TV switched off minutes ago convict the router. `DialFault.REFUSED` never reaches the face at all — an RST proves forwarding works. Where the resolve times out the face keeps the same identity and falls back to the hedged unproven copy. That copy was also rewritten: measurement falsified static isolation on both axes (the same pair streams fine most of the time, and a third wireless host reached both ends during a failure), so it no longer sends the owner looking for AP isolation, client isolation or a guest network. It says the router has stopped carrying traffic between these two devices, that this usually clears by itself within a few minutes, and — while `waitingOutBlock` is true, and only then — that Flick is still checking and will put the film back on where they left it. The back-to-library move stays reachable throughout.

### A direct link the phone holds alone, cleared from the phone

The mirror image of the receiver's case was measured on 2026-10-17. As a cast's traffic started, the phone's driver began a TDLS setup; the TV never received the third setup frame (it logged ten `TPK M2` retries while the phone logged `Ignore incoming TPK M2 retry … as TPK M3 was already sent`). So the phone held a direct link the TV did not: every frame the phone sent was lost, frames from the TV still arrived through the AP, and the TV's Teardown was dropped on the phone (`TDLS: No FTIE in TDLS Teardown`). The film never started (`startup_timeout` at 18 s), and the phone held the link until its own idle teardown 52 s after setup.

`PhoneDirectLink` asks `WifiManager.setTdlsEnabled(tvAddress, false)` on the phone, and only on evidence that the TV has stopped hearing this phone: a first frame not in after `FIRST_FRAME_PROBE_MS` (5 s) followed by a round-trip ping whose pong times out on a line still open, unless `loadReady` landed during the wait — the ping runs beside the rest of the first-frame wait, so a frame landing while it is out reaches Now Playing at once (`confirmAlive(…, roundTrip = true)` ignores inbound freshness, because the TV-to-phone direction is the one a half-set-up link leaves working); a held socket whose ping times out before a cast; a user-started resume whose last dial got no SYN-ACK or no route, before its second sweep; and a reattach dial with no SYN-ACK or no route while no byte has been served for 3 s. A socket that merely ended, a refusal or a denial is the TV hearing this phone and never triggers it. A teardown of a link both sides hold could leave the TV holding it alone, so it is never done on a healthy line; on a phone with no link to that address it is a no-op. Logged as `[lan] tdls teardown reason=<reason> accepted=<bool>` (`accepted` on API 34+). Needs `CHANGE_WIFI_STATE`, a normal permission; no wire change.

The same one-sided link was measured forming **after** the film had started (2026-10-17 23:27): the first frame landed at 2.6 s, the phone's driver began its TDLS setup at about 1 s, the TV missed the third frame, and from about 6 s every control frame from the phone — pause, play, stop — was lost while the film played on from the TV's buffer and the TV's state feed kept arriving through the AP. The startup probe never ran, because the first frame had already come. So while a cast plays, `watchDirectLink` sends a round-trip ping 8 s after the first frame and then 10 s after each check ends (`DirectLinkWatchPolicy`), and releases the link only when that one ping has gone unanswered for 6 s on a line still open — longer than the receiver's 4 s main-thread adoption of a mid-film `loadMedia`, which blocks the same read loop that answers pings. No second ping is sent behind an unanswered one, so pings stay one at a time for the receiver's `PingGate`, and the same unanswered ping never releases twice. Watch pings are added to both sides' rate-driven sets, so a fast one writes no line on either ring and a slow one still does. Logged as `reason=cast_unanswered`.

That watch repairs a mid-film break 6–16 s after it happens, which is uncomfortably close to the 14.3 s the receiver's buffer holds at a 100 Mbps peak and far past what it holds right after a start. So a cast now also runs a **network echo** from the moment its `loadMedia` is sent until it ends (`watchEcho`, `DirectLinkEchoPolicy`): about once a second (every five once the film has sat paused or finished for ten — see [The echo watch rests while the film does](#the-echo-watch-rests-while-the-film-does)), a TCP connect to the TV's port 7 with a 700 ms timeout. Nothing listens there, so a healthy TV answers with a reset, and a connect that succeeds or is refused is an answer; a timeout, or a host that turns out unreachable once the connect is under way, is a miss; anything else — no path that is provably the cast's Wi-Fi, a local refusal, a media server that is not running during a reattach — is no information and counts as neither (`WifiEchoProbe`). The probe must **provably leave over the Wi-Fi network holding the serving address**, never over whatever the default network is: the cast's sockets stay on the Wi-Fi they were opened on, and a probe that followed the default network would miss every time the phone's default moved to mobile data or into a VPN while the film played on untouched. It has two ways to be sure (`EchoMode`, journaled as `echo_mode mode=bound|routed|none` at a cast's first probe and whenever it changes):

- **bound** — the socket comes from the Wi-Fi network's own socket factory. This is the normal case.
- **routed** — under an ordinary VPN the platform refuses that bind: netd lets an app pick a network other than a secure VPN only if it can protect sockets, and this app cannot. The cast itself still works there, because such a VPN leaves the LAN out of its routes and the platform falls through to Wi-Fi. So the probe asks the kernel which source address an unbound socket toward the TV would get (a UDP `connect`, which sends nothing) and, only if that is the serving address, connects unbound and asks again afterwards. Both readings must match, or the probe is no information: before, because a route through the tunnel or mobile data could be answered by a different host with the same private address, or by nobody; after, because the default network can move during the probe.
- **none** — neither holds (a VPN that routes the LAN into its tunnel, Wi-Fi gone, or the phone serving from its own hotspot, where no Wi-Fi network holds the serving address and there is no direct link to release). The echo watch is silent and the ping paths act alone.

Nothing else is bound to a network — the control and media sockets are left exactly as they were, so a VPN setup that works keeps working.

Misses mean something only for a TV that answers at all, so they act only while that TV is **trusted** (`DirectLinkEchoTrust`, in memory, keyed by `tvId`): trusted once any probe to it is answered, seeded by one probe after every control handshake. Trusted and four misses in a row releases the link (`reason=echo_unanswered`), about 4–5 s after the break. The release is then verified by the echoes that follow: an answer is logged as repaired with the outage it ended; none within 5 s gets one more release; none after that ends the episode unrepaired, withdraws trust and stops releasing until an echo is answered again. At most six echo-driven releases per cast. One or two probes of no information change nothing, but three in a row end the streak and any verification without a verdict: misses on either side of a Wi-Fi drop are not one outage. A release that no echo has answered since still counts against the episode's two, so Wi-Fi that flaps cannot turn one outage into six releases. Every release path — this one, the two ping paths and the dial paths — goes through one `releaseDirectLink` that refuses a second release within 5 s of the last from any of them. The ping paths are otherwise unchanged and remain the only actors for a TV that is not trusted, with one exception: the mid-film ping watch does not release for a ping while an echo answered after that ping was sent is still fresh (2.5 s). After a long outage TCP's back-off can hold the pong past the echo's repair, and releasing then would drop a link that has just been proven; the ping is weighed again next period (`DirectLinkWatchPolicy.releasesFor`, journaled once per ping as `link_release_held`).

The echo is deliberately more eager than the ping it supplements, and the cost of that is known: a release during a two-way outage of four seconds or more can leave the TV holding the link alone. That is the fault the receiver now repairs by itself mid-film (below), which is why the two changes ship together and the receiver's goes on first.

### A dial the person started gets a second sweep

A resume is one sweep: one dial per candidate, at most four, then the face. The faults that meet a dial the person just started are often a second or two long — a VPN switching on or off destroys this app's sockets while routing settles, the TV's control server may be re-binding, a direct link one side just tore down blacks the pair out until the other follows — so `ResumeRetryPolicy` gives that dial exactly one more sweep, 1 s later, when the first met only transport faults and the phone is on Wi-Fi. Only one, because nothing is on screen while it runs and each sweep can cost a full connect timeout per candidate; only for a dial the person started (a tap to cast, Retry, the redial after a held socket fails its ping, or tapping a paired TV), because reattach, re-cast and the block wait each have their own window and a longer block-wait tick would outlast its foreground check. The 1.5 s wait for a fresh mDNS candidate is taken once per resume, not per sweep. Logged as `[ws] resume sweep=2 after fault=<fault>`.

### A stuck Wi-Fi direct link, cleared from the TV

At least one instance of that fingerprint is not the router at all. The phone's Wi-Fi driver sets up a **TDLS direct link** to the TV by itself under a cast's sustained unicast, and tears it down by itself once the stream idles, 10–32 s after a stop in the two measurements. When that teardown frame fails to send (the phone logs `TDLS: Failed to send message (action_code=3)`), the phone drops its half and the TV keeps its own. From then on unicast is lost in both directions, multicast still crosses via the AP, and a third host reaches both ends: the fingerprint above, exactly. Measured once (2026-10-14): blocked for twelve minutes after a stop, a TDLS teardown requested on the phone changed nothing (its supplicant had no such peer), and one requested on the TV restored both directions within six seconds.

`DirectLinkReset` makes that teardown routine, but only for a link this TV holds alone. A teardown of a link both sides still hold is harmful: the reference phone drops this TV's Teardown frame (`TDLS: Invalid MIC in Teardown - dropping packet`), so the TV forgets the link while the phone keeps sending into it until its own idle teardown — measured on 2026-10-14 as a 32-second blackout after a stop, long enough to fail the reconnect a VPN switch forced inside it. So when a cast stops or fails, or a control socket closes, `ControlServer` hands the phone's address to `DirectLinkReset.watch`, which checks at 45, 60, 75, 90, 105, 120, 150, 180, 240, 300, 450 and 600 s (`IdleLinkChecks`; four moments until 2026-11-17, which left up to 90 s between a failed phone teardown and the next look) — the first still after the phone's own teardown — and requests `WifiManager.setTdlsEnabled(address, false)` only if no cast is active and the phone does not answer `InetAddress.isReachable` (ICMP, then a TCP echo where an RST counts as an answer; about 3 s at worst). A process-wide epoch, advanced by every adopted cast and every later watch, retires a series the moment anything newer happens, so no check can land seconds after a later stop or during a cast owned by a recreated server; the cast check is repeated after the probe. A phone that answers needs nothing; one that is merely asleep or gone costs a no-op teardown. The address overload is used because this TV cannot learn the phone's MAC; the platform resolves it from the TV's ARP table, which kept the phone's entry throughout the measured block. On API 34+ the platform's answer is logged as `[lan] tdls teardown at=<trigger>+<s> peer=unanswered accepted=<bool>`. It needs `CHANGE_WIFI_STATE`, a normal permission, and changes nothing on the wire. A series stops early once one of its teardowns was accepted and a later check finds the phone answering.

**Mid-film.** Until 2026-11-17 none of this ran while a cast was active, so a TV-only link that formed during a film had no repair at all: the film died when the buffer ran out and stayed dead until someone stopped it. `MidFilmLinkGuard` (decisions in the pure `MidFilmLinkPolicy`) now runs one daemon thread per playing cast, from the first frame until the cast is invalidated or fails:

- **Starvation** is the trigger, read from two atomics the player keeps (`MediaStarvation`): since when the player has wanted media — `isLoading` while `READY` or `BUFFERING`, which Media3 holds true through a load's retry back-off and drops on a full buffer — and when the last **media-route** byte arrived, stamped by a `TransferListener` on the data source (subtitle bytes are not the film arriving). Paused on a full buffer, ended, idle and released all read zero. So does `READY` for up to 8 s while a subtitle is on its **first** fetch (`SubtitleLoads`): `isLoading` covers the subtitle too, and a slow one over a full video buffer is not the film starving. The 8 s is the media route's own read timeout, and a subtitle that is retrying holds nothing back, so a dead link cannot hide behind one for long. Subtitle loads are told apart by their route, not their track type — Media3 reports a sideloaded subtitle's loads as `TRACK_TYPE_UNKNOWN`.
- **Arming** is what makes an unanswered probe mean anything. While media flows the guard probes the phone with `isReachable` at the first frame and every 30 s after. An answered baseline arms it; an unanswered one **while bytes arrived during the probe** disarms it, which is how a phone that ignores pings is learned; an unanswered one with no bytes flowing says nothing — a paused film moves no bytes whether or not the link is broken — and neither disarms nor ages the last verdict. Arming is judged as of the moment starvation began, because no healthy probe can happen inside an episode.
- **Teardown** needs all of: armed, starved ≥ 5 s, three consecutive unanswered probes within this episode (700 ms each; one unanswered `isReachable` can take twice its timeout), 15 s since the last teardown, fewer than three this cast, and the cast still current when the radio call is made. Probing starts at 2 s of starvation; any answer resets the count, because a starved stream whose phone answers is not a link fault. Probes are not counted while this TV has no LAN address of its own. One follow-up probe 2 s after a teardown is only logged. A starvation episode reaches the log and the journal once it has lasted 5 s, or, when armed, at its first unanswered probe: a crawling stream starves for two seconds every few seconds, and against a phone that ignores echoes each of those would otherwise be a line.

Armed, the teardown lands about 6 s after starvation begins and the player's own retry (below) reconnects within seconds of it, inside the cushion in steady state. A wrong teardown — the phone unreachable for six seconds for some other reason while both sides held the link — is the reversed blackout described above, which the phone's echo now ends in about five seconds instead of thirty-two. Logged as `[lan] tdls teardown at=midfilm starvedMs=… misses=3 accepted=<bool>`.

**At cast start.** A pre-flight that comes back `Unreachable` right after a `loadMedia` arrived is the same fault's fingerprint: the phone just reached this TV, and this TV cannot reach the phone. Before failing the cast, `SessionController` asks the guard to probe the phone once (1 s); if that goes unanswered it tears the link down (`at=preflight`), waits 500 ms and re-runs the pre-flight, and once more 1.5 s later if that is still `Unreachable` — only while the cast is still current and inside the startup deadline, and never on a radio without TDLS. Anything but `Ok` then fails exactly as before.

### The state feed's two rhythms

A paused or finished cast used to cost the phone exactly what a playing one did: the wake lock held, a `state` frame every 100 ms, an echo probe every second, discovery browsing — for as long as the cast existed. The four changes below take out what nobody was using; a long pause goes further, with a third, resting rhythm on the TV and the phone's locks let go (see [A paused cast lets the phone sleep](#a-paused-cast-lets-the-phone-sleep)). No frame, field, capability or failure code changed, and **none of this has been measured on hardware**: the saving is read off the code, and a `dumpsys batterystats` run of a playing and a paused cast with the phone's screen off is what would put a number on it.

The receiver still samples the player every 100 ms (`ControlServer.stateFeed`, `STATE_TICK_MS`), but `StateFeedCadence` decides which samples go on the wire. The feed is **hot** — every tick emitted — for `HOT_WINDOW_MS` (3 s) after any of: an inbound command other than `ping` (stamped per connection in the read loop before dispatch; `ping` is excluded because the phone's link watch sends one every ten seconds and would keep the feed hot a third of the time); a change in `playing`, `phase`, `durationMs` or `volume` against the last frame sent; a position that moved more than `JUMP_MS` (1 s) from where the previous *sample* predicts it, which is a seek from the TV's own remote; the first speakable tick of a connection or a new cast id. It is hot for as long as the phase is `buffering`. Otherwise one frame goes out per `COLD_INTERVAL_MS` (1 s). A trigger emits on the tick that sees it, so a change is never delayed by the slow rhythm, and the gap between frames while a cast is speakable never exceeds one cold interval plus one tick — except at rest.

**The feed rests in a long pause.** Once the phase has been `paused` or `ended` for `RESTING_AFTER_MS` (60 s) with no trigger and no command other than `ping`, and the hot window has passed, one frame goes out per `RESTING_INTERVAL_MS` (10 s) instead, so the phone's CPU can sleep through the pause rather than wake once a second. Any trigger or command leaves rest at once, into the hot window and then the cold rhythm. Both values are a contract with the phone, mirrored there in `RestPolicy.TV_RESTING_AFTER_MS` / `TV_RESTING_INTERVAL_MS` because the apps share no code, and bounded above by the phone's finished-cast timeout, which ends a film only on ten minutes of `ended` frames no more than 30 s apart. A resting frame older than the phone's 2 s freshness window costs one ping round trip before its next command, and nothing else. The jump check compares consecutive samples rather than the last emitted frame because the sampled frame is refreshed on the main thread only while the app is started: a frozen position under `playing=true`, measured against a frame a second old, would read as a jump on every cold frame and hold the feed hot for good.

The phone learns the rhythm rather than being told it (`TvFrameRhythm`, stamped in `ControlClient.send` for every non-`ping` verb that was handed to the socket). The scrubber's "syncing" shimmer used to light when no frame had landed for 250 ms; that is still the threshold while the TV is provably hot from the phone's own sends — the current run of commands began at least `ROUND_TRIP_ALLOWANCE_MS` (400 ms) ago and the last one went less than `HOT_TRUST_MS` (2.5 s) ago, inside the receiver's three seconds with margin — and otherwise it is `COLD_SYNC_GRACE_MS` (1.5 s), one cold interval plus a tick plus jitter. So a stall during an active drag still shows at 250 ms, a drag's first touch and a thumb held still past the hot window do not flash it, and the price is that a stall in a drag's first 400 ms shows about 400 ms later than it did. The phone also tracks the resting rhythm (`TvFrameRhythm.onStateFrame`): a `paused`/`ended` frame that arrives once the TV has been settled, with no command from this phone, for `TV_RESTING_AFTER_MS` less `RESTING_LEAD_MS` (2 s early, so the phone's switch never lands after the TV's) is marked resting, and the shimmer's grace after it is `RESTING_SYNC_GRACE_MS` (11 s: the resting interval plus the cold grace). Whether a frame was resting is judged when it arrives, so a command sent after it still finds the gap before it explained until the TV's fast answer is due and `provablyHot` takes over. `TvFrameRhythmTest` mirrors the receiver's constants and fails if either side's tuning stops fitting the other's. `ControlLiveness.FRESH_MS` (2 s) is unchanged: it is now about two cold frames wide rather than twenty hot ones, and a frame late enough to miss it costs one ping round trip before a replacing cast, not a failure.

Between cold frames the phone runs its own playhead (`PlayheadExtrapolator`, pure; `PlayheadClock` is its Compose shell), because a head and two time labels drawn from frames alone would step once a second on a short clip and lag and skip seconds on a long one. Three invariants, each of which the first draft broke and a test now pins: the head **never runs unless the TV's position is provably advancing** — `PlaybackSession.frames` carries the last two accepted frames, and running needs the newest to have moved forward by roughly the time between them, so the receiver's picture hold at a cast's start, a rebuffer sitting on a skip target and a thumb held still are all frozen positions and the head stays where the TV is; **the lead restarts from zero** whenever running starts again and never exceeds `MAX_LEAD_MS` (1.5 s); and **the head never steps back during continuous play** — a frame that lands late or carries a stale position, behind the drawn head by less than the cap, is waited for rather than snapped to (whether or not it is good enough to prove motion: an unproven one stops the head where it is drawn until the TV catches up), while a pause, a backward seek, a larger jump, a skip or a scrub snaps. The redraw tick wakes at the next pixel of travel, the next whole second of the head or the next second of the time remaining, whichever is soonest, so both labels flip on time on any film length — one wake a second where the duration is a whole number of seconds, two where it is not; it waits on the window's frame clock, so nothing ticks with the screen off or Now Playing gone, and it lives in `PlayheadTicker`, a Unit composable with its own restart scope, so `RemoteContent` and `DockBar` recompose no more than they did.

A new TV with an old phone, or the reverse, only degrades cosmetically (an old phone flashes the shimmer at a drag's first move, steps its head once a second and shows the shimmer between resting frames; an old TV gives a new phone nothing to save and keeps sending a frame a second through a long pause, which wakes a resting phone each time), but the two are meant to be installed together.

### The echo watch rests while the film does

While the phase is PLAYING or BUFFERING the echo watch is exactly what the section above describes: one probe a second, four misses to a release. Once the phase has been PAUSED or ENDED for `IDLE_SETTLE_MS` (10 s) it probes every `IDLE_PROBE_PERIOD_MS` (5 s) instead (`DirectLinkEchoCadence.periodMs`, the one rule production and its test both call). No video is flowing then and the receiver's buffer is full, so a slower look loses nothing the film needs. Slow needs all of: the phase idle *now*; the last outcome ANSWERED; no miss streak and no release being verified; the echo policy still able to release for this TV (`canRelease`: trusted, not halted, not capped, budget unspent — when it cannot, the ping watch is the only actor, as it always was, and the echoes stay dense for it); no ping overdue; and ten seconds since the last non-`ping` command the phone tried to send. Any one failing returns the watch to one second, and the five-second wait is **interruptible**: the phase leaving idle, any command the phone attempts (`ControlClient.commandAttemptAtMs`, stamped whether or not the send succeeded, because a failed send is itself evidence) and a ping going overdue each wake it at once, with the next probe at most a second after the previous one began. The command wake is what covers the fault this watch exists for: with the phone-to-TV direction lost the play command never arrives, so the phase the phone hears stays PAUSED, and only the phone's own attempt says anyone is waiting.

The ping watch treats an echo answered in the last `ECHO_PROOF_FRESH_MS` (2.5 s) as proof that a late pong is only late. Five-second echoes make that proof stale more often than not, which would let a ping left unanswered across a pause release a link the dense echoes would have vouched for. So while echoes are sparse — the slow cadence, and 2.5 s after it ends — a ping whose six-second proof matures is **held once** (`DirectLinkWatchPolicy.verdict`, `HOLD_SPARSE`, journaled `link_release_held reason=cast_unanswered echo=sparse`), the echo cadence is woken, and the watch looks again after `SPARSE_RECHECK_MS` (3.2 s: the freshness window plus one probe timeout) rather than a full ten-second period, by which time the echoes it weighs are dense. One hold per ping, and only while the echo policy can release; otherwise the decision is the old `releasesFor` rule untouched. The recheck sends no ping of its own, so the watch stays inside `PingBudget`.

What it costs, stated: a link that breaks during a settled pause with nothing pressed is noticed at the next slow probe, so the echo release lands 4–9 s after the break rather than 4–5 s. A break followed by play on the phone, on the notification or on the TV remote is judged on one-second echoes from the press. Continuous play is unchanged. The switch is journaled as `echo_cadence slow=true|false`, at most one line per 30 s (`EchoCadenceJournalGate`), the last state always written.

**At rest neither watch runs.** Once the cast rests (below: fifteen minutes paused, nothing served, nothing asked) the echo watch sends no probe at all until the locks are back, and the mid-film ping watch (`watchDirectLink`) waits too (`CastRestBridge.awaitAwake`). A settled pause drains no buffer, their timers would stop with the CPU anyway, and a verdict on `elapsedRealtime` stamps from before the sleep would read every ping as overdue. Every way out of the rest wakes the locks first, so both watches are back at the fast cadence the moment the link matters again. The echo cadence reads as slow throughout the rest, so the ping watch holds for density rather than weighing echoes the rest never took; on waking the echo policy forgets its miss streak, its verification and its no-information run (`DirectLinkEchoPolicy.onRestEnded`) — keeping the episode's releases, the per-cast budget and the halt — and the ping watch forgets its sparse hold and recheck. An echo miss, or a ping found overdue, itself wakes a resting cast (`locks_wake reason=link`).

The probe itself no longer re-resolves its network every second. `WifiEchoProbe` used to walk `allNetworks` with a capabilities and a link-properties call for each on every probe; `EchoNetworkCache` now keeps the resolved Wi-Fi `Network` for the serving address while the watch runs, dropped by a pair of `NetworkCallback`s registered for exactly that long (any Wi-Fi network available, lost or changing link properties; the default network moving, which is how a VPN coming up is seen). A callback lands a moment after the change it reports, so two rules keep a stale entry from ever inventing a miss: a bind refused on a cached network re-resolves before the ROUTED path is considered, and a MISSED through a cached network is re-checked against a fresh resolve and becomes no-information unless that resolve still names the same network. Only a network the callbacks are guaranteed to cover (NOT_RESTRICTED, TRUSTED, NOT_VPN, and NOT_VCN_MANAGED from API 31) is cached; anything else, every seed probe outside a watch and every probe under a VPN that refuses the bind resolve fresh as before. The one difference in outcome is conservative: a network that changes during the connect now reads as no information where it could read as a miss.

### A paused cast lets the phone sleep

A paused cast held the phone's CPU awake for up to six hours after its last served byte (`WakeLockCeiling`), for a film drawing nothing from the media server. `RestPolicy` (`net/CastRest.kt`) lets the cast's CPU and Wi-Fi locks go once the pause has **settled** and keeps everything else — the foreground service, the media server, the control and library sockets and the cast — exactly as it is. No frame, field or capability changed.

- **When it rests.** `RestPolicy.rests`: the TV's `state` reports have been `paused` in an unbroken run, the newest of them is no older than `PAUSED_REPORT_FRESH_MS` (30 s, three resting frames — anything quieter is a feed in trouble, which a sleeping phone would notice late), and `REST_AFTER_MS` (15 min) have passed since the later of the pause's start and the last activity: a non-`ping` command, a served video byte, a TV library request, a TV subtitle request or the cast's start. `ended` never rests: a finished film has its own ten-minute end, judged on frames this phone must stay awake to receive. `CastServerService` asks on every 1 Hz sampler tick that served nothing, under its lock guard, and journals `locks_rest paused_ms=…` (`[cast] locks rest pausedMs=…`).
- **What wakes it.** The first sign the phone is needed takes both locks back, with the usual renewal, and journals `locks_wake reason=<reason>` (`[cast] locks wake reason=…`): `serving` (a byte served), `tv_phase` (a `state` frame with any phase but `paused`), `command` (any non-`ping` send the phone *attempted*, delivered or not), `library` (a TV library request that needs an answer), `tv_subtitles` (a TV subtitle search or download on `/o/`, marked again when it ends), `link` (an echo miss or an overdue ping), `control_lost` (the control socket closed or dropped; it also forgets the pause, so the reports before it say nothing after it), `tv_quiet` (the watchdog below) and `cast_ended` (the cast released its locks while resting). The wake re-takes the locks off the control socket's thread, since the lock guard can be held for seconds by a relisten.
- **The rest watchdog.** The phone's own timers do not run while it sleeps, and the TV holds an orphaned paused cast only ten minutes, so a broken path or a TV whose end of the socket died must be noticed well inside that. While resting, `RestWatchdogReceiver` holds one inexact `setAndAllowWhileIdle(ELAPSED_REALTIME_WAKEUP)` alarm `TV_QUIET_AFTER_MS` (30 s, three missed resting frames) ahead, re-armed through the same immutable `PendingIntent` by every TV frame that keeps the cast resting, so in a healthy rest the ten-second frames keep pushing it back and it never fires. Pushes are at least 5 s apart (`RestPolicy.WATCHDOG_PUSH_SPACING_MS`): a TV from before the resting rule sends a paused frame every second, and one alarm set per frame was a system call a second for the whole pause. When the frames stop it fires, holds a 10 s partial wake lock, and the locks come back with `reason=tv_quiet`, so the link watches can repair or reconnect inside the TV's hold. It is inexact because the app holds no exact-alarm permission: AOSP delivers an inexact one-shot within 0.75× its delay after the trigger (about 30–53 s here), though the documentation promises only "within one hour". A wake keeps the cast awake for at least the fifteen minutes before the next rest, longer than Doze's allow-while-idle spacing (about nine minutes), so that quota cannot hold back the next rest's alarm. The receiver is not exported, never starts the service, and in a recreated process does nothing; an alarm that outlives its rest wakes nothing and does not push the next rest back.
- **What it costs.** Nothing while the film plays: a cast that serves bytes or receives commands never rests. A resting phone answers its next command after a lock re-acquire and, if the freshest frame is older than 2 s, one ping round trip. The capacity monitor drops the first throughput reading after a sleep (see [Link capacity](#link-capacity)).

### A finished film ends its cast

A film that reached its end used to keep its cast for as long as anyone left it: the TV reports phase `ended` once a second, so the phone's cast service (`CastServerService`) held its CPU lock and Wi-Fi lock and the TV stayed on the film, for hours. Now the phone ends the cast once the TV's confirmed state for the current Active cast has been ENDED for `FinishedCastTimeout.TIMEOUT_MS` (10 minutes) in an unbroken run. Any other confirmed phase, or more than `GAP_MS` (30 s) without an ENDED frame, starts the count afresh: the TV repeats ENDED about once a second (`StateFeedCadence.COLD_INTERVAL_MS`), and once every 10 s after a minute of it (`RESTING_INTERVAL_MS`), so a longer silence is an outage during which the film may have been replayed. A finished film's locks never rest, so this phone stays awake to judge those frames. Times are `elapsedRealtime`. A different cast id starts from nothing, and the cast's cleanup, for whatever reason, forgets the count with the echo and ping watches.

It is decided only on a `state` frame, never by a timer, so old news never ends a cast: a line that has gone quiet is left to the reattach and its own terminal. The frame that completes the run is the one that ends the cast. It holds off while a newly picked film is queued in `pendingCast`, which Stop would drop, and while a reattach is in flight, when the `stop` would not reach the TV; the next frame asks again. `FinishedCastTimeout.takeExpiry` answers once per cast, and a stale or early ask uses nothing up.

The end is the viewer's own Stop — the same `stop` command, the same cleanup — with three differences: the journal gets one `cast_finished_timeout ended_ms=…` line first; the one-time support invitation is neither shown nor spent; and the phone leaves the Now Playing screen for Library but leaves any other screen where it is, since nobody asked for either. The cast service ends with its CPU and Wi-Fi locks. When "Library on TV" is on, the teardown opens the TV library's 30-minute ready window exactly as at any other cast's end, and that window has a service of its own (`TvReadyService`). The TV, given the `stop`, returns to its idle screen, which lets the panel sleep only when "Open when you cast" is on and the TV is not in Low Power Standby (`SummonPolicy.idleMayRest`); otherwise it keeps the panel on as before. Replaying the film afterwards means picking it again.

When the next episode autoplays, the TV asks for the next cast ten seconds after it offers the Up next card — for a card offered in the credits, before the end — so that cast normally never reaches the timeout. A card the TV only offers (Autoplay off, or "Still watching?" unanswered), or a next episode the phone refuses, does, and the card goes with the cast. The stop lands on a film the TV already counts as ended, so it is not taken as a credits sample.

### Discovery runs only while something needs it

`NsdDiscovery.stop()` had no caller: the browse opened at launch ran for the life of the process, through every screen-off cast. `FlickController.reconcileDiscovery` now keeps it only while `DiscoveryDemand` says it is wanted — the activity is started; a pairing, dial, resume or re-attach attempt is in flight; the block-wait window is armed; or a cast is live while the control connection is not CONNECTED, which is when recovery may need a fresh address — and stops it otherwise, which in practice is the backgrounded or screen-off phone with no cast or a healthy one. The reconcile is posted to the main dispatcher from every edge that changes the answer (lifecycle `ON_START`/`ON_STOP`, connection status, cast start and cleanup, each job's assignment and completion), and every reader of discovery (`refresh`, `advertisedNow`, the `NSD_RESNAPSHOT_MS` snapshot waits, the re-attach) calls `ensureBrowsing()` inline first, so nothing waits on the posted reconcile. `ensureBrowsing()` restarts the browse without re-arming the sweep budget; only `start()` — launch, opening Connect, the block-wait tick, as before — spends sweeps.

Stopping a browse is what makes a held record untrustworthy, because only a running browse or a record subscription ever reports a loss, and a restarted browse reports what it finds, never what it no longer does. So `stop()` marks every held record unconfirmed (`HeldRecordConfirmation`); a record is confirmed again only by a resolve issued after that stop or by a live subscription; and `RECONFIRM_GRACE_MS` (5 s) after the restarted browse reports started, every name still unconfirmed is put through the existing loss path, which re-resolves first and drops only if nothing newer lands. Until then an unconfirmed record can still be dialed — the stored endpoint is dialed first in any case — but nothing may call its address live: `NsdDiscovery.confirmedAt` gates `DialedHost.liveVerified`, so the failure copy keeps to its hedged form rather than claiming "same network" off a record from before a network change. `stop()` keeps the records themselves, no longer clears the in-flight resolve flag (a legacy platform allows one resolve per client and fails the rest until the first returns), and callbacks from a superseded listener — started, stopped, failed, found and lost — are ignored by identity, which also closes a pre-existing hole where an old listener's late `onDiscoveryStopped` nulled its successor.

### A stalled stream fails fast

The player's HTTP timeouts were sized for a link that is slow, and the measured faults are links that are **gone** in one direction: no byte will ever arrive on the old connection, and a repair on either device helps only a connection opened after it. So the media route now gives up quickly and asks again (`PlayerController`, `LanLoadRetryPolicy`): connect timeout 4 s (was 15), read timeout 8 s (was 30), retry delays 0.5, 1 and 2 s and then 3 s each (was 2–5 s), and 34 retries (was 20) so that one round of quiet retrying against a refusing phone still lasts about 100 s. After a repair the next attempt is at most a retry delay plus a connect away, instead of waiting out a 30 s read or TCP's own next retransmission. The **subtitle** route keeps its 30 s read timeout: the phone may spend up to 20 s reading a subtitle out of a slow document provider before the first byte.

A `503` from the phone is retried on the same schedule instead of ending the film; every other HTTP status is still a refusal and still fails at once. There is deliberately **no** limit on how long a cast may stay stalled beyond what the retry rounds and the four recovery attempts already impose: a phone left locked on a table resumes by itself when its Wi-Fi returns only because the TV is still asking.

### A cast outlives a Wi-Fi blip

When a station's IPv4 address is removed, Android's netd destroys every TCP socket bound to it (`SOCK_DESTROY` on address removal). A one-second Wi-Fi drop on either device therefore kills the control socket and the media connection on that side, while the other side keeps a half-open socket. Before this, the TV stopped the film on control loss even with 25–40 s buffered, tore its binding down on the first `null` address sample, and answered the same phone's reconnect with `busy(active_cast)` because it still held that phone's dead lease. The design record is `docs/blip-survival-plan.md`. **No frame, field, capability or failure code was added.**

- **Same-phone takeover (TV).** A connection authenticated with the current controller's `keyId` replaces it even while a cast is active; the displaced socket closes with `superseded` and cannot tear the cast down. A different `keyId` still gets `busy`. The takeover socket sends **nothing** until the phone's first `loadMedia`, because every sender reads any non-`busy` frame inside its 250 ms post-`resumed` window as a protocol error.
- **Orphan grace (TV).** Control loss of an `Active` cast with the TV in front holds the film for `ORPHAN_GRACE_MS` (10 min, see the next section) with a "Reconnecting to …" card. A `loadMedia` from the same `keyId` with the same `castId` and URL re-adopts it: `loadAccepted`, then `loadReady` with `probeLatencyMs = startupMs = 0`, the `state` feed resumes, and the player is untouched. Anything else is a new cast. Expiry ends it exactly as before (`control_disconnected` after the announce delay); Home, Back, a playback error, an address change or a Forget end it early. Startup-phase losses are unchanged.
- **Address debounce (TV).** A `null` LAN address is re-sampled every second for up to 20 s (`LanBlipPolicy`), or for `LAN_BLIP_FILM_GRACE_MS` (10 min) while a film is on screen. The same address returning keeps the binding and the cast, and the control server is restarted on the same port if it stopped listening; a different address, or none after the window, releases as before.
- **Reattach (phone).** Control loss of an `Active` cast keeps the media server, token and foreground service and stays on Now Playing with a "Reconnecting to … · the film picks up where it left off" banner. `ControlReattachPolicy` re-dials through the normal resume with 0.5/1/2/4/8 s backoff inside `WINDOW_MS` (595 s, under the TV's hold), then sends `loadMedia` with the same `castId`, URL and title and `startMs` at the last position. A `loadReady` with both latencies 0 is a re-adopt; anything else is a fresh start, after which the phone re-sends rotation and audio delay. A subtitle picked mid-reattach is re-sent as a same-`castId` duplicate so it reaches `onReloadMedia`. A changed phone address or a failure falls back to the existing recovery re-cast, block-wait or error face; the window ending goes to the terminal and its block-wait. The media server is re-listened on the same host, port and token when the phone's own address returns unchanged (`reuseAddress = true`).
- **Wi-Fi lock.** On API 34+ `WIFI_MODE_FULL_HIGH_PERF` is replaced by `WIFI_MODE_FULL_LOW_LATENCY`, which holds only while the app is foreground with the screen on. No public API keeps Wi-Fi out of power save with the screen off; the lock is kept for older releases.

### A cast outlives a long outage, and comes back on the same frame

The blip rules above were sized for a second or two. The outages that still cost a film were the ones that outlast the buffer: a phone carried out of range, a router that takes minutes to return. Both sides gave up inside a minute (40 s on the phone, 45 s on the TV), and the film the viewer then re-cast started from the last position the phone had *heard*, which trails the picture by everything the TV went on to play out of its buffer: up to 15 s at a 100 Mbps peak, and up to `maxBufferMs` (180 s) for a light file. **No frame, field, capability or failure code was added**, and either app alone still works against the other's previous build.

**Both sides wait about ten minutes, by two routes.** The phone re-dials for `WINDOW_MS` (595 s). What the TV does depends on whether it saw the socket die. When it did (its own Wi-Fi dropped, or the phone's socket was reset), the cast is orphaned and held for `ORPHAN_GRACE_MS` (600 s) under the "Reconnecting to …" card. When the phone simply went silent (carried out of range), nothing tells the TV: it sends no ping of its own, the half-open socket lasts until TCP gives up on it, and the cast stays `Active` on the dead lease with no hold and no card. That case is bounded by the player, which was already retrying the same URL: 34 load retries a round and four recoveries, eight minutes at the least against a dead path, longer where each connect has to time out. A phone back before the player gives up takes the lease over and re-adopts the film (the blip rules above), which carries on from its frozen frame with no restart; one back after it finds the failure retained and restarts the film at the resume point (both below). `scheduleRecovery` now re-prepares at the player's own position rather than `lastGoodPositionMs`, which is sampled every 500 ms while `READY` and so was up to half a second early, and wrong after a seek that never finished buffering.

The longer window is not free on the phone. The cast's server, foreground service, wake and Wi-Fi locks and a discovery browse stay up for all of it, where the 40 s window released them; a film nobody is coming back to pays that for ten minutes, and stopping the cast on the phone ends it. Dials are logged for the first `EAGER_DIAL_LOGS` (5), on a changed answer, and every `DIAL_LOG_EVERY`th (8) after, so minutes of identical dials do not push the loss that started them out of the log ring.

- **A film that is still showing picture outlives the hold (TV).** `CastReattachPolicy.holdExtensionMs`: a hold that runs out with the player `Playing` is extended by `PLAYING_RECHECK_MS` (30 s) at a time. Media still arriving with the control link down is a film nobody can drive from a phone, not one that stopped. One sample cannot tell a stutter from a film that has stopped, so the hold also looks 30 s ahead of its deadline, and a film found `Buffering` right after a look that found it `Playing` gets one more look. A paused film ends at the deadline; its resume point is kept.
- **The phone keeps dialing while the TV is still pulling (phone).** Past the window `ControlReattachPolicy.continues` goes on for as long as a byte was served inside `PULLING_WINDOW_MS` (180 s, the longest quiet gap between two buffer fills). Every way out of the window stops the server the film is playing from.
- **A phone that comes back without the film ends the hold (TV).** `ControlCommands.onPhoneReturned(keyId, leaseGeneration)` fires when a control lease is installed while a film is held. For the held `keyId` it starts `RETURNED_GRACE_MS` (15 s) on that lease. A reattach sends its load within a second or two; a phone that keeps the socket that long and says nothing has dropped the cast (a Stop while the link was down, an app restart), and the film ends quietly with `cast_end reason=dropped_by_phone` and no error card. The clock belongs to the one lease: `onControlLost` for it, or another lease displacing it, stops the clock and leaves the long hold standing, so a recovery that is still shaky (the socket dies before the load is out) costs nothing, and the phone's next socket starts its own 15 s. The one case it cannot tell apart is a returned socket that dies without the TV seeing it inside those 15 s: that reads as a silent phone and ends the hold, and because the stop is remembered the phone's next load restarts the film on the same frame instead of re-adopting it. A hold whose deadline arrives while that clock is running is extended by the same 15 s, so a phone back in the last seconds is not cut off mid-reattach. The post is made under `serverLock`, like every control loss, so a lease's loss can never reach the main thread ahead of its arrival.
- **A film that failed while its phone was away restarts for it (TV).** `CastReattachPolicy.restartsAfterFailure`: a retained failure is replayed only on the lease that was told about it. A `loadMedia` for the same `castId` on a later lease is the phone reattaching to a film it never heard had failed, so it starts the film again. Only a failure the link could cure does (`curedByLink`): every mid-film failure is marked retryable, so the code decides, and one of the `Unplayable` kind (`decoder_init`, `malformed_media`, the unsupported-format codes) is still the answer, as is any non-retryable one.
- **Leaving Flick on the TV stays left (TV).** `ON_STOP` now retains `tv_backgrounded` (not retryable) for the cast it tore down, including one that had already failed for want of the link and so has no live id (a failure of the `Unplayable` kind keeps its own, truer answer). Without it a reattach load minutes later found nothing retained, was taken as a new cast, and summoned Flick back over whatever the viewer had left it for. A teardown the network forced retains nothing. Back on the error card is not leaving Flick: the cast is still live on the phone, and its reattach restarts the film.
- **The reattach streak is a rolling count (phone).** `MAX_ATTEMPTS` (6) is counted over any `STREAK_WINDOW_MS` rather than as a chain, so a link that drops twice a minute and is put back each time never exhausts it. Direct-link releases inside one reattach are bounded: `EAGER_LINK_RELEASES` (3), then one per `LINK_RELEASE_SPACING_MS` (60 s).
- **The whole window having run ends in the block-wait (phone).** `fallbackServing(windowClosed = true)` no longer counts bytes at the loss, which are ten minutes old by then, so the loss goes to the retryable terminal and `ControlRecoveryPolicy.waitsOn` keeps checking behind it for another 20 min.

**The TV is the authority on where the film stopped.** `ResumePoints` (`session/ResumePoint.kt`) keeps one point per film per phone: `heardMs`, the position when this TV saw the control link go (equal to `positionMs` when it never saw it, as in the silent case above), and `positionMs`, where the picture actually stopped. A film is named by `FilmKey(keyId, title, durationMs)`, the only facts every `loadMedia` carries that survive a re-cast (the cast id and the URL token are new each time), and stored as a 128-bit digest so the record names neither the film nor the phone. Every teardown of a film that had started records one (`rememberStop`, called before the player is stopped: `fail`, hold expiry, Stop, Back, a replacing cast, `forceLocalTeardown`), except a Forget of the phone, which is owed no memory of what it was watching. `ResumePointPolicy.startMs` then answers a `loadMedia` whose `startMs` is non-zero and inside `[heardMs − HEARD_BEHIND_MS (195 s), heardMs + HEARD_AHEAD_MS (2 s)]` with `positionMs`. The phone needs no change: it follows the position the `state` feed reports, as after any seek.

- Zero is never moved. It is the viewer starting over.
- A start outside the window came from somewhere else (the film watched on from another TV) and is newer than the point.
- The point is forgotten at the first frame of any cast of that film from that phone, whether or not that cast used it; it is dropped for a film that stopped within `END_GUARD_MS` (5 s) of its end, expires after 30 days, and the store holds 32.
- The store is `flick_resume.xml`, excluded from backup and device transfer like the rest of this TV's state.
- Each use is journalled as `resume_point asked_ms=… start_ms=…`.

Limits worth knowing: a break in the first 10 s of a film re-casts from zero (the phone's own `MIN_RESUME_MS`), which the TV does not move; a film rewound on a second TV to within 195 s behind this TV's point starts at this TV's point; and the window cannot be narrowed when `heardMs == positionMs`, because that is exactly the silent case, where the phone trails the stop by the whole buffer.

### Wi-Fi re-association telemetry

`WifiAssociationMonitor` registers one process-lived `TRANSPORT_WIFI` `NetworkCallback` (`ACCESS_NETWORK_STATE` is already held) and logs every `onAvailable`/`onLost` that delivers a **new** `Network` object, with an `elapsedRealtime` stamp and the band, frequency, link speed and RSSI read at that edge. It exists to settle one question: if a new `Network` appears within ±30 s of a block ending, the block was ended by this phone re-associating and no app-side action could ever have shortened it; if none does, every station-inactivity-timer explanation dies too. Either result is decisive. Lines are anchored on the single token `wifi-assoc` so a pasted ring buffer filters down to the association history in one pass, and they carry a locally derived association **epoch** counter instead of any network identity — `wifiAssociationLine` has no parameter an SSID or BSSID could arrive in, and both would need a location permission this app does not hold. **Both apps emit the identical anchor and `atMs` key**, because the question is answered by laying the phone's ring beside the TV's and subtracting, and two spellings would make that a hand reconciliation every time.

**Only `edge=available` is evidence.** A network callback replays `onAvailable` for every already-up network the instant it registers, so a monitor's first arrival is the association it merely walked in on at least as often as it is a new one, and nothing inside the process can tell the two apart. That first edge is therefore named `first` and claims only what is known. It matters because it was measured: three app restarts inside four minutes each logged an identical `epoch=1` while the radio did nothing at all, and counting those is exactly the false positive that would make a ±30 s correlation agree with whatever it was asked.

Wire failures are stable lowercase codes with required `retryable` and optional HTTP status only when observed. Raw exception text is never serialized. Classification is evidence-conservative: actual parser/decoder/network/status evidence is used, while ambiguous codec/HDR failures stay broad (`unsupported_video_format`, `decoder_init`, or `unknown`). Phone-local pre-control/source/bind failures remain phone-only; adopted receiver failure reaches both devices only while control is still usable.

## The TV library

The TV can show the phone's video library and play from it with the remote. The binding
contract is [library-channel.md](design/library-channel.md); this section says where it lives.

- **A second socket, not a control-v2 change.** The phone dials `ws://<tv>:<control-port>/library`
  only while control v2 is authenticated to that TV, **Library on TV** (phone
  Settings › Your TV, on by default) is on and media access is granted. Its own HMAC proof uses the
  pairing key with the `Flick-Library-V1` domain, so the two routes can never accept each
  other's proofs, and the apps can be updated in either order. An old TV answers 404 and the
  phone stops trying until the next app start.
- **Phone side** (`sender/.../library/`). `TvLibrary` owns the link and the policy: it builds the
  catalog from the same rows, titles, sort keys and search text the phone's own library uses
  (`LibraryCatalogBuilder`), answers `play` through the exact entry a tap runs
  (`FlickController.flickToTv` / `startOver`), sends `casting` with every `loadMedia`, and serves
  detail, TMDB seasons (`TvSeasons`, 7-day cache) and thumbnails (`LibraryThumbs`; finished JPEGs are kept in `ThumbJpegCache`, LRU, at most
  200 entries and 3.5 MB, successes only, keyed by uri, row id, MediaStore modification time and
  size so an edited file never serves its old frame — more than the TV's own 120, so a scroll
  back through the TV's evictions still hits). The watched
  ledger (`WatchedLedger`/`WatchedStore`, newest 5000, not backed up) feeds Next episodes; an
  episode is watched at `ENDED` or when stopped inside the resume finish zone (a stored
  finish-zone checkpoint the ledger never saw is written to it when that item is cast again, so
  a rewatch keeps the mark), and the catalog
  carries when it was watched (`watchedAt`) and when its checkpoint was written (`playedAt`),
  both optional v1 fields (contract §5.1, §9). While a
  cast is live it does not rebuild or push; a push follows the cast's end. `CatalogPushTimer`
  times pushes: ordinary changes batch for 2 s, while the push after a cast ends, after the TV's
  refresh, or after a re-read the TV's library screen started settles for only 250 ms (`PushPace`,
  contract §5.2), with a 10 s wake lock behind it so a phone asleep in a pocket cannot stretch
  the settle. Nothing on the phone watches MediaStore: on `browsing` and on each socket's first
  `catWant`, at most every 30 s, the phone compares `MediaLibrary.changeStamp` with the stamp its
  last complete read began at and re-reads quietly (no loading note) only when they differ, so a
  video added to the phone reaches the TV without opening Flick on the phone (contract §6.5).
- **The ready window.** Android 14+ freezes a cached app ~10 s after it is cached and kills its
  sockets, which would drop the library the moment a film ends with the phone in a pocket.
  `TvReadyService` is a `connectedDevice` foreground service with a quiet "Ready for <TV>"
  notification, no standing wake lock (only the seconds-long ones below) and no Wi-Fi lock. It opens when a cast ends or the app goes to the
  background while the library socket is up, and closes 30 minutes after the last viewer
  activity on either device, two minutes after control is lost, on Stop, or at once when the
  setting is turned off. A start from the background happens only when Android allows it (the
  activity visible, battery optimisation off, SDK < 31, or the process already in the
  foreground-service state); otherwise the window stays shut and a TV `play` is refused with
  `background`, and the TV says what to change (open Flick on the phone, or let it run
  unrestricted in its battery settings).
- **Ready mode and the doorbell** (contract §8.1, §13). With the battery exemption, a verified
  pairing, media access and the setting on, and no Stop pressed since Flick was last opened,
  `TvReadyService` stays up with no time limit on its own silent `IMPORTANCE_LOW` channel ("Your
  TV can wake Flick"; LOW because the system raises a foreground service's MIN channel to LOW,
  and its own id lets the person minimise just this one), `START_STICKY`, and also starts from `TvReadyBootReceiver` (`BOOT_COMPLETED`,
  `MY_PACKAGE_REPLACED`; `RECEIVE_BOOT_COMPLETED`). It runs through casts beside
  `CastServerService`, which is not sticky, so a process that dies mid-film still comes back
  with a doorbell: a sticky restart is not held back by a live cast, `TvLibrary` closes the
  window for a cast only in window mode, and a cleared queued cast (`onCastQueueCleared`) opens
  it like a cast's cleanup. While a cast is served (`ReadyNotificationPolicy`, pure) the
  notification has no Stop, redrawn through `TvReadyService.refresh`, and a Stop that still
  arrives is ignored (`ready_window state=stop_ignored reason=cast`). `ReadyCheckReceiver`
  (non-exported, immutable PendingIntent) is a 15-minute inexact, non-wakeup `ELAPSED_REALTIME`
  repeating alarm, armed at process start (`FlickApplication` → `onProcessStart`, off the main
  thread), boot, update, ready-mode open or switch and sticky restart while ready mode holds;
  `ReadySelfCheck.action` (pure) cancels it, opens or reconciles the window, restarts a service
  this process wrongly thinks promoted (`TvReadyService.running`) or asks a running one to
  re-read its networks (`reevaluate`), journaling `ready_check` when it put something back. The
  window's life is journaled `ready_window state=…` (contract §8.1). After 30 idle minutes with no cast and the
  activity hidden and no connection attempt running (an open pair sheet doesn't count) it hangs up the library and control sockets quietly, so
  control's 15-s pings stop, and schedules nothing more. Inside it, `TvDoorbell` listens on TCP 47670 (falling back
  through 47679, then ephemeral; `SO_REUSEADDR`, failed candidates closed, an `accept` error backs
  off up to 1 s instead of ending the loop; five in a row with none working between them mean the
  socket no longer listens, so the listener closes itself and reports `onAcceptFailed(true)`) on a Wi-Fi private IPv4 address only, and only on a
  Wi-Fi network whose subnet holds a verified pairing's stored host (`DoorbellBinding`; a
  heuristic: another network on the same private subnet qualifies too); the service tracks every
  Wi-Fi network so a network switch moves the listener rather than dropping it, and re-asks the
  rule on its own thread whenever the pairings change (a `PairingStore.watch` listener), so a
  newly committed endpoint gets a listener and a `knockAt` at once. Nothing else would bind it
  again for hours, so `DoorbellNetworks` does (`DoorbellRebindBackoff`, pure): a failed bind is
  tried again after 1 s, 5 s, 15 s and then every 60 s while that address still qualifies (a
  different address or network starts over), and a listener that broke is bound again at once
  when it had been up 30 s or more, otherwise after those same waits, so one that binds and
  breaks cannot spin. `Handler` waits are on the uptime clock, so the first accept failure of a
  run and every wait of 5 s or less take `TvReadyService.holdBriefWake` (a 10-s, non-counted
  partial wake lock, tag `Flick:tv`); the longer waits run whenever the phone is next awake.
  The port goes to the TV in a `knockAt` library frame. Admission is per peer (one per 3 s,
  12 per minute) under a global 60 per minute (`KnockGate`; was 5 s, six and 30, loosened so the
  TV's follow-ups and LAN search land), on `SystemClock.elapsedRealtime` so
  the limits are in real time across deep sleep. An admitted connection takes its own partial
  wake lock (`holdConnectionWake`, tag `Flick:knockConn`, 4 s = the deadline + 0.5 s) before the
  hello and lets it go when handled; the handshake deadline is 3.5 s from accept
  (`KnockProtocol.DEADLINE_MS`, was 2 s). Refusals, drops (non-private peer, hang-up before the
  knock line, read error, a valid knock past the deadline) and the listener's bind, close and
  break are journaled (`doorbell_refused`, `doorbell_drop`, `doorbell_listener`), each kind once a
  minute with a count (`ThrottledLog`). A TV knock is a line-delimited
  strict-JSON exchange proved with the pairing key under the `Flick-Knock-V1` domain
  (`KnockProtocol`, pure and JVM-tested with the shared fixture). A valid one takes a partial
  wake lock (released at the TV's first catalog, when the knock is answered with nothing to do,
  when the knock resume fails or the library is refused outright, and otherwise after 20 s — a
  library dial that keeps failing relies on that cap); if control v2 is up it first pings that
  line, then redials the library (control to that TV alive), answers busy (control to another
  TV alive, or to another TV at all while the activity is visible), leaves an earlier knock's
  resume still dialing the same TV to answer it (`resuming`, lock kept; another TV's knock is busy) or runs the coordinator's silent
  resume
  (`CastCoordinator.silentResume` with kind `KNOCK`, `refreshTvName`'s shape: no repair mark, no
  route change). Kind `KNOCK` dials the knocker's address (at the stored port) first and then the
  stored endpoint (`ResumeCandidates.forKnock(knockFirst = true)`): the knock proves where the TV
  is now, and control v2 authenticates whatever answers. Other kinds keep a knock's address as a
  hint behind the stored endpoint. A `KNOCK` dial gives up on a silent connect and upgrade after
  3 s (`SilentResumeRetry.KNOCK_CONNECT_TIMEOUT_MS`, `ControlClient.resume(connectTimeoutMs)`);
  a TV that answered keeps the whole 6-s `OPEN_TIMEOUT_MS` for upgrade plus handshake, and every
  dial is journaled `knock_resume_dial`. That resume dials stored addresses only, so it does not
  start an mDNS browse.
  A resume a knock stands behind (kind `KNOCK` or `PROMPT`, or `OPEN` once a knock's late hint
  has joined it; `SilentResumeKind.knockBacked`, `SilentResumeRun.knocked`) gets one more sweep
  of the same endpoints when every failed dial was the network's and the phone is on
  Wi-Fi (`SilentResumeRetry.sweepsAgain`, pure): the TV reached the phone a moment ago, so the
  fault is short. Before it, a last dial that proved unheard (`PhoneDirectLink.provesUnheard`;
  a window that ran out after the upgrade is not that) with no stream served in the last 3 s
  drops the phone's direct link (`link_release reason=knock_unanswered`), and the knock's wake
  lock is re-armed (`TvReadyService.extendKnockWake`, only while still held), because the first
  sweep can use 12 of its 20 s and a `delay` does not count down while the phone sleeps. The
  pause before it is `SilentResumeRetry.pauseMs`: 1 s, but for kind `KNOCK` none, or 750 ms only
  when that release actually happened. Success re-arms it
  once more, so the library dial and the catalog build get the full 20 s however long control took.
  The same resume, journaled per kind (`knock_resume`, `open_resume`, `prompt_resume`, now with
  `sweeps=<1|2>`; the knock's own line is `knock outcome=resume` only when a dial-back really
  started, else `started=false reason=dialing`), also
  serves connect on open and the prompt's Connect below. Every failure releases the knock's wake
  lock, since a knock from the same TV that arrived meanwhile waits on it (`resuming`).
  Idle, the listener is the only thing running: it blocks in `accept` with no wake lock, timer
  or polling, so nothing wakes the phone until a TV connects. Once linked, each TV request
  frame (`ServeWakePolicy.wanted`: everything but `browsing` and unknown frames) takes the same
  10-s `holdBriefWake`, re-armed at most every 2 s (`MinIntervalGate`): a packet wakes a
  sleeping phone only long enough to be received, and the thumbnail encode, detail lookup or
  cast start behind it would otherwise sit half-done until the next wake. While Library on TV is
  on, Settings' battery advisory (shown only while the exemption is missing) names the TV waking
  Flick as a reason, and on Samsung phones the library row adds the Never sleeping apps step.
  Settings › Your TV also shows a "TV wake-up" row (`TvWakeStatusPolicy`, pure, read again on
  every resume): "Your TV can wake this phone" only once ready mode runs and the listener holds a
  port, otherwise the first thing in the way, in order: Library on TV off (tap turns it on), no
  verified TV, no media access (tap opens app settings), battery optimisation (tap asks for the
  exemption), Android's restricted standby bucket (API 30+, tap opens app settings), ready mode
  not started yet (it starts when Flick leaves the screen), not on a paired TV's Wi-Fi, or not
  listening yet on it.
- **Connect on open** (contract §3). `CastCoordinator.onForeground` runs the silent resume (kind
  `OPEN`, no knock host, no wake lock) to the last TV when `OpenResumePolicy.shouldResume` holds:
  the library setting on, a ready pairing (last, not `needsRepair`), media access granted,
  control v2 `DISCONNECTED`, no cast live, queued, starting or reattaching, no dial, resume or
  block wait running, no pair sheet or scanned-code card open, and none started in the last 15 s
  (`elapsedRealtime`). If foregrounding's held-line check retires a dead line, it asks again.
  Once control authenticates, `TvLibrary.reconcile` (it collects the connection state) opens
  `/library`. Journal: `open_resume ok=<bool> reason=<ok|failed|superseded|commit> dials=<n>`.
  A person's dial supersedes it through `pairingGate`, and so does tapping a TV that is not yet
  paired (`selectDevice`'s code-sheet branch invalidates a running OPEN or PROMPT resume, whose
  `CONNECTING` would otherwise hold the sheet's spinner). The Connect screen's confirm haptic
  reads how the connection was made: `CastCoordinator.connectSilent` is cleared by every
  `beginPairingAttempt` and set by `silentResume` and `refreshTvName` straight after theirs, and
  by `beginReattach` (a control recovery's reattach never passes through `beginPairingAttempt`, so
  it would otherwise inherit whatever the last dial left), so it is settled before control reaches
  `CONNECTED`; `connectBuzzes(previous, current, silent)` buzzes only on the step into `CONNECTED`
  when it is false. So no KNOCK, OPEN or PROMPT resume and no automatic reattach buzzes,
  and no screen-local flag can go stale after a dismissed sheet or a cancelled pairing. Starting
  an OPEN or PROMPT resume also clears that TV's "Not now" (`SilentResumeKind.personActed`).
  A knock that reaches an OPEN or PROMPT resume already dialing that TV (`resuming`) leaves its
  host with it as a late hint (`LateResumeHint`): after its own candidates the resume dials that
  host once, at the stored port, unless it already has. While any silent resume runs, its tvId is
  `@Volatile` (`silentRun`), and `knockReply` answers that TV plain rather than `ask`.
- **The "Connect?" prompt** (contract §13.5). The listener decides the `knockOk` before anything
  acts on the knock, through `TvDoorbell`'s `replyFor` → `TvLibrary.knockReply`
  (`KnockReplyPolicy`, pure, in this order): plain while a silent resume to that TV is dialing
  (even within a "Not now"), `declined` within 10 min of "Not now" for that TV (`PromptSnooze`,
  in memory, `elapsedRealtime`), plain under "Automatic", with the activity visible (`foreground` is `@Volatile` for this read), or with
  notifications unavailable; `ask` otherwise. On main, a `declined` knock journals
  `knock outcome=declined` and stops; a non-resume action is carried out as before whatever the
  reply; a resume with `ask` connects if the activity became visible, otherwise posts
  `ConnectPrompt` (journal `knock outcome=asked`, wake lock released), or connects and journals
  `prompt_unavailable` if it cannot. A plain resume in ask mode with the activity hidden
  re-checks the prompt too, and journals `prompt_unavailable` when it is still unavailable
  (`KnockReplyPolicy.resumeStep`). The notification is on
  channel `tv_connect_requests` ("TV connection requests", `IMPORTANCE_HIGH`, created beside the
  ready channels), one id per TV (`ConnectPromptIds`, above the fixed 42/43), "Connect to <TV>?" /
  "Flick is open on your TV.", public, auto-cancel, alert once, 60-s timeout; never a full-screen intent (limited to calling and
  alarm apps on Android 14+). Body → an explicit, immutable `MainActivity` intent carrying the
  tvId (`ConnectPrompt.EXTRA_OPEN_TV_ID`, its own request code) and the install's tap token
  (`EXTRA_TAP_TOKEN`). `MainActivity` is exported, so the token is what proves the intent came
  from the prompt: 32 `SecureRandom` bytes, base64url, made once (`ConnectPrompt.tapToken`) in
  app-private `flick_prompt_token`, excluded from backup and device transfer, never logged.
  `onCreate` (only without saved state) and `onNewIntent` remove both extras and call
  `onConnectPromptChoice(tvId, connect = true)` only when the token matches (constant-time,
  `ConnectPromptTap.tvId`); otherwise the extras are just dropped. From `onCreate` that runs
  before `ON_START`'s connect on open, which then sees the dial in flight. A stopped `singleTask`
  activity gets `onRestart`, `onStart` (connect on open dials the last TV) and only then
  `onNewIntent`, so the tap meets that dial instead (`PromptConnectPolicy` below).
  Actions → the non-exported `ConnectPromptReceiver` → `CastCoordinator.onConnectPromptChoice`.
  Connect follows `PromptConnectPolicy.step` (pure): it hands the knock's host to a silent resume
  already dialing that TV (`skipped=resuming`); if connect on open is dialing a different TV and
  nothing else owns the line, it supersedes that resume (`invalidatePairingAttempt`, which does
  call `endBlockWait`, and the PROMPT resume's own `beginPairingAttempt` would abandon a reattach;
  neither ends anything, because the supersede runs only when no other dial is in flight and no
  cast is live, so no block wait or reattach can exist; the superseded run journals `open_resume
  reason=superseded` and leaves the wake lock to its replacement) and goes on; it starts nothing
  while any other dial, pairing, block wait or resume owns the line (`skipped=busy`); and
  otherwise takes the knock wake lock (`TvReadyService.acquireKnockWake`)
  and runs the silent resume (kind `PROMPT`) with the knock's host as hint
  (`prompt choice=connect`, or `skipped=<no_pairing|cast_live|setting|linked|other_tv|busy|
  resuming>`); Not now snoozes that TV for 10 min
  (`prompt choice=later`). The prompt is cancelled when control authenticates to that TV, when
  the setting goes off, or when a knock finds the pairing gone. Settings › Your TV › Library on
  TV › When your TV opens Flick: "Ask me first" (default) / "Automatic", persisted as
  `connect_mode` in `flick_tv_library`.
- **TV doorbell client** (contract §13.4). Per paired phone the TV remembers `1|host|port[|proven]`
  in `flick_doorbell` (host of its last authenticated control-v2 or `/library` connection —
  `LibraryServer.onControlProven` records it from control too, so a DHCP move is learned without
  a knock first reaching the old host — port of its last `knockAt`, a recency stamp for when
  that host was last proven; excluded from backup, pruned and deleted with the pairing). An
  address belongs to the last pairing proven from it. It
  knocks only while STARTED with the control server listening on the LAN and no phone linked
  (the TV holds one controller, so it never wakes a second phone): once per STARTED period
  (again after a rebind, after any round that is out; journaled `rebind` only if a start round
  already ran this STARTED period) and on a remote key on the idle screen at
  most every 10 s. A start dropped because a phone was linked (`knock_skip reason=linked`) is
  owed again only if the drop that left no link was a **lost** one (a ping timeout, including a
  settled close code 1011; a socket gone without a Close frame; `outbox_full`, the phone
  having stopped reading; `cancelled`, the TV's own server stopping or rebinding; or
  `control_lost`, the phone's 1000 close with reason text `control`, sent by `LibraryLink.close`
  through `LibraryCloseText` when `TvLibrary` closes the link because control v2 was lost) in the
  same STARTED period with no round since. A
  phone's deliberate close (any other Close frame: library setting off, media access revoked, the
  ready-mode idle hang-up; a phone from before `control_lost` sends no text, so its control-lost
  close still reads as `peer_closed`) and a link the TV closes itself (superseded or forgotten)
  owe nothing: re-knocking then would show a false "Couldn't wake your phone" or undo the
  hang-up. `LibraryServer.serveSession` classifies the end (pure `LibraryClose.of` in
  `LibraryPolicies.kt`) and carries the `lost` flag through
  the hub to `TvDoorbell.onLinkChanged`. The TV pings
  each authenticated `/library` session every 60 s and closes it after 20 s without a pong
  (`LibraryServer`; control v2's settings are unchanged, and the phone's Ktor client answers the
  pings itself), so a phone gone without a close stops counting as linked. Only the receive
  itself is guarded (`incoming.receiveCatching()`; closed with a cause counts as a failed
  receive), so a timeout never escapes as a handler failure, while an exception from the loop
  body (`PhoneFrame.parse`, `readText`, `recordPort`, `hub.onFrame`, `hub.onThumbnail`)
  propagates and Ktor logs it with its stack trace; such a session still ends as `dropped`
  (lost), at once, without the 2-s close-code settle. When the receive failed or the end is lost
  (except `control_lost`, whose close handshake is the phone's), the `finally` cancels the
  session: a handler that returns normally makes Ktor 3.1.3 join the session, whose reader a dead
  socket holds for minutes, while the cancel releases the socket at once. The log line is
  `close reason=<peer_closed|control_lost|ping_timeout|dropped|cancelled|violation|superseded|forgotten|outbox_full|tv_closed>`;
  `peer_closed` is kept for a Close frame from the phone without the `control` text. A round knocks one
  phone at a time, most recently proven first, then phones with no stored host (searched only),
  moving on when a phone never answered or answered `declined`; the outcome ranks `answered` >
  `asked` > `declined` > failures. Connect 2.5 s, hello 2.5 s, `knockOk` 3.5 s (the phone's
  deadline is 3.5 s; 2 s on older phones); a second attempt 1.5 s later only when the connect
  failed; start rounds at least 6 s apart, and a phone's first knock waits 6 s after the last
  connect to it (an older phone's 5-s per-peer gate). `SocketKnockTransport` reports a
  `KnockDetail` beside the `KnockOutcome` (`KnockErrors.ofConnect` reads the errno text of the
  cause chain): a bind failure or `EADDRNOTAVAIL`/`ENETUNREACH`/`ENETDOWN`/`ENONET` is the TV's own
  network, `NO_LAN`, never unreachable, and a start round that met it is owed again at once up to
  `NO_LAN_ROUNDS` (10) per STARTED period, the face kept on "Waking". These timings live for the
  TV process, not the screen (`KnockTimes.process`). The TV also knocks again by itself
  (`KnockPolicy.AGAIN_GAPS_MS`, `armAgainLocked`): a round no phone heard, and a phone that
  answered plainly and did not link within the grace, are knocked again after 10, 20, 45 and
  90 s, as an owed start that passes every check a start does, journaled `trigger=again`, and
  quiet on screen until a phone answers; after those, a round whose best outcome was
  `unreachable` gets a quiet tail round every 2 min (`TAIL_GAP_MS`) while it would begin within
  30 min of the series' start (`TAIL_SPAN_MS`, `trigger=tail`). While follow-ups are still to come
  the face stays "Waking" until 35 s from the series' start and two of its rounds have ended
  (`KnockPolicy.patient`, `PATIENCE_MS`). A link **lost** while
  STARTED is knocked back 5 s later (`LOST_GAP_MS`; the phone's own 2-s library re-dial wins
  when it can), ahead of the series of four rather than as its first, at most three times
  between two remote keys (`LOST_BUDGET`); `asked`, `declined`,
  no LAN and no key are never knocked again. A knock made again wakes only whom
  `KnockPolicy.unaskedTargets` allows: nobody while a cast is loading or playing
  (`ControlServer.castActive`), only the phone whose control socket the TV holds
  (`ControlServer.controllerKeyId`) while there is one, every phone a start would otherwise;
  start, rebind and key rounds still knock everyone. A decline from a proven address holds
  automatic rounds off for the STARTED period or until a phone links. A phone that accepted no
  connection gets one direct-link repair per host and series (`KnockLinkRepair`, wired in
  `ReceiverApp` as the doorbell's `repair`): only with TDLS supported, no cast loading or playing
  (`ControlServer.castActive`), no media byte for 45 s, the TV last heard that phone 45 s or more
  ago (`KnockPolicy.mayRepair` over `KnockTimes.heardAt`: every control and `/library` frame the
  TV reads, auth and socket end, on `elapsedRealtime`; an end while the TV slept, told by
  elapsed time running 5 s past `uptimeMillis`, or after a failed quiet-socket check keeps the
  older mark) and a 1.5-s probe unanswered does the TV tear its end down
  (`tdls_teardown site=KNOCK`), wait 0.5 s and knock once more before the port sweep; the
  constraint is `DirectLinkReset`'s, never to tear down a link both ends still hold. Every skip
  is journaled `knock_repair skip=<reason>` (`KnockLinkRepair.blocker`).
  A 30-s grace after `knockOk` (`CONNECTING_GRACE_MS`, was 15 s) shows "Waking your phone…"; an
  authenticated control socket from a phone ends the round and clears the face too
  (`LibraryServer.onControlLinked` → `TvDoorbell.onControlLinked`). A failure falls back to
  today's idle text plus a hint chosen by `KnockPolicy.reason` (`KnockReason`: `NOT_RUNNING`,
  `NOT_FOUND`, `REFUSED`, `NO_LINK`, or the generic "Couldn't wake your phone. Check it's on
  this Wi-Fi and Flick's battery is set to Unrestricted."; copy in `idle_wake_hint*`). A phone
  whose stored port stays unreachable has its
  other listener ports (47670..47679) swept on the same host, 4 s in all, going on past a port
  that connects but sends no hello and stopping at one that sends a hello and then any `knockOk`
  or silence; a port the phone answers becomes the stored one. Still unreachable (or with no
  stored host), it is knocked at a host a search found earlier in this process (memory only,
  `KnockTimes.foundAt`) and then searched for across the TV's LAN (`TvDoorbell.search`;
  `KnockPolicy.searchHosts`, prefix from `LanAddress.prefixLength`): the whole prefix at /22 or
  narrower, else the TV's and the stored host's /24s, ports 47670 then 47671, 128 connects at
  once (`SocketKnockTransport` on its own `limitedParallelism(130)` pool), 2-s connects, 12 s in
  all, a full knock on every connect, ending at any `knockOk`; per phone once per 2 min (30 s for
  a key, 6 min in the tail). A found host is never stored, and its `ask` or `declined` holds
  rounds off no longer than a proven one's. On every STARTED, `LibraryServer.verifyQuiet` pings
  each `/library` socket quiet for 30 s on a 1-s / 4-s probe (Ktor 3.4.4 restarts its pinger when
  either value is set) and restores 60 s / 20 s, so one left while the TV slept closes as lost
  instead of holding the start's knock off. A round answered only with `knockOk` `ask` shows
  "Check your phone to connect" (a steady dot) until a phone links or 60 s pass, then the quiet
  text without the hint, and starts no automatic round meanwhile (an owed rebind round is kept
  and runs when the window ends); one where a phone declined and none answered or asked goes
  quiet. The TV journals
  `knock_round trigger=<start|key|rebind|again|tail> phones=<n> outcome=<…> sweep=<none|missed|found> ms= attempts= stored= host_changed= search= detail=`
  once per round, `knock_skip reason=<linked|no_target|no_lan|not_ready|gap>` when an owed
  start round did not run (once per reason per STARTED period), and `knock_search`,
  `knock_repair`, `knock_control_link`, `knock_grace_over`, `knock_face`, `library_verify`
  (contract §12, §13.4).
- **TV side** (`receiver/.../library/`). `LibraryServer` is the route: the same binding, `Host`
  and private-peer gates as `/control`, its own pre-auth permit pool, a 512-frame outgoing bound.
  `TvLibrary` implements `LibraryHub`: it assembles catalogs, keeps them in memory only (keyed by
  the phone's `keyId`, dropped on forget), derives shelves off the main thread, and owns the
  single outstanding `play`, the thumbnail queue and the Up next decision. Sorting, folder scope
  and search are ports of the phone's own policies with parity tests (`LibraryFold`,
  `LibraryNameOrder`, `LibrarySorting`, `LibrarySearch`, `LibraryFolderTree`).
- **TV screens** (`receiver/.../ui/library/`). Home (Continue watching, Next episodes, Recently
  added, Shows, Films, Home videos), Shows, Films, All videos with the phone's five sort orders
  and folder chooser, Search, a show page with season tabs, and a detail page. TMDB art loads
  from `image.tmdb.org` with Coil; only paths matching the phone's poster rule are ever turned
  into URLs. Items with no TMDB art get the phone's own still, at most 6 in flight. The art loader
  has a fixed 36 MiB memory cache (not a share of the memory class, which under `largeHeap` was
  about 77 MB that nothing trimmed during a film) and a 64 MiB disk cache; when a cast takes the
  screen the memory cache is trimmed to half (`trimLibraryArt`, Coil's `TRIM_MEMORY_RUNNING_LOW`
  behaviour), keeping the most recently drawn half decoded and leaving the rest to the disk cache.
- **Shelves.** Each show is anchored on the episode touched last (`watchedAt`, or `playedAt` of a
  resume of at least 2 minutes). Next episodes offers the first unwatched episode after the anchor
  and is ordered by the anchor's time; Continue watching shows an episode only if it is its show's
  anchor or the episode Play on the show would resume, newest `playedAt` first. A show with no times (an older phone) keeps the `(s,e)` rules.
  Contract §10.
- **Up next.** When an episode's cast ends and the next episode of that show is in the catalog,
  the TV draws the Up next card over the full-size film (the film is never scaled; see
  [Stage motion](#stage-motion-house-lights-the-tunnel-and-the-resync-wait)). It also offers it at
  the credits, once the time left is within the show's credits lead: the median of the last 3
  times left when the viewer left an episode early (a stop from the phone or the TV remote, a
  replacement by a new cast, or Play now, while no credits card is up; never an error, link loss,
  teardown or backgrounding),
  clamped to 20 s..3 min, 30 s by default, stored on the TV in `flick_credits` under a hash of the
  show key (excluded from backup). The lead is capped to min(learned, max(20 s, zone − 3 s)) with
  the phone's finish zone = max(30 s, 5 % of the duration), so skipping from the card always
  counts as watched; a phone whose catalog carries no `playedAt`/`watchedAt` (older, 30 s zone)
  gets a 27 s cap. At the credits the card offers only Play now and leaves Left/Right to
  seeking: OK plays now, Back hides it until `ended`, and seeking back past the lead plus 10 s (or the cap) clears it. With **Autoplay
  next episode** on (TV Settings, on by default) it asks the phone to play it after 10 s; after
  three autoplays with no key press it asks "Still watching?" instead.
- **What it never does.** The TV never receives a path, content URI, media URL or token on this
  channel, never fetches a URL the phone sent, and starts nothing itself: every cast is still
  minted and served by the phone through control v2. Titles, names, folders, ids and art paths
  never enter either device's logs or journal (§12 of the contract).

## Updating the TV from the phone

The paired phone can install a newer Flick TV over Wi-Fi, so only the first install of a TV build
that has the channel needs another route: **Set up Flick on a TV** from the phone where it can run,
a computer otherwise. The binding contract is
[update-channel.md](design/update-channel.md), and it is **frozen**: every later TV build arrives
on it, so later versions may only add frame types. This section says where things live.

- **The phone carries the TV build of its own commit.** `:sender` depends on `:receiver`'s APK of
  the same build type through the consumable configurations `carriedTvApkDebug` /
  `carriedTvApkRelease` (`SingleArtifact.APK`). The `carryTvBuild<Variant>` task (`CarryTvBuild`
  in `sender/build.gradle.kts`) copies it into a generated asset directory as `flick-tv.apk`
  (stored uncompressed, `noCompress += "apk"`) with `flick-tv.json`
  `{versionCode, versionName, size, sha256}`. Only `debug` and `release` carry one; benchmark and
  baseline-profile builds do not, and show no update action. Neither does a build with
  `android.injected.testOnly=true` (Android Studio's Run sets it for the whole build, which would
  make the TV APK testOnly, refused by `PackageInstaller` and `pm install -r`). A release phone therefore carries a
  release TV build (R8, debug keystore), which is also what makes the signatures match.
- **Build numbers.** Both apps' `versionCode` is `git rev-list --count HEAD` (root
  `build.gradle.kts`, `flickBuildNumber`; 5 when git is unavailable) and `versionName` is
  `1.0.<versionCode>`. CI must check out full history (`fetch-depth: 0`), or every build would be
  number 1. Two branches with the same commit count get the same number, so only builds from
  `main` should be offered to a TV. PRs merge with a merge commit, never squash or rebase: a
  squash replaces a branch's commits with one, so `main` would count fewer commits than the
  branch builds already installed, and neither the phone nor the TV takes a lower `versionCode`.
- **TV side** (`receiver/.../update/`). `ControlServer` mounts `/update` only when the build has
  `BuildConfig.IN_APP_UPDATES`, behind the same binding, `Host` and private-peer gates as
  `/control`, with its own permit pool (`UpdateLimits`: 2 sockets, 1 per peer). `UpdateServer`
  runs one session: handshake (`UpdateHandshake`, `Flick-Update-V1`), then `updStatus`, then at
  most one offer through `UpdateOfferPolicy` (busy → not newer → too large → storage of 2× size +
  64 MiB → bring Flick to the front within 5 s → "Install unknown apps" granted). One process-wide
  `UpdateSlot` holds the offer. The transfer (`UpdateTransfer`: ≤ 16 KiB binary frames, 180 s
  total, 15 s gap; a larger frame is refused by the engine's `maxFrameSize` with
  close 1009 before `UpdateServer` sees it, as contract §10 states and `UpdateServerTest` pins) streams to its own `incoming-<uuid>.apk` in app-private storage, hashing as it
  goes. `UpdateVerification` then checks hash → parse → package → signer set → version in that
  order (`AndroidApkInspector`, `SigningCertificates`). `AndroidSelfInstaller` stages the APK into
  a `PackageInstaller` session (`USER_ACTION_NOT_REQUIRED`, `INSTALL_REASON_USER`), and commits
  only if `UpdateCommitPolicy.mayCommit` still holds (no cast preparing or active, phone not
  forgotten); otherwise it abandons the session. If Android asks for confirmation
  (`STATUS_PENDING_USER_ACTION`), the TV shows Android's prompt and tells the phone `updConfirm`.
- **Bringing Flick forward.** Android shows install prompts only for a foreground app, so before
  accepting, the TV uses "Open when you cast"'s summoner (`ForegroundSummoner.requestFrontForUpdate`).
  That attempt is unscored in `SummonLedger`, so an update never counts as a summon hit or miss.
  If Flick is not already in front and the summoner refuses or misses (for example "Open when you
  cast" is off, "Display over other apps" is missing, or the TV is locked), the offer is refused
  `not_open` and the phone asks the person to open Flick on the TV.
- **After the install.** Before committing, the TV writes an install marker (`InstallMarkerStore`,
  device-protected prefs `flick_update`, excluded from backup). The new build's
  `PackageReplacedReceiver` (`ACTION_MY_PACKAGE_REPLACED`) reads and clears it, and when it names
  this build and is under 10 minutes old, starts `MainActivity` if "Display over other apps" is
  granted, which re-arms "Open when you cast" as a launcher start does. `MainActivity` sweeps
  leftover transfer files at every start. TV Settings shows **Updates from your phone: Allowed /
  Not allowed** (the "Install unknown apps" grant), and selecting it opens that Android page.
- **Phone side** (`sender/.../update/`). `TvUpdateController` (owned by `FlickController`) reads
  the TV's status when phone Settings opens (its row is Updates › **Your TV**), and after each
  control-v2 authentication while it is open. It dials only the endpoint control v2 last verified.
  **Update TV** appears only when the carried build is newer than the TV's and nothing is casting.
  `TvUpdateLink` streams the asset through the WebSocket's back-pressure; a send stalled for 15 s
  ends the attempt. While an update is offered, sending or awaiting its outcome
  (`holdsCasts`), the phone refuses to start a cast, including TV-library `play` requests
  (answered `busy`). After `updInstalling`, a Close frame means "not installed"; a connection that
  just ends means Flick TV is restarting, and the phone confirms the new build by the
  `versionCode` in `updStatus` at the next authentication, never by Flick being in front. If
  control v2 was seen dropping after the TV began installing and is still not back after 3 minutes
  (Android does not start Flick TV again without "Display over other apps"), the panel says Flick
  hasn't come back on the TV and asks the person to open it there, which also re-arms "Open when
  you cast" for those who use it; without a seen drop it shows the plain not-connected line.
  Either way the next authentication settles it. The phone waits 10 min 30 s after `updInstalling` (`UpdateExchange.INSTALL_MS`),
  30 s past the TV's own 10-minute limit, so the TV's Close frame arrives first. A TV without
  `/update` (HTTP 404, read from Ktor's message by `refusedAsNotFound`, pinned by
  `UpgradeRefusalTest`) is sent to **Set up Flick on a TV** where this phone can run it.
- **Play builds.** `-Pflick.store=play` (`flickPlayStore`) drops the carried TV build, the
  `src/updates` manifest overlay that declares `REQUEST_INSTALL_PACKAGES`,
  `UPDATE_PACKAGES_WITHOUT_USER_ACTION` and both receivers, and the `/update` route.
- **What a person sees on the TV.** A small card shows progress, then "Installing…". A refusal or
  failure shows one fixed sentence. The first time, Android needs "Install unknown apps" for Flick
  TV: the TV shows a card with **Open settings** and the phone says which switch to press.
- **Journal.** `update offer=<vc> outcome=<installing|refused:<r>|failed:<r>>`, then
  `outcome=confirm` or `outcome=failed:install`; the new build writes
  `update replaced version=<vc> relaunch=<sent|blocked|skipped>`.

## The phone updating itself

A release phone build that is not a Play build installs newer builds of itself from this
repository's GitHub releases. The contract and flow are
[phone-updates.md](design/phone-updates.md); security notes are in SECURITY.md, "Phone
self-update".

- **Gate.** `BuildConfig.SELF_UPDATE` (sender `build.gradle.kts`): `release` and not
  `flickPlayStore`. Only those variants merge `src/updates/AndroidManifest.xml`
  (`REQUEST_INSTALL_PACKAGES`, `UPDATE_PACKAGES_WITHOUT_USER_ACTION`,
  `SelfUpdateInstallReceiver`, `SelfUpdateJobService`). `BuildConfig.UPDATE_REPO` comes from
  `-Pflick.updateRepo` (default `AniketShahane/Flick`).
- **Publishing.** `.github/workflows/release.yml` after a green **Build** push to `main`
  (which includes starting both release builds on an emulator, `scripts/release-smoke.sh`, and
  a full phone-to-TV cast between two emulators, `scripts/cast-check.py`):
  wrapper validation, `:sender:assembleRelease` signed with the upload key from the `release`
  environment, signer pinned by `FLICK_RELEASE_SIGNER_SHA256` (checked by `apksigner` in its
  default pass and with `--max-sdk-version 27`), TDLS and carried-TV-build checks, then release
  `build-<versionCode>` with `flick-phone.apk`, `flick-phone.json`
  (`scripts/release-manifest.py`, which writes the verified pin as `signer`) and
  `flick-tv.apk`. Newest ten kept. The `FLICK_RELEASE_*` secrets must be exactly the keystore
  that signed the phone and TV builds already installed; any other key means GitHub builds can
  never update them (the phone shows **Signed differently**, the TV refuses the carried build)
  and switching costs uninstalling both apps. Bootstrap with one Mac-built release that has the
  API keys and is signed by that keystore.
- **Where things live** (`sender/.../selfupdate/`). `ReleaseManifest.kt` parses the manifest
  and builds the two URLs. `SelfUpdatePolicies.kt` holds the pure rules: automatic downloads
  only unmetered and never while busy (Check for updates downloads unmetered even then; anything else
  waits for **Download (size)**), which failures are remembered as a rejected build, panel
  checks at most every 10 minutes, the auto-install conditions, the manifest-signer pre-check
  and `SelfUpdateVerification` (hash → parse → package → signer set → version), run right
  after the download and again before each install. `SelfUpdateController` is the
  main-confined state machine, owned by `FlickController` as `selfUpdate` (null outside
  SELF_UPDATE builds), fed cast/TV-update/TV-setup/control changes. It is held off by
  `busy()` (cast, TV update, TV setup) and, for automatic downloads and installs, by
  `tvInUse()` (control CONNECTED, library link open, a dial or knock/silent resume running).
  While it is Installing, `castHeldForTvUpdate` refuses casts with `reason=self_update` and a
  play from the TV is answered busy. Events for sessions it abandoned are ignored.
  `SelfUpdateHttp.kt` has the two Ktor requests (every early exit cancels the response and its
  body; a CancellationException is rethrown only when the caller really was cancelled);
  `SelfUpdateAndroid.kt` has the Ktor CIO client (redirects followed, https only), the
  download into `noBackupFilesDir/selfupdate/`, the `PackageInstaller` session, the status
  receiver, the confirmation notification (channel `flick_updates`, id 44), the 12-hour job
  (rescheduled only when its shape changed) and the `flick_selfupdate` preferences (auto
  switch, the pending build, the rejected build, the build last announced; written with
  `apply()`).
- **Watchdog.** A commit Android leaves unanswered for `INSTALL_WATCHDOG_MS` (10 minutes) is
  abandoned: Failed(install), casts released, its late answers ignored like any abandoned
  session's; the download stays for **Update now**.
- **"An update is ready".** An automatic install held only for "Install unknown apps", with
  Flick not in front, posts one notice per downloaded build (`SelfUpdatePolicy.readyNoticeDue`,
  the build kept as `readyNoticeFor` once shown) on the same channel and id 44; its tap opens
  phone Settings (`MainActivity.EXTRA_OPEN_UPDATES`).
- **Settings.** `ui/screens/SelfUpdateSection.kt`: the **This phone** row, the automatic switch and
  **Check for updates** in Settings › Updates, around the **Your TV** row. Each resume
  calls `panelShown()`, which re-reads "Install unknown apps" (cached otherwise; also re-read
  on `onForeground`) and checks if due. **Allow Flick to install updates** is hidden while busy
  and, on Android 11, which kills the app when the grant is given, also while the TV uses the
  phone; there it says Flick restarts.
- **API keys.** `net/ApiKeys.kt`: `FlickApplication` calls `ApiKeys.install` first; a non-empty
  `BuildConfig` key that differs from the stored one is written to `flick_api_keys`; reads
  prefer the build's key and fall back to the stored one. The write is a `commit()`, made only
  when a key changed. `FilmPosters`, `FilmDetailsStore`,
  `TvSeasons` and `OpenSubtitlesKeyStore` read through it. A phone with no stored key needs one
  keyed build: a GitHub build when the `release` environment holds the keys (phone-updates.md
  §7), else one from the Mac. Where each key came from is logged at every process start,
  `[keys] tmdb=<bundled|stored|none> opensubtitles=<…>` at info level (release builds drop
  debug lines) and as `tmdb_key` / `subtitles_key` on the journal's `process_start`; never the
  key. With no TMDB key, Settings › Library shows Film posters as off with the reason instead of
  hiding the row, and the build prints `Flick phone build: TMDB key absent` when it configures.
- **Logs.** Area `selfupdate`: trigger, version codes, sizes, fixed problem names, exception
  class names, install status codes.

## Setting up Flick on a new TV

The phone can install Flick TV on a TV that has none (or an older one) over the TV's Wireless
debugging, so a computer is never needed. Later updates then use the update channel above.
Security notes are in SECURITY.md, "TV setup from the phone".

- **Requirements.** Phone on Android 10 or later (RFC 5705 export, `SSLSockets`, is public API
  from 29); TV on Android TV 13 or later, which has Wireless debugging. Both on the same Wi-Fi.
  The entry is hidden when the build carries no TV build (`AssetCarriedTvBuild.load` returns
  null: Play, benchmark and profile builds) or the phone is below Android 10. Play builds set
  `BuildConfig.TV_SETUP = false` (sender `build.gradle.kts`), so `FlickController` never builds
  `PlatformTvSetupBackend` and R8 strips the adb client and its trust-all TLS from them.
- **Where things live** (`sender/.../tvsetup/`). `TvSetupApi.kt` holds the interfaces.
  `AdbIdentities.kt` (`newAdbIdentity`), `Spake2.kt` and `AdbPairing.kt` implement `adb pair`;
  `AdbTransport.kt` (`AdbConnector`) the connect handshake and one-at-a-time `exec:` streams;
  `TvSetupCommands.kt` the fixed commands, their parsers and `TvSetupSteps`. `AndroidAdbTls.kt`
  holds `AndroidAdbTls` (platform TLS 1.3, client certificate from the setup's identity, any
  server certificate) and `PlatformTvSetupBackend`. `NsdAdbDiscovery.kt` browses
  `_adb-tls-pairing._tcp` and `_adb-tls-connect._tcp` (API 34+ `registerServiceInfoCallback`,
  otherwise serialized `resolveService`, retried up to 6 times with a growing 250 ms backoff on
  `FAILURE_ALREADY_ACTIVE`, since cast discovery shares the app's one NsdManager client), keeping
  private IPv4 hosts only, while the setup screen is composed or a setup runs. A refused cast only
  asks Settings to show the screen (`openScreen`); discovery starts when the screen composes
  (`screenShown`) and its disposal ends it. `AdbPortScan.kt` finds a TV's open TCP ports with bare
  non-blocking connects (see **Finding the ports**). The list offers the TVs this phone knows from
  casting (the last pairing and the cast device list, by their Flick names) and any TV advertising
  a pairing code ("TV at address"), never an adb mDNS instance name, which the TV chooses.
  `TvSetupController.kt` is the state machine, owned by `FlickController`.
  The UI is `ui/screens/TvSetupScreen.kt`, shown inside Settings from the **Set up Flick on a TV**
  row in Settings › Your TV.
- **Flow.** The person turns on Developer options and Wireless debugging on the TV and chooses
  **Pair device with pairing code**, picks the TV from the list (or types its IPv4 address, with
  or without the port the TV shows after it) and types the 6-digit code. The controller then:
  creates a fresh identity → finds the pairing port and pairs → finds the connect port and
  connects (a port that answers as Wireless debugging and then turns the key down, or drops the
  connection before it is up, is tried again there with the same identity for about 15 s
  (`RIGHT_PORT_RETRY_MS`): adbd answers the pairing before the framework stores the key, and it
  is the right port either way, so a refusal also ends the search for other ports; a port that
  hangs up on adb's greeting gets two more tries, 0.3 s and 1 s later (`HUNG_UP_RETRY_MS`),
  because adbd names a connection after its socket number and turns a new one away while the
  search's own touch of the port is still being taken down) → reads the installed
  version → if the TV's is newer, stops (`TV_NEWER`); if equal, skips the install; otherwise
  streams the carried APK into `cmd package install -r -S <size>` with progress → grants "Install
  unknown apps" and "Display over other apps" with `appops` and reads both back → opens Flick TV
  (option, on by default) → turns Wireless debugging off (option, on by default; always last,
  since the connection drops) → closes the connection and drops the identity.
- **Finding the ports.** Wireless debugging's pairing and connect ports are picked by the TV's
  kernel, and the mDNS records that name them do not reach every phone (on the first real TV
  the phone's list stayed empty). So mDNS and a typed port are only shortcuts: for each of the two ports
  the controller tries, in order, the port given (the chosen mDNS service's, or the one typed),
  any port discovery names for that host, then every open port `AdbPortScan` finds on the TV. The
  search starts the first time there is nothing else to try, runs once per setup and stops when
  the setup ends. It probes 32768..60999 first (Linux's default local range, where both ports
  are), then 1024..32767 and 61000..65535, 48 connects in flight until the TV has answered one
  and doubling each round up to 384 after, 900 ms each; ports left unanswered by a TV that
  answers others get one more probe (unless more than 16,384 are, which is a host dropping them
  on purpose). 192 probes with no answer of any kind end it as "nothing there". The search also
  stops once the phone has connected, so it never shares the TV's Wi-Fi with the install. A port
  that is not the pairing server fails the TLS handshake or the first packet and the next is
  tried, up to 16 searched ports for each of the two (`MAX_SCANNED_TRIES`), so a mistyped
  address of a machine with many open ports cannot hold casts for minutes. A given port that
  fails the way a Wi-Fi hiccup does (`timeout`, `io`) gets one more try. adbd's plain port
  (5555 on many TVs) answers the adb greeting with a request for a key; that is another port,
  not a refusal. adbd's
  pairing server keeps its port and code through failed connections but ends the pairing after
  20 of them (`kMaxPairingAttempts`), and a bare probe counts as one. A search therefore costs
  it one probe (two, if the first answer came after its 900 ms), and after a wrong code the
  controller remembers where the pairing server answered (`pairingServer`) so **Try again** goes
  straight there without another search. Pairing with no port left ends as `NO_PAIRING_CODE`
  when anything at the address answered a probe or an attempt and `NOT_REACHABLE` when nothing
  did.
- **Retry.** After `WRONG_CODE`, `NO_PAIRING_CODE` or `NOT_PAIRED` the TV's pairing dialog may
  have been opened again on a new port, so **Try again** drops a typed port and keeps the
  address (`TvSetupInput.addressAfterRetry`, by `retryNeedsNewPairingPort`); the chosen TV stays
  chosen. The intro says that installing over an existing Flick TV restarts it and stops
  anything playing on it, from any phone (`install -r` kills the process).
- **Signed differently.** When Android refuses the install as `INSTALL_FAILED_UPDATE_INCOMPATIBLE`,
  the screen asks before uninstalling (which clears Flick TV's pairing and settings); confirm
  uninstalls and installs again, decline ends the setup with the TV untouched.
- **Manual port.** Only if neither discovery nor the search yields a port adbd answers at does
  the screen ask for the port shown under **IP address & Port** on the TV's Wireless debugging
  screen (`WaitingForConnectPort`); a connect service that turns up meanwhile on a port not yet
  tried is still used. If the Wireless debugging port refused the key (`NOT_PAIRED` after the
  retries), or connecting at a typed port fails (`NOT_REACHABLE`), the phase is
  `WaitingForConnectPort(retry = problem)` with a message, with the same identity. Leaving the
  screen while a port is asked for ends the setup.
- **Time limits.** Waiting for a port (found or typed) ends after 10 minutes and the reinstall
  question after 5, as `TIMED_OUT`, so a forgotten setup stops holding casts and its connection.
  A pairing attempt has 5 s to connect and 6 s per read, and adbd's first answer at connect
  (STLS) 3 s, so a port that is something else costs seconds at most. The rest of the connect
  handshake (TLS, the device's CNXN) uses a 15 s read timeout; after that
  each message waits up to 180 s, each command has an overall deadline (60 s, 10 minutes for the
  install) and may receive at most 1 MiB before the connection is dropped.
- **Threads.** Every socket and shell close runs on the IO dispatcher under `NonCancellable`:
  closing a TLS socket sends close_notify, which Android refuses on the main thread with a
  `RuntimeException`. Pairing and connecting hand their raw socket to the run before blocking, so
  Cancel closes it and the blocked IO thread returns at once (a cancelled pairing cannot finish on
  the TV). The screen stays on while a setup runs, so the phone cannot freeze the install by sleeping.
- **Holds.** Setup refuses to start while a cast is live, queued, starting or reattaching
  (`BUSY`) or while a TV update holds casts (`UPDATING`). From pairing until it ends,
  `holdsCasts()` makes the phone refuse casts exactly as a TV update does (the tap lands on the
  setup screen) and keeps **Update TV** from being offered. Cancel closes the connection, which
  makes an install in progress fail on the TV with nothing installed.
- **Failures.** Wrong code (the TV allows many attempts with one code, so the person rechecks it),
  no pairing code showing, not reachable, TV newer, no space, install failed, kept the differently signed
  build, connection lost, cancelled, timed out: each one fixed sentence and **Try again**, which
  pairs afresh. Failures after a connection add that Wireless debugging is still on. A break while
  reading the TV's PeerInfo is a network failure; only an AES-GCM failure on it is a wrong code. Steps are idempotent, so a retry after a lost connection
  skips an install that already landed.
- **Done.** The done screen also says the phone still pairs with the new Flick TV the usual way
  (scan its QR or enter its details) before updates from the phone work.
- **Logging.** Area `tvsetup`: phases, byte counts, version codes, `INSTALL_*` tokens
  (`INSTALL_[A-Z_]{1,56}`, anything else is `unknown`), timings, where each port came from
  (`given`, `found`, `scanned`, `manual`), how many ports the search found, what discovery
  reported by kind, and the class and message of a pairing or connect error with every digit
  replaced by `#` — never the code, keys, addresses, ports, service names or command output.
- **Proof against a real adbd.** The unit tests replace TLS and NSD with fakes, so
  `WirelessDebuggingInteropTest` (`sender/src/androidTest`, workflow `wireless-debugging.yml`)
  has an emulator set itself up through its own Wireless debugging over the platform TLS stack:
  it checks NsdManager discovery and the port search, then drives the real `TvSetupController`
  with `PlatformTvSetupBackend`, the carried TV build and a discovery that says nothing, given
  only the device's address: a wrong code, then the right one, through pairing, connecting, the
  install, both permissions and turning Wireless debugging off. The `google_apis` images are
  debuggable builds whose adbd takes any key (`adbd_tls_verify_cert: auth not required`), so
  on them a connect proves the protocol but not that the pairing registered the key. The Play
  Store image in the matrix is a locked build: there a key that was never paired must be
  turned down as `AdbNotPairedException`, and the setup's connect succeeds only because it
  paired. It runs on the emulator's own
  address, so it proves the protocol and the flow, not behaviour over real Wi-Fi.
  `tools/tvsetup-probe` runs the same client classes from a computer against
  a real TV (`scan <tv-ip>`, `pair <tv-ip> <pairing-port> <code> …`).

## Privacy and diagnostics

Pairing preferences are excluded from legacy backup, cloud backup, and device transfer. The notification names the video the user is casting and the TV they are casting it to — it is a media notification and both are the point of it — and still omits URL, token, and private address. Diagnostics may show redacted probe/startup time, HTTP status, Wi-Fi band/link speed/RSSI, decoder, resolution/HDR class, and buffer/rebuffer/drop/recovery counters; export/log/committed evidence must not include pairing material, full URL/token, raw private address, SSID/BSSID, serial, or title.

The TV reads its own Wi-Fi link (band, frequency, link speed, RSSI) every 2 s on `Dispatchers.IO` while the state feed runs, never on the main thread: `getConnectionInfo` is a binder call into system_server, and the radio refreshes RSSI only every few seconds. The 2 Hz diagnostics snapshot copies the latest reading; the `wifi_link` incident is journalled from that copy, and nothing is journalled before the first reading exists. The bind reconciler's LAN-address samples (`LanAddress.current()`, `hasAnyIpv4()`) also run on `Dispatchers.IO`.

### Runtime logging

Both modules ship one small logger with an identical shape: `FlickLog` in `receiver/util` under tag **`FlickTV`**, and `FlickLog` in `sender/util` under tag **`FlickPhone`**. Line format is `[area] key=value key=value`.

The shared core `area` vocabulary is `bind`, `lan`, `nsd`, `ws`, `auth`, `pair`, `cast`, `probe`, `player`, and `http`; the receiver additionally uses `subtitle` for selection-only MIME diagnostics, and `summon` for "Open when you cast"; both use `update` for the update channel (version codes, byte counts, timings and fixed reasons only).

**`summon` (receiver).** No line carries an address, a token or a cast id; attempts are a per-composition counter, so ids restart at 1 when the composition is rebuilt.

- `[summon] access=… enabled=… blocked=… armed=…` — at every `ON_START`.
- `[summon] access changed access=…` — the overlay permission changed while the watcher was registered.
- `[summon] service start`, `[summon] service stop reason=off|no_access|blocked`, `[summon] service failed reason=<exception simple name>`.
- `[summon] refused reason=off|no_access|blocked|stale_address|locked|latched|start_threw` — the cast gets today's immediate `tv_backgrounded`.
- `[summon] request attempt=… sdk=… interactive=… svc=… sleptMs=…` — the trampoline was started.
- `[summon] wake created|hop attempt=…`, `[summon] wake giveup attempt=… reason=timeout|abandoned|keyguard`.
- `[summon] opened attempt=… waitedMs=…` — `MainActivity` reached `STARTED`.
- `[summon] abandoned attempt=…` — the cast was cancelled during the wait.
- `[summon] missed attempt=… kind=blocked|late|asleep waitedMs=… strikes=… sleptMs=…`, `[summon] blocked strikes=…`, `[summon] corrected attempt=… kind=late unblocked=…`.
- `[summon] latched reason=left_during_cast|bounced`.
- `[summon] row pressed from=<row>`, `[summon] settings unavailable`.
- `[nsd] readvertise trigger=on_stop|background_change port=… state=ready|sleeping` — the advertisement while stopped; `[nsd] sleeping trigger=on_stop` is still written when `ON_STOP` advertises `sleeping`.

`v`/`d` are gated on `BuildConfig.DEBUG` (both modules set `buildFeatures { buildConfig = true }`; AGP 8 defaults it to false and generates no class at all). `i`/`w`/`e` always emit. Every level appends to a 200-entry in-memory ring buffer exposed as a `StateFlow`. Since logs v1, `i`/`w`/`e` (and `v`/`d` in debug builds) are also written to `noBackupFilesDir/flick-log/` (1 MiB segments kept up to 9 days, at most 24 MiB on the phone and 12 MiB on the TV) by one daemon writer, never on the caller's thread; see [Sharing logs from the phone](#sharing-logs-from-the-phone). Helpers: `fp(value)` returns an 8-hex SHA-256 prefix; `endpoint(url)` returns `scheme://host:port` only, because the path is the media token.

**Redaction contract.** Safe at any level: bound host/port, peer IP, NSD name/model/state/version, `tvId`, `keyId`, device labels, enum and sealed-class simple names, wire result codes, HTTP status, counts/lengths/attempts/generations, latencies, decoder name, resolution, HDR type, selected subtitle MIME/cue shape, Wi-Fi band/RSSI. Never, at any level: the four-digit pairing code, the pairing `key`, the HMAC `proof`, the media session token, any full `/v/{token}` URL, the raw deep-link URI, subtitle cue text/bitmap payload, SSID/BSSID.

**Do not fingerprint the pairing code.** A SHA-256 of four digits has a 10,000-entry rainbow table, so a hash pasted into a bug report *is* the plaintext code. Log `codeLen=4` / `codePresent=true` instead. Nonces may be fingerprinted but never printed verbatim. There is deliberately no generic `log(frame)` helper — per-field call sites are what keeps secrets out.

Log message bodies are English literals in code. This is developer output, not user-facing copy, and is a recorded exception to the strings.xml rule; the diagnostics UI chrome around them is still a string resource.

Every pre-auth rejection names itself locally (`not_bound`, `port_unbound`, `host_pin`, `peer_not_private`, `preauth_limit`, `auth_timeout_or_denied`), and every lifecycle edge that touches the binding carries a named trigger (`on_start`, `on_stop`, `background_change`, `no_lan_address`, `addr_changed`, `dispose`). The wire bytes are unchanged: reasons are logged locally only.

**Control-socket frame trace (receiver).** The authenticated read loop writes three `i` lines, all stamped `atMs` from `SystemClock.elapsedRealtime()` — monotonic, because a clock step mid-cast would otherwise invent or erase a delay. `i` and not `v` because `FlickLog.v` reaches logcat only under `BuildConfig.DEBUG`, and a stall of this kind is reproduced on release builds; a line that exists only in the build nobody hits the bug on is not instrumentation:

- `[ws] frame in cmd=<name> atMs=…` — the instant a text frame came off `incoming`, before it is dispatched. Emitted only for commands a gesture does *not* produce in bulk: `logsFrameArrival` suppresses `seek`, `setVolume` and `setAudioDelay`, the identical set the sender suppresses on send and for the identical reason. One walked nudge was measured putting **92 frames** on the wire for a single gesture; at two lines each that is the whole 200-entry ring, and the load, first frame and subtitle reload a reader opened the buffer for are gone. The two sets are kept identical deliberately, so nobody correlating the two logs has to know which end dropped what.
- `[ws] frame done cmd=<name> tookMs=… atMs=…` — dispatch returned; `atMs` repeats the receipt stamp so the pair reads as one frame. For a suppressed command this line still appears once `tookMs` reaches `CONTROL_SLOW_FRAME_MS` (250 ms), because the pair exists to tell a frame the socket delivered late from one that arrived on time and took thirty seconds to *handle*, and a gesture's frames are no less capable of the second. The floor mirrors the sender's `CONTROL_SLOW_SEND_MS` and for its reason: those commands arrive every 40–50 ms, so anything handled inside that interval is keeping up by definition.
- `[ws] alive late byMs=… sinceRxMs=… sinceTxMs=… gen=… atMs=…` — a beat that came back later than it asked to. It runs every `CONTROL_HEARTBEAT_MS` from a child of the session scope while a cast is live, but **says nothing unless it was late by a whole interval** (`heartbeatStalled`): what it measures is its OWN lateness, so a beat that overran is the dispatcher reporting that it had no thread for this session — the one thing a command's own timestamps cannot say, since they show when a frame was handled and never whether anything could have handled it sooner. Silent while healthy is what lets it ship: an unconditional beat is thousands of lines per film and a 200-entry ring that evicts the session the reader came for. It is deliberately **not** gated on time since a frame arrived — a control link carries nothing at all while a film simply plays, and the sender's pings are WebSocket control frames this loop never sees as text, so a quiet link and a broken one are indistinguishable from that angle. `sinceTxMs` is time since the writer *accepted* a frame, not since TCP flushed one.

**Control-socket send trace (sender).** `ControlClient.send` brackets the handoff to Ktor's outgoing queue with two `[ws]` lines carrying the same monotonic `atMs`:

- `[ws] send handoff t=<verb> atMs=…` (`i`) — the instant the frame is offered to the queue. Emitted only for verbs a gesture does *not* produce in bulk: `logsSendHandoff` suppresses `seek`, `setVolume` and `setAudioDelay`, which a scrub and a walked nudge put on the wire every 50 ms and 40 ms respectively and which would evict the whole 200-line ring to say nothing.
- `[ws] send slow t=<verb> queuedMs=… atMs=…` (`w`) — the offer took at least `CONTROL_SLOW_SEND_MS` (250 ms), repeating the handoff stamp so the pair reads as one frame. The floor is five of those production intervals: below it a write is keeping up by definition, and it is still far under the seconds-scale stall it exists to report.

Only the verb name is printed, never a field: a `loadMedia` frame carries the media URL, the subtitle token and the file's title, and none of the three may reach logcat.

**Control-socket liveness (sender).** A liveness check's ping rides the handoff line above as `t=ping`, and pairs with the receiver's `frame in cmd=ping`. Its outcome and every hang-up it causes are named; the ping id and the cast id are never printed:

- `[ws] pong rttMs=…` (`i`) — the check's ping was answered.
- `[ws] ping unanswered waitedMs=…` / `[ws] ping overdue sinceMs=…` (`w`) — no pong inside `PONG_TIMEOUT_MS`, on this check's own ping or on one an earlier check left outstanding.
- `[ws] ping skipped reason=budget` (`w`) — `PingBudget` is spent; the socket was trusted without asking.
- `[ws] line retired reason=<code> heardSinceLoad=false` (`w`) — a startup failure hung up a socket that heard nothing after `loadMedia`; `reason=idle_unanswered` is the foreground check doing the same.
- `[cast] control line unusable before cast verdict=… held=… redial=true` (`w`) — the pre-cast gate found the socket dead and took the resume path.
- `[cast] control lost castIdFp=… superseded=true` (`w`) — a lost socket ended a cast another queued cast was replacing, without recovery.
- `[cast] accept waitedMs=…` (`w`) — `loadAccepted` arrived, but later than the two seconds the accept wait used to allow.
- `[cast] startup retry reason=accept_silent|control_lost castIdFp=…` (`w`) — a startup was torn down behind the connecting screen and is being re-dialed once; the next `[ws] resume candidate` lines are that dial.

**A gesture is one event, not one line per frame (receiver).** The same 200-entry budget governs the two `[player]` lines a nudge produces, and both now report where the nudge *ended* rather than every value it passed through. `audioDelay ms=… commandedMs=… capMs=…` is posted to the main-thread recovery handler and re-posted by each arriving frame, so only a quiet `AUDIO_DELAY_LINE_QUIET_MS` (250 ms) lets it through; the shift itself is applied on the frame it arrived on, untouched, and the three numbers are captured together so a line can never pair a value with a cap from another instant. `audioDelayShift us=…` is decided on the playback thread by `audioShiftSettled`, a pure function of the clock `render` is already handed, and reports only once the value has held for `AUDIO_SHIFT_SETTLE_US` (250 ms). Both windows outlast the phone's 40 ms walk hop by more than scheduling jitter, so no instant of a 40-hop walk can be mistaken for the end of one. The pending line is cancelled in `release()`.

**Stalls say so (receiver).** `rebufferCount` and `cumulativeRebufferMs` are kept for the diagnostics overlay, and until now they were kept *only* there — a stall left no trace any `logcat` could reach, so a clean log was not evidence of a clean playback. `[player] rebuffer start n=…` and `[player] rebuffer end heldMs=… n=… cumulativeMs=…` are written at `w`, which makes `-s FlickTV:W` a stall filter and costs nothing in the zero-stall case this app is a thesis about. Neither fires for the initial fill, for a user seek, or for an in-place reload's refill, all of which are tracked separately and are not stalls. `StallAccounting.opensStall` is the whole rule, and the reload exclusion is the one that had to be learned: attaching or removing a sideloaded subtitle re-prepares the source, because Media3 needs a new `MediaItem` to carry a sideloaded track, and on a 4K file that buffers for about a second. Counted, it reported the subtitle feature as the one failure this app exists to prevent — measured on the verified TV at three toggles, three "stalls" of 1091/1257/1203 ms, against zero genuine network stalls in the same session — and it reached the viewer as amber `N stalls` on the metrics overlay, as a `DiagnosticsSnapshot.status` that fell PASS→WARN and never returned, and as a `-s FlickTV:W` filter that cried wolf. `PlayerController.reloadInPlace` therefore opens a reload fill window **before** `setMediaItem`, which is what actually moves the player into `STATE_BUFFERING` — the `seekTo` on the way out arrives too late to classify anything — and it is a field of its own rather than a second use of the seek window, because closing a seek writes `lastSeekFillMs` and a subtitle swap is not seek responsiveness. It closes on `STATE_READY` only, deliberately not on `STATE_IDLE`, since a reload passes through `prepare()` on its way there. The ~1.2 s freeze itself is not removable here: the decoder is flushed rather than torn down, so the cost is source re-preparation, and avoiding it means rendering cues outside track selection. The phone's stalling card was already immune by a different mechanism — `LinkCapacityMonitor.onReload` stamps a grace at the swap and `LinkCapacityPolicy.countsAsEpisode` discards buffering that starts inside it — so only the receiver-side counters were wrong.

Reading it against the receiver's trace settles the one question neither end can answer alone. `active.send` is an **offer to a queue that sits in front of the socket**, so a fast return proves only that the queue had room. A handoff with no slow line, against a `frame in` seconds later on the TV, indicts the network or the receiver's read loop; a slow line indicts backpressure — the writer blocked on a peer that stopped draining — and is the sender-side counterpart of the receiver's climbing `sinceTxMs`.

Only the command NAME is taken off the frame, through `controlCommandLabel` — printable ASCII, ≤32 characters, non-empty, `unnamed` otherwise — so a peer cannot inject a newline or a control code into the ring however it framed `t`. Reading them: `frame in` present at the sender's send time and `frame done tookMs` large means the receiver sat on it; `frame in` arriving seconds after the sender's `send handoff`, with no `alive late` beat between them, means the frame never reached the app while the dispatcher was perfectly able to have handled it — network or read loop, not scheduling; an `alive late` beat spanning the gap means the dispatcher itself was starved and the frame had nothing to run on. Both healthy while `[cast] …` lands far later means the work was queued behind the main thread. A `loadMedia` is handed over through `MainHandoff` and waited on for `MAIN_ADOPTION_TIMEOUT_MS` (4 s, up from 1 s; it must stay well inside the phone's 10-second `loadAccepted` wait) **without holding `serverLock`**, because several main-thread paths take that lock and a wait made under it could only end at the deadline. Ownership is decided under the lock, released for the wait, and re-validated under it afterwards against the same token, generation and cast. A **new** cast that misses the budget is abandoned — the post is guaranteed never to run late — its ownership is handed back, and it is refused with the unchanged `[main] loadMedia stalled budgetMs=… n=…` line and a socket close. A **reload** that misses it still runs when the main thread reaches it, behind an ownership re-check on the main thread, and is answered `loadAccepted` as before. `onMainResult`/`onMainBoolean` (stop and the stale-stop replay) keep the old non-cancelling wait, with the same 4-second budget. A large `sinceTxMs` on a beat that did fire is a stalled write side and explains a sender-side ping timeout on its own. Around it:

- `[main] loadMedia slow adoptMs=… budgetMs=… kind=new|reload castIdFp=…` (`w`) — the adoption succeeded, but took 500 ms or more; the stall that fits inside the budget leaves this trace.
- `[cast] loadMedia drop reason=ownership_changed castIdFp=…` (`i`) — the lease or the cast changed while the main thread was adopting (revoke, forget, stop, supersede); whatever ended it has already sent its own frame or closed the socket, so no `loadAccepted` is sent.
- `[cast] loadMedia reject reason=adopt_failed peer=…` (`i`) — the main thread ran the adoption and it produced no session; the cast is cleared from the lease so no other phone is refused as busy, and the frame is refused and the socket closed like any other reject.

**Capture recipe.**

```sh
# TV
adb connect <tv-lan-ip>:5555
adb logcat -c && adb logcat -s FlickTV:V

# Phone
adb logcat -s FlickPhone:V
```

`adb logcat` is unusable on some OEM builds, so the TV renders its ring buffer in **Settings › Diagnostics**, and the phone shares both apps' logs as one file from **Settings › Diagnostics › Share logs** (below).

### Incident journal

The ring is 200 lines of memory and dies with the process, and every drop investigated so far was reconstructed from whatever logcat still held. `IncidentJournal` (one in each module's `util`, tag **`FlickJournal`**) is the sparse channel that survives: one line per incident — process start; cast start, ready, end and failure, and a finished film's cast ended after ten minutes (`cast_finished_timeout`); rebuffers; load-error streaks and their recovery; every direct-link probe decision, release and teardown with the platform's answer, and the echo watch changing pace (`echo_cadence slow=…`, rate-limited); on the phone, a paused cast's locks resting and waking (`locks_rest paused_ms=…`, `locks_wake reason=…`); control loss and reattach; transfer evictions and `503`s; Wi-Fi association edges and channel changes; and, on the phone, the transport of the default network (`wifi`, `vpn`, `cellular`), which is the after-the-fact answer to "where was the control connection actually going" now that it is deliberately not pinned to Wi-Fi; and each valid TV doorbell knock with its outcome (`knock`, `knock_resume`), the phone's other
silent resumes (`open_resume`, `prompt_resume`), the connect prompt (`prompt`,
`prompt_unavailable`), the ready window's life and self-check (`ready_window`, `ready_check`),
the doorbell listener (`doorbell_listener`, `doorbell_refused`, `doorbell_drop`), library dials
(`library_dial`) and a knock resume's dials (`knock_resume_dial`); and, on the TV, each knock
round and what it decided (`knock_round`, `knock_skip`, `knock_search`, `knock_repair`,
`knock_control_link`, `knock_grace_over`, `knock_face`, `library_verify`); and, since logs v2
(`docs/design/log-upload.md` §3), in both apps: `app_start`, `ui_error` (every error the person
is shown, by string resource entry name, written by one helper per app so a new message cannot
skip it), one `cast_summary` per cast, `subtitle_load`, `update_result`, `library_sync`, the
TV's `audio_track` and the phone's `log_upload`. Never one line per tick.

Lines are `<UTC ISO-8601 millis> <event> k=v …`, built by a pure formatter (`JournalLine` / `IncidentLine`) whose value shapes are the redaction contract: a Boolean, an Int, a Long, an enum name, or a token of letters, digits and underscores that starts with a letter; anything else is written as `invalid`. An address, a URL and a MAC cannot be represented. A session token or a network name sometimes can, so for those the protection is the call sites, which pass counters, booleans, enums and exception class names and nothing else — no SSID, BSSID, host, device name or file name, at any call site. Where a cast id appears it is the existing eight-hex fingerprint, never the id.

The file is `incident-journal.log` under `noBackupFilesDir` (never backed up or transferred), appended on one daemon thread, cut back to the newest 4,000 lines when it reaches 5,000; recording never blocks and never throws. Each line also goes to logcat, and the newest 100 stored lines are replayed there at process start. From a release build, which has no `run-as`:

```sh
adb logcat -d -s FlickJournal                                              # live lines plus the replay
adb shell dumpsys activity com.flick.sender/.MainActivity                  # whole journal, phone
adb shell dumpsys activity service com.flick.sender/.CastServerService     # while a cast is served
adb shell dumpsys activity com.flick.receiver/.MainActivity                # whole journal, TV
```

## Sharing logs from the phone

`docs/design/logs-channel.md` is the contract. **Settings › Diagnostics › Share logs** builds
one UTF-8 text file, `flick-logs-<local yyyyMMdd-HHmm>.txt`, and hands it to Android's share
sheet through a `FileProvider` limited to `cache/shared-logs/`; Flick uploads nothing itself.
The file holds a device report for the phone and one for each paired TV: a state snapshot, the
incident journal, the detailed `FlickLog` file, the newest ten Android exit records (API 30+,
with the start of an ANR trace) and the app's own warnings from Android's log (an app without
`READ_LOGS` reads only its own UID's lines; Flick's own tags are silenced there because they
are already in the journal and the detailed log).

- **Crashes**: an uncaught-exception handler chained in front of Android's writes a journal
  `crash` line and the stack (each cause, 60 frames) to the detailed log, flushes within
  500 ms, then hands the crash on unchanged.
- **The TV's half** comes over `/logs`, a fourth WebSocket on the control port with the same
  gates as `/update`, its own permit pool and its own proof (`Flick-Logs-V1`); it exists in
  every build. After `logRequest` the TV gzips its report and sends `logBegin`, binary frames
  of at most 16 KiB and `logEnd`. Every last write on that socket is bounded at 2 s, so a phone
  that vanishes mid-transfer cannot hold one of the two session slots.
- **Copies**: the phone keeps the newest verified copy of each TV's report in
  `noBackupFilesDir/tv-logs/`, refreshed 20 s after a control-v2 authentication when the copy
  is over 15 minutes old (2 minutes after a drop). While a cast is starting or playing, or a
  TV update, TV setup or phone self-update holds the TV, it waits 20 s up to three times and
  then skips until the next authentication. Share fetches the connected TV live (8 s budget)
  and falls back to the copy, labelled with its age.
- **Masking** happens once, on the phone, as the file is written: TV names become `TV n`,
  URLs keep only scheme and host, IPv4 keeps its last two numbers, IPv6/MAC/email are replaced
  and storage paths are masked to the end of the line. The log contracts above remain the
  first layer. A bundle is private: it never goes into this repository, an issue or a PR.

## Daily log upload and the health check

`docs/design/log-upload.md` is the contract; `docs/health-check.md` describes the daily check
and its Monday weekly review.
Off until the person sets it up in **Settings › Diagnostics › Daily upload** with a private
GitHub repository and a fine-grained token (Contents: read and write on that repository only).
The token is kept only on the phone, AES-GCM under a non-exportable Keystore key, and never
enters a build, a log line or a batch (`LogMasker` masks GitHub token shapes first). Once a
day, on any non-roaming network (at most 1 MiB of gzip per run when metered) and never while a cast, TV update, TV setup or self-update is
busy, the phone builds one masked batch of every phone and TV line it has not sent yet (per
device and section cursors), gzips it into parts of at most 700 KiB in a local outbox, and
`PUT`s them through the Contents API as `logs/<yyyy>/<MM>/<dd>/<batch>-p<k>of<n>.txt.gz`. The
TV's lines are the phone's copies of its report, refreshed after each authentication, 60 s
after each cast and right before a batch; the TV itself uploads nothing. Not in Play builds
(`BuildConfig.LOG_UPLOAD`).

## Release and rollback

Sender and receiver 0.2.1 must ship together. A v2 sender neither authenticates unversioned control nor falls back to optimistic v1 playback. Rollback installs a matched prior implementation on both devices using a newly higher `versionCode` (the TV's update channel refuses any build that is not newer, and so does Android); uninstall/reinstall clears pairing data. Host/token validation, explicit LAN binding, generic auth denial, no-redirect playback, and hardware-only decoding are not independently rolled back.
