#include "platform/ohos/screen_share_ohos.hpp"

#include <EGL/egl.h>
#include <GLES3/gl3.h>
// 扩展头用到 gl3.h 里的类型，必须排在它后面。
#include <GLES2/gl2ext.h>
#include <multimedia/player_framework/native_avscreen_capture.h>
#include <native_buffer/native_buffer.h>
#include <native_image/native_image.h>
#include <window_manager/oh_display_manager.h>

#include <algorithm>
#include <chrono>
#include <utility>

#include "util/clock.hpp"
#include "util/log.hpp"

namespace gorc::video::ohos {
namespace {

constexpr const char *kTag = "video";
constexpr int64_t kGeometryPollMicros = 250000;
/** 画面停下后再重复最后一帧几次：最后一个包丢了时接收端才有后续包可以发现并请求重传。 */
constexpr int64_t kRepeatFrameMicros = 100000;
constexpr int kMaxRepeats = 3;

/** 与 [request] / [end] 一起保护“当前的共享”；不在持有它时等待图形线程。 */
std::mutex g_mutex;
std::shared_ptr<ScreenShare> g_current;

constexpr const char *kVertexShader = R"(#version 300 es
layout(location = 0) in vec2 position;
uniform mat4 transform;
out vec2 coordinate;
void main() {
    gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0);
    coordinate = (transform * vec4(position, 0.0, 1.0)).xy;
}
)";

constexpr const char *kFragmentShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES screen;
in vec2 coordinate;
out vec4 color;
void main() {
    color = vec4(texture(screen, coordinate).rgb, 1.0);
}
)";

GLuint compileShader(GLenum type, const char *source) {
    const GLuint shader = glCreateShader(type);
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint compiled = 0;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled == GL_TRUE) return shader;
    glDeleteShader(shader);
    return 0;
}

}  // namespace

/** 图形线程独占的 EGL 与 GL 对象：接收屏幕的外部纹理、画进编码器窗口的表面。 */
struct ScreenShare::Graphics {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLConfig config = nullptr;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface idle = EGL_NO_SURFACE;  // 没有编码器时让上下文保持可用
    EGLSurface output = EGL_NO_SURFACE;
    OHNativeWindow *window = nullptr;
    int width = 0;
    int height = 0;
    GLuint program = 0;
    GLuint texture = 0;
    GLint transform = -1;
    OH_NativeImage *image = nullptr;
    OHNativeWindow *imageWindow = nullptr;

    ~Graphics() {
        if (image != nullptr) {
            OH_NativeImage_UnsetOnFrameAvailableListener(image);
            OH_NativeImage_Destroy(&image);
        }
        if (display == EGL_NO_DISPLAY) return;
        releaseOutput();
        if (program != 0) glDeleteProgram(program);
        if (texture != 0) glDeleteTextures(1, &texture);
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (idle != EGL_NO_SURFACE) eglDestroySurface(display, idle);
        if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
        // 不调用 eglTerminate：默认显示连接是整个进程共用的，界面也在用。
        eglReleaseThread();
    }

    bool create() {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display == EGL_NO_DISPLAY || eglInitialize(display, nullptr, nullptr) != EGL_TRUE) return false;
        const EGLint attributes[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                                     EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLint count = 0;
        if (eglChooseConfig(display, attributes, &config, 1, &count) != EGL_TRUE || count == 0) return false;
        const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttributes);
        const EGLint idleAttributes[] = {EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE};
        idle = eglCreatePbufferSurface(display, config, idleAttributes);
        if (context == EGL_NO_CONTEXT || idle == EGL_NO_SURFACE) return false;
        if (eglMakeCurrent(display, idle, idle, context) != EGL_TRUE) return false;
        if (!createProgram()) return false;
        glGenTextures(1, &texture);
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        image = OH_NativeImage_Create(texture, GL_TEXTURE_EXTERNAL_OES);
        if (image == nullptr) return false;
        imageWindow = OH_NativeImage_AcquireNativeWindow(image);
        return imageWindow != nullptr;
    }

    bool createProgram() {
        const GLuint vertex = compileShader(GL_VERTEX_SHADER, kVertexShader);
        const GLuint fragment = compileShader(GL_FRAGMENT_SHADER, kFragmentShader);
        if (vertex == 0 || fragment == 0) return false;
        program = glCreateProgram();
        glAttachShader(program, vertex);
        glAttachShader(program, fragment);
        glLinkProgram(program);
        glDeleteShader(vertex);
        glDeleteShader(fragment);
        GLint linked = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &linked);
        if (linked != GL_TRUE) return false;
        transform = glGetUniformLocation(program, "transform");
        glUseProgram(program);
        glUniform1i(glGetUniformLocation(program, "screen"), 0);
        return true;
    }

    bool setOutput(OHNativeWindow *next, int nextWidth, int nextHeight) {
        releaseOutput();
        // 编码器交出的窗口没有默认尺寸：不设的话系统按 0×0 分配缓冲，全部失败，一帧也画不进去（2026-12-24 真机黑屏）。
        if (OH_NativeWindow_NativeWindowHandleOpt(next, SET_BUFFER_GEOMETRY, nextWidth, nextHeight) != 0 ||
            OH_NativeWindow_NativeWindowHandleOpt(next, SET_FORMAT, static_cast<int32_t>(NATIVEBUFFER_PIXEL_FMT_RGBA_8888)) != 0) {
            log::warn(kTag, "无法设置编码器窗口的缓冲格式");
            return false;
        }
        output = eglCreateWindowSurface(display, config, reinterpret_cast<EGLNativeWindowType>(next), nullptr);
        if (output == EGL_NO_SURFACE) return false;
        if (eglMakeCurrent(display, output, output, context) != EGL_TRUE) {
            releaseOutput();
            return false;
        }
        // 编码器来不及收时不等垂直同步，否则会拖住后面的帧。
        eglSwapInterval(display, 0);
        window = next;
        width = nextWidth;
        height = nextHeight;
        return true;
    }

    void releaseOutput() {
        if (output == EGL_NO_SURFACE) return;
        eglMakeCurrent(display, idle, idle, context);
        eglDestroySurface(display, output);
        output = EGL_NO_SURFACE;
        window = nullptr;
    }
};

