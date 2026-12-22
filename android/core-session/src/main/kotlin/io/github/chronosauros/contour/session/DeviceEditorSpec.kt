package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import kotlin.math.*

/** A view of one transport, with no link or authority to write. */
class DeviceEditorSpec internal constructor(
    val record: DeviceRecord,
    val routeId: String,
    override val caps: DeviceCapabilities,
    val preampMin: Double,
    val preampMax: Double,
    val hasPreamp: Boolean,
    val preampLabel: String,
    val perSlot: Boolean,
    val nameLength: Int,
    val takesVolumeTrim: Boolean,
    val settings: List<EditorSetting>,
    val info: List<EditorInfo>,
    val settingsPreview: Map<String, Int>,
    val soundbloomsSlug: String?,
    val reset: ResetPolicy,
    private val conflict: (String, Int) -> String?,
    private val codecQ: ((Double) -> Boolean)?,
    private val rules: RegisterPreamp?,
    private val validate: DeviceEditorSpec.(Profile) -> List<String>,
) : EqFitTarget {
    val soundbloomsUrl = soundbloomsSlug?.let { SoundbloomsLinks.dac(it) }
    val recordId get() = record.id
    val preampStep = if (caps.preampWholeDb) 1.0 else 0.1
    val usesWalkPlayRules get() = rules != null
    override val highShelfStepDb = preampStep.takeIf { rules?.emulatesShelf == true }

    fun switchesOff(id: String, value: Int) = conflict(id, value)
    override fun acceptsQ(type: FilterType, q: Double) = codecQ?.invoke(q) ?: caps.acceptsQ(type, q)
    fun qRange(type: FilterType) = caps.qRange(type)
    fun heldPreamp(db: Double) = if (preampStep == 0.1) db else Preamp.floorTo(db, preampStep)
    fun shelfOffset(bands: List<Band>) = rules?.offset(bands) ?: 0.0
    fun preampFits(bands: List<Band>, db: Double) = rules?.fits(bands, db)
        ?: (!hasPreamp || db.isFinite() && db in preampMin..preampMax)
    fun preampRefusal(bands: List<Band>, db: Double) = rules?.refusal(bands, db)
    fun autoRefusal(bands: List<Band>) = rules?.autoRefusal(bands)
    fun manualForAuto(bands: List<Band>) = rules?.manualForAuto(bands)
    override fun shownPreamp(profile: Profile) = if (!hasPreamp) 0.0 else
        rules?.shown(profile) ?: profile.effectivePreampDb(shelfForm)
    override fun issues(profile: Profile) = validate(profile)
    fun invalidEqHeadline(profile: Profile, reasons: List<String> = issues(profile)) =
        caps.invalidEqHeadline(profile, reasons, ::acceptsQ)

    /** MAX VOLUME is applied only after the profile's own plan has been accepted. */
    fun trimmed(profile: Profile, cut: Int): Profile? {
        if (!takesVolumeTrim || cut !in preampMin.toInt()..0) return null
        val register = rules?.registerForSend?.invoke(profile) ?: return null
        val stored = if (cut == 0) register else maxOf(preampMin.toInt(), minOf(0, register) + cut)
        return profile.copy(preampDb = stored - shelfOffset(profile.bands))
    }
}

data class ResetPolicy(val offered: Boolean = false, val proven: Boolean = false, val enabled: Boolean = false)

