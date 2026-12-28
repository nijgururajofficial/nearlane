# Nearlane protocol, version 1

The Mac listens. The phone connects. Everything runs over one mutually authenticated TLS 1.3 connection on TCP.

[`messages.json`](messages.json) lists every message with an example. [`pairing-vectors.json`](pairing-vectors.json) has known answers for the pairing maths, produced by a separate Python implementation. The Swift and Kotlin test suites both check themselves against these files, so a type added on one side only fails a test.

## Discovery

- Bonjour type `_nearlane._tcp`, instance `Nearlane-<tag>`, TXT `v=1` and `id=<tag>`.
- `<tag>` is the first 8 bytes of the Mac's key fingerprint in hex. The Mac's name is not advertised.
- Discovery only supplies addresses. It never decides trust.
- The phone tries the last address that worked first, then the discovered one and the others. A new attempt starts every 0.4 seconds until one completes the handshake with the pinned key, so an address that leads nowhere doesn't hold up the rest.
- Anyone can announce anything. The phone keeps at most 8 announced addresses, forgets one when its announcement ends, and lets announcements cut a wait short at most 3 times in 10 minutes.
- Only private and link-local IPv4 addresses are advertised, put in the QR code or tried. The Mac closes connections from anywhere else.

## TLS

- TLS 1.3 only, ALPN `nearlane/1`, no tickets or resumption. Both sides close a connection that didn't agree on that ALPN.
- Both sides present a self-signed P-256 certificate. Names, dates and issuers are ignored.
- A device's fingerprint is SHA-256 of its DER SubjectPublicKeyInfo.
- The phone aborts the handshake unless the Mac's fingerprint matches the pin (or the QR code, while pairing).
- The Mac completes the handshake with any P-256 client key, then decides after `hello`. An unknown key can only pair or be told `not_paired`.

## Frames

| Bytes | Field |
|---|---|
| 4 | Length of kind plus body, unsigned big-endian, 1 to 1,048,576 |
| 1 | Kind: `1` JSON message, `2` file chunk, `3` video (phone → Mac only) |
| n | Body |

A bad length or unknown kind closes the connection.

Anyone on the network can connect, so before a session the Mac accepts only frames up to 64 KiB, and at most 8 of them.

## Envelope

```json
{"v": 1, "id": "unique id", "type": "echo", "re": "id being answered", "payload": {}}
```

`re` is present only on replies. Receivers ignore unknown fields and answer unknown types with `error` / `unsupported_type`. After `hello.ack`, `v` is the version agreed there, and anything else closes the connection. A reply counts only if it comes from the device that was asked and has a type that answers the question. Timestamps are Unix milliseconds. Binary values are base64url without padding.

## Versioning

The phone's `hello` carries `minVersion` and `maxVersion`. The Mac picks the highest version both support and returns it in `hello.ack`, or answers `incompatible_version`. New message types and new optional fields do not need a new version. Changing or removing anything does.

## Messages

