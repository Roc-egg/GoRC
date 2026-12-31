// Android 的声音（ADR-045）。采集：core:engine 的 AndroidAudioCapture 用 MediaProjection 的授权截取播放的声音，每 10 ms 送来一段；
// 播放：AAudio，按声卡的节奏来要数据。换了输出设备（插耳机、连蓝牙）时 AAudio 会断开，要重新打开。
#include "platform/android/audio_android.hpp"

#include <aaudio/AAudio.h>

#include <atomic>
#include <condition_variable>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "audio/audio_pipeline.hpp"
#include "gorc/engine.h"
#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc {
namespace {

constexpr const char *kTag = "audio";
constexpr const char *kCaptureClass = "com/go/rc/core/engine/AndroidAudioCapture";

JavaVM *javaVm = nullptr;
jclass captureClass = nullptr;  // 全局引用，进程内常驻
jmethodID startMethod = nullptr;
jmethodID stopMethod = nullptr;
jmethodID supportedMethod = nullptr;

std::mutex captureMutex;
audio::CaptureCallback captureCallback;  // captureMutex 保护；空表示没有在采集

/** 从引擎的线程调用 Java：需要时附加，用完分离。 */
class JavaScope {
public:
    JavaScope() {
        if (javaVm == nullptr || captureClass == nullptr) return;
        if (javaVm->GetEnv(reinterpret_cast<void **>(&env_), JNI_VERSION_1_6) == JNI_OK) return;
        attached_ = javaVm->AttachCurrentThread(&env_, nullptr) == JNI_OK;
        if (!attached_) env_ = nullptr;
    }
    ~JavaScope() {
        if (attached_) javaVm->DetachCurrentThread();
    }
    JavaScope(const JavaScope &) = delete;
    JavaScope &operator=(const JavaScope &) = delete;

    int callInt(jmethodID method, int fallback) {
        if (env_ == nullptr) return fallback;
        const jint result = env_->CallStaticIntMethod(captureClass, method);
        if (!env_->ExceptionCheck()) return result;
        env_->ExceptionClear();
        return fallback;
    }

private:
    JNIEnv *env_ = nullptr;
    bool attached_ = false;
};

/** AndroidAudioCapture 的读取线程：frames 个双声道 float。 */
void feed(JNIEnv *env, jclass, jfloatArray samples, jint frames) {
    static thread_local std::vector<float> buffer;
    const jsize length = std::min<jsize>(frames * audio::kChannels, env->GetArrayLength(samples));
    if (length <= 0) return;
    buffer.resize(static_cast<size_t>(length));
    env->GetFloatArrayRegion(samples, 0, length, buffer.data());
    const size_t count = buffer.size() / audio::kChannels;
    const int64_t captured = clock::nowMicros() - static_cast<int64_t>(count) * 1'000'000 / audio::kSampleRate;
    std::lock_guard<std::mutex> lock(captureMutex);
    if (captureCallback) captureCallback(buffer.data(), count, captured);
}

class AndroidSource final : public audio::AudioSource {
public:
    ~AndroidSource() override {
        JavaScope().callInt(stopMethod, 0);
        std::lock_guard<std::mutex> lock(captureMutex);
        captureCallback = nullptr;
    }
};

class AndroidSink final : public audio::AudioSink {
public:
    explicit AndroidSink(audio::RenderCallback render) : render_(std::move(render)) {}

    ~AndroidSink() override {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            closing_ = true;
        }
        wake_.notify_all();
        if (watcher_.joinable()) watcher_.join();
        close();
    }

