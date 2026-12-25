// 鸿蒙的一次屏幕共享（ADR-031）：系统的 AVScreenCapture 把屏幕画进引擎的 OH_NativeImage，这里再用 GPU 缩放后画进编码器的
// 输入窗口。
//
// 为什么不让系统直接画进编码器：每次开始采集系统都会弹出授权窗口，而编码器在画质调整、旋转、断线重连时都要重建。把采集与
// 编码器分开后，一次授权能用到会话结束；画面静止时也能随时把最后一帧再画一次，关键帧请求不用等屏幕变化。
#pragma once

#include <native_window/external_window.h>

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

struct OH_AVScreenCapture;
struct OH_NativeImage;

namespace gorc::video::ohos {

struct ScreenGeometry {
    int width = 0;
    int height = 0;
    int refreshRate = 0;
    int scalePercent = 100;
};

/** 默认屏幕按当前方向的像素尺寸；读不到时返回 false。 */
bool readScreenGeometry(ScreenGeometry &out);

class ScreenShare {
public:
    /** 当前的共享；没有、用户没有允许或已经停止时为 nullptr。 */
    static std::shared_ptr<ScreenShare> active();
    /** 没有正在进行（含等待用户答复）的共享时开始一次：系统弹出授权窗口，结果稍后由 [active] 得知。 */
    static void request();
    /** 结束共享并收回系统的采集；没有共享时什么也不做。 */
    static void end();

    ScreenShare() = default;
    ~ScreenShare();
    ScreenShare(const ScreenShare &) = delete;
    ScreenShare &operator=(const ScreenShare &) = delete;

    /** 把画面画进 [window]（width × height，编码器的输入）；返回时已切换完成，失败返回 false。 */
    bool attach(OHNativeWindow *window, int width, int height, int fps);
    /** 不再画进编码器；返回后不会再碰它的窗口，可以销毁编码器。 */
    void detach();
    /** 把最后一帧再画一次（关键帧请求、刚接上编码器）。 */
    void redraw();

    bool ended() const { return phase_.load() == Phase::kEnded; }

private:
    enum class Phase { kAsking, kActive, kEnded };
    struct Graphics;

    void run();
    bool startCapture();
    void stopCapture();
    /** 在图形线程上执行并等它做完；线程已经退出时返回 false。 */
    bool runOnThread(const std::function<bool()> &task);
    void followRotation();
    void draw(int64_t captureMicros);

    static void onStateChange(OH_AVScreenCapture *capture, int32_t state, void *user);
    static void onError(OH_AVScreenCapture *capture, int32_t code, void *user);
    static void onFrameAvailable(void *user);
    void finish(const std::string &reason);

    std::atomic<Phase> phase_{Phase::kAsking};
    std::atomic<bool> stopping_{false};
    std::thread thread_;

    std::mutex mutex_;
    std::condition_variable wake_;
    std::condition_variable taskDone_;
    const std::function<bool()> *task_ = nullptr;
    bool taskResult_ = false;
    int pendingFrames_ = 0;
    bool redrawRequested_ = false;
    bool threadRunning_ = false;

    // 以下只在图形线程上访问。
    std::unique_ptr<Graphics> graphics_;
    OH_AVScreenCapture *capture_ = nullptr;
    ScreenGeometry geometry_;
    int64_t lastGeometryPoll_ = 0;
    int64_t frameIntervalMicros_ = 0;
    int64_t lastDraw_ = 0;
    int64_t lastStamp_ = 0;
    int64_t latestCapture_ = 0;
    bool hasFrame_ = false;
    bool dirty_ = false;
    bool drew_ = false;        // 接上当前编码器后已经画进过一帧
    bool drawFailed_ = false;  // 接上当前编码器后已经报过失败
    int repeats_ = 0;
};

}  // namespace gorc::video::ohos
