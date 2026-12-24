# Flick control channel v2 — normative contract

Status: **implemented and JVM/build validated; real-device acceptance pending**. This document is the binding contract for the v2 sender and receiver. The fixtures in [control-v2-fixtures.md](control-v2-fixtures.md) are byte-for-byte test inputs. Production code must not invent variants.

Both modules are `versionCode=3` / `versionName=0.2.1`. The maintenance release preserves control protocol v2 while fixing Android wire serialization and partial video-library reselection. The synchronized build and hardware acceptance status are recorded by the release verification that accompanies it.

Flick direct-plays original phone bytes. The phone serves an authenticated HTTP byte-range resource on `:8080`; the TV pulls and hardware-decodes it. The TV also owns a small WebSocket **control** server. There is no transcoding, screen mirroring, file browser, arbitrary fetch, or one-scan authorization.

## 1. Versioning and compatibility

There are two independent version domains:

- `flick://pair?v=4` is an app-launch envelope carrying the endpoint **and the pairing code**, so a scan authorizes. `flick://pair?v=3` remains valid as a non-secret endpoint prefill whose code is still typed, and `flick://pair?v=2` as a launch-only envelope with no prefill, so an un-updated TV still pairs and an un-updated phone still opens.
- WebSocket control protocol `v=2` is the pairing, resume, and cast protocol. NSD TXT `v` is `2`; TXT `id` is the non-secret stable `tvId`. TXT `state` is `ready` or `sleeping`; it is a discovery hint, not part of the control wire. `ready` while the TV app is in the background means the TV will bring Flick to the front for a cast ("Open when you cast": opt-in and TV-local). No version, capability, TXT key or `state` value was added for it.

This is a synchronized pre-1.0 release. Protocol v2 first shipped in `versionCode=2`/`versionName=0.2.0`; the matched maintenance build is `versionCode=3`/`versionName=0.2.1`. A v2 sender never falls back to v1's optimistic cast or bearer-key resume. If NSD advertises `<2`, show **Update Flick on your TV** and send no cast command. When NSD is absent (including manual first pairing), send the v2-only `negotiate` frame before a code. A missing/non-exact v2 response within the six-second authentication deadline is the sender-local `update_required` result; no code is then transmitted. A v2 receiver may generically deny v1; it must not accept an unversioned command as v2.

Rollback installs the previous implementation on **both** apps with a newly higher `versionCode`; do not reuse version code 1. Debug downgrade is only an explicit, signature-matching development operation. Uninstall/reinstall loses pairing data.

## 2. Authorizing QR and initial pairing

The canonical QR URI is:

```text
flick://pair?v=4&h=<tv-lan-ip>&p=<port>&c=<four-digit-code>
```

It carries the endpoint — the TV's site-local IPv4 and its bound control port — **and the four-digit pairing code**. It still contains no TV identity, nonce, key, proof, or capability.

**This reverses v3's model, deliberately and on the product owner's decision (2026-07-28).** Under v3 the code was the sole authorization factor, typed by the user, and a scan authorized nothing. Under v4 the QR is a single-factor credential: whoever can read it can pair. What that costs is bounded by an existing fact — the TV renders the four-digit code *beside* the QR on the same surface, so line of sight to the screen was always sufficient to pair, and encoding the same secret into the same image does not lower that bar. The delta that is genuinely new is that `flick://pair` is a registered browsable deep link, so a **system** QR scanner or a browser can now deliver a URL containing a live code, and the components that observe that intent are outside Flick. Three properties therefore carry more weight than they did and must not be weakened: the code expires (`CODE_TTL_MS`, five minutes), it is valid only while the pairing surface is actually rendered, and the five-failure lockout with per-host throttling still gates every attempt.

Because the payload now contains the code, **the QR is no longer static**: it is re-encoded whenever the code rotates. A QR that outlives its code is a QR that silently fails.

The TV renders the QR plus a separately visible pairing surface with its numeric host, port, and four-digit code — the code stays on screen because manual entry remains the fallback for a phone that cannot scan. The QR is emitted only while a real binding exists (host non-blank and port in `1..65535`); an `h=`/`p=` placeholder is never emitted.

**A `c=` is honoured only when Flick's own camera read it.** The scanner runs in this process, so the string came off a QR physically in front of the user; nothing about an externally delivered URI proves that. A custom scheme cannot be `autoVerify`'d — that needs an https App Link and a signed `assetlinks.json` — so any installed app may register the same filter, appear in the chooser, and fire a URI it wrote itself, and a browser hand-off additionally leaves the URL in history and account sync.

The attack that forces this: an app holding only `INTERNET`, prompting the user for nothing, binds a fake receiver on **the phone's own LAN address** and fires `flick://pair?v=4&h=<that address>&p=…&c=1234`. It then passes every check in `ControlClient.pairedEndpoint` — including the `peerIp` test, because `NetworkUtils.isOwnedLanIpv4` asks whether the phone owns that address and it genuinely does. One tap and the phone is paired to a local impostor, which receives the media URL and token on the next cast and reads the user's file. Note this same forgery is possible under v3; what v3 costs the attacker is a *human step* they cannot supply — the user typing four digits read off a real television. Removing that step is what makes it reliable, and adding `tvId` to the payload would not help, because a forging app fabricates the URL and simply invents one.

