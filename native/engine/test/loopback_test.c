/* 经公开 C API 跑一次数据通道回环（Spike S1），同时检查日志回调收到的内容已经脱敏。 */
#include <stdio.h>
#include <string.h>

#include "gorc/engine.h"

static int logCount = 0;
static int unredacted = 0;

/* 粗略检查：出现形如 "192.168.1." 的三段数字前缀，说明第三段没有被打码。 */
static int hasThreeOctets(const char *message) {
    int dots = 0, digits = 0;
    for (const char *p = message; *p; ++p) {
        if (*p >= '0' && *p <= '9') {
            ++digits;
        } else if (*p == '.' && digits > 0) {
            if (++dots == 3) return 1;
            digits = 0;
        } else {
            dots = 0;
            digits = 0;
        }
    }
    return 0;
}

static void onLog(int level, const char *tag, const char *message, void *user) {
    (void)level;
    (void)tag;
    (void)user;
    ++logCount;
    if (hasThreeOctets(message)) {
        fprintf(stderr, "日志里有未打码的地址：%s\n", message);
        ++unredacted;
    }
}

int main(void) {
    if (gorc_engine_api_version() != GORC_ENGINE_API_VERSION) {
        fprintf(stderr, "API 版本不一致\n");
        return 1;
    }
    gorc_set_log_callback(onLog, NULL, GORC_LOG_DEBUG);
    int elapsed = -1;
    const int result = gorc_diag_datachannel_loopback(15000, &elapsed);
    gorc_set_log_callback(NULL, NULL, GORC_LOG_INFO);
    if (result != GORC_OK) {
        fprintf(stderr, "数据通道回环失败：%d\n", result);
        return 1;
    }
    if (logCount == 0 || unredacted > 0) {
        fprintf(stderr, "日志回调异常：共 %d 条，未脱敏 %d 条\n", logCount, unredacted);
        return 1;
    }
    printf("loopback_test：通过，耗时 %d ms，日志 %d 条\n", elapsed, logCount);
    return 0;
}