bool readScreenGeometry(ScreenGeometry &out) {
    int32_t width = 0;
    int32_t height = 0;
    if (OH_NativeDisplayManager_GetDefaultDisplayWidth(&width) != DISPLAY_MANAGER_OK ||
        OH_NativeDisplayManager_GetDefaultDisplayHeight(&height) != DISPLAY_MANAGER_OK || width <= 0 || height <= 0) {
        return false;
    }
    out.width = width;
    out.height = height;
    uint32_t refreshRate = 0;
    if (OH_NativeDisplayManager_GetDefaultDisplayRefreshRate(&refreshRate) == DISPLAY_MANAGER_OK) {
        out.refreshRate = static_cast<int>(refreshRate);
    }
    float ratio = 0;
    if (OH_NativeDisplayManager_GetDefaultDisplayVirtualPixelRatio(&ratio) == DISPLAY_MANAGER_OK && ratio > 0) {
        out.scalePercent = static_cast<int>(ratio * 100);
    }
    return true;
}

std::shared_ptr<ScreenShare> ScreenShare::active() {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_current == nullptr || g_current->phase_.load() != Phase::kActive) return nullptr;
    return g_current;
}

void ScreenShare::request() {
    std::shared_ptr<ScreenShare> finished;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_current != nullptr && !g_current->ended()) return;
    finished = std::move(g_current);
    g_current = std::make_shared<ScreenShare>();
    g_current->thread_ = std::thread([share = g_current.get()] { share->run(); });
}

void ScreenShare::end() {
    std::shared_ptr<ScreenShare> share;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        share = std::move(g_current);
        g_current = nullptr;
    }
    if (share == nullptr) return;
    share->finish("共享结束");
}

ScreenShare::~ScreenShare() {
    finish("");
    if (thread_.joinable()) thread_.join();
}

void ScreenShare::finish(const std::string &reason) {
    if (phase_.exchange(Phase::kEnded) != Phase::kEnded && !reason.empty()) log::info(kTag, "屏幕共享：" + reason);
    std::lock_guard<std::mutex> lock(mutex_);
    stopping_.store(true);
    wake_.notify_all();
}

void ScreenShare::onStateChange(OH_AVScreenCapture *, int32_t state, void *user) {
    auto *share = static_cast<ScreenShare *>(user);
    switch (state) {
        case OH_SCREEN_CAPTURE_STATE_STARTED: {
            Phase asking = Phase::kAsking;
            if (share->phase_.compare_exchange_strong(asking, Phase::kActive)) log::info(kTag, "用户允许了共享屏幕");
            break;
        }
        case OH_SCREEN_CAPTURE_STATE_CANCELED:
            share->finish("用户没有允许");
            break;
        case OH_SCREEN_CAPTURE_STATE_STOPPED_BY_USER:
        case OH_SCREEN_CAPTURE_STATE_STOPPED_BY_USER_SWITCHES:
            share->finish("用户在系统里停止了共享");
            break;
        case OH_SCREEN_CAPTURE_STATE_INTERRUPTED_BY_OTHER:
            share->finish("被别的录屏打断");
            break;
        default:
            break;
    }
}

