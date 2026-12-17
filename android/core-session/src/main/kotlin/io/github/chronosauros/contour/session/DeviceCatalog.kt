package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CatalogIndex(
    val schemaVersion: Int,
    val devices: List<CatalogEntry>,
    val presentation: Map<String, CatalogPresentation> = emptyMap(),
)

@Serializable
data class CatalogPresentation(
    val placements: Map<String, Placement> = emptyMap(),
    val info: List<String> = emptyList(),
    val preview: Map<String, Int> = emptyMap(),
    val picker: Boolean = false,
    val inline: Boolean = false,
    val slug: String? = null,
) {
    @Serializable data class Placement(val section: String?, val group: Int)
}

@Serializable
data class CatalogEntry(
    val id: String,
    val name: String,
    val vendor: String,
    val family: FamilyId,
    val stage: Stage,
    val addedAt: String,
    val transports: List<TransportSpec>,
    val shortName: String? = null,
    val variant: String? = null,
    val bluetoothName: String? = null,
    val bluetoothSdpUuid: String? = null,
)

/** The host supplies UTF-8 resources relative to its asset root. Discovery never reads a family. */
class DeviceCatalog(private val readText: (String) -> String) {
    private val index = Json.decodeFromString<CatalogIndex>(readText("catalog/index.json"))
        .also { require(it.schemaVersion == 2) }
    val entries get() = index.devices
    internal fun presentation(id: String) = index.presentation[id] ?: CatalogPresentation()
    fun preview(id: String) = presentation(id).preview
    val features: FeatureCatalog = FeatureRegistry.parse(readText("catalog/features.json"))
    private val byId = entries.associateBy { it.id }.also { require(it.size == entries.size) }

    private val families = FamilyId.entries.associateWith { family ->
        lazy {
            val path = "catalog/families/${family.name.lowercase().replace('_', '-')}.json"
            val rows = Json.decodeFromString<List<DeviceRecord>>(readText(path))
            require(rows.map { it.id } == entries.filter { it.family == family }.map { it.id }) {
                "$path disagrees with catalog/index.json"
            }
            for (record in rows) {
                val entry = byId.getValue(record.id)
                require(record.family == family && record.stage == entry.stage &&
                    record.transports == entry.transports && record.variant == entry.variant)
                val report = RecordV2Validator.validate(record)
                require(report.isValid) { "${record.id}: ${report.errors.joinToString()}" }
            }
            rows.associateBy { it.id }
        }
    }

    fun entry(id: String): CatalogEntry? = byId[id]

    fun recordsFor(family: FamilyId): List<DeviceRecord> = families.getValue(family).value.values.toList()

    fun record(id: String): DeviceRecord = families.getValue(byId.getValue(id).family).value.getValue(id)

    fun enabledFeatures(channel: ReleaseChannel): Set<String> = FeatureRegistry.enabledIds(features, channel)

    fun bind(id: String, channel: ReleaseChannel): BoundDevice = bind(record(id), channel)

    fun bind(record: DeviceRecord, channel: ReleaseChannel): BoundDevice {
        require(ChannelPolicy.allows(record.stage, channel)) { "${record.id} is unavailable on $channel" }
        return Families[record.family].bind(record, enabledFeatures(channel))
    }
}
