# Cocoon for Windows (translation of Cocoon 3.13, `rip.moth.cocoonshell`)

This runs Cocoon's **original code and resources** on Windows. Nothing is rewritten.
The Android app's bytecode is translated to JVM bytecode. It runs on the real Android
framework (Robolectric's `android-all` for SDK 36, plus its native graphics runtime, which
has a Windows x64 build), and the screen appears in a Windows window.

## Building it yourself (bring your own APK)

The original APK is not part of this project and is never shipped with it. To build:

1. Install Java 21 (a JDK, e.g. Temurin 21 from adoptium.net). Nothing else is needed.
2. Double-click `Build-Cocoon.bat` (or drop the APK on it). A window opens, in Cocoon's colours
   and font: it checks for Java (with a link to get it), then **Choose APK...** (or drag the
   APK onto the window), **Build Cocoon** (about 7 minutes the first
   time: it downloads its tools and libraries from Maven) and **Start Cocoon**. Everything is
   made on your PC. Without the window: `.\Build-Cocoon.ps1 -Apk C:\path\cocoon.apk`.
3. Later, start Cocoon with `Cocoon.bat` (or the window's Start Cocoon). Its settings and
   files go in the `data` folder next to it.

The window's font and grub come from `assets for builder\` (Segoe UI and no grub if it is
missing). Neither the Android SDK, jadx, Python nor Rust needs to be installed: the Android API jar is Robolectric's
`android-all` from Maven (the SDK's `android.jar` is used if one is installed), and jadx
comes from Maven, and the build's own helper steps are `tools\bin\cocoon-tools.exe`
(see below). `Make-Shareable.ps1` packs this project's source into
`dist\cocoon-win-builder.zip` for others to build from. It leaves out `build\`, `data\`
(settings, `emulators.json`, logs), the APK path in `gradle.properties` and the optional
`deobf` tool, and it refuses to write the zip if any file mentions this PC's user name, user
folder, computer name or git e-mail (it reads the exe, images and font as bytes too).

### cocoon-tools (Rust)

`tools\rust` is the source of `cocoon-tools.exe`, which does the three steps that used to be
Python scripts (`extract-apk`, `fix-ctors`, `package-inputs`). Its output is byte-for-byte what
the Python versions wrote (checked on all 25,725 smali files, every zip entry and the config);
`fix-ctors` takes about 11 s instead of about 3 minutes. The Gradle task `cocoonTools` rebuilds
it into `tools\bin` whenever Rust is installed, with this PC's folder names replaced in the exe
(`--remap-path-prefix`); without Rust the included exe is used. Rust's usual Windows toolchain
needs Visual Studio's C++ build tools; without them the task uses the GNU toolchain
(`rustup toolchain install stable-x86_64-pc-windows-gnu`), which brings its own linker.

## Pipeline (`gradlew translate`)

| Step | Tool | What it does |
|---|---|---|
| `extractApk` | `cocoon-tools extract-apk` | Pulls dex, assets and the compiled resources (`resources.ap_`, which also carries `assets/`, as an APK does) out of the APK, copying zip to zip so case-only name differences survive on NTFS |
| `decodeManifest` | jadx 1.5.6 (Maven) | Text copy of the manifest (Robolectric reads XML); resources stay binary |
| `baksmali_*` | smali 3.0.10 | Disassembles each dex |
| `fixCtorShortcuts` | `cocoon-tools fix-ctors` | Repairs R8 constructor shortcuts that ART accepts and the JVM rejects (about 5,100 sites). Re-creates the trivial constructors R8 removed, so object types stay exactly as they were |
| `smali_*`, `dex2jar_*` | smali, dex2jar 2.4.39 | Reassembles the dex and converts each one to a JVM jar |
| `packageInputs` | `cocoon-tools package-inputs` | Merges the jars and drops the 16 `android.*` API stubs the dex carried, so the real framework is used. Writes the runtime config |
| `fixFrames` | `translator/` (ASM 9.9) | Recomputes verifier stack maps, fixes interface method references and `Iface.super` calls, makes `new File(parent, "C:\\abs")` nest the way it does on Android, and routes the path argument of every file API call (`File`, streams, `RandomAccessFile`, `Paths.get`) through `WinPaths.map`, so Android paths like `/data/...` or `/sdcard/...` land in the device folders. `File.separator` reads `/`, as on Android, since the app sees Android-form paths (the theme and asset ZIP install checks compare paths with it) |

Check: a CDS dump (`java -Xshare:dump` over every class) reports **0 verification failures**
across all 25,708 classes.

## Host (`gradlew :host:run`)

- `CocoonRunner`: loads the app's own minified Kotlin runtime inside the sandbox. Installs
  manifest content providers (androidx.startup, FileProvider) before `Application.onCreate`,
  the same way a device does. Prepares device storage before the app starts.
- `ActivityStack`: start, finish and back between Cocoon's activities. Intents for other
  apps go to `CocoonSession.external`.
- `HostWindow` / `KeyMap`: the Swing window. Mouse becomes touch, the wheel becomes scroll,
  the keyboard becomes Android key events, and Esc is Back. **F3** shows or hides the
  performance overlay.
- `FrameRenderer`: draws like Android's software renderer. It repaints only the area the app
  invalidated, records the view tree once into a Skia picture, and rasterizes it in parallel
  bands. It rasterizes at the size the window shows, so 1920x1080 layout in a 1280x720
  window costs 1280x720 pixels. The frame goes to the window as a raw pixel copy.
- `PerfStats`: the numbers in the overlay, also printed as `[perf]` lines every 2 s.
- Windows file system:
  - `storage/WinStorage`: Android shared storage (`/storage/emulated/0`, the "primary"
    volume) is `data\storage\emulated\0`. Inside it, `C`, `D`, ... are directory junctions
    to the Windows drives. `primary:C/Users/me/Games` means `C:\Users\me\Games`, both
    through the Storage Access Framework and through plain file paths.
  - `storage/WinDocumentsProvider`: the device's external-storage documents provider
    (`com.android.externalstorage.documents`), backed by the Windows file system. It lists,
    opens, creates, renames, moves, copies and deletes documents.
  - `DocumentPicker`: the system file picker (`OPEN_DOCUMENT_TREE`, `OPEN_DOCUMENT`,
    `GET_CONTENT`, `CREATE_DOCUMENT`) as a Windows dialog. Results are granted and
    persistable, as on a device.
  - `shadows/HostContextImpl`: the app's private data (`/data/user/0/<package>`) is
    `data\app\<package>`, so settings and databases survive restarts.
  - `shadows/HostContentResolver`: persisted folder permissions survive restarts
    (`data\root\data\system\urigrants.txt`).
  - `DeviceFiles`: files the system provides. These are the per-launch boot id
    (`/proc/sys/kernel/random/boot_id`) and the app's reference profile. The JVM compiles
    code as it runs, so the app counts as optimised and the onboarding "Optimise Cocoon"
    step does not apply.
- Media (`cocoon.media` runs outside the sandbox; `cocoon.host.media` holds the native
  halves of Android's media classes). The framework's own Java media code runs unchanged:
  - `Ff`, `Demuxer`, `Decoder`, `AudioConverter`, `VideoConverter`: FFmpeg 7.1 (bytedeco
    builds from Maven Central, LGPL) for demuxing, decoding and conversion.
  - `AudioOut`: the device's audio output, a 48 kHz stereo mixer on the Windows default
    sound device. Each player is a voice. Positions count what has actually been heard.
  - `HostMediaPlayer` (music), `HostSoundPool` (UI sounds), `HostAudioTrack` (PCM streams,
    as ExoPlayer writes them).
  - `HostMediaCodec` + `MediaCodecs`: decoders named `c2.ffmpeg.<format>.decoder` in the
    codec list (H.264, HEVC, VP8, VP9, MPEG-4, AAC, Vorbis, Opus, MP3, FLAC, ...). Sync and
    async (callback) modes, ByteBuffer and surface output.
  - Video: a SurfaceView's surface is a layer under the window, as on Android. Frames
    decoded to it are scaled to its on-screen size and composited under the UI, which
    leaves a hole where the SurfaceView is.
- `cocoon.rt.WinPaths` / `HostDirs`: support code that the translated bytecode calls for
  paths, and the data-folder layout. The app sees Android paths (`/storage/emulated/0/C/Users/...`,
  `/data/user/0/rip.moth.cocoonshell/...`); `WinPaths.map` turns them into Windows paths
  when a file is opened and `WinPaths.unmap` turns Windows paths back when the app reads a
  `File`'s path. Relative paths start at `/`, an Android process's working directory.
- Images: `HostImageDecoder` uses the Windows native runtime's ImageDecoder bindings and
  decodes file-backed sources from memory (the native code cannot decode from a file
  descriptor on Windows). `HostParcelFileDescriptor` / `HostContentResolver` place `file:`
  URIs that the framework opens itself.
- `WindowsEmulators`: Windows emulators in place of the Android emulator apps in Cocoon's
  platform catalogue. Each one found on this PC "installs" the Android packages it stands in
  for (Cemu: `info.cemu.cemu`; Eden: `dev.eden.eden_emulator`, ...), with the activities the
  catalogue starts, so Cocoon offers it as on a device. A game launch intent starts the
  Windows program with the game file (from the intent's data or its ROM extras); Cocoon is
  paused and stopped, and its window minimized, until the emulator exits. The list is
  `data\emulators.json`, written on first start from a search of the usual install folders
  (Program Files, AppData, Downloads, Desktop, Documents, `\Emulators`, `\Games`). Edit
  `exe` or `args` there (`{rom}` = game file, `{core}` = RetroArch core); delete the file
  to search again. On each start, emulators with no `exe` (or whose exe is gone) are searched
  for again, so one installed later is picked up by itself. Known emulators: `host/src/main/resources/cocoon/host/emulators/known-emulators.json`.
  Opening an emulator from Cocoon's app list (no game) starts the program on its own. Each
  Windows emulator is one app-list entry (its first Android package) with the exe's icon;
  its other package names are installed too, so games set to use them still launch.

Data folder (`-Pcocoon.data`, default `data` in this folder):

```
data\app\rip.moth.cocoonshell   app settings, databases, files, cache
data\storage\emulated\0        /sdcard; C, D, ... are junctions to your drives
data\root                       the rest of the device file system (/data/misc, /proc, ...)
```

To reset Cocoon, delete `data\app` and `data\root`. To delete `data\storage` itself, use
Explorer or `rmdir /s`: both remove the drive junctions without touching the drives.

Options:
- `-Pcocoon.apk=C:\path\to\cocoon.apk`: the input APK.
- `-Pcocoon.data=C:\path`: the data folder.
- `-Pcocoon.headless=true`: no window; screenshots go to `build/frames/`.
- `-Pcocoon.script="wait:5000;tap:960,540;key:ESCAPE;shot:name;quit"`: scripted input.
  `intent:pkg/.Activity|data-uri|EXTRA=value` starts an activity from the app (as a game
  launch does). `-Pcocoon.script=@C:\steps.txt` reads the steps from a file (one per line).
- `-Pcocoon.pick=C:\folder`: headless answer to the file picker (empty = cancel).
- `-Pcocoon.seconds=N`: exit after N seconds.
- `-Pcocoon.renderScale=0.5`: raster scale when there is no window (default 1).
- `-Pcocoon.motionScale=0.5`: while something animates and a frame at window size takes more
  than 16 ms to raster, frames are rastered at this fraction of the window size and scaled up;
  one full-size frame follows when the motion stops. `1` turns motion frames off.
- `-Pcocoon.onTop=true`: keep the window above other always-on-top windows.
- With `Cocoon.bat`, the same options are `-D` properties: `set COCOON_OPTS=-Dcocoon.data=D:\CocoonData`.
- `-Pcocoon.jfr=build/prof.jfr`: record a Java Flight Recorder profile.
- `-Pcocoon.mediaSelfTest=C:\file.mp4`: before the app starts, decode the file's audio
  through MediaCodec and play it through AudioTrack (a check of the media bridge).
- `gradlew :host:mediaCheck -Pfiles="clip:a.ogg;play:b.ogg,3000;device:2000"`: checks of the
  media engine outside Android (decode, playback, output device).
- `-Pcocoon.audio=device|off|wav:C:\out.wav`: where sound goes (default: the Windows
  default output device). `wav:` records everything the app plays.

## Status

- Input: your APK (`-Pcocoon.apk`, or `cocoon.apk` in `gradle.properties`). All 1,068 resource
  files and 52 assets are present. Media entries keep their original STORED compression.
- Translation: complete. A CDS dump reports 0 verification failures.
- Runs on Windows: `CocoonApp` -> `MainActivity` -> `OnboardingV2Activity`. Onboarding goes
  through language, launcher, play-time tracking, data folder (a Windows folder dialog; the
  app writes to the chosen folder), personalize and organization mode. Progress survives
  restarts.
- Speed: about 53 fps in the live window on animated onboarding screens (it was about
  8 fps). Software rendering at 1280x720 rasterizes in about 8-14 ms over 12 threads. In the
  Theme Store, maximized at 1920x1080, motion frames took scrolling from 17-21 fps (42-57 ms
  per raster, animations at 85% speed) to 28-38 fps (about 11 ms) at full speed. Android time
  follows real time through frames of up to 100 ms.
- Theme Store: themes download and install with their linked asset packs (icon overlays,
  smart folders, sounds, music).
- ROMs: per-platform ROM folders are scanned (Settings > Library & data > Platforms >
  platform > Add new ROMs folder, then Rescan games), and games launch in the Windows
  emulator: a Wii game (.wbfs) booted in Dolphin 2609 from Cocoon, and Cocoon came back when
  Dolphin closed.
- Video and sound: the startup splash (H.264 1080p60 + AAC, through the app's ExoPlayer)
  plays at 45-50 fps in the live window with its sound. The home screen's video wallpaper
  plays behind the icons, and theme image wallpapers show. Onboarding music (MediaPlayer) and UI sounds (SoundPool) play.
  Audio goes to the Windows default output device with about 60 ms of buffering.

## Not done yet

- MediaMetadataRetriever (video thumbnails and tags) and MediaExtractor are not bridged.
  No encoders (the app records nothing).
- Emulators: tested with a real game in Dolphin only; not yet in Cemu or Eden. A launch whose
  game is only given as a `content:` URI of the app's own FileProvider is not resolved yet.
- The installed-apps view, the Discord SDK DLL, and Vosk.
- Rendering repaints the whole frame each time, because Compose invalidates its whole view
  in software mode. Hardware-style display lists (RenderNode) would cut that further.
