# Architecture

```
macos/                     Swift package, no third-party dependencies
  Sources/NearlaneCore/      messages, framing, pairing, identity, trust store, TLS server
  Sources/NearlaneCamera/    what the app and the camera extension share
  Sources/NearlaneCameraExtension/  the phone as a webcam in other apps, only in signed builds
  Sources/Nearlane/          SwiftUI and AppKit app: menu bar popover, main window (pairing happens inside it), send window
  Sources/NearlaneTestHost/  headless Mac host for the interop test, never shipped
android/
  core/                      plain Kotlin: messages, framing, pairing, TLS client, reconnect loop
  app/                       Compose UI, foreground service, discovery, Keystore, QR scanner
protocol/                  PROTOCOL.md, messages.json, pairing-vectors.json
docs/                      this folder
site/                      landing page and privacy page, also packed into both apps
scripts/                   build and test commands
```

## Decisions

| Choice | Reason |
|---|---|
| macOS 14 minimum | Current SwiftUI window and menu bar APIs without workarounds |
| Android 10 (API 29) minimum | First release with TLS 1.3 in the platform |
| Mac listens, phone connects | Android suspends listeners. A phone that wakes or changes network knows it should reconnect |
| TLS 1.3 over TCP | Built into both platforms, so no custom encryption. Ordered delivery suits messages and files |
| JSON messages | Easy to read and extend. Bulk data will use binary frames |
| Hand-written types, shared test files | Two small sets of types are simpler than a code generator, and the shared files stop them drifting |
| `android/core` has no Android dependencies | The real phone code runs against the real Mac code in an ordinary test |
| ZXing for QR codes | Works without Google Play services and sends nothing anywhere |

## Mac

`HostServer` owns all network, pairing and trust state on one serial queue and publishes `HostSnapshot` values. `AppModel` copies them to the main thread for the UI. The Dock icon shows only while a window is open. `Shortcuts` registers the three system-wide keys, and `LoginItem` wraps macOS's own login item. While a phone is connected the app asks macOS not to slow its timers, which doesn't keep the Mac awake.

## Android

`LinkManager` owns trust, pairing and the connection, and publishes `LinkState`. `ConnectionService` runs it as a `connectedDevice` foreground service whenever a Mac is paired. Sockets are bound to the Wi-Fi or Ethernet network, so traffic does not leave over mobile data when the router has no internet. WorkManager is not used, because it cannot hold a live connection. `RetryAlarm` wakes the phone for the next attempt, `Discovery` looks for the Mac only while disconnected, `BackgroundHealth` spots battery limits, and `LinkText` holds the wording for every state. `Permits` (`android/core`) holds what the person lets the Mac do, and every relay asks it before acting.

## Notifications

1. `NotificationListener` (Android) turns a system notification into a `notification.posted` payload.
2. `NotificationRelay` (`android/core`) applies muting and sends it. On each new connection it sends everything still showing.
3. `NotificationLog` (`NearlaneCore`) decides between an alert, a quiet entry and history only, and keeps the history.
4. `PhoneNotifications` (Mac app) shows the native notification and sends dismissals, actions and replies back.

Steps 2 and 3 have no platform UI code, so the tests cover them. App icons are sent once each, by hash.

## Clipboard, links, status and ring

`ToolRelay` (`android/core`) and `HostServer` carry the messages. `ClipboardGate` exists on both sides and stops loops. On the Mac, `PhoneTools` holds the state and `ClipboardSync` checks the clipboard's change counter twice a second while a display is on, because macOS sends no event. On the phone, `PhoneStatus` reports battery changes as they happen, and signal and storage every 30 seconds, or every 5 minutes while its screen is off. `PhoneSound` reads and changes the sound mode and Do Not Disturb, which stock Android links together. `PhoneApps` lists the phone's apps for the Mac's app chooser. The phone keeps the choice.

## Wallpaper

