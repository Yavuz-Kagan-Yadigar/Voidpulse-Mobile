#!/usr/bin/env python3
"""What a capture says about the path it came through.

The rig: the tablet plays one of `gen_signals.py`'s files, the PC records what
comes out, and this compares the two. Nothing here needs the recording to be
sample-aligned with the source -- every measure is either a level, a ratio of
levels, or a magnitude spectrum, all of which survive an unknown delay and an
unknown overall gain.

What each measure is for:

  level        per-channel RMS. Only useful relative to another capture.
  crosstalk    right-channel level against left, on a left-only file. A clean
               path leaves the right channel at the noise floor; a virtualiser
               or stereo widener puts the tone in it. Loud and unmistakable.
  thd          harmonics 2..9 against the fundamental, plus the residual.
  response     magnitude response from the sweep, in 1/6-octave bands, against
               the sweep's own spectrum. An OEM EQ curve is a tilt here.
  steps        measured spacing between the six tone levels against the
               nominal spacing. A compressor cannot keep it.
  imd          intermodulation products of the two-tone file.

Run it once per capture and diff the numbers between two paths; the absolute
values also carry the noise and distortion of whatever link the capture came
over (Bluetooth aptX is lossy, an analogue line-in has its own floor), so a
single reading proves less than a pair does.
"""

import argparse
import json
import sys
import wave

import numpy as np


def read_wav(path):
    with wave.open(path, "rb") as w:
        rate = w.getframerate()
        channels = w.getnchannels()
        width = w.getsampwidth()
        raw = w.readframes(w.getnframes())
    dtype = {1: np.uint8, 2: "<i2", 4: "<i4"}.get(width)
    if dtype is None:
        raise SystemExit(f"{path}: unsupported sample width {width}")
    data = np.frombuffer(raw, dtype=dtype).astype(np.float64)
    if width == 1:
        data = (data - 128) / 128.0
    else:
        data /= float(2 ** (8 * width - 1))
    return data.reshape(-1, channels), rate


def db(x, floor=1e-12):
    return 20.0 * np.log10(np.maximum(np.abs(x), floor))


def trim_silence(x, rate, threshold_db=-70.0, pad_ms=200):
    """Drop the lead-in and tail so a late `adb` start does not skew the RMS."""
    mono = np.abs(x).max(axis=1)
    win = max(1, int(rate * 0.01))
    env = np.convolve(mono, np.ones(win) / win, mode="same")
    loud = np.nonzero(db(env) > threshold_db)[0]
    if loud.size == 0:
        return x
    pad = int(rate * pad_ms / 1000)
    return x[max(0, loud[0] + pad):max(loud[0] + pad + 1, loud[-1] - pad)]


def spectrum(x, rate, nfft=1 << 16):
    """Averaged magnitude spectrum, Hann windowed, normalised to amplitude."""
    n = len(x)
    if n < nfft:
        nfft = 1 << int(np.floor(np.log2(max(n, 2))))
    hop = nfft // 2
    win = np.hanning(nfft)
    # Coherent gain of the Hann window, so a full-scale sine reads 0 dBFS.
    scale = 2.0 / win.sum()
    acc = None
    count = 0
    for start in range(0, n - nfft + 1, hop):
        seg = np.fft.rfft(x[start:start + nfft] * win) * scale
        power = np.abs(seg) ** 2
        acc = power if acc is None else acc + power
        count += 1
    if acc is None:
        return np.fft.rfftfreq(2, 1 / rate), np.zeros(2)
    return np.fft.rfftfreq(nfft, 1 / rate), np.sqrt(acc / count)


def peak_near(freqs, mag, target, width_hz=15.0):
    sel = np.abs(freqs - target) <= width_hz
    if not sel.any():
        return 0.0, target
    idx = np.argmax(mag * sel)
    return mag[idx], freqs[idx]


def band_energy(freqs, mag, centre, width_hz):
    """Total amplitude in a band, which is what a windowed tone really is.

    A Hann window smears a sine across several bins, so the peak bin holds only
    part of its energy. Reading the peak and calling the rest "noise" is how a
    clean tone comes out with a THD+N above 0 dB -- which is what the first
    version of this did.
    """
    sel = np.abs(freqs - centre) <= width_hz
    if not sel.any():
        return 0.0
    return float(np.sqrt(np.sum(mag[sel] ** 2)))


def measure_level(x, rate):
    out = {}
    for i, name in enumerate(("left", "right")[:x.shape[1]]):
        ch = x[:, i]
        out[name] = {
            "rms_dbfs": round(float(db(np.sqrt((ch ** 2).mean()))), 2),
            "peak_dbfs": round(float(db(np.abs(ch).max())), 2),
        }
    return out


