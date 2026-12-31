// 对端连接、数据通道与视频的 JNI 绑定（Android 与桌面 JVM 共用），对应 Kotlin 的 com.go.rc.core.engine.EngineRtcJni。
//
// 与 engine_jni.cpp 分开：那边是生命周期、日志与密码学，这里只有传输与媒体的控制面（视频帧不经过 JNI，ADR-003）。
// 回调从 libdatachannel 的网络线程进来，首次时把线程附加到 JVM，线程退出时自动分离。
#include "jni/rtc_jni.hpp"

#include <cstring>
#include <memory>
#include <string>
#include <vector>

#include "gorc/engine.h"
#if defined(GORC_WITH_JAWT)
#include "platform/jawt_bridge.hpp"
#endif
#if defined(__ANDROID__)
#include "platform/android/audio_android.hpp"
#include "platform/android/native_window_jni.hpp"
#include "platform/android/screen_capture_jni.hpp"
#endif

namespace gorc::jni {
namespace {

constexpr const char *kBridgeClass = "com/go/rc/core/engine/EngineRtcJni";
constexpr const char *kCallbacksClass = "com/go/rc/core/engine/JniPeerCallbacks";

JavaVM *javaVm = nullptr;

struct CallbackMethods {
    jmethodID onLocalCandidate = nullptr;  // (String, String)
    jmethodID onStateChanged = nullptr;    // (int)
    jmethodID onPathChanged = nullptr;     // (int)
    jmethodID onChannelOpen = nullptr;     // (int)
    jmethodID onChannelClosed = nullptr;   // (int)
    jmethodID onChannelMessage = nullptr;  // (int, byte[], boolean)
} methods;

struct ThreadAttachment {
    bool attached = false;
    ~ThreadAttachment() {
        if (attached && javaVm != nullptr) javaVm->DetachCurrentThread();
    }
};

JNIEnv *currentEnv() {
    if (javaVm == nullptr) return nullptr;
    JNIEnv *env = nullptr;
    const jint status = javaVm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (status == JNI_OK) return env;
    if (status != JNI_EDETACHED) return nullptr;
    thread_local ThreadAttachment attachment;
#if defined(__ANDROID__)
    if (javaVm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) return nullptr;
#else
    if (javaVm->AttachCurrentThreadAsDaemon(reinterpret_cast<void **>(&env), nullptr) != JNI_OK) return nullptr;
#endif
    attachment.attached = true;
    return env;
}

/** gorc_peer 的 user 指针：持有 Kotlin 回调对象的全局引用，随 peerDestroy 释放。 */
struct JniPeer {
    gorc_peer *peer = nullptr;
    jobject callbacks = nullptr;
};

JniPeer *fromHandle(jlong handle) { return reinterpret_cast<JniPeer *>(static_cast<intptr_t>(handle)); }

// Kotlin 回调抛出的异常不能留在引擎线程上，否则后续 JNI 调用都是未定义行为；Kotlin 侧自己负责记录。
void clearException(JNIEnv *env) {
    if (env->ExceptionCheck()) env->ExceptionClear();
}

void onLocalCandidate(void *user, const char *candidate, const char *mid) {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return;
    jstring jCandidate = env->NewStringUTF(candidate);
    jstring jMid = env->NewStringUTF(mid);
    if (jCandidate != nullptr && jMid != nullptr) {
        env->CallVoidMethod(static_cast<JniPeer *>(user)->callbacks, methods.onLocalCandidate, jCandidate, jMid);
    }
    clearException(env);
    if (jCandidate != nullptr) env->DeleteLocalRef(jCandidate);
    if (jMid != nullptr) env->DeleteLocalRef(jMid);
}

void callInt(void *user, jmethodID method, int value) {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return;
    env->CallVoidMethod(static_cast<JniPeer *>(user)->callbacks, method, static_cast<jint>(value));
    clearException(env);
}

void onStateChanged(void *user, int state) { callInt(user, methods.onStateChanged, state); }
void onPathChanged(void *user, int path) { callInt(user, methods.onPathChanged, path); }
void onChannelOpen(void *user, int id) { callInt(user, methods.onChannelOpen, id); }
void onChannelClosed(void *user, int id) { callInt(user, methods.onChannelClosed, id); }

void onChannelMessage(void *user, int id, const uint8_t *data, size_t length, int binary) {
    JNIEnv *env = currentEnv();
    if (env == nullptr) return;
    const auto size = static_cast<jsize>(length);
    jbyteArray array = env->NewByteArray(size);
    if (array != nullptr) {
        if (size > 0) env->SetByteArrayRegion(array, 0, size, reinterpret_cast<const jbyte *>(data));
        env->CallVoidMethod(static_cast<JniPeer *>(user)->callbacks, methods.onChannelMessage, static_cast<jint>(id),
                            array, binary != 0 ? JNI_TRUE : JNI_FALSE);
        env->DeleteLocalRef(array);
    }
    clearException(env);
}

std::string toUtf8(JNIEnv *env, jstring text) {
    if (text == nullptr) return {};
    const char *chars = env->GetStringUTFChars(text, nullptr);
    std::string result = chars != nullptr ? chars : "";
    if (chars != nullptr) env->ReleaseStringUTFChars(text, chars);
    return result;
}

// 可空字符串数组元素：null 映射为“没有”，与 C 结构体里的 NULL 对应。
std::vector<std::string> stringArray(JNIEnv *env, jobjectArray array, std::vector<bool> &present) {
    std::vector<std::string> values;
    const jsize count = array != nullptr ? env->GetArrayLength(array) : 0;
    for (jsize i = 0; i < count; ++i) {
        auto element = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        present.push_back(element != nullptr);
        values.push_back(toUtf8(env, element));
        if (element != nullptr) env->DeleteLocalRef(element);
    }
    return values;
}

jint peerCreate(JNIEnv *env, jclass, jint role, jobjectArray iceUrls, jobjectArray iceUsernames,
                jobjectArray iceCredentials, jint icePolicy, jintArray channelIds, jobjectArray channelLabels,
                jbooleanArray channelOrdered, jintArray channelMaxRetransmits, jstring bindAddress, jobject callbacks,
                jlongArray handleOut) {
    if (callbacks == nullptr || handleOut == nullptr || env->GetArrayLength(handleOut) < 1) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<bool> urlPresent, usernamePresent, credentialPresent, labelPresent;
    const auto urls = stringArray(env, iceUrls, urlPresent);
    const auto usernames = stringArray(env, iceUsernames, usernamePresent);
    const auto credentials = stringArray(env, iceCredentials, credentialPresent);
    if (usernames.size() != urls.size() || credentials.size() != urls.size()) return GORC_ERR_INVALID_ARGUMENT;
    std::vector<gorc_ice_server> servers(urls.size());
    for (size_t i = 0; i < urls.size(); ++i) {
        if (!urlPresent[i]) return GORC_ERR_INVALID_ARGUMENT;
        servers[i].url = urls[i].c_str();
        servers[i].username = usernamePresent[i] ? usernames[i].c_str() : nullptr;
        servers[i].credential = credentialPresent[i] ? credentials[i].c_str() : nullptr;
    }

    const auto labels = stringArray(env, channelLabels, labelPresent);
    const jsize channelCount = channelIds != nullptr ? env->GetArrayLength(channelIds) : 0;
    if (static_cast<size_t>(channelCount) != labels.size() || channelOrdered == nullptr ||
        channelMaxRetransmits == nullptr || env->GetArrayLength(channelOrdered) != channelCount ||
        env->GetArrayLength(channelMaxRetransmits) != channelCount) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<jint> ids(static_cast<size_t>(channelCount));
    std::vector<jboolean> ordered(static_cast<size_t>(channelCount));
    std::vector<jint> retransmits(static_cast<size_t>(channelCount));
    if (channelCount > 0) {
        env->GetIntArrayRegion(channelIds, 0, channelCount, ids.data());
        env->GetBooleanArrayRegion(channelOrdered, 0, channelCount, ordered.data());
        env->GetIntArrayRegion(channelMaxRetransmits, 0, channelCount, retransmits.data());
    }
    std::vector<gorc_channel_spec> channels(static_cast<size_t>(channelCount));
    for (size_t i = 0; i < channels.size(); ++i) {
        channels[i].id = static_cast<int>(ids[i]);
        channels[i].label = labels[i].c_str();
        channels[i].ordered = ordered[i] ? 1 : 0;
        channels[i].max_retransmits = static_cast<int>(retransmits[i]);
    }
    const std::string bind = toUtf8(env, bindAddress);

    gorc_peer_config config{};
    config.role = static_cast<int>(role);
    config.ice_servers = servers.data();
    config.ice_server_count = servers.size();
    config.ice_transport_policy = static_cast<int>(icePolicy);
    config.channels = channels.data();
    config.channel_count = channels.size();
    config.bind_address = bindAddress != nullptr ? bind.c_str() : nullptr;

    gorc_peer_callbacks peerCallbacks{};
    peerCallbacks.on_local_candidate = onLocalCandidate;
    peerCallbacks.on_state_changed = onStateChanged;
    peerCallbacks.on_path_changed = onPathChanged;
    peerCallbacks.on_channel_open = onChannelOpen;
    peerCallbacks.on_channel_closed = onChannelClosed;
    peerCallbacks.on_channel_message = onChannelMessage;

    auto wrapper = std::make_unique<JniPeer>();
    wrapper->callbacks = env->NewGlobalRef(callbacks);
    if (wrapper->callbacks == nullptr) return GORC_ERR_INTERNAL;
    const int result = gorc_peer_create(&config, &peerCallbacks, wrapper.get(), &wrapper->peer);
    if (result != GORC_OK) {
        env->DeleteGlobalRef(wrapper->callbacks);
        return result;
    }
    const jlong handle = static_cast<jlong>(reinterpret_cast<intptr_t>(wrapper.release()));
    env->SetLongArrayRegion(handleOut, 0, 1, &handle);
    return GORC_OK;
}

// SDP 与指纹都是 ASCII，NewStringUTF 的 Modified UTF-8 不会出问题。
jstring takeString(JNIEnv *env, int result, char *value, jintArray status) {
    const jint code = result;
    if (status != nullptr && env->GetArrayLength(status) > 0) env->SetIntArrayRegion(status, 0, 1, &code);
    jstring text = result == GORC_OK && value != nullptr ? env->NewStringUTF(value) : nullptr;
    gorc_free(value);
    return text;
}

jstring peerCreateOffer(JNIEnv *env, jclass, jlong handle, jintArray status) {
    char *sdp = nullptr;
    const int result = gorc_peer_create_offer(fromHandle(handle)->peer, &sdp);
    return takeString(env, result, sdp, status);
}

jstring peerCreateAnswer(JNIEnv *env, jclass, jlong handle, jstring offer, jintArray status) {
    char *sdp = nullptr;
    const int result = gorc_peer_create_answer(fromHandle(handle)->peer, toUtf8(env, offer).c_str(), &sdp);
    return takeString(env, result, sdp, status);
}

jint peerSetRemoteAnswer(JNIEnv *env, jclass, jlong handle, jstring answer) {
    return gorc_peer_set_remote_answer(fromHandle(handle)->peer, toUtf8(env, answer).c_str());
}

jint peerAddRemoteCandidate(JNIEnv *env, jclass, jlong handle, jstring candidate, jstring mid) {
    return gorc_peer_add_remote_candidate(fromHandle(handle)->peer, toUtf8(env, candidate).c_str(),
                                          toUtf8(env, mid).c_str());
}

jstring peerRemoteFingerprint(JNIEnv *env, jclass, jlong handle, jintArray status) {
    char *fingerprint = nullptr;
    const int result = gorc_peer_remote_fingerprint(fromHandle(handle)->peer, &fingerprint);
    return takeString(env, result, fingerprint, status);
}

// 先销毁连接（返回后不再有回调），再释放回调对象的全局引用。
void peerDestroy(JNIEnv *env, jclass, jlong handle) {
    std::unique_ptr<JniPeer> wrapper(fromHandle(handle));
    if (!wrapper) return;
    gorc_peer_destroy(wrapper->peer);
    env->DeleteGlobalRef(wrapper->callbacks);
}

jint channelSend(JNIEnv *env, jclass, jlong handle, jint channelId, jbyteArray data, jboolean binary) {
    const jsize length = data != nullptr ? env->GetArrayLength(data) : 0;
    std::vector<uint8_t> bytes(static_cast<size_t>(length));
    if (length > 0) env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte *>(bytes.data()));
    return gorc_channel_send(fromHandle(handle)->peer, static_cast<int>(channelId), bytes.data(), bytes.size(),
                             binary ? 1 : 0);
}

jlong channelBufferedAmount(JNIEnv *, jclass, jlong handle, jint channelId) {
    size_t amount = 0;
    const int result = gorc_channel_buffered_amount(fromHandle(handle)->peer, static_cast<int>(channelId), &amount);
    return result == GORC_OK ? static_cast<jlong>(amount) : static_cast<jlong>(result);
}

jint videoSenderStart(JNIEnv *, jclass, jlong handle, jint source, jint maxLongSide, jint fps, jint bitrateKbps,
                      jboolean showCursor) {
    gorc_video_sender_config config{};
    config.source = static_cast<int>(source);
    config.max_long_side = static_cast<int>(maxLongSide);
    config.fps = static_cast<int>(fps);
    config.bitrate_kbps = static_cast<int>(bitrateKbps);
    config.show_cursor = showCursor ? 1 : 0;
    return gorc_video_sender_start(fromHandle(handle)->peer, &config);
}

jint videoSenderStop(JNIEnv *, jclass, jlong handle) { return gorc_video_sender_stop(fromHandle(handle)->peer); }

jint videoSenderRequestKeyframe(JNIEnv *, jclass, jlong handle) {
    return gorc_video_sender_request_keyframe(fromHandle(handle)->peer);
}

jint videoReceiverStart(JNIEnv *, jclass, jlong handle, jlong renderTarget) {
    return gorc_video_receiver_start(fromHandle(handle)->peer,
                                     reinterpret_cast<void *>(static_cast<intptr_t>(renderTarget)));
}

jint videoReceiverStop(JNIEnv *, jclass, jlong handle) { return gorc_video_receiver_stop(fromHandle(handle)->peer); }

// out：framesSent, keyframesSent, framesReceived, framesDecoded, framesDropped, width, height。
jint videoStats(JNIEnv *env, jclass, jlong handle, jlongArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 7) return GORC_ERR_INVALID_ARGUMENT;
    gorc_video_stats stats{};
    const int result = gorc_video_get_stats(fromHandle(handle)->peer, &stats);
    if (result != GORC_OK) return result;
    const jlong values[] = {static_cast<jlong>(stats.frames_sent),     static_cast<jlong>(stats.keyframes_sent),
                            static_cast<jlong>(stats.frames_received), static_cast<jlong>(stats.frames_decoded),
                            static_cast<jlong>(stats.frames_dropped),  stats.width,
                            stats.height};
    env->SetLongArrayRegion(out, 0, 7, values);
    return GORC_OK;
}

