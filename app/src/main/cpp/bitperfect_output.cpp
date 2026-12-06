// Bit-perfect output path.
//
// The one thing an AudioTrack cannot do: ask AAudio for an EXCLUSIVE,
// MMAP-backed stream. An exclusive stream is not mixed by AudioFlinger, which
// is the only place the OEM's output-mix post-processing -- Dolby Atmos and
// SoundAlive on this project's Samsung target -- can be hung. Everything else
// here exists to make sure that if we do get that stream, nothing on our side
// alters a sample on the way to it:
//
//   * SessionId::None            -- no session for an effect to attach to.
//   * SampleRateConversionQuality::None -- Oboe never resamples; the rate is
//                                  one the device declares and soxr upstream
//                                  closed the difference (OutputRatePolicy).
//   * setFormatConversionAllowed(false) / setChannelConversionAllowed(false)
//                                -- an unavailable format fails the open
//                                  rather than being silently converted, so
//                                  the fallback is ours to make and to report.
//   * SpatializationBehavior::Never + isContentSpatialized
//                                -- the platform spatialiser is a resampler
//                                  and a virtualiser in one; both are DSP.
//   * volume 1.0f is a literal no-op branch, not a multiply by one.
//
// Media3 writes from its renderer thread; Oboe reads from a realtime callback.
// The ring between them is the only place the two meet, and the callback does
// nothing but memcpy: format conversion, when a fallback forced one, happens
// on the writer's thread.

#include <jni.h>

#include <android/log.h>
#include <oboe/Oboe.h>
#include <oboe/OboeExtensions.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <sched.h>
#include <unistd.h>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

#define LOG_TAG "VoidPulseBitPerfect"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

/**
 * Set by the Java side when the user has turned Exclusive off: open shared,
 * without the low-latency flag, so the output moves in ~20 ms bursts instead
 * of the ~2 ms an exclusive MMAP stream wakes at.
 */
std::atomic<bool> g_lowPower{false};

/**
 * The cores this device's scheduler considers efficient, or false if it will
 * not say. An exclusive stream wakes its callback ~500 times a second for the
 * whole track; on a big.LITTLE part the realtime scheduler is free to put
 * every one of those wakeups on a performance core.
 */
bool efficiencyCores(cpu_set_t *set) {
    long cap[CPU_SETSIZE];
    long lo = -1, hi = -1;
    int n = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[96];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d", n);
        if (access(path, F_OK) != 0) break;  // no such core: end of the list
        // Kernel's own capacity figure first, top frequency as the fallback.
        // Either can be missing for a core that is offline at this moment; that
        // core is skipped, not treated as the end of the list.
        long v = -1;
        for (const char *f : {"cpu_capacity", "cpufreq/cpuinfo_max_freq"}) {
            snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/%s", n, f);
            if (FILE *fp = fopen(path, "r")) {
                if (fscanf(fp, "%ld", &v) != 1) v = -1;
                fclose(fp);
            }
            if (v > 0) break;
        }
        cap[n] = v;
        if (v <= 0) continue;
        if (lo < 0 || v < lo) lo = v;
        if (v > hi) hi = v;
    }
    // Identical cores (or nothing readable): there is no efficient subset.
    if (lo < 0 || lo == hi) return false;
    CPU_ZERO(set);
    for (int i = 0; i < n; i++) if (cap[i] == lo) CPU_SET(i, set);
    return CPU_COUNT(set) > 0;
}

/** Encodings the Java side can hand us, matching BitPerfectOutput.kt. */
/** How many rebuilds are tried before a disconnect is called a disconnect. */
/**
 * How long a disconnected stream keeps trying to rebuild itself.
 *
 * Sized against what it is waiting for: an audio-server restart, which on this
 * device takes on the order of a second. A count of attempts cannot express
 * that -- see the give-up path in [BitPerfectOutput::write].
 */
constexpr int64_t kReopenDeadlineNanos = 6LL * 1000 * 1000 * 1000;

/** A rebuilt stream that lives at least this long counts as healthy. */
constexpr int64_t kRebuildStableNanos = 500LL * 1000 * 1000;

/** An exclusive stream that dies sooner than this is not rebuilt exclusive. */
constexpr int64_t kExclusiveMinLifeNanos = 5LL * 1000 * 1000 * 1000;

/** First wait after a rebuild dies immediately, and the ceiling for it. */
constexpr int64_t kRebuildBackoffStartNanos = 100LL * 1000 * 1000;
constexpr int64_t kRebuildBackoffMaxNanos = 2LL * 1000 * 1000 * 1000;

/**
 * How long the end of a track waits for a stream that is not coming back.
 *
 * See [BitPerfectOutput::positionFrames]. A second of silence at a track
 * boundary is a gap; waiting forever is a player that stopped.
 */
constexpr int64_t kDrainGiveUpNanos = 1000LL * 1000 * 1000;

enum SourceEncoding {
    kSrcI16 = 0,
    kSrcFloat = 1,
};

int64_t nowNanos() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + ts.tv_nsec;
}

int bytesPerSampleOf(oboe::AudioFormat format) {
    switch (format) {
        case oboe::AudioFormat::I16:   return 2;
        case oboe::AudioFormat::I24:   return 3;
        case oboe::AudioFormat::I32:   return 4;
        case oboe::AudioFormat::Float: return 4;
        default:                       return 0;
    }
}

const char *formatName(oboe::AudioFormat f) {
    switch (f) {
        case oboe::AudioFormat::I16:   return "I16";
        case oboe::AudioFormat::I24:   return "I24";
        case oboe::AudioFormat::I32:   return "I32";
        case oboe::AudioFormat::Float: return "FLOAT";
        default:                       return "UNKNOWN";
    }
}

const char *sharingName(oboe::SharingMode m) {
    return m == oboe::SharingMode::Exclusive ? "EXCLUSIVE" : "SHARED";
}

