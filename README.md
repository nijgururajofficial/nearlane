# Nearlane

Connects your Android phone to your Mac over your own Wi-Fi. No account, no cloud, no tracking.

![Nearlane on a Mac: the phone's battery, storage and tools in one window, and its screen in another](docs/images/nearlane.png)

## What it does

- **Notifications:** see them on the Mac, reply and dismiss. You choose which apps show up.
- **Clipboard:** copy on the Mac, paste on the phone. Going the other way takes one tap.
- **Files and photos:** send files both ways, and drag recent photos straight from the phone.
- **Phone screen:** see it in a window, then click, scroll and type to operate the phone.
- **Phone camera:** see it live on the Mac.
- **Everyday things:** ring a lost phone, check its battery, and switch sound or Do Not Disturb.

**This is an early beta.** Nobody independent has reviewed its security yet. The [security model](docs/security.md) lists what is protected and what isn't.

## Install

You need a Mac with macOS 15.6 or later and a phone with Android 10 or later, both on the same Wi-Fi.

### 1. On the Mac

The Mac app is built on your own Mac, because it isn't signed with an Apple certificate yet. That way it works without turning off any of macOS's protections. It takes a few minutes and about 2 GB of free space, most of it for Apple's tools.

Install Apple's command line tools, if you don't have them. Skip this if it says they are already installed.

```bash
xcode-select --install
```

Get Nearlane:

```bash
git clone https://github.com/nijgururajofficial/nearlane.git
```

```bash
cd nearlane
```

Build it, put it in Applications and open it:

```bash
scripts/install-mac.sh
```

macOS asks whether Nearlane may use your local network. Allow it, because that is how the two devices find each other.

### 2. On the phone

1. On the phone, open the [latest release](https://github.com/nijgururajofficial/nearlane/releases/latest) and download `Nearlane.apk`.
2. Open the file. Android asks once whether your browser may install apps. Allow it, install Nearlane, then turn that permission off again.

If there is no release yet, [build the Android app](#build-the-android-app) instead.

### 3. Pair them

1. On the Mac, click **Pair a Phone**.
2. In Nearlane on the phone, tap **Scan Pairing Code** and scan it.
3. Check that both show the same six digits, then confirm on both.

You can skip any permission Nearlane asks for, and everything that doesn't need it still works. [Permissions](docs/permissions.md) explains each one.

## Operate the phone from the Mac

1. On the Mac, choose **Phone > Mirror Phone Screen** and agree on the phone.
2. On the phone, under **Show on your Mac**, tap **Allow Control** and follow the steps to turn on **Nearlane control**.

| On the Mac | On the phone |
|---|---|
| Click, or hold | Tap, or press and hold |
| Drag or scroll | Swipe or scroll |
| Type or paste | Text goes into the selected field |
| Esc | Back |

Android warns that such an app can see and control the whole screen. Turn this on only if you trust everyone who uses your Mac: while the screen is mirrored, they can do most of what you can do on the phone. **Turn Off Control** takes the permission away.

## Stay safe

- Get Nearlane only from this repository.
- Pair only your own devices, and compare the six digits every time.
- If you lose a device, unpair it on the other one.
- To check that a downloaded APK was built from this code, use the [GitHub command line tool](https://cli.github.com):

```bash
gh attestation verify Nearlane.apk --repo nijgururajofficial/nearlane
```

How it works underneath: the devices talk directly to each other over TLS 1.3, each accepts only the key it was paired with, and there are no servers. [Privacy](site/privacy.html) lists everything that is sent and kept. Found a security problem? [Report it privately](SECURITY.md).

## Update

On the Mac, in the `nearlane` folder:

```bash
git pull && scripts/install-mac.sh
```

macOS may ask for your login password so the new version can read its own key in your Keychain. Choose **Always Allow**.

On the phone, download and open the new APK. Your pairing and settings stay.

## Uninstall

Unpair first, in Settings in either app. Then uninstall Nearlane on the phone, quit it on the Mac and move it from Applications to the Trash.

To remove what is left on the Mac, delete `~/Library/Logs/Nearlane`, and delete the entries starting with "Nearlane" in Keychain Access.

## When something doesn't work

| Problem | Try this |
|---|---|
| The Mac app doesn't build | Install the updates for macOS and "Command Line Tools" in System Settings, General, Software Update, then try again |
| They don't connect | Use the same Wi-Fi, not a guest network. Turn off a VPN on the phone. On the Mac, check System Settings, Privacy & Security, Local Network |
| Android says "Restricted setting" | Open the phone's App Info for Nearlane, tap the three dots, then **Allow restricted settings** |
| The phone keeps disconnecting | Open Nearlane on the phone and follow the steps under **Runs in the background** |
| Clicks in the mirrored screen do nothing | Turn on **Allow Control** on the phone |
| An app is black in the mirrored screen | That app forbids screenshots. Nearlane can't change that |

[Pairing and reconnecting](docs/pairing.md) covers more. If you're still stuck, [open an issue](https://github.com/nijgururajofficial/nearlane/issues/new/choose).

## Build the Android app

This needs a Mac with [Homebrew](https://brew.sh), JDK 21 and the Android SDK. The simplest way to get the SDK is to install [Android Studio](https://developer.android.com/studio) and open it once.

```bash
brew install openjdk@21
```

Turn on USB debugging in the phone's Developer options and plug it in. This builds the app and installs it:

```bash
scripts/install-android.sh
```

An app you build yourself has a different key from the released one. To switch between them you have to uninstall Nearlane on the phone and pair again.

## What isn't there yet

- A signed Mac app you can just download, and the phone's camera as a webcam in apps like Zoom. Both wait on an Apple certificate: see [Signing](docs/signing.md).
- Sound with the camera or the mirrored screen, and pinching with two fingers.
- macOS 14 and 15.0 to 15.5. The app is made to run there, but Apple's tools for building it need a newer macOS.
- Tests on many phones. The battery steps for Xiaomi, OnePlus, Oppo and Vivo come from published guides.

## For developers

| Folder | What is in it |
|---|---|
| [`macos/`](macos) | The Mac app, in Swift and SwiftUI |
| [`android/`](android) | The Android app, in Kotlin and Jetpack Compose. `core` holds the connection code, `app` the rest |
| [`protocol/`](protocol) | How the two talk, with the test data both sides share |
| [`scripts/`](scripts) | Building, installing and testing |
| [`docs/`](docs) | [Architecture](docs/architecture.md), [pairing](docs/pairing.md), [security](docs/security.md), [permissions](docs/permissions.md), [signing](docs/signing.md), [releasing](docs/releasing.md) |
| [`site/`](site) | The website. Both apps include its privacy page |

[Contributing](CONTRIBUTING.md) explains how to build, test and send a change.

## License

[MIT](LICENSE). The Android app includes [third-party software](THIRD_PARTY_NOTICES.md).
