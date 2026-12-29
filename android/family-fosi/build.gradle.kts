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
    from("../../devices/fosi-audio-ds3.json", "../../devices/fosi-audio-c1.json")
}
