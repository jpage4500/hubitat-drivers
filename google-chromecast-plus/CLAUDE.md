# Google Chromecast+ — app notes

Native Hubitat integration for Google Cast devices. **One** driver runs in two roles: **parent**
(created by the app; manages child devices + aggregate status) and **child** (one per Cast device; owns a
TLS socket on port 8009 and speaks the CASTV2 protocol directly — no bridge, no protobuf lib). Protocol
details are in the header comment of `google-chromecast-plus-driver.groovy`.

Three files that must be deployed **together** (they call each other's methods; a version skew can hit a
missing method during `createChild`): `google-chromecast-plus-app.groovy`,
`google-chromecast-plus-parent-driver.groovy`, `google-chromecast-plus-driver.groovy`.

## Discovery & the device list (app)

`scanMdns()` **merges** into `state.discovered` and nothing auto-prunes it, by design: a device that's merely
powered off also drops out of the hub's mDNS cache, and `syncChildren()` deletes any child whose candidate is
gone — so auto-expiry would delete real devices. The checkbox is the only remover, and it is **checked by
default** (`isSelected` returns true unless the setting is explicitly `false`), so anything still in
`state.discovered` gets its child re-created on every Done.

That's what produced the reported "ghost devices keep coming back" (2026-08-20): the DNI is derived from
`uuid ?: mac ?: ip`, and a factory reset, or editing/deleting a speaker or display **group** in Google Home,
mints a new `deviceId` → a new DNI, leaving the old entry listed and re-created forever.

Fix: `scanMdns()` stamps `lastSeenMs` on every entry it sees; `isStale()` flags an mDNS candidate missing for
`STALE_MS` (15 min ≈ 3 missed scans) and `deviceRow()` replaces its status line with *"not seen in mDNS since
…"*. Removing them is the **Forget** button (`forgetStale()`), never automatic.

**Regression fixed 2026-08-21 — read this before touching `isStale`.** The first version treated a *missing*
`lastSeenMs` as stale and had `syncChildren()` silently drop unchecked stale entries on Done. On a hub whose
mDNS read came back **empty** (routine: listener not registered yet, cache not filled, firmware without the
API, post-reboot), every pre-upgrade entry was unstamped → everything showed "not seen in mDNS" with no
timestamp → one Done wiped a user's whole 15-device list, keeping only the checked one. Two guards now, both
required before anything is called stale:

1. the entry has a real `lastSeenMs` — a missing stamp means *unknown*, never *gone* (and `scanMdns` backfills
   unstamped entries on the first scan that returns something, so they get the full grace period); and
2. `state.lastScanFound > 0` — an empty read is no evidence about any single device.

Rules that fall out of it:

- **`syncChildren()` never drops a discovered entry**, checked or not. Unchecking deletes the child device (as
  it always did) and the row stays listed, so a powered-off device can be re-checked later.
- `state.discovered` is the *only* record of these devices, which is why pruning it is a deliberate button
  press: `forgetStale()` drops the flagged entries + their `sel_` settings, and their children go on the next
  Done when `syncChildren` finds them missing from the candidates.
- A **manual** entry never goes stale (`source == 'manual'`), but unchecking one does forget it — nothing
  re-discovers a manual entry, so otherwise the child came back on the next Done.

