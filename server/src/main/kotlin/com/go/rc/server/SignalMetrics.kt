package com.go.rc.server

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 信令服务的 Prometheus 指标（docs/02 §7.2 `/metrics`）。只有计数与连接数，不含设备码、IP 等可识别信息。
 */
internal class SignalMetrics(
    private val registry: MeterRegistry,
) {
    /** 当前 WebSocket 连接数（含未认证）。 */
    val connections = AtomicInteger()

    /** 当前已认证在线设备数。 */
    val online = AtomicInteger()

    private val messages = ConcurrentHashMap<String, Counter>()
    private val authFailures = ConcurrentHashMap<String, Counter>()
    private val rateLimited = ConcurrentHashMap<String, Counter>()
    private val registrations = Counter.builder("gorc.signal.registrations").description("新登记的设备数").register(registry)

    init {
        Gauge.builder("gorc.signal.connections", connections) { it.get().toDouble() }.description("WebSocket 连接数").register(registry)
        Gauge.builder("gorc.signal.online", online) { it.get().toDouble() }.description("已认证的在线设备数").register(registry)
    }

    /** 收到的消息，按 `type` 分类。 */
    fun message(type: String) = counter(messages, "gorc.signal.messages", "type", type).increment()

    fun authFailure(reason: String) = counter(authFailures, "gorc.signal.auth.failures", "reason", reason).increment()

    fun rateLimited(kind: String) = counter(rateLimited, "gorc.signal.rate.limited", "kind", kind).increment()

    fun registered() = registrations.increment()

    private fun counter(
        cache: ConcurrentHashMap<String, Counter>,
        name: String,
        tag: String,
        value: String,
    ): Counter = cache.computeIfAbsent(value) { Counter.builder(name).tag(tag, value).register(registry) }
}
