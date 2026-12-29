package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.BlockTransform
import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class FamilyId {
    @SerialName("walkplay") WALKPLAY,
    @SerialName("fiio") FIIO,
    @SerialName("ktmicro") KTMICRO,
    @SerialName("moondrop") MOONDROP,
    @SerialName("moondrop-gen1") MOONDROP_GEN1,
    @SerialName("fosi") FOSI,
}

@Serializable
enum class LimitOrigin {
    @SerialName("measured") MEASURED,
    @SerialName("readback") READBACK,
    @SerialName("vendor") VENDOR,
    @SerialName("owner_policy") OWNER_POLICY,
    @SerialName("unverified_template") UNVERIFIED_TEMPLATE,
}

@Serializable
data class SourcedLimit<T>(val value: T, val origin: LimitOrigin, val evidence: String)

@Serializable
data class RangeBounds(val min: Double, val max: Double, val step: Double? = null)

@Serializable
data class PeqBounds(
    val bands: SourcedLimit<Int>,
    val freqHz: SourcedLimit<RangeBounds>,
    val gainDb: SourcedLimit<RangeBounds>,
    val q: SourcedLimit<RangeBounds>,
    val types: SourcedLimit<Set<FilterType>>,
    val shelfGainDb: SourcedLimit<RangeBounds>? = null,
    val shelfQ: SourcedLimit<RangeBounds>? = null,
    val preamp: SourcedLimit<RangeBounds>? = null,
    val preampWholeDb: SourcedLimit<Boolean>? = null,
)

@Serializable
enum class DspExecution { REGISTERS, COEFFICIENTS, HYBRID, UNKNOWN }

/** The DAC lowers its input by [db] dB, in front of its filters, as soon as one gain register is above [aboveDb] dB. */
@Serializable
data class OwnCutSpec(val db: Int, val aboveDb: Double)

@Serializable
data class AcousticModel(
    val dspExecution: SourcedLimit<DspExecution>,
    val qScale: SourcedLimit<Double>? = null,
    val shelfForm: SourcedLimit<ShelfForm>? = null,
    val designRateHz: SourcedLimit<Double>? = null,
    /** The rate the DAC's filters are computed at while a phone plays, measured; absent = [Dsp.FS]. Only the response Contour draws and computes follows it ([designRateHz] is for the bytes). */
    val curveRateHz: SourcedLimit<Double>? = null,
    /** The part of the preamp that stands in front of the filters, measured; absent = all of it. Where it is less, AUTO cuts that much more so that a boost cannot clip inside the DAC. */
    val preampInFront: SourcedLimit<Double>? = null,
    /** The room the DAC makes by itself for a boost, measured; absent = none that Contour counts on. */
    val ownCut: SourcedLimit<OwnCutSpec>? = null,
    /** The DAC filters in blocks, measured; absent = ordinary biquads. */
    val blockTransform: SourcedLimit<BlockTransform>? = null,
) {
    /** How this DAC plays a band whose shelves it builds in [form]. */
    fun dsp(form: ShelfForm): DacDsp = DacDsp(form, curveRateHz?.value ?: Dsp.FS, blockTransform?.value)
}

/** Encoding coefficient bytes does not tell us whether the DSP uses them. */
@Serializable
data class WireEncodingSpec(
    val format: String,
    val wrapQ30: SourcedLimit<Boolean>? = null,
    val shelfQScale: SourcedLimit<Double>? = null,
    val shelfGainScale: SourcedLimit<Double>? = null,
    val qShelfFallback: SourcedLimit<Boolean>? = null,
    val qHighShelfFallback: SourcedLimit<Boolean>? = null,
    /** The preamp register over the preamp the DAC plays, measured; absent = 1, the register is the preamp. */
    val preampScale: SourcedLimit<Double>? = null,
    /** The highest preamp register the DAC plays, measured, where the send goes above the preamp's own range. */
    val preampRegisterMax: SourcedLimit<Int>? = null,
)

@Serializable
data class PolicyOverride(val key: String, val value: String, val decidedAt: String, val reason: String)

