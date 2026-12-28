# Releasing

Pushing a version tag makes GitHub run every test, build the signed Android app and prepare a **draft** release. Nothing is public until you publish the draft.

## Once: the Android signing key

Android accepts an update only if it has the same key as the installed app. **If you lose this key, nobody can update.** If someone else gets it, they can make updates that phones trust.

1. Make the key outside the project. It asks you to choose a password.

```bash
"$(brew --prefix openjdk@21)/bin/keytool" -genkeypair -keystore ~/nearlane-release.jks -alias nearlane -keyalg RSA -keysize 4096 -validity 10000
```

2. Store a copy of the file and its password in your password manager. Then check that the copy works: download it from there to another folder and list it. It has to show the same SHA-256 fingerprint as the original. Do this once a year too.

```bash
"$(brew --prefix openjdk@21)/bin/keytool" -list -keystore ~/Downloads/nearlane-release.jks -alias nearlane
```

3. Give both to GitHub as secrets. The second command asks for the password.

```bash
base64 -i ~/nearlane-release.jks | gh secret set ANDROID_KEYSTORE_BASE64
```

```bash
gh secret set ANDROID_KEYSTORE_PASSWORD
```

Pull requests from other people's copies of the repository can't read these secrets.

4. Put the certificate's SHA-256 fingerprint in the README under "Stay safe" and in `SECURITY.md`, so people can compare it. It isn't secret.

**If the key leaks,** delete both GitHub secrets, take down the releases and say so in a security advisory. Nearlane has no key rotation set up: a new key means everyone uninstalls, installs again and pairs again.

## Each release

1. Set the new version in `android/app/build.gradle.kts` (`versionName`, and add 1 to `versionCode`), `macos/Resources/Info.plist` and the last line of `site/privacy.html`.
2. Add it to `CHANGELOG.md` with today's date, as `## 0.1.0 (2027-01-31)`. That part becomes the release notes.
3. Check that all four agree, then commit and push.

```bash
scripts/check-version.sh 0.1.0
```

4. Tag it. The tag has to match the version. One with a hyphen, such as `v0.2.0-beta.1`, becomes a prerelease, and the Mac's `Info.plist` then has only `0.2.0`.

```bash
git tag v0.1.0 && git push origin v0.1.0
```

5. When the Release run on the Actions page is done, try the draft with a real phone and a Mac app built from the same tag:
   - Install the draft's `Nearlane.apk` over the previous release. The pairing has to survive.
   - Uninstall it, install it again and pair from the start, with notification access.
   - Reply to a notification from the Mac.
   - Send a large file each way. Turn the phone's Wi-Fi off and on halfway: it has to go on by itself.
   - Leave the phone locked for an hour. A notification then still has to reach the Mac.
   - Unpair, and check that both forget each other.
6. Publish the draft.
7. For the first release only: in the README, make the clone command use the tag, as in `git clone --branch v0.1.0`, replace the update command to match, and remove the note that there is no release yet.

A phone with an app you built yourself has to uninstall it before the released one fits, because the keys differ. It then has to pair again.

## The Mac app

People build it themselves with `scripts/install-mac.sh`. Don't attach an unsigned Mac app to a release: macOS blocks it, and working around that teaches people to ignore the warning. Once the app is signed and notarised as in [Signing](signing.md), attach that one.

## The signed APK on your own Mac

```bash
read -rs NEARLANE_KEYSTORE_PASSWORD && export NEARLANE_KEYSTORE_PASSWORD
```

```bash
cd android && NEARLANE_KEYSTORE=~/nearlane-release.jks ./gradlew :app:assembleRelease
```

It is written to `android/app/build/outputs/apk/release/app-release.apk`.
