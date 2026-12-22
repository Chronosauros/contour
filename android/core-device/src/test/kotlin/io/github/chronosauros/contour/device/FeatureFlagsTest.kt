package io.github.chronosauros.contour.device

import kotlin.io.path.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class FeatureFlagsTest {
    private val root = Path(requireNotNull(System.getProperty("contour.repoRoot")))
    private val catalog = FeatureRegistry.parse(root.resolve("config/features.json").readText())

    private val declarations by lazy {
        val declaration = Regex("""\bconst\s+val\s+`?(\w+)""")
        root.resolve("android/core/src/main").walk().filter { it.extension == "kt" }
            .flatMap { path -> declaration.findAll(path.readText()).map { it.groupValues[1] to path } }
            .toList()
    }

    @Test
    fun noLegacyDeviceSwitches() {
        val legacy = Regex("""TESTER|PASS_FILTERS_VERIFIED|DS3_WRITE|\w+_POSITIVE_PREAMP_VERIFIED$""")
        assertEquals(emptyList(), declarations.filter { legacy.containsMatchIn(it.first) })
    }

    @Test
    fun nonDeviceSwitchesAreGone() {
        val flags = catalog.features.map { it.legacyFlag }.toSet()
        assertEquals(12, flags.size)
        val ids = catalog.features.map { it.id }
        assertEquals(ids.sorted(), ids)
        assertEquals(emptyList(), declarations.filter { it.first in flags })
    }

    private val first = catalog.features.first()
    private fun reject(vararg features: FeatureSpec) {
        val text = Json.encodeToString(FeatureCatalog(1, features.toList()))
        assertFailsWith<IllegalArgumentException> { FeatureRegistry.parse(text) }
    }

    @Test fun duplicateId() = reject(first, first.copy(legacyFlag = "OTHER"))
    @Test fun invalidFields() {
        reject()
        for (id in listOf("", "Not-kebab", "a--b", "a_", "trailing-")) reject(first.copy(id = id))
        reject(first.copy(legacyFlag = " "))
        reject(first.copy(description = "\t"))
        reject(first.copy(area = ""))
        assertFailsWith<IllegalArgumentException> {
            FeatureRegistry.parse(Json.encodeToString(catalog.copy(schemaVersion = 2)))
        }
    }

    @Test fun unknownStage() {
        val json = Json.encodeToString(catalog).replace("\"stage\":\"report\"", "\"stage\":\"typo\"")
        assertFailsWith<IllegalArgumentException> { FeatureRegistry.parse(json) }
    }

    @Test fun unknownKey() {
        val json = Json.encodeToString(catalog).replace("\"area\":", "\"extra\":1,\"area\":")
        assertFailsWith<IllegalArgumentException> { FeatureRegistry.parse(json) }
    }

    @Test fun unknownId() {
        val problem = assertFailsWith<IllegalArgumentException> {
            FeatureRegistry.isEnabled(catalog, "missing-feature", ReleaseChannel.RELEASE)
        }
        assertTrue("missing-feature" in problem.message.orEmpty())
    }
}
