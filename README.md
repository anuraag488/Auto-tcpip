# Auto TCP/IP 5555

Android app built with `libadb-android` that enables Wireless Debugging on boot (once Wi-Fi is connected) and switches `adbd` to listen on `tcpip:5555`.

## Setup GitHub Actions Secret

1. Generate a debug keystore (or reuse `~/.android/debug.keystore`):
   ```bash
   keytool -genkeypair -v \
     -keystore debug.keystore \
     -storepass android \
     -alias androiddebugkey \
     -keypass android \
     -keyalg RSA \
     -keysize 2048 \
     -validity 10000 \
     -dname "CN=Android Debug,O=Android,C=US"
   ```
2. Base64-encode it and save it as a repository secret named `DEBUG_KEYSTORE_BASE64`:
   ```bash
   # Linux
   base64 -w 0 debug.keystore

   # macOS
   base64 -i debug.keystore | tr -d '\n'
   ```
   If your keystore uses custom credentials instead of `android` / `androiddebugkey` / `android`, also add `DEBUG_KEYSTORE_PASSWORD`, `DEBUG_KEY_ALIAS`, and `DEBUG_KEY_PASSWORD`.

## One-Time Device Setup

1. Install the built debug APK.
2. Open the app and tap **Pair Wireless Debugging**.
3. Go to **Developer options -> Wireless debugging -> Pair device with pairing code**.
4. Enter the 6-digit code in the notification's inline reply field.
5. Return to the app to verify `WRITE_SECURE_SETTINGS: Granted`, then test with **Test tcpip 5555 Now**.
