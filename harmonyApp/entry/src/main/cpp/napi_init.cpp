// 向 ArkTS 注册 Compose 初始化与应用入口：
// MainArkUIViewController(filesDir, cacheDir, bridge) 把应用目录与平台能力桥（ets/interop/PlatformBridge.ets）交给 Kotlin，
// 返回承载共享界面的控制器。
// 原生引擎（屏幕采集、编解码、XComponent 渲染）接入后在此注册对应的 NAPI 接口（docs/02-architecture.md §3.3）。
#include "libkn_api.h"
#include "napi/native_api.h"
#include "hilog/log.h"

#include <string>

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0000
#define LOG_TAG "GoRC"

namespace {

constexpr size_t kControllerArgumentCount = 3;
constexpr size_t kDirectoryArgumentCount = 2;

// 读取非空 UTF-8 字符串参数；类型不符或读取失败时返回 false。
bool ReadString(napi_env env, napi_value value, std::string &out) {
    napi_valuetype type = napi_undefined;
    if (napi_typeof(env, value, &type) != napi_ok || type != napi_string) {
        return false;
    }
    size_t length = 0;
    if (napi_get_value_string_utf8(env, value, nullptr, 0, &length) != napi_ok) {
        return false;
    }
    out.resize(length + 1);
    size_t copied = 0;
    if (napi_get_value_string_utf8(env, value, &out[0], out.size(), &copied) != napi_ok) {
        return false;
    }
    out.resize(copied);
    return !out.empty();
}

// ArkTS 调用 MainArkUIViewController(filesDir, cacheDir, bridge)，返回交给 Compose 组件的控制器。
napi_value CreateMainController(napi_env env, napi_callback_info info) {
    size_t argc = kControllerArgumentCount;
    napi_value args[kControllerArgumentCount] = {nullptr};
    if (napi_get_cb_info(env, info, &argc, args, nullptr, nullptr) != napi_ok || argc != kControllerArgumentCount) {
        napi_throw_type_error(env, nullptr, "MainArkUIViewController 需要 filesDir、cacheDir 和 bridge 三个参数");
        return nullptr;
    }
    napi_valuetype bridgeType = napi_undefined;
    if (napi_typeof(env, args[kDirectoryArgumentCount], &bridgeType) != napi_ok || bridgeType != napi_object) {
        napi_throw_type_error(env, nullptr, "bridge 参数必须是 PlatformBridge 对象");
        return nullptr;
    }
    std::string directories[kDirectoryArgumentCount];
    for (size_t i = 0; i < kDirectoryArgumentCount; ++i) {
        if (!ReadString(env, args[i], directories[i])) {
            napi_throw_type_error(env, nullptr, "应用目录参数必须是非空字符串");
            return nullptr;
        }
    }
    OH_LOG_INFO(LOG_APP, "create main controller");
    return reinterpret_cast<napi_value>(
        MainArkUIViewController(env, directories[0].c_str(), directories[1].c_str(), args[kDirectoryArgumentCount]));
}

}  // namespace

EXTERN_C_START
static napi_value Init(napi_env env, napi_value exports) {
    androidx_compose_ui_arkui_init(env, exports);
    napi_property_descriptor desc[] = {
        {"MainArkUIViewController", nullptr, CreateMainController, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
    return exports;
}
EXTERN_C_END

static napi_module entryModule = {
    .nm_version = 1,
    .nm_flags = 0,
    .nm_filename = nullptr,
    .nm_register_func = Init,
    .nm_modname = "entry",
    .nm_priv = nullptr,
    .reserved = {nullptr},
};

extern "C" __attribute__((constructor)) void RegisterEntryModule(void) {
    napi_module_register(&entryModule);
}