| Type | Direction | Status | Payload |
|---|---|---|---|
| `hello` | phone → Mac | implemented | `minVersion`, `maxVersion`, `name`, `platform`, `appVersion`, `intent` |
| `hello.ack` | Mac → phone | implemented | `version`, `name`, `platform`, `appVersion` |
| `error` | both | implemented | `code`, `message`, and with `incompatible_version` the sender's `minVersion` and `maxVersion` |
| `ping` | both | implemented | empty |
| `bye` | Mac → phone | implemented | `reason`: `sleep` or `quit`. Sent just before the Mac closes the connection |
| `pong` | both | implemented | empty |
| `echo` | both | implemented | `text`, `sentAt` |
| `echo.reply` | both | implemented | `text`, `sentAt` |
| `pair.request` | phone → Mac | implemented | `nonce`, `proof` |
| `pair.challenge` | Mac → phone | implemented | `nonce`, `proof` |
| `pair.confirm` | both | implemented | empty |
| `pair.reject` | both | implemented | `reason` |
| `unpair` | both | implemented | empty |
| `unpair.ack` | both | implemented | empty |
| `notification.state` | phone → Mac | implemented | `access`, `active`, `muted` |
| `notification.posted` | phone → Mac | implemented | `key`, `app`, `packageName`, `title`, `text`, `postedAt`, `silent`, `icon`, `actions` |
| `notification.removed` | phone → Mac | implemented | `key` |
| `notification.dismiss` | Mac → phone | implemented | `key` |
| `notification.action` | Mac → phone | implemented | `key`, `action`, `text` |
| `notification.result` | phone → Mac | implemented | `status` |
| `notification.mute` | Mac → phone | implemented | `packageName`, `muted` |
| `apps.list` | Mac → phone | implemented | empty |
| `apps.list.result` | phone → Mac | implemented | `apps`: list of `packageName`, `app`, `icon` |
| `apps.mute` | Mac → phone | implemented | `packageNames`, `muted` |
| `icon.get` | Mac → phone | implemented | `hash` |
| `icon.data` | phone → Mac | implemented | `hash`, `png` |
| `clipboard.push` | both | implemented | `text`, `origin`, `hash`, `asked` |
| `clipboard.result` | both | implemented | `status` |
| `share.text` | both | implemented | `text` |
| `share.ack` | both | implemented | empty |
| `device.status` | phone → Mac | implemented | `batteryPercent`, `idle` (the screen is off), `charging`, `pluggedIn`, `model`, `osVersion`, `network`, `signalDbm`, `storageFreeBytes`, `storageTotalBytes`, `bluetooth`, `mobile`, `carrier`, `mobileBars`, `blocked` |
| `sound.state` | phone → Mac | implemented | `mode`, `doNotDisturb`, `canChange` |
| `sound.set` | Mac → phone | implemented | `mode`, `doNotDisturb` |
| `ring.start` | Mac → phone | implemented | empty |
| `ring.stop` | Mac → phone | implemented | empty |
| `ring.state` | phone → Mac | implemented | `ringing` |
| `wallpaper.state` | both | implemented | `hash`, `colors` |
| `wallpaper.get` | both | implemented | `hash` |
| `wallpaper.data` | both | implemented | `hash`, `jpeg` |
| `file.offer` | both | implemented | `transferId`, `name`, `size`, `mimeType`, `resume` |
| `file.accept` | both | implemented | `transferId`, `offset`, `sha256` |
| `file.reject` | both | implemented | `transferId`, `reason` |
| `file.complete` | both | implemented | `transferId`, `sha256` |
| `file.result` | both | implemented | `transferId`, `status` |
| `file.cancel` | both | implemented | `transferId`, `reason` |
| `file.retry` | both | implemented | `transferId` |
| `photos.list` | Mac → phone | implemented | `limit`, `offset` |
| `photos.list.result` | phone → Mac | implemented | `access`, `photos` |
| `photos.image` | Mac → phone | implemented | `id`, `maxPixels` |
| `photos.image.data` | phone → Mac | implemented | `id`, `jpeg` |
| `photos.get` | Mac → phone | implemented | `id`, `transferId` |
| `photos.changed` | phone → Mac | implemented | empty |
| `video.offer` | phone → Mac | implemented | `source` |
| `video.start` | Mac → phone | implemented | `source`, `facing` |
| `video.state` | phone → Mac | implemented | `source`, `state`, `reason`, `facing` |
| `video.stop` | Mac → phone | implemented | empty |
| `video.keyframe` | Mac → phone | implemented | empty |
| `video.ack` | Mac → phone | implemented | `frame` |

Error codes: `not_paired`, `incompatible_version`, `pairing_unavailable`, `bad_proof`, `unexpected_message`, `unsupported_type`, `bad_request`, `not_allowed` (switched off on the phone), `busy`.

## Session

