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
    implementation(libs.sqlite.jdbc)
    implementation(libs.micrometer.registry.prometheus)

    testImplementation(libs.ktor.server.testHost)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.ktor.client.websockets)
}

// 服务端版本与客户端共用 gradle/libs.versions.toml 的 app-versionName。
tasks.named<JavaExec>("run") {
    systemProperty(
        "gorc.version",
        libs.versions.app.versionName
            .get(),
    )
}

// 压测程序（docs/06 B2 闸门）：独立源集，不进入生产 jar 与镜像。
val loadTestSourceSet: SourceSet =
    sourceSets.create("loadTest") {
        compileClasspath += sourceSets.main.get().output
        runtimeClasspath += sourceSets.main.get().output
    }
configurations.named("loadTestImplementation") { extendsFrom(configurations.implementation.get()) }
dependencies {
    "loadTestImplementation"(libs.ktor.client.cio)
    "loadTestImplementation"(libs.ktor.client.websockets)
}
tasks.register<JavaExec>("loadTest") {
    group = "verification"
    description = "对运行中的信令服务做连接压测：-Pconnections=10000 -PholdSeconds=60 -Purl=ws://127.0.0.1:21880/v1/signal"
    classpath = loadTestSourceSet.runtimeClasspath
    mainClass = "com.go.rc.server.loadtest.LoadTestKt"
    val options =
        listOfNotNull(
            providers.gradleProperty("url").orNull?.let { "--url=$it" },
            providers.gradleProperty("connections").orNull?.let { "--connections=$it" },
            providers.gradleProperty("ramp").orNull?.let { "--ramp=$it" },
            providers.gradleProperty("holdSeconds").orNull?.let { "--hold=$it" },
        )
    args(options)
    // 1 万个 WebSocket 客户端协程与密钥对。
    maxHeapSize = "2g"
}