// 延迟统计（docs/04 §11）：out = samples, p50_us, p95_us。
jint videoLatency(JNIEnv *env, jclass, jlong handle, jlongArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3) return GORC_ERR_INVALID_ARGUMENT;
    gorc_video_latency latency{};
    const int result = gorc_video_get_latency(fromHandle(handle)->peer, &latency);
    if (result != GORC_OK) return result;
    const jlong values[] = {latency.samples, static_cast<jlong>(latency.p50_us), static_cast<jlong>(latency.p95_us)};
    env->SetLongArrayRegion(out, 0, 3, values);
    return GORC_OK;
}

// 编解码细节：out = encoder_kind, encoder_us, decoder_kind, bytes_received；names = 编码器、解码器名称的 UTF-8 字节
// （理由同 displayList：NewStringUTF 要的是“修改版 UTF-8”）。
jint videoDetails(JNIEnv *env, jclass, jlong handle, jlongArray out, jobjectArray names) {
    if (out == nullptr || env->GetArrayLength(out) < 4 || names == nullptr || env->GetArrayLength(names) < 2) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    gorc_video_details details{};
    const int result = gorc_video_get_details(fromHandle(handle)->peer, &details);
    if (result != GORC_OK) return result;
    const jlong values[] = {details.encoder_kind, details.encoder_us, details.decoder_kind,
                            static_cast<jlong>(details.bytes_received)};
    env->SetLongArrayRegion(out, 0, 4, values);
    const char *texts[] = {details.encoder_name, details.decoder_name};
    for (jsize i = 0; i < 2; ++i) {
        const auto length = static_cast<jsize>(std::strlen(texts[i]));
        jbyteArray bytes = env->NewByteArray(length);
        if (bytes == nullptr) return GORC_ERR_INTERNAL;
        env->SetByteArrayRegion(bytes, 0, length, reinterpret_cast<const jbyte *>(texts[i]));
        env->SetObjectArrayElement(names, i, bytes);
        env->DeleteLocalRef(bytes);
    }
    return GORC_OK;
}

