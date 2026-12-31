# FPV Latency Cam

[![Build](https://github.com/zuim/fpv-latency-cam/actions/workflows/build.yml/badge.svg)](https://github.com/zuim/fpv-latency-cam/actions/workflows/build.yml)

Measures the glass-to-glass latency of an FPV video link on an Android phone: record, analyse and share in one app.

It uses the method of Joshua Bardwell's [fpv-latency-tool](https://github.com/joshuabardwell/fpv-latency-tool):
film a flashing light and the goggles in one high-speed shot, then count the frames from the first change at the
source to the first change on the display.

![The camera screen: the blue box on a flashing PC monitor, the orange box on the picture in the goggles](docs/camera.png)

The APK is under [Releases](https://github.com/zuim/fpv-latency-cam/releases). It needs Android 9 or newer.

## Measuring

1. **Flash.** Point the FPV camera at a light that goes hard on and off. **Flasher** turns a second
   phone or tablet into one, best in *Color*; on a PC, open [flasher.html](flasher.html) in a browser. Both change color
   every 200 to 300 ms. Another light may be slower, but each phase has to outlast the latency and the display's full change.
2. **Record.** Fix the phone in place, with the source and the goggle screen side by side at the same height.
   Drag the two boxes onto them; pinch or double-tap to look closer, which leaves the recording alone.
   *Meter* sets focus, shutter and ISO for the orange box; after that, change them by hand as needed. Press *Record*, or a volume key, for ten flashes or more. Recording stops after 30 s.
3. **Measure.** Check that the blue box is inside the source and the orange box inside the display, then *Measure*. *Zoom to*
   brings a box up close for fine placing.
4. **Check.** Tap a flash to step through it frame by frame. Move a marker or leave a flash out where needed.
   *Replay* plays the flash in slow motion. The picture shows the time and how long ago the source changed.
5. **Share** a result picture, a CSV table, or both with the video.

Slow-motion videos from other cameras work too: *Import video*, or share one to the app. If the file plays in slow
motion, set the rate it was shot at.

## The camera

The app lists every fixed rate of 60 fps and up that the phone offers to apps, and starts with the fastest. Slower
rates are listed only when there is nothing better.

Android has two ways to record fast. Normal sessions guarantee a manual shutter on most phones but often end at 60 or
120 fps. The constrained high-speed session reaches 240 fps, but there Android lets the camera ignore manual exposure.
So the app does not assume: it asks for two shutter speeds and checks that both the camera's report and the
preview's brightness follow.

| Shown | Meaning |
|---|---|
| Manual ✓ | Shutter and ISO are obeyed |
| Manual ? | The camera reports your values, but the scene was too dark or bright to confirm them |
| Auto, locked | The camera overrides manual values, so exposure is metered and locked; *Brightness* shifts it |

Fast modes can also crash a phone's camera driver ("error 4"), depending on how they are started. The app knows
several ways and tries them in turn, waiting for the camera service to come back in between:

- the main sensor's own camera, past the phone's multi-lens zoom, where the phone answers for it without listing it;
- Android's standard way, with single requests where the driver batches by itself;
- on Xiaomi phones, telling the driver that this is slow motion, which 480 fps needs there;
- with Android's own recorder instead of the app's encoder, and a few more.

It remembers what worked and goes on to the next slower mode when nothing does. Modes above 240 fps are the default
where a way to run them is known (Xiaomi), and elsewhere once picked or found by the camera lab.

The *Camera lab* on the start screen tests this phone's fast modes and writes a report to share. That takes about a
minute. Where none of the usual ways runs the fastest mode, it goes on with some thirty more to find out what breaks
it, which can take ten minutes.

Stabilisation and, where possible, noise reduction are off. The default shutter is as long as a frame allows, because a
short one can miss a flash between two frames. In high-speed modes that is 4 % less than a frame: the sensor needs the
rest, or it slows down.

A phone's own camera app may offer faster modes that the maker keeps from other apps. *Share camera report* on the
start screen lists what a phone really offers.

## Goggles with a black bar

Many goggles light only part of the screen at a time: filmed fast, a black bar runs down the picture. Then every spot
goes dark and bright without anything happening. The app notices this and switches to a detector made for it
(`RollingDetector.kt`). It compares each frame, in color, with earlier ones that had the bar in the same place. The bar
can only darken a spot, so a spot with a new hue, or clearly brighter than ever before, is new picture for certain.

That is why *Color* in the Flasher (blue and yellow) works best there. With a white light, only dark → light is
reliable on such screens. This detector was tested on simulated goggles, not yet on recordings of real ones.

## Accuracy

- The big number counts to the *first change* of the display: 5 % of the way from its old to its new color. The app learns
  both colors from the clip, so any two work. Goggles mirror a little of the source's light at once; that stays below 5 %.
- *Full change* counts to when the display has done 95 % of the way and stays there; LCDs need many milliseconds for that.
  With a black bar there is no such number, and the big one is the first trace.
- Both directions are also shown by themselves, since screens may be faster one way than the other.
- One reading is a whole number of frames: 2.1 ms at 480 fps, 4.2 ms at 240 fps, 8.3 ms at 120 fps. The average of many flashes is finer.
- Dropped frames are found from the timestamps and counted in. A flash that changes just while frames are missing can be
  off by the whole gap, so it is marked and left out of the average; *Count again* overrules that.
- If the display is lower or higher in the picture than the source, the rolling shutter shifts the result. The app
  says by how much when the camera reports its readout time.
- Light → dark readings can be switched on, but are less proven; the default is dark → light.

## Tested on

A Poco F8 Ultra (Android 17) runs 1280x720 at 480 fps, measured 481, and 1920x1080 at 240 fps, both with manual shutter
and ISO. Its camera app's 960 and 1920 fps are 240 and 480 fps with computed pictures in between, so they are no use for
measuring.

Other phones with Android 9 or newer should work at whatever rate they offer to apps, but none has been tried yet.
Without a fast mode, videos from the phone's own camera app can be imported.

## Building

Needs JDK 17+ and the Android SDK (platform 35).

```bash
cd fpv-latency-cam
./gradlew :core:test :app:testDebugUnitTest :app:assembleRelease
```

An APK built from source is signed with your own debug key, so it cannot update one from the releases page.

- `fpv-latency-cam/core/`: detector, frame clock, statistics, export and pixel reading. Plain Kotlin, no Android.
- `fpv-latency-cam/app/`: camera, video decoding and screens. No libraries besides Kotlin's own.

`RollingDetectorTest` checks the black-bar detector on simulated goggles of 60 to 144 Hz. `DetectorParityTest` compares the detector with the original's output on Bardwell's reference library, frame by frame.
`fpv-latency-cam/tools/make_fixtures.py` rebuilds its data.

## Credits

The typeface is Barlow Condensed by Jeremy Tribby (SIL Open Font License, `fpv-latency-cam/licenses/`).

The detector (`core/.../Detector.kt`) is a port of `core/detect_v1.py` from fpv-latency-tool by Joshua Bardwell, and the
test data in `core/src/test/resources/reference` is derived from that project's reference library. Its `pyproject.toml`
declares the MIT licence. This app is not affiliated with him.
