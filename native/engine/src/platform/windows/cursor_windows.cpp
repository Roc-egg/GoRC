// Windows 光标（docs/04 §7 光标分离）：
// - 位置与是否显示：GetCursorInfo（进程按显示器感知 DPI，坐标与 findMonitor 的显示器区域同为物理像素），按显示器区域归一化；
// - 形状：HCURSOR 变化时用 GetIconInfo + GetDIBits 转成预乘 RGBA。带 alpha 的彩色光标直接用 alpha；没有 alpha 的用 AND 掩码；
//   单色光标按 AND/XOR 掩码转换，“反色”像素（文本光标常用）画成黑色并在外圈描白边，深浅背景上都看得见。
// 安全桌面（UAC、锁屏）上读不到光标时按不可见处理。同一个句柄的动画光标（忙碌）只取第一帧。
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <cstdint>
#include <mutex>
#include <vector>

#include "cursor/cursor.hpp"
#include "platform/windows/display_windows.hpp"

namespace gorc::cursor {
namespace {

std::mutex stateMutex;
HCURSOR lastCursor = nullptr;  // stateMutex 保护
uint32_t lastShape = 0;        // stateMutex 保护

/** 以 32 位、自上而下读出位图（单色位图按颜色表转成 0x000000 / 0xFFFFFF）。 */
bool readBitmap(HDC dc, HBITMAP bitmap, int width, int rows, std::vector<uint32_t> &out) {
    BITMAPINFO info{};
    info.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    info.bmiHeader.biWidth = width;
    info.bmiHeader.biHeight = -rows;
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    info.bmiHeader.biCompression = BI_RGB;
    out.assign(static_cast<size_t>(width) * static_cast<size_t>(rows), 0);
    return GetDIBits(dc, bitmap, 0, static_cast<UINT>(rows), out.data(), &info, DIB_RGB_COLORS) == rows;
}

void putPixel(std::vector<uint8_t> &rgba, size_t index, uint32_t red, uint32_t green, uint32_t blue, uint32_t alpha) {
    // 预乘 alpha（docs/03 §9.4）。
    rgba[index * 4] = static_cast<uint8_t>(red * alpha / 255);
    rgba[index * 4 + 1] = static_cast<uint8_t>(green * alpha / 255);
    rgba[index * 4 + 2] = static_cast<uint8_t>(blue * alpha / 255);
    rgba[index * 4 + 3] = static_cast<uint8_t>(alpha);
}

void convertColor(const std::vector<uint32_t> &color, const std::vector<uint32_t> &mask, std::vector<uint8_t> &rgba) {
    bool hasAlpha = false;
    for (uint32_t pixel : color) {
        if ((pixel >> 24) != 0) {
            hasAlpha = true;
            break;
        }
    }
    for (size_t i = 0; i < color.size(); ++i) {
        const uint32_t pixel = color[i];
        uint32_t alpha = pixel >> 24;
        if (!hasAlpha) {
            // 没有 alpha 的彩色光标：AND 掩码为 1 的像素透明（掩码为 1 且颜色非 0 的“异或”像素少见，按不透明画出）。
            const bool transparent = (mask[i] & 0xFFFFFF) != 0;
            alpha = transparent && (pixel & 0xFFFFFF) == 0 ? 0 : 255;
        }
        putPixel(rgba, i, (pixel >> 16) & 0xFF, (pixel >> 8) & 0xFF, pixel & 0xFF, alpha);
    }
}

void convertMonochrome(const std::vector<uint32_t> &mask, int width, int height, std::vector<uint8_t> &rgba) {
    const size_t count = static_cast<size_t>(width) * static_cast<size_t>(height);
    std::vector<uint8_t> inverted(count, 0);
    for (size_t i = 0; i < count; ++i) {
        const bool andBit = (mask[i] & 0xFFFFFF) != 0;
        const bool xorBit = (mask[count + i] & 0xFFFFFF) != 0;
        if (!andBit) {
            const uint32_t value = xorBit ? 255 : 0;
            putPixel(rgba, i, value, value, value, 255);
        } else if (xorBit) {
            inverted[i] = 1;
            putPixel(rgba, i, 0, 0, 0, 255);
        }
    }
    // 反色像素外圈的透明像素描成白色。
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const size_t i = static_cast<size_t>(y) * static_cast<size_t>(width) + static_cast<size_t>(x);
            if (rgba[i * 4 + 3] != 0) continue;
            const bool nearInverted = (x > 0 && inverted[i - 1]) || (x + 1 < width && inverted[i + 1]) ||
                                      (y > 0 && inverted[i - static_cast<size_t>(width)]) ||
                                      (y + 1 < height && inverted[i + static_cast<size_t>(width)]);
            if (nearInverted) putPixel(rgba, i, 255, 255, 255, 255);
        }
    }
}

