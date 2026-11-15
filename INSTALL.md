# Installing the 121GW Companion on Android

The app is not in the Google Play Store. It is installed from its release page as an APK file. Android 12 or newer.

1. On the phone, open the latest release: https://github.com/zombu4/121gw-companion-android/releases/latest
2. Tap `121GW-Companion-<version>.apk` to download it.
3. Open the downloaded file (from the browser's downloads or the Files app). The first time, Android asks to allow
   installing apps from this source: tap **Settings**, switch on **Allow from this source**, go back and tap
   **Install**. (The setting is under Settings › Apps › Special app access › Install unknown apps, per app.)
4. Open **121GW Companion**. Allow **Nearby devices** (Bluetooth) when asked; the microphone is asked for only when you
   switch on voice notes.

Updates: install the APK of the new release the same way; it replaces the old app and keeps your recordings and
settings. Every release is signed with the same key; Android refuses an update signed with another key, so an APK from
anywhere else cannot replace this app.

Checking a download (optional): each release lists `121GW-Companion-<version>.apk.sha256`, the SHA-256 of the APK. The
signing certificate's SHA-256 fingerprint is

    6A:FB:6C:F9:2C:51:A7:2D:41:83:C0:AC:6A:F9:9F:7D:1C:55:00:D1:59:4F:9B:7B:C3:9C:20:AE:6E:4E:67:C0

(`apksigner verify --print-certs 121GW-Companion-<version>.apk` shows it).

The meter accepts one Bluetooth connection at a time: close the desktop companion or any other Bluetooth app for the
meter first. Turn Bluetooth on at the meter with a long press of PEAK.
