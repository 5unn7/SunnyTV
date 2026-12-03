# SunnyTV

Mirror an Android phone to an Android car head unit (or CarPlay Android box) over Wi-Fi, with sound.
One app: pick **Send** on the phone and **Receive** on the head unit.

Plan: see the "SunnyTV: Car Cast & Mirror App Feasibility and Launch Plan" doc.

## How it works
- Phone: `MediaProjection` -> `VirtualDisplay` -> hardware H.264 encoder (`MediaCodec`), plus app audio via
  `AudioPlaybackCaptureConfiguration` (Android 10+). Sent over one TCP socket (`net/Protocol.kt`).
- Head unit: advertises itself with mDNS (`_sunnytv._tcp`), checks a 4-digit pairing code, decodes onto a
  `SurfaceView` (letterboxed for wide screens) and plays PCM audio with `AudioTrack`.
- Free tier: 15-minute sessions and a watermark. Pro (stub in `ProStatus.kt`): no limit, 1080p.

## Build
Open in Android Studio (Ladybug or newer) and run, or `gradle wrapper && ./gradlew assembleDebug`.
Needs JDK 17+ and Android SDK 35.

## Test without car hardware
1. Install on two phones on the same Wi-Fi. One picks Receive, the other Send.
2. Or run the receiver in an Android emulator with a landscape 1024x600 or 1280x720 device profile.
   (Emulator networking: forward port 47123 with `adb forward`/`adb reverse` or use the emulator's bridged network.)

## Status (v0.1, not yet compiled)
Written without an Android SDK in the authoring environment, so the first Android Studio build may need small fixes.

## Next
- Play Billing for Pro
- Auto-reconnect on boot (BOOT_COMPLETED on head unit, saved host on phone)
- AAC audio and A/V sync, adaptive bitrate
- Touch control (Accessibility service), link casting, web receiver, Android Auto parked video
