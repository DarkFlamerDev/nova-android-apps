# NOVA Android Apps

Futuristic Android APKs built for Android 7–14 (`minSdkVersion 24`, `targetSdkVersion 34`, APK Signature Scheme `v2 + v3`).

## Direct APK Downloads (Latest Release: [`v2.2-latest`](https://github.com/DarkFlamerDev/nova-android-apps/releases/tag/v2.2-latest))

| App | Version | Size | ABI | Direct Download |
| --- | --- | --- | --- | --- |
| **Glow Calculator** | `v1.1` (`versionCode 2`) | `85 KB` (`86,912 B`) | Universal | [GlowCalculator-v1.1.apk](https://github.com/DarkFlamerDev/nova-android-apps/raw/v2.2-latest/releases/GlowCalculator-v1.1.apk) |
| **CHRONOS 2129 (2027 Calendar)** | `v2.0` (`versionCode 2`) | `101 KB` (`103,296 B`) | Universal | [NeonCalendar2027-CHRONOS-2129-v2.0.apk](https://github.com/DarkFlamerDev/nova-android-apps/raw/v2.2-latest/releases/NeonCalendar2027-CHRONOS-2129-v2.0.apk) |
| **NOVA PLAY (LibVLC Video & Audio Player)** | `v2.2` (`versionCode 10`) | `23.3 MB` (`24,482,144 B`) | `arm64-v8a` | [NovaPlay-v2.2-LibVLC-arm64.apk](https://github.com/DarkFlamerDev/nova-android-apps/raw/v2.2-latest/releases/NovaPlay-v2.2-LibVLC-arm64.apk) |

## Checksums (SHA-256)

```text
5e41570166d6a622f27740df0a78036633ae26d3f027dfdbf2d26ae74407bd92  GlowCalculator-v1.1.apk
e4f23b3f1c9fb72183c65f55cda498721cc8d4ff53b25c1c3c06965103aeabf5  NeonCalendar2027-CHRONOS-2129-v2.0.apk
a92f4554521909b45b94ad58890523f424b4eadaf7901e44ccb0adfec50e844c  NovaPlay-v2.2-LibVLC-arm64.apk
```

## Apps & Source Structure

- [`releases/`](releases/) — Signed latest APK builds (`v2 + v3` verified, same keystores so existing installs update cleanly in-place).
- [`glow-calculator/`](glow-calculator/) — Package `com.antigravity.glowcalculator`. Neon-styled calculator with glowing lighting effects and haptic feedback.
- [`chronos-calendar-2027/`](chronos-calendar-2027/) — Package `com.antigravity.neoncalendar2027` (**CHRONOS 2129**). Futuristic 2027 calendar with animations, VFX, sonar highlights, and interactive themes.
- [`nova-play/`](nova-play/) — Package `com.antigravity.novaplay` (**NOVA PLAY v2.2**). Video & audio player powered by `LibVLC 3.7.8` (`arm64-v8a`), supporting `HW+ ↔ SW` switching, `.ASS/.SSA/.SRT` subtitles, `5-Band EQ`, stream intents (`http/https/rtsp/rtmp/mms`), orientation-aware layout, and the interactive `Developer by "Ravi Kush"` card.

> **Notes:**
> - Signing keystores (`*.keystore`), `build/` outputs, and `*.idsig` files are strictly excluded from Git.
> - `nova-play/libs/` (`libvlc-3.7.8.jar` and `arm64-v8a/*.so` from `libvlc-all:3.7.8`) is excluded from Git to keep source clean; the compiled `arm64-v8a` APK is included in `releases/NovaPlay-v2.2-LibVLC-arm64.apk`.