const char *perfName(oboe::PerformanceMode m) {
    switch (m) {
        case oboe::PerformanceMode::LowLatency:  return "LOW_LATENCY";
        case oboe::PerformanceMode::PowerSaving: return "POWER_SAVING";
        default:                                 return "NONE";
    }
}

/**
 * One output stream and the ring feeding it.
 *
 * Lifetime is owned by the Java side through an opaque handle; every entry
 * point below is called either from Media3's renderer thread (write, the
 * transport calls) or from Oboe's callback thread (onAudioReady), never from
 * both at once for the same field -- which is what lets the indices be plain
 * acquire/release atomics rather than a lock the callback must not take.
 */
class BitPerfectOutput : public oboe::AudioStreamDataCallback,
                         public oboe::AudioStreamErrorCallback {
public:
    std::shared_ptr<oboe::AudioStream> stream;

    int32_t sampleRate = 0;
    int32_t channelCount = 0;
    oboe::AudioFormat streamFormat = oboe::AudioFormat::Invalid;
    int32_t bytesPerFrame = 0;
    /** Set when the granted format is not the one the caller writes in. */
    bool converting = false;
    int sourceEncoding = kSrcI16;

    bool exclusiveGranted = false;
    int64_t openedAtNanos_ = 0;
    bool mmapUsed = false;
    bool mmapQueryAvailable = false;
    std::string openResult;

    /**
     * Frames the hardware is holding between the callback and the DAC.
     *
     * Subtracted from the played count so the position tracks what has been
     * *heard* rather than what has been handed over; Media3 compares that
     * position against the frames it wrote to decide when a track is done.
     */
    int32_t latencyFrames = 0;

    bool open(int32_t rate, int32_t channels, int srcEncoding, int32_t deviceId,
              int32_t ringFrames, bool allowSharedFallback, bool tryExclusive,
              bool preserveRing = false);

    /**
     * Rebuild the stream after the platform pulled it out from under us.
     *
     * Reopening an output -- which is what granting a mixer preference does --
     * disconnects every stream on it, including one mid-playback. Surfacing
     * that as a write error killed the renderer (measured: `write failed: -6`
     * on every rate transition), and it is not an error worth surfacing: the
     * device is still there and the data still has somewhere to go. So the
     * stream is rebuilt in place, the ring is kept, and the writer never
     * learns anything happened.
     */
    bool reopen();

    /**
     * What one attempt at getting the stream back concluded.
     *
     * Shared by [write] and [positionFrames], because a disconnect has to be
     * answered in both: a track being written and a track draining its last
     * ring both need the stream back, and only the first of them used to try.
     */
    enum class Rebuild {
        NotNeeded,   ///< The stream is up.
        Ready,       ///< It was down and has just been rebuilt.
        Waiting,     ///< Backing off, or a failed attempt inside the deadline.
        Superseded,  ///< A newer output owns the device; this one stays down.
        GaveUp,      ///< Past the deadline; `disconnected` is now set.
    };

    Rebuild pumpRebuild();
    void close();

    /** @return bytes accepted; less than [bytes] when the ring filled up. */
    int32_t write(const uint8_t *data, int32_t bytes);

    /** A newer output owns the device; stop competing for it. See [superseded_]. */
    void supersede() { superseded_.store(true, std::memory_order_relaxed); }

    /** True once [supersede] has been called: this stream is on its way out. */
    bool isSuperseded() const { return superseded_.load(std::memory_order_relaxed); }

    /** How many times this stream has been rebuilt. See [rebuildCount_]. */
    int rebuildCount() const { return rebuildCount_.load(std::memory_order_relaxed); }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *s, void *audioData,
                                          int32_t numFrames) override;
    void onErrorAfterClose(oboe::AudioStream *s, oboe::Result result) override;

    void play();
    void pause();
    void stop();
    void flush();


    int64_t positionFrames();
    bool stalled() const;

    int64_t ringFrames() const { return ringBytes_ / bytesPerFrame; }

    std::atomic<float> volume{1.0f};
    std::atomic<int32_t> underruns{0};
    std::atomic<bool> disconnected{false};

private:
    std::vector<uint8_t> ring_;
    size_t ringBytes_ = 0;    // capacity, a power of two
    size_t ringMask_ = 0;

    std::atomic<uint64_t> writePos_{0};
    std::atomic<uint64_t> readPos_{0};

    std::atomic<int64_t> framesPlayed_{0};
    std::atomic<int64_t> progressNanos_{0};
    std::atomic<bool> playing_{false};
    // Efficiency-core mask, worked out at open (a file read has no place in
    // the callback) and applied by the callback's first run.
    cpu_set_t effMask_{};
    bool haveEffMask_ = false;
    std::atomic<bool> pinned_{true};
    std::atomic<bool> needsReopen_{false};
    int reopenFailures_ = 0;

    /** When the current run of failed rebuilds began; 0 when none is running. */
    int64_t firstReopenFailureNanos_ = 0;

    /** When the last rebuild produced a stream, and how long it survived. */
    int64_t lastRebuildNanos_ = 0;
    int64_t rebuildBackoffNanos_ = 0;

    /**
     * The earliest the next rebuild may be attempted.
     *
     * The backoff used to be checked as "has [rebuildBackoffNanos_] passed
     * since the last rebuild", which is not a wait at all: a disconnect is
     * only noticed on the next write, and with a ring holding a third of a
     * second that is already longer than the backoff had grown to. So the
     * gate was open every time it was tested and the doubling never delayed
     * anything -- measured as thirty-seven rebuilds in fifteen seconds, at a
     * steady two hundred milliseconds apart, with the backoff supposedly at
     * two seconds. Stored as a deadline instead, which is what a wait is.
     */
    int64_t nextRebuildAllowedAt_ = 0;

    /**
     * How many times this stream has been rebuilt.
     *
     * Read from the Java side so a rebuild can be followed by the same rate
     * check an initial open gets: a stream that survives an audio-server
     * restart comes back at the rate it was opened with, which is not
     * necessarily the rate the device came back at.
     */
    std::atomic<int> rebuildCount_{0};

    /**
     * Set when a newer output has taken over the device.
     *
     * A rate change reconfigures the device, which disconnects every stream on
     * it -- including the one belonging to the track that is fading out. That
     * one rebuilds itself from [openRate_], and a stream rebuilt at the old
     * rate takes the hardware back with it: measured on a 96 kHz track handing
     * over to a 44.1 kHz one, where the outgoing stream reopened at 96000
     * 150 ms after the incoming one opened at 44100, and AudioFlinger
     * resampled the new track for the rest of its length.
     *
     * So the outgoing stream is told to stay down. The cost is the tail of a
     * crossfade going quiet early; the alternative is every track after a rate
     * change being resampled by the system, which is the one thing this player
     * does not allow.
     */
    std::atomic<bool> superseded_{false};

    // What [open] was called with, so [reopen] can repeat it.
    int32_t openRate_ = 0;
    int32_t openChannels_ = 0;
    int openSrcEncoding_ = 0;
    int32_t openDeviceId_ = 0;
    int32_t openRingFrames_ = 0;
    bool openAllowShared_ = true;
    std::atomic<bool> draining_{false};
    std::atomic<bool> drained_{false};
    std::atomic<bool> started_{false};

    void applyVolume(void *audioData, int32_t numFrames) const;
};

