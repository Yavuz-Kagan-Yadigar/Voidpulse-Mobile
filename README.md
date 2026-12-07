# VoidPulse Mobile

VoidPulse is an advanced music player built for OLED screens and touch input.
This repository is the Android port, written in Kotlin with Jetpack Compose.

- Parametric EQ, compatible with Poweramp, with JSON import and export
- Sox resampler and adaptive sample rate: the app probes what the output
  device supports and, when the file's rate is supported, plays it untouched.
  Otherwise it resamples with the built-in soxr resampler.
- Hi-Res Output (bit-perfect path) with an optional exclusive MMAP output
- Limiter, headroom and stereo width controls
- Crossfade between tracks and fade in/out, with visualization animation
- Sleep timer
- Batch cover, lyrics and tag fetching from the internet, embedded into the
  music files
- Local and fetched synced (LRC) and plain lyrics
- Widget for the home screen, with its own settings screen
- OLED burn-in protection overlay with an optional auto timer
- Universal accent color and corner radius
- Dark/light/system theme
- List and gallery view modes with adjustable sizes
- Touch-optimized scrolling with a hold context menu
- Toggleable spectrum visualization with custom inertia, multiple styles and
  logarithmic/linear scale
- Visualization delay to match timing with Bluetooth headphones / DACs
- Toggleable cover art, optionally tinted with the accent color
- Basic tag and lyrics editing
- M3U8 and folder playlist support
- Toggleable playlist queue with drag & drop

## Download

APKs are attached to the [releases](https://github.com/Yavuz-Kagan-Yadigar/Voidpulse-Mobile/releases).
Every tag whose name starts with a digit (for example `0.1.0`) or with `v`
builds a release APK automatically through GitHub Actions.

## Building

Requirements: JDK 21, Android SDK with platform 37, NDK 30.0.15729638 and
CMake 3.22.1.

```bash
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME=$HOME/Android/Sdk
./gradlew assembleDebug
```

The debug APK lands in `app/build/outputs/apk/debug/`.

Release builds are signed when a keystore is provided, either through
`keystore.properties` at the project root:

```properties
storeFile=/absolute/path/to/release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

or through the environment variables `VOIDPULSE_KEYSTORE`,
`VOIDPULSE_KEYSTORE_PASSWORD`, `VOIDPULSE_KEY_ALIAS` and
`VOIDPULSE_KEY_PASSWORD` (this is what CI uses).

## Project layout

| Path | Contents |
|------|----------|
| `app/src/main/java/org/voidpulse/ui` | Compose UI: shell, screens, player bar, sidebar, queue, lyrics, dialogs and settings |
| `app/src/main/java/org/voidpulse/audio` | Audio output, DSP settings, device selection and the bit-perfect path |
| `app/src/main/java/org/voidpulse/dsp` | Biquad filters, EQ presets, limiter, headroom and stereo width |
| `app/src/main/java/org/voidpulse/playback` | Media3 playback service and playback modes |
| `app/src/main/java/org/voidpulse/library` | MediaStore/folder scanning, track model, playlists and cover loading |
| `app/src/main/java/org/voidpulse/viz` | FFT, spectrum engine and visualizer |
| `app/src/main/java/org/voidpulse/lyrics` | LRC parsing and lyric sources |
| `app/src/main/java/org/voidpulse/widget` | Home-screen widget and its settings |
| `app/src/main/cpp` | Native helpers (audio probe, bit-perfect output, soxr, TagLib, EBU R128) |
| `app/src/main/res` | Resources, icons and themes |

## Disclaimer

Entire code is written by AI, I do not suggest to use as reference code. It
might have inefficiencies, bugs, vulnerabilities. Just sharing in case
somebody wants to use it, since most music players do not go well with
touchscreens.

## License

GPL-3.0-or-later. See [LICENSE](LICENSE).
