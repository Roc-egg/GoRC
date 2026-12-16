plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
    application
}

application {
    mainClass = "com.go.rc.server.MainKt"
}

dependencies {
    implementation(project(":core:protocol"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.contentNegotiation)
    implementation(libs.ktor.serializationJson)
    implementation(libs.logback.classic)

    testImplementation(libs.ktor.server.testHost)
    testImplementation(libs.kotlin.test)
}

// 服务端版本与客户端共用 gradle/libs.versions.toml 的 app-versionName。
tasks.named<JavaExec>("run") {
    systemProperty(
        "gorc.version",
        libs.versions.app.versionName
            .get(),
    )
}