bool BitPerfectOutput::open(int32_t rate, int32_t channels, int srcEncoding,
                            int32_t deviceId, int32_t ringFrames,
                            bool allowSharedFallback, bool tryExclusive,
                            bool preserveRing) {
    sourceEncoding = srcEncoding;
    openRate_ = rate;
    openChannels_ = channels;
    openSrcEncoding_ = srcEncoding;
    openDeviceId_ = deviceId;
    openRingFrames_ = ringFrames;
    openAllowShared_ = allowSharedFallback;
    const auto wanted = srcEncoding == kSrcFloat ? oboe::AudioFormat::Float
                                                 : oboe::AudioFormat::I16;

    // Attempt order. Exclusive first because it is the only one that leaves
    // the mixer -- and with it the OEM's output-mix effects -- out of the
    // path. Each later entry gives up exactly one thing, and which one we
    // ended on is reported so the UI can stop claiming bit-perfect when it is
    // no longer true.
    struct Attempt {
        oboe::SharingMode sharing;
        oboe::PerformanceMode perf;
        oboe::AudioFormat format;
    };
    std::vector<Attempt> attempts;
    const auto other = wanted == oboe::AudioFormat::Float ? oboe::AudioFormat::I16
                                                          : oboe::AudioFormat::Float;
    // Every refused attempt is a full open and close against the audio policy
    // service, and this device's is fragile enough to time out and abort when
    // pushed. So exclusive is only tried while it is still plausible -- the
    // Java side stops asking once a device has said no.
    if (g_lowPower.load(std::memory_order_relaxed)) {
        attempts.push_back({oboe::SharingMode::Shared, oboe::PerformanceMode::None, wanted});
        attempts.push_back({oboe::SharingMode::Shared, oboe::PerformanceMode::None, other});
    } else if (tryExclusive) {
        attempts.push_back(
            {oboe::SharingMode::Exclusive, oboe::PerformanceMode::LowLatency, wanted});
        // A device with no exclusive path for `wanted` may still have one for
        // the other PCM format; taking it costs a conversion we do ourselves.
        attempts.push_back(
            {oboe::SharingMode::Exclusive, oboe::PerformanceMode::LowLatency, other});
    }
    if (allowSharedFallback) {
        attempts.push_back({oboe::SharingMode::Shared, oboe::PerformanceMode::LowLatency, wanted});
        attempts.push_back({oboe::SharingMode::Shared, oboe::PerformanceMode::None, other});
    }

    oboe::Result last = oboe::Result::ErrorInternal;
    for (const auto &a : attempts) {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
                ->setSharingMode(a.sharing)
                ->setPerformanceMode(a.perf)
                ->setFormat(a.format)
                ->setSampleRate(rate)
                ->setChannelCount(channels)
                ->setUsage(oboe::Usage::Media)
                ->setContentType(oboe::ContentType::Music)
                // No session means no effect can be attached to this stream.
                ->setSessionId(oboe::SessionId::None)
                // The platform spatialiser resamples and virtualises; both are
                // processing we are here to avoid.
                ->setSpatializationBehavior(oboe::SpatializationBehavior::Never)
                ->setIsContentSpatialized(true)
                // Any of these silently reshaping the stream would make the
                // whole exercise pointless, so they fail the open instead.
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::None)
                ->setFormatConversionAllowed(false)
                ->setChannelConversionAllowed(false)
                ->setDataCallback(this)
                ->setErrorCallback(this);
        if (deviceId > 0) builder.setDeviceId(deviceId);

        std::shared_ptr<oboe::AudioStream> s;
        last = builder.openStream(s);
        if (last != oboe::Result::OK || !s) continue;

        // AAudio echoes a requested rate back in SHARED mode whether or not
        // the hardware runs at it (see AudioProbe), so this check only catches
        // an outright refusal -- the rate policy upstream is what makes the
        // request one the device declared in the first place.
        if (s->getSampleRate() != rate || s->getChannelCount() != channels) {
            LOGW("open granted %d Hz/%d ch for a %d Hz/%d ch request; rejecting",
                 s->getSampleRate(), s->getChannelCount(), rate, channels);
            s->close();
            last = oboe::Result::ErrorInvalidRate;
            continue;
        }

        stream = s;
        sampleRate = s->getSampleRate();
        channelCount = s->getChannelCount();
        streamFormat = s->getFormat();
        // write() only converts between I16 and Float. A 24/32-bit stream
        // would be filled with the wrong sample size -- 2 or 4 bytes into a
        // 3- or 4-byte frame -- shifting every sample after the first by a
        // channel. Reject it so the next attempt (or the shared fallback) is
        // tried instead of playing noise.
        if (streamFormat != oboe::AudioFormat::I16 && streamFormat != oboe::AudioFormat::Float) {
            LOGW("granted %s, which this output cannot convert to; rejecting",
                 formatName(streamFormat));
            stream->close();
            stream.reset();
            last = oboe::Result::ErrorInvalidFormat;
            continue;
        }
        bytesPerFrame = bytesPerSampleOf(streamFormat) * channelCount;
        if (bytesPerFrame <= 0) {
            LOGW("granted an unusable format %s", formatName(streamFormat));
            stream->close();
            stream.reset();
            last = oboe::Result::ErrorInvalidFormat;
            continue;
        }
        converting = streamFormat != wanted;
        exclusiveGranted = s->getSharingMode() == oboe::SharingMode::Exclusive;
        openedAtNanos_ = nowNanos();
        // Only an exclusive/MMAP stream wakes fast enough to be worth pinning.
        haveEffMask_ = exclusiveGranted && efficiencyCores(&effMask_);
        pinned_.store(!haveEffMask_, std::memory_order_relaxed);
        mmapUsed = oboe::OboeExtensions::isMMapUsed(s.get());
        mmapQueryAvailable = oboe::OboeExtensions::isMMapSupported();
        latencyFrames = s->getBufferSizeInFrames();
        openResult = oboe::convertToText(last);

        // Rounded up to a power of two so the wrap is a mask rather than a
        // modulo in the callback's path.
        size_t wanted_bytes = static_cast<size_t>(ringFrames) * bytesPerFrame;
        size_t capacity = 1;
        while (capacity < wanted_bytes) capacity <<= 1;
        // On a rebuild the ring still holds audio the writer already handed
        // over; throwing it away would be an audible gap for no reason.
        if (!preserveRing || ringBytes_ != capacity) {
            ring_.assign(capacity, 0);
            ringBytes_ = capacity;
            ringMask_ = capacity - 1;
            readPos_.store(writePos_.load(std::memory_order_acquire),
                           std::memory_order_release);
        }

        LOGI("open: %d Hz %d ch %s, sharing=%s perf=%s mmap=%s burst=%d buffer=%d "
             "(ring %zu bytes)%s",
             sampleRate, channelCount, formatName(streamFormat),
             sharingName(s->getSharingMode()), perfName(s->getPerformanceMode()),
             mmapUsed ? "yes" : (mmapQueryAvailable ? "no" : "unknown"),
             s->getFramesPerBurst(), s->getBufferSizeInFrames(), capacity,
             converting ? " CONVERTING" : "");
        return true;
    }

    openResult = oboe::convertToText(last);
    LOGW("open failed for %d Hz %d ch: %s", rate, channels, openResult.c_str());
    return false;
}

