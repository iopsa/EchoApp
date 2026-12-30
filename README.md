# EchoApp

EchoApp clones Android apps on the device itself. Pick an installed
app (or an APK file), give the clone a name and icon, and install it
next to the original. Clones get their own package name
(`<original>.echo1`, `.echo2`, ...) and are signed on the device.

Current version: 0.27.13. Package: `echo.celestine.app`.
Android 7.0 (API 24) or newer, arm64-v8a devices.

## Install

Download `EchoApp-<version>-arm64-release.apk` from the
[Releases](https://github.com/iopsa/EchoApp/releases) page and open
it. Android will ask you to allow installing apps from your browser
or file manager, and to confirm the install. Each release also has a
`SHA256SUMS` file so you can verify the download.

Updates: open EchoApp, go to Settings, and tap "Check for updates".
If a newer release exists, one more tap downloads it, verifies its
SHA-256 checksum, and opens the installer.

## What it does

- Clone installed apps, including split APKs (base + splits together,
  or merged into one file).
- Clone from an APK file you pick, including `.apks` / `.xapk` /
  `.apkm` bundles.
- Edit the clone before building it: name, package, icon (replace,
  tint, grayscale, rotate, flip, number badge), version, orientation,
  permissions to remove, manifest options, components to disable,
  intent filters, resource colors/strings, splash, language, and
  more.
- Compatibility presets and local rules that remember what worked
  for an app, plus a per-clone log that explains what was changed.
- Update clones when the original app gets a new version, reusing
  the saved options.
- Export a built clone to `Documents/EchoApp/Apps` (a single
  `.apk`, or one `.apks` bundle for split clones), and export a
  diagnostic log to `Documents/EchoApp/file.log` from Settings.
- Export/import clone records, clone bundles, and a full backup.
  The signing key can be exported as a password-protected file so
  clones stay updatable after reinstalling EchoApp or changing
  phones.

## Privacy

Cloning runs entirely on your device: no account, no registration,
no server. The only network use is the update check/download in
Settings, and only when you tap it; it talks to GitHub
(`iopsa/EchoApp` releases) and nothing else. EchoApp needs the
"install unknown apps" permission to install the clones it builds,
and permission to list installed apps so you can pick one to clone.

Some apps refuse to run as clones (for example banking, payment and
identity apps with server or signature checks). EchoApp cannot and
does not bypass those checks. Do not clone banking apps.

## Build from source

You need Rust (with the `aarch64-linux-android` target), JDK 17,
the Android SDK/NDK, and Node.js.

```sh
npm install
npx tauri android build --target aarch64 --apk          # release (unsigned)
npx tauri android build --debug --target aarch64 --apk  # debug
```

The release APK comes out unsigned; sign it with your own keystore
(`zipalign` + `apksigner`) before installing. Note that a build
signed with a different key cannot update an installed EchoApp, and
the in-app updater downloads the signed release APK from GitHub, so
it only installs over a build signed with the release key.

Tests (JVM engine tests + JS logic tests) run with:

```sh
bash tests/run-tests.sh
```

The test fixtures (`tests/sample-*-unsigned.apk`) are rebuilt by
`tests/make-fixture.sh` (needs `aapt2` and an Android platform jar),
and the tests expect a throwaway `tests/test.p12` keystore
(alias `test`) that you generate locally; it is not in this repo.

## Layout

- `src/` — the WebView UI (plain HTML/CSS/JS, no framework).
- `src-tauri/` — Tauri shell; `src-tauri/gen/android/` holds the
  Android app: the Java bridge (`CloneBridge`) and the pure-Java
  clone engine (`engine/`).
- `tests/` — JVM and JS tests plus sample-app fixtures.

## License

EchoApp is released under the MIT License. See the
[LICENSE](LICENSE) file for the full text.
