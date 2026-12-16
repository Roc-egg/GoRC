// 日志地址脱敏的单元测试（docs/05 §6）：既要打码真实地址，也不能把 C++ 名字、时间、版本号改坏。
#include <cstdio>
#include <string>

#include "util/log.hpp"

namespace {

int failures = 0;

void expectRedacted(const std::string &input, const std::string &expected) {
    const std::string actual = gorc::log::redactAddresses(input);
    if (actual != expected) {
        std::fprintf(stderr, "脱敏结果不符\n  输入：%s\n  期望：%s\n  实际：%s\n", input.c_str(), expected.c_str(),
                     actual.c_str());
        ++failures;
    }
}

}  // namespace

int main() {
    // 真实地址
    expectRedacted("from 192.168.1.23 port 5000", "from 192.168.x.x port 5000");
    expectRedacted("addr=10.0.0.1:54321", "addr=10.0.x.x:54321");
    expectRedacted("ip:172.16.5.4.", "ip:172.16.x.x.");
    expectRedacted("a=candidate:1 1 UDP 2122317823 192.168.1.5 54321 typ host",
                   "a=candidate:1 1 UDP 2122317823 192.168.x.x 54321 typ host");
    expectRedacted("peer 2001:db8:85a3::8a2e:370:7334 ok", "peer 2001:db8:x:x ok");
    expectRedacted("[fe80::1]:5000", "[fe80:x:x]:5000");
    expectRedacted("loopback ::1", "loopback ::x");
    expectRedacted("mapped ::ffff:192.168.1.2", "mapped ::x");
    expectRedacted("full 2001:0db8:0000:0000:0000:ff00:0042:8329", "full 2001:0db8:x:x");

    // 不是地址，必须原样保留
    expectRedacted("rtc::impl::PeerConnection::changeState@1389: Changed state to connected",
                   "rtc::impl::PeerConnection::changeState@1389: Changed state to connected");
    expectRedacted("at 12:34:56 version 0.25.0", "at 12:34:56 version 0.25.0");
    expectRedacted("fingerprint AB:CD:EF:01:23:45:67:89:AB:CD", "fingerprint AB:CD:EF:01:23:45:67:89:AB:CD");
    expectRedacted("value 999.1.1.1 is not an address", "value 999.1.1.1 is not an address");
    expectRedacted("数据通道回环成功，耗时 9 ms", "数据通道回环成功，耗时 9 ms");

    if (failures == 0) std::printf("redact_test：全部通过\n");
    return failures == 0 ? 0 : 1;
}