void BitPerfectOutput::close() {
    if (stream) {
        // Logged because the *order* of this against the next stream's open is
        // what decides whether the device gets to change rate at all: a new
        // stream opened while this one still holds the device is attached to
        // the thread this one is running on, and AudioFlinger resamples it.
        LOGI("close: %d Hz stream released", sampleRate);
        stream->requestStop();
        stream->close();
        stream.reset();
    }
}

BitPerfectOutput::Rebuild BitPerfectOutput::pumpRebuild() {
    if (!needsReopen_.exchange(false, std::memory_order_relaxed)) {
        return Rebuild::NotNeeded;
    }
    {
        if (superseded_.load(std::memory_order_relaxed)) {
            // Another output owns the device now. Rebuilding would drag the
            // hardware back to this stream's rate, so this one stays down and
            // its remaining audio is dropped; the writer is told the bytes
            // went somewhere so its renderer keeps draining rather than
            // stalling on a stream that is never coming back.
            //
            // Deliberately *not* marked disconnected. That flag means "ask
            // Media3 to recreate this output", which is the opposite of what
            // is wanted here -- and doing it was measured as a very loud
            // fault: the sink threw a recoverable write error, Media3 built
            // the outgoing player a fresh output without the crossfade's
            // volume ramp, and both tracks played at full level into each
            // other until they clipped.
            LOGI("superseded; going quiet instead of rebuilding at %d Hz", openRate_);
            return Rebuild::Superseded;
        }
        const int64_t now = nowNanos();

        // Space the attempts out when a rebuilt stream keeps dying at once.
        //
        // A rebuild is normally the right answer and the right time is now:
        // the device was reconfigured, the stream is gone, and the audio has
        // somewhere to go again within a few tens of milliseconds. But when
        // the platform is churning -- measured after changing the system's
        // sound-effect mode, which tears down the effect chain and leaves it
        // recreating the underlying AudioTrack over and over -- every stream
        // we open is disconnected immediately, and reopening from inside
        // `write()` means we do it as fast as the renderer feeds us. Twenty
        // opens per track, no audio, and the loop never settled: we were
        // feeding the very churn we were trying to ride out.
        //
        // So a stream that dies almost as soon as it is built earns a wait
        // before the next attempt, doubling up to a ceiling, and any stream
        // that survives properly clears it.
        if (nextRebuildAllowedAt_ != 0 && now < nextRebuildAllowedAt_) {
            // Still inside a wait we already decided on. The bytes are dropped
            // rather than queued: by the time the stream comes back this audio
            // is late anyway.
            needsReopen_.store(true, std::memory_order_relaxed);
            return Rebuild::Waiting;
        }
        if (lastRebuildNanos_ != 0) {
            const int64_t lived = now - lastRebuildNanos_;
            if (lived < kRebuildStableNanos) {
                rebuildBackoffNanos_ = rebuildBackoffNanos_ == 0
                        ? kRebuildBackoffStartNanos
                        : std::min(rebuildBackoffNanos_ * 2, kRebuildBackoffMaxNanos);
                // A wait starts now, rather than being measured against a
                // rebuild that is already in the past.
                nextRebuildAllowedAt_ = now + rebuildBackoffNanos_;
                LOGW("rebuilt stream lived %lld ms; waiting %lld ms before the next attempt",
                     static_cast<long long>(lived / 1000000),
                     static_cast<long long>(rebuildBackoffNanos_ / 1000000));
                needsReopen_.store(true, std::memory_order_relaxed);
                return Rebuild::Waiting;
            }
            rebuildBackoffNanos_ = 0;
            nextRebuildAllowedAt_ = 0;
        }

        if (reopen()) {
            reopenFailures_ = 0;
            firstReopenFailureNanos_ = 0;
            lastRebuildNanos_ = now;
            return Rebuild::Ready;
        } else {
            // Give up on a clock, not on a count.
            //
            // Three attempts sounds patient and is not: they are made from
            // consecutive `write()` calls with nothing in between, so all
            // three are spent in microseconds. What they are waiting for takes
            // seconds -- this device's audio server dies under
            // `setPreferredMixerAttributes`, and until it is back every rebuild
            // fails with `Operation not permitted`. Measured in the worst-case
            // run: four tracks of twenty-eight never started at all, each of
            // them logging `dead IAudioTrack`, `failed status -32, retries 3`
            // and then an error to the player, while the server was still
            // coming up.
            //
            // So the stream keeps trying for as long as a restart plausibly
            // takes, and spaces the attempts out instead of burning them.
            ++reopenFailures_;
            if (firstReopenFailureNanos_ == 0) firstReopenFailureNanos_ = now;
            const int64_t waited = now - firstReopenFailureNanos_;
            if (waited >= kReopenDeadlineNanos) {
                LOGW("giving up after %lld ms and %d failed rebuilds",
                     static_cast<long long>(waited / 1000000), reopenFailures_);
                disconnected.store(true, std::memory_order_relaxed);
                firstReopenFailureNanos_ = 0;
                reopenFailures_ = 0;
                return Rebuild::GaveUp;
            }
            // Space the next attempt out even though nothing has been rebuilt
            // yet. Without this a stream that cannot come back is retried by
            // every write() -- the writer never blocks on a ring nobody drains
            // -- which is hundreds of opens a second against the audio policy
            // service. Measured on the 9S: dozens of failed exclusive opens
            // within milliseconds, sustained for fourteen seconds.
            rebuildBackoffNanos_ = rebuildBackoffNanos_ == 0
                    ? kRebuildBackoffStartNanos
                    : std::min(rebuildBackoffNanos_ * 2, kRebuildBackoffMaxNanos);
            nextRebuildAllowedAt_ = now + rebuildBackoffNanos_;
            LOGW("rebuild failed (%d in a row); waiting %lld ms before the next attempt",
                 reopenFailures_, static_cast<long long>(rebuildBackoffNanos_ / 1000000));
            needsReopen_.store(true, std::memory_order_relaxed);
            return Rebuild::Waiting;
        }
    }
}

