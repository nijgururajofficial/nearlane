# Nearlane

An Android to Mac companion app, like Phone Link for the Mac. It connects your phone to your Mac over your own Wi-Fi. No account, no cloud, no tracking.

[![Tests](https://github.com/nijgururajofficial/nearlane/actions/workflows/ci.yml/badge.svg)](https://github.com/nijgururajofficial/nearlane/actions/workflows/ci.yml) [![MIT license](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

![Nearlane on a Mac: the phone's battery, storage and tools in one window, and its screen in another](docs/images/nearlane.png)

The picture shows the Android emulator, not a real phone.

## What it does

- **Notifications:** see them on the Mac, reply and dismiss. You choose which apps show up.
- **Clipboard:** copy on the Mac, paste on the phone. Going the other way takes one tap.
- **Files and photos:** send files both ways, and drag recent photos straight from the phone.
- **Phone screen:** see it in a window, then click, scroll and type to operate the phone.
- **Phone camera:** see it live on the Mac.
- **Everyday things:** ring a lost phone, check its battery, and switch sound or Do Not Disturb.

**This is an early beta.** Nobody independent has reviewed its security yet. The [security model](docs/security.md) lists what is protected and what isn't.

## Install

You need:

- **A Mac with macOS 15.6 or later.** You build the app on it, and Apple's tools for that (with the macOS 26 SDK) need 15.6. The app itself is made for macOS 14 and later.
- **A phone with Android 10 or later.**
- **Both on the same Wi-Fi.** It works over IPv4 on a private network, not across the internet or through Tailscale. A phone pairs with one Mac.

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

This gets the newest code, which can be ahead of the released phone app. If the two don't match, both apps say so and name the one to update, or a new feature does nothing. Build both from the same code to avoid that.

macOS asks whether Nearlane may use your local network. Allow it, because that is how the two devices find each other.

### 2. On the phone

**There is no released phone app yet.** For now, [build the Android app](#build-the-android-app) and go on with step 3. Once there is a release:

1. On the phone, open [Releases](https://github.com/nijgururajofficial/nearlane/releases) and download `Nearlane.apk`.
2. Open the file. Android asks once whether your browser may install apps. Allow it, install Nearlane, then turn that permission off again.
3. Google Play Protect may say it doesn't know the app, because it isn't from the Play Store, and offer to scan it. Let it scan. If it warns that the app is harmful, don't install it, and [tell us](https://github.com/nijgururajofficial/nearlane/issues/new/choose).

### 3. Pair them

1. On the Mac, click **Pair a Phone**.
2. In Nearlane on the phone, tap **Scan Pairing Code** and scan it.
3. Check that both show the same six digits, then confirm on both.

### 4. Allow notifications

Nearlane shows which switch to turn on. Android 13 and later may show it in grey, or say **Restricted setting**, because the app came from a file. Then:

1. Open the phone's **App info** for Nearlane.
2. Tap the three dots at the top right, then **Allow restricted settings**.
3. Go back to Nearlane and turn the switch on.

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
- A paired Mac can reply to notifications, save files, see recent photos and more. Switch off what you don't want in Settings on the phone, under **What your Mac may do**.
- If you lose a device, unpair it on the other one.
- To check that a downloaded APK was built from this code, use the [GitHub command line tool](https://cli.github.com):

```bash
gh attestation verify Nearlane.apk --repo nijgururajofficial/nearlane
```

How it works underneath: the devices talk directly to each other over TLS 1.3, each accepts only the key it was paired with, and there are no servers. [Privacy](site/privacy.html) lists everything that is sent and kept. Found a security problem? [Report it privately](SECURITY.md).

## Update

Nearlane doesn't look for updates, because it connects to nothing but your own devices. To hear about them, choose **Watch > Custom > Releases** at the top of this page. Update both devices together.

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
| Android says "Restricted setting" | See [Allow notifications](#4-allow-notifications) |
| A feature does nothing on one side | Update both devices. Then check **What your Mac may do** in Settings on the phone |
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
- macOS 14 and 15.0 to 15.5, until there is a Mac app to download.
- IPv6, Tailscale, and one phone with several Macs.
- Going on with a half-sent file after either app was closed. After a dropped connection it does.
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
