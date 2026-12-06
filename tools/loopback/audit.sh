#!/usr/bin/env bash
# One line per track: where the samples went, and who converted them.
#
# The question this answers is not "did it play" but "who resampled it". Three
# parties can, and only one of them is allowed to:
#
#   soxr    ours, and fine -- the sink logs `soxr X->Y`
#   system  AudioFlinger, and not fine -- our stream's rate differs from the
#           rate the output thread is actually running
#   nobody  the output was opened at the file's rate
#
# The last column is the verdict. Anything but `soxr` or `none` is a bug.
set -uo pipefail

DEV="${VP_DEVICE:-192.168.1.103:5555}"
A="adb -s $DEV"
PKG=org.voidpulse
SETTLE="${VP_SETTLE:-8}"

hw_rate() {
    # The thread carrying our *current* track, by pid and then by track id.
    #
    # Everything softer than this has misreported at least once. "The last
    # active thread" read a 96 kHz USB thread while our stream ran at 44.1 on
    # another; the routed device's mask narrowed it but not enough, because
    # this DAC keeps two threads on the same mask -- one PCM_16 and one
    # PCM_24_BIT_PACKED. Pinning to our own pid was still not enough, because
    # a crossfade leaves *two* streams of ours active at once and the outgoing
    # one can be the 96 kHz thread.
    #
    # AudioFlinger numbers tracks in creation order, so the highest track id
    # among our active ones is the track that just started. That is the one
    # every row of this table is about.
    local pid="${1:-}"
    [[ -z "$pid" ]] && return
    $A shell dumpsys media.audio_flinger 2>/dev/null | awk -v pid="$pid" '
        function flush() {
            if (best >= 0 && dev != "") print best, sr, hf, dev
            best = -1
        }
        /name AudioOut_/     { flush(); sr=""; hf=""; dev=""; inTracks=0 }
        /Sample rate:/       { if (sr == "") sr=$3 }
        /HAL format:/        { if (hf == "") hf=$4 }
        /Output devices: 0x/ { if (dev == "" && $3 != "(Empty") dev=$3 }
        /Tracks of which/    { inTracks=1; next }
        /Effect Chains/      { flush(); inTracks=0 }
        # The track row, parsed by shape rather than by column number.
        #
        # The columns move. Android 14 prints `Id Active Client`, so the pid is
        # the third field; Android 16 prints `Client(pid/uid)`, so it arrives
        # as `876/ 1041` -- two fields -- and rows that carry a Type value
        # (`F1 S`) shift everything again. Reading fixed positions found our
        # track on one device and nothing at all on the other, which made a
        # working player look like a silent one.
        #
        # What is stable: the Active column is the literal `yes` or `no`, the
        # client follows it, and the track id precedes it.
        inTracks {
            for (i = 1; i <= NF; i++) {
                if ($i == "yes") {
                    client = $(i + 1)
                    sub(/\/.*$/, "", client)
                    if (client + 0 == pid + 0 && $(i - 1) + 0 > best) best = $(i - 1) + 0
                    break
                }
            }
        }
        END { flush() }
    ' | sort -k1,1n | tail -1 | cut -d" " -f2-
}

route() {
    # The first `Devices:` line is the media strategy's. Reading the second
    # reported the speaker while a USB DAC was carrying the audio, which made
    # every row in this table describe the wrong output.
    $A shell dumpsys audio 2>/dev/null | grep -E "Devices: " | head -1 | sed 's/.*Devices: //'
}

# A log big enough to still hold the line we are looking for.
#
# The default ring is a few thousand lines on some devices and fills in
# seconds: measured on a Redmi Note 8 Pro, which emits about thirty thousand
# lines a second, the sink's `configure` line was gone from the buffer nine
# seconds after the track started -- which is exactly when this script reads
# it. Every row came back "(reused)" and the run looked like an app that had
# stopped responding, when playback had been fine all along.
$A logcat -G 64M >/dev/null 2>&1

# The switch this whole table exists to measure. With it off every row goes
# through Media3's AudioTrack, and the run says nothing about the path under
# test -- which the rows themselves do not show, so it is stated before them.
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
bp=$($A shell 'run-as org.voidpulse cat /data/data/org.voidpulse/files/datastore/voidpulse.preferences_pb' \
     2>/dev/null | python3 "$here/bp_switch.py" bit_perfect_output 2>/dev/null)
echo "bit-perfect switch: ${bp:-unknown}"
# `unknown` and `off` are different answers and must not read the same.
# `run-as` only works on a debuggable build, so a release APK cannot be asked
# at all -- saying its rows are the AudioTrack path would be a guess, and the
# STREAM column below already shows which path each row took.
if [[ "$bp" == "off" ]]; then
    echo "  -- rows below are the AudioTrack path, NOT the one under test"