bool convert(HCURSOR cursor, Shape &out) {
    ICONINFO icon{};
    if (!GetIconInfo(cursor, &icon)) return false;
    struct Owned {
        HBITMAP mask;
        HBITMAP color;
        ~Owned() {
            if (mask != nullptr) DeleteObject(mask);
            if (color != nullptr) DeleteObject(color);
        }
    } owned{icon.hbmMask, icon.hbmColor};
    if (icon.hbmMask == nullptr) return false;
    BITMAP measured{};
    if (GetObject(icon.hbmColor != nullptr ? icon.hbmColor : icon.hbmMask, sizeof(measured), &measured) == 0) return false;
    const int width = measured.bmWidth;
    // 单色光标的掩码位图上半是 AND、下半是 XOR，高度是光标的两倍。
    const int height = icon.hbmColor != nullptr ? measured.bmHeight : measured.bmHeight / 2;
    if (width < 1 || height < 1 || width > kMaxSide || height > kMaxSide) return false;

    HDC dc = GetDC(nullptr);
    if (dc == nullptr) return false;
    std::vector<uint32_t> mask;
    std::vector<uint32_t> color;
    bool ok = readBitmap(dc, icon.hbmMask, width, icon.hbmColor != nullptr ? height : height * 2, mask);
    if (ok && icon.hbmColor != nullptr) ok = readBitmap(dc, icon.hbmColor, width, height, color);
    ReleaseDC(nullptr, dc);
    if (!ok) return false;

    std::vector<uint8_t> rgba(static_cast<size_t>(width) * static_cast<size_t>(height) * 4, 0);
    if (icon.hbmColor != nullptr) {
        convertColor(color, mask, rgba);
    } else {
        convertMonochrome(mask, width, height, rgba);
    }
    return makeShape(width, height, static_cast<int>(icon.xHotspot), static_cast<int>(icon.yHotspot), rgba.data(), out);
}

}  // namespace

int cursorState(int64_t displayId, gorc_cursor_state &out) {
    RECT rect{};
    if (!gorc::win::findMonitor(displayId, rect)) return GORC_ERR_NOT_FOUND;
    std::lock_guard<std::mutex> lock(stateMutex);
    CURSORINFO info{};
    info.cbSize = sizeof(info);
    if (!GetCursorInfo(&info)) {
        out.visible = 0;
        out.x = 0;
        out.y = 0;
        out.shape_id = lastShape;
        return GORC_OK;
    }
    const bool showing = (info.flags & CURSOR_SHOWING) != 0 && info.hCursor != nullptr;
    out.visible = showing && PtInRect(&rect, info.ptScreenPos) ? 1 : 0;
    out.x = normalize(static_cast<double>(info.ptScreenPos.x - rect.left), static_cast<double>(rect.right - rect.left));
    out.y = normalize(static_cast<double>(info.ptScreenPos.y - rect.top), static_cast<double>(rect.bottom - rect.top));
    if (showing && info.hCursor != lastCursor) {
        // 转换失败（句柄刚被销毁等）也记下句柄，不在每次读取时重试；下次光标换了再转。
        lastCursor = info.hCursor;
        Shape shape;
        if (convert(info.hCursor, shape)) lastShape = shapeCache().put(std::move(shape));
    }
    out.shape_id = lastShape;
    return GORC_OK;
}

}  // namespace gorc::cursor
