# Auto TCP/IP 5555 (`anu.autotcpip`)

An Android utility that automatically enables ADB over TCP/IP (port `5555`) on boot using `libadb-android`, includes an Accessibility helper for Wireless Debugging pairing and trusted Wi-Fi prompts, and provides an optional zero-copy local-ADB package installer.

## Features

- **Automatic ADB TCP/IP `5555`:** Starts on boot when Wi-Fi connects (with an ongoing notification and **Stop** action while waiting for Wi-Fi or switching `adbd`), checks if port `5555` is already open before restarting `adbd`, and ensures `adb_enabled=1`.
- **Wireless Debugging Pairing:** Supports one-tap **Auto-Pair via Accessibility**, in-app **Split Screen** pairing (with mDNS port auto-detection), or **Notification** pairing.
- **Trusted Wi-Fi Auto-Allow (Accessibility):** Automatically checks *"Always allow on this network"* and taps **Allow** on your trusted Wi-Fi networks (using localized `SystemUI`/`Settings` string resources with English fallbacks).
- **Zero-Copy Local-ADB Package Installer (Optional):**
  - Supports `.apk`, multi-variant `bundletool` `.apks` (`toc.pb` variant & split auto-selection), `.xapk` (with OBB expansion files), `.apkm`, `.aspk`, `.apkb`, `.zip` bundles, and multi-selected `.apk` files.
  - Streams directly from local paths or `ParcelFileDescriptor` `FileChannel` over a single persistent `exec:sh` ADB session without copying archives to cache.
  - Optional Play Store installer attribution (`-i com.android.vending`), downgrade (`-d`), test-only (`-t`), grant permissions (`-g`), low `targetSdk` bypass, **Copy Logs**, safe detached self-updates (`MY_PACKAGE_REPLACED` notification), and **Skip UI** headless installation (for all packages or selected target/calling apps).

## Basic Setup Instructions

### 1. Enable Developer Options & Wireless Debugging
1. Open Android **Settings → About phone** and tap **Build number** 7 times to unlock **Developer options**.
2. Open **Settings → System → Developer options**.
3. Enable **USB debugging** and connect to your Wi-Fi network.

### 2. Pair the App (First-Time Setup)
Open **Auto TCP/IP 5555** and choose one of the pairing methods:

- **Option A — Auto-Pair via Accessibility (Fastest):**
  1. Tap **Auto-Pair via Accessibility**.
  2. When Android opens Accessibility settings, enable **Auto TCP/IP Wireless Debugging Helper**.
     *(On Android 13+ sideloaded APKs, if the toggle is greyed out, open **App Info → ⋮ (top-right) → Allow restricted settings** first, then return to Accessibility settings.)*
  3. Return to the app and tap **Auto-Pair via Accessibility** again. The app navigates to Wireless Debugging, opens the pairing dialog, pairs automatically, and grants itself `WRITE_SECURE_SETTINGS`, `POST_NOTIFICATIONS`, `ACCESS_LOCAL_NETWORK` (Android 17+), and `adb_allowed_connection_time = 0`.

- **Option B — Split Screen Pairing (No Accessibility Required):**
  1. Open **Auto TCP/IP 5555** and Android **Developer options → Wireless debugging** in Split Screen.
  2. Tap **Pair device with pairing code** in Wireless Debugging.
  3. Confirm the auto-detected mDNS port, enter the 6-digit pairing code in **Auto TCP/IP 5555**, and tap **Pair Now (Split Screen)**.

- **Option C — Notification Pairing:**
  1. Tap **Pair via Notification (Optional)** and allow notifications.
  2. In **Wireless debugging → Pair device with pairing code**, reply with the 6-digit code in the pairing notification.

### 3. Verify Permissions & Battery Settings
After pairing succeeds, verify the top status block in **Auto TCP/IP 5555**:
- `Pairing status`: **Paired**
- `WRITE_SECURE_SETTINGS`: **Granted**
- `ACCESS_LOCAL_NETWORK`: **Granted** *(Android 17 / API 37+)*
- `adb_allowed_connection_time`: **0 (Disabled)**
- Tap **Disable Battery Optimization** so Android does not kill boot/background work.

### 4. Configure Trusted Wi-Fi Rules (Recommended)
1. Under **Auto-Allow Network Prompt (Accessibility)**, tap **Add Current Wi-Fi to Trusted List** (or type SSIDs/BSSIDs one per line) and tap **Save Wi-Fi Rules**.
2. Tap **Test tcpip 5555 Now** once while the screen is unlocked on your trusted Wi-Fi network so Android remembers **"Always allow on this network"**. After a network is remembered once, future boots on that Wi-Fi enable Wireless Debugging silently even while the screen is off.

### 5. Optional: Enable the Package Installer
1. Check **Use as system package installer** to register **Auto TCP/IP 5555 - Installer** in Android's "Open with" and Share menus (or use the in-app **Install Package File** button without registering it system-wide).
2. Optional: Check **Skip installer UI and install immediately (via notification)** and choose either **All packages** or **Selected packages only (target or calling app)** to install matching packages silently in the background with progress and completion notifications.

## Building with GitHub Actions

- **Debug APK (`.github/workflows/build.yml`):** Runs automatically on pushes/PRs to `main`/`master` and on demand.
- **Release APK (`.github/workflows/release.yml`):** Runs on demand via **Actions → Build Release APK → Run workflow**, signed with the same debug keystore so you can upgrade seamlessly in place.
- Required repository secret: `DEBUG_KEYSTORE_BASE64` (base64-encoded `.keystore` file). Optional secrets: `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, `DEBUG_KEY_PASSWORD`.
- Targets **API 37** (`compileSdk = 37`, `targetSdk = 37`, `minSdk = 30`), **AGP 9.5.3**, and **Gradle 9.9.4**.
