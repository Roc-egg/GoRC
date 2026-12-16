package com.go.rc.server

import com.go.rc.core.protocol.ProtocolJson
import com.go.rc.core.protocol.ProtocolVersion
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerModuleTest {
    @Test
    fun healthCheckResponds() =
        testApplication {
            application { gorcModule() }
            val response = client.get("/healthz")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("ok", response.bodyAsText())
        }

    @Test
    fun infoReportsProtocolVersion() =
        testApplication {
            application { gorcModule() }
            val info = ProtocolJson.decodeFromString(ServerInfo.serializer(), client.get("/v1/info").bodyAsText())
            assertEquals(ProtocolVersion.CURRENT, info.protocol)
        }
}
