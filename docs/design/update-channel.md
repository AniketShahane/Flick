# Flick update channel v1 — normative contract

Status: **draft 2026-12-07**, pending approval. This is the binding contract for updating Flick
TV from the phone: a paired phone hands the TV a newer build of Flick TV, and Flick TV installs
it over itself. Both modules implement exactly this; the fixtures in §11 are byte-for-byte test
inputs.

## 1. Scope and the one rule that shapes it

The update channel is a **third WebSocket** on the TV's control port, beside `/control` and
`/library`. Neither of those changes in any way.

**This channel is frozen.** It is the road every later TV build arrives on, so a TV must be able
to accept an update from any later phone, and a phone must be able to update any earlier TV
that has this channel. Every frame, field, enum value, limit and transcript byte below stays as
written for as long as either app ships. Later versions may only *add* a frame type, which an
older peer ignores (§10); they never change or remove one, and they never raise `v`.

What the phone gains is exactly **one** action: offering the TV one APK. The TV decides
everything else: whether to accept it, whether the bytes are what was offered, whether the APK
is Flick TV signed by the same key as the running app, and whether to install it. Android
enforces the signature and refuses downgrades independently of the TV's own checks (§7); the
TV's checks exist to fail early and with a clear reason.

The phone carries the TV build of its own commit inside its APK (§9), so the two apps always
move as a matched pair.

## 2. Transport

- Endpoint: `ws://<tv-host>:<control-port>/update` on the TV's existing control server.
- The TV applies the same gates as `/control` before reading a frame: binding published, exact
  `Host` pin, private-IPv4 peer. It has its own pre-auth permit pool (max 2 concurrent, 1 per
  peer, so one LAN host cannot hold the channel shut); it never draws on `/control`'s or
  `/library`'s.
- At most one **authenticated** update session exists at a time. A second one that
  authenticates while another holds an offer gets `updStatus` with `busy:true` and is refused
  any offer.
- Frame size: at most 16 KiB (16384 bytes) per frame in both directions (the server's existing
  engine-wide `maxFrameSize`).
- Text frames: one strict UTF-8 JSON object, read with control v2's strict reader (no duplicate
  keys, no non-finite numbers, exact types). Every frame has `"t"` and `"v":1`.
- Binary frames: only phone → TV, only after `updAccept` and only until the offered size has
  arrived (§6).
- An old TV has no `/update` route; the upgrade fails with HTTP 404. The phone then shows that
  this TV must be updated once some other way, pointing to **Set up Flick on a TV** where this
  phone can run it and to a computer otherwise, and does not redial `/update` to that TV until
  the next control-v2 authentication. That wording is the phone's own; nothing on the wire
  changes.

## 3. Handshake (mutual proof, six-second deadline)

The pairing key authenticates both ends. The transcript is domain-separated from control v2 and
from the library channel, so an update proof can never be replayed as either, or the reverse.

```json
{"t":"updHello","v":1,"tvId":"<22>","keyId":"<22>","clientNonce":"<22>"}
{"t":"updChallenge","v":1,"tvId":"<22>","keyId":"<22>","clientNonce":"<echo>","serverNonce":"<22>","peerIp":"<phone-ipv4>","serverHost":"<tv-ipv4>","serverPort":42421}
{"t":"updProof","v":1,"clientNonce":"<same>","serverNonce":"<same>","proof":"<43>"}
{"t":"updReady","v":1,"serverNonce":"<same>","proof":"<43>"}
{"t":"updDenied","v":1}
```

1. Phone sends `updHello` with a fresh 128-bit nonce.
2. TV looks up exactly `(tvId,keyId)` in its pairing store. Unknown → `updDenied`, close 1008.
   Otherwise it answers `updChallenge` with a fresh server nonce, the observed `peerIp` and its
   bound `serverHost`/`serverPort`.
3. Phone verifies the echoes, that `serverHost`/`serverPort` equal the endpoint it dialed, and
   that `peerIp` equals the `peerIp` of its authenticated control session. Any mismatch: close,
   send nothing else. Otherwise it sends `updProof` with the client proof.
4. TV consumes the challenge (one proof per challenge, consumed before validation) and verifies
   in constant time. Failure → `updDenied`, close 1008. Success → `updReady` with the server
   proof, then `updStatus` (§4). The phone verifies the server proof in constant time before it
   reads `updStatus` or sends anything else.

The whole handshake must complete within 6 s of the upgrade, as on `/library`.

HMAC-SHA256 over UTF-8, each field as a four-byte unsigned big-endian length then its bytes:

