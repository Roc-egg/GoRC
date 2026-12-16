/* 平台安全存储往返测试（macOS 钥匙串；其他主机平台按“不支持”跳过）。系统存储不可用（如 CI 上钥匙串被锁）时跳过。 */
#include <stdio.h>
#include <string.h>

#include "gorc/engine.h"

#define SKIP 77

static int check(int condition, const char *message) {
    if (!condition) fprintf(stderr, "安全存储测试失败：%s\n", message);
    return condition;
}

int main(int argc, char **argv) {
    const char *name = "gorc-test.secret";
    const unsigned char first[] = {1, 2, 3, 0, 255};
    const unsigned char second[] = {42};
    unsigned char buffer[16];
    size_t length = 0;

    if (argc > 1 && gorc_secret_set_directory(argv[1]) != GORC_OK) return 1;
    int result = gorc_secret_put(name, first, sizeof(first));
    if (result == GORC_ERR_NOT_SUPPORTED || result == GORC_ERR_UNAVAILABLE) {
        printf("secret_test：本机安全存储不可用（%d），跳过\n", result);
        return SKIP;
    }
    if (!check(result == GORC_OK, "写入")) return 1;

    length = 0;
    if (!check(gorc_secret_get(name, NULL, &length) == GORC_ERR_BUFFER_TOO_SMALL && length == sizeof(first),
               "查询长度")) return 1;
    length = sizeof(buffer);
    if (!check(gorc_secret_get(name, buffer, &length) == GORC_OK && length == sizeof(first) &&
                   memcmp(buffer, first, sizeof(first)) == 0, "读回内容")) return 1;

    if (!check(gorc_secret_put(name, second, sizeof(second)) == GORC_OK, "覆盖写入")) return 1;
    length = sizeof(buffer);
    if (!check(gorc_secret_get(name, buffer, &length) == GORC_OK && length == 1 && buffer[0] == 42, "读回新值")) return 1;

    if (!check(gorc_secret_delete(name) == GORC_OK, "删除")) return 1;
    length = sizeof(buffer);
    if (!check(gorc_secret_get(name, buffer, &length) == GORC_ERR_NOT_FOUND, "删除后不应存在")) return 1;
    if (!check(gorc_secret_delete(name) == GORC_OK, "重复删除")) return 1;

    if (!check(gorc_secret_put("../escape", first, 1) == GORC_ERR_INVALID_ARGUMENT, "拒绝路径字符")) return 1;
    if (!check(gorc_secret_put("", first, 1) == GORC_ERR_INVALID_ARGUMENT, "拒绝空名字")) return 1;

    printf("secret_test：通过\n");
    return 0;
}