def measure_crosstalk(x, rate, freq=1000.0):
    """Right-channel tone level relative to left, on a left-only signal."""
    fl, ml = spectrum(x[:, 0], rate)
    fr, mr = spectrum(x[:, 1], rate)
    left_peak, found = peak_near(fl, ml, freq, width_hz=60.0)
    right_peak, _ = peak_near(fr, mr, found, width_hz=60.0)
    # The right channel's own floor, away from the tone, so a crosstalk figure
    # can be told apart from "the measurement floor is here".
    away = (fr > 200) & (fr < 18000) & (np.abs(fr - found) > 200)
    floor = np.sqrt(np.mean(mr[away] ** 2)) if away.any() else 0.0
    return {
        "tone_hz": round(float(found), 2),
        "left_dbfs": round(float(db(left_peak)), 2),
        "right_dbfs": round(float(db(right_peak)), 2),
        "crosstalk_db": round(float(db(right_peak) - db(left_peak)), 2),
        "right_floor_dbfs": round(float(db(floor)), 2),
        "above_floor_db": round(float(db(right_peak) - db(floor)), 2),
    }


def measure_thd(x, rate, freq=1000.0, harmonics=9):
    ch = x[:, 0]
    freqs, mag = spectrum(ch, rate)
    fund, found = peak_near(freqs, mag, freq, width_hz=60.0)
    if fund <= 0:
        return {"error": "no fundamental found"}
    # Everything is measured as band energy around each line, so the window's
    # smearing lands in the right place instead of counting as distortion.
    width = 25.0
    fund_energy = band_energy(freqs, mag, found, width)
    parts = []
    total = 0.0
    for h in range(2, harmonics + 1):
        target = found * h
        if target > rate / 2 - 100:
            break
        amp = band_energy(freqs, mag, target, width)
        total += amp ** 2
        parts.append({"harmonic": h,
                      "hz": round(float(target), 1),
                      "dbc": round(float(db(amp) - db(fund_energy)), 2)})
    band = (freqs > 20) & (freqs < min(20000, rate / 2 - 100))
    residual = np.sqrt(
        np.maximum(np.sum(mag[band] ** 2) - fund_energy ** 2, 0.0))
    return {
        "fundamental_hz": round(float(found), 2),
        "fundamental_dbfs": round(float(db(fund)), 2),
        "thd_db": round(float(db(np.sqrt(total)) - db(fund_energy)), 2),
        "thd_percent": round(float(100 * np.sqrt(total) / fund_energy), 5),
        "thd_n_db": round(float(db(residual) - db(fund_energy)), 2),
        "harmonics": parts,
    }


def measure_imd(x, rate, f_a=997.0, f_b=5000.0):
    freqs, mag = spectrum(x[:, 0], rate)
    a, fa = peak_near(freqs, mag, f_a, width_hz=60.0)
    b, fb = peak_near(freqs, mag, f_b, width_hz=60.0)
    ref = max(a, b)
    if ref <= 0:
        return {"error": "no tones found"}
    products = {}
    for name, target in (("f_b-f_a", fb - fa), ("f_b+f_a", fb + fa),
                         ("f_b-2f_a", fb - 2 * fa), ("f_b+2f_a", fb + 2 * fa)):
        if 20 < target < rate / 2 - 100:
            amp, _ = peak_near(freqs, mag, target, width_hz=40.0)
            products[name] = {"hz": round(float(target), 1),
                              "dbc": round(float(db(amp) - db(ref)), 2)}
    return {"tone_a_dbfs": round(float(db(a)), 2),
            "tone_b_dbfs": round(float(db(b)), 2),
            "products": products}


def octave_bands(freqs, mag, per_octave=6, f_lo=20.0, f_hi=20000.0):
    """Energy averaged into fractional-octave bands, which is what a response
    curve means when the excitation is a sweep."""
    edges = [f_lo]
    step = 2 ** (1.0 / per_octave)
    while edges[-1] < f_hi:
        edges.append(edges[-1] * step)
    out = []
    for lo, hi in zip(edges[:-1], edges[1:]):
        sel = (freqs >= lo) & (freqs < hi)
        if sel.any():
            out.append((float(np.sqrt(lo * hi)),
                        float(np.sqrt(np.mean(mag[sel] ** 2)))))
    return out