```text
Flick-Update-V1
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

Nonces, ids and proofs use the encodings of `docs/design/control-channel.md` §3 (22 and 43
URL-safe unpadded Base64 characters). An update denial never marks a pairing `needsRepair`,
never deletes or changes a key, and never touches control v2 or library state. Forgetting a
phone on the TV closes that phone's update socket with its control lease; an install already
committed to Android is not recalled.

## 4. Status

Right behind `updReady` the TV sends:

```json
{"t":"updStatus","v":1,"versionCode":1240,"versionName":"1.0.1240","installAllowed":true,"busy":false}
```

- `versionCode` / `versionName`: the running Flick TV build. `versionName` is 1–64 printable
  ASCII characters.
- `installAllowed`: `PackageManager.canRequestPackageInstalls()`, i.e. the person has allowed
  Flick TV to install unknown apps.
- `busy`: a cast is preparing or active, a film is on screen, or another update session holds
  an offer.

A phone that only wanted the status closes with 1000 after reading it. The TV closes an
authenticated session that has sent no offer for 30 s.

## 5. Offer

```json
{"t":"updOffer","v":1,"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"<64 lowercase hex>"}
{"t":"updAccept","v":1}
{"t":"updRefused","v":1,"reason":"<busy|not_newer|install_blocked|too_large|storage|not_open>"}
```

The phone sends at most one `updOffer` per session. The TV decides in this order and answers
with the first that applies:

1. `busy` (§4) → `busy`.
2. `versionCode` ≤ the running build's → `not_newer`.
3. `size` outside 1 … 268435456 (256 MiB) → `too_large`.
4. Less than 2 × `size` + 64 MiB free in the TV's app cache (the received file and Android's
   staged copy exist together) → `storage`.
5. Flick TV is not in front: the TV asks to come to the front through the same path a cast uses
   ("Open when you cast"). Not in front within 5 s → `not_open`. An update's request never
   counts as a missed summon against that feature.
6. `installAllowed` is false → `install_blocked`. The TV, now in front, shows a card whose
   button opens Android's "Install unknown apps" screen for Flick TV.
7. Otherwise → `updAccept`, and the TV shows "Updating Flick".

After `updRefused` the TV closes with 1000.

## 6. Transfer

After `updAccept` the phone sends exactly `size` bytes, in binary frames of 1–16384 bytes each,
in order. The TV writes them to one file in its private cache while counting and hashing them.

- The only text frame the phone may send during the transfer is `{"t":"updCancel","v":1}`.
  The TV then deletes the file, answers `updFailed` with `cancelled`, and closes with 1000.
- A binary frame that would carry the total past `size`, or any other text frame, is a
  violation: close 1008, file deleted.
- The transfer must finish within 180 s of `updAccept`, with no gap over 15 s between frames;
  otherwise `updFailed` with `timeout`.
- The phone sends nothing after the last byte except `updCancel`.

## 7. Verify and install

```json
{"t":"updInstalling","v":1}
{"t":"updConfirm","v":1}
{"t":"updFailed","v":1,"reason":"<hash|parse|package|signature|version|storage|timeout|cancelled|install>"}
```

When the last byte has arrived the TV checks, in order, and answers the first failure with
`updFailed` (file deleted, close 1000):

1. SHA-256 of the received bytes equals the offer's `sha256` → else `hash`.
2. Android parses the file as an APK (`PackageManager.getPackageArchiveInfo` with signing
   certificates) → else `parse`.
3. Its package name equals the running app's → else `package`.
4. Its set of signing certificates equals the running app's current set (compared by SHA-256 of
   each certificate's encoding) → else `signature`.
5. Its `versionCode` equals the offer's and is greater than the running build's → else
   `version`.

Then the TV writes the install marker (§8), opens a `PackageInstaller` session for its own
package (`MODE_FULL_INSTALL`, size set, `USER_ACTION_NOT_REQUIRED`, install reason user),
copies the file in, deletes the file, commits, and sends `updInstalling`.

- If Android answers `STATUS_PENDING_USER_ACTION`, the TV starts Android's confirmation screen
  and sends `updConfirm` (informational: the person presses Update on the TV).
- If Android reports a failure, the TV sends `updFailed` with `install`, clears the marker and
  closes with 1000.
- Immediately before committing, the TV checks again that no cast is preparing or active and
  that the phone has not been forgotten; otherwise it abandons the session, sends `updFailed`
  with `install`, and closes with 1000. Control v2 is not changed to refuse casts during an
  update: the phone that offered starts none (§9), and this check catches any other phone's.
- If Android neither installs nor answers within 10 minutes of the commit, the TV closes with
  1000. A phone that receives a Close frame after `updInstalling` therefore knows the install
  did not happen; only an end **without** a Close frame means "installed, restarting".
- On success Android stops the TV process; the socket ends without a Close frame. The phone
  treats that end as "installed, restarting" and confirms the new build by reading `updStatus`
  once control v2 authenticates again, or after 3 minutes if control v2 never dropped. It never
  resends the offer by itself.

## 8. After the install

- Before committing, the TV records an install marker: the offered `versionCode` and the
  elapsed-realtime-independent wall time. It is device-protected app storage, excluded from
  backup.
- On `ACTION_MY_PACKAGE_REPLACED` the new build reads and clears the marker. If the marker
  names its own `versionCode` and is under 10 minutes old, it starts `MainActivity`, which
  re-arms "Open when you cast" exactly as a launch from the launcher does. Android allows this
  start only while "Display over other apps" is granted; otherwise it is silently blocked and
  the person opens Flick TV themselves.
- At every process start the TV deletes any leftover transfer file.

## 9. The phone

- Every phone build carries the TV build of the same build type and commit as the asset
  `flick-tv.apk`, stored uncompressed, with `flick-tv.json`:
  `{"versionCode":1244,"versionName":"1.0.1244","size":13631488,"sha256":"<64 hex>"}`. A build
  without a carried TV build (benchmark, profile and Play builds) shows no update action.
- Build numbers: both apps' `versionCode` is the commit count of `HEAD`, `versionName` is
  `1.0.<versionCode>`. A checkout without history (shallow CI clone) must deepen first.
- The phone dials `/update` only to the endpoint control v2 last verified, with the same
  `Target` as `/library`, and only while control v2 is authenticated.
- It reads the TV's status when the person opens the Flick-on-your-TV panel, and after each
  control-v2 authentication while that panel is open.
- **Update TV** is offered only when the carried `versionCode` is greater than the TV's, and
  never while a cast is live, queued, starting or being reattached.
- The phone streams the asset with bounded buffering (the WebSocket's own back-pressure), shows
  progress from bytes sent, and treats each `updRefused`/`updFailed` reason as a fixed,
  plain-language message. A send that makes no progress for 15 s ends the attempt.
- While it is sending an update or waiting for its outcome, the phone starts no cast.

## 10. Errors and unknowns

- A malformed frame of a known type, or a binary frame outside §6, closes the update socket with
  1008. A frame over 16384 bytes is refused by the WebSocket layer before the TV reads it, with
  1009 (RFC 6455 "message too big"). Control v2 and the library are unaffected.
- Unknown fields in a known frame are ignored.
- After authentication an unknown `t` is ignored (logged by type only), so later versions can
  add a frame without breaking this one. A known `t` with `v` other than `1` closes the socket.
- Before authentication the TV closes the socket on the third ignored or unknown frame.

## 11. Fixtures

Proof vectors (the key is its 43-character text decoded to bytes 0x00…0x1f; ids and nonces are
used as their text, never decoded):

```text
key          AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8
tvId         dHYtaWQtMDAwMDAwMDAwMA
keyId        a2V5LWlkLTAwMDAwMDAwMA
clientNonce  Y2xpZW50LW5vbmNlLTAwMA
serverNonce  c2VydmVyLW5vbmNlLTAwMA
peerIp       192.168.1.20
serverHost   192.168.1.30
serverPort   42421
clientProof  dZgT8hGb1xsalk3ZgL-3pkmMlVz3jvsRyzvVKK0bhI8
serverProof  JT4draTByt5sTmISiBeXkzcd4-77cpyRzaPOHW6qqPo
```

## 12. Privacy and logging

Keys, nonces and proofs never enter logs, exceptions or the journal. Logs carry frame types,
version codes, byte counts, timings and the enum reasons above. The TV journals one line when an
offer ends on its side: `update offer=<versionCode> outcome=<installing|refused:<reason>|failed:<reason>>`,
where `failed:` also takes `dropped` (the phone went away mid-transfer) and `violation`. After
`installing`, Android's answer adds one more line, `outcome=confirm` or `outcome=failed:install`.
The new build writes one `update replaced version=<versionCode> relaunch=<sent|blocked|skipped>`
on its first start.

## 13. Play builds

Google Play forbids apps that update themselves outside Play or carry another APK. A build made
with the Gradle property `flick.store=play` carries no TV build, declares neither
`REQUEST_INSTALL_PACKAGES` nor `UPDATE_PACKAGES_WITHOUT_USER_ACTION`, and serves no `/update`
route (HTTP 404, as an old TV).