So the two ingresses differ, and the difference is structural rather than a flag: the type an externally delivered URI resolves to has no field for a code, and the only type that carries one can be built solely by the scanner's own parser.

- **Scanned by Flick's camera:** the phone presents a confirmation naming the TV and its address, and only that explicit action starts pairing — so a QR caught incidentally in a camera frame still cannot pair silently. The TV's name is not in the payload; it comes from NSD when discovery has seen it, and the copy names only the address when it has not, rather than claiming a name Flick cannot stand behind.
- **Delivered by an Intent** (another app, a system scanner, a browser): the code is dropped inside the parser and the payload is demoted to a `v=3` prefill. Host and port fill the manual form and the four digits are typed, exactly as before. The typed code is the whole proof that the address belongs to a television in the room rather than to a server the calling app has just bound.

The parser accepts only a hierarchical URI with case-insensitive scheme `flick`, exact authority/host `pair`, empty path, no user-info, no explicit authority port, and no fragment. The query is exactly `{v}` with value `2` (legacy launch-only), exactly `{v,h,p}` with `v=3` (endpoint prefill, code still typed), or exactly `{v,h,p,c}` with `v=4`, in any order, with no duplicate or missing key; `h` must be a canonical dotted-decimal RFC1918 IPv4, `p` a canonical decimal `1..65535`, and `c` exactly four ASCII digits. Any other key, duplicate, malformed URI, non-canonical field, or legacy `v=1` is invalid/unsupported. The parser returns only `Valid`, `Invalid`, or `UnsupportedVersion`: it neither preserves nor echoes the raw URI. **The code must never reach a log, an exception message, saved instance state, or a diagnostic** — the ingress clears the Intent's data synchronously and records only the scheme and host, and that constraint is now load-bearing rather than hygienic.

`MainActivity` handles cold `onCreate` and warm `onNewIntent` through the same ingress. Before Compose collection or suspension it copies `Intent.data` locally, calls `setIntent()` with a copy whose `data` is null, also sanitizes the incoming intent, parses only the local copy, and publishes an in-memory event with a process-local monotonically increasing ID. Raw URI/event data is never saved, logged, backed up, or replayed after process death. An ordinary launcher intent changes no pairing state.

A valid `v=2` event opens empty host, port, and code fields. A valid `v=3` event prefills host and port from the QR and focuses the code cell. Neither opens a socket. Pair is enabled only when the effective values are:

- a canonical dotted-decimal RFC1918 IPv4 address (four decimal octets `0..255`; no DNS, whitespace, sign, shorthand, integer, octal, hexadecimal, IPv6, loopback, link-local, multicast, or unspecified form);
- canonical ASCII decimal port `1..65535`, no sign or leading zero; and
- exactly four ASCII digits, retaining a leading zero.

The sender connects only to the endpoint shown in that form, and only when the user submits a code. A QR-supplied endpoint is a prefill hint, never a target on its own; an unpaired NSD candidate may also prefill but is never dialed blind. The host shown in the code sheet is the only host that pairing dials: discovery is re-snapshotted immediately before the dial so a receiver that rebound is still reached, but only the port may move. A re-snapshot that reports a different host aborts the attempt without transmitting the code and re-presents the sheet at the new address for a second explicit confirmation — mDNS is unauthenticated, so a rogue advertiser reusing the service name and `tvId` must never be able to redirect a code the user authorized for another address. `47654` is offered as the default port in the manual sheet and never overrides a QR- or NSD-supplied port. The sender retains host/port but clears code after a transport failure; it clears code and gives guidance appropriate to the `denied` reason after `denied`; it never automatically retries pairing.

## 3. Transport and universal frame rules

- Endpoint: `ws://<TV-host>:<control-port>/control`; TV is server. Each WebSocket starts unauthenticated.
- Every application frame is one unfragmented WebSocket **text** message containing exactly one strict UTF-8 JSON object. Maximum decoded message size is 16 KiB before and after authentication.
- Reject binary, fragmented, invalid UTF-8, oversized, duplicate-key, non-object, unknown-field, missing-field, wrong-type, non-finite-number, and out-of-range input. Never use partial/defaulting JSON accessors.
- Unknown frame types are rejected, not ignored. Oversized and fragmented/binary messages close with 1009 and 1003 respectively. A malformed pre-auth message counts toward the three-frame unauthenticated limit; policy closure uses 1008 and a generic reason. A malformed authenticated frame sends at most one `commandRejected(malformed)` only when safe `t` and `castId` were extracted, then closes 1008. Close reasons contain no supplied data.
- The receiver permits at most four concurrent unauthenticated sockets. Authentication/challenge work has one six-second deadline.
- Every schema below forbids fields beyond those shown. `v` is exactly JSON integer `2` in every v2 frame.

String/number limits are exact:

