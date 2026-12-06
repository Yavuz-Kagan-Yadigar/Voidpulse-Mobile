#!/usr/bin/env bash
# Play one test signal on the tablet, record what comes back, analyse it.
#
# The capture side is deliberately not tied to a jack: whatever PipeWire node
# carries the tablet's audio into this machine works, whether that is a line
# input or -- as on the machine this was written on -- the A2DP stream from the
# tablet paired as a Bluetooth source. Set VP_CAPTURE_TARGET to that node.
#
#   VP_CAPTURE_TARGET=bluez_input.24_F0_D3_A4_73_98.2 \
#     ./run.sh --signal left_1k_48k --mode bitperfect --measure crosstalk
#
# Modes:
#   default     the app as it ships: AudioTrack output, VoidPulse's own chain.
#   neutral     AudioTrack output with every VoidPulse processing stage off --
#               the control condition, so what a capture still shows was done
#               by something outside the app.
#   bitperfect  the exclusive AAudio output, which also turns our chain off.
#
# What the numbers mean is in analyze.py; what they cannot mean is worth saying
# once here: over a lossy link (aptX) the noise and distortion floors belong to
# the link, so read the *difference* between two modes, never one figure alone.

set -euo pipefail

HERE=$(dirname "$0")

SIGNAL=tone_1k_48k
MODE=default
MEASURE=level
# Empty means "as long as the signal is, plus a little". A capture that ends
# early is not a short capture, it is a wrong measurement: the sweep reads as a
# rolled-off top end and `steps` loses its last bursts.
SECONDS_TO_RECORD=
OUT_DIR="${VP_OUT_DIR:-./captures}"
SIGNAL_DIR="${VP_SIGNAL_DIR:-./signals}"
DEVICE_DIR=/sdcard/Music/vp_loopback
PACKAGE=org.voidpulse

while [[ $# -gt 0 ]]; do
    case "$1" in
        --signal)  SIGNAL="$2"; shift 2 ;;
        --mode)    MODE="$2"; shift 2 ;;
        --measure) MEASURE="$2"; shift 2 ;;
        --seconds) SECONDS_TO_RECORD="$2"; shift 2 ;;
        --out)     OUT_DIR="$2"; shift 2 ;;
        --signals) SIGNAL_DIR="$2"; shift 2 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [[ -z "${VP_CAPTURE_TARGET:-}" ]]; then
    echo "VP_CAPTURE_TARGET is not set. Pick the node the tablet's audio" >&2
    echo "arrives on:" >&2
    pactl list short sources >&2
    pactl list short sink-inputs >&2
    exit 2
fi

mkdir -p "$OUT_DIR"

case "$MODE" in
    default)    EXTRAS=(--ez bitperfect false --ez neutral false) ;;
    neutral)    EXTRAS=(--ez bitperfect false --ez neutral true) ;;
    bitperfect) EXTRAS=(--ez bitperfect true  --ez neutral true) ;;
    *) echo "unknown mode: $MODE" >&2; exit 2 ;;
esac

echo "== $MODE / $SIGNAL =="

adb logcat -c
adb shell am broadcast -a org.voidpulse.debug.SET \
    -n "$PACKAGE/.debug.LoopbackReceiver" "${EXTRAS[@]}" >/dev/null
# The receiver waits for the settings store to load, applies, waits again for
# DataStore to persist, and only then logs. Waiting for that line -- rather
# than for a fixed number of seconds -- is what keeps the force-stop below from
# killing the write half way through, which leaves the app on the previous mode
# with nothing to show for it.
for _ in $(seq 1 20); do
    if adb logcat -d | grep -q VoidPulseLoopback; then break; fi
    sleep 1
done

# A cold start per capture, because the sink only asks for an output when it
# configures -- restarting is the one way to be sure the capture measures the
# mode that was just set rather than the one that was open before it.
adb shell am force-stop "$PACKAGE"
sleep 1

MEDIA_ID=$(adb shell "content query --uri content://media/external/audio/media \
    --projection _id --where \"_display_name='${SIGNAL}.wav'\"" \
    | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
if [[ -z "$MEDIA_ID" ]]; then
    echo "signal ${SIGNAL}.wav is not in MediaStore; push it to $DEVICE_DIR" >&2
    echo "and run: adb shell content call --uri content://media/external --method scan_volume" >&2
    exit 2
fi

# Verify the mode survived the restart before measuring anything. A DataStore
# write that was still in flight when the process was stopped leaves the app on
# the previous mode, and a capture of the wrong mode looks exactly like a
# capture of the right one.
adb logcat -c
adb shell am broadcast -a org.voidpulse.debug.STATUS \
    -n "$PACKAGE/.debug.LoopbackReceiver" >/dev/null
sleep 3
STATE=$(adb logcat -d | grep VoidPulseLoopback | tail -1)
case "$MODE" in
    bitperfect) EXPECT="bitperfect=true" ;;
    *)          EXPECT="bitperfect=false" ;;
esac
if [[ "$STATE" != *"$EXPECT"* ]]; then
    echo "mode did not take: expected $EXPECT" >&2
    echo "  $STATE" >&2
    exit 1
fi
echo "  $(echo "$STATE" | sed 's/^.*VoidPulseLoopback: //')"

adb logcat -c
adb shell am start -a android.intent.action.VIEW \
    -d "content://media/external/audio/media/$MEDIA_ID" \
    -t audio/wav -n "$PACKAGE/.MainActivity" >/dev/null
# Just long enough for the activity to come up and the stream to start; every
# signal begins with eight seconds of digital silence for the recorder to be
# late into, so the capture still starts before the first sample that matters.
sleep 3

if [[ -z "$SECONDS_TO_RECORD" ]]; then
    SECONDS_TO_RECORD=$(python3 "$HERE/wavdur.py" "$SIGNAL_DIR/${SIGNAL}.wav")
    SECONDS_TO_RECORD=${SECONDS_TO_RECORD%.*}
    SECONDS_TO_RECORD=$((SECONDS_TO_RECORD + 2))
fi

CAPTURE="$OUT_DIR/${MODE}_${SIGNAL}.wav"
pw-record --target "$VP_CAPTURE_TARGET" --rate 48000 --channels 2 --format s32 \
    "$CAPTURE" &
RECORDER=$!
sleep "$SECONDS_TO_RECORD"
kill "$RECORDER" 2>/dev/null || true
wait "$RECORDER" 2>/dev/null || true

adb shell input keyevent KEYCODE_MEDIA_PAUSE >/dev/null 2>&1 || true

# A Bluetooth link drops out and an `adb` start occasionally lands on a stale
# activity; either way the capture comes up short, and a short capture read as
# if it were whole is worse than no capture at all.
echo "  captured $(python3 "$HERE/wavdur.py" "$CAPTURE")s of an expected ${SECONDS_TO_RECORD}s"

adb logcat -d | grep -E "VoidPulseBitPerfect|VoidPulseLoopback|VoidPulseRate|VoidPulseDsp" \
    | sed 's/^.*VoidPulse/  VoidPulse/' | head -12

REFERENCE=""
if [[ "$MEASURE" == *response* ]]; then
    REFERENCE="--reference $SIGNAL_DIR/${SIGNAL}.wav"
fi

# shellcheck disable=SC2086
python3 "$HERE/analyze.py" "$CAPTURE" \
    --measure "$MEASURE" --label "$MODE / $SIGNAL" $REFERENCE
