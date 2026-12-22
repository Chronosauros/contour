package io.github.chronosauros.contour.core

internal fun exportParity(name: String, text: String) {
    val directory = System.getenv("CONTOUR_PARITY_DIR") ?: return
    java.io.File(directory, name).writeText(text)
}

internal fun testCatalog() = Discovery.catalog
internal fun gaiaRecording(name: String) =
    requireNotNull(GaiaFixtures::class.java.getResource("/gaia/$name")) { "missing fixture $name" }.readText()
internal fun provenResource(name: String) =
    requireNotNull(GaiaFixtures::class.java.getResource("/bench/proven/$name")) { "missing capture $name" }.readText()
