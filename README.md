# Auto TCP/IP 5555 (`anu.autotcpip`)

Android utility that enables ADB over TCP/IP (`5555`) automatically on boot/Wi-Fi via [libadb-android](https://github.com/MuntashirAkon/libadb-android), with an Accessibility pairing/Wi-Fi helper, zero-copy package installer (with background IPC bridge), local ADB shell runner, app/permission manager, debugging guard, and in-app ADB log viewer.

## Features

- **Auto TCP/IP `5555`:** Starts on boot when Wi-Fi connects (with a cancellable status notification), skips restarting `adbd` if port `5555` is already open, and verifies `adb_enabled=1`.
- **Wireless Pairing & Trusted Wi-Fi:** Supports **Auto-Pair via Accessibility**, **Split Screen** (mDNS auto-port), or **Notification** pairing, plus auto-allowing Wireless Debugging prompts on trusted Wi-Fi networks.
- **Zero-Copy Package Installer:** Installs `.apk`, multi-variant `bundletool` `.apks` (`toc.pb`), `.xapk` (with OBBs), `.apkm`, `.aspk`, `.apkb`, `.zip`, and multi-APK selections over a single `exec:sh -s` ADB session.
- **Non-ADB Fallback & Background IPC Bridge:** Falls back to Android's `PackageInstaller` Session API (no root/Shizuku) when ADB is unavailable; supports **Skip UI** (all or selected target/calling apps, with optional silent mode), detached self-updates, **Installed / Updated** version-change notifications, and a bound **Background IPC Bridge** (`SilentInstallBridgeService`) for unattended updates from third-party updaters like Obtainium.
- **ADB Shell & App Manager:** Execute local ADB shell commands on a persistent session (with history and presets), enable/disable any installed app (including system and non-launchable packages), and grant/revoke per-app runtime permissions and `appops` modes.
- **Debugging & Guard:** Instant toggles for **Developer options**, **USB debugging**, and **Wireless debugging** (plus a shortcut to **Open Developer Options**), automatic **ADB authorization timeout** reset (`0`), **USB Debugging App Guard** (automatically disables USB debugging when selected apps open and re-enables it—plus TCP/IP `5555` on Wi-Fi—when leaving those apps or turning off the screen), and on-demand **Auto-enable Accessibility Service when needed** (turns on automatically for App Guard, Auto-Pair, or Trusted Wi-Fi prompts and turns off when idle).
- **ADB Logs & Crashes:** Inspect, filter, copy, or export (`.txt`) errors, crashes, and optional debug/verbose logs in-app (defaults to errors and crashes only).
- **Material 3 UI:** Dynamic theming with a status dashboard and dedicated sub-screens (**Pairing**, **Package Installer**, **Automation & Trusted Wi-Fi**, **ADB Shell**, **App Manager**, **Debugging & Guard**, and **ADB Logs**).

## Quick Setup

1. **Developer Options:** Enable **Developer options**, turn on **USB debugging**, and connect to Wi-Fi.
2. **Pair Once:** Open **Wireless Debugging Pairing** and choose one:
   - **Auto-Pair via Accessibility (fastest):** Enable **Auto TCP/IP Wireless Debugging Helper** in Accessibility *(on Android 13+, allow **Restricted settings** in App Info first if greyed out)*, then tap **Auto-Pair via Accessibility**.
   - **Split Screen / Notify Pair:** Open **Wireless debugging → Pair device with pairing code** and pair using the mDNS port + 6-digit code (or reply via the pairing notification).
3. **Permissions & Battery:** Confirm `WRITE_SECURE_SETTINGS`, `ACCESS_LOCAL_NETWORK` (Android 17+), and `ADB auth timeout: 0` on the dashboard, then disable battery optimization under **Automation & Trusted Wi-Fi**.
4. **Trusted Wi-Fi:** Add your Wi-Fi under **Automation & Trusted Wi-Fi → Current Wi-Fi → Save Rules**, then run **Enable / Test TCP/IP 5555** once while unlocked so Android remembers the network for future screen-off boots.
5. **Installer, Debugging Guard & ADB Tools (Optional):**
   - Configure **Use as system package installer**, **Skip UI**, or **Allow background IPC bridge** under **Package Installer Settings**.
   - Configure quick debugging toggles, automatic ADB authorization timeout reset, **USB Debugging App Guard**, and **Auto-enable Accessibility Service when needed** under **Debugging & Guard**.
   - Open **ADB Shell Commands**, **App Manager & Permissions**, and **ADB Logs & Crashes** from the dashboard.

## Background IPC Bridge (Third-Party Updaters)

`SilentInstallBridgeService` lets external updaters (such as a patched Obtainium build) trigger silent background installs via a bound Android `Messenger` service—no Activity launch, no Background Activity Launch (BAL) restrictions, and no `SYSTEM_ALERT_WINDOW` permission required. Installs execute on a process-scoped coroutine queue with a shared ADB transport lock so client unbinding or concurrent shell commands never abort an active install.

- **Enable & Access Control:** Disabled by default. Enable **Allow background IPC bridge (Obtainium / 3rd-party)** in **Package Installer Settings**. Caller identity is verified via `Message.sendingUid`; when **Skip UI** is set to **Selected packages only**, only those selected callers (or matching target packages) are permitted.
- **Service Action:** `anu.autotcpip.action.BIND_SILENT_INSTALLER` on package `anu.autotcpip` (clients targeting Android 11+ should declare this action in `<queries>`).
- **Messages (`protocol_version = 1`):**
  - `MSG_PING` (`1`) → `MSG_PONG` (`2`): pass `request_id` and optional `target_package`; returns `protocol_version`, `enabled`, `caller_allowed`, `allowlist_restricted`, `adb_port_open`, `adb_paired`, and `caller_package`.
  - `MSG_INSTALL` (`10`) → optional `MSG_INSTALL_PROGRESS` (`11`, when `report_progress = true`) and `MSG_INSTALL_RESULT` (`12`): pass `request_id`, `uri` or `uris` (`ArrayList<Uri>`, or `uri_strings`) with `FLAG_GRANT_READ_URI_PERMISSION` granted to `anu.autotcpip`, and optional `show_notifications`, `allow_session_fallback`, or `report_progress`.
- **Result Payload (`MSG_INSTALL_RESULT`):** Returns `request_id`, `success`, `status_code` (`0` success, `1` error, `2` pending user action, `3` not allowed, `4` ADB unavailable), `package_name`, `message`, `used_fallback`, `awaiting_user_action`, and `self_update_detached`. All installs run using the ADB flags configured in **Package Installer Settings** and are logged under `IPCBridge` in **ADB Logs & Crashes**.

## Credits

- [libadb-android](https://github.com/MuntashirAkon/libadb-android) by Muntashir Al-Islam — local ADB protocol, TLS pairing, and mDNS discovery.
- [Bouncy Castle](https://www.bouncycastle.org/) — RSA keypair and X.509 certificate generation for ADB authentication.
- [AndroidX](https://developer.android.com/jetpack/androidx) & [Material Components for Android](https://github.com/material-components/material-components-android) — WorkManager, Core/AppCompat, and Material 3 UI.

## AI Disclaimer

Parts of this project's source code, layouts, build scripts, and documentation were generated and iteratively refined with AI assistance. Please review changes before building and use ADB shell commands, permission modifications, and system-app disabling at your own risk—disabling critical system packages can cause device instability.