elif [[ "$bp" != "on" ]]; then
    echo "  -- could not read it (release build?); judge by the STREAM column"
fi

# The mask of the device audio is routed to, e.g. usb_headset(4000000) -> 0x4000000.
route_mask="0x$(route | grep -oE '\(([0-9a-f]+)\)' | tr -d '()')"
[[ "$route_mask" == "0x" ]] && route_mask=""
echo "routed device mask: ${route_mask:-unknown}"
echo

printf '%-34s %-9s %-14s %-22s %-11s %s\n' TRACK FILE POLICY STREAM HARDWARE WHO-RESAMPLED

# Carried across tracks: Media3 only reconfigures the sink when the format
# changes, so a track that follows one of the same rate and encoding logs
# neither a `configure` nor an `output open` -- it keeps playing through the
# stream already open. Reading that as "no stream" reported those tracks as
# AudioTrack fallbacks, which they never were.
prev_file=""; prev_policy=""; prev_stream=""; prev_srate=""
deaths=0; timeouts=0; gaveup=0; rebuilt=0; checks=""
for id in "$@"; do
    $A logcat -c
    $A shell "am start -a android.intent.action.VIEW \
        -d content://media/external/audio/media/$id -n $PKG/.MainActivity" >/dev/null 2>&1

    # Wait for the track to actually be playing, rather than for a fixed
    # number of seconds.
    #
    # A fixed sleep is what made a third of this table unreadable: a track that
    # had not started within it logged no `configure`, which the script read as
    # "the output was reused", and had no active track for the hardware read to
    # find -- so the row printed `?/?` and said nothing at all. Eight of
    # twenty-eight rows came back that way. Polling for the thing itself turns
    # those into measurements.
    # Waited for the thing this row is actually measured from: our own track,
    # active, on an output thread.
    #
    # Waiting for a `configure` line was closer than a fixed sleep but still
    # not the same question. The sink configures and the player can still be
    # buffering afterwards -- `dumpsys` says `0 are active` -- and the row then
    # printed `?/?` and stated nothing. Four to ten of twenty-eight rows came
    # back that way, which is too much of the table to leave blank.
    app_pid=$($A shell pidof $PKG 2>/dev/null | tr -d '\r' | awk '{print $1}')
    early=""
    for _ in $(seq 1 "$SETTLE"); do
        sleep 1
        app_pid=$($A shell pidof $PKG 2>/dev/null | tr -d '\r' | awk '{print $1}')
        [[ -z "$app_pid" ]] && continue
        early=$(hw_rate "$app_pid")
        [[ -n "$early" ]] && break
    done
    # Whether or not a configure appeared -- a genuinely reused output logs
    # none -- give the stream a moment to settle onto its thread before the
    # hardware is read.
    sleep 3

    name=$($A shell "content query --uri content://media/external/audio/media \
        --projection _display_name --where \"_id=$id\"" 2>/dev/null \
        | sed 's/.*_display_name=//' | cut -c1-32)
    # One pull, and the two lines matched by thread.
    #
    # A crossfade keeps two players alive at once, each with its own sink and
    # its own stream, and they log interleaved. Taking the last `configure`
    # and the last `output open` independently paired lines from *different*
    # players -- which is how a 44.1 kHz track came to be reported against a
    # 48 kHz stream, and scored `SYSTEM`, when each player was in fact running
    # at its own correct rate. The renderer thread id is what ties a configure
    # to the stream it opened.
    log=$($A logcat -d 2>&1)
    # Counted here, per track, and summed. Taken at the end instead it only
    # ever covered the window since the last `logcat -c` -- the final track --
    # and reported that handful of seconds as though it were the whole run.
    deaths=$((deaths + $(echo "$log" | grep -c 'Audioserver died')))
    timeouts=$((timeouts + $(echo "$log" | grep -c 'AudioPolicy timeout')))
    gaveup=$((gaveup + $(echo "$log" | grep -c 'giving up after')))
    rebuilt=$((rebuilt + $(echo "$log" | grep -c 'stream rebuilt at')))
    # Same accumulation, same reason: anything grepped once at the end is only
    # ever the last track's window, and reading that as the whole run has now
    # produced two wrong conclusions in this session.
    checks="$checks$(echo "$log" | grep -oE 'rate check: opened=[0-9]+ measured=[0-9]+' | sed 's/rate check: //;s/$/\n/')"
    cfg=$(echo "$log" | grep "VoidPulseDsp: configure" | tail -1)
    tid=$(echo "$cfg" | awk '{print $3}')
    if [[ -n "$tid" ]]; then
        open=$(echo "$log" | grep "VoidPulseBitPerfect: output open:" \
               | awk -v t="$tid" '$3 == t' | tail -1)
    else
        open=$(echo "$log" | grep "VoidPulseBitPerfect: output open:" | tail -1)
    fi

    file_rate=$(echo "$cfg" | grep -oE "configure: [0-9]+" | grep -oE "[0-9]+")
    soxr=$(echo "$cfg" | grep -oE "soxr [0-9]+->[0-9]+")
    policy=${soxr:-passthrough}
    reused=""
    if [[ -z "$cfg" && -z "$open" ]]; then
        reused=" (reused)"
        file_rate="$prev_file"; policy="$prev_policy"
    fi

    # The rate the sink is feeding out, whichever output takes it: the soxr
    # target when soxr ran, the file's own rate when it did not.
    out_rate=$(echo "$policy" | grep -oE "\-\>[0-9]+" | grep -oE "[0-9]+")
    out_rate=${out_rate:-$file_rate}

    if [[ -n "$open" ]]; then
        s_rate=$(echo "$open" | grep -oE "sampleRate=[0-9]+" | head -1 | cut -d= -f2)
        s_fmt=$(echo "$open" | grep -oE "format=[A-Z0-9]+" | head -1 | cut -d= -f2)
        s_share=$(echo "$open" | grep -oE "sharingMode=[A-Z]+" | cut -d= -f2)
        stream="$s_rate $s_fmt $s_share"
    elif [[ -n "$reused" ]]; then
        s_rate="$prev_srate"; stream="$prev_stream"
    else
        # No bit-perfect stream: Media3's AudioTrack took it, at the rate the
        # sink is feeding. Leaving s_rate empty here is what made this table
        # print `none` for twenty-eight rows the hardware was resampling --
        # the verdict below only fires when it has a rate to compare.
        s_rate="$out_rate"; stream="AudioTrack $out_rate"
    fi
    prev_file="$file_rate"; prev_policy="$policy"
    prev_stream="$stream"; prev_srate="$s_rate"

    # Retried: a single look can land in the gap between one output closing
    # and the next opening, and an unreadable row says nothing either way.
    for _ in 1 2 3; do
        read -r h_rate h_fmt h_dev <<<"$(hw_rate "$app_pid")"
        [[ -n "$h_rate" ]] && break
        sleep 1
    done
    # The track was playing when the wait finished and is not playing now: the
    # audio server died in between and took it down. That is worth recording as
    # what the track *was* running on, marked, rather than as a row that says
    # nothing -- an unreadable row hides the failure it is evidence of.
    stopped=""
    if [[ -z "$h_rate" && -n "$early" ]]; then
        read -r h_rate h_fmt h_dev <<<"$early"
        stopped="!"
    fi

    if [[ -n "$soxr" ]]; then who="soxr"; else who="none"; fi
    # The rate that actually reaches AudioFlinger. When we opened the stream
    # that is the stream's rate; on the AudioTrack path there is no stream to
    # read, and what arrives is the sink's own output rate -- the file's, or
    # whatever soxr converted it to.
    out_rate="$s_rate"
    if [[ -z "$out_rate" ]]; then
        if [[ -n "$soxr" ]]; then out_rate="${soxr##*->}"; else out_rate="$file_rate"; fi
    fi
    # Scored whichever path carried it. Comparing only when *we* opened the
    # stream is how a whole 28-track run printed `none` while the bit-perfect
    # switch was off: 44.1 and 48 kHz files against a 96 kHz output, every one
    # resampled by AudioFlinger, and no stream rate to notice it with. A
    # missing stream is not evidence that nothing resampled.
    if [[ -n "$out_rate" && -n "$h_rate" && "$out_rate" != "$h_rate" ]]; then
        who="SYSTEM ($out_rate->$h_rate)"
    elif [[ -z "$h_rate" ]]; then
        # Nothing to compare against is not the same answer as "nobody
        # resampled", and printing it as one is how this table lied.
        who="$who?"
    fi

    printf '%-34s %-9s %-14s %-22s %-11s %s\n' \
        "$name" "${file_rate:-?}" "$policy$reused" "$stream" \
        "${h_rate:-?}$stopped/${h_fmt:-?}" "$who"
done

echo
echo "route: $(route)"
echo "audioserver died: $deaths   policy timeout: $timeouts   (summed over the run)"
echo "stream rebuilds: $rebuilt succeeded, $gaveup gave up"
if [[ -n "$checks" ]]; then
    echo
    echo "post-open rate checks (opened vs what the device was measured to run):"
    printf '%b' "$checks" | grep -v '^$' | sort | uniq -c | sort -rn
fi
