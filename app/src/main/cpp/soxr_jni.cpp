// JNI bridge to libsoxr.
//
// The desktop pipes audio through python-soxr's ResampleStream at VHQ
// (resampler.py:109). This exposes the same libsoxr streaming API with the
// same quality setting, so the conversion the user hears is produced by the
// same code on both platforms.
//
// Only the streaming path is wrapped: soxr_process with input, then a final
// call with a null input to drain the filter's tail. That is exactly what the
// GStreamer bin does around it, minus the event plumbing Media3 handles.

#include <jni.h>
#include <android/log.h>
#include <cstdlib>
#include <cstring>
#include <new>

#include "soxr.h"

#define LOG_TAG "VoidPulseSoxr"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

struct Stream {
    soxr_t soxr = nullptr;
    unsigned channels = 0;
    double inRate = 0;
    double outRate = 0;
};

} // namespace

extern "C" {

/**
 * Create a streaming resampler.
 *
 * Returns 0 on failure. The quality is fixed at VHQ with the linear-phase
 * default, matching python-soxr's `quality='VHQ'`.
 */
JNIEXPORT jlong JNICALL
Java_org_voidpulse_audio_Soxr_nativeCreate(
        JNIEnv *, jobject, jint inRate, jint outRate, jint channels) {
    if (inRate <= 0 || outRate <= 0 || channels <= 0) return 0;

    soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
    soxr_quality_spec_t q = soxr_quality_spec(SOXR_VHQ, 0);
    // One thread: the caller is already on the audio thread and soxr's own
    // thread pool would add scheduling jitter to a real-time path.
    soxr_runtime_spec_t rt = soxr_runtime_spec(1);

    soxr_error_t err = nullptr;
    soxr_t s = soxr_create(inRate, outRate, (unsigned) channels, &err, &io, &q, &rt);
    if (!s || err) {
        LOGE("soxr_create(%d -> %d, %d ch) failed: %s",
             inRate, outRate, channels, err ? err : "unknown");
        if (s) soxr_delete(s);
        return 0;
    }
    auto *st = new(std::nothrow) Stream();
    if (!st) { soxr_delete(s); return 0; }
    st->soxr = s;
    st->channels = (unsigned) channels;
    st->inRate = inRate;
    st->outRate = outRate;
    LOGI("soxr %d -> %d Hz, %d ch, VHQ", inRate, outRate, channels);
    return reinterpret_cast<jlong>(st);
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_Soxr_nativeDelete(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<Stream *>(handle);
    if (!st) return;
    if (st->soxr) soxr_delete(st->soxr);
    delete st;
}

/** Drop the filter state, for a seek. Keeps the stream configured. */
JNIEXPORT void JNICALL
Java_org_voidpulse_audio_Soxr_nativeClear(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<Stream *>(handle);
    if (st && st->soxr) soxr_clear(st->soxr);
}

/**
 * Convert up to `inFrames` frames from `in` into `out`.
 *
 * Both buffers are interleaved float, addressed in frames from the given
 * offsets. `counts` receives {frames consumed, frames produced} -- soxr is
 * allowed to take less than offered when the output fills up, and reporting
 * both lets the caller carry on from where it stopped instead of guessing.
 *
 * @return 0, or -1 on error.
 */
JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_Soxr_nativeProcess(
        JNIEnv *env, jobject, jlong handle,
        jfloatArray in, jint inOffsetFrames, jint inFrames,
        jfloatArray out, jint outOffsetFrames, jint outCapacityFrames,
        jintArray counts) {
    auto *st = reinterpret_cast<Stream *>(handle);
    if (!st || !st->soxr || outCapacityFrames <= 0) return -1;
    const unsigned ch = st->channels;

    // Bounds are checked here rather than trusted from the caller. soxr writes
    // straight into the array through a raw pointer, so an offset or a frame
    // count that does not fit is not a wrong answer but a heap overwrite --
    // and nothing on the Java side can catch that. The arithmetic is done in
    // 64-bit so a large frame count cannot wrap past the comparison.
    if (inOffsetFrames < 0 || inFrames < 0 || outOffsetFrames < 0) return -1;
    if (out == nullptr || counts == nullptr) return -1;
    const auto outNeeded =
            ((jlong) outOffsetFrames + (jlong) outCapacityFrames) * (jlong) ch;
    if (outNeeded > (jlong) env->GetArrayLength(out)) {
        LOGE("output overrun: need %lld floats, array holds %d",
             (long long) outNeeded, env->GetArrayLength(out));
        return -1;
    }
    if (in && inFrames > 0) {
        const auto inNeeded = ((jlong) inOffsetFrames + (jlong) inFrames) * (jlong) ch;
        if (inNeeded > (jlong) env->GetArrayLength(in)) {
            LOGE("input overrun: need %lld floats, array holds %d",
                 (long long) inNeeded, env->GetArrayLength(in));
            return -1;
        }
    }
    if (env->GetArrayLength(counts) < 2) return -1;

    // GetPrimitiveArrayCritical rather than GetFloatArrayElements: this runs
    // on the audio thread once per buffer, and the copy the latter may make is
    // the kind of per-buffer allocation that shows up as a glitch.
    jfloat *inPtr = nullptr;
    if (in && inFrames > 0) {
        inPtr = (jfloat *) env->GetPrimitiveArrayCritical(in, nullptr);
        if (!inPtr) return -1;
    }
    auto *outPtr = (jfloat *) env->GetPrimitiveArrayCritical(out, nullptr);
    if (!outPtr) {
        if (inPtr) env->ReleasePrimitiveArrayCritical(in, inPtr, JNI_ABORT);
        return -1;
    }

    size_t idone = 0, odone = 0;
    soxr_error_t err = soxr_process(
            st->soxr,
            inPtr ? inPtr + (size_t) inOffsetFrames * ch : nullptr,
            (size_t) (inPtr ? inFrames : 0), &idone,
            outPtr + (size_t) outOffsetFrames * ch,
            (size_t) outCapacityFrames, &odone);

    env->ReleasePrimitiveArrayCritical(out, outPtr, 0);
    if (inPtr) env->ReleasePrimitiveArrayCritical(in, inPtr, JNI_ABORT);

    if (err) {
        LOGE("soxr_process: %s", err);
        return -1;
    }
    jint c[2] = {(jint) idone, (jint) odone};
    env->SetIntArrayRegion(counts, 0, 2, c);
    return 0;
}

/** Filter delay in output frames, for sizing the output buffer. */
JNIEXPORT jdouble JNICALL
Java_org_voidpulse_audio_Soxr_nativeDelay(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<Stream *>(handle);
    if (!st || !st->soxr) return 0.0;
    return soxr_delay(st->soxr);
}

} // extern "C"
