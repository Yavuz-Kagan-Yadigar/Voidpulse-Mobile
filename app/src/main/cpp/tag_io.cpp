// Tag read/write over a file descriptor.
//
// Android never hands an app a writable path for media it does not own -- SAF
// gives a ParcelFileDescriptor instead. TagLib's FileStream takes an fd
// directly, so the whole scoped-storage problem reduces to passing the number
// across JNI and never touching a path.
//
// Pictures and lyrics go through TagLib 2.x's complex-property API rather than
// per-format branches (ID3 APIC / FLAC Picture / MP4 covr / Vorbis
// metadata_block_picture), which is what metadata_online.py has to do by hand.

#include <jni.h>
#include <memory>
#include <string>

// Unprefixed, the way TagLib's own headers include each other: built in-tree
// its headers sit in per-format subdirectories rather than a flat <taglib/>.
#include <fileref.h>
#include <tag.h>
#include <tfilestream.h>
#include <tpropertymap.h>
#include <tvariant.h>
#include <audioproperties.h>
// Bit depth is not on the base AudioProperties -- only the lossless formats
// have one, and each declares it on its own subclass.
#include <flacproperties.h>
#include <wavproperties.h>
#include <mp4properties.h>

namespace {

std::string toStd(const TagLib::String &s) { return s.to8Bit(true); }

jstring toJava(JNIEnv *env, const std::string &s) {
    return env->NewStringUTF(s.c_str());
}

std::string jToStd(JNIEnv *env, jstring s) {
    if (s == nullptr) return {};
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(s, chars);
    return out;
}

/** Escape ';' and '=' so the caller can split the reply unambiguously. */
std::string escape(const std::string &in) {
    std::string out;
    out.reserve(in.size());
    for (char c : in) {
        if (c == '\\' || c == ';' || c == '=' || c == '\n') out += '\\';
        if (c == '\n') { out += 'n'; continue; }
        out += c;
    }
    return out;
}

/**
 * Bit depth, or 0 where the format has no such thing.
 *
 * Lossy formats genuinely do not have one -- the desktop shows an empty cell
 * for them too, because mutagen reports `bits_per_sample` only for lossless
 * containers.
 */
int bitsPerSample(const TagLib::AudioProperties *props) {
    if (auto *p = dynamic_cast<const TagLib::FLAC::Properties *>(props))
        return p->bitsPerSample();
    if (auto *p = dynamic_cast<const TagLib::RIFF::WAV::Properties *>(props))
        return p->bitsPerSample();
    if (auto *p = dynamic_cast<const TagLib::MP4::Properties *>(props))
        return p->bitsPerSample();
    return 0;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_org_voidpulse_tags_TagIo_nativeReadTags(JNIEnv *env, jobject, jint fd) {
    TagLib::FileStream stream(fd, /* openReadOnly = */ true);
    if (!stream.isOpen()) return toJava(env, "error=stream not open");

    TagLib::FileRef ref(&stream, true);
    if (ref.isNull() || !ref.tag()) return toJava(env, "error=unrecognised format");

    const TagLib::Tag *tag = ref.tag();
    std::string out = "ok=true";
    out += ";title=" + escape(toStd(tag->title()));
    out += ";artist=" + escape(toStd(tag->artist()));
    out += ";album=" + escape(toStd(tag->album()));
    out += ";comment=" + escape(toStd(tag->comment()));
    out += ";genre=" + escape(toStd(tag->genre()));
    out += ";year=" + std::to_string(tag->year());
    out += ";track=" + std::to_string(tag->track());

    if (const TagLib::AudioProperties *props = ref.audioProperties()) {
        out += ";lengthMs=" + std::to_string(props->lengthInMilliseconds());
        out += ";bitrate=" + std::to_string(props->bitrate());
        out += ";sampleRate=" + std::to_string(props->sampleRate());
        out += ";channels=" + std::to_string(props->channels());
        out += ";bitsPerSample=" + std::to_string(bitsPerSample(props));
    }

    // ReplayGain lives in the generic property map on every format TagLib
    // supports, so there is no per-container branch here either.
    const TagLib::PropertyMap props = ref.properties();
    for (const char *key : {"REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_ALBUM_GAIN"}) {
        if (props.contains(key) && !props[key].isEmpty()) {
            out += std::string(";") + key + "=" + escape(toStd(props[key].front()));
        }
    }
    out += ";hasPicture=" +
           std::string(ref.complexProperties("PICTURE").isEmpty() ? "false" : "true");
    return toJava(env, out);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_voidpulse_tags_TagIo_nativeWriteTags(
        JNIEnv *env, jobject, jint fd,
        jstring title, jstring artist, jstring album, jstring genre,
        jint year, jint track) {

    TagLib::FileStream stream(fd, /* openReadOnly = */ false);
    if (!stream.isOpen() || stream.readOnly()) return JNI_FALSE;

    TagLib::FileRef ref(&stream, false);
    if (ref.isNull() || !ref.tag()) return JNI_FALSE;

    TagLib::Tag *tag = ref.tag();
    // A null argument means "leave this field alone"; an empty string means
    // "clear it". Losing the distinction would wipe fields the caller never
    // meant to touch.
    if (title)  tag->setTitle(TagLib::String(jToStd(env, title), TagLib::String::UTF8));
    if (artist) tag->setArtist(TagLib::String(jToStd(env, artist), TagLib::String::UTF8));
    if (album)  tag->setAlbum(TagLib::String(jToStd(env, album), TagLib::String::UTF8));
    if (genre)  tag->setGenre(TagLib::String(jToStd(env, genre), TagLib::String::UTF8));
    if (year >= 0)  tag->setYear(static_cast<unsigned int>(year));
    if (track >= 0) tag->setTrack(static_cast<unsigned int>(track));

    return ref.save() ? JNI_TRUE : JNI_FALSE;
}

/**
 * Write the ReplayGain tags.
 *
 * Through the generic property map, so one call covers ID3, Vorbis comments,
 * APE and MP4 alike -- the same reason the cover and lyrics writers use the
 * complex-property API rather than branching per container.
 *
 * The reference loudness is written too. This is EBU R128 / ReplayGain 2.0
 * (-18 LUFS), not the RG 1.0 the desktop's `rganalysis` produces, and a file
 * carrying a gain without saying which reference it was measured against is a
 * number nobody can check.
 */
extern "C" JNIEXPORT jboolean JNICALL
Java_org_voidpulse_tags_TagIo_nativeWriteReplayGain(
        JNIEnv *env, jobject, jint fd, jstring gain, jstring peak, jstring reference) {

    TagLib::FileStream stream(fd, false);
    if (!stream.isOpen() || stream.readOnly()) return JNI_FALSE;

    TagLib::FileRef ref(&stream, false);
    if (ref.isNull()) return JNI_FALSE;

    TagLib::PropertyMap props = ref.properties();
    auto put = [&](const char *key, jstring value) {
        if (!value) return;
        props.replace(key, TagLib::String(jToStd(env, value), TagLib::String::UTF8));
    };
    put("REPLAYGAIN_TRACK_GAIN", gain);
    put("REPLAYGAIN_TRACK_PEAK", peak);
    put("REPLAYGAIN_REFERENCE_LOUDNESS", reference);
    ref.setProperties(props);

    return ref.save() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_voidpulse_tags_TagIo_nativeEmbedCover(
        JNIEnv *env, jobject, jint fd, jbyteArray data, jstring mimeType) {

    TagLib::FileStream stream(fd, false);
    if (!stream.isOpen() || stream.readOnly()) return JNI_FALSE;

    TagLib::FileRef ref(&stream, false);
    if (ref.isNull()) return JNI_FALSE;

    if (data == nullptr) {
        // Null clears the artwork, matching delall('APIC') on the desktop.
        return ref.setComplexProperties("PICTURE", {}) && ref.save() ? JNI_TRUE : JNI_FALSE;
    }

    const jsize len = env->GetArrayLength(data);
    jbyte *bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return JNI_FALSE;
    TagLib::ByteVector picture(reinterpret_cast<const char *>(bytes),
                               static_cast<unsigned int>(len));
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);

    TagLib::VariantMap entry;
    entry.insert("data", picture);
    entry.insert("mimeType", TagLib::String(jToStd(env, mimeType), TagLib::String::UTF8));
    entry.insert("pictureType", TagLib::String("Front Cover"));

    if (!ref.setComplexProperties("PICTURE", {entry})) return JNI_FALSE;
    return ref.save() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_voidpulse_tags_TagIo_nativeReadLyrics(JNIEnv *env, jobject, jint fd) {
    TagLib::FileStream stream(fd, /* openReadOnly = */ true);
    if (!stream.isOpen()) return env->NewStringUTF("");

    TagLib::FileRef ref(&stream, false);
    if (ref.isNull()) return env->NewStringUTF("");

    // LYRICS is the generic property TagLib maps every container's lyric tag
    // onto -- USLT for ID3, LYRICS for Vorbis, (c)lyr for MP4 -- so this needs
    // no per-format branch, unlike lyrics.py's _extract_embedded_lyrics.
    const TagLib::PropertyMap props = ref.properties();
    for (const char *key : {"LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS"}) {
        if (props.contains(key) && !props[key].isEmpty()) {
            return toJava(env, toStd(props[key].front()));
        }
    }
    return env->NewStringUTF("");
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_voidpulse_tags_TagIo_nativeEmbedLyrics(
        JNIEnv *env, jobject, jint fd, jstring lyrics) {

    TagLib::FileStream stream(fd, false);
    if (!stream.isOpen() || stream.readOnly()) return JNI_FALSE;

    TagLib::FileRef ref(&stream, false);
    if (ref.isNull()) return JNI_FALSE;

    TagLib::PropertyMap props = ref.properties();
    props.erase("LYRICS");
    const std::string text = jToStd(env, lyrics);
    if (!text.empty()) {
        props.insert("LYRICS", TagLib::String(text, TagLib::String::UTF8));
    }
    ref.setProperties(props);
    return ref.save() ? JNI_TRUE : JNI_FALSE;
}