// 网络状况（docs/04 §4）：out = available_kbps, rtt_ms, loss_permille。
jint networkState(JNIEnv *env, jclass, jlong handle, jintArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 3) return GORC_ERR_INVALID_ARGUMENT;
    gorc_network_state state{};
    const int result = gorc_peer_get_network(fromHandle(handle)->peer, &state);
    if (result != GORC_OK) return result;
    const jint values[] = {state.available_kbps, state.rtt_ms, state.loss_permille};
    env->SetIntArrayRegion(out, 0, 3, values);
    return GORC_OK;
}

jlong clockNowMicros(JNIEnv *, jclass) { return static_cast<jlong>(gorc_clock_now_us()); }

jint videoSenderSetTarget(JNIEnv *, jclass, jlong handle, jint maxLongSide, jint fps, jint bitrateKbps) {
    return gorc_video_sender_set_target(fromHandle(handle)->peer, static_cast<int>(maxLongSide), static_cast<int>(fps),
                                        static_cast<int>(bitrateKbps));
}

// out：sourceWidth, sourceHeight, refreshRate, width, height, fps, bitrateKbps。
jint videoSenderState(JNIEnv *env, jclass, jlong handle, jintArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 7) return GORC_ERR_INVALID_ARGUMENT;
    gorc_video_sender_state state{};
    const int result = gorc_video_sender_get_state(fromHandle(handle)->peer, &state);
    if (result != GORC_OK) return result;
    const jint values[] = {state.source_width, state.source_height, state.refresh_rate, state.width,
                           state.height,       state.fps,           state.bitrate_kbps};
    env->SetIntArrayRegion(out, 0, 7, values);
    return GORC_OK;
}