void ScreenShare::onError(OH_AVScreenCapture *, int32_t code, void *user) {
    static_cast<ScreenShare *>(user)->finish("采集出错（" + std::to_string(code) + "）");
}

void ScreenShare::onFrameAvailable(void *user) {
    auto *share = static_cast<ScreenShare *>(user);
    std::lock_guard<std::mutex> lock(share->mutex_);
    share->pendingFrames_++;
    share->wake_.notify_all();
}

bool ScreenShare::startCapture() {
    if (!readScreenGeometry(geometry_)) {
        log::warn(kTag, "读不到屏幕尺寸，无法共享屏幕");
        return false;
    }
    graphics_ = std::make_unique<Graphics>();
    if (!graphics_->create()) {
        log::warn(kTag, "无法创建屏幕采集用的图形环境（EGL " + std::to_string(eglGetError()) + "）");
        return false;
    }
    OH_OnFrameAvailableListener listener{};
    listener.context = this;
    listener.onFrameAvailable = &ScreenShare::onFrameAvailable;
    OH_NativeImage_SetOnFrameAvailableListener(graphics_->image, listener);
    OH_NativeWindow_NativeWindowHandleOpt(graphics_->imageWindow, SET_BUFFER_GEOMETRY, geometry_.width, geometry_.height);

    capture_ = OH_AVScreenCapture_Create();
    if (capture_ == nullptr) return false;
    // 声音的采样率与声道数都为 0：不采集声音，也就不需要麦克风权限。
    OH_AVScreenCaptureConfig config{};
    config.captureMode = OH_CAPTURE_HOME_SCREEN;
    config.dataType = OH_ORIGINAL_STREAM;
    config.videoInfo.videoCapInfo.videoFrameWidth = geometry_.width;
    config.videoInfo.videoCapInfo.videoFrameHeight = geometry_.height;
    config.videoInfo.videoCapInfo.videoSource = OH_VIDEO_SOURCE_SURFACE_RGBA;
    OH_AVScreenCapture_SetMicrophoneEnabled(capture_, false);
    OH_AVScreenCapture_SetStateCallback(
        capture_, [](OH_AVScreenCapture *capture, OH_AVScreenCaptureStateCode state, void *user) { onStateChange(capture, state, user); },
        this);
    OH_AVScreenCapture_SetErrorCallback(capture_, &ScreenShare::onError, this);
    int32_t result = OH_AVScreenCapture_Init(capture_, config);
    if (result == AV_SCREEN_CAPTURE_ERR_OK) {
        result = OH_AVScreenCapture_StartScreenCaptureWithSurface(capture_, graphics_->imageWindow);
    }
    if (result != AV_SCREEN_CAPTURE_ERR_OK) {
        log::warn(kTag, "系统不允许开始屏幕采集（" + std::to_string(result) + "）");
        return false;
    }
    return true;
}

void ScreenShare::stopCapture() {
    if (capture_ == nullptr) return;
    OH_AVScreenCapture_StopScreenCapture(capture_);
    OH_AVScreenCapture_Release(capture_);
    capture_ = nullptr;
}

void ScreenShare::run() {
    {
        std::lock_guard<std::mutex> lock(mutex_);
        threadRunning_ = true;
    }
    if (!startCapture()) finish("没有开始");
    while (!stopping_.load()) {
        int frames = 0;
        bool redraw = false;
        const std::function<bool()> *task = nullptr;
        {
            std::unique_lock<std::mutex> lock(mutex_);
            int64_t waitMicros = kRepeatFrameMicros;
            // 上一帧来得太快没有画：到了目标帧率允许的时刻再画，不能让最后一次变化一直不显示。
            if (dirty_ && graphics_ != nullptr && graphics_->output != EGL_NO_SURFACE) {
                waitMicros = std::max<int64_t>(0, lastDraw_ + frameIntervalMicros_ - clock::nowMicros());
            }
            wake_.wait_for(lock, std::chrono::microseconds(waitMicros), [this] {
                return stopping_.load() || pendingFrames_ > 0 || redrawRequested_ || task_ != nullptr;
            });
            if (stopping_.load()) break;
            frames = std::exchange(pendingFrames_, 0);
            redraw = std::exchange(redrawRequested_, false);
            task = task_;
        }
        if (task != nullptr) {
            const bool result = (*task)();
            std::lock_guard<std::mutex> lock(mutex_);
            taskResult_ = result;
            task_ = nullptr;
            taskDone_.notify_all();
        }
        const int64_t now = clock::nowMicros();
        for (int i = 0; i < frames; ++i) {
            if (OH_NativeImage_UpdateSurfaceImage(graphics_->image) != 0) continue;
            // 采集时间戳与引擎时钟同为单调时钟；差得离谱时改用当前时刻。
            const int64_t stamp = OH_NativeImage_GetTimestamp(graphics_->image) / 1000;
            latestCapture_ = now - stamp >= 0 && now - stamp < 1000000 ? stamp : now;
            hasFrame_ = true;
            dirty_ = true;
            repeats_ = 0;
        }
        followRotation();
        if (!hasFrame_ || graphics_->output == EGL_NO_SURFACE) continue;
        if (dirty_ && now - lastDraw_ >= frameIntervalMicros_ * 8 / 10) {
            draw(latestCapture_);
        } else if (redraw || (!dirty_ && repeats_ < kMaxRepeats && now - lastDraw_ >= kRepeatFrameMicros)) {
            if (!redraw) repeats_++;
            draw(now);
        }
    }
    stopCapture();
    graphics_.reset();
    std::lock_guard<std::mutex> lock(mutex_);
    threadRunning_ = false;
    task_ = nullptr;
    taskResult_ = false;
    taskDone_.notify_all();
}