| Field | Constraint |
|---|---|
| `t`, `phase`, `code`, `reason`, `command` | ASCII, max 32 characters |
| `tvId`, `keyId`, `clientNonce`, `serverNonce`, `castId`, media token, ping `id` | exactly 22 URL-safe unpadded Base64 characters (128 bits) |
| pairing key and HMAC `proof` | exactly 43 URL-safe unpadded Base64 characters (256 bits) |
| `device`, `tv` | non-empty after display normalization, max 80 Unicode code points |
| `title` | non-empty after display normalization, max 200 Unicode code points |
| `url` | ASCII, max 256 characters; canonical grammar in §8 |
| `cap` | at most 16 unique ASCII entries, each max 32 characters |
| `code` in `pair` | exactly four ASCII digits; all other wire codes use the ASCII 32-character limit above |
| `serverPort` | JSON integer `1..65535` |
| duration/position values | integer `0..604800000` ms (seven days) |
| `seq` | integer `0..Long.MAX_VALUE`, strictly increasing per authenticated session |
| `volume` / `level` | finite JSON number `0.0..1.0` |
| `delayMs` | JSON integer `-5000..5000` inclusive **and** a multiple of `25` |
| `setAudioTrack.index` | JSON integer `0..15` |
| `audioTracks.tracks` | JSON array of `1..16` objects, each exactly `index,lang,name,mime,ch,ok,sel` |
| `tracks[].index` | JSON integer equal to the entry's 0-based position |
| `tracks[].lang` | ASCII `[A-Za-z0-9-]`, 1..35 characters; `und` when unknown |
| `tracks[].name` | `""`, or a canonical display label (rules below) of at most 60 Unicode code points |
| `tracks[].mime` | printable ASCII `0x20..0x7e`, 1..64 characters; `unknown` when unknown |
| `tracks[].ch` | JSON integer `0..32`; `0` when unknown |
| `tracks[].ok`, `tracks[].sel` | JSON booleans; at most one entry has `sel:true` |
| startup/probe timings | integer `0..60000` ms |
| HTTP status | integer `100..599`, only when HTTP was observed |

Display labels are canonical wire values: the sender normalizes them to one line, removes Unicode control/format characters, collapses whitespace, and caps by Unicode code point before sending. The receiver requires the received value to already equal that canonical form; it rejects rather than silently normalizing a different wire value. Authorization values are rejected, never truncated.

`minV`/`maxV` in `negotiate` are JSON integers exactly equal to 2. `retryable` and `state.playing` are JSON booleans, never strings/numbers. `state.bufferedMs`, `durationMs`, `startMs`, `posMs`, `probeLatencyMs`, `startupMs`, and `seq` use the integer limits above; fractional values and numeric strings are rejected.

The required capability list is exactly, and in this canonical order:

```text
cast-ack,first-frame-ready,structured-errors,resume-hmac,audio-delay
```

## 4. Pre-auth negotiation and pairing

Initial pairing is only allowed on the user-entered TV endpoint. The sender makes one fresh 128-bit `clientNonce` and sends:

```json
{"t":"negotiate","v":2,"minV":2,"maxV":2,"clientNonce":"<22-char-base64url>"}
```

The receiver's exact successful response is:

```json
{"t":"negotiated","v":2,"clientNonce":"<echo>","serverNonce":"<22-char-base64url>","tvId":"<22-char-base64url>","cap":["cast-ack","first-frame-ready","structured-errors","resume-hmac","audio-delay"]}
```

Only after validating exact version, echoed nonce, fresh server nonce, valid `tvId`, and required canonical capabilities does the sender send its typed code, on the same connection:

```json
{"t":"pair","v":2,"clientNonce":"<same>","serverNonce":"<same>","code":"0007","device":"Demo Phone"}
```

`pair` is valid only for one live outstanding negotiation whose two nonces exactly match; it consumes that negotiation. Missing/mismatched/replayed nonce, second pair, or pair-before-negotiate is generically denied without charging the visible code's bad-attempt counter. A syntactically valid, correctly negotiated wrong four-digit code does charge it.

Under one receiver synchronization boundary, success verifies the visible current code/generation and lockout, compares it in constant time, consumes it, creates a random 256-bit key plus independent random 128-bit `keyId`, durably persists the key/ID/label, publishes pairing success, and returns:

```json
{"t":"paired","v":2,"key":"<43-char-base64url>","keyId":"<22-char-base64url>","tv":"Demo TV","tvId":"<22-char-base64url>","peerIp":"<phone-rfc1918-ipv4>","serverHost":"<tv-rfc1918-ipv4>","serverPort":42421,"cap":["cast-ack","first-frame-ready","structured-errors","resume-hmac","audio-delay"]}
```

`peerIp` is the normalized IPv4 observed for the authenticated socket. `serverHost`/`serverPort` are the receiver's actual bound endpoint. Before storing a pair the sender requires that endpoint to equal the connected endpoint and `peerIp` to be currently owned by an up, non-loopback phone interface. These fields are protocol-only: do not log or display them.

Every authorization denial that is safe to answer has exactly this wire response, then closes:

```json
{"t":"denied","v":2,"reason":"code"}
```

`reason` is exactly one of `code`, `expired`, `surface`, `locked`, `busy`, `storage`, `proof`, `unknown`. Only `code` and `expired` are derived from what the user typed, so the frame is not an enumeration oracle: it never distinguishes a known from an unknown key id, and never reveals transcript or version detail. `update_required` is not a wire oracle. Senders must also accept the legacy two-key `{"t":"denied","v":2}` form emitted by an un-updated receiver.

