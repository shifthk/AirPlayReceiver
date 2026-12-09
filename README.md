# AirPlay Receiver for Android

Lets an iPhone or iPad mirror its screen (with sound) to an Android phone, tablet or TV box,
using the iPhone's built-in **Screen Mirroring** button. No app is needed on the iPhone.

The AirPlay protocol work (pairing, FairPlay key exchange, stream decryption) comes from
[UxPlay](https://github.com/FDH2/UxPlay), compiled for Android with the NDK. This app adds
Android discovery, decoding and the UI around it.

## How it fits together

```
iPhone ── mDNS ──────────► NsdManager (Kotlin)      advertises _airplay._tcp + _raop._tcp
       ── AirPlay/RTSP ──► UxPlay lib/ (C, NDK)     pairing, FairPlay, AES stream decryption
                               │ video_process (H.264 Annex B)   │ audio_process (AAC-ELD)
                               ▼                                 ▼
                          AMediaCodec ──► SurfaceView       AMediaCodec ──► AAudio
```

| Path | Purpose |
|------|---------|
| `third_party/UxPlay` | UxPlay source (git clone); only `lib/` is compiled |
| `third_party/libplist` | Apple plist library UxPlay depends on |
| `app/src/main/cpp/airplay_jni.cpp` | UxPlay callbacks, MediaCodec video/audio, reconnection housekeeping, JNI |
| `app/src/main/cpp/android_dnssd.c` | Builds the Bonjour TXT records for Kotlin to advertise (replaces UxPlay's own mDNS responder, which would clash with Android's on port 5353) |
| `NativeAirPlay.kt` | Kotlin side of the JNI bridge |
| `NsdRegistration.kt` | Advertises both services via `NsdManager` |
| `AirPlayService.kt` | Foreground service; keeps a stable device ID and key between restarts |
| `MainActivity.kt` / `HomeScreen.kt` | Status UI; full-screen video while mirroring |
| `FloatingMirrorWindow.kt` | The movable, resizable overlay window |
| `VideoSurfaces.kt` | Hands the video between the full-screen view and the floating window |

OpenSSL comes from Google's prebuilt NDK package (`com.android.ndk.thirdparty:openssl`).

## Building

UxPlay and libplist are git submodules, so clone with:

```
git clone --recursive https://github.com/shifthk/AirPlayReceiver.git
```

(or run `git submodule update --init` in an existing clone). Then open the folder in Android
Studio, or from a terminal:

```
gradlew assembleDebug
```

The first build downloads the NDK and CMake automatically. On Windows the build output goes to
`%LOCALAPPDATA%\gradle-builds\AirPlayReceiver\` rather than `app/build/`, because OneDrive locks
files in a synced build folder; the APK is in `app\outputs\apk\debug\` under that. Elsewhere it is
the usual `app/build/outputs/apk/debug/`.

## Using it

1. Put the Android device and the iPhone on the same Wi-Fi network.
2. Open the app and tap **Start Receiver**.
3. On the iPhone: Control Center → Screen Mirroring → pick the Android device.

### Floating window

With **Floating window** switched on (the default), the iPhone appears in a window over whatever
else is open, which suits tablets. It needs the "Display over other apps" permission; the app
links to that setting, and shows the iPhone full screen until it is granted.

- Drag to move; pinch or drag the bottom-right handle to resize. Position and size are remembered.
- Tap for the buttons: full screen, or stop mirroring. Double-tap also goes full screen.
- In full screen, tap and use the top-right button to go back to the floating window.

Debug builds can fake a mirroring session to try the window without an iPhone:

```
adb shell am broadcast -n com.airplayreceiver/.DebugMirrorReceiver --ez on true --ei w 886 --ei h 1920
```

## Limitations

- **No access control**: anyone on the same network can mirror to it while the receiver is running.
- **H.264 only, up to 1920×1080.** H.265/4K mirroring is not advertised.
- **Audio-only AirPlay** (choosing the device as a speaker) uses ALAC, which most Android devices
  can't decode, so it plays silently. Mirroring audio (AAC-ELD) works.
- **AirPlay "video" from apps** (YouTube's AirPlay button etc., which sends a URL rather than
  mirroring) isn't supported.
- No audio/video sync: both are played as soon as they arrive, which keeps latency low.

## License

UxPlay is GPL-3.0 (with LGPL-2.1 parts), so this app as a whole is GPL-3.0. Keeping it for
personal use is fine; if you distribute the APK you must also make the source available.
