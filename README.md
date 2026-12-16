# Auto TCP/IP 5555 (`anu.autotcpip`)

An Android utility that automatically enables ADB over TCP/IP (port `5555`) on boot using `libadb-android`, includes an Accessibility helper for Wireless Debugging pairing and trusted Wi-Fi prompts, and provides an optional zero-copy package installer with a native non-ADB fallback.

## Features

- **Material 3 Dashboard & Sub-Screens:** Clean Material You (`DynamicColors`, automatic light/dark) home screen with a live **PORT 5555 OPEN / CLOSED** status pill, quick actions, and dedicated sub-screens for **Wireless Debugging Pairing**, **Package Installer Settings**, and **Automation & Trusted Wi-Fi**.
- **Automatic ADB TCP/IP `5555`:** Starts on boot when Wi-Fi connects (posting an ongoing waiting notification with a **Stop** button while waiting for Wi-Fi or switching `adbd`), skips restarting `adbd` if port `5555` is already open, bounds the `tcpip:5555` socket read so it never hangs on daemon restart, and verifies `adb_enabled=1`.
- **Wireless Debugging Pairing:** Supports one-tap **Auto-Pair via Accessibility**, in-app **Split Screen** pairing (with mDNS port auto-detection), or **Notification** pairing.
- **Trusted Wi-Fi Auto-Allow (Accessibility):** Automatically checks *"Always allow on this network"* and taps **Allow** on your trusted Wi-Fi networks (using localized `SystemUI`/`Settings` string resources with English fallbacks) and detects locked/screen-off states cleanly.
- **Zero-Copy Package Installer (ADB + Native Non-ADB Fallback):**
  - Supports `.apk`, multi-variant `bundletool` `.apks` (`toc.pb` variant & split auto-selection), `.xapk` (with OBB expansion files), `.apkm`, `.aspk`, `.apkb`, `.zip` bundles, and multi-selected `.apk` files.
  - Streams directly from local paths or `ParcelFileDescriptor` `FileChannel` over a single persistent `exec:sh -s` ADB session (handling 30+ splits without temp copying).
  - **No-ADB / No-Root / No-Shizuku Fallback:** Automatically falls back to Android's native `PackageInstaller` Session API when local ADB is unavailable (or invoke it directly via **Install without ADB**).
  - **Smart Update Notifications & Self-Updates:** Detects already-installed apps before installation to show **Updating / Updated \<App Name\>** with old-to-new version transitions (e.g., `v1.3.16 → v1.3.17`), real localized app names, and safe detached self-updates (`MY_PACKAGE_REPLACED` notification).
  - **Flexible Options:** Optional Google Play Store installer source (`-i com.android.vending`), downgrade (`-d`), test-only (`-t`), grant permissions (`-g`), low `targetSdk` bypass, calling package readout, **Copy Logs**, and **Skip UI** background mode (for all packages or selected target/calling apps).

## Basic Setup Instructions

### 1. Enable Developer Options & Wireless Debugging
1. Open Android **Settings → About phone** and tap **Build number** 7 times to unlock **Developer options**.
2. Open **Settings → System → Developer options**.
3. Enable **USB debugging** and connect to your Wi-Fi network.

### 2. Pair the App (First-Time Setup)
Open **Auto TCP/IP 5555**, tap **Wireless Debugging Pairing**, and choose one of the pairing methods:

- **Option A — Auto-Pair via Accessibility (Fastest):**
  1. Tap **Auto-Pair via Accessibility**.
  2. When Android opens Accessibility settings, enable **Auto TCP/IP Wireless Debugging Helper**.
     *(On Android 13+ sideloaded APKs, if the toggle is greyed out, open **App Info → ⋮ (top-right) → Allow restricted settings** first, then return to Accessibility settings.)*
  3. Return to the app and tap **Auto-Pair via Accessibility** again. The app navigates to Wireless Debugging, opens the pairing dialog, pairs automatically, and grants itself `WRITE_SECURE_SETTINGS`, `POST_NOTIFICATIONS`, `ACCESS_LOCAL_NETWORK` (Android 17+), and `adb_allowed_connection_time = 0`.

- **Option B — Split Screen Pairing (No Accessibility Required):**
  1. Open **Wireless Debugging Pairing** and Android **Developer options → Wireless debugging** in Split Screen.
  2. Tap **Pair device with pairing code** in Wireless Debugging.
  3. Confirm the auto-detected mDNS port, enter the 6-digit pairing code, and tap **Pair Now (Split Screen)**.

- **Option C — Notification Pairing:**
  1. Tap **Notify Pair** and allow notifications.
  2. In **Wireless debugging → Pair device with pairing code**, reply with the 6-digit code in the pairing notification.

### 3. Verify Permissions & Battery Settings
Return to the dashboard and check the **ADB TCP/IP Status** card:
- `WRITE_SECURE_SETTINGS`: **Granted**
- `ACCESS_LOCAL_NETWORK`: **Granted** *(Android 17 / API 37+)*
- `ADB auth timeout`: **0 (Disabled)**
- Open **Automation & Trusted Wi-Fi** and tap **Disable Battery Optimization** so Android does not kill boot/background work.

### 4. Configure Trusted Wi-Fi Rules (Recommended)
1. Open **Automation & Trusted Wi-Fi**, tap **Current Wi-Fi** (or type SSIDs/BSSIDs one per line), and tap **Save Rules**.
2. Return to the dashboard and tap **Enable / Test TCP/IP 5555** once while unlocked on your trusted Wi-Fi network so Android remembers **"Always allow on this network"**. Once remembered, future boots on that Wi-Fi enable Wireless Debugging silently even while the screen is off.

### 5. Optional: Configure the Package Installer
1. Open **Package Installer Settings** and enable **Use as system package installer** to register **Auto TCP/IP 5555 - Installer** in Android's "Open with" and Share menus (or use **Install Package File** on the dashboard without registering it system-wide).
2. Enable **Skip installer UI (via notification)** and select either **All packages** or **Selected packages only (target or calling app)** for hands-free background installs with progress and **Installed / Updated** notifications.
3. Keep **Fallback to Android PackageInstaller (no ADB/root)** enabled if you want packages to still install via Android's native `PackageInstaller` Session API whenever ADB is unavailable (requires **"Install unknown apps"** permission; Android will show its standard install confirmation dialog).

## Building & Testing

### GitHub Actions
- **Debug APK (`.github/workflows/build.yml`):** Runs automatically on pushes/PRs to `main`/`master` and on demand.
- **Release APK (`.github/workflows/release.yml`):** Runs on demand via **Actions → Build Release APK → Run workflow**, signed with the same debug keystore and keeping `versionCode` from `app/build.gradle.kts` unchanged so you can switch between Release and Debug builds cleanly.
- Required repository secret: `DEBUG_KEYSTORE_BASE64` (base64-encoded `.keystore` file). Optional secrets: `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD`.
- Targets **API 37** (`compileSdk = 37`, `targetSdk = 37`, `minSdk = 30`), **AGP 9.5.3**, and **Gradle 9.9.4**.

### Running JVM Unit Tests
Run the pure-JVM unit tests (bundletool `toc.pb` protobuf parser & variant selector, binary `AndroidManifest.xml` AXML parser, `FileZipSource`, and version-transition formatting) with:

```bash
gradle testDebugUnitTest --no-daemon
```
