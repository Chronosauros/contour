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
        include("kiwi-ears-allegro-mini.json", "jcally-jm12.json", "jcally-pj3.json", "kiwi-ears-ad1.json",
            "moondrop-chu-ii-dsp.json", "kiwi-ears-ad1-pro.json")
    }
}
