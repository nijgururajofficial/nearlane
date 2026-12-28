# Permissions

## Mac

| Permission | Why |
|---|---|
| Local network | Lets phones find and reach this Mac. macOS asks the first time |
| Notifications | Shows the phone's notifications. macOS asks after the first pairing. If it is off, Nearlane says how to turn it on |
| Paste from Other Apps (macOS 15.4+) | Reads text you copy, to send it to the phone. macOS may ask the first time. If it is set to Ask or Deny, Nearlane stops reading and shows how to allow it, because it would otherwise interrupt every copy |
| Downloads folder | Saves files from the phone. macOS may ask the first time. You can choose another folder in Settings |
| Login item | Only if you turn on Open Nearlane at login. macOS may ask you to approve it in Login Items |
| Camera | Only if you turn on the phone as a webcam. macOS counts passing pictures to its camera system as using a camera. Nearlane never uses the Mac's own |
| Camera extension | Only if you turn on the phone as a webcam. It needs your approval in Login Items & Extensions, and is what other apps see as a camera |
| Desktop, Documents or Downloads folder | Asked if your wallpaper picture is in one of them, to send the phone a small copy. Say no and the phone shows a plain laptop |
| Keychain | Stores this Mac's key and paired phones. Ad hoc builds may ask again after each rebuild |

## Android

| Permission | Asked | Why |
|---|---|---|
| Camera | Yes, optional | Scans the pairing code, and lets the Mac show this camera after you agree on the phone. Nothing is stored |
| Screen capture | Every time | Mirrors the screen on the Mac. Android asks each time and shows an indicator while it runs |
| Accessibility (“Nearlane control”) | Yes, optional | Lets the Mac tap, swipe and type while it shows this screen. Turned on in Android's settings. Android warns that it can read the whole screen, which is true of such services in general. From Android 13 this one asks only for gestures and for the text field in use |
| Notification access | Yes, optional | Reads other apps' notifications, and dismisses or replies when you do so on the Mac. It also lets the Mac switch sound, vibrate, silent and Do Not Disturb. Android has no narrower permission |
| Notifications (Android 13+) | Yes, optional | Shows the connection, links from the Mac, and a Stop button while ringing |
| All files access (Android 11+) | Yes, optional | Shows the wallpaper picture on the Mac. Android has no narrower permission for it. Without it you can choose the picture yourself, or the Mac shows only the wallpaper's colors. Nearlane uses it for nothing else |
| Photos | Yes, optional | Shows recent photos on the Mac. Asked when you tap Allow Photos. On Android 14 and later you can choose only some, but not while All files access is on, because Android then hides which ones you chose |
| Internet, network state | No | Local sockets. Android has no separate permission for them at this target version |
| Foreground service, connected device | No | Keeps the connection alive |
| Foreground service, camera and media projection | No | Keeps the camera or mirroring running while you use other apps. Its notification has a Stop button |
| Change network state | No | Android requires it for that service type. Nearlane does not change the network |
| Vibrate, wake lock | No | Ring phone. The wake lock also keeps the phone awake for a file transfer, while the camera or screen is showing on the Mac, and for up to 30 seconds of a reconnect |
| Bluetooth (Android 10 and 11 only) | No | Shows on the Mac whether Bluetooth is on. Nearlane doesn't use Bluetooth or see your devices |
| Start at boot | No | Reconnects after a restart |

## When notification access is lost

Android can turn it off, and so can you. Both apps then show the steps to fix it. Android 13 and later may block the switch as a "Restricted setting" for apps installed from a file: open App Info, tap the three dots, then "Allow restricted settings". If the switch is on but Android delivers nothing for 10 seconds, the phone app suggests turning it off and on.

## What the Mac may do

These are Nearlane's own switches, in Settings on the phone, and not Android permissions. All are on after pairing: use notification buttons, save files, see recent photos, copy original photos, send links and text, ring, and change the sound mode.

## Battery limits

Phones stop background apps to save battery, and some makers go further than stock Android. On Home, "Runs in the background" reads **Limited** or **Blocked** when Android restricts Nearlane, and **Interrupted** when it stopped Nearlane in the last week. It keeps saying so until Android's setting really changes, also after you tap Done. It then shows the steps for Samsung, Xiaomi, OnePlus, Oppo, Realme, Vivo and Pixel phones, or general ones.

Nearlane only explains the setting. It doesn't use the permission that shows Android's own exemption dialog (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), because Google Play allows that for a short list of app types and this one isn't clearly on it.

Menu names come from the guides below. We compared them only with stock Android 16, and they differ between versions.

- Android: [Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby)
- Makers: [dontkillmyapp.com](https://dontkillmyapp.com) and [AdGuard's background work guide](https://adguard.com/kb/adguard-for-android/solving-problems/background-work/)

The keyboard shortcuts on the Mac need no permission. macOS tells Nearlane only when those exact keys are pressed.

## Clipboard limits on Android

Any app may write the clipboard, so Mac copies are ready to paste on the phone. Only the app on screen may read it. Phone copies therefore go to the Mac when you open Nearlane within two minutes of copying, or when you tap Send Clipboard in the app or its notification.

## Ringing

The sound plays as an alarm at full alarm volume, so it is heard on silent and in Do Not Disturb. If you block alarms in Do Not Disturb, Android blocks this too. Nearlane does not ask for permission to override that.

## Sound and Do Not Disturb

Stock Android links the two: silent switches Do Not Disturb on, and keeps it on until you choose another sound mode. The Mac says so when that happens. Some manufacturers keep them apart. Since Android 15, an app switches Do Not Disturb on through a rule of its own, so the phone's Do Not Disturb or Modes settings may list Nearlane.

## Status icons

Mobile signal, the carrier's name and whether Bluetooth is on need no permission. Naming the Wi-Fi network would need location access, and naming connected Bluetooth devices would need Nearby devices, so Nearlane shows neither. It leaves out the network generation, such as 5G, because what Android reports without a permission is often wrong.

## Ringing on Android 17

Android 17 silences background sound unless a foreground service is running, which it is whenever the Mac is connected. Apps that target API 37 also need a service that was started from the screen, or the exact alarm permission. Nearlane targets API 36. Sort this out before raising the target, because Android gives no error when it silences an app.

Apps that target Android 17 (API 37) are expected to need a runtime permission for local network access. Nearlane targets API 36, so add it to onboarding before raising the target.

Sending files needs no permission. Android gives Nearlane only the files you share or pick, and lets any app add files to Downloads.
