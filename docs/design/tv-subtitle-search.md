# Finding subtitles from the TV — contract

Status: **implemented; real-device acceptance pending**.

While a film plays, the viewer can open **Subtitles › Find online** on the TV, see
OpenSubtitles results for the film being cast, pick one with the remote, and have it
attached without touching the phone.

## 1. Who does what

The TV is only the remote for this feature. **The phone does every OpenSubtitles call**,
exactly as its own Subtitles sheet does, and attaches the result through the same
`selectSubtitle` path a tap on the phone takes:

- one search, one client, one key: the phone's `OpenSubtitlesClient` (hash of the file
  being cast first, then the title parsed from its file name, `VideoNames.parse`), so the
  results are the ones the phone sheet would show for the same language;
- one normaliser (`media/SubtitleText.kt`), one size ceiling, one serving path
  (`/s/{token}` + the in-place reload the TV already handles);
- one memory: the pick is remembered for the film (`SubtitleMemoryStore`) and the phone
  sheet shows it as attached, as if it had been tapped there.

The TV never talks to OpenSubtitles, never holds an API key, and never fetches a URL it
was not built from the cast's own validated media URL.

## 2. Transport: two HTTP routes on the phone's media server, not control frames

Both control-channel directions close the socket on an unknown frame type, and the
capability list is frozen inside the resume HMAC (`control-channel.md` §4, §7). New frames
would therefore make a new TV drop an old phone's socket (or the reverse), and a results
list can pass the 16 KiB frame cap. An HTTP route has neither problem: **an old phone
answers the same byte-identical `404` it answers for any unknown path**, which the TV
reads as "update the phone". No frame, `cap` entry, fixture or HMAC transcript changes,
and the two apps can update in either order.

The routes live on the phone's existing `:8080` server, authenticated exactly like the
video route: the exact `Host` pin (`403`), then a constant-time compare of `{token}`
against the **current video token** — the one in the cast's `loadMedia.url`
`/v/{token}` — with every miss answering the byte-identical `404`. They exist only while
a cast is being served, like `/v/` and `/s/`.

| Route | Purpose |
| --- | --- |
| `GET /o/{token}/search?lang=<tag>` | search OpenSubtitles for the film being cast |
| `POST /o/{token}/fetch?id=<digits>` | download one result from the phone's last searches and attach it |

`lang` is optional: ASCII letters, digits and `-`, 1–35 characters. The phone resolves it
to one of its OpenSubtitles languages, for the tags Android's `Locale.toLanguageTag()`
produces: an exact code match first, ignoring case (`pt-BR`, `zh-TW`); then the BCP-47
forms OpenSubtitles spells differently — `zh` with `Hant` or region `TW`/`HK`/`MO` is
Traditional Chinese and any other `zh` Simplified, `pt-BR` is Brazilian and any other
`pt` European Portuguese, `es-419` and the Americas' regions (`es-MX`, `es-US`, …) are
Latin American Spanish, `nb`/`nn` are Norwegian, `fil` is Tagalog, `yue` Cantonese, and the
legacy `iw`/`in` are Hebrew/Indonesian; then the primary subtag (`en-US` → `en`); then the
first code sharing that primary subtag (`az-Latn-AZ` → `az-az`); else the phone's default
(English).
Anything else in the query string is ignored. A `lang` that is not well formed is treated
as absent.

`id` is the decimal `fileId` of a result; it must be one the phone returned to a search
for **this cast** (the phone keeps the results of its last four searches for the cast and
forgets them when the cast ends). Any other id is `unknown_id`, never a download — the TV
cannot make the phone fetch anything the phone did not find itself.

Both answer `200` with `Content-Type: application/json; charset=utf-8` and a JSON object
body for every outcome after authentication, so the TV can tell "the phone answered"
from "this phone predates the feature" (`404`). Bodies are UTF-8 and at most 64 KiB.

## 3. Bodies

Search:

```json
{"v":1,"status":"ok","lang":"en","query":"Dune Part Two",
 "languages":[{"code":"ab","name":"Abkhazian"},{"code":"en","name":"English"}],
 "results":[{"id":"7483920","name":"Dune.Part.Two.2024.2160p.WEB-DL.srt","lang":"en",
   "match":true,"trusted":true,"sdh":false,"machine":false,"forced":false,
   "downloads":182345,"work":"Dune: Part Two","year":2024}]}
```

- `lang`: the OpenSubtitles code actually searched. `languages`: every language the phone
  can search, in the phone's order, `name` being its display name.
- `query`: the normalised title the text half searched; omitted when only the file's hash
  was searched (no title, or a hash match made the text half unnecessary).
- `results`: 0–30 entries, best first, in the phone's own ranking. `name` is the file
  name (canonical display label, ≤ 200 code points); `lang` is the result's language, or
  the searched one when OpenSubtitles left it untagged; `match` = the hash says this file was
  uploaded against this exact video; `machine` = machine- or AI-translated; `forced` =
  foreign parts only; `sdh` = hearing impaired. `work`, `year`, `season`, `episode` are
  omitted when unknown. Trailing results are dropped if the body would pass 64 KiB.
