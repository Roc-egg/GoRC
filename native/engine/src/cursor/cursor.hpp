// 光标分离（docs/04 §7）：被控端读取系统光标的位置与形状，主控端在本地绘制（engine.h 的 gorc_cursor_*）。
//
// 形状对象的格式见 docs/03 §9.4：u16 width, height, hotX, hotY（小端）+ RGBA8 预乘像素，按行从上到下。
// 编号 shapeId 为对象 SHA-256 的前 4 字节（小端），0 保留表示“还没有形状”。平台实现（platform/<平台>/cursor_*）
// 只负责把系统光标转成预乘 RGBA 交给 makeShape，再放进 shapeCache；位置在 cursorState 里同步读取。
#pragma once

#include <cstddef>
#include <cstdint>
#include <deque>
#include <mutex>
#include <vector>

#include "gorc/engine.h"

namespace gorc::cursor {

constexpr int kMaxSide = GORC_CURSOR_MAX_SIZE;
constexpr size_t kHeaderLength = GORC_CURSOR_SHAPE_HEADER_LENGTH;
constexpr int kCoordinateMax = 65535;

struct Shape {
    uint32_t id = 0;
    std::vector<uint8_t> object;
};

/**
 * 由预乘 RGBA 像素（width × height，紧密排列、按行从上到下）组成形状对象并计算编号。
 * 宽高不在 1–256 内返回 false；热点超出图像时收进图像内。
 */
bool makeShape(int width, int height, int hotX, int hotY, const uint8_t *rgba, Shape &out);

/** 像素偏移 → 归一化坐标（与输入注入的 x × (宽 − 1) / 65535 互逆），超出范围时取边缘。 */
int normalize(double offset, double extent);

/**
 * 最近的几个形状。主控端看到新编号后才来取，形状变化很快（忙碌动画）时稍早的那个也还能取到。线程安全。
 */
class ShapeCache {
public:
    /** 放入（已存在的编号只移到最新）并返回编号。 */
    uint32_t put(Shape &&shape);
    /** 复制编号为 id 的对象：不存在返回 GORC_ERR_NOT_FOUND，capacity 不够返回 GORC_ERR_BUFFER_TOO_SMALL（length 仍给出所需长度）。 */
    int copy(uint32_t id, uint8_t *out, size_t capacity, size_t &length);

private:
    static constexpr size_t kCapacity = 8;
    std::mutex mutex_;
    std::deque<Shape> shapes_;
};

ShapeCache &shapeCache();

/** 平台实现：读取光标位置，并在需要时更新形状（放进 shapeCache）。 */
int cursorState(int64_t displayId, gorc_cursor_state &out);

}  // namespace gorc::cursor