1. Phone sends `hello` with intent `session`. Mac answers `hello.ack`, or `error` / `not_paired`.
2. Both sides send `ping` every 15 seconds. A side that hears nothing for 40 seconds closes. After a `device.status` with `idle` true this is 60 and 150 seconds on both sides, until one with `idle` false.
3. A second session from the same phone replaces the first.

## Pairing

QR code: `nearlane://pair?v=1&fp=<Mac fingerprint>&s=<16-byte secret>&n=<name>&h=<IPv4,…>&p=<port>`

```
phone                                          Mac
  | TLS, phone checks fp from the QR            |
  | hello {intent: pair} ---------------------> |
  | <---------------------------- hello.ack     |
  | pair.request {nonce P, phoneProof} -------> |  secret is now used up
  | <-------- pair.challenge {nonce M, macProof}|
  |        both show the same 6-digit code      |
  | pair.confirm (person taps Codes Match) ---> |
  |                  (person clicks Codes Match)|  Mac saves the pin
  | <---------------------------- pair.confirm  |
  | phone saves the pin, reconnects as session  |
```

With `K` the QR secret, `MF` and `PF` the 32-byte Mac and phone fingerprints:

```
phoneProof = HMAC-SHA256(K, "nearlane/1 phone" 00 MF PF P)
macProof   = HMAC-SHA256(K, "nearlane/1 mac"   00 MF PF P M)
code       = first 4 bytes of HMAC-SHA256(K, "nearlane/1 code" 00 MF PF P M), big-endian, mod 1,000,000
```

`pair.reject` ends pairing from either side.

## Unpairing

The side that unpairs deletes its pin first, then tells the other.

- **From the Mac, phone connected:** Mac sends `unpair`, phone deletes its pin and sends `unpair.ack`.
- **From the Mac, phone away:** the phone gets `not_paired` on its next connection and deletes its pin.
- **From the phone:** the phone keeps a note that it owes the Mac an `unpair`, connects, sends it, and clears the note on `unpair.ack` or `not_paired`. The note survives restarts.

## Notifications

- **On connect:** the phone sends `notification.state`, then a `notification.posted` for each notification it is currently showing. `active` lists the keys still on the phone, and the Mac withdraws anything else. `access` is false when Android notification access is off. The phone sends the state again whenever access or muting changes.
- **Repeats:** a posted key the Mac already knows is an update. The Mac ignores one it has already seen with the same text. It adds anything older than 2 minutes to its history without alerting.
- **`silent`:** the phone would not make a sound for it. The Mac doesn't either.
- **`icon`:** SHA-256 of the app's PNG icon. The Mac asks for icons it doesn't have with `icon.get` and checks the hash of what comes back. An unknown hash gets an empty `png`.
- **Actions:** `id` is opaque and only valid for the latest version of that notification. An action with `reply` true takes `text`. The phone answers `notification.result` with `done`, `gone` (notification or action no longer there) or `failed`, or with `error` / `not_allowed`.
- **Muting:** the phone owns the list and never sends a muted app's notifications. `notification.mute` asks it to change the list. The phone answers with a new `notification.state`.
- **Choosing apps:** the Mac sends `apps.list` when someone opens the app list, and the phone answers with the apps that have a home screen icon plus any it has muted. `icon` works as above and may be missing. `apps.mute` changes several apps at once and is answered like `notification.mute`. New apps start unmuted.

## Clipboard

- `origin` is the fingerprint of the device where the text was copied. `hash` is the SHA-256 of its UTF-8 bytes.
- Each side remembers the hash it last applied, or sent and got `done` for. It never sends that one again automatically, and never applies it twice. It ignores its own `origin` and any hash that doesn't match. That is what stops loops: applying a clip changes the clipboard, but the change has a known hash.
- The Mac never passes one phone's clip to another.
- `asked` is true when someone chose to send this text. The receiver then applies it even if it is the same as last time.
- `clipboard.result` is `done`, `paused` when the receiver has paused syncing, or `refused`. Refused are text over 128 KiB, an `origin` that isn't the sender's own, and more than 20 clips in 10 seconds.

