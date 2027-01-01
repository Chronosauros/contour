import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

providers.gradleProperty("contour.buildRoot").orNull?.let { layout.buildDirectory.set(file("$it/app")) }

// Review tool, NOT a release: -Pcontour.cnPreview=true turns the "perf" build into a preview of the Chinese edition with the simulated DAC (`--es simulate`), for screenshots without hardware:
// the words of src/cn/res replace the English ones (perf gets that folder as resources), the package is io.github.chronosauros.contour.cn.perf (it must end in ".perf": MainActivity.reviewBuild
// looks at the suffix) and the launcher name is "Contour CN Private". Without the property perf is exactly what it always was. Build it in its own build root, never beside the release:
//   mac-build.sh <android dir> contour-cn-preview :app:assemblePerf -Pcontour.cnPreview=true
val cnPreview = providers.gradleProperty("contour.cnPreview").orNull == "true"

// A second perf build beside another session's on the same phone: -Pcontour.perfName=airlink installs as io.github.chronosauros.contour.airlink.perf, "Contour airlink".
// dac-lab reaches it with CONTOUR_LAB_PACKAGE set to that package.
val perfName = providers.gradleProperty("contour.perfName").orNull?.also { require(it.matches(Regex("[a-z][a-z0-9]*"))) { "contour.perfName: small letters and digits" } }

// The Chinese edition's own fix number on top of the stable version: a fix of the cn edition alone (translation, a cn-only bug) ships as
// versionCode = stable x 100 + CN_FIX and versionName <stable>-cn.<CN_FIX>; back to 0 with every new stable version.
val CN_FIX = 0

// Release signing, maintainer only: -Pcontour.signing=<file.properties> with storeFile (relative to that file),
// storePassword, keyAlias and keyPassword. Without it the release APK comes out unsigned - sign it with your own key.
val signingFile = providers.gradleProperty("contour.signing").orNull?.let { file(it) }
val signing = signingFile?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }

