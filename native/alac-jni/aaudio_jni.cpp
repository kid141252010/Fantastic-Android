#include <aaudio/AAudio.h>
#include <dlfcn.h>
#include <jni.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <unordered_map>

namespace {

// Use 32-bit lock-free atomics even on armeabi-v7a and x86. The wrapping frame
// counters are safe because the ring capacity is a power of two, below 2^31.
static_assert(std::atomic<uint32_t>::is_always_lock_free);
constexpr uint32_t kMaxRingFrames = 65536;
constexpr size_t kMaxRingBytes = 8 * 1024 * 1024;
constexpr auto kControlTimeout = std::chrono::seconds(2);
constexpr jlong kNoTimestamp = std::numeric_limits<jlong>::min();
constexpr uint32_t kUnityGainBits = 0x3f800000;
constexpr uint32_t kLedgerEntries = 4096;

struct LedgerRange {
    uint64_t outputStart = 0;
    uint64_t mediaStart = 0;
    uint32_t outputFrames = 0;
    uint32_t mediaFrames = 0;
};

// Payload is atomic too: overwriting a retained history slot must not race a
// reader, including on 32-bit ABIs where ordinary uint64_t accesses can tear.
struct LedgerSlot {
    std::atomic<uint32_t> revision{0};
    std::atomic<uint32_t> ticket{0};
    std::atomic<uint32_t> outputLow{0};
    std::atomic<uint32_t> outputHigh{0};
    std::atomic<uint32_t> mediaLow{0};
    std::atomic<uint32_t> mediaHigh{0};
    std::atomic<uint32_t> outputFrames{0};
    std::atomic<uint32_t> mediaFrames{0};
};

struct StreamContext {
    AAudioStream* stream = nullptr;
    std::mutex controlMutex;
    std::unique_ptr<uint8_t[]> ring;
    uint32_t capacityFrames = 0;
    uint32_t bytesPerFrame = 0;
    uint32_t inputBytesPerFrame = 0;
    jint inputEncoding = 0;
    jint outputEncoding = 0;
    jint sampleRate = 0;
    jint channels = 0;
    std::atomic<uint32_t> gainBits{kUnityGainBits};
    alignas(64) std::atomic<uint32_t> readFrames{0};
    alignas(64) std::atomic<uint32_t> writeFrames{0};
    std::atomic<uint32_t> isDisconnected{0};
    std::atomic<uint32_t> ringEnabled{1};
    LedgerSlot ledger[kLedgerEntries];
    std::atomic<uint32_t> ledgerLatest{0};
    std::atomic<uint32_t> ledgerCount{0};
    std::atomic<uint32_t> mediaClockInvalid{0};
    // Single callback writer; JNI only reads the published atomic slots above.
    uint32_t ledgerTicket = 0;
    uint64_t mediaDrained = 0;
    uint64_t acceptedFrames = 0;
    LedgerRange pendingRange;
    bool hasPendingRange = false;