`WallpaperRelay` (`android/core`) and `HostServer` carry a hash first and the picture only if the other side doesn't have it. `MacWallpaper` checks for a new wallpaper every 30 seconds while a phone is connected, because macOS sends no event. `PhoneWallpaper` listens for Android's wallpaper color changes and checks again whenever the app opens. macOS may report a still or older picture for video wallpapers, and Android gives only colors for live ones.

## Files and photos

`FileEngine` (`NearlaneCore`) and `FileRelay` (`android/core`) send one file at a time each way, in 256 KB chunks inside the normal connection, so other messages still get through. The receiver writes to a hidden or pending file, checks the size and SHA-256, and only then gives it a name nothing else uses. When the connection drops, both keep their place and go on by themselves after reconnecting, once the beginning proves to be the same. Both limit how many files arrive at once and how much space they may claim.

- Mac: `PhoneFiles` holds the list, the save folder and the photo grid. `PhotoDragSource` drags photos out as file promises, so the original is fetched only after the drop.
- Phone: `DownloadsStore` saves through MediaStore, `SharedFile` keeps a shared file open so a retry works after the share sheet closes, and `TransferNotices` shows progress and keeps the phone awake during a transfer.
- `PhonePhotos` lists pictures through MediaStore. The Mac asks for 60 at a time, then a small copy of each one it shows. Originals move only when someone saves or drags a photo.

## Camera and screen

One stream at a time, as H.264 over the same connection. Nothing is captured until someone agrees on the phone.

- `VideoRelay` (`android/core`) sends the pictures and drops them when the Mac falls behind, so delay stays short.
- `PhoneVideo` (phone) holds what was asked for, `VideoActivity` asks the question, and `VideoService` captures as a `camera` or `mediaProjection` foreground service. Android allows those only when started from the screen. `CameraCapture` uses CameraX and `ScreenCapture` uses MediaProjection. Both draw straight into the encoder.
- `VideoAssembler` and `H264Reader` (`NearlaneCore`) rebuild the pictures. `PhoneVideo` (Mac) holds the state, and `VideoScreen` decodes and draws away from the main thread.
- The camera's picture is sent as the sensor sees it, with the number of quarter turns. The Mac turns it upright.

### Operating the mirrored screen

- `OperableView` (Mac) catches the mouse and keyboard over the picture, and `PhoneOperator` turns them into `video.touch`, `video.type` and `video.key`. Scrolling becomes a finger that starts at the pointer, so apps on the phone need nothing special. Text goes through macOS's own input system, so accents and languages typed in steps work.
- `PhoneControl` (phone) is an accessibility service, the only way Android lets an app tap for someone. `PhoneVideo` passes things on only while the screen is live. A touch is one long gesture sent in pieces, and moves that arrive while Android is busy are merged, so the finger never lags behind.
- From Android 13 it types straight into the field in use. Deleting and the left and right arrows take the same route, because a key press can overtake typed letters. Before Android 13 it replaces the field's whole text, so it can't type passwords. Enter in one-line fields needs Android 11.

### As a webcam in other apps

- `NearlaneCameraExtension` is a camera extension that macOS runs in its own process and offers to other apps as "Nearlane Phone Camera", always 1920x1080. `CameraProvider` (`NearlaneCamera`) has two streams: the camera that other apps read, and an input that only Nearlane may write to.
- `WebcamOutput` (Mac app) decodes the phone's pictures, turns them upright, adds black at the sides and puts them in that input with `PhoneWebcamFeed`. It is on only while the phone's camera is showing, so the mirrored screen can never reach a call. Without pictures, the camera shows how to start it.
- macOS runs the extension only from a signed app, so it is left out of other builds and its settings are hidden. See [Signing](signing.md).

## Not built

- Sound with the camera or screen. Pinching, or anything else that takes two fingers, on the mirrored screen.
- Resuming a file from the middle, and sending folders. SMS, calls and an internet relay are out of scope.