def measure_response(x, rate, reference, ref_rate):
    """Recorded sweep spectrum over the reference sweep's, in bands."""
    freqs, mag = spectrum(x[:, 0], rate)
    rfreqs, rmag = spectrum(reference[:, 0], ref_rate)
    bands = octave_bands(freqs, mag)
    rbands = octave_bands(rfreqs, rmag)
    n = min(len(bands), len(rbands))
    curve = []
    for i in range(n):
        f, m = bands[i]
        _, r = rbands[i]
        if r <= 0 or m <= 0:
            continue
        curve.append((f, db(m) - db(r)))
    if not curve:
        return {"error": "no usable bands"}
    # Normalised at 1 kHz: an overall level difference between two captures is
    # not a frequency response, and would otherwise swamp the shape.
    ref_band = min(curve, key=lambda p: abs(p[0] - 1000.0))[1]
    curve = [(f, round(float(v - ref_band), 2)) for f, v in curve]
    inband = [v for f, v in curve if 100 <= f <= 10000]
    return {
        "bands": [{"hz": round(f, 1), "db": v} for f, v in curve],
        "deviation_100_10k_db": round(float(max(inband) - min(inband)), 2)
        if inband else None,
        "max_db": round(float(max(inband)), 2) if inband else None,
        "min_db": round(float(min(inband)), 2) if inband else None,
    }


def measure_steps(x, rate, nominal_db, freq=1000.0, tone_s=3.0, gap_s=0.25):
    """Level of each tone burst, and how the spacing survived the path."""
    mono = np.abs(x).max(axis=1)
    win = max(1, int(rate * 0.02))
    env = np.convolve(mono, np.ones(win) / win, mode="same")
    # The quietest burst is 34 dB below the loudest, so the gate has to sit
    # below that rather than at a fixed fraction of the peak.
    gate = db(env.max()) - 45.0
    loud = db(env) > gate
    bursts = []
    start = None
    # Four fifths of a burst rather than half: the capture routinely starts
    # part-way through the first one, and a truncated burst measured as if it
    # were whole is how a clean path comes out looking non-linear.
    min_len = int(rate * tone_s * 0.8)
    for i, on in enumerate(loud):
        if on and start is None:
            start = i
        elif not on and start is not None:
            if i - start >= min_len:
                bursts.append((start, i))
            start = None
    if start is not None and len(loud) - start >= min_len:
        bursts.append((start, len(loud)))

    # A capture routinely runs past the end of the file and catches the start
    # of whatever the queue plays next; the bursts we want are the first ones,
    # in order, and the rest are somebody else's music.
    if len(bursts) > len(nominal_db):
        bursts = bursts[:len(nominal_db)]

    measured = []
    for lo, hi in bursts:
        seg = x[lo + int(rate * 0.3):hi - int(rate * 0.3), 0]
        if len(seg) < rate // 4:
            continue
        freqs, mag = spectrum(seg, rate)
        amp, _ = peak_near(freqs, mag, freq, width_hz=60.0)
        measured.append(round(float(db(amp)), 2))

    # What sits *between* the bursts is the other half of the measurement, and
    # on this rig it turned out to be the more telling half. The file's gaps
    # are exact zeros; anything above the link's floor there is a tail, which
    # is what a dynamics processor releasing sounds like. Measured on the
    # SM-X207: the AudioTrack path leaves the gap ~6-10 dB under the burst it
    # follows, the AAudio path leaves it at digital silence.
    gaps = []
    for (_, end), (nxt, _) in zip(bursts[:-1], bursts[1:]):
        lo = end + int(rate * 0.05)
        hi = nxt - int(rate * 0.02)
        if hi - lo > rate // 50:
            gaps.append(round(float(db(np.sqrt((x[lo:hi, 0] ** 2).mean()))), 2))

    result = {"found": len(measured), "expected": len(nominal_db),
              "levels_dbfs": measured, "gap_rms_dbfs": gaps}
    if gaps and measured:
        # Each gap against the burst before it.
        deltas = [round(float(g - m), 2)
                  for g, m in zip(gaps, measured[:len(gaps)])]
        result["gap_below_burst_db"] = deltas
        result["worst_gap_below_burst_db"] = round(float(max(deltas)), 2)
    if len(measured) == len(nominal_db) and len(measured) > 1:
        # Referenced to the loudest burst, because the path's overall gain is
        # unknown and irrelevant -- the spacing is the measurement.
        rel_measured = [m - measured[-1] for m in measured]
        rel_nominal = [n - nominal_db[-1] for n in nominal_db]
        errors = [round(float(m - n), 2) for m, n in zip(rel_measured, rel_nominal)]
        result["relative_dbfs"] = [round(float(v), 2) for v in rel_measured]
        result["nominal_relative_db"] = rel_nominal
        result["error_db"] = errors
        result["max_abs_error_db"] = round(float(max(abs(e) for e in errors)), 2)
    return result


