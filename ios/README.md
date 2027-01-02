# CircleDrop for iOS

Native SwiftUI iOS client for CircleDrop, built with Swift Package Manager and [`xtool`](https://github.com/xtool-org/xtool).

## Features

- LocalSend v2 HTTPS protocol on port `53317` (interoperates with CircleDrop Windows, Android phone, Android TV, and official LocalSend)
- Commit-reveal two-way pairing with 6-digit compare code bound to ECDSA P-256 certificate fingerprints, plus 6-digit PIN fallback
- Mutual TLS with pinned peer certificates and Keychain-backed device identity
- Plain-text clipboard send/receive (64 KB UTF-8 limit, trusted mTLS peers only, never logged or added to History)
- Persistent local transfer History and Settings

## Build & Run with `xtool` (Linux / WSL / macOS)

1. Install Swift 6+ and [`xtool`](https://xtool.sh/documentation/xtooldocs/installation-linux), then run `xtool setup` once to install the Darwin iOS SDK.
2. From `ios/`, build and deploy to a connected iPhone:

```bash
cd ios
xtool dev
```

Or run on the iOS Simulator (macOS):

```bash
cd ios
xtool dev --simulator
```

## Run Core Unit Tests

```bash
cd ios
swift test
```