## Links and text

`share.text` carries what someone chose to send. The receiver finds the first `http` or `https` address in it and offers to open that. Nothing opens by itself. `share.ack` means the other device has it.

## Device status

Sent on connect and whenever something changes. `signalDbm` is Wi-Fi strength, left out when unknown. `pluggedIn` without `charging` means the phone is holding its charge. Storage is rounded to 100 MB so it doesn't cause constant updates.

`bluetooth` is whether it is switched on. `mobile` is `on`, `airplane` (switched off by airplane mode) or `none` (no SIM or no mobile hardware). `carrier` is the network's name and `mobileBars` its strength from 0 to 4. Each is left out when unknown, and phones running older versions send none of them.

`blocked` lists what someone has switched off for the Mac under "What your Mac may do": `notification_actions`, `files`, `photos`, `photo_originals`, `text`, `ring` or `sound`. The Mac uses it only to explain. The phone itself refuses: `error` / `not_allowed` in answer to a request, `file.reject` / `not_allowed` for a file, and `file.cancel` / `not_allowed` for `photos.get`.

## Sound

The phone sends `sound.state` on connect and whenever it changes. `mode` is `sound`, `vibrate` or `silent`. `canChange` is false when Android won't let Nearlane change these, which is the case without notification access. `sound.set` carries `mode`, `doNotDisturb` or both, and leaves out what should stay as it is. The phone answers with a `sound.state` holding what is true afterwards, which may differ from what was asked.

## Ring

The phone answers `ring.start` and `ring.stop` with `ring.state`, and sends `ring.state` again if ringing ends there. It stops by itself after 60 seconds. `ringing` false in answer to `ring.start` means it could not play the sound.

## Wallpaper

- Each side sends `wallpaper.state` on connect and whenever its wallpaper changes. `hash` is the SHA-256 of a JPEG made for the other device, and is left out when there is no picture to share. `colors` has up to three `#RRGGBB` values to draw meanwhile, or instead. Neither means the other side should stop showing one.
- The receiver asks for a picture it doesn't have with `wallpaper.get` and checks the hash of what comes back. An unknown hash gets an empty `jpeg`.
- The JPEG is scaled down, has no metadata and is at most 600 KiB, so it fits in one frame.

## Files

Either side can send. The sender goes one file at a time, and the file crosses the same connection as everything else.

```
sender                                              receiver
  | file.offer {transferId, name, size, ...} --------> |  makes a temporary file
  | <------------------- file.accept or file.reject    |
  | binary chunks -----------------------------------> |
  | file.complete {transferId, sha256} --------------> |  checks size and SHA-256, then names the file
  | <------------------------------- file.result       |
```

- **Chunk body:** 16 bytes of `transferId` (a UUID), 8 bytes of offset, unsigned big-endian, then up to 256 KiB of data. Chunks arrive in order. A receiver ignores chunks for a transfer it is not receiving, because some are still on their way after a cancel. A wrong offset, or more data than was offered, ends the transfer.
- **`file.result`** is `saved`, `checksum_mismatch` or `save_failed`. The sender shows a file as sent only after `saved`.
- **`file.cancel`** works from either side at any time. The receiver deletes what it has.
- **Reasons** in `file.reject` and `file.cancel`: `cancelled`, `no_space`, `save_failed`, `unreadable`, `gone`, `bad_request`, `too_large` (over 1 TiB), `busy`, `stalled`, `not_allowed`.
- **Limits:** a receiver takes at most 3 files at a time from one device and answers `busy` to more. Space promised to one file doesn't count as free for the next. It cancels with `stalled` after 60 seconds without data.
- **Retry** uses the same `transferId`. The sender just offers again. A receiver that cancelled answers `cancelled` until someone there asks for the file again. A receiver asks for that with `file.retry`, and gets `file.cancel` / `gone` if the sender no longer has the file.
- **Dropped connection:** the receiver keeps what it has for 30 minutes, in memory of this run only. When the devices reconnect, the sender offers the same `transferId` again by itself.
- **Going on from the middle:** an offer with `resume` true may be accepted with `offset`, how many bytes the receiver has, and `sha256`, their checksum. If the sender's file still begins with exactly that, chunks go on from `offset`. If not, they start at 0 and the receiver begins again. The checksum in `file.complete` always covers the whole file.
- **Names** are only suggestions. The receiver strips paths and control characters and never overwrites an existing file.

