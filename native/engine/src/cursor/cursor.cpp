// 光标形状对象与缓存（cursor.hpp），以及 C API 入口 gorc_cursor_*。平台无关。
#include "cursor/cursor.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <exception>
#include <string>

#include "util/log.hpp"

namespace gorc::cursor {
namespace {

constexpr const char *kTag = "cursor";

void putU16(std::vector<uint8_t> &out, size_t offset, int value) {
    out[offset] = static_cast<uint8_t>(value & 0xFF);
    out[offset + 1] = static_cast<uint8_t>((value >> 8) & 0xFF);
}

}  // namespace

bool makeShape(int width, int height, int hotX, int hotY, const uint8_t *rgba, Shape &out) {
    if (width < 1 || height < 1 || width > kMaxSide || height > kMaxSide || rgba == nullptr) return false;
    const size_t pixels = static_cast<size_t>(width) * static_cast<size_t>(height) * 4;
    std::vector<uint8_t> object(kHeaderLength + pixels);
    putU16(object, 0, width);
    putU16(object, 2, height);
    putU16(object, 4, std::clamp(hotX, 0, width - 1));
    putU16(object, 6, std::clamp(hotY, 0, height - 1));
    std::memcpy(object.data() + kHeaderLength, rgba, pixels);
    uint8_t digest[GORC_SHA256_LENGTH];
    if (gorc_sha256(object.data(), object.size(), digest) != GORC_OK) return false;
    uint32_t id = static_cast<uint32_t>(digest[0]) | (static_cast<uint32_t>(digest[1]) << 8) |
                  (static_cast<uint32_t>(digest[2]) << 16) | (static_cast<uint32_t>(digest[3]) << 24);
    // 0 表示“还没有形状”；碰上的概率是四十亿分之一，换成 1 即可（主控端只把编号当缓存键）。
    if (id == 0) id = 1;
    out.id = id;
    out.object = std::move(object);
    return true;
}

int normalize(double offset, double extent) {
    if (extent <= 1) return 0;
    const double value = std::round(offset * kCoordinateMax / (extent - 1));
    return static_cast<int>(std::clamp(value, 0.0, static_cast<double>(kCoordinateMax)));
}

uint32_t ShapeCache::put(Shape &&shape) {
    const uint32_t id = shape.id;
    std::lock_guard<std::mutex> lock(mutex_);
    auto existing = std::find_if(shapes_.begin(), shapes_.end(), [&](const Shape &s) { return s.id == id; });
    if (existing != shapes_.end()) shapes_.erase(existing);
    shapes_.push_back(std::move(shape));
    while (shapes_.size() > kCapacity) shapes_.pop_front();
    return id;
}

int ShapeCache::copy(uint32_t id, uint8_t *out, size_t capacity, size_t &length) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto found = std::find_if(shapes_.begin(), shapes_.end(), [&](const Shape &s) { return s.id == id; });
    if (found == shapes_.end()) return GORC_ERR_NOT_FOUND;
    length = found->object.size();
    if (out == nullptr || capacity < length) return GORC_ERR_BUFFER_TOO_SMALL;
    std::memcpy(out, found->object.data(), length);
    return GORC_OK;
}

ShapeCache &shapeCache() {
    static ShapeCache cache;
    return cache;
}

template <typename Body>
int guarded(const char *operation, Body body) {
    try {
        return body();
    } catch (const std::exception &error) {
        log::error(kTag, std::string(operation) + " 异常：" + error.what());
    } catch (...) {
        log::error(kTag, std::string(operation) + " 未知异常");
    }
    return GORC_ERR_INTERNAL;
}

}  // namespace gorc::cursor

extern "C" {

GORC_API int gorc_cursor_get_state(int64_t display_id, gorc_cursor_state *out) {
    if (out == nullptr || display_id < 0) return GORC_ERR_INVALID_ARGUMENT;
    return gorc::cursor::guarded("读取光标", [&] {
        gorc_cursor_state state{};
        const int result = gorc::cursor::cursorState(display_id, state);
        if (result == GORC_OK) *out = state;
        return result;
    });
}

GORC_API int gorc_cursor_copy_shape(uint32_t shape_id, uint8_t *out, size_t capacity, size_t *length) {
    if (length == nullptr || (out == nullptr && capacity > 0)) return GORC_ERR_INVALID_ARGUMENT;
    return gorc::cursor::guarded("复制光标形状", [&] {
        size_t needed = 0;
        const int result = gorc::cursor::shapeCache().copy(shape_id, out, capacity, needed);
        if (result == GORC_OK || result == GORC_ERR_BUFFER_TOO_SMALL) *length = needed;
        return result;
    });
}

}  // extern "C"
