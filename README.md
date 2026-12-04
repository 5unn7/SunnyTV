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

## Android Auto (developer mode, sideloaded)
SunnyTV can also mirror the phone straight onto the Android Auto screen. Google Play does not allow this,
so it works only with a sideloaded APK and Android Auto developer settings:

1. Install the SunnyTV APK on the phone (allow installs from your browser or file manager).
2. Open Android Auto settings on the phone, tap **Version** 10 times, and confirm to turn on developer mode.
3. In the top-right menu open **Developer settings** and turn on **Unknown sources**.
4. Connect to the car (or the Desktop Head Unit emulator). SunnyTV appears in the Android Auto app bar.
5. Open SunnyTV on the phone, tap **Mirror to Android Auto**, and accept the screen-capture prompt.

How it works: `auto/SunnyCarAppService` uses the Car App Library navigation template, the only template that
gives an app the full car surface. `auto/ProjectionHolder` points a mirrored `VirtualDisplay` of the phone at
that surface, so there is no encoding and almost no lag. Phone audio plays through the car as usual.
Touch on the car screen is not passed to the phone yet.

### Play on car
The **Play** tab plays a link, a video from the phone, or a web page (YouTube links open as an embed)
on the car screen through SunnyTV's own player (`auto/CarPlayer.kt`). It draws on a private display
backed by the car surface, so the phone stays free for other apps and nothing else reaches the car.
Share a link or video to SunnyTV from any app to play it. Video fills the whole car screen by default
(edges cropped); **Fit** shows the full frame. Mirroring fills the screen when the phone is in landscape. Taps and scrolls on the car screen go to the page.

### Privacy
- **One app (default, Android 14+):** the system picker shares a single app, so notifications and the status bar never reach the car. If that app is covered or closed, the car screen pauses.
- **Whole screen:** notifications can show on the car. Android 15 and newer hides most notification text while the whole screen is shared, but some phone brands change this. For full control, turn on **Mute notifications**: Do Not Disturb (alarms only) runs while casting and is restored on stop. It asks for Do Not Disturb access the first time only.
- **Chats never cast:** with Usage access allowed, SunnyTV watches which app is on top. A chat app (WhatsApp, Messages, Telegram, Signal and others, plus any SMS app) pauses the car screen with a privacy card until you leave it. See `privacy/`.

Test without a car: Android's Desktop Head Unit (DHU) from the SDK Manager ("Android Auto Desktop Head Unit
Emulator") shows the Android Auto screen on your computer with the phone plugged in over USB.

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

## Showing in Android Auto (17.x and newer)

Android Auto now lists Car App Library apps only when Android records them as installed
from Google Play. Unknown sources no longer covers them. SunnyTV handles this itself:
Settings > Show in Android Auto reinstalls SunnyTV through the system installer with
Play as the installer name. If the phone drops that mark, SunnyTV pairs once with
Wireless debugging (Android 15+) and launches the installer as the shell user, like
UnknownAuto does with Shizuku. In-app updates use the same route.
Credits: UnknownAuto (MIT) for the install approach, libadb-android (Apache-2.0).