Receiver pairing visibility is not authorization. `PairingManager`, rather than `forcePairing`, Compose-owned gates, or polling, owns `Standby`, `Open(code,generation,expiry)`, `Locked(generation,retryAt)`, and 1.5-second `Success(label,generation)` states. A code is valid only while `Open` is visibly rendered; Back, background/stop, cast adoption, or any other surface close invalidates it, and a late submission is generically denied. Four global wrong-code attempts retain it; the fifth consumes/rotates it and begins a 30-second cooldown. Later global rounds double to a maximum of eight minutes. A five-minute expiry rotates without a failed-attempt increment. The global round/wall-clock deadline is persisted and clamped on load; monotonic time is used only in process. A bounded per-host table throttles one host for 10 seconds after three wrong codes without blocking another host. Reopening cannot bypass active lockout. Confirmed **Forget all phones** stops/revokes the live controller, durably clears every TV-side key before changing UI state, and reopens first-run pairing.

### Adding a capability requires a coordinated release — read this first

`capabilities` is frozen at exactly `["cast-ack","first-frame-ready","structured-errors","resume-hmac","audio-delay"]` (`ControlProtocolV2.capabilities`, `ControlServer.CAP`). Adding, removing or reordering one entry breaks resume and visible-code pairing while the phone and TV are on different lists. Existing keys are not destroyed: once both apps agree again, their HMAC transcripts match, and a record already marked `needsRepair` can visibly re-pair. Two independent mechanisms make the version-skew window fail closed:

1. **`cap` is field 12 of the resume HMAC transcript.** `ControlProtocolV2.transcript` ends with `capabilities.joinToString(",")`, so the list is signed, not merely compared. A phone with one extra string computes a different `clientProof` for identical nonces, the receiver's constant-time verify fails, and the connection is generically `denied`. A failed proof is exactly the case that marks the record `needsRepair`.
2. **The repair path is closed during version skew.** `needsRepair` routes to visible-code pairing, but `negotiated` carries `cap` too, and `ControlFrameSchema.caps()` validates it through `ControlProtocolV2.canonicalCaps`, which is exact list equality (`value == capabilities`). An un-updated TV answers with the shorter list and the updated phone refuses to pair with it.

During version skew, resume and re-pairing both fail, whichever app updates first. Updating the counterpart restores agreement; supporting rolling compatibility instead would require a protocol version bump and an explicit migration path because v2 accepts no capability *superset*.

**Taken deliberately: `audio-delay`.** The A/V nudge (§7, `setAudioDelay`) is the one case the rule below admits: the receiver must genuinely *do* something new, and no arrangement of the frames the TV already sends can make it happen. So the list grew by one entry and both apps ship it together — a phone or TV updated alone cannot resume or re-pair until its counterpart is, and every fixture proof in [control-v2-fixtures.md](control-v2-fixtures.md) was recomputed because the list is inside the transcript.

**Considered and rejected: `INSUFFICIENT_BANDWIDTH`.** Link capacity (see `docs/implementation.md` → *Link capacity*) needed a way to tell a user that the Wi-Fi, not the file or the TV, is why a cast failed. A new capability plus a new `failureCodes` entry was the obvious shape and was rejected outright on the reasoning above: it would have traded a recoverable stutter for a version-skew pairing failure, and would have forced a coordinated two-app release for a diagnosis the phone can reach alone. It is unnecessary as well as dangerous — the phone is the HTTP server, so it already measures the real path on its own socket, and the TV already reports `bufferedMs`/`phase` on the existing `state` feed. The link-capacity feature therefore ships as a **sender-only protocol/runtime change** that re-faces the existing `startup_timeout` code locally. No wire frame, no `cap` entry, no `failureCodes` entry, and no receiver protocol/runtime code changes; receiver launcher-resource changes in the same visual refresh are unrelated.

The general rule this leaves behind: **if a phone-side diagnosis can be derived from frames the TV already sends, derive it — do not ask the TV for a new word.** Reach for a capability only when the receiver must genuinely *do* something new, and then accept that it is a coordinated release with a version bump and a migration story for already-paired devices.

## 5. Authenticated resume and endpoint commit

Pairing records are keyed by a persistent random non-secret `tvId`; they hold `keyId`, key, label, and last mutually verified endpoint. NSD is only a candidate hint. A pairing key is returned once in `paired` and is never transmitted again.

1. Sender sends `resumeInit` with a fresh client nonce:

   ```json
   {"t":"resumeInit","v":2,"tvId":"<tvId>","keyId":"<keyId>","clientNonce":"<22-char-base64url>"}
   ```

2. Receiver looks up exactly `(tvId,keyId)`, creates a fresh server nonce, and responds:

   ```json
   {"t":"resumeChallenge","v":2,"tv":"Demo TV","tvId":"<tvId>","keyId":"<keyId>","clientNonce":"<echo>","serverNonce":"<22-char-base64url>","peerIp":"<phone-rfc1918-ipv4>","serverHost":"<tv-rfc1918-ipv4>","serverPort":42421,"cap":["cast-ack","first-frame-ready","structured-errors","resume-hmac","audio-delay"]}
   ```

3. Sender verifies every echoed/expected value, connected endpoint, current owned `peerIp`, and canonical capabilities before computing `clientProof`:

   ```json
   {"t":"resumeProof","v":2,"tvId":"<tvId>","keyId":"<keyId>","clientNonce":"<clientNonce>","serverNonce":"<serverNonce>","proof":"<43-char-base64url>"}
   ```

