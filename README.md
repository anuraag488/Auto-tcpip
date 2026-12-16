# Auto TCP/IP 5555 (`anu.autotcpip`)

Android utility that enables ADB over TCP/IP (`5555`) automatically on boot/Wi-Fi via `libadb-android`, with an Accessibility pairing/Wi-Fi helper and an optional zero-copy package installer.

## Features

- **Auto TCP/IP `5555`:** Starts on boot when Wi-Fi connects (with a cancellable status notification), skips restarting `adbd` if port `5555` is already open, and verifies `adb_enabled=1`.
- **Wireless Pairing & Trusted Wi-Fi:** Supports **Auto-Pair via Accessibility**, **Split Screen** (mDNS auto-port), or **Notification** pairing, plus auto-allowing Wireless Debugging prompts on trusted Wi-Fi networks.
- **Zero-Copy Package Installer:** Installs `.apk`, multi-variant `bundletool` `.apks` (`toc.pb`), `.xapk` (with OBBs), `.apkm`, `.aspk`, `.apkb`, `.zip`, and multi-APK selections over a single `exec:sh -s` ADB session.
- **Non-ADB Fallback & Smart Notifications:** Falls back to Android's `PackageInstaller` Session API (no root/Shizuku) when ADB is unavailable; supports **Skip UI** (all or selected target/calling apps), detached self-updates, **Copy Logs**, and **Installed / Updated** version-change notifications.
- **Material 3 UI:** Dynamic theming with a status dashboard and dedicated sub-screens (**Pairing**, **Package Installer**, **Automation & Trusted Wi-Fi**).

## Quick Setup

1. **Developer Options:** Enable **Developer options**, turn on **USB debugging**, and connect to Wi-Fi.
2. **Pair Once:** Open **Wireless Debugging Pairing** and choose one:
   - **Auto-Pair via Accessibility (fastest):** Enable **Auto TCP/IP Wireless Debugging Helper** in Accessibility *(on Android 13+, allow **Restricted settings** in App Info first if greyed out)*, then tap **Auto-Pair via Accessibility**.
   - **Split Screen / Notify Pair:** Open **Wireless debugging → Pair device with pairing code** and pair using the mDNS port + 6-digit code (or reply via the pairing notification).
3. **Permissions & Battery:** Confirm `WRITE_SECURE_SETTINGS`, `ACCESS_LOCAL_NETWORK` (Android 17+), and `ADB auth timeout: 0` on the dashboard, then disable battery optimization under **Automation & Trusted Wi-Fi**.
4. **Trusted Wi-Fi:** Add your Wi-Fi under **Automation & Trusted Wi-Fi → Current Wi-Fi → Save Rules**, then run **Enable / Test TCP/IP 5555** once while unlocked so Android remembers the network for future screen-off boots.
5. **Package Installer (Optional):** Enable **Use as system package installer** (and optionally **Skip installer UI** / **Fallback to Android PackageInstaller**) under **Package Installer Settings**.

## GitHub Actions Builds

- **Debug (`build.yml`):** Auto-builds on push/PR and on demand.
- **Release (`release.yml`):** Manual dispatch; signed with the same debug keystore, keeps `versionCode` from `app/build.gradle.kts`, and tags `v<version_name>` (default `v1.0`, updating existing releases with `--clobber`).
- **Secrets:** `DEBUG_KEYSTORE_BASE64` (required); optional `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD`.
- **Stack:** `compileSdk`/`targetSdk` 37, `minSdk` 30, AGP 9.5.3, Gradle 9.9.4.