android {
    namespace = "io.github.chronosauros.contour"
    // Compose BOM 2026.09.00 (compose 1.12.1, lifecycle 2.11.0) requires compiling against API 37; targetSdk stays 36.
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        val linkRef = providers.gradleProperty("contour.linkRef").getOrElse("contour-app")
        require(linkRef.matches(Regex("[A-Za-z0-9._~-]*"))) { "Invalid contour.linkRef" }
        buildConfigField("String", "LINK_REF", "\"$linkRef\"")
        buildConfigField("String", "CHANNEL", "\"RELEASE\"")
        applicationId = "io.github.chronosauros.contour"
        minSdk = 28
        targetSdk = 36
        // v0.2 (versionCode 2) is on the Pixel; `install -r` refuses a lower code, and keeps the data only on update.
        versionCode = 100
        versionName = "2.0.5" // literal: F-Droid reads it for update checks
    }

    signingConfigs {
        if (signingFile != null && signing != null) {
            create("release") {
                storeFile = signingFile.parentFile.resolve(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("String", "CHANNEL", "\"REVIEW\"")
        }
        release {
            buildConfigField("String", "CHANNEL", "\"RELEASE\"")
            isMinifyEnabled = true
            // Unused resources of the libraries out of the APK (Google Play, Release dashboard 1.8.3: "Resource shrinking isn't enabled").
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        // Canonical review build: the release code - R8, not debuggable - that the shell can still profile
        // (src/perf/AndroidManifest.xml), with its own package and launcher name:
        //   android/wsl-build.sh :app:assemblePerf  ->  io.github.chronosauros.contour.perf, "Contour Private"
        // Review hooks in MainActivity work only here and in debug builds. Signed with the build machine's debug key.
        create("perf") {
            initWith(getByName("release"))
            buildConfigField("String", "CHANNEL", "\"REVIEW\"")
            applicationIdSuffix = if (cnPreview) ".cn.perf" else perfName?.let { ".$it.perf" } ?: ".perf"
            versionNameSuffix = if (cnPreview) "-cn-perf" else "-perf"
            manifestPlaceholders["perfLabel"] = if (cnPreview) "Contour CN Private" else perfName?.let { "Contour $it" } ?: "Contour Private"
            // release renames (proguard-rules.pro); the review build keeps the source names
            proguardFile("proguard-perf.pro")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        // "Contour Beta": pre-release channel. The release build under its own package and name, installed next to
        // Contour and used to test the next stable version before release:
        //   android/wsl-build.sh :app:assembleBeta  ->  io.github.chronosauros.contour.beta, "Contour Beta"
        create("beta") {
            initWith(getByName("release"))
            buildConfigField("String", "CHANNEL", "\"BETA\"")
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta"
            manifestPlaceholders["betaLabel"] = "Contour Beta"
            matchingFallbacks += "release"
        }
        // "cn": the Chinese edition, never published on Google Play. The release build under its own package (io.github.chronosauros.contour.cn), the release signature and the release code
        // (R8, not debuggable, the simulator stub of src/release/kotlin); its words are src/cn/res/values/strings.xml, which replaces the English ones of src/main (and turns
        // `translate_core_text` on, so the messages of :core are shown from resources too). The launcher name is app_name there.
        //   android/wsl-build.sh :app:assembleCn  ->  io.github.chronosauros.contour.cn, versionCode = stable x 100 (see onVariants below)
        create("cn") {
            initWith(getByName("release"))
            buildConfigField("String", "CHANNEL", "\"RELEASE\"")
            applicationIdSuffix = ".cn"
            versionNameSuffix = if (CN_FIX > 0) "-cn.$CN_FIX" else "-cn"
            matchingFallbacks += "release"
        }
    }

    // The simulated DAC of the review builds (`--es simulate`, MainActivity) is src/perf/kotlin: perf compiles it as its own source set and debug is given the same folder. Release and beta
    // compile a stub of the same object (src/release/kotlin) that simulates nothing, so no simulator code is in a shipped APK.
    sourceSets {
        getByName("debug").kotlin.srcDir("src/perf/kotlin")
        getByName("beta").kotlin.srcDir("src/release/kotlin")
        getByName("cn").kotlin.srcDir("src/release/kotlin")
        // Review preview of the Chinese edition (see cnPreview above): a build type's resources beat main's, so these words win
        if (cnPreview) getByName("perf").res.srcDir("src/cn/res")
    }

    // core-session also supplies the catalogue as JVM resources. Android reads only assets/catalog.
    packaging.resources.excludes += "catalog/**"
    testOptions.unitTests.isReturnDefaultValues = true // android.util.Log on the recovery paths

    // No encrypted AGP dependency-info block in the APK signature (F-Droid).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

/** Copies the repo's licence files and PRIVACY.md into the APK (assets/licences/), for the in-app about, privacy and licences screen. */
abstract class CopyLicences : DefaultTask() {
    @get:InputFiles
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile.resolve("licences")
        out.deleteRecursively()
        out.mkdirs()
        sources.files.forEach { it.copyTo(out.resolve(it.name), overwrite = true) }
    }
}

val copyLicences = tasks.register<CopyLicences>("copyLicences") {
    val repo = rootProject.projectDir.parentFile
    sources.from(repo.resolve("NOTICE"), repo.resolve("THIRD_PARTY_NOTICES.md"), repo.resolve("LICENSE"), repo.resolve("PRIVACY.md"), repo.resolve("docs/shared/fonts/OFL-Geom.txt"))
}

/** Only the shared refusal list goes into the asset root. */
abstract class CopyRejectedDevices : DefaultTask() {
    @get:InputFile
    abstract val source: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val file = source.get().asFile
        file.copyTo(outputDir.get().asFile.resolve(file.name), overwrite = true)
    }
}

val copyRejectedDevices = tasks.register<CopyRejectedDevices>("copyRejectedDevices") {
    source.set(rootProject.projectDir.parentFile.resolve("docs/shared/rejected-devices.json"))
}

/**
 * Writes the Android USB attach filter (res/xml/device_filter.xml, decimal ids as the platform requires) from the device records in <repo>/devices:
 * one `<usb-device>` per distinct USB HID VID:PID and optional exact product name.
 * Offline: groovy.json.JsonSlurper ships with Gradle.
 */
abstract class GenerateUsbDeviceFilter : DefaultTask() {
    @get:Input
    abstract val stages: SetProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val records: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        class Row(val order: Int?, val vid: Int, val pid: Int, val name: String, val productName: String?)
        val validStages = setOf("stable", "beta", "report")
        // Stable sort leaves new entries after historical ones in filename and transport order.
        val rows = records.files.sortedBy { it.name }.flatMap { f ->
            val rec = groovy.json.JsonSlurper().parse(f) as? Map<*, *> ?: throw GradleException("${f.name}: not a JSON object")
            if ("usb" in rec) throw GradleException("${f.name}: unexpected top-level usb, use usbMetadata")
            fun objects(value: Any?, at: String) = (value as? List<*> ?: throw GradleException("${f.name}: $at must be an array"))
                .mapIndexed { i, item -> item as? Map<*, *> ?: throw GradleException("${f.name}: $at[$i] must be an object") }
            val route = objects(rec["transports"], "transports").singleOrNull { it["kind"] == "usb-hid" }
                ?: throw GradleException("${f.name}: expected exactly one usb-hid transport")
            if (rec["stage"] !in validStages || route["stage"] !in validStages) throw GradleException("${f.name}: invalid record or USB stage")
            if (rec["stage"] !in stages.get() || route["stage"] !in stages.get()) return@flatMap emptyList<Row>()
            val metadata = if ("usbMetadata" in rec) {
                rec["usbMetadata"] as? Map<*, *> ?: throw GradleException("${f.name}: invalid USB metadata")
            } else emptyMap<String, Any>()
            val name = (rec["name"] as? String)?.takeIf { it.isNotBlank() } ?: throw GradleException("${f.name}: no name")
            val primary = route["usb"] as? Map<*, *> ?: throw GradleException("${f.name}: no usb-hid.usb identity")
            val filterByName = if ("filterByProductName" !in metadata) false else metadata["filterByProductName"] as? Boolean
                ?: throw GradleException("${f.name}: filterByProductName must be a boolean")
            // Only opt in where the platform must also check the exact name before offering the app.
            fun filterName(identity: Map<*, *>): String? {
                if (!filterByName) return null
                val product = (identity["productName"] as? String)?.takeIf { it.isNotBlank() }
                    ?: throw GradleException("${f.name}: missing USB productName")
                return product.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
            }
            fun row(identity: Map<*, *>, info: Map<*, *>, label: String): Row {
                fun id(key: String) = (identity[key] as? Int)?.takeIf { it in 0..65535 }
                    ?: throw GradleException("${f.name}: $label USB $key must be an integer in 0..65535")
                val order = if ("listOrder" in info) {
                    info["listOrder"] as? Int ?: throw GradleException("${f.name}: $label listOrder must be an integer")
                } else null
                return Row(order, id("vid"), id("pid"), label, filterName(identity))
            }
            val alts = if ("altIds" in route) objects(route["altIds"], "usb-hid.altIds") else emptyList()
            // Source notes and historical positions follow the transport's alternate array by index.
            val orders = if ("altIds" in metadata) objects(metadata["altIds"], "USB metadata altIds") else emptyList()
            if ("altIds" in metadata && alts.size != orders.size) {
                throw GradleException("${f.name}: USB alternate metadata count mismatch")
            }
            buildList {
                add(row(primary, metadata, name))
                alts.forEachIndexed { index, alt ->
                    add(row(alt, orders.getOrNull(index) ?: emptyMap<String, Any>(), "$name, alternate id"))
                }
            }
        }.sortedWith(compareBy({ it.order == null }, { it.order }))
        if (rows.isEmpty()) throw GradleException("no device records in <repo>/devices")
        val positions = rows.mapNotNull { it.order }
        if (positions.toSet().size != positions.size) throw GradleException("USB listOrder is not unique across the device records")
        // Unnamed filters share a VID:PID entry. Opt-in USB product names each need their own entry.
        val listed = rows.distinctBy { Triple(it.vid, it.pid, it.productName) }
        val out = outputDir.get().asFile.resolve("xml")
        out.deleteRecursively()
        out.mkdirs()
        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<resources>\n")
            append("    <!-- GENERATED by :app:generateUsbDeviceFilter from the device records (devices folder) - do not edit; change the record. -->\n")
            for (r in listed) {
                append("    <!-- ${r.name}: USB 0x%04X:0x%04X -->\n".format(r.vid, r.pid))
                append("    <usb-device\n        vendor-id=\"${r.vid}\"\n        product-id=\"${r.pid}\"")
                r.productName?.let { append("\n        product-name=\"$it\"") }
                append(" />\n")
            }
            append("</resources>\n")
        }
        out.resolve("device_filter.xml").writeText(xml)
    }
}