int32_t BitPerfectOutput::write(const uint8_t *data, int32_t bytes) {
    switch (pumpRebuild()) {
        case Rebuild::NotNeeded:
        case Rebuild::Ready:
            break;
        // The bytes are reported as taken rather than queued: by the time the
        // stream comes back this audio is late anyway, and telling the writer
        // otherwise stalls its renderer on a stream that may never return.
        case Rebuild::Superseded:
        case Rebuild::Waiting:
            return bytes;
        // `disconnected` is set; the Java side turns the next write into a
        // recoverable error, which is Media3's cue to build a fresh output.
        case Rebuild::GaveUp:
            break;
    }
    if (!stream || bytesPerFrame <= 0) return 0;

    const int srcBytesPerSample = sourceEncoding == kSrcFloat ? 4 : 2;
    const int dstBytesPerSample = bytesPerSampleOf(streamFormat);
    const uint64_t w = writePos_.load(std::memory_order_relaxed);
    const uint64_t r = readPos_.load(std::memory_order_acquire);
    const size_t free_bytes = ringBytes_ - static_cast<size_t>(w - r);

    // In ring (stream) bytes, whole frames only: a partial frame in the ring
    // would shift every following sample by a channel.
    const int32_t srcFrames = bytes / (srcBytesPerSample * channelCount);
    const size_t freeFrames = free_bytes / bytesPerFrame;
    const int32_t frames =
            static_cast<int32_t>(std::min<size_t>(srcFrames, freeFrames));
    if (frames <= 0) return 0;

    const size_t offset = static_cast<size_t>(w) & ringMask_;
    const size_t dstBytes = static_cast<size_t>(frames) * bytesPerFrame;
    const size_t firstChunk = std::min(dstBytes, ringBytes_ - offset);

    if (!converting) {
        std::memcpy(ring_.data() + offset, data, firstChunk);
        if (dstBytes > firstChunk) {
            std::memcpy(ring_.data(), data + firstChunk, dstBytes - firstChunk);
        }
    } else {
        // The fallback path: the device refused the source's own format, so
        // one conversion happens and it happens here, on the writer's thread.
        const int32_t samples = frames * channelCount;
        // Branch hoisted out of the loop and the ring position kept as a
        // running index: this runs for every sample of every track.
        uint8_t *ring = ring_.data();
        size_t at = offset;
        if (sourceEncoding == kSrcI16) {
            const auto *src = reinterpret_cast<const int16_t *>(data);
            for (int32_t i = 0; i < samples; i++) {
                // Exactly representable, so this direction loses nothing.
                float f = static_cast<float>(src[i]) * (1.0f / 32768.0f);
                std::memcpy(ring + at, &f, 4);
                at = (at + 4) & ringMask_;
            }
        } else {
            const auto *src = reinterpret_cast<const float *>(data);
            for (int32_t i = 0; i < samples; i++) {
                float scaled = src[i] * 32768.0f;
                if (scaled > 32767.0f) scaled = 32767.0f;
                if (scaled < -32768.0f) scaled = -32768.0f;
                auto v = static_cast<int16_t>(scaled < 0 ? scaled - 0.5f : scaled + 0.5f);
                std::memcpy(ring + at, &v, 2);
                at = (at + 2) & ringMask_;
            }
        }
    }

    writePos_.store(w + dstBytes, std::memory_order_release);
    draining_.store(false, std::memory_order_relaxed);
    drained_.store(false, std::memory_order_relaxed);
    return frames * srcBytesPerSample * channelCount;
}

