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
        include("crinear-protocol-micro.json")
        include("moondrop-echo-a.json")
        include("crinear-protocol-max.json")
        include("trn-black-pearl.json")
        include("tanchjim-space-ii.json")
        include("epz-tp65.json")
        include("aful-ember-01.json")
        include("hi-max.json")
        include("letshuoer-lc01.json")
        include("nicehck-octave.json")
        include("truthear-keyx.json")
    }
}
