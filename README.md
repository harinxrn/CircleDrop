# CircleDrop

Drop files in your circle.

CircleDrop is a lightweight local file sharing app for Windows, Android phone, and Android TV. Send files between your own devices on the same Wi-Fi without cloud upload, accounts, or cables.

It is LocalSend v2 compatible, so CircleDrop can also exchange files with LocalSend devices on your local network.

<p align="center">
  <img src="screenshots/hero.png" alt="CircleDrop on Android phone, Windows, and Android TV" width="920">
</p>

## Downloads

Download the latest release from GitHub Releases:

- [Download for Windows, installer](https://github.com/harinxrn/CircleDrop/releases/latest/download/CircleDrop-Setup-1.0.0.exe)
- [Download for Windows, portable](https://github.com/harinxrn/CircleDrop/releases/latest/download/CircleDrop.exe)
- [Download for Android phone](https://github.com/harinxrn/CircleDrop/releases/latest/download/CircleDrop-Phone-1.0.0.apk)
- [Download for Android TV](https://github.com/harinxrn/CircleDrop/releases/latest/download/CircleDrop-TV-1.0.0.apk)
- [SHA-256 checksums](https://github.com/harinxrn/CircleDrop/releases/latest/download/SHA256SUMS.txt)

Verify SHA-256 checksums from the release notes before installing.

Windows builds are not code signed in v1. Windows SmartScreen may show Unknown publisher. Click More info, then Run anyway only if you downloaded from the official GitHub release and checksum matches.

Android APKs are signed with the CircleDrop release key. Install the phone APK on phone and TV APK on TV. They share the same application ID with different version codes.

## Install

Windows: run CircleDrop-Setup-1.0.0.exe, or use CircleDrop.exe portable. CircleDrop lives in the system tray after launch.

Android phone: install CircleDrop-Phone-1.0.0.apk and allow install from your browser or file manager if Android asks.

Android TV: install CircleDrop-TV-1.0.0.apk using a Downloader app, USB drive, or send the APK to the TV from your phone, then open it with a TV file manager. Allow install from that app if Android TV asks.

Keep all devices on the same Wi-Fi for discovery and transfers.

## Why CircleDrop

- Phone, TV, and Windows in one circle
- Pair your own devices once with two-way accept and a compare code
- Trusted devices can send without repeated PIN entry
- PIN fallback for one-time or LocalSend transfers
- Clipboard send between phone and Windows, only when you tap or click
- Drag and drop on Windows, Explorer right-click Send with CircleDrop
- Windows app lives quietly in the system tray, ready to receive without keeping a window open, using only a few MB of RAM
- TV interface built for D-pad remote control
- Minimal UI, no clutter: devices, send, receive, History, Settings
- Persistent local History, capped and stored only on each device
- Small release builds: phone APK about 1.5 MB, TV APK about 2.4 MB, Windows portable exe about 1.7 MB

## How pairing works

1. Open CircleDrop on both devices on the same Wi-Fi.
2. Start Pair on one device and select the other device.
3. Compare the code shown on both screens.
4. Accept on both devices.
5. Paired devices remember each other for future transfers.

Forget removes a sending device. Trusted senders are managed separately in Settings, so you can allow a device to send to you without keeping it in your sending list.

Blocked devices stay blocked even if they know a new PIN, until you unblock them.

## Security notes

CircleDrop is designed for trusted local networks.

- Pairing uses commit-reveal two-way accept with a compare code bound to device fingerprints.
- Paired transfers can use mutual TLS with pinned device certificates.
- Clipboard requires trusted mutual TLS and explicit user action. Clipboard text is not logged, not added to History, and expires from the receiving clipboard flow after a short time.
- PIN fallback exists for LocalSend compatibility and one-time transfers.
- Files stay on your local network. There is no CircleDrop cloud account or relay server.

Do not share your pairing PIN, config files, certificates, or signing keystore publicly.

## LocalSend compatibility

CircleDrop speaks LocalSend v2 HTTPS protocol on port 53317. Official LocalSend devices can discover and send to CircleDrop, and CircleDrop can send to LocalSend devices, subject to PIN and accept settings on the receiving device.

Only one app can use port 53317 at a time. Close LocalSend or another CircleDrop instance if discovery or receiving does not start.

## Build from source

Windows tray app is Rust. Android phone and TV apps are Kotlin.

Windows:

```powershell
cargo test
pwsh installer/build-windows.ps1
```

Android debug builds do not need the release keystore. Release signing reads environment variables or a local gitignored android/keystore.properties file. Never commit a keystore or passwords.

## Licence

Apache License 2.0. See LICENSE.

## Status

CircleDrop 1.0.0 is the first public release. Function first, polish ongoing. Issues and pull requests are welcome.

## Roadmap

CircleDrop 1.0.0 supports Windows, Android phone, and Android TV. iOS and Linux are planned next.
