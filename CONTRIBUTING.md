# Contributing

Small fixes are welcome as a pull request. For anything bigger, please open an issue first, so nobody builds something that doesn't fit.

## Set up

- Mac app: Apple's command line tools or Xcode, with the macOS 26 SDK or later.
- Android app: JDK 21 and the Android SDK (platform 36, build tools 36).

`scripts/build-mac.sh debug` makes a separate "Nearlane Dev.app" that can run next to the normal one.

## Test

Mac unit tests:

```bash
scripts/test-mac.sh
```

The real Android connection code against the real Mac host, over TLS on your Mac:

```bash
scripts/test-interop.sh
```

Android unit tests and the debug app:

```bash
scripts/build-android.sh
```

GitHub runs all of these on every pull request.

## Ground rules

- **Nothing private in logs.** No notification text, clipboard text, file names, device names or addresses. Tests check this.
- **Protocol changes go in three places:** `protocol/messages.json`, `protocol/PROTOCOL.md` and both apps.
- **Behavior and privacy stay in step.** If a change sends, keeps or asks for something new, update `site/privacy.html`, `docs/permissions.md` and `docs/security.md` with it.
- **No new dependencies** without a good reason. The Mac app has none.
- **Never commit** signing keys, certificates, profiles or passwords.
