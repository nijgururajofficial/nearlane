# Releasing

Pushing a version tag makes GitHub run every test, build the signed Android app and prepare a **draft** release. Nothing is public until you publish the draft.

## Once: the Android signing key

Android accepts an update only if it has the same key as the installed app. **If you lose this key, nobody can update.** If someone else gets it, they can make updates that phones trust.

1. Make the key outside the project. It asks you to choose a password.

```bash
"$(brew --prefix openjdk@21)/bin/keytool" -genkeypair -keystore ~/nearlane-release.jks -alias nearlane -keyalg RSA -keysize 4096 -validity 10000
```

2. Store a copy of the file and its password in your password manager.
3. Give both to GitHub as secrets. The second command asks for the password.

```bash
base64 -i ~/nearlane-release.jks | gh secret set ANDROID_KEYSTORE_BASE64
```

```bash
gh secret set ANDROID_KEYSTORE_PASSWORD
```

Pull requests from other people's copies of the repository can't read these secrets.

## Each release

1. Set the new version in `android/app/build.gradle.kts` (`versionName`, and add 1 to `versionCode`), `macos/Resources/Info.plist` and the last line of `site/privacy.html`.
2. Add it to `CHANGELOG.md`, then commit and push.
3. Tag it. The tag has to match the version.

```bash
git tag v0.1.0 && git push origin v0.1.0
```

4. When the Release run on the Actions page is done, open the draft and install its `Nearlane.apk` on a real phone.
5. Publish the draft.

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
