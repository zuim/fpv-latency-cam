# Handover: FPV Latency Cam

State of 26 December 2026, version 0.6.2 (versionCode 11). Written so that someone can go on without the earlier
conversation. `README.md` explains the app to its users; this file is about the work.

## The task, in the user's words

> I want to create an app working similarly to Joshua Bardwell's FPV latency measurement app, but on Android directly.
> For this a manual controlled high speed cam is an important step. My phone is a Poco F8 Ultra, but if possible keep it
> universal. The analysis should be done in app and there should be a way to share it.

Added since:

- 480 fps has to work on the Poco. Its own camera app records 720p at 480 fps. The user suggested looking at modded
  Xiaomi camera apps for how they do it.
- Goggles may show a black bar running down the screen while refreshing; detecting by color might help.
- The app should look nicer and more exciting.
- The emulator is too slow and unrealistic: do one broad test pass on the user's phone instead.
- The user asked not to spend more time on tests before this version was packaged.

## Where it stands

| Part | State |
|---|---|
| Analysis, steady screens | Port of Bardwell's detector v1. Same output on all 16 of his reference clips |
| Analysis, black bar | Own detector, chosen automatically. In simulation (color flash both ways, white dark → light) 2,388 of 2,390 readings right at 240 fps, 2,387 of 2,390 at 481. In one H.264 clip measured in the app, 6 of 7 exact, 1 one frame late. **Never seen real goggles** |
| Decoding, review, sharing, import code | Decoding, measuring and sharing ran on an Android 11 emulator. The import screen was never exercised there |
| Camera, normal sessions | Runs on the emulator: metering, manual exposure confirmed by brightness, both recorders |
| Recovery from camera crashes | Emulator: survived the camera driver and service being killed during start, metering and probing |
| **Camera, high-speed sessions** | **Run on the Poco F8 Ultra since 0.5.0**: 720p480 (481 fps, manual exposure obeyed), 1080p240, 1080p120, tele 1080p240. 30 s at 480 fps recorded and measured in the app |
| Measuring at 480 fps on the phone | A synthetic 481 fps clip with known latencies: all 16 readings exact. The user has filmed a PC monitor with `flasher.html` and real goggles (steady picture, no black bar), see below |
| Camera lab | On the Poco: one minute, all six modes on the first try |

All unit tests pass.

## How 480 fps works on the Poco F8 Ultra

Xiaomi 25102PCBEG, device name `myron`, Snapdragon 8 Elite Gen 5 (SM8850), Android 17 (SDK 37). Camera 0 joins the lenses
2, 3 and 4; unlisted but answering are 2 (main sensor alone, 23 mm), 3 (18 mm, 120 fps), 4 (114 mm, 240 fps), 5 (like 0).
`camera-report-0.2.0.txt` and `camera-report.txt` are from before the solution. Four things were wrong:

1. **The driver refused its own first request at 480 fps.** The sensor sends 720 lines there, but the driver's exposure
   metering was set up for 48 rows of 16 lines, 768. In logcat: `ValidateDependenceParams() Input 1280 x 720 ROI 0, 0, 1280,
   768`, then `Execute Failed for IQModule FrontEndAECBE`, then error 4. The private request key **`xiaomi.app.module` =
   172**, which Xiaomi's camera app sends from its slow motion screen, makes it choose a fitting setup. Nothing else is
   needed: no caller name, no batch, no other recorder. Zoom, metering regions and manual exposure do not help.
2. **`CameraEngine` threw away every high-speed result**, on any phone: it compared the session given to the callback with
   its own, but Android passes an inner session there. That was "no picture arrives" at 240 fps.
3. **The joined camera 0 kills the driver whenever a high-speed session closes** (`CHIAECAlgorithmWrapper::QDestroy`), at 240
   fps too. The recording is safe, but the camera is gone for one or two seconds. Sensor 2 and sensor 4 do not do that, and
   Xiaomi's app uses 2 as well, so the single sensor now comes first.
4. **A shutter of a whole frame (1/480 s) slows the sensor to 465 fps.** `CaptureMode.longestNs` keeps 4 % free.

Analysis decodes on one thread and reads pixels on up to four (`VideoFrames.readParallel`): about 1,300 frames a second on
the Poco, four times as fast as before and close to what its decoder does alone. The results are identical.

Also: results come once per 8 frames at 480 fps (about 60 a second), so their rate says nothing about the recording's.
Decoding while the camera runs failed once ("Pending dequeue output buffer request cancelled"); the lab closes it first.

### What the first real goggles showed

Two of the user's clips, blue/yellow at 480 fps, LCD-like goggles without a black bar. Checked frame by frame on a computer.

