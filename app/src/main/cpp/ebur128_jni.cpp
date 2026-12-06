// JNI bridge to libebur128, for ReplayGain analysis.
//
// The desktop measures untagged files with `rganalysis` (player_dsp.py's
// `_run_rganalysis`). That is ReplayGain 1.0; this is EBU R128 / ReplayGain
// 2.0, which is the same idea with a defined reference (-18 LUFS) and a
// standard measurement. Levels can differ by a decibel or so between the two,
// which is why the writer records the reference alongside the gain.

#include <jni.h>
#include <android/log.h>
#include <cmath>
#include <cstdlib>

#include "ebur128.h"

#define LOG_TAG "VoidPulseGain"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_voidpulse_audio_LoudnessAnalyzer_nativeCreate(
        JNIEnv *, jobject, jint channels, jint sampleRate) {
    if (channels <= 0 || sampleRate <= 0) return 0;
    // Sample peak as well as loudness: ReplayGain carries a peak so a player
    // can avoid clipping when it applies a positive gain.
    ebur128_state *st = ebur128_init(
            (unsigned) channels, (unsigned) sampleRate,
            EBUR128_MODE_I | EBUR128_MODE_SAMPLE_PEAK);
    return reinterpret_cast<jlong>(st);
}

JNIEXPORT jint JNICALL
Java_org_voidpulse_audio_LoudnessAnalyzer_nativeAdd(
        JNIEnv *env, jobject, jlong handle, jshortArray pcm, jint frames) {
    auto *st = reinterpret_cast<ebur128_state *>(handle);
    if (!st || frames <= 0) return -1;
    // Critical rather than GetShortArrayElements: this runs once per decoded
    // buffer over a whole library, and the copy would be the dominant cost.
    auto *data = (jshort *) env->GetPrimitiveArrayCritical(pcm, nullptr);
    if (!data) return -1;
    int rc = ebur128_add_frames_short(st, data, (size_t) frames);
    env->ReleasePrimitiveArrayCritical(pcm, data, JNI_ABORT);
    return rc;
}

/** Integrated loudness in LUFS, or NaN when there is not enough audio. */
JNIEXPORT jdouble JNICALL
Java_org_voidpulse_audio_LoudnessAnalyzer_nativeLoudness(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<ebur128_state *>(handle);
    if (!st) return NAN;
    double lufs = NAN;
    if (ebur128_loudness_global(st, &lufs) != EBUR128_SUCCESS) return NAN;
    return lufs;
}

/** Highest absolute sample across all channels, 0..1+. */
JNIEXPORT jdouble JNICALL
Java_org_voidpulse_audio_LoudnessAnalyzer_nativePeak(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<ebur128_state *>(handle);
    if (!st) return 0.0;
    double highest = 0.0;
    for (unsigned c = 0; c < st->channels; ++c) {
        double p = 0.0;
        if (ebur128_sample_peak(st, c, &p) == EBUR128_SUCCESS && p > highest) highest = p;
    }
    return highest;
}

JNIEXPORT void JNICALL
Java_org_voidpulse_audio_LoudnessAnalyzer_nativeDestroy(JNIEnv *, jobject, jlong handle) {
    auto *st = reinterpret_cast<ebur128_state *>(handle);
    if (st) ebur128_destroy(&st);
}

} // extern "C"