/** 旋转、折叠屏展开后按新尺寸采集，否则画面会带黑边。 */
void ScreenShare::followRotation() {
    const int64_t now = clock::nowMicros();
    if (now - lastGeometryPoll_ < kGeometryPollMicros || capture_ == nullptr) return;
    lastGeometryPoll_ = now;
    ScreenGeometry current;
    if (!readScreenGeometry(current)) return;
    if (current.width == geometry_.width && current.height == geometry_.height) return;
    geometry_ = current;
    OH_NativeWindow_NativeWindowHandleOpt(graphics_->imageWindow, SET_BUFFER_GEOMETRY, current.width, current.height);
    const int32_t result = OH_AVScreenCapture_ResizeCanvas(capture_, current.width, current.height);
    if (result != AV_SCREEN_CAPTURE_ERR_OK) log::warn(kTag, "屏幕旋转后无法调整采集尺寸（" + std::to_string(result) + "）");
}

void ScreenShare::draw(int64_t captureMicros) {
    dirty_ = false;
    lastDraw_ = clock::nowMicros();
    // 编码器要求时间戳递增：重复画的帧用当前时刻，之后到的新帧可能更早一点。
    lastStamp_ = std::max(captureMicros, lastStamp_ + 1);
    float matrix[16];
    if (OH_NativeImage_GetTransformMatrixV2(graphics_->image, matrix) != 0) return;
    static constexpr GLfloat kQuad[] = {0, 0, 1, 0, 0, 1, 1, 1};
    glViewport(0, 0, graphics_->width, graphics_->height);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_EXTERNAL_OES, graphics_->texture);
    glUniformMatrix4fv(graphics_->transform, 1, GL_FALSE, matrix);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, kQuad);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    OH_NativeWindow_NativeWindowHandleOpt(graphics_->window, SET_UI_TIMESTAMP, static_cast<uint64_t>(lastStamp_) * 1000);
    if (eglSwapBuffers(graphics_->display, graphics_->output) == EGL_TRUE) {
        if (!drew_) log::info(kTag, "屏幕画面已开始送进编码器");
        drew_ = true;
    } else if (!drawFailed_) {
        // 每帧都会失败，只记第一次。
        drawFailed_ = true;
        log::warn(kTag, "屏幕画面送不进编码器（EGL " + std::to_string(eglGetError()) + "）");
    }
}

bool ScreenShare::runOnThread(const std::function<bool()> &task) {
    std::unique_lock<std::mutex> lock(mutex_);
    taskDone_.wait(lock, [this] { return task_ == nullptr; });
    if (!threadRunning_ || stopping_.load()) return false;
    task_ = &task;
    wake_.notify_all();
    taskDone_.wait(lock, [this, &task] { return task_ != &task; });
    return taskResult_;
}

bool ScreenShare::attach(OHNativeWindow *window, int width, int height, int fps) {
    const bool attached = runOnThread([&] {
        frameIntervalMicros_ = 1000000 / std::max(1, fps);
        drew_ = false;
        drawFailed_ = false;
        return graphics_->setOutput(window, width, height);
    });
    if (attached) redraw();
    return attached;
}

void ScreenShare::detach() {
    runOnThread([this] {
        graphics_->releaseOutput();
        return true;
    });
    // 线程正在退出时上面不会执行：等它把图形对象（含编码器窗口的表面）释放完。
    std::unique_lock<std::mutex> lock(mutex_);
    if (stopping_.load()) taskDone_.wait(lock, [this] { return !threadRunning_; });
}

void ScreenShare::redraw() {
    std::lock_guard<std::mutex> lock(mutex_);
    redrawRequested_ = true;
    wake_.notify_all();
}

}  // namespace gorc::video::ohos
