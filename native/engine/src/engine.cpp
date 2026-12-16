// 引擎入口：目前只实现版本查询，供各平台绑定层验证加载与符号导出是否正常。
#include "gorc/engine.h"

#ifndef GORC_ENGINE_VERSION_STRING
#error "GORC_ENGINE_VERSION_STRING 由 CMake 注入"
#endif

extern "C" {

GORC_API int gorc_engine_api_version(void) { return GORC_ENGINE_API_VERSION; }

GORC_API const char *gorc_engine_version(void) { return GORC_ENGINE_VERSION_STRING; }

}  // extern "C"
