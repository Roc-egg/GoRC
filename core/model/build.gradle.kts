plugins {
    id("gorc.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            // 模型类带 @Serializable，下游模块编译时需要看到序列化运行时。
            api(libs.kotlinx.serializationJson)
        }
    }
}