- **The bare detector reads too early there.** It reports the first trace of any change. The goggles mirror 1 to 2 % of the
  monitor's light at once, and in some flashes the picture first shifts a few percent the wrong way (probably the FPV
  camera's exposure). `ColorChange` therefore takes the display's start from 5 % of the way between its own old and new color
  and keeps the moment of 95 %, the full change, as well (`Flash.full`). The user wants these two and no midpoint; the first
  change matters most, as the goggles' whole screen is never in view. `Detector` itself is untouched, for the parity test.
  `ColorChange` is not used with a black bar.
- Medians, first / full change: clip 12-26-01 dark → light 18.7 / 39.5 ms, light → dark 11.4 / 27.0 ms; clip 12-32-38
  10.4 / 33.3 and 10.4 / 29.1 ms. So the directions can differ, but not in every shot; why is not known. The result screen
  shows each by itself.
- Readings spread over about one 60 Hz video frame, as they should: the flash is not in step with the video.
- The true latency of that setup is not known, so there is no proof of the absolute value yet. Filming two screens with a known offset would give it.
- Boxes on the wrong screens give a time close to the flash interval. `looksSwapped` notices and the app offers to swap them.

The camera screen's boxes are draggable and go with the clip. A closer look scales the preview's view. A magnifier made with
`PixelCopy` does not work: the Poco refuses to copy the high-speed preview (ERROR_UNKNOWN).

### Nothing real is faster than 480 fps

Xiaomi's camera app also offers 960 and 1920 fps. Its log shows that the camera then runs at 240 and 480 fps, with the same
request otherwise, and `XiaomiAlgoMediaInterpolator` makes up the pictures in between. For latency those are worthless: a
computed picture shows a change at a time nobody saw. Lower resolutions do not help: Android offers 480 fps at 1280x720
only and at most 240 fps below it. The sensor's readout alone takes 1.8 ms of the 2.1 ms a frame has.

### PC flasher

`flasher.html` is the app's Flasher as one file for a PC browser, with the page's drawing rate in the corner. Keep its colors
and timing the same as in `FlasherActivity`.

Both flip every 200 to 300 ms since 0.6.2 (500 to 600 before) for more samples in a recording. Checked by cutting the settled
frames out of the user's two clips: the first change reads the same down to 60 ms a phase, the full change down to 100 ms. Do not go
below 167 ms: more than three flashes a second can trigger seizures. Keep the random part, or the flash may lock to the video.

The short flashes brought out a flaw in `RollingDetector`: when the bar's rhythm nearly fits the camera's, some of its positions
are rare, and a cell a little darker or brighter than any remembered one passed for new picture, one or two refreshes early.
Now a cell may go to black, or to 1.2 times its brightest (`BRIGHTER`). In simulation 42 of 4,810 readings were off before, none now.

### The camera skips a batch every few seconds

At 480 and at 240 fps the Poco loses 16.6 ms of frames (one batch: 8 or 4 frames) about every 4 to 6 s. The driver log shows
that they are never captured. It happens without recording and with the preview off screen, so encoder, file writing and
display are not to blame; the cause is unknown. Using the phone meanwhile (screenshots, adb queries) seems to make it worse.
Whether Xiaomi's camera app skips too has not been checked.

Latencies across a gap are right, since `Timing` counts the lost frames. A flash whose source or display changes in the gap
can be off by the whole gap, so `Measurement` leaves it out (`Reading.unsure`) unless the user counts it. Behind a black bar
the change may show only after the gap, so there one refresh (1/60 s) before the display's change counts too. In simulated
black-bar clips with a skip near every flash, no wrong reading of 2,873 counted ones was due to a skip.

### What is known about Xiaomi's side

Read in public repositories; facts only, no code was taken over.

- Xiaomi's camera app uses Android's ordinary high-speed session (type 1). It sends the frame rate with the session
  setup, keeps both outputs attached, and where the driver's batch size is 1 it sends single requests ("super buffer
  mode") instead of Android's batch. It opens with its private preview flag at 1 and sets it to 0 when recording.
- On stock HyperOS the camera *service* writes `clientName` (the calling app) and `MiStreamUsecase` (derived from the
  outputs) into each session. A note from another phone's port says `com.android.camera` is on a white list there. So a
  name set by this app may be overwritten. Modded Xiaomi cameras keep that package name, and mostly run as system apps.
- One port reports that Qualcomm's driver crashes when `clientName` is missing. On stock HyperOS it should not be.
- The rule file for this phone (`ecoMetaExtension.json`) has entries that map other apps to operation 0xff0a and to
  camera role 60, the multi-lens zoom. No rule for high speed was found. That is the reason to try sensor 2 directly.

### What to do next

1. Find out why the two directions can differ, for example by filming black/white too, and check the absolute value against a
   known delay. If goggles with a black bar turn up, check `RollingDetector` with them.
