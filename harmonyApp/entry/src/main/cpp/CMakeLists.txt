# 把共享 Kotlin/Compose 产物 libkn.so 接到 ArkTS：编译 napi_init.cpp 为 libentry.so，并链接 Compose 的 Skia 桥。
cmake_minimum_required(VERSION 3.5.0)
project(harmonyApp)

set(NATIVERENDER_ROOT_PATH ${CMAKE_CURRENT_SOURCE_DIR})
set(MODULE_ROOT_PATH ${CMAKE_CURRENT_SOURCE_DIR}/../../..)

if(DEFINED PACKAGE_FIND_FILE)
    include(${PACKAGE_FIND_FILE})
endif()

# libkn.so 与 libkn_api.h 由 Gradle 任务 :shared:publish{Debug,Release}BinariesToHarmonyApp 复制进来，二者须出自同一次链接。
set(LIBKN_ABI_DIR "arm64-v8a")
set(LIBKN_PATH ${MODULE_ROOT_PATH}/libs/${LIBKN_ABI_DIR}/libkn.so)
if(NOT EXISTS ${LIBKN_PATH})
    message(FATAL_ERROR "缺少 ${LIBKN_PATH}，请先在仓库根目录执行 ./gradlew -Pgorc.ohos=true :shared:publishDebugBinariesToHarmonyApp")
endif()

include_directories(${NATIVERENDER_ROOT_PATH}
                    ${NATIVERENDER_ROOT_PATH}/include/${LIBKN_ABI_DIR})

set(COMPOSE_MODULE_PATH ${MODULE_ROOT_PATH}/oh_modules/@cpf-kmp-cmp/compose)
list(APPEND CMAKE_PREFIX_PATH ${COMPOSE_MODULE_PATH})
find_package(compose REQUIRED CONFIG)

add_library(entry SHARED napi_init.cpp)

target_link_libraries(entry PUBLIC libace_napi.z.so)
target_link_libraries(entry PUBLIC libhilog_ndk.z.so)
# libkn.so 中 Compose 的资源读取会调用 OH_ResourceManager_* 接口，但没有声明对这两个系统库的依赖，
# 须由 libentry.so 先把它们装进进程，否则启动即在资源读取处崩溃。
target_link_libraries(entry PUBLIC librawfile.z.so)
target_link_libraries(entry PUBLIC libohresmgr.so)
target_link_libraries(entry PUBLIC ${LIBKN_PATH})
# Skia 自渲染需要 Compose 的 skikobridge，须链接在 libkn.so 之后。
target_link_libraries(entry PUBLIC compose::skikobridge)
target_link_libraries(entry PUBLIC libc++_shared.so)
