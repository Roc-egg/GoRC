package com.go.rc.buildlogic

import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalog
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** 是否在构建鸿蒙产物；开关与社区版本见 settings.gradle.kts 和 gradle/ohos-versions.properties。 */
internal val Project.isOhosBuild: Boolean
    get() = providers.gradleProperty("gorc.ohos").orNull == "true"

/** 根构建的版本目录；鸿蒙构建时其中的版本已被社区版本覆盖。 */
internal val Project.libs: VersionCatalog
    get() = extensions.getByType<VersionCatalogsExtension>().named("libs")

/** 按版本目录别名取版本号。 */
internal fun VersionCatalog.version(alias: String): String = findVersion(alias).get().requiredVersion

/** 按版本目录别名取依赖坐标。 */
internal fun VersionCatalog.library(alias: String): Any = findLibrary(alias).get().get()

/**
 * 由模块路径推导 Kotlin 包名与 Android namespace：`:core:model` → `com.go.rc.core.model`，`:shared` → `com.go.rc.shared`。
 */
internal val Project.goRcNamespace: String
    get() = "com.go.rc." + path.removePrefix(":").replace(':', '.').replace('-', '.')

/**
 * 声明社区版 KGP 提供的 ohosArm64 目标。
 *
 * 官方 KGP 没有 ohosArm64()，约定插件要在两种插件下都能编译，所以反射调用；只能在鸿蒙构建中调用。
 */
internal fun KotlinMultiplatformExtension.ohosArm64Reflective() {
    javaClass.getMethod("ohosArm64").invoke(this)
}