2. 480 fps needs light: indoors it metered ISO 3600 to 4079, the maximum, at the longest shutter.
3. Whether 172 also works on other Xiaomi phones is unknown. If not, the app falls back by itself.

### Probing the driver from a computer

`tools/probe.sh` runs one camera attempt with any settings and prints what the driver complained about, for example
`tools/probe.sh --es cam 2 --ei fps 480 --es keys "xiaomi.app.module=i:172" --es exposure 2000000`. It starts `ProbeActivity`,
which is only in debug builds and only adb may start. `--ez analyze true` runs the analysis on the last recording. To see
what Xiaomi's own app sends, open it and look at "Logical request settings" in `adb shell dumpsys media.camera`.

Not done, ideas only: correcting instead of only stating the rolling-shutter error, German texts, a release signature.

## The code

- `core/` plain Kotlin: `Detector` (Bardwell's v1), `RollingDetector` and `Method` (black bar, automatic choice), `Timing`
  (frame clock, dropped frames), `ColorChange` (first and full change of the display), `Measurement` (edits, statistics, CSV, text), `PixelReader` (regions of decoded frames),
  `ManualProbe` (does the camera obey).
- `app/.../camera/`: `CaptureMode` (what the phone offers), `Recipe` (ways to start a session), `CameraEngine` (the camera
  screen's session with its fallbacks), `ClipRecorder` (own encoder, and Android's recorder), `CameraLab`, `CameraLog`.
- `app/.../video/`: `VideoFrames` (exact frames), `Analysis`, `Clip` (storage). `app/.../ui/`: drawing and look. Activities on top.
- No libraries besides Kotlin's. The tests use JUnit and Robolectric; the latter renders the screens to `app/build/screens`.

Things that cost time:

- After a camera crash the service lists no cameras for seconds, and calls throw. Never ask it anything in a failure path.
- A session is kept unchanged from opening to closing, with the encoder suspended, so exposure cannot jump when
  recording starts. "Split" ways are the exception.
- `DetectorParityTest` has to stay exact. Its constants come from Bardwell's file.
- For the black bar, only a new hue or a brighter spot is proof. A white light going out behind a bar stays unreliable.
- The Poco's report says SDK 37; the app targets 35.

## Building

JDK 17 or newer, Android SDK platform 35 (from `dl.google.com`), then `./gradlew :app:assembleDebug`.

APKs handed out are signed with `signing/debug.keystore`. It is not in the repository: it lies in the maintainer's working
folder and in the GitHub secret `SIGNING_KEY_BASE64`. Keep a backup, since a secret cannot be read back. Without the file Gradle
takes the computer's own debug key; the phone refuses such an APK as an update, and uninstalling deletes the clips. It is not
fit for a store release.

Hand out `./gradlew :app:assembleRelease`: same key as the debug build, so either replaces the other, but Android runs it
faster. `tools/probe.sh` and `run-as` need the debug build.

The repository is `zuim/fpv-latency-cam` on GitHub. `.github/workflows/build.yml` tests and builds every push; a tag
`v<versionName>` also publishes a release with the APK, with notes from `.github/releases/<tag>.md` if there are any. Pull
requests are built without the signing key.

## Licences

Bardwell's `fpv-latency-tool` declares MIT in its `pyproject.toml` but has no licence file; the detector port and the test
data come from it. Checked on 26 December 2026: v1 is still its newest detector (release 0.3.0). `juliensnz/fpv-latency`, a similar iPhone app, is AGPL: nothing was taken from it, keep it that way. The
decompiled Xiaomi apps were read for facts; do not copy from them. Barlow Condensed is under the OFL (`licenses/`).

## Sources

- https://github.com/joshuabardwell/fpv-latency-tool
- https://github.com/amethyst-development/MiuiCamera (decompiled; `sources/P5/Z.java`, methods with "HighSpeed" in their log lines)
- https://github.com/mweinbach/lineage-os-xiaomi17u (`docs/camera-native-hook-20260907.md`, `docs/camera-capture-diagnosis-20260907.md`)
- https://github.com/xt0032rus/proprietary_vendor_xiaomi_myron (this phone's rule files, `proprietary/odm/etc/camera/xiaomi/`)
- https://github.com/spundone/houji-miuicamera-port (changelog: crash without `clientName`)
- https://github.com/At30c/HyOS990 (`docs/micam-adapter.md`: white list, session modes)
- https://github.com/y-g-jiang/Xiaomi17Ultra-lofic-DCG-HDR-Video-8e5-OV50X-drive (an ordinary app using the private keys on the same chip)
- https://github.com/aosp-mirror/platform_frameworks_base (`CameraConstrainedHighSpeedCaptureSessionImpl.java`)
- https://github.com/LeeO86/mxl-avsync (another app's high-speed mode)
