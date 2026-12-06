// Output-path probe.
//
// Answers the one question the Java/Kotlin side cannot: what does the device
// actually give us when we ask for an exclusive, MMAP-backed stream? Requesting
// EXCLUSIVE is not the same as getting it -- Oboe silently falls back to SHARED,
// which puts us back behind the mixer and behind whatever the OEM has attached
// to the output mix. So we open a stream, read back what we were really given,
// and report both.

#include <jni.h>
#include <string>
#include <oboe/Oboe.h>
#include <oboe/OboeExtensions.h>

namespace {

const char *sharingModeName(oboe::SharingMode m) {
    switch (m) {
        case oboe::SharingMode::Exclusive: return "EXCLUSIVE";
        case oboe::SharingMode::Shared:    return "SHARED";
        default:                           return "UNKNOWN";
    }
}

const char *perfModeName(oboe::PerformanceMode m) {
    switch (m) {
        case oboe::PerformanceMode::LowLatency: return "LOW_LATENCY";
        case oboe::PerformanceMode::PowerSaving: return "POWER_SAVING";
        case oboe::PerformanceMode::None:       return "NONE";
        default:                                 return "UNKNOWN";
    }
}

const char *audioApiName(oboe::AudioApi a) {
    switch (a) {
        case oboe::AudioApi::AAudio:   return "AAudio";
        case oboe::AudioApi::OpenSLES: return "OpenSLES";
        default:                       return "Unspecified";
    }
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_org_voidpulse_audio_AudioProbe_nativeProbe(
        JNIEnv *env, jobject /* this */, jint requestedRate, jint deviceId,
        jint formatCode, jint sharingCode, jint perfCode, jint channelCount) {

    // MMAP is granted for narrow combinations only, and which ones varies by
    // device. Sweeping format/sharing/performance is the only way to find out
    // whether a device has an exclusive path at all.
    const auto format = formatCode == 1 ? oboe::AudioFormat::I16 : oboe::AudioFormat::Float;
    const auto sharing = sharingCode == 1 ? oboe::SharingMode::Shared
                                          : oboe::SharingMode::Exclusive;
    oboe::PerformanceMode perf;
    switch (perfCode) {
        case 1:  perf = oboe::PerformanceMode::None; break;
        case 2:  perf = oboe::PerformanceMode::PowerSaving; break;
        default: perf = oboe::PerformanceMode::LowLatency; break;
    }

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
            ->setSharingMode(sharing)
            ->setPerformanceMode(perf)
            ->setFormat(format)
            ->setChannelCount(channelCount > 0 ? channelCount : 2)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            // Asking the device for a rate it does not want, and letting it
            // resample, is exactly what we are trying to avoid.
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::None)
            // Same as the real stream (bitperfect_output.cpp): a probe that
            // differs from it answers a different question.
            ->setSessionId(oboe::SessionId::None)
            ->setSpatializationBehavior(oboe::SpatializationBehavior::Never)
            ->setIsContentSpatialized(true)
            ->setFormatConversionAllowed(false)
            ->setChannelConversionAllowed(false);

    if (requestedRate > 0) builder.setSampleRate(requestedRate);
    if (deviceId > 0) builder.setDeviceId(deviceId);

    std::shared_ptr<oboe::AudioStream> stream;
    oboe::Result result = builder.openStream(stream);

    std::string out;
    out += "requestedRate=" + std::to_string(requestedRate);
    out += ";reqFormat=" + std::string(format == oboe::AudioFormat::I16 ? "I16" : "Float");
    out += ";reqSharing=" + std::string(sharingModeName(sharing));
    out += ";reqPerf=" + std::string(perfModeName(perf));
    out += ";result=" + std::string(oboe::convertToText(result));

    if (result != oboe::Result::OK || !stream) {
        out += ";opened=false";
        return env->NewStringUTF(out.c_str());
    }

    const bool mmap = oboe::OboeExtensions::isMMapUsed(stream.get());

    out += ";opened=true";
    out += ";api=" + std::string(audioApiName(stream->getAudioApi()));
    out += ";sharingMode=" + std::string(sharingModeName(stream->getSharingMode()));
    out += ";performanceMode=" + std::string(perfModeName(stream->getPerformanceMode()));
    out += ";mmapUsed=" + std::string(mmap ? "true" : "false");
    out += ";mmapSupported=" +
           std::string(oboe::OboeExtensions::isMMapSupported() ? "true" : "false");
    out += ";sampleRate=" + std::to_string(stream->getSampleRate());
    out += ";channels=" + std::to_string(stream->getChannelCount());
    out += ";format=" + std::to_string(static_cast<int>(stream->getFormat()));
    out += ";framesPerBurst=" + std::to_string(stream->getFramesPerBurst());
    out += ";bufferCapacity=" + std::to_string(stream->getBufferCapacityInFrames());
    out += ";deviceId=" + std::to_string(stream->getDeviceId());

    stream->close();
    return env->NewStringUTF(out.c_str());
}
