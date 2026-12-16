package com.go.rc.server

/**
 * 信令服务配置（docs/02 §7、deploy/README.md）。生产环境全部由环境变量提供，见 [fromEnvironment]。
 *
 * 数据类的默认值面向测试：内存数据库、不开指标端口；生产默认值在 [fromEnvironment] 中。
 */
data class ServerConfig(
    val port: Int = DEFAULT_PORT,
    /** SQLite 数据库文件路径；`:memory:` 为内存库（测试用）。 */
    val databasePath: String = ":memory:",
    /** 客户端心跳间隔（docs/03 §5.2 默认 25 秒）；连接空闲超过两倍间隔即断开。 */
    val heartbeatSeconds: Int = 25,
    /** 建立连接后必须在这段时间内完成 hello → auth（docs/03 §5.3）。 */
    val authTimeoutMillis: Long = 10_000,
    /** 只有部署在可信反向代理之后才能信任 X-Forwarded-For，否则客户端可伪造来源 IP 绕过限流。 */
    val trustProxy: Boolean = false,
    val turn: TurnConfig = TurnConfig(),
    val limits: RateLimitConfig = RateLimitConfig(),
    /** Prometheus 指标只在内网提供：单独端口，默认只绑定 127.0.0.1；端口为 0 时不启动。 */
    val metricsHost: String = "127.0.0.1",
    val metricsPort: Int = 0,
) {
    companion object {
        /** 指标端口默认值（生产）：信令端口 + 1。 */
        const val DEFAULT_METRICS_PORT = 21881

        /** 从环境变量读取配置；未设置的项使用生产默认值。变量清单见 deploy/README.md。 */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerConfig {
            fun int(name: String): Int? = env[name]?.trim()?.toIntOrNull()

            fun long(name: String): Long? = env[name]?.trim()?.toLongOrNull()

            fun list(name: String): List<String> =
                env[name]
                    .orEmpty()
                    .split(',')
                    .map(String::trim)
                    .filter(String::isNotEmpty)

            val defaults = RateLimitConfig()
            return ServerConfig(
                port = int("GORC_PORT") ?: DEFAULT_PORT,
                databasePath = env["GORC_DB_PATH"]?.takeIf { it.isNotBlank() } ?: "gorc-signal.db",
                heartbeatSeconds = int("GORC_HEARTBEAT_SECONDS") ?: 25,
                authTimeoutMillis = long("GORC_AUTH_TIMEOUT_MS") ?: 10_000,
                trustProxy = env["GORC_TRUST_PROXY"].equals("true", ignoreCase = true),
                turn =
                    TurnConfig(
                        secret = env["GORC_TURN_SECRET"]?.takeIf { it.isNotBlank() },
                        turnUrls = list("GORC_TURN_URLS"),
                        stunUrls = list("GORC_STUN_URLS"),
                        ttlSeconds = long("GORC_TURN_TTL_SECONDS") ?: TurnConfig().ttlSeconds,
                    ),
                limits =
                    defaults.copy(
                        helloPerIpPerMinute = int("GORC_LIMIT_HELLO_PER_IP_PER_MINUTE") ?: defaults.helloPerIpPerMinute,
                    ),
                metricsHost = env["GORC_METRICS_HOST"]?.takeIf { it.isNotBlank() } ?: "127.0.0.1",
                metricsPort = int("GORC_METRICS_PORT") ?: DEFAULT_METRICS_PORT,
            )
        }
    }
}

/** STUN/TURN 下发配置（coturn `use-auth-secret`，TURN REST API）。 */
data class TurnConfig(
    /** 与 coturn `static-auth-secret` 相同；为空时不下发 TURN。 */
    val secret: String? = null,
    val turnUrls: List<String> = emptyList(),
    val stunUrls: List<String> = emptyList(),
    /** 临时凭据有效期：覆盖一次长会话，又不至于泄露后长期可用。 */
    val ttlSeconds: Long = 86_400,
)

/** 限流参数（docs/03 §5.3）；0 表示不限制（只用于压测）。 */
data class RateLimitConfig(
    val helloPerIpPerMinute: Int = 10,
    val lookupPerConnectionPerMinute: Int = 60,
    val relayPerConnectionPerSecond: Int = 50,
    /** 每个目标设备每分钟可被发起的“新会话”数，近似 docs/03 §5.3 的 connect 限制，见 [NewSessionLimiter]。 */
    val newSessionsPerTargetPerMinute: Int = 30,
    /** 来源→目标在这段时间内有过转发，就视为同一会话，不再计入新会话。 */
    val sessionIdleMillis: Long = 60_000,
)