/** 每块显示器在 ints 里占的个数：x, y, width, height, refreshRate, scalePercent, primary。 */
constexpr jsize kDisplayInts = 7;

// 名称以 UTF-8 字节数组交回：JNI 的 NewStringUTF 要的是“修改版 UTF-8”，增补字符会编错。
// 返回显示器总数（可能大于数组容量，只写前面能放下的），< 0 为错误码。
jint displayList(JNIEnv *env, jclass, jlongArray ids, jintArray ints, jobjectArray names) {
    if (ids == nullptr || ints == nullptr || names == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    const jsize capacity = env->GetArrayLength(ids);
    if (env->GetArrayLength(ints) < capacity * kDisplayInts || env->GetArrayLength(names) < capacity) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<gorc_display_info> displays(static_cast<size_t>(capacity));
    size_t count = 0;
    const int result = gorc_display_list(displays.data(), displays.size(), &count);
    if (result != GORC_OK) return result;
    for (jsize i = 0; i < capacity && static_cast<size_t>(i) < count; ++i) {
        const gorc_display_info &display = displays[static_cast<size_t>(i)];
        const jlong id = display.id;
        env->SetLongArrayRegion(ids, i, 1, &id);
        const jint values[kDisplayInts] = {display.x,           display.y,          display.width, display.height,
                                           display.refresh_rate, display.scale_percent, display.primary};
        env->SetIntArrayRegion(ints, i * kDisplayInts, kDisplayInts, values);
        const auto length = static_cast<jsize>(std::strlen(display.name));
        jbyteArray name = env->NewByteArray(length);
        if (name == nullptr) return GORC_ERR_INTERNAL;
        env->SetByteArrayRegion(name, 0, length, reinterpret_cast<const jbyte *>(display.name));
        env->SetObjectArrayElement(names, i, name);
        env->DeleteLocalRef(name);
    }
    return static_cast<jint>(count);
}

jint videoSenderSelectDisplay(JNIEnv *, jclass, jlong handle, jlong displayId) {
    return gorc_video_sender_select_display(fromHandle(handle)->peer, static_cast<int64_t>(displayId));
}

jint inputSetDisplay(JNIEnv *, jclass, jlong displayId) { return gorc_input_set_display(static_cast<int64_t>(displayId)); }

// 光标（docs/04 §7 光标分离）：被控端以显示器刷新率读取，只写一个 4 元素的 int 数组，不分配 Java 对象。
jint cursorState(JNIEnv *env, jclass, jlong displayId, jintArray out) {
    if (out == nullptr || env->GetArrayLength(out) < 4) return GORC_ERR_INVALID_ARGUMENT;
    gorc_cursor_state state{};
    const int result = gorc_cursor_get_state(static_cast<int64_t>(displayId), &state);
    if (result != GORC_OK) return result;
    const jint values[4] = {state.visible, state.x, state.y, static_cast<jint>(state.shape_id)};
    env->SetIntArrayRegion(out, 0, 4, values);
    return GORC_OK;
}

// 形状只在变化时取一次：成功返回对象长度。
jint cursorCopyShape(JNIEnv *env, jclass, jint shapeId, jbyteArray out) {
    if (out == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    std::vector<uint8_t> buffer(static_cast<size_t>(env->GetArrayLength(out)));
    size_t length = 0;
    const int result = gorc_cursor_copy_shape(static_cast<uint32_t>(shapeId), buffer.data(), buffer.size(), &length);
    if (result != GORC_OK) return result;
    env->SetByteArrayRegion(out, 0, static_cast<jsize>(length), reinterpret_cast<const jbyte *>(buffer.data()));
    return static_cast<jint>(length);
}

jint videoSenderShowCursor(JNIEnv *, jclass, jlong handle, jboolean show) {
    return gorc_video_sender_show_cursor(fromHandle(handle)->peer, show ? 1 : 0);
}

jint screenCapturePermission(JNIEnv *, jclass, jboolean request) {
    return gorc_screen_capture_permission(request ? 1 : 0);
}

// 隐私屏与锁屏（ADR-034）。sizes 每块显示器占两个（宽、高），pixels 为 BGRA 字节。
jint privacyScreenSupported(JNIEnv *, jclass) { return gorc_privacy_screen_supported(); }

jint privacyScreenShow(JNIEnv *env, jclass, jlongArray displays, jintArray sizes, jobjectArray pixels) {
    if (displays == nullptr || sizes == nullptr || pixels == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    const jsize count = env->GetArrayLength(displays);
    if (count <= 0 || count > 16 || env->GetArrayLength(sizes) != count * 2 || env->GetArrayLength(pixels) != count) {
        return GORC_ERR_INVALID_ARGUMENT;
    }
    std::vector<jlong> ids(static_cast<size_t>(count));
    std::vector<jint> dimensions(static_cast<size_t>(count) * 2);
    env->GetLongArrayRegion(displays, 0, count, ids.data());
    env->GetIntArrayRegion(sizes, 0, count * 2, dimensions.data());
    std::vector<std::vector<uint8_t>> buffers(static_cast<size_t>(count));
    std::vector<gorc_privacy_cover> covers;
    for (jsize i = 0; i < count; ++i) {
        const size_t index = static_cast<size_t>(i);
        const jint width = dimensions[index * 2];
        const jint height = dimensions[index * 2 + 1];
        auto array = static_cast<jbyteArray>(env->GetObjectArrayElement(pixels, i));
        if (array == nullptr || width <= 0 || height <= 0 ||
            static_cast<int64_t>(env->GetArrayLength(array)) != static_cast<int64_t>(width) * height * 4) {
            return GORC_ERR_INVALID_ARGUMENT;
        }
        buffers[index].resize(static_cast<size_t>(env->GetArrayLength(array)));
        env->GetByteArrayRegion(array, 0, env->GetArrayLength(array), reinterpret_cast<jbyte *>(buffers[index].data()));
        env->DeleteLocalRef(array);
        covers.push_back({ids[index], buffers[index].data(), width, height});
    }
    return gorc_privacy_screen_show(covers.data(), covers.size());
}

jint privacyScreenHide(JNIEnv *, jclass) { return gorc_privacy_screen_hide(); }

jint screenCaptureStop(JNIEnv *, jclass) { return gorc_screen_capture_stop(); }

jint sessionLockSupported(JNIEnv *, jclass) { return gorc_session_lock_supported(); }

jint sessionLock(JNIEnv *, jclass) { return gorc_session_lock(); }

// 自动解锁（ADR-035）。密码以 UTF-8 字节传入，用完清零。
jint sessionUnlockSupported(JNIEnv *, jclass) { return gorc_session_unlock_supported(); }

jint sessionIsLocked(JNIEnv *, jclass) { return gorc_session_is_locked(); }

jint sessionWake(JNIEnv *, jclass) { return gorc_session_wake(); }

template <typename Call>
jint withPassword(JNIEnv *env, jbyteArray utf8, Call call) {
    if (utf8 == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    const jsize length = env->GetArrayLength(utf8);
    std::vector<char> password(static_cast<size_t>(length) + 1, '\0');
    env->GetByteArrayRegion(utf8, 0, length, reinterpret_cast<jbyte *>(password.data()));
    const jint result = call(password.data());
    volatile char *bytes = password.data();
    for (size_t i = 0; i < password.size(); ++i) bytes[i] = 0;
    return result;
}

jint sessionCheckPassword(JNIEnv *env, jclass, jbyteArray utf8) {
    return withPassword(env, utf8, [](const char *password) { return gorc_session_check_password(password); });
}

jint sessionUnlock(JNIEnv *env, jclass, jbyteArray utf8) {
    return withPassword(env, utf8, [](const char *password) { return gorc_session_unlock(password); });
}

// 输入注入（被控端，ADR-023 P3）：每个事件一次调用，参数都是基本类型，不分配 Java 对象。
jint inputPermission(JNIEnv *, jclass, jboolean request) { return gorc_input_permission(request ? 1 : 0); }

jint inputPointer(JNIEnv *, jclass, jint x, jint y, jint buttons) { return gorc_input_pointer(x, y, buttons); }

jint inputWheel(JNIEnv *, jclass, jint deltaX, jint deltaY) { return gorc_input_wheel(deltaX, deltaY); }

jint inputKey(JNIEnv *, jclass, jint usage, jboolean pressed, jint modifiers) {
    return gorc_input_key(usage, pressed ? 1 : 0, modifiers);
}

// 文本以 UTF-8 字节传入：JNI 的 GetStringUTFChars 是“修改版 UTF-8”，表情等增补字符会编错。
jint inputText(JNIEnv *env, jclass, jbyteArray utf8) {
    if (utf8 == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    const jsize length = env->GetArrayLength(utf8);
    std::string text(static_cast<size_t>(length), '\0');
    env->GetByteArrayRegion(utf8, 0, length, reinterpret_cast<jbyte *>(text.data()));
    return gorc_input_text(text.c_str());
}

jint inputReset(JNIEnv *, jclass) { return gorc_input_reset(); }

jint inputObstacle(JNIEnv *, jclass) { return gorc_input_obstacle(); }

// 剪贴板变化计数；不支持时返回 -1（计数本身不为负）。
jlong clipboardChangeCount(JNIEnv *, jclass) {
    int64_t count = 0;
    return gorc_clipboard_change_count(&count) == GORC_OK ? static_cast<jlong>(count) : -1;
}

jint keepAwakeSet(JNIEnv *, jclass, jboolean enabled) { return gorc_keep_awake_set(enabled ? 1 : 0); }

/** 路径以 UTF-8 字节传入，理由同 inputText。 */
jint clipboardSetFiles(JNIEnv *env, jclass, jobjectArray utf8Paths) {
    if (utf8Paths == nullptr) return GORC_ERR_INVALID_ARGUMENT;
    std::vector<std::string> paths;
    const jsize count = env->GetArrayLength(utf8Paths);
    for (jsize i = 0; i < count; ++i) {
        auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(utf8Paths, i));
        if (bytes == nullptr) return GORC_ERR_INVALID_ARGUMENT;
        std::string path(static_cast<size_t>(env->GetArrayLength(bytes)), '\0');
        env->GetByteArrayRegion(bytes, 0, static_cast<jsize>(path.size()), reinterpret_cast<jbyte *>(path.data()));
        env->DeleteLocalRef(bytes);
        paths.push_back(std::move(path));
    }
    std::vector<const char *> pointers;
    for (const std::string &path : paths) pointers.push_back(path.c_str());
    return gorc_clipboard_set_files(pointers.data(), pointers.size());
}

// 声音（ADR-045）。
jint audioEnable(JNIEnv *, jclass, jlong handle) { return gorc_audio_enable(fromHandle(handle)->peer); }

jint audioCaptureSupported(JNIEnv *, jclass) { return gorc_audio_capture_supported(); }

jint audioSenderStart(JNIEnv *, jclass, jlong handle, jint source) { return gorc_audio_sender_start(fromHandle(handle)->peer, source); }

jint audioSenderStop(JNIEnv *, jclass, jlong handle) { return gorc_audio_sender_stop(fromHandle(handle)->peer); }

jint audioReceiverStart(JNIEnv *, jclass, jlong handle, jint output) { return gorc_audio_receiver_start(fromHandle(handle)->peer, output); }

jint audioReceiverStop(JNIEnv *, jclass, jlong handle) { return gorc_audio_receiver_stop(fromHandle(handle)->peer); }

/** out：发出、收到、丢失的包数，补的帧数，攒着的毫秒数，最大音量（千分之一）。 */
jint audioStats(JNIEnv *env, jclass, jlong handle, jlongArray out) {
    gorc_audio_stats stats{};
    const int result = gorc_audio_get_stats(fromHandle(handle)->peer, &stats);
    if (result != GORC_OK || out == nullptr || env->GetArrayLength(out) < 6) return result != GORC_OK ? result : GORC_ERR_INVALID_ARGUMENT;
    const jlong values[] = {static_cast<jlong>(stats.packets_sent), static_cast<jlong>(stats.packets_received),
                            static_cast<jlong>(stats.packets_lost), static_cast<jlong>(stats.frames_concealed), stats.buffer_ms,
                            stats.peak_permille};
    env->SetLongArrayRegion(out, 0, 6, values);
    return GORC_OK;
}

#define GORC_NATIVE(name, signature) \
    { const_cast<char *>(#name), const_cast<char *>(signature), reinterpret_cast<void *>(name) }

const JNINativeMethod kMethods[] = {
    GORC_NATIVE(peerCreate,
                "(I[Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;I[I[Ljava/lang/String;[Z[ILjava/lang/"
                "String;Lcom/go/rc/core/engine/JniPeerCallbacks;[J)I"),
    GORC_NATIVE(peerCreateOffer, "(J[I)Ljava/lang/String;"),
    GORC_NATIVE(peerCreateAnswer, "(JLjava/lang/String;[I)Ljava/lang/String;"),
    GORC_NATIVE(peerSetRemoteAnswer, "(JLjava/lang/String;)I"),
    GORC_NATIVE(peerAddRemoteCandidate, "(JLjava/lang/String;Ljava/lang/String;)I"),
    GORC_NATIVE(peerRemoteFingerprint, "(J[I)Ljava/lang/String;"),
    GORC_NATIVE(peerDestroy, "(J)V"),
    GORC_NATIVE(channelSend, "(JI[BZ)I"),
    GORC_NATIVE(channelBufferedAmount, "(JI)J"),
    GORC_NATIVE(videoSenderStart, "(JIIIIZ)I"),
    GORC_NATIVE(videoSenderStop, "(J)I"),
    GORC_NATIVE(videoSenderRequestKeyframe, "(J)I"),
    GORC_NATIVE(videoReceiverStart, "(JJ)I"),
    GORC_NATIVE(videoReceiverStop, "(J)I"),
    GORC_NATIVE(videoStats, "(J[J)I"),
    GORC_NATIVE(videoLatency, "(J[J)I"),
    GORC_NATIVE(videoDetails, "(J[J[[B)I"),
    GORC_NATIVE(networkState, "(J[I)I"),
    GORC_NATIVE(clockNowMicros, "()J"),
    GORC_NATIVE(videoSenderSetTarget, "(JIII)I"),
    GORC_NATIVE(videoSenderState, "(J[I)I"),
    GORC_NATIVE(displayList, "([J[I[[B)I"),
    GORC_NATIVE(videoSenderSelectDisplay, "(JJ)I"),
    GORC_NATIVE(inputSetDisplay, "(J)I"),
    GORC_NATIVE(cursorState, "(J[I)I"),
    GORC_NATIVE(cursorCopyShape, "(I[B)I"),
    GORC_NATIVE(videoSenderShowCursor, "(JZ)I"),
    GORC_NATIVE(screenCapturePermission, "(Z)I"),
    GORC_NATIVE(privacyScreenSupported, "()I"),
    GORC_NATIVE(privacyScreenShow, "([J[I[[B)I"),
    GORC_NATIVE(privacyScreenHide, "()I"),
    GORC_NATIVE(screenCaptureStop, "()I"),
    GORC_NATIVE(sessionLockSupported, "()I"),
    GORC_NATIVE(sessionLock, "()I"),
    GORC_NATIVE(sessionUnlockSupported, "()I"),
    GORC_NATIVE(sessionIsLocked, "()I"),
    GORC_NATIVE(sessionWake, "()I"),
    GORC_NATIVE(sessionCheckPassword, "([B)I"),
    GORC_NATIVE(sessionUnlock, "([B)I"),
    GORC_NATIVE(inputPermission, "(Z)I"),
    GORC_NATIVE(inputPointer, "(III)I"),
    GORC_NATIVE(inputWheel, "(II)I"),
    GORC_NATIVE(inputKey, "(IZI)I"),
    GORC_NATIVE(inputText, "([B)I"),
    GORC_NATIVE(inputReset, "()I"),
    GORC_NATIVE(inputObstacle, "()I"),
    GORC_NATIVE(clipboardChangeCount, "()J"),
    GORC_NATIVE(keepAwakeSet, "(Z)I"),
    GORC_NATIVE(clipboardSetFiles, "([[B)I"),
    GORC_NATIVE(audioEnable, "(J)I"),
    GORC_NATIVE(audioCaptureSupported, "()I"),
    GORC_NATIVE(audioSenderStart, "(JI)I"),
    GORC_NATIVE(audioSenderStop, "(J)I"),
    GORC_NATIVE(audioReceiverStart, "(JI)I"),
    GORC_NATIVE(audioReceiverStop, "(J)I"),
    GORC_NATIVE(audioStats, "(J[J)I"),
};

#undef GORC_NATIVE

bool lookupCallbackMethods(JNIEnv *env) {
    jclass callbacksClass = env->FindClass(kCallbacksClass);
    if (callbacksClass == nullptr) return false;
    methods.onLocalCandidate =
        env->GetMethodID(callbacksClass, "onLocalCandidate", "(Ljava/lang/String;Ljava/lang/String;)V");
    methods.onStateChanged = env->GetMethodID(callbacksClass, "onStateChanged", "(I)V");
    methods.onPathChanged = env->GetMethodID(callbacksClass, "onPathChanged", "(I)V");
    methods.onChannelOpen = env->GetMethodID(callbacksClass, "onChannelOpen", "(I)V");
    methods.onChannelClosed = env->GetMethodID(callbacksClass, "onChannelClosed", "(I)V");
    methods.onChannelMessage = env->GetMethodID(callbacksClass, "onChannelMessage", "(I[BZ)V");
    env->DeleteLocalRef(callbacksClass);
    return methods.onLocalCandidate != nullptr && methods.onStateChanged != nullptr &&
           methods.onPathChanged != nullptr && methods.onChannelOpen != nullptr &&
           methods.onChannelClosed != nullptr && methods.onChannelMessage != nullptr;
}

}  // namespace

bool registerRtcNatives(JNIEnv *env) {
    if (env->GetJavaVM(&javaVm) != JNI_OK) return false;
    if (!lookupCallbackMethods(env)) return false;
    jclass bridge = env->FindClass(kBridgeClass);
    if (bridge == nullptr) return false;
    const bool registered =
        env->RegisterNatives(bridge, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) == JNI_OK;
    env->DeleteLocalRef(bridge);
    if (!registered) return false;
#if defined(GORC_WITH_JAWT)
    if (!gorc::platform::registerJawtNatives(env)) return false;
#endif
#if defined(__ANDROID__)
    if (!gorc::platform::registerAndroidSurfaceNatives(env)) return false;
    if (!gorc::platform::registerAndroidScreenCapture(env)) return false;
    if (!gorc::platform::registerAndroidAudioCapture(env)) return false;
#endif
    return true;
}

}  // namespace gorc::jni
