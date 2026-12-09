# Pocket CCTV (prototype 0.1.0)

Initial Android 9+ camera recording prototype for Redmi Note 8.

## Current scope
- Rear camera preview using CameraX.
- Manual start/stop MP4 recording.
- Files saved in app-private internal storage: `files/recordings/`.
- Audio is disabled (no microphone permission requested).

## Build
- Android Studio / Gradle
- JDK 17
- Android SDK 35
- Gradle wrapper 8.7 (generate with `gradle wrapper --gradle-version 8.7`)

Then run:

```bash
gradle assembleDebug
```

APK output: `app/build/outputs/apk/debug/app-debug.apk`

## Important prototype limitations
This is a foreground/manual recording test only. It does not yet implement motion detection, background/foreground-service recording, storage rotation, the local web server, or remote viewing. Keep the app open during recording. Test camera stability and thermal behavior before leaving the phone unattended.
