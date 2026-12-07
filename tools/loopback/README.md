# Loopback rig

Measures what actually comes out of the tablet, so claims about the output path
are readings rather than opinions.

The tablet plays a generated test signal; this machine records what arrives and
compares it with the source. Nothing here needs sample alignment — every
measure is a level, a ratio of levels or a magnitude spectrum, all of which
survive an unknown delay and an unknown overall gain.

## The capture link

Any PipeWire node that carries the tablet's audio into this machine works. Two
that have been used:

- **Analogue line-in.** The honest one, but it needs a *line* input. A laptop's
  3.5 mm combo jack is not one: with a 3-pole (TRS) cable the jack's microphone
  contact is shorted to ground by the plug's sleeve, and the codec reports the
  plug as headphones (`Headphone Jack: on`, `Mic Jack: off`). Measured on the
  ALC257 in this machine: a 1 kHz/−6 dBFS tone from the tablet produced nothing
  above the input's own 47 Hz hum. Retasking the headphone pin as an input is
  not available either — its `Pincap` is `OUT HP EAPD Detect`, with no `IN`.
  A USB interface with a line input, or a TRS→TRRS adapter that feeds the mic
  contact, is what this needs.

- **Bluetooth A2DP.** Pair the tablet to this machine as an audio *source*
  (`bluez_card…` profile `audio-gateway`). PipeWire then exposes the decoded
  stream as a node, and recording it is a digital capture of what the tablet's
  audio HAL produced — no analogue noise, no level calibration. What it costs
  is the codec: aptX is lossy, so the noise and distortion floors below
  (≈ −80 dB THD, ≈ −65 dB THD+N) belong to the link and not to the tablet.
  Read the *difference* between two captures, never one figure alone.

  The node only exists while something is streaming, which is why `run.sh`
  starts playback before the recorder and why every signal begins with eight
  seconds of digital silence.

## Use

```sh
python3 gen_signals.py ./signals              # writes the WAVs
adb push signals/*.wav /sdcard/Music/vp_loopback/
adb shell content call --uri content://media/external --method scan_volume

pactl list short sink-inputs                  # find the capture node
export VP_CAPTURE_TARGET=bluez_input.24_F0_D3_A4_73_98.2
export VP_SIGNAL_DIR=./signals VP_OUT_DIR=./captures

./run.sh --signal left_1k_48k --mode neutral    --measure crosstalk
./run.sh --signal left_1k_48k --mode bitperfect --measure crosstalk
```

Modes, which `run.sh` sets through the debug-only `LoopbackReceiver`:

| mode | output | VoidPulse's own DSP |
| --- | --- | --- |
| `default` | AudioTrack | as the user left it |
| `neutral` | AudioTrack | every stage off |
| `bitperfect` | AAudio (`BitPerfectAudioOutput`) | every stage off |

`neutral` is the control: whatever a capture still shows in that mode was done
by something outside the app.

**`--mode neutral` and `--mode bitperfect` write to the real settings store**
— they switch the app's EQ, limiter, loudness, stereo expander, balance and
preamp off, and leave them off. The EQ *curve* survives; the switches do not.

## What the measures mean

| measure | reads | what it catches |
| --- | --- | --- |
| `level` | per-channel RMS and peak | overall gain, a channel that is not there |
| `crosstalk` | right-channel tone on a left-only file | virtualisers, stereo wideners, "3D" effects — the most telling one |
| `thd` | harmonics 2–9 and the residual | non-linearity |
| `response` | sweep spectrum over the source's, in ⅙-octave bands | an OEM EQ curve, as tilt |
| `steps` | six tone levels and the silence between them | compressors and AGC, which cannot keep the spacing |
| `imd` | products of 997 Hz + 5 kHz | anything non-linear that harmonics alone miss |

## Results on the SM-X207 (Galaxy Tab A8), Android 14, over A2DP/aptX

Measured 2026-08-19, media volume at maximum.

**The device cannot do bit-perfect at all, by any of the three mechanisms.**