MEASURES = ("level", "crosstalk", "thd", "response", "steps", "imd")


def main():
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("capture", help="WAV recorded from the loopback")
    ap.add_argument("--measure", default="level",
                    help="comma separated: " + ",".join(MEASURES))
    ap.add_argument("--reference", help="source WAV, required for `response`")
    ap.add_argument("--steps-db", default="-40,-30,-20,-12,-6,-3")
    ap.add_argument("--freq", type=float, default=1000.0)
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--label", default="")
    args = ap.parse_args()

    x, rate = read_wav(args.capture)
    x = trim_silence(x, rate)
    if x.shape[1] < 2:
        x = np.column_stack([x[:, 0], x[:, 0]])

    out = {"capture": args.capture, "label": args.label,
           "rate": rate, "seconds": round(len(x) / rate, 2)}
    wanted = [m.strip() for m in args.measure.split(",") if m.strip()]
    for m in wanted:
        if m == "level":
            out["level"] = measure_level(x, rate)
        elif m == "crosstalk":
            out["crosstalk"] = measure_crosstalk(x, rate, args.freq)
        elif m == "thd":
            out["thd"] = measure_thd(x, rate, args.freq)
        elif m == "imd":
            out["imd"] = measure_imd(x, rate)
        elif m == "steps":
            nominal = [float(v) for v in args.steps_db.split(",")]
            out["steps"] = measure_steps(x, rate, nominal, args.freq)
        elif m == "response":
            if not args.reference:
                out["response"] = {"error": "--reference is required"}
            else:
                ref, ref_rate = read_wav(args.reference)
                out["response"] = measure_response(x, rate, ref, ref_rate)
        else:
            print(f"unknown measure: {m}", file=sys.stderr)

    if args.json:
        print(json.dumps(out, indent=2))
    else:
        print(summarise(out))


def summarise(out):
    lines = [f"{out['label'] or out['capture']}  "
             f"({out['seconds']} s @ {out['rate']} Hz)"]
    lvl = out.get("level")
    if lvl:
        for name, v in lvl.items():
            lines.append(f"  {name:<6} rms {v['rms_dbfs']:>7} dBFS   "
                         f"peak {v['peak_dbfs']:>7} dBFS")
    ct = out.get("crosstalk")
    if ct:
        lines.append(f"  crosstalk  L {ct['left_dbfs']} dBFS -> R "
                     f"{ct['right_dbfs']} dBFS = {ct['crosstalk_db']} dB "
                     f"({ct['above_floor_db']} dB above the right channel's floor)")
    thd = out.get("thd")
    if thd and "error" not in thd:
        lines.append(f"  thd        {thd['thd_db']} dB ({thd['thd_percent']} %), "
                     f"thd+n {thd['thd_n_db']} dB, "
                     f"fundamental {thd['fundamental_dbfs']} dBFS")
        worst = sorted(thd["harmonics"], key=lambda h: -h["dbc"])[:3]
        lines.append("             " + ", ".join(
            f"h{h['harmonic']} {h['dbc']} dBc" for h in worst))
    imd = out.get("imd")
    if imd and "error" not in imd:
        lines.append("  imd        " + ", ".join(
            f"{k} {v['dbc']} dBc" for k, v in imd["products"].items()))
    resp = out.get("response")
    if resp and "error" not in resp:
        lines.append(f"  response   {resp['deviation_100_10k_db']} dB spread over "
                     f"100 Hz-10 kHz (max {resp['max_db']}, min {resp['min_db']})")
        marks = [b for b in resp["bands"]
                 if any(abs(b["hz"] - f) / f < 0.06
                        for f in (50, 100, 250, 1000, 4000, 10000, 16000))]
        lines.append("             " + "  ".join(
            f"{int(b['hz'])}Hz {b['db']:+.1f}" for b in marks))
    st = out.get("steps")
    if st:
        if "error_db" in st:
            lines.append(f"  steps      measured {st['relative_dbfs']}")
            lines.append(f"             error    {st['error_db']} "
                         f"(worst {st['max_abs_error_db']} dB)")
        else:
            lines.append(f"  steps      found {st['found']} of {st['expected']} "
                         f"bursts: {st['levels_dbfs']}")
        if st.get("gap_rms_dbfs"):
            lines.append(f"  gaps       {st['gap_rms_dbfs']} dBFS "
                         f"(worst {st.get('worst_gap_below_burst_db')} dB below "
                         f"the burst before it)")
    return "\n".join(lines)


if __name__ == "__main__":
    main()