oboe::DataCallbackResult BitPerfectOutput::onAudioReady(oboe::AudioStream *,
                                                        void *audioData,
                                                        int32_t numFrames) {
    if (!pinned_.load(std::memory_order_relaxed)) {
        pinned_.store(true, std::memory_order_relaxed);
        // tid 0 = this thread. Failure is harmless: it just stays where it was.
        sched_setaffinity(0, sizeof effMask_, &effMask_);
    }
    auto *out = static_cast<uint8_t *>(audioData);
    const size_t wanted = static_cast<size_t>(numFrames) * bytesPerFrame;

    const uint64_t r = readPos_.load(std::memory_order_relaxed);
    const uint64_t w = writePos_.load(std::memory_order_acquire);
    const size_t available = static_cast<size_t>(w - r);
    const size_t take = std::min(wanted, available);

    if (take > 0) {
        const size_t offset = static_cast<size_t>(r) & ringMask_;
        const size_t firstChunk = std::min(take, ringBytes_ - offset);
        std::memcpy(out, ring_.data() + offset, firstChunk);
        if (take > firstChunk) {
            std::memcpy(out + firstChunk, ring_.data(), take - firstChunk);
        }
        readPos_.store(r + take, std::memory_order_release);
        framesPlayed_.fetch_add(static_cast<int64_t>(take / bytesPerFrame),
                                std::memory_order_relaxed);
        progressNanos_.store(nowNanos(), std::memory_order_relaxed);
    }

    if (take < wanted) {
        std::memset(out + take, 0, wanted - take);
        if (draining_.load(std::memory_order_relaxed)) {
            // Everything written has been handed over: the position may now
            // run all the way up to the written count, which is what tells
            // Media3 the track is finished.
            drained_.store(true, std::memory_order_relaxed);
        } else if (playing_.load(std::memory_order_relaxed)) {
            underruns.fetch_add(1, std::memory_order_relaxed);
        }
    }

    applyVolume(audioData, numFrames);
    // Never Stop: the tail sitting in the hardware buffer is still playing,
    // and stopping the stream here would cut it off.
    return oboe::DataCallbackResult::Continue;
}

void BitPerfectOutput::applyVolume(void *audioData, int32_t numFrames) const {
    const float v = volume.load(std::memory_order_relaxed);
    // The bit-perfect case is the one that matters: at unity nothing is
    // multiplied, so the bytes reaching the DAC are the bytes decoded.
    if (v == 1.0f) return;
    const int32_t samples = numFrames * channelCount;
    if (streamFormat == oboe::AudioFormat::Float) {
        auto *p = static_cast<float *>(audioData);
        for (int32_t i = 0; i < samples; i++) p[i] *= v;
    } else if (streamFormat == oboe::AudioFormat::I16) {
        auto *p = static_cast<int16_t *>(audioData);
        for (int32_t i = 0; i < samples; i++) {
            float s = static_cast<float>(p[i]) * v;
            if (s > 32767.0f) s = 32767.0f;
            if (s < -32768.0f) s = -32768.0f;
            p[i] = static_cast<int16_t>(s < 0 ? s - 0.5f : s + 0.5f);
        }
    }
}

void BitPerfectOutput::onErrorAfterClose(oboe::AudioStream *, oboe::Result result) {
    // Two very different things arrive here: the output being reopened under
    // us (routine, and our own mixer-preference request causes it), and the
    // device actually going away. They are indistinguishable at this point, so
    // both ask for a rebuild and only a rebuild that keeps failing is reported
    // as a disconnect. See [reopen].
    LOGW("stream error after close: %s -- will rebuild", oboe::convertToText(result));
    needsReopen_.store(true, std::memory_order_relaxed);
}

bool BitPerfectOutput::reopen() {
    const int32_t previousBytesPerFrame = bytesPerFrame;
    // A stream that was exclusive is rebuilt exclusive. Our own mixer-rate
    // request disconnects the stream right after the open, and rebuilding it
    // shared -- as this used to -- turned every successful exclusive open into
    // a shared one a moment later.
    // ...unless it was lost within seconds of opening. That is what an audio
    // server abort looks like from here (the platform restarts it and every
    // stream is disconnected), and rebuilding exclusive straight into the same
    // crash is a loop.
    const bool wasExclusive =
            exclusiveGranted && (nowNanos() - openedAtNanos_) > kExclusiveMinLifeNanos;
    // Oboe has already closed it; dropping our handle is all that is left.
    stream.reset();

    if (!open(openRate_, openChannels_, openSrcEncoding_, openDeviceId_,
              openRingFrames_, openAllowShared_, /* tryExclusive = */ wasExclusive,
              /* preserveRing = */ true)) {
        return false;
    }
    if (bytesPerFrame != previousBytesPerFrame) {
        // A different frame size means what is in the ring is no longer
        // frames; better a short silence than a burst of noise.
        LOGW("rebuilt with a different frame size; dropping %d buffered bytes",
             static_cast<int>(writePos_.load() - readPos_.load()));
        readPos_.store(writePos_.load(std::memory_order_acquire),
                       std::memory_order_release);
    }
    if (playing_.load(std::memory_order_relaxed)) stream->requestStart();
    rebuildCount_.fetch_add(1, std::memory_order_relaxed);
    // The new stream gets its own half second before anything calls it stalled.
    // Without this it inherits the timestamp from before the disconnect, which
    // by definition is already older than the rebuild took -- so the sink saw
    // a stall on a stream that had just come back and flushed away the ring we
    // went to the trouble of preserving.
    progressNanos_.store(nowNanos(), std::memory_order_relaxed);
    LOGI("stream rebuilt at %d Hz", sampleRate);
    return true;
}

