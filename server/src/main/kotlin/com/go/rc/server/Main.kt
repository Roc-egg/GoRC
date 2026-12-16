package com.go.rc.server

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/** 信令服务默认端口；生产环境前置 TLS 反向代理对外提供 443（docs/02-architecture.md §7）。 */
const val DEFAULT_PORT = 21880

/** 信令服务入口；配置全部来自环境变量（[ServerConfig.fromEnvironment]，清单见 deploy/README.md）。 */
fun main() {
    val config = ServerConfig.fromEnvironment()
    val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    listOf(JvmMemoryMetrics(), JvmGcMetrics(), JvmThreadMetrics(), ProcessorMetrics()).forEach { it.bindTo(metrics) }
    if (config.metricsPort > 0) {
        // 指标只给内网的 Prometheus 抓取：单独端口，默认只绑定 127.0.0.1，不经对外的反向代理（docs/02 §7.2）。
        embeddedServer(Netty, port = config.metricsPort, host = config.metricsHost) {
            routing { get("/metrics") { call.respondText(metrics.scrape()) } }
        }.start(wait = false)
    }
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { gorcModule(config, metrics) }.start(wait = true)
}
