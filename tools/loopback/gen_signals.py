#!/usr/bin/env python3
"""Test signals for the loopback rig.

Every file is 16-bit stereo PCM WAV, because that is the one encoding the
whole chain -- decoder, sink, AAudio stream, DAC -- can carry without anybody
converting anything. A file at the device's own mix rate (48 kHz here) proves
the untouched path; the 44.1 kHz twins are what make soxr run, so a capture can
tell "we resampled" apart from "AudioFlinger resampled".

The signals are chosen for what they reveal about post-processing, not for
audiophile ritual:

  tone_1k    level and THD reference.
  left_1k    1 kHz on the left, digital silence on the right. Every stereo
             widener, virtualiser and "3D" effect ever shipped leaks the left
             channel into the right; on a clean path the right channel stays at
             the noise floor. This is the single most telling file here.
  sweep      magnitude response -- an OEM EQ curve shows up as tilt.
  steps      the same tone at six levels. A compressor or AGC cannot keep the
             spacing between them; a clean path reproduces it to the dB.
  two_tone   997 Hz + 5 kHz. Intermodulation products at 4003/5997 Hz appear
             only if something nonlinear is in the path.
"""

import argparse
import os
import wave

import numpy as np

FULL_SCALE = 32767.0


def dbfs(db):
    return 10.0 ** (db / 20.0)


def write_wav(path, stereo, rate):
    """stereo: float array (n, 2) in [-1, 1]."""
    clipped = np.clip(stereo, -1.0, 1.0)
    # Rounded rather than truncated: truncation is a half-LSB DC offset, which
    # would show up as a spur in exactly the measurement this file is for.
    data = np.round(clipped * FULL_SCALE).astype("<i2")
    with wave.open(path, "wb") as w:
        w.setnchannels(2)
        w.setsampwidth(2)
        w.setframerate(rate)
        w.writeframes(data.tobytes())
    return path


def fade(x, rate, ms=20):
    """Cosine edges, so the start and stop do not ring the whole spectrum."""
    n = int(rate * ms / 1000)
    if n * 2 >= len(x):
        return x
    ramp = 0.5 * (1 - np.cos(np.pi * np.arange(n) / n))
    out = x.copy()
    out[:n] *= ramp
    out[-n:] *= ramp[::-1]
    return out


def tone(rate, seconds, freq, level_db, channels=(0, 1)):
    t = np.arange(int(rate * seconds)) / rate
    x = dbfs(level_db) * np.sin(2 * np.pi * freq * t)
    x = fade(x, rate)
    out = np.zeros((len(t), 2))
    for c in channels:
        out[:, c] = x
    return out


def sweep(rate, seconds, f0, f1, level_db):
    t = np.arange(int(rate * seconds)) / rate
    # Exponential sweep: constant time per octave, so the whole band gets the
    # same measurement effort and a slow enough rate that the spectrum ratio is
    # a valid magnitude response.
    k = np.log(f1 / f0)
    phase = 2 * np.pi * f0 * seconds / k * (np.exp(t * k / seconds) - 1)
    x = fade(dbfs(level_db) * np.sin(phase), rate)
    return np.stack([x, x], axis=1)


def steps(rate, freq, levels_db, seconds_each):
    parts = []
    for db in levels_db:
        parts.append(tone(rate, seconds_each, freq, db))
        # A short gap so the analyser can find the boundaries without knowing
        # the exact playback start.
        parts.append(np.zeros((int(rate * 0.25), 2)))
    return np.concatenate(parts, axis=0)


def two_tone(rate, seconds, f_a, f_b, level_db):
    t = np.arange(int(rate * seconds)) / rate
    a = dbfs(level_db) * np.sin(2 * np.pi * f_a * t)
    b = dbfs(level_db) * np.sin(2 * np.pi * f_b * t)
    x = fade(a + b, rate)
    return np.stack([x, x], axis=1)


STEP_LEVELS_DB = [-40, -30, -20, -12, -6, -3]


LEAD_IN_S = 8.0
"""Digital silence in front of every file.

The capture cannot start before playback does -- on a Bluetooth link the node
carrying the audio does not exist until something is streaming -- so the
recorder is always a few seconds late. A silent run-up gives it somewhere to be
late into, and the analyser trims it off again. Without it the first tone burst
of `steps` is always half missing, which is indistinguishable from a level
error.
"""


def lead_in(stereo, rate):
    return np.concatenate([np.zeros((int(rate * LEAD_IN_S), 2)), stereo], axis=0)


def build(out_dir, rate):
    os.makedirs(out_dir, exist_ok=True)
    suffix = f"{rate // 1000}k"
    made = []
    made.append(write_wav(
        os.path.join(out_dir, f"tone_1k_{suffix}.wav"),
        lead_in(tone(rate, 20, 1000, -6), rate), rate))
    made.append(write_wav(
        os.path.join(out_dir, f"left_1k_{suffix}.wav"),
        lead_in(tone(rate, 20, 1000, -6, channels=(0,)), rate), rate))
    made.append(write_wav(
        os.path.join(out_dir, f"sweep_{suffix}.wav"),
        lead_in(sweep(rate, 30, 20, min(20000, rate // 2 - 1000), -6), rate), rate))
    made.append(write_wav(
        os.path.join(out_dir, f"steps_{suffix}.wav"),
        lead_in(steps(rate, 1000, STEP_LEVELS_DB, 3), rate), rate))
    made.append(write_wav(
        os.path.join(out_dir, f"two_tone_{suffix}.wav"),
        lead_in(two_tone(rate, 20, 997, 5000, -12), rate), rate))
    return made


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("out_dir")
    ap.add_argument("--rates", default="48000,44100",
                    help="comma separated; 44100 is the one that makes soxr run")
    args = ap.parse_args()
    for rate in [int(r) for r in args.rates.split(",")]:
        for path in build(args.out_dir, rate):
            print(path)


if __name__ == "__main__":
    main()