4. Receiver constant-time verifies and consumes the one-connection challenge, then returns:

   ```json
   {"t":"resumed","v":2,"tv":"Demo TV","tvId":"<tvId>","keyId":"<keyId>","clientNonce":"<clientNonce>","serverNonce":"<serverNonce>","peerIp":"<phone-rfc1918-ipv4>","serverHost":"<tv-rfc1918-ipv4>","serverPort":42421,"cap":["cast-ack","first-frame-ready","structured-errors","resume-hmac","audio-delay"],"proof":"<43-char-base64url>"}
   ```

5. Sender constant-time verifies the server proof before authenticating, refreshing host/port, or deduplicating an NSD candidate. A failed proof/nonce/replay/malformed field/extra frame expires or consumes the challenge, returns generic `denied`, and closes. Challenge deadline is six seconds and it accepts exactly one proof.

HMAC is `HmacSHA256` over UTF-8. The transcript is unambiguous: concatenate each field's four-byte unsigned big-endian byte length, then its UTF-8 bytes. Client fields, in order, are:

```text
Flick-Control-Resume-V2
client
2
tvId
keyId
clientNonce
serverNonce
peerIp
serverHost
serverPort
tv
cast-ack,first-frame-ready,structured-errors,resume-hmac,audio-delay
```

The server proof changes only `client` to `server`. Numbers are canonical unsigned ASCII decimal; `tv` is the exact validated challenge value. Base64url is unpadded. The fixed independently computed vector is in the fixtures.

An unauthenticated denial never deletes a key or changes its endpoint. After all bounded candidates fail, mark only that record `needsRepair` and route to visible-code pairing; transport failure retains it for retry. A sender tries last verified endpoint then at most three deterministic NSD candidates for the stored `tvId`; raw key bytes are never sent. Commit an endpoint/name only after server proof. Explicit Forget or a successful visible replacement tombstones the superseded `(tvId,keyId)` and its legacy fallback atomically; tombstones are never retried.

Legacy host-key records are conservative re-pair hints only. The sender may read a canonical stored host and locally derive `legacyKeyId = Base64url(first 16 bytes of SHA-256(lengthPrefix("Flick-KeyId-V2"), lengthPrefix(keyBytes))))`, but it sends neither the legacy key nor a legacy proof. The v2 receiver has no safe legacy TV-ID lookup, so there is no automatic challenge migration. The user must perform visible-code v2 pairing. If that succeeds at the exact stored host, the sender atomically writes the v2 record/migration marker and retires that legacy record; a changed host also requires visible pairing and never receives legacy proof material.

## 6. Cast identity, lifecycle, and timing

Every cast transaction gets a random 128-bit Base64url `castId`; it is correlation metadata, not the media bearer token. Every cast start/result/state/error/cancel/stop frame carries it (except `busy` which is session-level). Non-current cast results are ignored.

Sender startup is one process-scoped, generation-guarded transaction:

1. Authenticate v2 control and verify current `peerIp` ownership.
2. Validate readable `content:` media with safe metadata and positive known length.
3. Start the source service for this exact `castId`, binding explicitly to `peerIp`; wait for matching RUNNING.
4. Send `loadMedia`; wait for matching `loadAccepted`, then matching `loadReady`.
5. Enter Now Playing only on `loadReady`, meaning the current TV has rendered its first video frame.

Timeouts: authentication 6 s; source start 9 s; `loadAccepted` 10 s; receiver main-thread adoption of `loadMedia` 4 s; receiver adoption-to-first-frame 18 s; sender total from send to first frame 28 s; remote stop grace ≤1 s. Retry creates a new `castId` and token; it is never automatic except for one silent startup retry per user-initiated cast, through a fresh resume (see implementation.md, "Cast ownership and sender startup"). Pre-ready paths invalidate generation first, best-effort `cancelLoad`, cancel waiters, stop only the matching service, clear URI/token/server state and locks, and leave a truthful phone surface. After `loadAccepted`, the TV may show receiver failure; no device claims a message was shown where control was unavailable.

Duplicate `loadMedia` for current ID returns its retained accepted/ready/failed status without restart. New B invalidates/cancels A, and delayed A callbacks cannot mutate B. `cancelLoad` is the best-effort pre-ready cancellation command. `stop` is the canonical terminal command for the current Checking/Preparing or Active cast: it clears ownership/player state and emits cast-correlated `stopped`; duplicate stop replays the retained `stopped`. Stale commands return `commandRejected(stale_cast)`. A socket-close callback invalidates only the cast whose control-lease generation it still owns, while TV lifecycle/LAN/rebind uses unconditional local teardown before closing control. No background auto-resume exists in v2. An adopted cast arriving while the receiver is not in front may bring it forward ("Open when you cast", opt-in on the TV); that happens after `loadAccepted` and inside the 18 s adoption-to-first-frame bound, and a TV that cannot come forward answers the existing `tv_backgrounded`. No frame, field, capability or failure code changed.

Only one controller owns a preparing/active cast. A second phone first finishes visible-code pairing or mutual-proof resume, then under the same ownership mutex either becomes an idle controller or receives `busy(active_cast)` and closes; it never displaces the active controller. Resume sends proof-bearing `resumed` before `busy`. Initial pairing sends `paired` first, and the sender preserves that issued key/endpoint internally as `PairedBusy` before showing the busy failure. Explicit active takeover is outside v2.

Accepted residual P2: v2 defines `busy` but no positive `available` frame. The sender waits 250 ms after validated `paired`/`resumed` for an immediate disposition and treats silence as available. A delayed `busy` can therefore cause transient sender UI/foreground-service churn before normal cleanup, but receiver ownership is decided under the mutex and the second phone cannot take control. A future protocol revision may add an explicit `available|busy` frame; changing this requires a new contract version.