fun usbFilter(task: String, vararg allowed: String) = tasks.register<GenerateUsbDeviceFilter>(task) {
    stages.set(allowed.toSet())
    records.from(fileTree(rootProject.projectDir.parentFile.resolve("devices")) { include("*.json") })
}

// Keep the stable task and its output name for the release oracle.
val stableFilter = usbFilter("generateUsbDeviceFilter", "stable")
val betaFilter = usbFilter("generateBetaUsbDeviceFilter", "stable", "beta")
val reviewFilter = usbFilter("generateReviewUsbDeviceFilter", "stable", "beta", "report")

// Exercise the real generator with isolated records, never the application's resource directory.
val collisionRecords = tasks.register("usbCollisionRecords") {
    val directory = layout.buildDirectory.dir("usbCollision/records")
    outputs.dir(directory)
    doLast {
        val dir = directory.get().asFile
        dir.mkdirs()
        for (i in 1..2) dir.resolve("$i.json").writeText(
            """{"name":"Test $i","stage":"stable","transports":[{"kind":"usb-hid","stage":"stable","usb":{"vid":1,"pid":2,"productName":"DAC $i"}}],"usbMetadata":{"listOrder":$i,"filterByProductName":true}}"""
        )
    }
}
val testUsbDeviceFilter = tasks.register<GenerateUsbDeviceFilter>("testUsbDeviceFilter") {
    val filters = listOf(stableFilter, betaFilter, reviewFilter).map { task ->
        task.flatMap { it.outputDir.file("xml/device_filter.xml") }
    }
    inputs.files(filters)
    stages.set(setOf("stable"))
    records.from(collisionRecords.map { it.outputs.files.asFileTree })
    outputDir.set(layout.buildDirectory.dir("usbCollision/result"))
    doLast {
        val xml = (this as GenerateUsbDeviceFilter).outputDir.file("xml/device_filter.xml").get().asFile.readText()
        check(xml.lines().count { "<usb-device" in it } == 2)
        for (i in 1..2) check("product-name=\"DAC $i\"" in xml)
        logger.lifecycle("USB collision PASS: 1:2, DAC 1 and DAC 2")
        val rows = filters.map { file ->
            Regex("<usb-device[^>]+/>").findAll(file.get().asFile.readText()).map {
                it.value.replace(Regex("\\s+"), " ")
            }.toList()
        }
        val (stable, beta, review) = rows
        val ids = "vendor-id=\"12722\" product-id=\"4402\""
        val pj3 = """<usb-device $ids product-name="KT0231H HIFI Audio" />"""
        // The stable rows themselves are pinned by the device_filter section of fixtures/identity.lock.
        check(stable.single { ids in it } == pj3)
        check(beta.containsAll(stable))
        check(review.containsAll(beta))
        logger.lifecycle("USB stable and beta PASS: ${stable.size} and ${beta.size}, $pj3")
        logger.lifecycle("USB review PASS: ${review.size}, includes beta")
    }
}
tasks.withType<Test>().configureEach { if (name == "testDebugUnitTest") dependsOn(testUsbDeviceFilter) }
// DacDeskTest for one record: -Pdac=<id>.
val deskDac = providers.gradleProperty("dac").orNull.orEmpty()
tasks.withType<Test>().configureEach {
    inputs.property("dac", deskDac)
    systemProperty("contour.dac", deskDac)
    inputs.files(fileTree(rootProject.projectDir.parentFile.resolve("devices")) { include("*.json") }).withPathSensitivity(PathSensitivity.RELATIVE)
}

