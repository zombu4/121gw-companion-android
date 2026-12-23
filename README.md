# 121GW for Android

Free, from the release page (not in the Play Store): see [INSTALL.md](INSTALL.md).

<p align="center">
  <img src="docs/android-1-live.jpg" alt="LIVE: the reading as the meter's seven-segment display with symbols and bargraph, statistics, trend and the meter's keys" width="250">
  <img src="docs/android-2-scope.jpg" alt="SCOPE: the readings on a scope grid with time base, stop and cursors" width="250">
  <img src="docs/android-3-meter.jpg" alt="METER: firmware and bootloader versions, the update check, settings and clock" width="250">
</p>

Taken on the Android emulator (Pixel 9, Android 16), not connected to a meter.

The companion of [121GW-Open-Firmware](https://github.com/zombu4/121GW-Open-Firmware) as a native Android app (Kotlin,
Jetpack Compose, Android Bluetooth LE): the same app as [the iPhone app](https://github.com/zombu4/121gw-companion),
ported part by part (the source of each part is named at the top of its file), with the same pages and look. Free: no
account, no ads, no in-app purchases, no data collected ([privacy policy](PRIVACY.md)).

Status: beta. Built and tested on the emulator; not yet tried with a meter on an Android phone. Please report how it
works for you at https://github.com/zombu4/121GW-Open-Firmware/issues.

## What it does

| | |
|---|---|
| Live | the reading drawn as the meter's seven-segment LCD with the decimal point and unit of every mode and range (with the current clamp of firmware F-1.35 set, DCV, ACV, DCmV and ACmV show A or mA as the meter does), the small display, the symbols and the bargraph; statistics; derived values (REL %, 4-20 / 0-20 mA loop %, Pt100 / Pt1000 temperature, a limit test); a minute of trend; the meter's keys (touch and hold for a long press) |
| Scope | the last 6000 readings on a scope grid with a time base from 10 s to 10 min, stop / run, two cursors |
| Log | CSV recording (comma or semicolon format) with a trigger: every reading, every interval, on change, on a limit verdict change or on voice; voice notes recognised on the phone only, in a `note` column of the reading's row; the recordings to share or delete |
| Card | the meter's SD card on the page Ld-bt (from F-1.33 the app shows that page itself for each operation and the page before again afterwards; the meter settings then work on any screen): list, download (CRC-32 checked), delete, free space, sync to a folder, format |
| Meter | firmware and bootloader versions, the update notice, every published release to install, a `.bin` file of your own, the clock (NTP sync), the meter's SETUP settings, the transfer diagnosis, a shareable diagnosis report |
| Module | on the Meter tab, only for an old BLE112 module with our module firmware: its state and settings (name, transmit power, speed), a backup of its flash and the install of a module firmware file through the meter's debug wires; a speed change and an install need firmware F-1.51 built with BLE_BAUD_PROBE = 1 |
| Updates | over Bluetooth through the two-part bootloader's update mode, or through the SD card with EEVblog's bootloader; release archives checked against their published SHA-256 |

The meter accepts one Bluetooth connection at a time: close the desktop companion or any other Bluetooth app for the
meter first. Turn Bluetooth on at the meter with a long press of PEAK. The connection and a recording keep running in
the background (a notification shows it).

## Layout

    meter121kit/   the protocol (Kotlin, no Android dependency; its tests run on the JVM), ported from Meter121Kit
    app/           the Android app: link (Bluetooth LE, NTP, voice notes), model, service, views

## Build

JDK 21 and the Android SDK (platform 36). `./gradlew :meter121kit:test` runs the protocol tests;
`./gradlew :app:assembleDebug` builds `app/build/outputs/apk/debug/app-debug.apk`.

## Licence

See [LICENSE](LICENSE): free for personal, school and non-profit use; no sale or bundling except by the copyright
holder and EEVblog.