    int start() {
        const int result = open();
        // 断开的通知在 AAudio 自己的线程上，那里不能关闭流，另用一个线程。
        if (result == GORC_OK) watcher_ = std::thread([this] { watch(); });
        return result;
    }

private:
    int open() {
        AAudioStreamBuilder *builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return GORC_ERR_INTERNAL;
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setSampleRate(builder, audio::kSampleRate);
        AAudioStreamBuilder_setChannelCount(builder, audio::kChannels);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setDataCallback(
            builder,
            [](AAudioStream *, void *self, void *data, int32_t frames) -> aaudio_data_callback_result_t {
                static_cast<AndroidSink *>(self)->render_(static_cast<float *>(data), static_cast<size_t>(frames));
                return AAUDIO_CALLBACK_RESULT_CONTINUE;
            },
            this);
        AAudioStreamBuilder_setErrorCallback(
            builder,
            [](AAudioStream *, void *self, aaudio_result_t) {
                auto *sink = static_cast<AndroidSink *>(self);
                {
                    std::lock_guard<std::mutex> lock(sink->mutex_);
                    sink->lost_ = true;
                }
                sink->wake_.notify_all();
            },
            this);
        aaudio_result_t result = AAudioStreamBuilder_openStream(builder, &stream_);
        AAudioStreamBuilder_delete(builder);
        if (result == AAUDIO_OK) {
            // 两次硬件回调的量：再少就容易断。
            AAudioStream_setBufferSizeInFrames(stream_, AAudioStream_getFramesPerBurst(stream_) * 2);
            result = AAudioStream_requestStart(stream_);
        }
        if (result == AAUDIO_OK) return GORC_OK;
        log::warn(kTag, std::string("打不开声音输出：") + AAudio_convertResultToText(result));
        close();
        return GORC_ERR_UNAVAILABLE;
    }

    void close() {
        if (stream_ == nullptr) return;
        AAudioStream_requestStop(stream_);
        AAudioStream_close(stream_);  // 返回后不再有回调
        stream_ = nullptr;
    }

    void watch() {
        std::unique_lock<std::mutex> lock(mutex_);
        while (true) {
            wake_.wait(lock, [this] { return closing_ || lost_; });
            if (closing_) return;
            lost_ = false;
            lock.unlock();
            close();
            const bool reopened = open() == GORC_OK;
            lock.lock();
            if (reopened) continue;
            if (wake_.wait_for(lock, std::chrono::seconds(1), [this] { return closing_; })) return;
            lost_ = true;
        }
    }

    const audio::RenderCallback render_;
    AAudioStream *stream_ = nullptr;
    std::mutex mutex_;
    std::condition_variable wake_;
    bool closing_ = false;
    bool lost_ = false;
    std::thread watcher_;
};

}  // namespace

namespace platform {

bool registerAndroidAudioCapture(JNIEnv *env) {
    if (env->GetJavaVM(&javaVm) != JNI_OK) return false;
    jclass local = env->FindClass(kCaptureClass);
    if (local == nullptr) return false;
    startMethod = env->GetStaticMethodID(local, "start", "()I");
    stopMethod = env->GetStaticMethodID(local, "stop", "()I");
    supportedMethod = env->GetStaticMethodID(local, "supported", "()I");
    const JNINativeMethod methods[] = {{const_cast<char *>("feed"), const_cast<char *>("([FI)V"), reinterpret_cast<void *>(feed)}};
    const bool ok = startMethod != nullptr && stopMethod != nullptr && supportedMethod != nullptr &&
                    env->RegisterNatives(local, methods, 1) == JNI_OK;
    if (ok) captureClass = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    return ok;
}

}  // namespace platform

namespace audio {

bool captureSupported() { return JavaScope().callInt(supportedMethod, 0) == 1; }

int startCapture(CaptureCallback onAudio, std::unique_ptr<AudioSource> &out) {
    {
        std::lock_guard<std::mutex> lock(captureMutex);
        if (captureCallback) return GORC_ERR_INVALID_STATE;
        captureCallback = std::move(onAudio);
    }
    const int result = JavaScope().callInt(startMethod, GORC_ERR_INTERNAL);
    if (result == GORC_OK) {
        out = std::make_unique<AndroidSource>();
        return GORC_OK;
    }
    std::lock_guard<std::mutex> lock(captureMutex);
    captureCallback = nullptr;
    return result;
}

int startPlayback(RenderCallback render, std::unique_ptr<AudioSink> &out) {
    auto sink = std::make_unique<AndroidSink>(std::move(render));
    const int result = sink->start();
    if (result == GORC_OK) out = std::move(sink);
    return result;
}

}  // namespace audio
}  // namespace gorc