## 7. Exact v2 schemas

The canonical serialized fixtures enumerate every frame. This section defines semantic rules in addition to §3's strict common rules.

### Phone → TV, authenticated

```json
{"t":"loadMedia","v":2,"castId":"<id>","url":"http://<phone-rfc1918-ipv4>:8080/v/<token>","title":"Demo clip","durationMs":123000,"startMs":0}
{"t":"play","v":2,"castId":"<id>"}
{"t":"pause","v":2,"castId":"<id>"}
{"t":"seek","v":2,"castId":"<id>","posMs":45000}
{"t":"skip","v":2,"castId":"<id>","deltaMs":10000}
{"t":"setVolume","v":2,"castId":"<id>","level":0.75}
{"t":"setAudioDelay","v":2,"castId":"<id>","delayMs":250}
{"t":"setAudioTrack","v":2,"castId":"<id>","index":1}
{"t":"cancelLoad","v":2,"castId":"<id>"}
{"t":"stop","v":2,"castId":"<id>"}
{"t":"ping","v":2,"id":"<22-char-base64url>"}
```

`durationMs` may be zero only when unknown; otherwise `startMs` and seek position cannot exceed it. With unknown duration, positions remain within the seven-day cap. `skip.deltaMs` is exactly `-10000` or `10000`. All commands except `loadMedia` and `ping` require current `castId`.

**A drag is an ordinary run of `seek` frames, and its end is an ordinary `play` or `pause`.** While a finger is on the scrub bar the phone sends `seek` at most every 50 ms. On release it sends a final `seek` (left out when it would repeat the last one sent), then `play` or `pause` restating the viewer's last decisive play state; a touch that never moved the head sends nothing. That verb is idempotent, so it changes nothing on any receiver and needs no capability. A receiver may treat two `seek` frames at most 250 ms apart as a drag and render it cheaply (the reference receiver uses Media3 scrubbing mode with keyframe-tolerant seeks and holds playback while the finger rests), but it must land exactly on the last requested position when the drag ends: on that `play`/`pause`, or within a few seconds of the last `seek` if the verb never arrives. A `skip` or another seek source replaces the drag instead of landing it first. Nothing about a drag appears in the frame grammar or the fixtures.

`setAudioDelay` is the live A/V sync nudge, and its field set is exactly `t,v,castId,delayMs` — nothing else. **A positive `delayMs` means the audio is heard LATER than the picture; a negative one means it is heard EARLIER; `0` is in sync.** `delayMs` outside `-5000..5000`, off the 25 ms step, or not a JSON integer is a malformed frame and is refused exactly as an out-of-range `setVolume` level is — never clamped or rounded into a value the phone did not ask for. The bound is **legality, not renderability**, and the distinction is load-bearing. A delay claims `|delay|` of forward buffer whichever way it points, and how much forward buffer exists is a property of the heap the receiver's process was granted: `BufferBudgetPolicy` yields 14,297 ms of 100 Mbps content on a 512 MB grant, 7,301 ms at 256 MB, 2,738 ms at 96 MB, and 2,282 ms on its 32 MiB byte floor, and the receiver's cap reserves the load control's own resume threshold on top of that — 9,532 / 4,868 / 1,826 / 1,522 ms. So only the 512 MB tier renders the full five seconds; a 256 MB TV clamps a full-range offset by 132 ms and the two smallest clamp hard. The wire range is the widest any receiver accepts; a receiver that cannot carry the value it was sent **clamps what it renders** against its own budget and says so in its log. It does not refuse — a socket that died because of how much heap that particular TV was granted would be a far worse failure than a delay that stopped short, and the refusal rule exists to catch malformed frames, not small devices. The range is **not** part of the `audio-delay` capability entry — the verb and its field set are unchanged — so a version-skewed pair still handshakes and a phone that has been widened alone will have a frame past the old bound refused, at the cost of the socket. A frame naming a cast that is not current returns `commandRejected(stale_cast)`, like every other cast command.

The delay is **per cast and is never reported back**. There is no field for it on `state`, no event frame announces it, and the TV resets it to zero only when it adopts a genuinely new `castId` — not on a repeated `loadMedia` for the running cast, not on a seek, and not when the receiver rebuilds its player after a background/foreground cycle. The phone is therefore the sole display source of truth for the current value, which is what keeps the `state` feed and its 10 Hz cost unchanged. The receiver applies it by shifting the video renderers' clock rather than the audio, so it survives encoded audio passthrough and leaves the reported position, the scrub bar and the resume checkpoints exactly as they were; see `docs/implementation.md`.

`setAudioTrack` picks the film's audio track at ordinal `index`, and its field set is exactly `t,v,castId,index`. `index` outside `0..15`, fractional, in exponent form, a string, missing, or joined by an extra field is a malformed frame refused exactly like an out-of-range `setVolume`; a cast that is not current gets `commandRejected(stale_cast)`. The TV resolves `index` against its LIVE tracks on the main thread: an unknown index or a track it cannot play changes nothing and is logged as a drop; the track already playing changes nothing; any other index switches the audio mid-film and becomes the cast's chosen track. **Every** `setAudioTrack` is answered by an `audioTracks` listing — the one the switch publishes, or a forced one when nothing changed — so the phone's pending pick always resolves. The phone sends this verb only for a `castId` it holds an `audioTracks` listing for, and only for an `index` that listing marks `ok:true`: a TV that has never sent a listing is never sent the verb, which is what keeps an un-updated TV (which closes the socket on an unknown verb) from ever seeing it.

