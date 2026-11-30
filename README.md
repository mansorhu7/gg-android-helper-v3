# GG Helper — Android APK Project (Root)

Native Android (Kotlin) version of **GG Helper** designed to run directly inside a rooted Android emulator (such as LDPlayer) without needing a PC attached.

## How It Works
- Launches `com.gghelper.app.root.RootMemoryService` as **root (UID 0)** via `su` + `/system/bin/app_process` using the installed APK itself as `CLASSPATH` (no NDK required).
- Directly parses `/proc/<pid>/maps` and reads/writes `/proc/<pid>/mem` with 64-bit pointer support for:
  - Exact value scan (`int8`, `int16`, `int32`, `uint32`, `int64`, `float`, `double`)
  - Next-scan refinement (`exact`, `changed`, `unchanged`, `increased`, `decreased`, `greater`, `less`)
  - AOB pattern scanning with `??` wildcards
  - Multi-level pointer chain resolution
  - Periodic conditional value freezing (e.g. `< 5000`) with original-value restore
  - One-tap start/stop for `/data/local/tmp/frida-server`

## Building the APK

### Option 1: Android Studio (Local)
1. Open the `gg-helper-android` folder in Android Studio.
2. Wait for Gradle Sync to finish.
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install `app/build/outputs/apk/debug/app-debug.apk` directly onto your emulator (`adb install app-debug.apk` or drag-and-drop into LDPlayer).

### Option 2: Command Line (Gradle + Android SDK installed)
```bash
gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Option 3: GitHub Actions (No Android Studio Required)
1. Push this folder to a GitHub repository.
2. Open the **Actions** tab and run **Build GG Helper APK** (runs automatically on push).
3. Download the `gg-helper-debug-apk` artifact containing `app-debug.apk` and drag-and-drop it into your emulator.

## Emulator Requirements
- Root access enabled in emulator settings (e.g. LDPlayer → Settings → Other → Enable Root).
- Grant `su` permission when tapping **Connect Root** inside the app.
