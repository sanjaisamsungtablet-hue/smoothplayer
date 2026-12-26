# Smooth Player

Android 8.0+, 64-bit ARM phones. Video engine: libmpv.

## Build the APK
- GitHub: push this folder to a repository, open Actions > Build APK, download SmoothPlayer-apk.
- Android Studio: open this folder, then Build > Build APK(s).

## Notes
- Not yet compiled or run on a device.
- Interpolation blends frames to 60 Hz; it is not motion-estimated.
- HDR output is experimental (Android 13+).
- Tuned for vivo T4x 5G: AV1 is decoded in software; 60 Hz is requested during interpolation.
