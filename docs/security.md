# Security model

## Trust

Each device makes one P-256 key and keeps it. Trust is a list of the other device's key fingerprints and nothing else. Names, addresses and Bonjour records are never used to decide trust.

| | Private key | Pinned peers |
|---|---|---|
| Mac | Keychain, this device only, not synced to iCloud | Keychain |
| Android | Android Keystore, cannot be exported | App-private storage, excluded from backup |

## Encryption

All traffic after the TCP handshake is TLS 1.3 with both sides authenticated. Session keys are fresh for each connection, so a stolen device key does not reveal past recordings.

## What pairing protects against

| Attack | Defence |
|---|---|
| Someone on the Wi-Fi poses as the Mac | The QR code carries the Mac's fingerprint. The phone refuses any other key |
| Someone on the Wi-Fi tries to pair | Needs the 128-bit secret from the QR code |
| Someone photographs the QR code and pairs first | The secret works once. The Mac shows their phone's name and a code your phone doesn't have, and nothing is saved until you confirm |
| Replaying an old pairing | New secret and new nonces every time |
| A forged "you are unpaired" message | Only accepted inside TLS from the pinned key |
| Flooding the Mac with connections or messages | At most 16 connections without a session, each closed after 10 seconds without a `hello`. Before a session, small messages only and few of them |
| Reaching the Mac from outside | It accepts connections only from private and link-local addresses, and the phone pairs with and connects to nothing else |
| False announcements on the Wi-Fi | They can't be trusted as the Mac. The phone keeps only a few, tries the saved address first, and limits how often they wake it |

## Notifications

- They go only from the phone to the paired Mac, inside the same encrypted connection. Nothing is queued while disconnected.
- A muted app's notifications are dropped on the phone. Its list of muted apps is the only notification data either app saves.
- Opening Choose Apps on the Mac asks the phone for the names and icons of its apps. The Mac keeps them in memory only.
- A paired Mac can change the phone's sound mode and Do Not Disturb while notification access is on.
- The Mac keeps the last 200 in memory and forgets them when it quits. macOS keeps its own copy of what is in Notification Center. Nearlane clears that when it next starts.
- Text is never logged, in any build. The message types print as "content hidden", and tests check it. See Debug log below.
- While the Mac is locked, only the app's name is shown. This is on by default. Notifications already in Notification Center are rewritten when the Mac locks. Text can also be hidden in the history. Privacy mode hides it everywhere, all the time, and rewrites what is already in Notification Center.
- "Use notification buttons" on the phone decides whether the Mac may reply and press buttons.
- The phone skips work profile apps, ongoing notifications and ones marked as local only. It never offers actions that need the phone unlocked. Android 15 and later may hide the text of notifications holding one-time codes.

## What the Mac may do

A paired Mac may do everything below unless you switch it off on the phone, in Settings under "What your Mac may do": use notification buttons, save files, see recent photos, copy original photos, send text, ring, and change the sound mode. They are all on after pairing. The phone enforces each one itself, whatever the Mac asks for.

## Clipboard and links

- Copies marked as concealed, transient or automatic by password managers are never sent, and neither are clips Android marks as sensitive. A password copied from an app that doesn't mark it looks like any other text and will be sent.
- Clipboard text and shared links are not logged or saved. Clipboard sync can be paused on either device.
- Only `http` and `https` links can be opened, and only when someone clicks Open.

## Wallpaper

- Each device sends a scaled-down copy of its wallpaper, without photo metadata, only to paired devices. Either side can turn its own off in Settings.
- A picture you choose on the phone instead is kept as a small copy in the app's private storage until you stop using it.
- The received copy is kept in memory only, never saved or logged, and forgotten on unpairing.
- "All files access" on Android is broad: a compromised Nearlane could read any shared file on the phone. It is off unless you turn it on, and everything else works without it.

## Files and photos

- They go straight between the paired devices over the same encrypted connection. Nothing is uploaded anywhere.
- A paired device can put files in the other's save folder without asking each time, as pairing is the permission. It can't choose the folder or replace a file: names are reduced to a plain file name, and a taken name gets a number.
- One device can have at most 3 files on their way at once, none over 1 TiB, and they can't together promise more than the free space. There is no question before a very large file.
- A file appears under its name only after its size and SHA-256 match. If the connection drops, the unfinished part is kept hidden for up to 30 minutes so the transfer can go on, then deleted.
- On the Mac, received files can be read only by your own user account.
- macOS treats a received file like a download, so it checks an app or script before it first opens. If Nearlane can't mark a file that way, it says so next to it.
- The Mac sees photos only after you allow them on the phone. File names are never logged, and the transfer list is kept in memory only.

## Camera and screen

- A paired Mac can only ask. The camera starts after a tap on the phone, and the screen after Android's own question, every time. An unanswered request ends after 60 seconds.
- Android shows its camera or screen capture indicator throughout, and Nearlane shows a notification with a Stop button. Closing the window on the Mac, stopping on either side or losing the connection ends it.
- While the camera is on, the Mac can switch between the front and back camera without asking again.
- The Mac can operate the phone only if someone turned on “Nearlane control” in Android's accessibility settings, and only while the mirrored screen is live. Whoever uses the Mac can then do most of what the phone's holder can, including in other apps and in answer to Android's own questions. It can't unlock the phone: mirroring ends when the phone locks. Turn Off Control in the app takes the permission away.
- What is typed goes over the encrypted connection and is not logged. From Android 13 the service can't read the screen, only the text around the cursor. Before that it can, because typing there needs it, and it looks only at the field in use.
- If you turn on the phone as a webcam, any Mac app that you allow to use cameras can see the phone's camera while it is showing in Nearlane. It never gets the mirrored screen. The extension accepts pictures only from an app that identifies itself as Nearlane, runs in Apple's sandbox and has no network access.
- Mirroring shows everything on the screen, including notifications and what is typed. Apps that forbid screenshots appear black.
- The pictures use the same encrypted connection. They are shown and dropped, and neither device saves them.

## Debug log

- Each app keeps a small log of its own: `~/Library/Logs/Nearlane/events.log` on the Mac, private storage on the phone. It leaves the device only when someone exports it.
- It is redacted by construction, not by filtering. `EventLog` accepts only event names written in the source, numbers, yes or no, and fixed codes. There is no way to pass it a string from a message, a file name, a device name or an address.
- Tests send known text, links and files through both apps and search the exported logs for them.
- The export starts with the app and system version and which permissions are on. The phone's also names its model.

## Known limits

- Anyone on the network can see that a Nearlane Mac is present. Its Bonjour tag is stable, so it can be recognised on another network.
- Software running as you on either device is outside this model. It may be able to use the stored keys.
- Unpairing revokes a device. There is no key rotation yet, and the Mac's key is an ordinary Keychain item, not one in the Secure Enclave.
- Only IPv4 on the same private network works. IPv6, and networks such as Tailscale that use other addresses, don't. A phone pairs with one Mac at a time.
- The Mac app is not sandboxed, and not signed with an Apple certificate or notarised. That is why people build it on their own Mac instead of downloading it.
- Nobody independent has reviewed this design.

## Development builds

Debug Mac builds read `NEARLANE_STATE_DIR` and keep keys in plain files there. `NEARLANE_PASTEBOARD` names a private clipboard for testing. Release builds do not contain that code.
