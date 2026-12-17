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
    api(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test)
}

val repoRoot = rootProject.projectDir.parentFile
tasks.withType<Test>().configureEach {
    systemProperty("contour.repoRoot", repoRoot.absolutePath)
    inputs.file(repoRoot.resolve("config/features.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(fileTree(repoRoot.resolve("devices")) { include("*.json") }).withPathSensitivity(PathSensitivity.RELATIVE)
    // Check both JVM and shared sources for legacy switches.
    inputs.files(fileTree("../core/src/main") { include("**/*.kt") }).withPathSensitivity(PathSensitivity.RELATIVE)
}