A [user PR](https://raw.githubusercontent.com/tweas/HubitatPublic/refs/heads/master/Chromecast%2BRemoveStaleDevices)
proposed a separate "Potentially Stale Devices" section with its own `remove_*` checkboxes. Not merged: it put
two opposite-polarity checkboxes on the same device (stale entries stay in `candidates`, so they appeared in
both lists) and duplicated the whole mDNS read + DNI derivation in a second `getCurrentMdnsDevices()`.

### Background scanning is time-bounded (2026-08-26)

Discovery used to be `runEvery5Minutes('scanMdns')` — forever, for the life of the install. It's a setup-time
activity, so it now runs in a **30-minute window** (`DISCOVERY_WINDOW_MIN`), the same shape as
`android-tv-plus`: `armDiscovery()` stamps `state.discoveryUntilMs` and — only when the window was off —
schedules `discoveryTick`, which unschedules *itself* once the deadline passes. Re-armed by `mainPage()`,
`updated()` (which clears `discoveryUntilMs` first, because its `unschedule()` already killed the tick),
`bootHandler` (the hub's mDNS cache is empty after a reboot), and the Refresh Devices button.

This does **not** weaken `isStale`: `scanMdns()` reads the hub's cache **synchronously** and `mainPage()` →
`discoverDevices()` → `scanMdns()` runs on every page render, so every device that's actually present is
re-stamped immediately before the rows are built. Rows can only read "not seen in mDNS" for devices that were
genuinely absent from the read you're looking at. `discoveryStatus()` prints the window state under the
Refresh button so "my new device never showed up" is diagnosable.

### Child device names survive a rename (2026-08-26)

`createChild` used to do `child.setLabel(label ?: child.getLabel())` on every call, so renaming a device in
the hub UI was undone on the next Done — the app calls `createChild` for every selected device each time.
It now records the name it assigned in a `discoveredName` **data value** and calls `setLabel` only when the
incoming mDNS friendly name differs from that record, so a rename in Google Home still propagates but a
rename in Hubitat sticks. A child created before this data value existed has no record, so the first call
seeds it *without* renaming — that's what keeps a label the user had already set from being clobbered on
upgrade. Same logic in `android-tv-plus`'s parent driver; keep the two in sync.

### Cast groups that move to another speaker (2026-12-07)

A Cast **group** is hosted by one of its member speakers, and Google moves it to another member whenever it
likes (several times in one evening on the reporting hub). The group usually **keeps its port** and changes
IP. The child keeps the old `ip` data value, so commands are logged but nothing plays; the old host refuses
the connection, so the child reads `connectionStatus: offline`.

Two things made it worse, both fixed in the app:

- **Duplicates on Refresh Devices.** After a move the hub's mDNS cache can hold a *bare* record for the group
  (SRV + address only, no TXT, so `deviceId`/`model` are empty), keyed by the new host speaker's MAC. The
  `uuid ?: mac ?: ip` DNI fell back to that MAC, so Done created a second child for the group and never
  touched the real one. `scanMdns()` now takes the uuid from the mDNS instance name
  (`Google-Cast-Group-<32 hex>`, sometimes with `-1` after it; `uuidFromInstanceName()`), which is the same id
  `cleanId(deviceId)` gives, merges every record for one DNI (a complete record wins for name/model/type, and
  a bare one never overwrites a known name, which would rename the child), and drops old MAC-keyed duplicate
  entries it finds in `state.discovered`.
- **Nothing re-points a working install.** Only Done updates a child's address. `pollDevices()` now calls
  `relocateOffline()`: for each child reading `offline`, at most every `RELOCATE_EVERY_MS`, it points the child
  at the next untried address and lets the child's connect say whether it worked (a wrong host refuses at
  once and the child reports back). Candidates are first the addresses mDNS lists for that DNI
  (`addrs`), then, for a group, **the same port on every Cast device in the current read**: the hub's cache
  often keeps the group's *old* record after a move, so mDNS alone can't find it. After a full round without
  success the child goes back to the address it started from and waits `RELOCATE_GIVE_UP_MS` (a group deleted
  in Google Home shouldn't churn forever). A probe can't tell *which* group answered, so addresses that belong
  to another device (`othersAddrs()`) are skipped.
  A round starts over if the child reached `online` at any point since it began (`wentOnlineSince()` reads
  `statesSince`): a group Google bounces between two speakers can connect for seconds between polls, and the
  first version kept that address crossed off and gave up for 30 min (2026-12-08). The wait is now 5 min.
  Hosts are only devices seen in the current mDNS read, so a probe never hits a SYN-dropping host (the ~130 s
  blocking connect described below).
- **Event-driven since 2026-12-10.** `markOffline()` in the child calls `childWentOffline(dni)` on the parent,
  which calls the app's `relocateNow()`; that and every poll coalesce into one `relocateTick` (`runInMillis`,
  overwrite), the only place `relocateOffline` runs. A child is due for its next address as soon as it reports
  back after the last attempt (`relocAnswered` against `state.relocAt`), so a wrong host costs ~3 s
  instead of `RELOCATE_EVERY_MS`, which is now only the fallback for an attempt that got no answer. On the
  reporting hub a moved group was back in 15–75 s with polling only.
- **Probing is quiet.** The app probes with `tryChildAddress()` → the child's `tryAddress()`, never
  `initialize()`: the child reads `offline` until an address answers. Going through `initialize()` flipped
  `connectionStatus` idle/offline once per address (firing "went offline" rules) and made the app lose its place.
  Don't detect a failed probe from `connectionStatus` events; there are none.
- **Superseded connects.** `connect()` can block ~130 s on a dead host. Each connect and re-point takes a number
  (`connAttempt`); a failure that comes back to a newer number is ignored.
- **Commands are held through an outage.** `markOffline()` used to drop `pendingActions`; it now keeps the
  ones a caller sent (`HOLD_TYPES`: announce, media, setVolume, setMute, launch; never an image or its volume) that are
  younger than `HOLD_MS` (60 s, stamped `at` by `enqueue`), and retries every `HELD_RETRY_S` meanwhile.
  `initialize()` keeps them too, since Done can re-point a child through it, and connects even in on-demand mode
  when something is held. `dropStaleHeld()` drops
  any that aged past `HOLD_MS` before the device came back. So a doorbell chime sent mid-move plays a few
  seconds late instead of never.
- `markOffline()`'s own retry backs off 30/60/120/300 s (`OFFLINE_RETRY_S`, reset when the device answers)
  instead of a flat 300 s: a speaker that left Wi-Fi for 2 min stayed offline 15 min (2026-12-08).

`syncChildren()` leaves a child that is online where it is (`addressFor()`), so a stale record can't pull a
working group back to its old host on Done. The duplicate cleanup keeps a duplicate whose real entry is
unchecked (it's the device in use) and gives it the group's address. `createChild()` (parent) also
re-initializes when only the port changed.

## How TTS works (current)

`speak()` / `playText()` → `announce()` → Hubitat `textToSpeech()` (Amazon Polly here; returns an **MP3**,
~22 kHz mono) → a **single** media `LOAD` to the Default Media Receiver (`CC1AD845`) → restore prior content
afterward (mode `restore`/`resume`). `playTrack()` / `playMedia()` play a URL directly (no TTS, no lead-in).

- **Lead-in delay** is a **per-device** driver preference (`leadInDelay`, **decimal** seconds, default **0**,
  range 0–5). When >0, `announce()` prepends an SSML pause `<break time="Nms"/>` to the text (`withLeadIn()`),
  so the returned MP3 *opens with silence*. Fractions were added 2026-11-07 (user asked for milliseconds): the
  unit stayed **seconds** on purpose — switching to ms would have silently turned every saved `2` into a 2 ms
  pause; `leadInMs()` converts to ms for the break. This is the current fix for first-word/sentence clipping (below). It's
  skipped when the delay is 0 or the text already contains `<break`/`<speak>`.
- There is **no separate silence clip and no swap** anymore — the announcement is one media item.

### SSML in TTS text (brace alias)

TTS text may contain SSML (`<break>`, `<prosody>`, …) and it works from the device page's **Play Text**. It
does **not** work from Rule Machine: RM sanitizes its text fields and strips everything between `<` and `>`
(HTML entities and `&#60;`/`&#62;` are stripped along with it), so the markup never reaches the driver.

Fix (reported 2026-08-21): `unescapeSsml()` in the driver, called from `announce()` **before** `withLeadIn()`,
accepts two bracket-free spellings and converts them back —

- `Hello {break time="2s"/} World` (brace alias, the one that survives RM)
- `Hello &lt;break time="2s"/&gt; World` (also `&#60;`/`&#62;`, for callers that only encode)

Design points, all deliberate:

- **Only real SSML tag names** convert (`SSML_ALIAS_RX` whitelist: break, speak, prosody, emphasis, say-as,
  sub, phoneme, voice, audio, lang, mark, p, s, w). A blanket `{`→`<` swap — the original user hack — means a
  `%variable%` expanding to text with braces turns into garbage markup.
- **Case-sensitive.** SSML is XML: `<BREAK/>` is rejected by the engine and the whole announcement is lost
  (`textToSpeech` returns no uri), whereas leaving `{BREAK/}` as literal text makes the typo audible.
- **Void tags get closed** (`SSML_VOID_RX`): `{break time="2s"}` / `<break time="2s">` → `<break time="2s"/>`,
  since an unclosed void tag also loses the announcement.
- Runs **before** `withLeadIn()` so its "caller already supplied SSML" check sees the converted `<break` and
  doesn't prepend a second pause. The original hack lived *inside* `withLeadIn` — it happened to work only
  because it was the first line, ahead of that function's `sec < 1` early return.
- The parent driver's group `speak()` forwards raw text to each child's `speak()`, so groups are covered too.

## Parent-device broadcast

`broadcast(text, volume)` fans one announcement out to every child (and the `SpeechSynthesis` `speak()`
overloads route here, so the parent can be picked as a single Speak/Notification target).

`broadcastIdle(text, volume)` (added 2026-08-21, from a user request) is the same fan-out filtered by
`isIdleChild()` — announce only where nothing is playing, so a broadcast doesn't talk over someone's music.
Two things the naive `status == "stopped"` filter gets wrong, both handled:

- **`markOffline()` and `initialize()` also set `status` to `stopped`**, so an unreachable device reads as
  idle and the announcement gets queued on a device that can't play it. `isIdleChild()` also requires
  `connectionStatus` to be outside `[offline, disconnected]` (`idle` = never connected yet, still allowed).
- Log the filtered count as `N of M device(s)` — otherwise a broadcast that reached nobody looks identical to
  one that reached everybody.

Known caveat, not worth machinery: `status` only flips to `playing` when the child's LOAD actually reaches
PLAYING, so a device asked to speak a second ago still reads idle and back-to-back broadcasts can double up
on it. The real "speaking now" flag is `state.ttsActive` in the child, which the parent can't read without a
new child method — deliberately avoided (a parent-only update would then break every `broadcastIdle` call
with a missing-method error; attributes are always readable regardless of version skew).

## TTS issues & status

### Chirps around announcements — FIXED
High-pitched staccato beeps at the start and/or end of a `speak`. These are the **device's own
volume-change confirmation beeps**, triggered by `SET_VOLUME`. `finishTts()` used to send two *unconditional*
SET_VOLUMEs per restore-mode announcement (volume restore + a mute restore that was always a no-op — the
announce path never mutes). Fix: restore volume only if the announcement actually set one
(`state.ttsVolumeApplied`), and drop the mute restore. A `speak` with no announcement volume now sends
**zero** SET_VOLUMEs → no chirp. Confirmed in device logs.

### First-word / first-sentence clipping on Nest Hub (display) — FIX IMPLEMENTED, needs on-hub confirmation
Start of an announcement cut off (up to a whole first sentence) on a Nest Hub; fine on Nest Mini speakers.

Ruled out during investigation:
- NOT a generic display cold-start — **Play Track** of an MP3 plays clean on the Hub.
- NOT (solely) the old pre-roll **swap** — it clipped even with pre-roll OFF (a single LOAD).
- The confounds between the clean Play Track and the clipped Speak were never fully separated: file encoding
  (the "clean" test used an online-tool MP3, **not** Hubitat's Polly output), **serving** (GitHub CDN vs the
  hub's local file server — every clean playback we saw was externally served), the `SET_VOLUME` sent right
  before the load, and the LOAD's metadata `title:"Announcement"` vs Play Track's empty title.

Fix (the Chime TTS approach, done natively): bake the lead-in silence **into the TTS clip** via the SSML
`<break>` instead of playing a separate silence item and swapping. One media item, no swap → the device's
cold-start clip lands on the leading silence and the speech survives. It's a **mitigation that works
regardless of the exact root cause.** `<break time="2s"/>` was confirmed working on the reporting user's hub.
**To use it, set that device's Lead-in delay to ~1–2s** (default 0 = off). The root cause of *why* a
hub-served Speak clips on the Hub was never pinned down; the isolation tests to nail it were never run on the
Hub: (a) Play Track the hub's own `http://<hubIP>/tts/<hash>.mp3` URL — clean vs clipped separates file/serving
from the Speak path; (b) Speak with the announcement volume blank — tests the pre-load `SET_VOLUME`.

### Short announcements silent on the 2025 Google Home Speaker — OPT-IN FIX, needs on-hub confirmation
Reported 2026-12 (community thread post 143, tested with the built-in integration and by casting from a PC): clips
of ~1.2 s and under report PLAYING, then IDLE with `idleReason: ERROR`, and nothing is heard; 1.96 s and up play.
The byte-identical file plays from `/local/`. The reporter's cause: the hub answers a plain GET for `/tts/` with
`206 Partial Content`. The serving path is well established as the problem; the 206 as the exact trigger is not
proven. Older speakers are unaffected. It *might* also explain the Nest Hub clipping above — untested.

- **`ttsFromFiles`** ("Play announcements from File Manager", per device, default **off**): `localTtsUrl()` downloads
  the clip, writes it with `uploadHubFile`, and plays `/local/chromecast-tts-<deviceId>-<0|1>.mp3?v=<ms>`. Two files
  in turn so back-to-back announcements don't overwrite a clip still being fetched; `?v=` defeats caching of the
  reused name. Every failure falls back to the `/tts/` URL. Files are deleted when the setting is turned off or the
  device is removed. Off by default because it changes the serving path and adds a download + write per announcement.
- **`warnTtsError()`** logs a warning naming the setting on PLAYING → IDLE/`ERROR`. That used to look like a normal
  finish, and `ttsStartCheck` can't see it because playback "started".
- Unverified on a hub: that a driver can `httpGet` its own `/tts/` URL, and that `/local/` accepts a query string.

### playTextAndResume / -Restore didn't restore anything — FIXED (needs on-hub confirmation)
Reported 2026-08-08: Spotify was playing on a Nest device, `playTextAndResume` spoke, Spotify never came back.
Logs showed the announcement finish, then a `LOAD` of `spotify:track:2noGBukdFPCt7m5ZXnDKor` → **LOAD_FAILED**,
then a `SEEK` → **INVALID_MEDIA_SESSION_ID**.

Cause: `snapshotForRestore()` ran inside `startAnnounce()` — i.e. *after* `ensureApp()` had already launched the
DMR. Launching the DMR **evicts** the app that was playing and `handleReceiverStatus` overwrites
`state.appId`/`transportId` with the DMR's. So the snapshot always read `appId == CC1AD845` and finishTts took
the "we cast this ourselves" branch, LOADing the *third-party* app's private contentId into the DMR. The
third-party branch (`snap.appId != APP_DMR`) was unreachable whenever a launch was needed — which is exactly the
third-party case. The stray `SEEK` came from `resumeSeek`, firing 3 s later with the announcement's already-dead
`mediaSessionId`.

Fix: `ensureApp()` calls `capturePriorApp()` (`@Field priorApp` map, cross-thread) right before the DMR launch;
the action that caused the launch consumes it (`takePriorApp()` in `startAnnounce`/`startMedia`) and it wins over
live state in `snapshotForRestore(prior)`. Also: only an `http(s)` contentId is ever re-LOADed (`isPlayableUrl`),
the resume position rides in the LOAD's `currentTime` instead of a follow-up SEEK (`resumeSeek` deleted), a
second announcement started on top of a running one keeps the original snapshot instead of "restoring" the
previous clip, and `pump()`'s APP_CONNECTED case now also requires `state.appId == APP_DMR` (after a third-party
relaunch the transport belongs to *that* app, so the next announcement must relaunch the DMR).

**Limitation, not a bug:** a Cast *sender* still cannot resume third-party content. The announcement kills the
Spotify/YouTube session, and their contentIds are app-private handles. Best effort is `sendLaunch(prior appId)` —
the app comes back on screen and the phone can re-attach, but playback does **not** restart by itself. Only
content this driver cast itself (an http URL through the DMR) truly resumes. Google's own Assistant broadcasts
duck-and-resume via a privileged firmware path that isn't in the Cast protocol.

### playTrackAndRestore / playTrackAndResume — mode is ignored (open)
`playMedia()` passes `mode` through to `startMedia()`, which never snapshots and never restores — both behave
exactly like plain `playTrack`. Same fix shape as the TTS path (snapshot + finish on the IDLE transition), not
implemented.

### Announcement restore lost when the DMR is warm (open, found 2026-11-16)
`speak(text, 70)` on a Kitchen-display Nest Hub at 60: **cold** (Backdrop showing, DMR launched by the announce)
→ restored to 60. **Warm** (DMR already up — after an image or a previous cast) → stays at 70, and the IDLE at
the end ran the ordinary `clearNowPlaying` path, i.e. `state.ttsActive` was already false. Likely cause: warm,
`pump()`'s APP_CONNECTED case runs `startAnnounce` on the *command* thread, the LOAD replies arrive while it is
still running, and a `parse()` execution's state write-back clobbers `ttsActive`/`ttsRestore`. Cold, the action
runs from `parse()` itself after the launch, so no race. Not confirmed with debug logs. Fix shape: keep the TTS
bookkeeping in a `@Field` map like the image's, not `state`.

### Old pre-roll silence — REMOVED
Previously: generate an 8 kHz silent WAV, host it on the hub (`/local/`), LOAD it, then swap in the TTS on
PLAYING (with a lead-in hold for displays). Removed entirely — the swap (and the WAV→MP3 codec/sample-rate
switch) is what clipped displays, and it depended on the device reaching the hub's HTTP server. Replaced by
the SSML break. The app-level "Pre-roll silence" toggle and "Lead-in delay" setting were removed with it
(lead-in is now per-device).

## Still images / showImage (2026-11-12, contributed)

`inferContentType()` only knew audio/video extensions and fell back to `audio/mpeg`, so an image URL was sent
as audio and the DMR answered **LOAD_FAILED**. Image extensions (`.jpg/.jpeg/.png/.gif/.webp/.bmp`) now map to
`image/*`, and `sendMediaLoad()` sends `metadataType: 4` (PhotoMediaMetadata) for them; `streamType` stays
`BUFFERED`. The DMR reports a displayed image as `PAUSED` (after a brief `IDLE`) and keeps it up indefinitely.

`showImage(url, seconds, volume)` (child command). Bookkeeping is one `@Field imageSess` map per device
(`url, secs, shown, armed, restoreVol, imageVol, mediaSessionId, sessionId, loadSent, loadReqId, timedOut, pendingRestore, prevUrl`);
cross-thread, so not `state`. Reworked 2026-11-16 after the PR #108 review.

- **Content type.** `showImage` passes an explicit type through `playMedia` → `startMedia` → `sendMediaLoad`:
  the extension's `image/*` type, else `image/jpeg`. Camera snapshot URLs (`/api/snapshot?id=3`) have no
  extension and were sent as `audio/mpeg` → LOAD_FAILED. Verified on the Nest Hub with an extensionless URL.
- **"Shown" = PLAYING/PAUSED on the media session our LOAD created.** `startMedia` allocates the LOAD's
  `requestId` up front (`loadReqId`); the receiver answers a LOAD with a MEDIA_STATUS carrying that requestId
  (confirmed on the Nest Hub), and that reply is the only place `noteImageShowing()` learns the image's
  `mediaSessionId`. Then PLAYING/PAUSED on that id = on screen (later statuses are unsolicited, requestId 0, and
  often omit `media`). Two earlier attempts failed on the hub: "a status naming our URL" (the receiver names the
  URL in its loading IDLE/BUFFERING statuses, including just before LOAD_FAILED) and "ignore the previous media
  session" (on a quick double press both LOADs go out before any status, so the outgoing picture's PAUSED — same
  doorbell URL — was taken for the new one and the timeout then declined to stop the real one).
- **Timer** armed on first shown, `runIn(secs, "imageTimeout", [data: …])`. The job's data carries url / session
  ids / restoreVol, so after a hub reboot (map wiped, job survives) `imageTimeout` rebuilds the entry. `initialize()`
  resets `armed` so the next MEDIA_STATUS re-arms after a preferences save (`updated()` → `unschedule()`).
  `seconds` rounds **up** (0.5 → 1; `intValue()` made it 0 = leave up forever).
- **`stopImage` matches the receiver + media session** the image was loaded on, not the `mediaContentId`
  attribute (blanked on any IDLE status). After an on-demand reconnect the mediaSessionId isn't known yet →
  falls back to the URL / blank attribute.
- **Volume.** A restore is only recorded when the call actually changes the volume (a no-op SET_VOLUME beeps).
  Restored at session end (`imageSessionEnded`: no apps / non-DMR app after shown, 1 s delay), 5 s after the
  timeout's STOP as a fallback, immediately on a LOAD_FAILED whose requestId matches the image's LOAD (`imageLoadFailed` — not LOAD_CANCELLED /
  INVALID_REQUEST, which a second showImage replacing a first still loading produces), 20 s after the LOAD if it
  never showed and nothing answered (`imageLoadWatchdog`; the Nest Hub sometimes stays silent for an unreachable
  host), and — when the queue is dropped before the image showed (offline / disconnect / initialize) — on the next
  RECEIVER_STATUS, only if the device still reports the image's own level (`imageVol`, `pendingRestore`), so a
  `setVolume` made in between isn't undone. Verified: failed load (matching requestId) → immediate restore;
  3 s image → STOP at 3 s, restore; warm double press → the second picture closes on time, restore.
- **Lost LOAD (`imageSendCheck`, 2026-11-22).** Seen once on the Nest Hub: `showImage` at 14:47:10, DMR launched, no LOAD, no warning, DMR idle until it exited 5 min later and the volume stayed at the image level. Likely cause (debug logs were off): a `parse()` overlapping the command wrote back an older `state`, losing `pendingActions`/`conn`. 6 s after `showImage`, if `loadSent` is unset, the check re-queues the LOAD once, then gives up and restores the volume. A normal image returns on its first line.
- **Announcement / track over an image** (`handOverImageVolume`): the image entry is dropped and its timer and
  restore cancelled. A `restore`/`resume` announcement takes over the image's original volume as its own restore
  target. An announcement with no volume of its own first puts the image's original volume back, so it isn't spoken
  at the image's level; a track does the same. An announcement *with* a volume still depends on its own restore,
  which can be lost when the DMR is already up (always true over an image) - see "Announcement restore lost when the
  DMR is warm" above.
- **Image over an announcement** (`takeOverAnnounceVolume`): `startMedia` ends the announcement without its restore,
  so the image takes over `state.ttsRestore.volume` as its own (even an untimed image with no volume).
- **Media errors are matched by requestId** (`ttsLoadReq`): while an announcement is active, an error for any other
  LOAD (the picture it replaced) is ignored instead of ending the announcement.
- **A timed image that never showed closes the cast session** (`stopFailedImage`, from the LOAD_FAILED, watchdog and
  never-sent paths), if it is still the session it was loaded on and nothing else is on screen. That also stops a
  camera answering after the watchdog from putting up a picture with no timer.

## Related findings (came up during TTS debugging)

- **Request-id race — FIXED.** `nextRequestId()` did a non-atomic `state.requestId` read-modify-write; the
  socket (`parse`) thread and the scheduled poll raced and handed two messages the same id (observed a `7038`
  collision). Now a per-device `AtomicInteger` in the `@Field reqId` map.
- **"Won't announce until you hit Initialize" — DIAGNOSED, not auto-fixed.** Cast receivers silently prune
  idle senders; TCP + heartbeat PONGs keep the socket *looking* alive, so the 35 s watchdog never fires and
  the `connect()` guard (bails if `isConnectedState()`) blocks self-recovery. Initialize is the only path that
  force-sets `state.conn = IDLE` + fresh handshake. The `ttsStartCheck` watchdog now *logs* this case but does
  not recover from it. A real fix: have the heartbeat periodically issue its own GET_STATUS (detect app-level
  death despite live PONGs), and/or reconnect+retry when an announcement LOAD never reaches PLAYING.
- **Blocking TLS connect on an unreachable device — MITIGATED.** `interfaces.rawSocket.connect(secureSocket:true)`
  is synchronous with **no connect-timeout option**; a device that drops SYNs (powered but flaky — the user's
  Nest Hub after a Google update; `ping` also fails) makes it block the calling thread for the full OS TCP
  timeout (**~130 s**). Symptom in logs: `method connect/refresh/playText … ran for 130,xxx ms` (warn), and —
  because the app polls children serially on one thread (`pollDevices: kids.each { it.refresh() }`) — a single
  stuck device stalls the whole poll (`pollDevices … ran for 524,010 ms` = several 130 s connects stacked in one
  cycle). Fix: the two **foreground** connect call sites now defer via `runInMillis(100,"connect")` instead of
  calling inline — `refresh()` (poll path) and `pump()`'s IDLE case (command path, e.g. `playText`). The connect
  still blocks ~130 s, but on a scheduler thread, so the app poll and user commands return immediately; queued
  TTS/media wait in `state.pendingActions` and drain when the socket lands (`pump()` re-runs on the transition).
  We **cannot** shorten the 130 s (no timeout knob) or revive a genuinely-unreachable device — the 300 s
  `markOffline` retry reconnects once it returns. `initialize()` is now a full reset (clears `playbackStatus`/
  `status`/`ttsActive`, not just `connectionStatus`) so it no longer leaves the confusing "idle but Playback
  Status still Offline" state the user reported.
- **Chime before media on cold start** — Google's Cast session-start earcon, played when the Default Media
  Receiver is *launched* fresh (Google tears the idle DMR down after a few minutes). The driver already avoids
  it when the DMR is warm (`ensureApp` reconnects instead of relaunching). Not suppressible via the standard
  protocol; keeping the DMR alive to avoid it has worse side effects. Expected behavior.

## Diagnostics (visible with debug logging on)

- `conn: X -> Y (why)` — every connection-state transition (`setConn`).
- `TTS: begin (conn=…, transport=…, mode=…)` — at the start of each announcement.
- `TTS: audio sent but speaker never started …` (warn) — `ttsStartCheck`, if a TTS LOAD never reaches PLAYING
  within 5 s (stale/dropped session).

## Conventions / gotchas (this driver)

- Cross-thread state (touched by both `parse()` on the socket thread and scheduled jobs) MUST live in
  `@Field static` maps keyed by `device.id`, never in `state` — `state` writes race. See `rxBuf` / `lastRx` /
  `reqId` / etc.
- `getClass()` is blocked in the Hubitat sandbox — use `instanceof`.
- A **computed method name** is blocked too: `log."${level}"(msg)` in `logAt`/`logAppAt` compiled for years but
  fails on current firmware with `Expression [MethodCallExpression] is not allowed` — and since that's a
  compile-time SecurityException, the *whole* app fails to load (reported at install, 2026-08-21). Now a
  `switch`; its levels must stay in sync with the `logTrace`/`logDebug`/… wrappers that call it.
- Hubitat `textToSpeech()` here is Amazon Polly (e.g. voice Salli) → MP3, ~22 kHz mono. SSML `<break>` is
  honored on this setup but is **not** guaranteed on every hub/TTS engine — hence lead-in defaults to off and
  is opt-in per device.
- This is a Hubitat driver: it only runs on a hub, can't be compiled/run locally. Local verification is
  limited to brace/paren balance and reading the diff; behavior must be confirmed on the user's hub.
- The user commits changes themselves — don't offer to commit.
