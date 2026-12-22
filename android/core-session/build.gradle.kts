import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

apply(from = "../gradle/jvm-module.gradle.kts")

apply(from = "../gradle/catalog-compiler.gradle.kts")
tasks.processResources {
    from(tasks.named("compileDeviceCatalog"))
}

kotlin {
    compilerOptions.jvmTarget.set(JvmTarget.fromTarget(java.targetCompatibility.toString()))
}

dependencies {
    api(project(":core-model"))
    api(project(":core-device"))
    api(libs.kotlinx.coroutines.core)
    implementation(project(":family-walkplay"))
    implementation(project(":family-fiio"))
    implementation(project(":family-ktmicro"))
    implementation(project(":family-moondrop"))
    implementation(project(":family-moondrop-gen1"))
    implementation(project(":family-fosi"))
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Bind the same synthetic record used by the schema tests. Never ship it in the catalogue.
sourceSets.test {
    resources.srcDir("../core-device/src/test/resources")
}

tasks.processTestResources {
    from("../../devices") { include("*.json") }
    from("../../config/features.json", "../../fixtures/identity.lock")
}

tasks.test { testLogging.showStandardStreams = true }

// Exercise the same synthetic links as the individual drivers without shipping them.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    for (family in listOf("walkplay", "fiio", "ktmicro", "moondrop", "moondrop-gen1", "fosi")) {
        source(fileTree("../family-$family/src/test/kotlin") { include("**/*TestLink.kt") })
    }
}