void BitPerfectOutput::play() {
    // The flag is set whether or not there is a stream to start. Between a
    // disconnect and a successful rebuild there is none, and [reopen] starts
    // the stream it builds only if this says playback is wanted -- so a
    // play/pause that arrived in that window used to be forgotten, and the
    // rebuilt stream either stayed silent or resumed on its own against a
    // player that had been paused.
    playing_.store(true, std::memory_order_relaxed);
    progressNanos_.store(nowNanos(), std::memory_order_relaxed);
    started_.store(true, std::memory_order_relaxed);
    if (!stream) return;
    stream->requestStart();
}

void BitPerfectOutput::pause() {
    playing_.store(false, std::memory_order_relaxed);
    if (!stream) return;
    stream->requestPause();
}

void BitPerfectOutput::stop() {
    draining_.store(true, std::memory_order_relaxed);
}

void BitPerfectOutput::flush() {
    // Same reasoning as [play]: the bookkeeping happens even when there is no
    // stream to flush, so a rebuild does not resurrect audio the sink has
    // already thrown away.
    if (stream) {
        stream->requestPause();
        stream->requestFlush();
    }
    playing_.store(false, std::memory_order_relaxed);
    draining_.store(false, std::memory_order_relaxed);
    drained_.store(false, std::memory_order_relaxed);
    started_.store(false, std::memory_order_relaxed);
    // Both indices move to the same value rather than to zero, so a callback
    // that runs between the two stores sees an empty ring, never a full one.
    const uint64_t w = writePos_.load(std::memory_order_acquire);
    readPos_.store(w, std::memory_order_release);
    framesPlayed_.store(0, std::memory_order_relaxed);
    underruns.store(0, std::memory_order_relaxed);
    progressNanos_.store(nowNanos(), std::memory_order_relaxed);
}

int64_t BitPerfectOutput::positionFrames() {
    // The end of a track, with no stream left to play it out.
    //
    // Media3 ends a track when the position reaches the frame count it wrote,
    // and the position only moves when the callback takes frames out of the
    // ring. A stream that is disconnected while the track is finishing has no
    // callback, so the position stops one ring short of the end and the track
    // never ends -- no error, no next track, a transport that simply stops.
    //
    // That is not a corner case here: the rate look-ahead deliberately claims
    // the *next* track's rate about a second and a half before this one runs
    // out, and claiming a rate reconfigures the device and disconnects exactly
    // this stream. [write] would rebuild it, but nothing writes during a
    // drain, so the rebuild never happens.
    //
    // So the frames still sitting in the ring are written off after a second
    // of nothing: they are audio nobody is ever going to hear, and counting
    // them as played is what lets the track end and the next one start. The
    // ordinary path is untouched -- a stream that comes back plays the ring
    // out and sets `drained_` itself, before this ever fires.
    if (draining_.load(std::memory_order_relaxed) &&
        !drained_.load(std::memory_order_relaxed)) {
        // Try to get the stream back first, and only write the tail off if it
        // will not come.
        //
        // The rebuild used to live in [write] alone, which is never called
        // during a drain -- so a stream disconnected while the track was
        // finishing had nothing to bring it back, and the tail was simply
        // dropped. Measured on a Simgot DAC, 48 kHz handing over to 44.1 kHz:
        // the look-ahead claimed 44100, that reconfiguration disconnected the
        // playing stream, and 12480 frames -- 260 ms of the ending -- were
        // written off. The rebuild that would have played them takes about
        // twenty milliseconds.
        pumpRebuild();
    }

    if (draining_.load(std::memory_order_relaxed) &&
        !drained_.load(std::memory_order_relaxed) &&
        (superseded_.load(std::memory_order_relaxed) ||
         needsReopen_.load(std::memory_order_relaxed) || !stream)) {
        const int64_t since = nowNanos() - progressNanos_.load(std::memory_order_relaxed);
        if (since > kDrainGiveUpNanos) {
            const uint64_t w = writePos_.load(std::memory_order_acquire);
            const uint64_t r = readPos_.load(std::memory_order_relaxed);
            if (w != r && bytesPerFrame > 0) {
                const int64_t lost = static_cast<int64_t>((w - r) / bytesPerFrame);
                framesPlayed_.fetch_add(lost, std::memory_order_relaxed);
                readPos_.store(w, std::memory_order_release);
                LOGW("end of track with the stream down; writing off %lld unplayed frames",
                     static_cast<long long>(lost));
            }
            drained_.store(true, std::memory_order_relaxed);
        }
    }

    const int64_t played = framesPlayed_.load(std::memory_order_relaxed);
    if (drained_.load(std::memory_order_relaxed)) return played;
    // What is still inside the hardware buffer has been handed over but not
    // heard, so it is not position yet.
    const int64_t inFlight = latencyFrames;
    return played > inFlight ? played - inFlight : 0;
}

