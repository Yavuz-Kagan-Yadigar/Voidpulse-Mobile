#!/usr/bin/env bash
# Hammer the output path: many files at different rates, transport commands in
# between, and the configuration changed underneath it all.
#
# The output is rebuilt whenever the rate changes, the device changes or the
# bit-perfect switch moves -- three things that each tear down an AAudio stream
# and, on a USB DAC, make the platform reopen the hardware. This runs those
# transitions in every order it can and then reads the log for the things that
# must never happen: a crash, an ANR, a player error, or a stream that failed
# to open.
set -uo pipefail

DEV="${VP_DEVICE:-192.168.1.103:5555}"
A="adb -s $DEV"
PKG=org.voidpulse
ROUNDS="${1:-3}"

ids() { $A shell "content query --uri content://media/external/audio/media \
    --projection _id --where \"_display_name='$1'\"" \
    | sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1; }

FILES=(left_1k_44k.wav left_1k_48k.wav hires24_nolead.flac tone_1k_44k.wav two_tone_48k.wav)
declare -A ID
for f in "${FILES[@]}"; do ID[$f]=$(ids "$f"); done

play() { $A shell "am start -a android.intent.action.VIEW \
    -d content://media/external/audio/media/${ID[$1]} -n $PKG/.MainActivity" >/dev/null 2>&1; }
key() { $A shell input keyevent "$1" >/dev/null 2>&1; }
conf() { $A shell am broadcast -a org.voidpulse.debug.SET \
    -n "$PKG/.debug.LoopbackReceiver" "$@" >/dev/null 2>&1; sleep 3; }

$A logcat -c
echo "== stress: $ROUNDS rounds =="

for r in $(seq 1 "$ROUNDS"); do
    echo "-- round $r --"
    for f in "${FILES[@]}"; do
        play "$f"; sleep 3
        key KEYCODE_MEDIA_PAUSE; sleep 1
        key KEYCODE_MEDIA_PLAY;  sleep 2
    done

    # Rate changes back to back, with no settling time between them.
    play hires24_nolead.flac; sleep 2
    play left_1k_44k.wav;     sleep 2
    play hires24_nolead.flac; sleep 2
    play left_1k_48k.wav;     sleep 2

    # The configuration moving while something is playing.
    conf --ez bitperfect false
    play hires24_nolead.flac; sleep 3
    conf --ez bitperfect true
    play left_1k_44k.wav; sleep 3
    conf --ez adaptive_rate false
    play hires24_nolead.flac; sleep 3
    conf --ez adaptive_rate true

    # Transport under a cold start.
    $A shell am force-stop $PKG; sleep 1
    play left_1k_48k.wav; sleep 2
    key KEYCODE_MEDIA_NEXT; sleep 2
    key KEYCODE_MEDIA_STOP; sleep 1
done

echo
echo "=== crashes / ANRs / player errors ==="
$A logcat -d 2>&1 | grep -iE "FATAL EXCEPTION|AndroidRuntime.*$PKG|ANR in .*$PKG|ExoPlaybackException|onPlayerError|AudioSink.*Exception" | head -10
echo "(none above means none)"
echo
echo "=== output opens that failed ==="
$A logcat -d 2>&1 | grep -E "VoidPulseBitPerfect" | grep -iE "open failed|unavailable|not a direct buffer|granted=false" | head -10
echo "(none above means none)"
echo
echo "=== rate decisions ==="
$A logcat -d 2>&1 | grep -E "VoidPulseRate" | sed 's/^.*VoidPulseRate: //' | sort | uniq -c | sort -rn | head -12
echo
echo "=== underruns / stalls ==="
$A logcat -d 2>&1 | grep -icE "underrun|isStalled" | sed 's/^/  matches: /'
echo "=== still alive? ==="
$A shell dumpsys media_session 2>/dev/null | grep -o "state=PlaybackState {state=[A-Z]*" | head -2
