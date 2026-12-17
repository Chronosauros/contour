package io.github.chronosauros.contour.family.moondropgen1

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.JsonPrimitive

class Gen1BoundDevice internal constructor(
    override val record: DeviceRecord,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
) : BoundDevice, Gen1ModelSpec {
    private val dusk = record.id == "moondrop-dusk"
    private val route = requireNotNull(record.transports.singleOrNull())
    val usb = requireNotNull(route.usb)
    private val stored = record.peq.stored
    override val name = record.name
    override val writeOn = !route.readOnly && !usb.readOnly
    override val bandCount = stored.bands.value
    override val minGainDb = stored.gainDb.value.min
    override val maxGainDb = stored.gainDb.value.max
    override val minQ = stored.q.value.min
    override val maxQ = stored.q.value.max
    override val minFrequencyHz = stored.freqHz.value.min
    override val maxFrequencyHz = stored.freqHz.value.max
    override val types = stored.types.value
    override val presetLabels = record.slots.labels
    override val customIndex = 0

    // The v2 projection omits slots.factoryBank and pacing.afterSelectMs. See the two
    // individual factory reads (DUSK-SP run 01, MAY issue #26) and the RAM select protocol.
    override val factoryFrequenciesHz = List(9) { if (dusk && it == 0) 300 else (it + 1) * 500 }
    override val factoryType = if (dusk) FilterType.PEAK else FilterType.LOW_SHELF
    override val factoryQ = 1.0
    override val writeGapMs = record.timing.minWriteGapMs.toLong()
    override val afterCommitMs = record.timing.afterSaveMs.toLong()
    override val afterSelectMs = 12L

    init {
        require(record.family == FamilyId.MOONDROP_GEN1 && record.variant == null)
        require(dusk || record.id == "moondrop-may")
        require(unit.recordId == record.id && unit.routeId == "usb-hid")
        require(route.kind == TransportKind.USB_HID && route.altIds.isEmpty())
        require(usb == if (dusk) UsbIdSpec(0x35D8, 0x1499, "DUSK-SP", matchByName = true)
            else UsbIdSpec(0x35D8, 0x1497, "MAY", matchByName = true))
        require(route.stage == record.stage && record.stage == Stage.STABLE)
        require("no-write" in route.platformLimits["web"].orEmpty())
        with(record.driver) {
            require(get("transport") == JsonPrimitive("control-pipe"))
            require(get("reportId") == JsonPrimitive(Gen1Codec.REPORT_ID))
            require(get("reportBytes") == JsonPrimitive(Gen1Codec.PAYLOAD_BYTES + 1))
            require(get("customIndex") == JsonPrimitive(customIndex))
            require(get("readPresetCommand") == JsonPrimitive("0x5a") && get("readBandCommand") == JsonPrimitive("0xdd"))
            require(get("writeCommand") == JsonPrimitive("0xdc") && get("commitCode") == JsonPrimitive("0xff"))
            require(get("coefficientScaleBits") == JsonPrimitive(22))
            require(get("hardwareVerified") == JsonPrimitive(true))
            require(get("restartsAfterCommit") == if (dusk) JsonPrimitive(true) else JsonPrimitive("unknown"))
        }
        require(record.slots.user == setOf(0) && record.slots.stock == (1..5).toSet())
        require(record.slots.bypass.isEmpty() && presetLabels.keys == (0..5).toSet())
        require(bandCount == 9 && stored.preamp == null && types == Gen1Codec.TYPES.values.toSet())
        require(stored.freqHz.value == RangeBounds(20.0, 20000.0))
        require(stored.gainDb.value == RangeBounds(-12.0, 12.0, 1.0))
        require(stored.q.value == RangeBounds(0.2, 10.0, 1.0 / 256))
        require(stored.shelfQ == null && stored.shelfGainDb == null)
        val origin = if (dusk) LimitOrigin.READBACK else LimitOrigin.UNVERIFIED_TEMPLATE
        require(listOf(stored.types, stored.freqHz, stored.gainDb, stored.q).all { it.origin == origin })
        require(record.peq.acoustic.shelfForm?.value == ShelfForm.SLOPE)
        require(record.peq.acoustic.dspExecution.value == if (dusk) DspExecution.COEFFICIENTS else DspExecution.UNKNOWN)
        val preset = requireNotNull(record.settings.singleOrNull())
        require(preset.id == "preset" && preset.storedWritable.value == dusk && !preset.reconnectsAfterWrite)
        require(record.persistence.writeMode == WriteMode.SAVE_DISCONNECTS)
        require(record.ab.mode == AbMode.NONE && record.ab.ramWrite == RamWriteStatus.UNKNOWN)
        require(writeGapMs >= 6 && afterCommitMs >= 10 && record.timing.returnWithinMs > 0)
    }

    // Only the DUSK record publishes the curves playing at indices 1..5.
    internal val presets = publishedPresets(record).also {
        require(it.keys == if (dusk) record.slots.stock else emptySet())
    }

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): Gen1BoundDevice {
        require(vid == usb.vid && pid == usb.pid && productName == usb.productName)
        return Gen1BoundDevice(record, unit.copy(serial = serial))
    }
}
