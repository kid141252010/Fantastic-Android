#include <jni.h>

#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <unordered_map>
#include <vector>

#include "ALACBitUtilities.h"
#include "ALACDecoder.h"

namespace {

struct DecoderContext {
    ALACDecoder decoder;
    uint32_t channels = 0;
    uint32_t sampleRate = 0;
    uint32_t bits = 0;
    uint32_t frameLength = 0;
    std::vector<uint8_t> packet;
    std::vector<uint8_t> nativeOutput;
    std::mutex mutex;
};

std::mutex gHandlesMutex;
std::unordered_map<jlong, std::shared_ptr<DecoderContext>> gHandles;
jlong gNextHandle = 1;

std::shared_ptr<DecoderContext> findHandle(jlong handle) {
    std::lock_guard<std::mutex> lock(gHandlesMutex);
    const auto it = gHandles.find(handle);
    return it == gHandles.end() ? nullptr : it->second;
}

jlong open(JNIEnv* env, jobject, jbyteArray cookieArray) {
    if (cookieArray == nullptr) return 0;
    const jsize cookieLength = env->GetArrayLength(cookieArray);
    if (cookieLength < 24) return 0;

    std::vector<uint8_t> cookie(static_cast<size_t>(cookieLength));
    env->GetByteArrayRegion(cookieArray, 0, cookieLength,
                            reinterpret_cast<jbyte*>(cookie.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0;
    }

    auto context = std::make_shared<DecoderContext>();
    if (context->decoder.Init(cookie.data(), static_cast<uint32_t>(cookie.size())) != ALAC_noErr) {
        return 0;
    }
    const ALACSpecificConfig& config = context->decoder.mConfig;
    if (config.frameLength == 0 || config.frameLength > (1u << 20) ||
        config.numChannels == 0 || config.numChannels > 8 ||
        (config.bitDepth != 16 && config.bitDepth != 20 &&
         config.bitDepth != 24 && config.bitDepth != 32) || config.sampleRate == 0) {
        return 0;
    }
    context->channels = config.numChannels;
    context->sampleRate = config.sampleRate;
    context->bits = config.bitDepth;
    context->frameLength = config.frameLength;
    const uint32_t nativeBytesPerSample = context->bits == 16 ? 2u :
                                          (context->bits == 20 || context->bits == 24) ? 3u : 4u;
    const uint64_t nativeCapacity64 = static_cast<uint64_t>(context->frameLength) *
                                      context->channels * nativeBytesPerSample;
    if (nativeCapacity64 > static_cast<uint64_t>(std::numeric_limits<jsize>::max())) return 0;
    if (context->bits != 16) context->nativeOutput.resize(static_cast<size_t>(nativeCapacity64));

    std::lock_guard<std::mutex> lock(gHandlesMutex);
    const jlong handle = gNextHandle++;
    if (handle <= 0) return 0;
    gHandles.emplace(handle, std::move(context));
    return handle;
}

jint decodeInto(JNIEnv* env, jobject, jlong handle, jbyteArray packetArray, jobject outputBuffer) {
    const auto context = findHandle(handle);
    if (context == nullptr || packetArray == nullptr || outputBuffer == nullptr) return 0;
    const jsize packetLength = env->GetArrayLength(packetArray);
    if (packetLength <= 0) return 0;

    auto* output = static_cast<uint8_t*>(env->GetDirectBufferAddress(outputBuffer));
    const jlong outputCapacity = env->GetDirectBufferCapacity(outputBuffer);
    const uint64_t requiredCapacity = static_cast<uint64_t>(context->frameLength) *
                                      context->channels * (context->bits == 16 ? 2u : 4u);
    if (output == nullptr || outputCapacity < 0 ||
        requiredCapacity > static_cast<uint64_t>(outputCapacity)) return 0;

    std::lock_guard<std::mutex> lock(context->mutex);
    context->packet.resize(static_cast<size_t>(packetLength));
    env->GetByteArrayRegion(packetArray, 0, packetLength,
                            reinterpret_cast<jbyte*>(context->packet.data()));
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0;
    }

    // PCM16 needs no conversion; higher depths retain the existing float32 representation.
    uint8_t* nativeOutput = context->bits == 16 ? output : context->nativeOutput.data();
    BitBuffer bits;
    BitBufferInit(&bits, context->packet.data(), static_cast<uint32_t>(packetLength));
    uint32_t decodedSamples = context->frameLength;
    if (context->decoder.Decode(&bits, nativeOutput, context->frameLength,
                                context->channels, &decodedSamples) != ALAC_noErr ||
        decodedSamples == 0 || decodedSamples > context->frameLength) {
        return 0;
    }

    if (context->bits != 16) {
        const size_t sampleCount = static_cast<size_t>(decodedSamples) * context->channels;
        const float denominator = context->bits == 20 ? 524288.0f :
                                  context->bits == 24 ? 8388608.0f : 2147483648.0f;
        for (size_t i = 0; i < sampleCount; ++i) {
            int32_t value;
            if (context->bits == 20 || context->bits == 24) {
                const size_t offset = i * 3;
                uint32_t packed = static_cast<uint32_t>(nativeOutput[offset]) |
                                  (static_cast<uint32_t>(nativeOutput[offset + 1]) << 8) |
                                  (static_cast<uint32_t>(nativeOutput[offset + 2]) << 16);
                if ((packed & 0x800000u) != 0) packed |= 0xff000000u;
                value = static_cast<int32_t>(packed);
                if (context->bits == 20) value >>= 4;
            } else {
                std::memcpy(&value, nativeOutput + i * 4, sizeof(value));
            }
            const float normalized = static_cast<float>(value) / denominator;
            std::memcpy(output + i * sizeof(float), &normalized, sizeof(float));
        }
    }
    return static_cast<jint>(decodedSamples);
}

void close(JNIEnv*, jobject, jlong handle) {
    std::lock_guard<std::mutex> lock(gHandlesMutex);
    gHandles.erase(handle);
}

jint channels(JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    return context == nullptr ? 0 : static_cast<jint>(context->channels);
}

jint sampleRate(JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    return context == nullptr ? 0 : static_cast<jint>(context->sampleRate);
}

jint bits(JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    return context == nullptr ? 0 : static_cast<jint>(context->bits);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_open(
    JNIEnv* env, jobject receiver, jbyteArray cookie) {
    return open(env, receiver, cookie);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_decodeInto(
    JNIEnv* env, jobject receiver, jlong handle, jbyteArray packet, jobject output) {
    return decodeInto(env, receiver, handle, packet, output);
}

extern "C" JNIEXPORT void JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_close(
    JNIEnv* env, jobject receiver, jlong handle) {
    close(env, receiver, handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_channels(
    JNIEnv* env, jobject receiver, jlong handle) {
    return channels(env, receiver, handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_sampleRate(
    JNIEnv* env, jobject receiver, jlong handle) {
    return sampleRate(env, receiver, handle);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AlacDecoder_bits(
    JNIEnv* env, jobject receiver, jlong handle) {
    return bits(env, receiver, handle);
}