- Every AAudio open returns `SHARED`, whatever is requested: the format
  (`I16`/`Float`) × sharing (`EXCLUSIVE`/`SHARED`) × performance
  (`LOW_LATENCY`/`NONE`) sweep in `AudioProbe.fullReport` is uniform, and the
  granted performance mode is always `NONE` with a 979-frame burst.
- `AudioManager.getSupportedMixerAttributes()` returns *nothing* for every
  output — speaker, Bluetooth SCO, A2DP. Android 14's own bit-perfect path
  (`MIXER_BEHAVIOR_BIT_PERFECT`) is therefore unavailable too. This is the
  mechanism that actually decides `EXCLUSIVE`; asking Oboe for it is only a
  hint.
- `Oboe::isMMapSupported()` is false, so MMAP read-backs on this device are
  inconclusive rather than negative.

**What the bit-perfect switch does deliver here.** A left-channel-only 1 kHz
tone, right channel digital silence:

| mode | left | right | crosstalk |
| --- | --- | --- | --- |
| `default` (user's settings) | −22.7 dBFS rms | −44.4 dBFS rms | −21.7 dB |
| `neutral` | −20.0 dBFS rms | −127.0 dBFS rms | below the floor |
| `bitperfect` | −20.0 dBFS rms | −126.8 dBFS rms | below the floor |

The −21.7 dB in `default` is *VoidPulse's own* chain — the stereo/balance stage
as it was configured, with a ~2.7 dB preamp cut alongside it. In bit-perfect
mode the sink logs `peak 0.50116 -> 0.50116 (+0.00 dB)` on every buffer: the
chain is provably transparent, and a digitally silent channel stays digitally
silent through the whole app.

**Samsung's Dolby could not be shown to affect the A2DP path either way, and
neither could the choice of output.** Four sweeps, all in one session:

| | `neutral` | `bitperfect` |
| --- | --- | --- |
| Dolby off | 1.94 dB | 1.96 dB |
| Dolby on | 1.79 dB | 2.19 dB |

(spread over 100 Hz–10 kHz). All four sit within ±0.4 dB of each other, which is
this link's run-to-run scatter — so on A2DP neither the Dolby switch nor the
output path moves the response. Channel separation and THD agree too: right
channel at −127 dBFS on a left-only file and THD −80 dB in every mode.

**Two earlier versions of this section were wrong, in opposite directions**, and
the reason is worth keeping. The first claimed Dolby was absent (measured with
the switch off — it proved nothing). The second claimed Dolby was present and
unbypassed, from a ~2 dB tilt read against a **0.13 dB sweep taken in an earlier
session**. The tilt turned out to be in all four of the same-session sweeps: it
belongs to whatever the Bluetooth link had negotiated that day, not to Dolby.

The rule that follows: **only compare captures taken in one session, with the
link untouched between them.** A number from yesterday is not a control. The
`--mode` flag exists so an A/B costs two minutes; there is no reason to reach
for an old figure instead.

What remains unmeasured is the wired and USB paths, where Samsung's DAP may
behave differently and where this machine has no way to listen.

**AudioFlinger applies the media volume as a track gain.** At volume index 12
the dump shows `G db -1.9 / L Vol 0.799988` on the track. A path that does not
touch the samples still needs the volume at maximum.

## What comparing against Poweramp found

Poweramp's "Hi-Res Output" is on this device too, so it is the obvious control
for "is this ceiling ours or the hardware's". Both players, same file, same
Bluetooth route, read out of `dumpsys media.audio_flinger`:

| | VoidPulse (bit-perfect) | Poweramp (hi-res) |
| --- | --- | --- |
| API (`dumpsys audio`) | AAudio | AAudio |
| thread | `AudioOut_95`, MIXER | `AudioOut_95`, MIXER |
| `BitPerfect` flag | false | false |
| format | PCM_16 | PCM_16 |
| output rate for a 48 kHz file | **48000** *(before the fix below)* | **44100** |
| buffer | 1950 frames | 1796 frames |
| session | none requested | allocated |

So Poweramp is not getting an exclusive or bit-perfect path here either — the
ceiling is the hardware's. But the rate column was a real defect on our side,
and it took Poweramp to expose it:

**The output thread for the A2DP device runs at 44100 Hz** (`Sample rate: 44100
Hz` on `AudioOut_95`). Poweramp opened its output at 44100 and resampled the
48 kHz file itself. VoidPulse opened at 48000 — a rate the device genuinely
*declares* — and AudioFlinger quietly resampled it down, which is precisely the
thing this project does not allow anyone else to do.

The cause was `OutputRatePolicy` trusting `AudioDeviceInfo.getSampleRates()`.
That list (`44100,48000,88200,96000`) is what the device *supports*, not what
its output is *running*; `PROPERTY_OUTPUT_SAMPLE_RATE` is no help either, since
it reports the primary output (48000) and not the routed one. The rate that can
be trusted is what AAudio grants for an **unspecified** request —
`AudioProbe.nativeOutputRate()` — because an unspecified request is answered
with the output's own rate instead of being echoed back.

After the fix, on the same file and route:

```
VoidPulseRate: 48000 -> 44100 (routed output's own rate; device declares
               44100,48000,88200,96000, mixer property 48000)
VoidPulseBitPerfect: output open: 44100 Hz 2ch ... framesPerBurst=882
VoidPulseRate: adaptive on: 44100 plays untouched (output is at 44100 Hz)
```

and the whole chain measures flat: **±0.13 dB over 100 Hz–10 kHz** (sweep, soxr
48→44.1 plus aptX), channel separation still below the measurement floor, THD
−80 dB / THD+N −65 dB — the aptX link's own numbers.

## What the path does to the samples, per case

Rule: soxr converts the rate when the rate has to change, and nothing else
touches anything. What follows is the log line for each case, on the device
whose output runs at 44100 Hz.

| source | sink | output stream |
| --- | --- | --- |
| 16-bit / 44.1 kHz | `pcmEncoding=2 -> out 2 -> rate passthrough` | **I16**, 44100 — the file's own words reach the DAC |
| 16-bit / 48 kHz | `pcmEncoding=2 -> out 4 -> soxr 48000->44100` | **FLOAT**, 44100 |
| 24-bit / 96 kHz | `pcmEncoding=4 -> out 4 -> soxr 96000->44100` | **FLOAT**, 44100 |

Two things had to change for that table to be true:

- **24-bit sources were being truncated before we saw them.** With
  `setEnableFloatOutput(false)`, Media3 asks the decoder for 16-bit; a
  24-bit/96 kHz FLAC arrived at the sink as `pcmEncoding=2`. Float output is on
  now, and the same file arrives as `pcmEncoding=4` with a peak of exactly
  0.50000 — the −6 dBFS it was written at. 16-bit material is unaffected;
  Media3 only takes the float path for encodings it calls high resolution.
- **Resampled audio was being rounded back to 16 bits.** Once soxr has run the
  samples are not the file's samples any more, so there is nothing left to be
  bit-perfect about — and rounding them to 16-bit words discards precision the
  resampler just produced. The sink now hands the output stage float whenever
  soxr is in the path, and the AAudio stream opens as `format=FLOAT`. When soxr
  is *not* in the path it still hands over the source's own encoding, which is
  what keeps the first row of the table honest.

## Can the stream just be opened at the file's rate?

It can, and on this device that buys nothing but a wrong number on a screen.

Forced to 96 kHz (`Output rate` → 96.0, or `--ei force_rate 96000`) with a
24-bit/96 kHz FLAC, the stream really does open there:

```
BitPerfect: open: 96000 Hz 2 ch FLOAT ... burst=1920 buffer=3900
track:      7486 yes ... SRate 96000 ... FrmCnt 3900
```

and the output it is playing through has not moved:

| thread | rate | device |
| --- | --- | --- |
| `AudioOut_D` | 48000 | — |
| `AudioOut_15` | 48000 | — |
| `AudioOut_95` | **44100** | `AUDIO_DEVICE_OUT_BLUETOOTH_A2DP` ← our track is here |
| `AudioOut_9D` | 44100 | (duplicating) |

No 96 kHz output thread is created, so AudioFlinger resamples 96000 → 44100
inside the mixer. The stream reports 96 kHz, the hardware plays 44.1 kHz, and
the conversion is done by the resampler we are trying to keep out of the path
— strictly worse than letting soxr do it. This is the same trap `AudioProbe`
warns about, now with the AudioFlinger side of the evidence.

Android gives an app no way to make an output run at a chosen rate. The
platform reconfigures one only where the HAL declares a matching profile, which
is what `getSupportedMixerAttributes()` reports and what `PreferredMixer` asks
for — a USB DAC, typically. This tablet offers none, and over A2DP the link
itself is at 44.1 kHz (aptX carries 44.1/48 and nothing above), so 96 kHz
cannot cross it at any setting.

The `Output rate` control therefore exists as an override, not as a hi-res
switch, and both the log and the settings sheet name what is actually
happening:

```
W VoidPulseRate: forced 96000 Hz while the routed output runs at 44100 Hz:
  soxr converts 96000 -> 96000 and AudioFlinger then resamples 96000 -> 44100.
  Two conversions, one of them not ours.
```

## Files

## Stress

`./stress.sh [rounds]` plays every rate in turn, pauses and resumes between
them, changes rate back to back with no settling time, moves the configuration
while something is playing, and does the whole thing again from a cold start.
Then it reads the log for the four things that must never happen: a crash, an
ANR, a player error, or an output that failed to open.

It earned its keep immediately. Four bugs it found, none of which showed up in
single-file testing:

- **`AudioTrack write failed: -6` on every rate transition.** Granting a mixer
  preference reopens the output, which disconnects *every* stream on it --
  including the one Media3 is still draining from the previous track. Surfacing
  that as a write error killed the renderer. The stream is now rebuilt in place
  in native code, ring intact, and the writer never learns it happened.
- **A 10-second ANR.** The rate probe had been moved off the audio thread and
  onto `Dispatchers.Main.immediate`, where opening an AAudio stream blocks the
  thread that draws. It runs on IO now.
- **`granted=false`, silently.** Device ids re-enumerate on every
  reconfiguration -- seven different ids for one DAC inside an hour -- so the
  preference was being asked for on an id that no longer existed and the rate
  never changed. The device is re-resolved against the live list first.
- **Distorted audio at the wrong speed.** Enabling float output -- the only way
  to keep a 24-bit file 24-bit -- exposed a platform bug: Media3 reports
  `pcmEncoding=FLOAT` for material whose decoder still hands over 16-bit PCM.
  Read as float those bytes peak at 3.4e38, and the frame count is halved, so
  it is noise played at the wrong rate. There is no flag that reveals it, so
  `DspAudioSink` now checks the claim against the samples: real audio lives in
  ±1, and 256 samples are enough to tell. A genuine claim logs its peak
  (`FLOAT claim checked over 256 samples, peak 0.5000`) and keeps full
  precision; a false one is read as 16-bit and says so.
- **A 96 kHz file played at 48 kHz.** The rate plan depended on a probe that
  had not landed yet on a cold start. It depends on the persisted capability
  list instead, which is read synchronously before the players are built.

A clean run looks like this (four rounds, USB DAC, 39 rate decisions):

```
=== crashes / ANRs / player errors ===  (none)
=== output opens that failed ===        (none)
=== rate decisions ===
     18 adaptive on: 96000 -> 96000 (the output offers it)
      8 adaptive on: 48000 -> 48000 (the output offers it)
      8 adaptive on: 44100 -> 44100 (the output offers it)
      3 ... fell back while the DAC was not in the device list
=== underruns / stalls ===  0
```

The three fallbacks are deliberate. While a device is re-enumerating the
platform reports the built-in output instead, and a 4-second grace covers the
gap; past that we believe it, because asking a 48 kHz speaker for 96 kHz gets
the track resampled by the system, which is the one thing this player exists
not to allow.

## Files

| file | |
| --- | --- |
| `stress.sh` | the transition stress run described above |
| `gen_signals.py` | writes the test WAVs |
| `run.sh` | one capture: set the mode, play, record, analyse |
| `analyze.py` | the measures; usable on its own against any capture |
| `wavdur.py` | length of a WAV, so `run.sh` can size a capture to its signal |