### TV → phone, authenticated

```json
{"t":"loadAccepted","v":2,"castId":"<id>"}
{"t":"loadReady","v":2,"castId":"<id>","probeLatencyMs":42,"startupMs":1380}
{"t":"loadFailed","v":2,"castId":"<id>","code":"http_rejected","retryable":true,"httpStatus":503}
{"t":"state","v":2,"castId":"<id>","posMs":0,"durationMs":123000,"playing":true,"bufferedMs":9000,"phase":"playing","volume":1.0,"seq":8}
{"t":"error","v":2,"castId":"<id>","code":"decoder_init","retryable":false}
{"t":"stopped","v":2,"castId":"<id>"}
{"t":"commandRejected","v":2,"castId":"<id>","command":"seek","code":"stale_cast"}
{"t":"audio_silent","v":2,"castId":"<id>","mime":"audio/vnd.dts"}
{"t":"audioTracks","v":2,"castId":"<id>","tracks":[{"index":0,"lang":"hi","name":"","mime":"audio/eac3","ch":6,"ok":true,"sel":true},{"index":1,"lang":"en","name":"Director's commentary","mime":"audio/mp4a-latm","ch":2,"ok":true,"sel":false}]}
{"t":"pong","v":2,"id":"<echo>"}
{"t":"busy","v":2,"reason":"active_cast"}
```

`httpStatus` is optional and allowed only for HTTP-observed `loadFailed`/`error`; omit it otherwise. `phase` is exactly `buffering`, `playing`, `paused`, or `ended`. `loadAccepted` means command parsed, canonical URL passed, generation adopted, and probe started. The same attached player surface remains behind an opaque Preparing overlay until `loadReady`; `loadReady` is the sole success boundary because preflight succeeded and the current first rendered frame callback fired. `loadFailed` occurs exactly once before readiness; `error` is terminal after readiness; `state` is sent on transition, about 10 Hz for three seconds after a transition, a position jump or any command other than `ping` and for as long as the phase is `buffering`, and about once a second otherwise (never more than about 1.1 s apart while a cast is active; the fields are the same at either rate); `stopped` is the cast-correlated response to canonical stop for a current pre-ready or active cast, is replayable for duplicate stop, and never blocks local cleanup. `audio_silent` is sent at most once per cast, when the film carries audio and none of it could be selected; `mime` is printable ASCII bounded at 64 characters and is the literal `unknown` when the format could not be named. It resolves nothing and releases no ownership — the cast carries on unchanged — so it is the one TV → phone frame the phone never waits on.

`audioTracks` lists the film's audio tracks for the phone's picker. `tracks[i].index` is the track's ordinal among every audio track of the film in Media3 `Tracks` order, supported or not, and only the first 16 are listed. `lang` is the track's language tag as Media3 reports it when it has the shape above, else `und`. `name` is the container's track title in the canonical display-label form of §3 (one line, control/format characters removed, whitespace collapsed, trimmed, capped at 60 code points, no trailing space left by the cap), or `""`; a receiver of the frame rejects a non-canonical value rather than re-normalising it. `mime` is the sample MIME as Media3 reports it, else `unknown`. `ch` is the channel count, `0` when unknown. `ok` says this TV can play the track right now (it changes when the audio route does); `sel` marks the track playing, on at most one entry. The TV sends it on the same lease/ownership/takeover gate as the `state` feed and never before the cast's `loadReady` on that lease: once when the cast becomes ready if the film has any audio track (an empty listing is never sent), whenever any field of any entry changes (deduplicated against the last listing emitted for the cast), in answer to every `setAudioTrack` even if unchanged, and after every reattach's `loadReady`, in the same ordered send as the reattach answer and carrying the listing current at that moment (a phone that is up to date may have lost the last one with a socket that died silently). A socket whose `loadMedia` may be a reattach receives no listing until that answer has gone out. The one restraint is for an un-updated phone, which closes its socket on an unknown frame and redials at once: a reattach answered less than **8 s** after a listing went out on a previous lease is *suspicious*, and once a cast has seen **two** suspicious reattaches, every later reattach resends only a listing that changed since the last one emitted. Such a phone costs at most three drops per cast (the ready listing plus two resends) instead of an endless reconnect loop. A phone must not wait indefinitely for a post-reattach listing: a restrained TV, or one that predates the frame, sends none, so the phone treats only a listing arriving within about 3 s of the reattach as its baseline. Like `audio_silent` it resolves nothing and releases no ownership.

**Release ordering for the audio-track picker.** Neither frame changes `capabilities`, which stays frozen inside the resume HMAC. Safety comes from the phone sending `setAudioTrack` only after a listing (so an old TV never sees it) and from the rule below — the phone ships first, and the in-app update path updates the TV from the phone — plus the reattach restraint above for the case where it does not.

A frame the phone's schema does not know closes the control socket with `VIOLATED_POLICY` and drops the authenticated session. Every frame above therefore has to exist on both sides before either ships.

