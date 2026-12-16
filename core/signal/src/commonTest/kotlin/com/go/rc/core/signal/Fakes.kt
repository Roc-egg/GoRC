package com.go.rc.core.signal

import com.go.rc.core.crypto.IdentityKeyStore
import com.go.rc.core.model.DeviceId
import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.SignalMessage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow

/** 服务器一侧的假连接：测试代码扮演信令服务器收发消息。 */
class FakeServerConnection : SignalConnection {
    private val toClient = Channel<String>(Channel.UNLIMITED)
    private val fromClient = Channel<String>(Channel.UNLIMITED)
    var closedByClient = false
        private set

    override val incoming: Flow<String> = toClient.consumeAsFlow()

    override suspend fun send(text: String) {
        check(!closedByClient) { "连接已关闭" }
        fromClient.send(text)
    }

    override suspend fun close() {
        closedByClient = true
        toClient.close()
    }

    suspend fun receive(): SignalMessage = ProtocolJson.decodeFromString(SignalMessage.serializer(), fromClient.receive())

    suspend fun sendRaw(text: String) = toClient.send(text)

    suspend fun send(message: SignalMessage) = sendRaw(ProtocolJson.encodeToString(SignalMessage.serializer(), message))

    /** 模拟服务器关闭连接。 */
    fun hangUp() {
        toClient.close()
    }
}

class FakeTransport : SignalTransport {
    val connections = Channel<FakeServerConnection>(Channel.UNLIMITED)
    val endpoints = mutableListOf<String>()

    /** 接下来这么多次连接直接失败（模拟服务器不可达）。 */
    var failures = 0

    override suspend fun connect(endpoint: String): SignalConnection {
        endpoints += endpoint
        if (failures > 0) {
            failures -= 1
            error("连接被拒绝")
        }
        return FakeServerConnection().also { connections.send(it) }
    }
}

/** 假设备身份：固定公钥，签名为固定字节并记录被签名的内容。不做任何真实密码运算。 */
class FakeIdentity(
    private val failing: Boolean = false,
) : IdentityKeyStore {
    val publicKey = ByteArray(32) { it.toByte() }
    val signature = ByteArray(64) { 7 }
    val signed = mutableListOf<ByteArray>()

    override suspend fun publicKey(): ByteArray {
        if (failing) throw UnsupportedOperationException("身份不可用")
        return publicKey
    }

    override suspend fun sign(message: ByteArray): ByteArray {
        signed += message
        return signature
    }

    override suspend fun reset() = Unit
}

class InMemoryDeviceIdStore : DeviceIdStore {
    val ids = mutableMapOf<String, DeviceId>()

    override suspend fun load(serverKey: String): DeviceId? = ids[serverKey]

    override suspend fun save(
        serverKey: String,
        deviceId: DeviceId,
    ) {
        ids[serverKey] = deviceId
    }
}
