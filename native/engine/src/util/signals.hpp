#pragma once

namespace gorc::util {

/**
 * 进程对 SIGPIPE 仍是默认处理（终止进程）时改为忽略，只执行一次；宿主已安装处理函数时不改动。
 *
 * 原因：macOS/iOS 的 getaddrinfo 内部（si_destination_compare）会在未连接的套接字上 send，
 * libjuice 解析地址时偶发收到 SIGPIPE，默认处理会直接杀掉进程；这段代码在系统库里，无法用 SO_NOSIGPIPE 规避。
 * JVM 与 Android 运行时本来就忽略 SIGPIPE，iOS 与鸿蒙应用则不会，所以由引擎兜底。
 */
void ignoreSigpipeIfDefault();

}  // namespace gorc::util