This is not caught by the capability list: `capabilities` is frozen and compared by exact equality inside the pairing HMAC transcript, so growing it to advertise a new frame would stop an old phone pairing with a new TV **at all** — strictly worse than the thing it would be protecting against. The list is therefore deliberately not grown per frame, and the safety comes from release ordering instead:

> **Never ship a TV update ahead of the matching phone update.**

A new TV paired with an older phone pairs and resumes normally, then loses its control socket the first time it emits a frame the phone has never heard of. The cast itself survives on the TV and the phone reconnects on its own, so the cost is a drop and a reconnect per affected cast rather than a dead cast — but it is a real regression with no user-visible cause, and release ordering is the whole of the defence.

## 8. Media URL, preflight, and failure codes

`loadMedia.url` must be exactly `http://<authenticated-peerIp>:8080/v/<22-char-base64url-token>`: `http` only, explicit port 8080, numeric RFC1918 IPv4 equal to the authenticated control peer, no user-info/query/fragment, raw path exactly `/v/<token>`, and no encoding, dot segment, repeated slash, decoded equivalent, or trailing slash. Do not substitute same subnet, DNS, arbitrary LAN host, or a different port. The receiver follows **no redirects** during preflight or playback.

After validation, emit `loadAccepted` and preflight under one absolute monotonic six-second deadline: raw TCP connect ≤2 s; a `Range: bytes=0-1023` GET uses blocking-operation timeouts capped at 3 s while a scheduled disconnect enforces the absolute end. HTTP must be 206; `Content-Range` must be canonical `bytes 0-<end>/<total>` with positive total and `end=min(1023,total-1)`; `Content-Length=end+1`; read exactly that body then one EOF read. HTTP 200, any 3xx, malformed/incoherent range, zero/early/extra/drip-fed/stalled body are rejected. Playback creates one non-redirecting HTTP connection per Media3 request and rejects every 3xx before following `Location`. Before first frame, at most two short transient IO retries (250 ms, then 500 ms) fit the 18-second receiver deadline; decoder/format/parser errors fail immediately. After first frame, preserve the steady-state buffer/recovery policy.

Wire `code` values are stable lowercase snake case. They are not raw errors:

| Code | Use |
|---|---|
| `update_required` | sender-local old/no v2 negotiation |
| `control_unreachable` | cannot connect/authenticate control |
| `source_unavailable` | phone content grant/file unavailable |
| `no_compatible_lan`, `media_bind_failed`, `host_mismatch` | local address/bind/control-peer mismatch |
| `media_unreachable`, `sender_not_serving`, `http_rejected` | preflight network/refused-or-stalled/HTTP-or-range failure |
| `tv_backgrounded` | adopted cast lost to TV lifecycle, or the TV could not bring Flick to the front |
| `malformed_media`, `unsupported_container`, `unsupported_video_format`, `unsupported_video_codec`, `unsupported_hdr_profile`, `decoder_init` | evidence-conservative media/decode classification |
| `startup_timeout`, `control_disconnected`, `active_cast_busy`, `protocol_error`, `unknown` | terminal timing/session/protocol/fallback categories |

Only emit precise codec/HDR categories with explicit track plus decoder-support evidence. Filenames, MIME alone, test clip, or generic Media3 error are insufficient; use `unsupported_video_format` or `decoder_init` conservatively. `retryable` is always present on terminal `loadFailed`/`error`, but retry is user initiated. No raw exception text or free-form wire message exists.

## 9. Privacy and security boundaries

TV QR/code/manual endpoint and phone pending endpoint exist only on intentional visible pairing UI. Media title exists only in phone library/active remote and TV active playback UI. Pairing keys/codes, HMAC proofs/nonces, full URL/token, raw private IP, title in diagnostics, SSID/BSSID, device serial, and stable phone identity must never enter logs, exceptions, notifications, analytics, backups, exported diagnostics, or committed evidence. Both legacy full-backup and Android 12+ cloud/device-transfer rules exclude sender `flick_pairings.xml` and receiver `flick_pairing.xml`; migration therefore requires re-pairing.

The source server binds the exact `peerIp`, never `0.0.0.0`; its existing Host/token/range/concurrency hardening remains unchanged. Sender notification is private and says only localized direct-play status (and safe paired TV name when authenticated); its stop action is unique and `castId`-correlated, with no URL/token/title extras. Diagnostics may retain redacted timing/status/decoder/link measurements but not forbidden values.

Custom schemes do not prove app identity. A different installed app can claim `flick` or invoke it with a forged URI; v2 avoids endpoint/capability injection because it accepts only the launch envelope, but a user can still be phished into manually entering TV values into another app. Product copy must not call this encrypted, secure, or one-scan authorization. TLS and verified HTTPS App Links/another reviewed relay-resistant design are future work.

## 10. Validation and release gate

All 29 sender and 38 receiver JVM tests pass and the synchronized build produces both debug APKs. The tests cover focused pure/helper seams such as proof/schema parsing, attempt/candidate/result policy, ownership generations, surface/terminal state, exact range/body behavior, redirect policy, startup retry policy, and decoder filtering. They do not execute the production persistence stores, Ktor sockets, Activity lifecycle/intent path, or Media3 hardware decoder. Android instrumentation and the two-device matrix remain pending; no hardware success is implied by build/JVM validation.

No implementation may change a frame name, field, timeout, compatibility fallback, or success boundary without a new approved contract revision.
