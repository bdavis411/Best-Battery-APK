# BEST Battery Monitor v6.3 (Multi-Rig Android APK)

US Navy-themed hybrid native Android Bluetooth Low Energy (BLE) monitor for JBD / Xiaoxiang / Mehrpow LiFePO4 smart BMS battery banks (`12V`–`48V`, `2P2S`, `4P`, `4S`, and standalone packs).

## Highlights in v6.3
- **System-Bar Safe Inset Layout:** Prevents Android 14/15/16 status and bottom navigation bars from overlapping bottom tabs.
- **Thread-Safe Native BLE Engine:** Main-thread GATT command queue, 3.5s scan-throttle protection, CCCD descriptor handshake, and permanent hardware MAC auto-reconnect.
- **Native Android `USAGE_ALARM` Siren:** Overnight Low-Wh Reserve Alarms play on Android's dedicated Alarm audio stream even when the phone screen is locked or media volume is muted.
- **Batch Link All Batteries Wizard:** Scan once and bind all battery slots sequentially with live RSSI signal bars.
- **True `12.8V` (`25.6V` / `5,120 Wh`) LiFePO4 Math:** Series-stage bottleneck protection + multi-probe NTC temperature parsing.
- **Remote JBD `0xE1` MOSFET Control & JSON Profile Backup/Restore.**

## Direct APK Download
Once GitHub Actions finishes building, download **`BEST-Battery-Monitor-v6.3.apk`** directly on your phone from:
- **Releases (Direct `.apk` — No Unzip Needed):** `https://github.com/bdavis411/best-battery/releases/latest`
- **Actions Artifacts (`.zip` fallback):** `https://github.com/bdavis411/best-battery/actions`
