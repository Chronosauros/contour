import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

apply(from = "../gradle/jvm-module.gradle.kts")

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(java.targetCompatibility.toString()))
}

dependencies {
    api(project(":core-model"))
    api(project(":core-device"))
    testImplementation(libs.kotlin.test)
}

tasks.processTestResources {
    from("../../devices") {
        include("fiio-ka15.json", "fiio-ka17.json", "fiio-k13-r2r.json", "snowsky-melody.json", "snowsky-tiny-a.json", "fiio-ja11.json", "snowsky-retro-nano.json", "fiio-jiezi.json", "fiio-air-link.json")
    }
}