bool BitPerfectOutput::stalled() const {
    if (!playing_.load(std::memory_order_relaxed)) return false;
    if (drained_.load(std::memory_order_relaxed)) return false;

    // A stream waiting to be rebuilt is not a stalled one, and saying it is
    // costs the recovery.
    //
    // `DefaultAudioSink.handleBuffer` answers a stalled output by flushing
    // itself -- "Resetting stalled audio output" -- and telling the renderer
    // the buffer was taken. Measured against what happens here after a rate
    // change: the device is reconfigured, this stream is disconnected, and
    // [write] spaces its rebuild attempts out over as much as two seconds.
    // The ring stops draining for the whole of that, which is four times the
    // half-second this used to call a stall, so the sink flushed -- throwing
    // away the audio that was queued, resetting the position, and starting the
    // same half-second clock again. Flush, wait, flush, for as long as the
    // rebuild took: no sound, a position that would not move, and finally a
    // renderer error. That is the "the track never comes in, it retries a few
    // times and then skips" this device shows on Hi-Res Output.
    //
    // The rebuild is the recovery, and it has its own deadline: after
    // [kReopenDeadlineNanos] of failure [write] sets `disconnected`, which the
    // Java side turns into a *recoverable* write error -- the signal that asks
    // Media3 to build a fresh output, which is the right answer and the one
    // this was pre-empting.
    if (needsReopen_.load(std::memory_order_relaxed)) return false;
    // Likewise a superseded stream: it is deliberately quiet while a newer
    // output owns the device, so its ring never drains and every half second
    // of that used to read as a fault.
    if (superseded_.load(std::memory_order_relaxed)) return false;

    const uint64_t w = writePos_.load(std::memory_order_acquire);
    const uint64_t r = readPos_.load(std::memory_order_relaxed);
    if (w == r) return false;  // nothing to play is not a stall
    const int64_t since = nowNanos() - progressNanos_.load(std::memory_order_relaxed);
    return since > 500LL * 1000000LL;
}

BitPerfectOutput *from(jlong handle) {
    return reinterpret_cast<BitPerfectOutput *>(handle);
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeIsExclusive(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return (o && o->exclusiveGranted) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeSetLowPower(JNIEnv *, jobject, jboolean on) {
    g_lowPower.store(on == JNI_TRUE, std::memory_order_relaxed);
}

JNIEXPORT jlong JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeOpen(
        JNIEnv *, jobject, jint sampleRate, jint channelCount, jint sourceEncoding,
        jint deviceId, jint ringFrames, jboolean allowSharedFallback,
        jboolean tryExclusive) {
    auto *out = new BitPerfectOutput();
    if (!out->open(sampleRate, channelCount, sourceEncoding, deviceId, ringFrames,
                   allowSharedFallback == JNI_TRUE, tryExclusive == JNI_TRUE)) {
        delete out;
        return 0;
    }
    return reinterpret_cast<jlong>(out);
}

JNIEXPORT jstring JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeDescribe(JNIEnv *env, jobject, jlong handle) {
    auto *o = from(handle);
    std::string s;
    if (!o || !o->stream) {
        s = "opened=false";
        return env->NewStringUTF(s.c_str());
    }
    s += "opened=true";
    s += ";sampleRate=" + std::to_string(o->sampleRate);
    s += ";channels=" + std::to_string(o->channelCount);
    s += ";format=" + std::string(formatName(o->streamFormat));
    s += ";converting=" + std::string(o->converting ? "true" : "false");
    s += ";sharingMode=" + std::string(sharingName(o->stream->getSharingMode()));
    s += ";performanceMode=" + std::string(perfName(o->stream->getPerformanceMode()));
    s += ";mmapUsed=" + std::string(o->mmapUsed ? "true" : "false");
    s += ";mmapQueryAvailable=" + std::string(o->mmapQueryAvailable ? "true" : "false");
    s += ";framesPerBurst=" + std::to_string(o->stream->getFramesPerBurst());
    s += ";bufferSize=" + std::to_string(o->stream->getBufferSizeInFrames());
    s += ";deviceId=" + std::to_string(o->stream->getDeviceId());
    s += ";api=" + std::string(o->stream->getAudioApi() == oboe::AudioApi::AAudio
                                       ? "AAudio" : "OpenSLES");
    s += ";sessionId=" + std::to_string(static_cast<int>(o->stream->getSessionId()));
    return env->NewStringUTF(s.c_str());
}

JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeWrite(
        JNIEnv *env, jobject, jlong handle, jobject buffer, jint offset, jint bytes) {
    auto *o = from(handle);
    if (!o) return 0;
    auto *base = static_cast<uint8_t *>(env->GetDirectBufferAddress(buffer));
    if (base == nullptr) return -1;
    return o->write(base + offset, bytes);
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativePlay(JNIEnv *, jobject, jlong handle) {
    if (auto *o = from(handle)) o->play();
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativePause(JNIEnv *, jobject, jlong handle) {
    if (auto *o = from(handle)) o->pause();
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeStop(JNIEnv *, jobject, jlong handle) {
    if (auto *o = from(handle)) o->stop();
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeFlush(JNIEnv *, jobject, jlong handle) {
    if (auto *o = from(handle)) o->flush();
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeClose(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    if (!o) return;
    o->close();
    delete o;
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeSetVolume(
        JNIEnv *, jobject, jlong handle, jfloat volume) {
    if (auto *o = from(handle)) o->volume.store(volume, std::memory_order_relaxed);
}

JNIEXPORT jlong JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativePositionFrames(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return o ? o->positionFrames() : 0;
}

JNIEXPORT jlong JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeBufferFrames(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return o ? o->ringFrames() : 0;
}

JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeSampleRate(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return o ? o->sampleRate : 0;
}

JNIEXPORT jboolean JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeIsStalled(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return (o && o->stalled()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeUnderrunCount(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return o ? o->underruns.load(std::memory_order_relaxed) : 0;
}

JNIEXPORT jboolean JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeIsDisconnected(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return (o && o->disconnected.load(std::memory_order_relaxed)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeSupersede(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    if (o) o->supersede();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeIsSuperseded(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return (o && o->isSuperseded()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_BitPerfectOutput_nativeRebuildCount(JNIEnv *, jobject, jlong handle) {
    auto *o = from(handle);
    return o ? o->rebuildCount() : 0;
}

} // extern "C"
