import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
}

group = "com.go.rc.buildlogic"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("kmpLibrary") {
            id = "gorc.kmp.library"
            implementationClass = "com.go.rc.buildlogic.KmpLibraryConventionPlugin"
        }
        register("kmpCompose") {
            id = "gorc.kmp.compose"
            implementationClass = "com.go.rc.buildlogic.KmpComposeConventionPlugin"
        }
    }
}
