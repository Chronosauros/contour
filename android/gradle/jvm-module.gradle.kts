providers.gradleProperty("contour.buildRoot").orNull?.let {
    layout.buildDirectory.set(file("$it/${project.name}"))
}

// Applied scripts cannot see Kotlin plugin types. Each module maps this target to JvmTarget.
configure<JavaPluginExtension> {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging { events("passed", "failed", "skipped") }
}

tasks.withType<Jar>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