## Photos

- `photos.list.result` has the newest photos first. `access` is `all`, `limited` (the person chose some photos) or `none`.
- `photos.image` asks for a JPEG no larger than `maxPixels` on its longest side: small for the grid, larger for a preview. The phone limits it to 700 KiB so it fits in a frame. `jpeg` is empty when the photo is gone or can't be read.
- `photos.get` asks for the original. The phone answers with a `file.offer` using the given `transferId`, or `file.cancel` / `gone`. The Mac asks for two at a time, and the wait for each offer starts again whenever data arrives, so a long queue doesn't time out.
- The phone makes the newest requested picture first. It keeps at most 64 requests for pictures waiting, and answers one more with an empty `jpeg`.
- The phone sends `photos.changed` when its photos or access change, and the Mac lists them again.

## Camera and screen

```
Mac                                              phone
  | <----------------- video.offer {source}        |  only when someone starts it on the phone
  | video.start {source, facing} ----------------> |  asks the person holding the phone
  | <----------------- video.state waiting         |
  | <----------------- video.state live            |  after they agree
  | <----------------- video frames                |
  | video.ack {frame} ---------------------------> |
  | video.stop ----------------------------------> |
  | <----------------- video.state ended           |
```

- `source` is `camera` or `screen`. `facing` is `back` or `front`, for the camera only. There is one stream at a time, and a new `video.start` replaces it. Asking for the other `facing` while the camera is live needs no new consent.
- **The phone always asks first.** A `video.start` on its own never turns on the camera or captures the screen.
- **`state`** is `waiting` (for the person), `live` or `ended`. `reason` comes with `ended`: `declined`, `no_permission`, `no_answer` (nobody responded for 60 seconds), `stopped` or `failed`.
- **Frames only go to a Mac that sent `video.start`**, so an older one never meets the unknown kind. The Mac ignores frames it didn't ask for. A dropped connection ends the stream.
- **Frame body:** 1 byte of flags, 1 byte with the clockwise quarter turns needed to show the picture upright, 4 bytes of frame number, unsigned big-endian, then up to 256 KiB of H.264 in Annex B format. Flag `1` marks a keyframe, which includes its parameter sets. Flag `2` means more of the same frame follows in the next video frame.
- **Falling behind:** the Mac sends `video.ack` with the latest number after every 4 frames. With 24 frames unanswered the phone drops frames instead of queueing them, lowers the bitrate, and goes on from a new keyframe. Old video is worth nothing, so delay stays short on a weak network.
- `video.keyframe` asks for a keyframe, for a Mac that can't decode what it has.
- There is no sound.

**Operating the phone.** While `screen` is live, `video.state` has `control`: true when the person has allowed it on the phone. The phone sends `video.state live` again when that changes, and the pictures go on. A phone that leaves `control` out can't do it, so the Mac sends it none of these:

- `video.touch` is one finger: `phase` is `down`, `move` or `up`, and `x` and `y` go from 0 to 1 across the upright picture, from its top left. The Mac turns scrolling into the same thing.
- `video.type` puts `text` into the field in use.
- `video.key` presses `back`, `home`, `recents`, `enter`, `tab`, `delete`, `forward_delete`, `left`, `right`, `up`, `down` or `select_all`.

The phone ignores all three unless its screen is live on that Mac and control is allowed. None of them has an answer, because the picture shows what happened. If the stream ends with the finger down, the phone lifts it.
