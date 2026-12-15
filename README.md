# Auto TCP/IP 5555 (`anu.autotcpip`)

An Android utility powered by [libadb-android](https://github.com/MuntashirAkon/libadb-android) (`3.1.1`) that automatically enables ADB over TCP/IP on port `5555` after a device reboot once Wi-Fi connects—without needing a PC.

---

## Features

* **Event-Driven Boot Automation:** Uses `BootReceiver` + WorkManager (`setRequiredNetworkRequest` with `TRANSPORT_WIFI`) so the background worker stays dormant on mobile data and wakes strictly when Wi-Fi connects after the first unlock.
* **Smart Port `5555` Detection:** Probes `127.0.0.1`, `::1`, and the active Wi-Fi IPv4 address before toggling Wireless Debugging. If port `5555` is already open, it skips restarting `adbd` so existing ADB sessions aren't dropped. After switching to `tcpip:5555`, it polls to verify the port is actually open.
* **One-Time Wireless Pairing (Two Modes):**
  * **In-App Split-Screen Pairing:** Automatically discovers the local pairing port via mDNS (`_adb-tls-pairing._tcp`) while visible in split-screen.
  * **Notification Pairing:** Uses a foreground service with `RemoteInput` so you can enter the 6-digit pairing code directly from the notification shade without leaving the Wireless Debugging dialog.
  * Once paired, mDNS discovery stops automatically and the pairing section collapses (with a **Re-pair Wireless Debugging** toggle if needed later).
* **Automatic Post-Pairing Setup:** Generates and persists an RSA key pair and self-signed X.509 certificate in internal storage, then automatically connects via local ADB to:
  * Self-grant `WRITE_SECURE_SETTINGS` and `POST_NOTIFICATIONS` (Android 13+).
  * Set `adb_allowed_connection_time` to `0` (disabling the 7-day ADB authorization timeout).
* **Accessibility Auto-Allow Helper (`WirelessAdbAccessibilityService`):**
  * Automatically checks **"Always allow on this network"** and taps **Allow** on Android's Wireless Debugging network prompt.
  * Guarded by a **Trusted Wi-Fi list** (SSIDs or BSSIDs, with a one-tap **Add Current Wi-Fi to Trusted List** button) or an optional **Allow on ANY Wi-Fi network** toggle.
  * Automatically enabled right before turning on Wireless Debugging and automatically disabled again once `tcpip 5555` succeeds.
* **Automation Preferences & Status UI:**
  * Toggle **Start tcpip 5555 on boot** (ON by default).
  * Toggle **Start tcpip 5555 when opening UI** (OFF by default).
  * Toggle **Notify when tcpip 5555 is done (when UI isn't open)** (ON by default).
  * Live status display for `libadb-android` version, pairing state, `WRITE_SECURE_SETTINGS`, `adb_allowed_connection_time`, battery optimization status (with a one-tap **Disable Battery Optimization** button), accessibility helper state, and live `ADB TCP 5555` Open/Closed status.
  * Manual **Test tcpip 5555 Now** button to verify the full worker flow without rebooting.

---

## Requirements

* **Android 11+** (`minSdk = 30`, `compileSdk = 36`, `targetSdk = 35`)
* **Developer Options** enabled on the device
* **Wi-Fi connection** for Wireless Debugging and `tcpip 5555`

---

## First-Time Setup

1. **Install the APK** built by GitHub Actions (or locally via Gradle).
2. **Pair Wireless Debugging (One-Time):**
   * **Split-screen method:** Open **Auto TCP/IP 5555** and **Settings → Developer options → Wireless debugging** in split-screen, tap **Pair device with pairing code**, confirm the auto-filled port, enter the 6-digit code, and tap **Pair Now**.
   * **Notification method:** Tap **Pair via Notification (Optional)**, open **Wireless debugging → Pair device with pairing code**, and submit the 6-digit code in the notification's inline reply field.
3. **Verify Permissions:** Return to the app and confirm:
   * `WRITE_SECURE_SETTINGS: Granted`
   * `adb_allowed_connection_time: 0 (Disabled)`
4. **Configure Trusted Wi-Fi (Optional):** Tap **Add Current Wi-Fi to Trusted List** (or type SSIDs/BSSIDs manually and tap **Save Wi-Fi Rules**) so the Accessibility helper can auto-accept the network prompt when needed.
5. **Disable Battery Optimization (Recommended):** Tap **Disable Battery Optimization** and set the app to **Unrestricted**. On Xiaomi, OnePlus, Oppo, Realme, or Vivo devices, also enable **Auto-start** in App Info.
6. **Test:** Turn **Wireless debugging** OFF, tap **Test tcpip 5555 Now**, and confirm `ADB TCP 5555: Open`. From another device on the same Wi-Fi network, connect via:
   ```bash
   adb connect <phone-wifi-ip>:5555
   ```

---

## GitHub Actions Workflows

This repository includes two CI workflows using Node.js 24–native actions and Gradle `8.13`:

1. **Build Debug APK (`.github/workflows/build.yml`):** Runs automatically on pushes to `main`/`master`, pull requests, and manual `workflow_dispatch`. Uploads `auto-tcpip-debug-apk` as a workflow artifact.
2. **Build Release APK (`.github/workflows/release.yml`):** Runs strictly on demand via **Actions → Build Release APK → Run workflow**. Signs the release APK with the same project debug keystore, uploads it as an artifact, and optionally publishes a GitHub Release with auto-generated notes.
   * Optional inputs: `tag_name`, `version_name`, `version_code`, and `create_github_release` (default `true`).

### Required Repository Secrets

Add the following in **GitHub Settings → Secrets and variables → Actions**:

* `DEBUG_KEYSTORE_BASE64` *(required)*: Base64-encoded `debug.keystore` file.
  ```bash
  # Generate a debug keystore (if you don't have one)
  keytool -genkeypair -v \
    -keystore debug.keystore \
    -storepass android \
    -alias androiddebugkey \
    -keypass android \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US"

  # Base64-encode without line breaks
  base64 debug.keystore | tr -d '\n'
  ```
* `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD` *(optional)*: Only needed if your keystore does not use Android's default debug credentials (`android` / `androiddebugkey` / `android`).

---

## Project Structure

```text
auto-tcpip-android/
├── .github/workflows/
│   ├── build.yml                              # Automatic Debug APK build
│   └── release.yml                            # On-demand Release APK & GitHub Release
├── app/
│   ├── build.gradle.kts                       # anu.autotcpip, compileSdk 36, libadb 3.1.1
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/anu/autotcpip/
│       │   ├── AdbConnectionManager.kt        # Persistent keys, prefs, port 5555 & Wi-Fi helpers
│       │   ├── AdbPairingService.kt           # Notification RemoteInput + mDNS pairing service
│       │   ├── BootReceiver.kt                # BOOT_COMPLETED -> Wi-Fi-constrained WorkManager
│       │   ├── EnableTcpipWorker.kt           # Enables Wireless ADB, runs tcpip:5555, verifies port
│       │   ├── MainActivity.kt                # Status dashboard, split-screen pairing & preferences
│       │   └── WirelessAdbAccessibilityService.kt # Auto-allows trusted Wi-Fi debugging prompts
│       └── res/
│           ├── drawable/                      # Adaptive ADB vector icon + notification icon
│           ├── layout/activity_main.xml
│           ├── mipmap-anydpi-v26/             # Adaptive launcher icon descriptors
│           ├── values/                        # strings.xml, themes.xml (NoActionBar)
│           └── xml/accessibility_service_config.xml
├── build.gradle.kts                           # AGP 8.13.2, Kotlin 2.3.10
├── gradle.properties
└── settings.gradle.kts
```