@Serializable
data class PeqModel(
    val vendorSpec: PeqBounds? = null,
    val stored: PeqBounds,
    val acoustic: AcousticModel,
    val wireEncoding: WireEncodingSpec,
    val appPolicy: List<PolicyOverride>,
    val unknown: Set<String>,
)

@Serializable
enum class TransportKind {
    @SerialName("usb-hid") USB_HID,
    @SerialName("bt-rfcomm") BT_RFCOMM,
    @SerialName("ble-gatt") BLE_GATT,
}

@Serializable
data class UsbIdSpec(
    val vid: Int,
    val pid: Int,
    val productName: String? = null,
    val nameAliases: Set<String> = emptySet(),
    val matchByName: Boolean = false,
    val readOnly: Boolean = false,
)

@Serializable
data class TransportSpec(
    val kind: TransportKind,
    val stage: Stage,
    val readOnly: Boolean,
    val usb: UsbIdSpec? = null,
    val altIds: List<UsbIdSpec> = emptyList(),
    val platformLimits: Map<String, Set<String>> = emptyMap(),
    val idleCloseMs: Int? = null,
)

@Serializable
enum class NamesMode {
    @SerialName("device") DEVICE,
    @SerialName("app") APP,
    @SerialName("none") NONE,
}

@Serializable
data class SlotSpec(
    val user: Set<Int>,
    val stock: Set<Int>,
    val bypass: Set<Int>,
    val labels: Map<Int, String> = emptyMap(),
    val namesMode: NamesMode,
)

@Serializable
data class SettingSpec(
    val id: String,
    val storedWritable: SourcedLimit<Boolean>,
    val acousticVerified: Boolean,
    val quietAudioRequired: Boolean,
    val reconnectsAfterWrite: Boolean,
    /** Whether the standalone operation requests a save. Null leaves this unspecified. */
    val persist: Boolean? = null,
)

@Serializable
enum class WriteMode {
    @SerialName("ram_only") RAM_ONLY,
    @SerialName("explicit_save") EXPLICIT_SAVE,
    @SerialName("save_disconnects") SAVE_DISCONNECTS,
    @SerialName("auto_commit") AUTO_COMMIT,
}

@Serializable
data class PersistenceSpec(val writeMode: WriteMode)

@Serializable
enum class RamWriteStatus {
    @SerialName("unknown") UNKNOWN,
    @SerialName("candidate") CANDIDATE,
    @SerialName("proven") PROVEN,
    @SerialName("disproven") DISPROVEN,
}

@Serializable
enum class AbMode {
    @SerialName("none") NONE,
    @SerialName("ram") RAM,
    @SerialName("slot_opt_in") SLOT_OPT_IN,
}

@Serializable
data class AbSpec(
    val ramWrite: RamWriteStatus, val mode: AbMode, val evidence: String? = null,
    /** RAM A/B: the bands play only after the latch `01 0A`. False: a band frame plays by itself and no latch is ever sent. */
    val latch: Boolean? = null,
)

@Serializable
data class TimingSpec(val minWriteGapMs: Int, val afterSaveMs: Int, val returnWithinMs: Int)

@Serializable
data class TestedEvidence(val hardwareProofs: List<String> = emptyList())

@Serializable
data class DeviceRecord(
    @Required val schemaVersion: Int = 2,
    val id: String,
    val name: String,
    val shortName: String? = null,
    val vendor: String,
    val family: FamilyId,
    val variant: String? = null,
    val stage: Stage,
    val addedAt: String,
    val transports: List<TransportSpec>,
    val peq: PeqModel,
    val slots: SlotSpec,
    val settings: List<SettingSpec>,
    val persistence: PersistenceSpec,
    val ab: AbSpec,
    val timing: TimingSpec,
    val tested: TestedEvidence,
    val driver: JsonObject,
)

/**
 * The DAC takes part of its preamp register into its filters (`acoustic.preampInFront` between 0 and 1: the KEYX), when band 0 is written and at
 * every plug-in. Its send runs muted through states that must not be saved, and register and filters can differ unseen.
 */
val DeviceRecord.takesPreampIn get() = peq.acoustic.preampInFront?.value?.let { it > 0.0 && it < 1.0 } == true