- Failure: `{"v":1,"status":"<code>"}` with no other field.

Fetch:

```json
{"v":1,"status":"attached","label":"English","left":17}
```

- `attached` means the phone has adopted the file as the cast's subtitle, exactly as a tap
  on its own sheet would; the TV then receives the ordinary in-place reload. `label` is the
  language name when known, `left` the downloads OpenSubtitles says remain today; both are
  optional.
- Failure: `{"v":1,"status":"<code>"}`.

Status codes (`v` stays `1` while every change is additive):

| `status` | Route | Meaning |
| --- | --- | --- |
| `ok` | search | results (possibly empty) |
| `attached` | fetch | adopted for the current cast |
| `no_key` | both | this phone build has no OpenSubtitles key |
| `offline` | both | the phone could not reach OpenSubtitles |
| `bad_key` | both | OpenSubtitles refused the app's key |
| `rate` | both | rate limited; try again in a minute |
| `quota` | fetch | today's download allowance is spent |
| `link` | fetch | OpenSubtitles pointed outside its own domains; not fetched |
| `too_large` | fetch | the file is past the 5 MiB subtitle ceiling |
| `not_saved` | fetch | it downloaded but the phone could not store it |
| `unreadable` | fetch | not a subtitle format the TV can show |
| `unknown_id` | fetch | id not among this cast's recent results |
| `busy` | both | another download (fetch), or two other casts' searches (search), are already running |
| `stale` | both | the cast this token belonged to is no longer the phone's current cast |
| `unavailable` | both | anything else, including the phone's own 40 s bound running out |

**Readers are tolerant of additions and strict about types.** The TV ignores unknown
fields and treats an unknown `status` like `unavailable`; a known field with the wrong
JSON type, a non-object body, a body over 64 KiB or invalid UTF-8 is `unavailable` too.
An optional field sent as JSON `null` reads as omitted. The TV requires `v`, `status`,
`lang` and `results` on an `ok`, and `id` (decimal digits) and a non-empty `name` on each
result; a missing flag reads as `false`. It keeps at most 30 results, replaces control
characters in names with spaces and cuts them at 200 code points.
The phone may add fields within `v:1`; a change that would mislead an older TV bumps `v`,
and a TV that sees a `v` it does not know treats the reply as `unavailable`.

## 4. Bounds

Phone: each handler is bounded at 40 s (then `unavailable`); the newest search for a cast
wins — a newer one cancels the older one still running for the same token, whose results
are never kept and whose own answer is `unavailable` (its TV has hung up; the phone's server
does not notice a client going away); beyond that at most two searches and one fetch run at
once (then `busy`); a request wakes a cast resting in a long pause and counts as activity
at its start and end, so the locks are held while OpenSubtitles is asked
(`locks_wake reason=tv_subtitles`); the routes take no video transfer permit; neither the
query, the file names nor the token is ever logged — only `tvsubs search status=… lang=…
results=… ms=…` and `tvsubs fetch status=… ms=…`. The download is the one OpenSubtitles
counts against the day's allowance, exactly as a tap on the phone is.

TV: connect 3 s, read 45 s, no redirects, the same `HttpURLConnection` settings as the
media path's `NoRedirectHttpDataSource`, at most 64 KiB read, and the whole exchange cut
at 50 s (a body that drips stays inside every read timeout). One search and one fetch in
flight; a new search cancels the old one by closing its connection.

## 5. TV experience

- **Subtitles panel**: a **Find online** row after the last track (D-pad order: Off →
  tracks → Find online → size).
- **Find subtitles panel** (opens from that row; Back returns to the Subtitles panel):
  a language row, then the results. It searches as it opens, in the language last chosen
  on this TV (first time: the TV's system language). Results for a language are kept for
  the rest of the cast, so reopening the panel costs nothing.
- **A result row** shows the file name and one meta line: `IN SYNC` (hash match),
  `TRUSTED`, `SDH`, `FOREIGN PARTS`, `MACHINE`, the work and year or `S02E01`, and the
  download count.
- **Picking one** shows Downloading… on that row; other picks and the language row are
  inert until it ends. On `attached` the TV returns to the Subtitles panel (focus on Find
  online), where the new track appears and is selected once the reload lands. Any other
  outcome is one plain sentence on the panel, with the results still there; picking the
  row again is the retry. `unknown_id` (the phone has forgotten that list) searches again
  instead.
- **A failed search** is one plain sentence and a **Try again** row, which asks the phone
  afresh. Try again is not offered for an old phone, `no_key` or `bad_key`.
- **Focus when a search starts under it** (Try again, or the `unknown_id` re-search
  removing the focused result): it moves to the language row, never the close key, and
  on to the first result when they arrive, unless the viewer has moved in the meantime.
- **An old phone** (`404`): "Update Flick on your phone to find subtitles from the TV."
  **No answer** from the phone: "Couldn't reach your phone."
