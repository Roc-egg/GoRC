package com.go.rc

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.go.rc.core.engine.EXPECTED_ENGINE_API_VERSION
import com.go.rc.core.engine.Engines
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 在真机或模拟器上验证 APK 打包的原生引擎（docs/06 B1 闸门、Spike S1）：
 * System.loadLibrary、JNI_OnLoad 注册、OpenSSL DTLS 与 usrsctp 在 Android 上能跑通数据通道回环。
 */
@RunWith(AndroidJUnit4::class)
class EngineInstrumentedTest {
    @Test
    fun packagedEngineLoadsAndPassesDatachannelLoopback() {
        val engine = assertNotNull(Engines.load(), "Android 上应当有原生引擎")
        assertEquals(EXPECTED_ENGINE_API_VERSION, engine.apiVersion, "引擎与绑定层的 C API 版本不一致")
        val elapsed = engine.datachannelLoopback(timeoutMillis = 15_000)
        assertTrue(elapsed >= 0, "回环耗时应为非负数：$elapsed")
    }
}