    ~StreamContext() {
        // Also covers errors during open, before the handle is published.
        // close joins AAudio's callbacks before their userData is destroyed.
        if (stream != nullptr) AAudioStream_close(stream);
    }
};

std::mutex gHandlesMutex;
std::unordered_map<jlong, std::shared_ptr<StreamContext>> gHandles;
uint64_t gNextHandle = 1;

std::shared_ptr<StreamContext> findHandle(jlong handle) {
    std::lock_guard<std::mutex> lock(gHandlesMutex);
    const auto it = gHandles.find(handle);
    return it == gHandles.end() ? nullptr : it->second;
}

int32_t readPacked24(const uint8_t* input) {
    int32_t value = input[0] | (static_cast<int32_t>(input[1]) << 8) |
                    (static_cast<int32_t>(input[2]) << 16);
    if ((value & 0x800000) != 0) value -= 0x1000000;
    return value;
}

void applyGain(const StreamContext& context, uint8_t* output, uint32_t frames) {
    const uint32_t bits = context.gainBits.load(std::memory_order_relaxed);
    if (bits == kUnityGainBits) return;  // Preserve every sample bit at unity.
    if (bits == 0) {
        std::memset(output, 0, static_cast<size_t>(frames) * context.bytesPerFrame);
        return;
    }
    float gain;
    std::memcpy(&gain, &bits, sizeof(gain));
    const size_t samples = static_cast<size_t>(frames) * context.channels;
    for (size_t i = 0; i < samples; ++i) {
        switch (context.outputEncoding) {
            case 2: {
                int16_t sample;
                std::memcpy(&sample, output + i * 2, sizeof(sample));
                sample = static_cast<int16_t>(static_cast<float>(sample) * gain);
                std::memcpy(output + i * 2, &sample, sizeof(sample));
                break;
            }
            case 4: {
                float sample;
                std::memcpy(&sample, output + i * 4, sizeof(sample));
                sample *= gain;
                std::memcpy(output + i * 4, &sample, sizeof(sample));
                break;
            }
            case 21: {
                const int32_t sample = static_cast<int32_t>(
                    static_cast<double>(readPacked24(output + i * 3)) * gain);
                const uint32_t packed = static_cast<uint32_t>(sample);
                output[i * 3] = static_cast<uint8_t>(packed);
                output[i * 3 + 1] = static_cast<uint8_t>(packed >> 8);
                output[i * 3 + 2] = static_cast<uint8_t>(packed >> 16);
                break;
            }
            case 22: {
                int32_t sample;
                std::memcpy(&sample, output + i * 4, sizeof(sample));
                // Double precision avoids a rounded INT32_MAX becoming 2^31
                // before the float-to-integer conversion. Gain is in [0, 1].
                sample = static_cast<int32_t>(static_cast<double>(sample) * gain);
                std::memcpy(output + i * 4, &sample, sizeof(sample));
                break;
            }
        }
    }
}

// Format conversions happen on the serialized producer, not in the callback.
void copyInputFrames(const StreamContext& context, uint8_t* output,
                     const uint8_t* input, uint32_t frames) {
    const size_t samples = static_cast<size_t>(frames) * context.channels;
    if (context.inputEncoding == 3) {  // Unsigned PCM8 to signed PCM16, exactly.
        for (size_t i = 0; i < samples; ++i) {
            const int16_t sample = static_cast<int16_t>((static_cast<int32_t>(input[i]) - 128) * 256);
            std::memcpy(output + i * 2, &sample, sizeof(sample));
        }
    } else if (context.inputEncoding == 21 && context.outputEncoding == 4) {
        for (size_t i = 0; i < samples; ++i) {
            // Every signed PCM24 value is exactly representable in FLOAT.
            const float sample = static_cast<float>(readPacked24(input + i * 3)) / 8388608.0f;
            std::memcpy(output + i * 4, &sample, sizeof(sample));
        }
    } else if (context.inputEncoding == 22 && context.outputEncoding == 4) {
        for (size_t i = 0; i < samples; ++i) {
            int32_t packed;
            std::memcpy(&packed, input + i * 4, sizeof(packed));
            const float sample = static_cast<float>(static_cast<double>(packed) / 2147483648.0);
            std::memcpy(output + i * 4, &sample, sizeof(sample));
        }
    } else {
        std::memcpy(output, input, static_cast<size_t>(frames) * context.bytesPerFrame);
    }
}

void publishLedgerRange(StreamContext& context, const LedgerRange& range) {
    const uint32_t ticket = ++context.ledgerTicket;
    auto& slot = context.ledger[ticket & (kLedgerEntries - 1)];
    const uint32_t revision = slot.revision.load(std::memory_order_seq_cst);
    // Sequential consistency across both marker and payload makes a torn or
    // overwritten snapshot detectable without locks, retries or 64-bit atomics.
    slot.revision.store(revision + 1, std::memory_order_seq_cst);
    slot.ticket.store(ticket, std::memory_order_seq_cst);
    slot.outputLow.store(static_cast<uint32_t>(range.outputStart), std::memory_order_seq_cst);
    slot.outputHigh.store(static_cast<uint32_t>(range.outputStart >> 32), std::memory_order_seq_cst);
    slot.mediaLow.store(static_cast<uint32_t>(range.mediaStart), std::memory_order_seq_cst);
    slot.mediaHigh.store(static_cast<uint32_t>(range.mediaStart >> 32), std::memory_order_seq_cst);
    slot.outputFrames.store(range.outputFrames, std::memory_order_seq_cst);
    slot.mediaFrames.store(range.mediaFrames, std::memory_order_seq_cst);
    slot.revision.store(revision + 2, std::memory_order_seq_cst);
    context.ledgerLatest.store(ticket, std::memory_order_seq_cst);
    const uint32_t count = context.ledgerCount.load(std::memory_order_seq_cst);
    if (count < kLedgerEntries) context.ledgerCount.store(count + 1, std::memory_order_seq_cst);
}

int64_t beginCallbackLedger(StreamContext& context, AAudioStream* stream) {
    if (context.mediaClockInvalid.load(std::memory_order_acquire) != 0) return -1;
    // AAudio defines framesWritten and timestamp position in stream frames.
    // get* calls are permitted in the callback. Never infer output position from
    // accepted ring writes, or assume an asynchronous callback has been submitted.
    const int64_t written = AAudioStream_getFramesWritten(stream);
    if (written < 0 || (!context.hasPendingRange && written != 0)) {
        context.mediaClockInvalid.store(1, std::memory_order_release);
        return -1;
    }
    if (context.hasPendingRange) {
        const auto& previous = context.pendingRange;
        if (static_cast<uint64_t>(written) != previous.outputStart + previous.outputFrames) {
            // A partial submission, flush, resampling coordinate mismatch or
            // unexplained frame-counter adjustment makes this epoch unprovable.
            context.mediaClockInvalid.store(1, std::memory_order_release);
            return -1;
        }
        publishLedgerRange(context, previous);
    }
    return written;
}

void finishCallbackLedger(StreamContext& context, int64_t outputStart,
                          uint32_t outputFrames, uint32_t mediaFrames) {
    if (outputStart < 0 || context.mediaClockInvalid.load(std::memory_order_acquire) != 0) return;
    const auto maxPosition = static_cast<uint64_t>(std::numeric_limits<jlong>::max());
    if (static_cast<uint64_t>(outputStart) > maxPosition - outputFrames ||
        context.mediaDrained > maxPosition - mediaFrames) {
        context.mediaClockInvalid.store(1, std::memory_order_release);
        return;
    }
    context.pendingRange = {static_cast<uint64_t>(outputStart), context.mediaDrained,
                            outputFrames, mediaFrames};
    context.mediaDrained += mediaFrames;
    context.hasPendingRange = true;
    // Publish only from the NEXT callback, after framesWritten has confirmed
    // this entire buffer was submitted. The timestamp query is the presentation
    // proof; this ledger alone never advances the media clock.
}

bool readLedgerRange(const StreamContext& context, uint32_t ticket, LedgerRange& range) {
    const auto& slot = context.ledger[ticket & (kLedgerEntries - 1)];
    const uint32_t revision = slot.revision.load(std::memory_order_seq_cst);
    if ((revision & 1) != 0) return false;
    const uint32_t storedTicket = slot.ticket.load(std::memory_order_seq_cst);
    const uint32_t outputLow = slot.outputLow.load(std::memory_order_seq_cst);
    const uint32_t outputHigh = slot.outputHigh.load(std::memory_order_seq_cst);
    const uint32_t mediaLow = slot.mediaLow.load(std::memory_order_seq_cst);
    const uint32_t mediaHigh = slot.mediaHigh.load(std::memory_order_seq_cst);
    range.outputFrames = slot.outputFrames.load(std::memory_order_seq_cst);
    range.mediaFrames = slot.mediaFrames.load(std::memory_order_seq_cst);
    if (slot.revision.load(std::memory_order_seq_cst) != revision || storedTicket != ticket) {
        return false;
    }
    range.outputStart = (static_cast<uint64_t>(outputHigh) << 32) | outputLow;
    range.mediaStart = (static_cast<uint64_t>(mediaHigh) << 32) | mediaLow;
    return true;
}

aaudio_data_callback_result_t dataCallback(AAudioStream* stream, void* userData,
                                          void* audioData, int32_t numFrames) {
    if (numFrames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
    auto& context = *static_cast<StreamContext*>(userData);
    // The callback reads the SPSC ring using atomics and never takes the producer mutex.
    const int64_t outputStart = beginCallbackLedger(context, stream);
    uint32_t copied = 0;
    const size_t outputBytes = static_cast<size_t>(numFrames) * context.bytesPerFrame;
    if (context.ringEnabled.load(std::memory_order_seq_cst) == 0) {
        std::memset(audioData, 0, outputBytes);
    } else {
        const uint32_t read = context.readFrames.load(std::memory_order_relaxed);
        const uint32_t write = context.writeFrames.load(std::memory_order_acquire);
        copied = std::min(static_cast<uint32_t>(numFrames), write - read);
        const uint32_t index = read & (context.capacityFrames - 1);
        const uint32_t first = std::min(copied, context.capacityFrames - index);
        auto* output = static_cast<uint8_t*>(audioData);
        if (copied != 0) {
            std::memcpy(output, context.ring.get() +
                        static_cast<size_t>(index) * context.bytesPerFrame,
                        static_cast<size_t>(first) * context.bytesPerFrame);
            if (copied != first) {
                std::memcpy(output + static_cast<size_t>(first) * context.bytesPerFrame,
                            context.ring.get(),
                            static_cast<size_t>(copied - first) * context.bytesPerFrame);
            }
            context.readFrames.store(read + copied, std::memory_order_release);
            applyGain(context, output, copied);
        }
        if (copied < static_cast<uint32_t>(numFrames)) {
            const size_t copiedBytes = static_cast<size_t>(copied) * context.bytesPerFrame;
            std::memset(output + copiedBytes, 0, outputBytes - copiedBytes);
        }
    }
    finishCallbackLedger(context, outputStart, static_cast<uint32_t>(numFrames), copied);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

void errorCallback(AAudioStream*, void* userData, aaudio_result_t) {
    static_cast<StreamContext*>(userData)->isDisconnected.store(1, std::memory_order_relaxed);
}

// All helpers below run on JNI/control threads, never on an AAudio callback.
aaudio_result_t checkedResult(StreamContext& context, aaudio_result_t result) {
    if (result == AAUDIO_ERROR_DISCONNECTED) {
        context.isDisconnected.store(1, std::memory_order_relaxed);
    }
    return result;
}

aaudio_result_t usableStream(StreamContext& context) {
    if (context.stream == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    if (context.isDisconnected.load(std::memory_order_relaxed) != 0 ||
        AAudioStream_getState(context.stream) == AAUDIO_STREAM_STATE_DISCONNECTED) {
        context.isDisconnected.store(1, std::memory_order_relaxed);
        return AAUDIO_ERROR_DISCONNECTED;
    }
    return AAUDIO_OK;
}

bool readPresentationSnapshot(StreamContext& context, int64_t& mediaFrames,
                              int64_t& timeNanoseconds, bool& mediaAdvancing) {
    if (usableStream(context) != AAUDIO_OK ||
        context.mediaClockInvalid.load(std::memory_order_acquire) != 0) return false;
    int64_t framePosition = 0;
    int64_t timestamp = 0;
    const auto result = checkedResult(context, AAudioStream_getTimestamp(
        context.stream, CLOCK_MONOTONIC, &framePosition, &timestamp));
    if (result != AAUDIO_OK || framePosition < 0 || timestamp <= 0) return false;
    timespec now{};
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) return false;
    const int64_t nowNanoseconds = static_cast<int64_t>(now.tv_sec) * 1000000000 + now.tv_nsec;
    if (timestamp > nowNanoseconds) return false;

    const uint32_t count = context.ledgerCount.load(std::memory_order_seq_cst);
    const uint32_t latest = context.ledgerLatest.load(std::memory_order_seq_cst);
    const uint64_t position = static_cast<uint64_t>(framePosition);
    for (uint32_t i = 0; i < count; ++i) {
        LedgerRange range;
        if (!readLedgerRange(context, latest - i, range)) continue;
        if (position > range.outputStart + range.outputFrames) return false;
        if (position < range.outputStart) continue;
        const uint64_t media = range.mediaStart + std::min(
            position - range.outputStart, static_cast<uint64_t>(range.mediaFrames));
        if (media > static_cast<uint64_t>(std::numeric_limits<jlong>::max())) return false;
        mediaFrames = static_cast<int64_t>(media);
        mediaAdvancing = position < range.outputStart + range.mediaFrames;
        timeNanoseconds = timestamp;
        return context.mediaClockInvalid.load(std::memory_order_acquire) == 0;
    }
    return false;
}

bool hasPendingMedia(StreamContext& context) {
    if (context.acceptedFrames == 0) return false;
    const uint32_t read = context.readFrames.load(std::memory_order_acquire);
    const uint32_t write = context.writeFrames.load(std::memory_order_acquire);
    if (write != read) return true;
    int64_t mediaFrames = 0;
    int64_t timestamp = 0;
    bool mediaAdvancing = false;
    if (!readPresentationSnapshot(context, mediaFrames, timestamp, mediaAdvancing)) return true;
    return static_cast<uint64_t>(mediaFrames) < context.acceptedFrames;
}

bool isTransitioning(aaudio_stream_state_t state) {
    return state == AAUDIO_STREAM_STATE_STARTING || state == AAUDIO_STREAM_STATE_PAUSING ||
           state == AAUDIO_STREAM_STATE_FLUSHING || state == AAUDIO_STREAM_STATE_STOPPING;
}

aaudio_result_t waitForStableState(StreamContext& context, aaudio_stream_state_t& state) {
    const auto deadline = std::chrono::steady_clock::now() + kControlTimeout;
    state = AAudioStream_getState(context.stream);
    while (isTransitioning(state)) {
        if (context.isDisconnected.load(std::memory_order_relaxed) != 0) {
            return AAUDIO_ERROR_DISCONNECTED;
        }
        const auto remaining = std::chrono::duration_cast<std::chrono::nanoseconds>(
            deadline - std::chrono::steady_clock::now()).count();
        if (remaining <= 0) return AAUDIO_ERROR_TIMEOUT;
        const auto result = AAudioStream_waitForStateChange(context.stream, state, &state, remaining);
        if (result != AAUDIO_OK) return checkedResult(context, result);
    }
    if (state == AAUDIO_STREAM_STATE_DISCONNECTED) {
        return checkedResult(context, AAUDIO_ERROR_DISCONNECTED);
    }
    return AAUDIO_OK;
}

aaudio_result_t pauseStream(StreamContext& context) {
    auto result = usableStream(context);
    if (result != AAUDIO_OK) return result;
    aaudio_stream_state_t state;
    result = waitForStableState(context, state);
    if (result != AAUDIO_OK) return result;
    if (state == AAUDIO_STREAM_STATE_OPEN || state == AAUDIO_STREAM_STATE_PAUSED ||
        state == AAUDIO_STREAM_STATE_FLUSHED || state == AAUDIO_STREAM_STATE_STOPPED) {
        return AAUDIO_OK;
    }
    if (state != AAUDIO_STREAM_STATE_STARTED) return AAUDIO_ERROR_INVALID_STATE;
    result = checkedResult(context, AAudioStream_requestPause(context.stream));
    if (result != AAUDIO_OK) return result;
    result = waitForStableState(context, state);
    if (result != AAUDIO_OK) return result;
    return state == AAUDIO_STREAM_STATE_PAUSED ? AAUDIO_OK : AAUDIO_ERROR_INVALID_STATE;
}

struct BuilderDeleter {
    void operator()(AAudioStreamBuilder* builder) const {
        AAudioStreamBuilder_delete(builder);
    }
};

 jlong openStream(jint sampleRate, jint channels, jint encoding, jint apiLevel, jint deviceId) {
    if (apiLevel < 26) return AAUDIO_ERROR_UNIMPLEMENTED;
    if (sampleRate <= 0) return AAUDIO_ERROR_INVALID_RATE;
    if (channels <= 0) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    aaudio_format_t format;
    uint32_t inputBytesPerSample;
    uint32_t outputBytesPerSample;
    jint outputEncoding = encoding;
    switch (encoding) {
        case 3:  // AudioFormat.ENCODING_PCM_8BIT (unsigned)
            format = AAUDIO_FORMAT_PCM_I16;
            inputBytesPerSample = 1;
            outputBytesPerSample = 2;
            outputEncoding = 2;
            break;
        case 2:  // AudioFormat.ENCODING_PCM_16BIT
            format = AAUDIO_FORMAT_PCM_I16;
            inputBytesPerSample = outputBytesPerSample = 2;
            break;
        case 4:  // AudioFormat.ENCODING_PCM_FLOAT
            format = AAUDIO_FORMAT_PCM_FLOAT;
            inputBytesPerSample = outputBytesPerSample = 4;
            break;
        case 21:  // AudioFormat.ENCODING_PCM_24BIT_PACKED
            inputBytesPerSample = 3;
            if (apiLevel >= 31) {
                format = AAUDIO_FORMAT_PCM_I24_PACKED;
                outputBytesPerSample = 3;
            } else {
                format = AAUDIO_FORMAT_PCM_FLOAT;
                outputBytesPerSample = 4;
                outputEncoding = 4;
            }
            break;
        case 22:  // AudioFormat.ENCODING_PCM_32BIT
            inputBytesPerSample = 4;
            if (apiLevel < 31) {
                format = AAUDIO_FORMAT_PCM_FLOAT;
                outputBytesPerSample = 4;
                outputEncoding = 4;
            } else {
                format = AAUDIO_FORMAT_PCM_I32;
                outputBytesPerSample = 4;
            }
            break;
        default:
            return AAUDIO_ERROR_INVALID_FORMAT;
    }
    // Unknown encodings, including Media3's big-endian PCM encodings, are
    // rejected above rather than silently interpreted as little-endian.
    const uint64_t frameBytes = static_cast<uint64_t>(channels) * outputBytesPerSample;
    if (frameBytes > kMaxRingBytes) return AAUDIO_ERROR_OUT_OF_RANGE;

    try {
        auto context = std::make_shared<StreamContext>();
        AAudioStreamBuilder* rawBuilder = nullptr;
        auto result = AAudio_createStreamBuilder(&rawBuilder);
        if (result != AAUDIO_OK) return result;
        std::unique_ptr<AAudioStreamBuilder, BuilderDeleter> builder(rawBuilder);
        AAudioStreamBuilder_setDirection(builder.get(), AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setSharingMode(builder.get(), AAUDIO_SHARING_MODE_SHARED);
        AAudioStreamBuilder_setDeviceId(builder.get(), deviceId);
        AAudioStreamBuilder_setSampleRate(builder.get(), sampleRate);
        AAudioStreamBuilder_setChannelCount(builder.get(), channels);
        AAudioStreamBuilder_setFormat(builder.get(), format);
        AAudioStreamBuilder_setPerformanceMode(builder.get(), AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        // These setters were added in API 28. Avoid strong references so the
        // library still loads on API 26/27, whose defaults are MEDIA and MUSIC.
        if (apiLevel >= 28) {
            using SetUsage = void (*)(AAudioStreamBuilder*, aaudio_usage_t);
            using SetContentType = void (*)(AAudioStreamBuilder*, aaudio_content_type_t);
            static const auto setUsage = reinterpret_cast<SetUsage>(
                dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setUsage"));
            static const auto setContentType = reinterpret_cast<SetContentType>(
                dlsym(RTLD_DEFAULT, "AAudioStreamBuilder_setContentType"));
            if (setUsage == nullptr || setContentType == nullptr) return AAUDIO_ERROR_UNIMPLEMENTED;
            setUsage(builder.get(), AAUDIO_USAGE_MEDIA);
            setContentType(builder.get(), AAUDIO_CONTENT_TYPE_MUSIC);
        }
        AAudioStreamBuilder_setDataCallback(builder.get(), dataCallback, context.get());
        AAudioStreamBuilder_setErrorCallback(builder.get(), errorCallback, context.get());
        result = AAudioStreamBuilder_openStream(builder.get(), &context->stream);
        if (result != AAUDIO_OK) return result;
        if (AAudioStream_getFormat(context->stream) != format ||
            AAudioStream_getChannelCount(context->stream) != channels) {
            return AAUDIO_ERROR_INVALID_FORMAT;
        }
        if (AAudioStream_getSampleRate(context->stream) != sampleRate) return AAUDIO_ERROR_INVALID_RATE;
        if (deviceId != AAUDIO_UNSPECIFIED &&
            AAudioStream_getDeviceId(context->stream) != deviceId) {
            return AAUDIO_ERROR_UNAVAILABLE;
        }
        if (AAudioStream_getDirection(context->stream) != AAUDIO_DIRECTION_OUTPUT ||
            AAudioStream_getSharingMode(context->stream) != AAUDIO_SHARING_MODE_SHARED) {
            return AAUDIO_ERROR_INVALID_STATE;
        }
        const int32_t burst = AAudioStream_getFramesPerBurst(context->stream);
        const int32_t bufferCapacity = AAudioStream_getBufferCapacityInFrames(context->stream);
        if (burst <= 0 || bufferCapacity <= 0) return AAUDIO_ERROR_INTERNAL;
        const uint64_t desiredFrames = std::max(static_cast<uint64_t>(burst) * 4,
                                                static_cast<uint64_t>(bufferCapacity));
        const size_t maxFrames = std::min(static_cast<size_t>(kMaxRingFrames),
                                          kMaxRingBytes / static_cast<size_t>(frameBytes));
        uint32_t capacity = 1;
        while (capacity < desiredFrames && capacity <= maxFrames / 2) capacity *= 2;
        if (capacity < static_cast<uint32_t>(burst)) return AAUDIO_ERROR_OUT_OF_RANGE;
        context->capacityFrames = capacity;
        context->bytesPerFrame = static_cast<uint32_t>(frameBytes);
        context->inputBytesPerFrame = static_cast<uint32_t>(channels) * inputBytesPerSample;
        context->inputEncoding = encoding;
        context->outputEncoding = outputEncoding;
        context->sampleRate = sampleRate;
        context->channels = channels;
        context->ring.reset(new (std::nothrow) uint8_t[static_cast<size_t>(capacity) * frameBytes]);
        if (context->ring == nullptr) return AAUDIO_ERROR_NO_MEMORY;
        result = usableStream(*context);
        if (result != AAUDIO_OK) return result;

        std::lock_guard<std::mutex> lock(gHandlesMutex);
        if (gNextHandle > static_cast<uint64_t>(std::numeric_limits<jlong>::max())) {
            return AAUDIO_ERROR_NO_FREE_HANDLES;
        }
        const jlong handle = static_cast<jlong>(gNextHandle++);
        gHandles.emplace(handle, std::move(context));
        return handle;
    } catch (const std::bad_alloc&) {
        return AAUDIO_ERROR_NO_MEMORY;
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_open(
    JNIEnv*, jobject, jint sampleRate, jint channels, jint encoding, jint apiLevel, jint deviceId) {
    return openStream(sampleRate, channels, encoding, apiLevel, deviceId);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_write(
    JNIEnv* env, jobject, jlong handle, jobject buffer, jint offsetBytes, jint sizeBytes) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    const auto result = usableStream(*context);
    if (result != AAUDIO_OK) return result;
    if (buffer == nullptr) return AAUDIO_ERROR_NULL;
    if (offsetBytes < 0 || sizeBytes < 0) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity < 0) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    if (offsetBytes > capacity || sizeBytes > capacity - offsetBytes) return AAUDIO_ERROR_OUT_OF_RANGE;
    if (static_cast<uint32_t>(offsetBytes) % context->inputBytesPerFrame != 0 ||
        static_cast<uint32_t>(sizeBytes) % context->inputBytesPerFrame != 0) {
        return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    }
    if (sizeBytes == 0) return 0;
    const auto* address = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (address == nullptr) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    const uint32_t write = context->writeFrames.load(std::memory_order_relaxed);
    const uint32_t read = context->readFrames.load(std::memory_order_acquire);
    const uint32_t available = context->capacityFrames - (write - read);
    const uint32_t accepted = std::min(static_cast<uint32_t>(sizeBytes) / context->inputBytesPerFrame,
                                       available);
    if (accepted == 0) return 0;
    const uint32_t index = write & (context->capacityFrames - 1);
    const uint32_t first = std::min(accepted, context->capacityFrames - index);
    const auto* input = address + offsetBytes;
    copyInputFrames(*context, context->ring.get() +
                    static_cast<size_t>(index) * context->bytesPerFrame, input, first);
    if (accepted != first) {
        copyInputFrames(*context, context->ring.get(),
                        input + static_cast<size_t>(first) * context->inputBytesPerFrame,
                        accepted - first);
    }
    if (context->acceptedFrames > static_cast<uint64_t>(std::numeric_limits<jlong>::max()) - accepted) {
        return AAUDIO_ERROR_OUT_OF_RANGE;
    }
    context->writeFrames.store(write + accepted, std::memory_order_release);
    context->acceptedFrames += accepted;
    return static_cast<jint>(accepted);
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_start(JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    auto result = usableStream(*context);
    if (result != AAUDIO_OK) return result;
    aaudio_stream_state_t state;
    result = waitForStableState(*context, state);
    if (result != AAUDIO_OK) return result;
    if (state == AAUDIO_STREAM_STATE_STARTED) return AAUDIO_OK;
    return checkedResult(*context, AAudioStream_requestStart(context->stream));
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_pause(JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    return pauseStream(*context);
}


extern "C" JNIEXPORT void JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_close(JNIEnv*, jobject, jlong handle) {
    std::shared_ptr<StreamContext> context;
    {
        std::lock_guard<std::mutex> lock(gHandlesMutex);
        const auto it = gHandles.find(handle);
        if (it == gHandles.end()) return;
        context = std::move(it->second);
        gHandles.erase(it);
    }
    // Existing callers retain ownership but must acquire this mutex before using
    // the stream; new/stale lookups already fail. Callbacks never take it.
    std::lock_guard<std::mutex> lock(context->controlMutex);
    context->ringEnabled.store(0, std::memory_order_seq_cst);
    if (context->stream != nullptr) {
        const auto result = AAudioStream_requestStop(context->stream);
        if (result == AAUDIO_OK) {
            aaudio_stream_state_t state;
            waitForStableState(*context, state);
        }
        AAudioStream_close(context->stream);
        context->stream = nullptr;
    }
}


extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_disconnected(
    JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return JNI_TRUE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    return usableStream(*context) == AAUDIO_OK ? JNI_FALSE : JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_setVolume(
    JNIEnv*, jobject, jlong handle, jfloat volume) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    const auto result = usableStream(*context);
    if (result != AAUDIO_OK) return result;
    if (!std::isfinite(volume) || volume < 0.0f || volume > 1.0f) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
    uint32_t bits = 0;
    // Normalize negative zero as well, so muted FLOAT never propagates NaNs.
    if (volume != 0.0f) std::memcpy(&bits, &volume, sizeof(bits));
    context->gainBits.store(bits, std::memory_order_relaxed);
    return AAUDIO_OK;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_outputEncoding(
    JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    return context->stream == nullptr ? AAUDIO_ERROR_INVALID_HANDLE : context->outputEncoding;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_sampleRate(
    JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    return context->stream == nullptr ? AAUDIO_ERROR_INVALID_HANDLE : context->sampleRate;
}

extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_channels(
    JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return AAUDIO_ERROR_INVALID_HANDLE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    return context->stream == nullptr ? AAUDIO_ERROR_INVALID_HANDLE : context->channels;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_mediaClockSnapshot(
    JNIEnv* env, jobject, jlong handle, jobject outputBuffer) {
    const auto context = findHandle(handle);
    if (context == nullptr || outputBuffer == nullptr) return JNI_FALSE;
    const jlong capacity = env->GetDirectBufferCapacity(outputBuffer);
    auto* address = static_cast<uint8_t*>(env->GetDirectBufferAddress(outputBuffer));
    if (capacity < static_cast<jlong>(sizeof(jlong) * 3) || address == nullptr) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    int64_t mediaFrames = 0;
    int64_t timestamp = 0;
    bool mediaAdvancing = false;
    const bool valid = readPresentationSnapshot(*context, mediaFrames, timestamp, mediaAdvancing);
    const jlong values[3] = {
        valid ? static_cast<jlong>(mediaFrames) : kNoTimestamp,
        valid ? static_cast<jlong>(timestamp) : kNoTimestamp,
        valid && mediaAdvancing ? 1 : 0,
    };
    std::memcpy(address, values, sizeof(values));
    return valid ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_io_github_kid141252010_fantastic_playback_AAudioNative_hasPendingData(
    JNIEnv*, jobject, jlong handle) {
    const auto context = findHandle(handle);
    if (context == nullptr) return JNI_TRUE;
    std::lock_guard<std::mutex> lock(context->controlMutex);
    if (context->stream == nullptr) return JNI_TRUE;
    return hasPendingMedia(*context) ? JNI_TRUE : JNI_FALSE;
}
