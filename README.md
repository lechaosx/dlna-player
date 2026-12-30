# DLNA Player

Play videos from Android apps on a DLNA-capable TV, even an older one
without Chromecast. DLNA Player works as an external player on Android 8
and later. It’s available in English and Czech.

[**Download the latest APK**](https://github.com/lechaosx/dlna-player/releases/latest/download/DLNA-Player-release.apk) · [All releases](https://github.com/lechaosx/dlna-player/releases)

## Play a video

1. Connect your phone and TV to the same network.
2. In your video app, choose **DLNA Player** as the external player.
3. Select your TV. You can control playback from your phone or the TV remote.

To check compatibility, open DLNA Player on its own and tap **Test connection**.
Selecting a device plays a one-minute test clip.

Your phone relays the original HTTP or HTTPS stream, so keep it connected
during playback. Your TV needs to support the video and audio formats.

If your video app runs a streaming server on your phone, let it run in the
background so playback can continue when you lock the screen. In Stremio
2.8 or later, enable **Server → Run in the background**.

If playback stops unexpectedly, tap the **Playback log** clock icon in the
top right to check for errors reading the video source or reaching the TV.

## Build

With Nix on Linux, run `nix develop -c gradle assembleDebug`. The APK lands in
`app/build/outputs/apk/debug/`.

Pushing a tag like `v1.2.3` publishes a signed APK on GitHub Releases. A suffix like `-rc.1` marks a prerelease.

## License

[MIT](LICENSE). The bundled Big Shoulders font is licensed under the
[SIL Open Font License](app/src/main/assets/big-shoulders-ofl.txt).
