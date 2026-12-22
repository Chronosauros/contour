package io.github.chronosauros.contour.device

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class FeatureCatalog(val schemaVersion: Int, val features: List<FeatureSpec>)

@Serializable
data class FeatureSpec(
    val id: String,
    val stage: Stage,
    val legacyFlag: String,
    val area: String,
    val description: String,
)

object FeatureRegistry {
    private val json = Json { ignoreUnknownKeys = false }
    private val kebabCase = Regex("[a-z0-9]+(-[a-z0-9]+)*")

    fun parse(text: String): FeatureCatalog {
        val catalog = json.decodeFromString<FeatureCatalog>(text)
        require(catalog.schemaVersion == 1) { "Expected feature schemaVersion 1" }
        require(catalog.features.isNotEmpty()) { "Empty feature catalogue" }
        val ids = mutableSetOf<String>()
        for (feature in catalog.features) {
            val id = feature.id
            require(kebabCase.matches(id)) { "Invalid feature id '$id' (expected kebab-case)" }
            require(ids.add(id)) { "Duplicate feature id '$id'" }
            require(feature.legacyFlag.isNotBlank()) { "$id needs a legacyFlag" }
            require(feature.area.isNotBlank()) { "$id needs an area" }
            require(feature.description.isNotBlank()) { "$id needs a description" }
        }
        return catalog
    }

    fun isEnabled(catalog: FeatureCatalog, id: String, channel: ReleaseChannel): Boolean {
        val feature = requireNotNull(catalog.features.find { it.id == id }) { "Unknown feature id '$id'" }
        return ChannelPolicy.allows(feature.stage, channel)
    }

    fun enabledIds(catalog: FeatureCatalog, channel: ReleaseChannel): Set<String> =
        catalog.features.filter { ChannelPolicy.allows(it.stage, channel) }.mapTo(mutableSetOf()) { it.id }
}
