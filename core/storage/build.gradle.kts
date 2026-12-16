plugins {
    id("gorc.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":core:log"))
            api(libs.kotlinx.serializationJson)
            implementation(libs.kotlinx.ioCore)
        }
    }
}
