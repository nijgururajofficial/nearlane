# Signing the Mac app

`scripts/build-mac.sh` works without any of this. Signing with an Apple Developer account adds two things: the phone as a webcam in other apps, and a Mac app that opens on other people's Macs. Full Xcode isn't needed.

## Once

Do these on [developer.apple.com/account](https://developer.apple.com/account), under Certificates, Identifiers & Profiles.

1. **Certificate.** In Keychain Access, choose Certificate Assistant, Request a Certificate From a Certificate Authority, and save it to disk. On the website, add a certificate of the type Developer ID Application and upload that file. Only the account holder can do this. Download the certificate and open it, so it goes into your login keychain.
2. **App ID.** Add an identifier for an app with the explicit bundle ID `app.nearlane.mac`, and turn on System Extension.
3. **Profile.** Add a provisioning profile of the type Developer ID for that App ID and certificate, and download it. Keep it out of the project folder.
4. **Apple's check.** Make an app-specific password on [account.apple.com](https://account.apple.com), then store it in your Keychain. It asks for your Apple ID, team ID and that password:

```bash
xcrun notarytool store-credentials nearlane
```

This shows the name to use as `CODESIGN_IDENTITY`:

```bash
security find-identity -v -p codesigning
```

## Each build

```bash
CODESIGN_IDENTITY="Developer ID Application: Name (TEAM)" NEARLANE_PROFILE=~/path/to/profile.provisionprofile scripts/build-mac.sh
```

```bash
scripts/notarise-mac.sh
```

Then move `macos/build/Nearlane.app` to the Applications folder, because macOS adds a camera only from there. Open it, and turn on "Use the phone's camera in other apps" in Settings, General. macOS asks for the camera permission and for your approval in System Settings, Login Items & Extensions.

The app runs only on Macs with the same kind of processor, Apple or Intel, as the one that built it. Say which when you share it.

The first signed build may ask for the Keychain once, because macOS sees it as a different app from the unsigned one.

The dev app has its own bundle ID, `app.nearlane.mac.dev`, so it needs its own App ID and profile to have the webcam.

If the camera misbehaves, `systemextensionsctl list` shows whether macOS runs it.
