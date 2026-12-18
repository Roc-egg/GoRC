// macOS 光标（docs/04 §7 光标分离）：
// - 位置：CGEventCreate(NULL) 的位置（全局坐标，点；任意线程可读，不需要“辅助功能”授权），按显示器的边界归一化；
// - 形状：NSCursor.currentSystemCursor（系统当前光标，不论哪个程序设置的）。它属于 AppKit，放到主线程上读，
//   按光标所在显示器的像素密度（Retina 为 2 倍）画成预乘 RGBA；每秒最多读 20 次，图像没变时不重算编号。
// 主线程没有运行循环（ctest）时形状一直取不到，编号保持 0，位置照常可读。
#import <AppKit/AppKit.h>
#import <CoreGraphics/CoreGraphics.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <ctime>
#include <vector>

#include "cursor/cursor.hpp"

namespace gorc::cursor {
namespace {

/** 两次读取系统光标形状的最小间隔：形状变化（指针 → 文本光标）晚 50 ms 到达对方，感觉不到。 */
constexpr uint64_t kShapeRefreshNanos = 50ull * 1000 * 1000;

std::atomic<uint32_t> currentShape{0};
std::atomic<bool> refreshPending{false};
std::atomic<uint64_t> lastRefreshNanos{0};

/** 上一次画出的图像（只在主线程上读写）：没变时直接沿用编号，不重算 SHA-256。 */
struct LastImage {
    int width = 0;
    int height = 0;
    int hotX = 0;
    int hotY = 0;
    std::vector<uint8_t> pixels;
    uint32_t id = 0;
};

LastImage &lastImage() {
    static LastImage value;
    return value;
}

uint64_t nowNanos() { return clock_gettime_nsec_np(CLOCK_UPTIME_RAW); }

bool isActive(CGDirectDisplayID display) {
    uint32_t count = 0;
    if (CGGetActiveDisplayList(0, nullptr, &count) != kCGErrorSuccess) return false;
    std::vector<CGDirectDisplayID> ids(count);
    if (count > 0 && CGGetActiveDisplayList(count, ids.data(), &count) != kCGErrorSuccess) return false;
    return std::find(ids.begin(), ids.begin() + count, display) != ids.begin() + count;
}

/** 在主线程上调用：读系统光标，按 display 的像素密度画成预乘 RGBA 并更新编号。 */
void refreshShape(CGDirectDisplayID display) {
    @autoreleasepool {
        NSCursor *cursor = [NSCursor currentSystemCursor];
        NSImage *image = cursor.image;
        if (cursor == nil || image == nil) return;
        const NSSize size = image.size;
        if (size.width <= 0 || size.height <= 0) return;
        double scale = 1;
        const CGRect bounds = CGDisplayBounds(display);
        if (CGDisplayModeRef mode = CGDisplayCopyDisplayMode(display)) {
            if (bounds.size.width > 0) scale = static_cast<double>(CGDisplayModeGetPixelWidth(mode)) / bounds.size.width;
            CGDisplayModeRelease(mode);
        }
        // 放大了的光标（辅助功能里调大）可能超过 256 像素：整体缩小到上限之内。
        scale = std::min({std::clamp(scale, 1.0, 4.0), kMaxSide / size.width, kMaxSide / size.height});
        const int width = std::clamp(static_cast<int>(std::lround(size.width * scale)), 1, kMaxSide);
        const int height = std::clamp(static_cast<int>(std::lround(size.height * scale)), 1, kMaxSide);

        std::vector<uint8_t> pixels(static_cast<size_t>(width) * static_cast<size_t>(height) * 4, 0);
        CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
        // 字节顺序 R、G、B、A，预乘 alpha；位图第一行是图像的最上一行。
        CGContextRef context =
            CGBitmapContextCreate(pixels.data(), static_cast<size_t>(width), static_cast<size_t>(height), 8,
                                  static_cast<size_t>(width) * 4, space,
                                  static_cast<uint32_t>(kCGImageAlphaPremultipliedLast) | kCGBitmapByteOrder32Big);
        CGColorSpaceRelease(space);
        if (context == nullptr) return;
        NSGraphicsContext *graphics = [NSGraphicsContext graphicsContextWithCGContext:context flipped:NO];
        [NSGraphicsContext saveGraphicsState];
        NSGraphicsContext.currentContext = graphics;
        // 目标是 width × height 像素：NSImage 会挑最合适的表示（Retina 用 2 倍图），不会把 1 倍图放大得发虚。
        [image drawInRect:NSMakeRect(0, 0, width, height)
                 fromRect:NSZeroRect
                operation:NSCompositingOperationCopy
                 fraction:1.0];
        [NSGraphicsContext restoreGraphicsState];
        CGContextRelease(context);

        // hotSpot 以图像左上角为原点、单位为点。
        const NSPoint hot = cursor.hotSpot;
        const int hotX = static_cast<int>(std::lround(hot.x * width / size.width));
        const int hotY = static_cast<int>(std::lround(hot.y * height / size.height));
        LastImage &last = lastImage();
        if (last.id != 0 && last.width == width && last.height == height && last.hotX == hotX && last.hotY == hotY &&
            last.pixels == pixels) {
            currentShape.store(last.id);
            return;
        }
        Shape shape;
        if (!makeShape(width, height, hotX, hotY, pixels.data(), shape)) return;
        last.width = width;
        last.height = height;
        last.hotX = hotX;
        last.hotY = hotY;
        last.pixels = std::move(pixels);
        last.id = shapeCache().put(std::move(shape));
        currentShape.store(last.id);
    }
}

/** 距上次读取够久且没有在途的读取时，投递一次主线程读取；主线程不运行时不会堆积。 */
void scheduleShapeRefresh(CGDirectDisplayID display) {
    const uint64_t now = nowNanos();
    if (now - lastRefreshNanos.load() < kShapeRefreshNanos) return;
    if (refreshPending.exchange(true)) return;
    lastRefreshNanos.store(now);
    dispatch_async(dispatch_get_main_queue(), ^{
      refreshShape(display);
      refreshPending.store(false);
    });
}

}  // namespace

int cursorState(int64_t displayId, gorc_cursor_state &out) {
    const CGDirectDisplayID display = displayId == 0 ? CGMainDisplayID() : static_cast<CGDirectDisplayID>(displayId);
    if (displayId != 0 && !isActive(display)) return GORC_ERR_NOT_FOUND;
    const CGRect bounds = CGDisplayBounds(display);
    if (CGRectIsEmpty(bounds)) return GORC_ERR_NOT_FOUND;
    CGEventRef event = CGEventCreate(nullptr);
    if (event == nullptr) return GORC_ERR_INTERNAL;
    const CGPoint location = CGEventGetLocation(event);
    CFRelease(event);
    out.visible = CGRectContainsPoint(bounds, location) ? 1 : 0;
    out.x = normalize(location.x - bounds.origin.x, bounds.size.width);
    out.y = normalize(location.y - bounds.origin.y, bounds.size.height);
    scheduleShapeRefresh(display);
    out.shape_id = currentShape.load();
    return GORC_OK;
}

}  // namespace gorc::cursor