/** Whole-dB register policy. The acoustic shelf offset belongs only to emulated shelves. */
internal class RegisterPreamp(
    val min: Int,
    val max: Int,
    val emulatesShelf: Boolean,
    val explicitNonFiniteError: Boolean,
    val offset: (List<Band>) -> Double,
    val auto: (List<Band>) -> Int,
    val autoRefusal: (List<Band>) -> String?,
    val registerForSend: (Profile) -> Int?,
    val insideEq: ((List<Band>) -> Double?)?,
) {
    private fun accepts(register: Double) = register.isFinite() &&
        floor(register + 1e-6) in min.toDouble()..max.toDouble()

    fun fits(bands: List<Band>, db: Double) = accepts(db + offset(bands))

    fun refusal(bands: List<Band>, db: Double): String? {
        if (fits(bands, db)) return null
        if (explicitNonFiniteError && !db.isFinite()) return "Preamp $db dB is not a number"
        val hs = offset(bands)
        val head = "Preamp ${dbText(db) { !fits(bands, it) }} dB"
        if (!emulatesShelf || !db.isFinite()) return "$head outside $min..$max dB policy"
        if (hs == 0.0) return "$head outside $min..$max dB range"
        return "$head needs device preamp ${dbText(db + hs) { !accepts(it) }} dB " +
            "(HIGH SHELF adjustment ${if (hs > 0) "+" else ""}${dbText(hs)} dB), outside $min..$max dB range"
    }

    private fun register(bands: List<Band>, db: Double?) =
        (if (db == null) auto(bands) else floor(db + offset(bands) + 1e-6).toInt()).coerceIn(min, max)

    fun shown(p: Profile): Double {
        if (insideEq == null) return register(p.bands, p.preampDb) - offset(p.bands)
        return p.preampDb?.let { floor(it + 1e-6).coerceIn(min.toDouble(), max.toDouble()) }
            ?: minOf(0.0, requireNotNull(insideEq(p.bands)) { "AUTO preamp needs a finite response" })
    }

    fun manualForAuto(bands: List<Band>): Double? {
        if (insideEq != null) return insideEq(bands)?.let { Preamp.floorTo(minOf(0.0, it), 1.0) }
        val value = runCatching { register(bands, null) }.getOrNull() ?: return null
        val hs = offset(bands)
        val first = ceil((value - hs - 1e-6) * 10).toLong()
        for (n in first..first + 3) if (floor(n / 10.0 + hs + 1e-6).toInt() == value) return n / 10.0
        return null
    }
}

/** Cache by editor variant, never by unit identity. No connection or read state is retained. */
class DeviceEditors(private val catalog: DeviceCatalog, private val channel: ReleaseChannel,
                    private val overlay: () -> RuntimeDeviceOverlay? = { null }) {
    private val cache = mutableMapOf<Pair<String, String>, DeviceEditorSpec>()
    val default get() = get("crinear-protocol-micro")
    fun forBound(device: BoundDevice, routeId: String = "usb-hid"): DeviceEditorSpec {
        val record = device.record
        if (record.id.startsWith("user-added:")) return forRecord(record, routeId)
        require(ChannelPolicy.allows(record.stage, channel))
        return Families.editor(device, routeId, channel, catalog.presentation(record.id))
    }

    fun forRecord(record: DeviceRecord, routeId: String = "usb-hid"): DeviceEditorSpec {
        if (!record.id.startsWith("user-added:")) return forBound(catalog.bind(record, channel), routeId)
        val spec = find(record.id, routeId, record.transports.single().readOnly)
        require(spec != null && spec.record == record) { "Unregistered addition" }
        return spec
    }

    fun find(id: String, routeId: String = "usb-hid", readOnly: Boolean = false): DeviceEditorSpec? {
        val entry = catalog.entry(id) ?: run {
            val added = overlay() ?: return null
            if (added.channel != channel || added.catalog !== catalog || routeId != "usb-hid" ||
                added.record(id, readOnly) == null) return null
            return Families.editor(added.bind(id, readOnly), routeId, channel, CatalogPresentation(), userAdded = true)
        }
        if (!ChannelPolicy.allows(entry.stage, channel)) return null
        return cache.getOrPut(id to routeId) {
            forRecord(catalog.record(id), routeId)
        }
    }

    operator fun get(id: String, routeId: String = "usb-hid") = requireNotNull(find(id, routeId)) { id }
}
