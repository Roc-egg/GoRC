plugins {
    id("gorc.kmp.library")
}

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":core:model"))
            api(project(":core:protocol"))
            api(project(":core:crypto"))
            api(project(":core:rtc"))
            api(project(":core:media"))
        }
    }
}