apply(from = "../gradle/catalog-compiler.gradle.kts")
val compileDeviceCatalog = tasks.named("compileDeviceCatalog")
@Suppress("UNCHECKED_CAST")
val catalogOutput = extra["catalogOutput"] as (Task) -> DirectoryProperty

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(compileDeviceCatalog, catalogOutput)
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicences, CopyLicences::outputDir)
        variant.sources.assets?.addGeneratedSourceDirectory(copyRejectedDevices, CopyRejectedDevices::outputDir)
        val filter = when (variant.buildType) {
            "perf", "debug" -> reviewFilter
            "beta" -> betaFilter
            else -> stableFilter
        }
        variant.sources.res?.addGeneratedSourceDirectory(filter, GenerateUsbDeviceFilter::outputDir)
        // The Chinese build has its own line of version numbers: stable versionCode x 100 (+ a fix of the translation alone), so a corrected translation can be released without a new stable
        // version; it is a different package, so it never competes with the stable app's codes.
        if (variant.buildType == "cn") {
            variant.outputs.forEach { output -> output.versionCode.set(android.defaultConfig.versionCode!! * 100 + CN_FIX) }
        }
        // The Japanese words (src/main/res/values-ja, since 1.9.10) belong to the regular app only: the Chinese edition and its preview keep no locale folder but English and
        // Chinese (what the libraries bring for China, Hong Kong and Taiwan), so a phone set to Japanese still shows them in Chinese (their values/ is the Chinese file).
        if (variant.buildType == "cn" || (cnPreview && variant.buildType == "perf")) {
            variant.androidResources.localeFilters.addAll("en", "zh-rCN", "zh-rHK", "zh-rTW")
        }
    }
}

// Keep AndroidX's existing Main dispatcher offline. The session needs core 1.11,
// but its BOM would also upgrade the transitive Android artifact.
configurations.configureEach {
    exclude(group = "org.jetbrains.kotlinx", module = "kotlinx-coroutines-bom")
}

dependencies {
    implementation(project(":core"))
    for (variant in listOf("perf", "debug")) {
        add("${variant}Implementation", project(mapOf("path" to ":core", "configuration" to "simulationPorts")))
    }
    implementation(project(":core-session"))
    implementation(project(":core-device"))
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    testImplementation(kotlin("test-junit", libs.versions.kotlin.get()))
    testImplementation(libs.kotlinx.coroutines.test)
}
