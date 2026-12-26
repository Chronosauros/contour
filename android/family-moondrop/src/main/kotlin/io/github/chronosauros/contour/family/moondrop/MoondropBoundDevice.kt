package io.github.chronosauros.contour.family.moondrop

import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.sqrt

/** Only the two documented variants. A shared HID ID is not a shared DSP contract. */
class MoondropBoundDevice internal constructor(
    override val record: DeviceRecord,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
) : BoundDevice, MoondropModelSpec {
    private val route = requireNotNull(record.transports.singleOrNull())
    val usb = requireNotNull(route.usb)
    private val stored = record.peq.stored
    private val wire = record.peq.wireEncoding
    private val acoustic = record.peq.acoustic
    override val freedspMini = record.id == "moondrop-freedsp-mini"
    override val productName = requireNotNull(usb.productName)
    override val productIds = setOf(usb.pid)
    override val reportId = MoondropCodec.REPORT_ID
    override val reportBytes = 64
    override val writesBlocked = route.readOnly || usb.readOnly
    override val hardwareVerified = !freedspMini
    override val writableIndex = 7
    override val writableIndexes = record.slots.user
    override val bandCount = stored.bands.value
    override val types = stored.types.value
    override val nativeTypes = MoondropCodec.TYPES.filterValues { it in types }.keys
    override val minGainDb = stored.gainDb.value.min
    override val maxGainDb = stored.gainDb.value.max
    override val minQ = stored.q.value.min
    override val maxQ = stored.q.value.max
    override val minFrequencyHz = stored.freqHz.value.min
    override val maxFrequencyHz = stored.freqHz.value.max
    override val preGainMinDb = requireNotNull(stored.preamp).value.min
    override val preGainMaxDb = requireNotNull(stored.preamp).value.max
    override val globalGainMinDb = if (freedspMini) 0.0 else -18.0
    override val globalGainMaxDb = 0.0
    override val wrapQ30 = wire.wrapQ30?.value ?: false
    override val qShelfFallback = wire.qShelfFallback?.value ?: false
    override val shelfQScale = wire.shelfQScale?.value ?: 1.0
    // Mini's slope is the vendor wire convention. Its acoustic response remains unknown.
    override val shelfForm = if (freedspMini) ShelfForm.SLOPE else ShelfForm.Q
    override val curveRateHz = acoustic.curveRateHz?.value ?: Dsp.FS

    init {
        require(record.family == FamilyId.MOONDROP && record.variant == null && record.vendor == "Moondrop")
        require(freedspMini || record.id == "moondrop-dawn-pro-2")
        require(unit.recordId == record.id && unit.routeId == "usb-hid")
        require(route.kind == TransportKind.USB_HID && route.altIds.isEmpty())
        require(route.stage == record.stage && record.stage == Stage.STABLE)
        require(usb.copy(readOnly = false) == if (freedspMini) UsbIdSpec(0x35D8, 0x98D4, "FreeDSP Mini")
            else UsbIdSpec(0x35D8, 0x011D, "DAWN PRO2", matchByName = true))
        require(record.name == if (freedspMini) "Moondrop FreeDSP Mini" else "Moondrop Dawn Pro 2")
        with(record.driver) {
            require(get("reportId") == JsonPrimitive(reportId) && get("reportBytes") == JsonPrimitive(reportBytes))
            require(get("peqBank") == JsonPrimitive(writableIndex) && get("writeLenByte") == JsonPrimitive(33))
            require(get("designRateHz") == JsonPrimitive(96000))
            require(get("preGainRegister") == JsonPrimitive("0x23") && get("eqIndexRegister") == JsonPrimitive("0x0F"))
            require(get("saveEqCommand") == JsonPrimitive("0x01") && get("saveOffsetsCommand") == JsonPrimitive("0x04"))
            require(get("globalGainRegister") == JsonPrimitive(if (freedspMini) "unknown" else "0x03"))
            require(get("preampRegister") == JsonPrimitive("unknown"))
            require(get("enableAfterWrite") == if (freedspMini) JsonPrimitive("unknown") else JsonPrimitive(true))
        }
        require(record.persistence.writeMode == WriteMode.EXPLICIT_SAVE)
        require(record.ab.mode == AbMode.NONE && record.ab.ramWrite == RamWriteStatus.UNKNOWN)
        require(record.timing == TimingSpec(if (freedspMini) 25 else 35, 200, 0))
        require(writableIndexes == if (freedspMini) setOf(7) else setOf(7, 9))
        require(record.slots.stock == if (freedspMini) (0..4).toSet() else emptySet<Int>())
        require(record.slots.bypass.isEmpty() && record.slots.namesMode == NamesMode.NONE)
        require(bandCount == 8 && stored.freqHz.value == RangeBounds(20.0, 20000.0))
        require(stored.q.value == RangeBounds(0.1, 10.0) && stored.shelfGainDb == null)
        require(stored.gainDb.value == RangeBounds(if (freedspMini) -12.0 else -18.0, 12.0))
        require(stored.preamp?.value == RangeBounds(if (freedspMini) -30.0 else -128.0, 0.0, 0.1))
        require(stored.preampWholeDb?.value == false)
        require(wire.shelfGainScale == null && wire.qHighShelfFallback == null)
        if (freedspMini) {
            require(types == setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF) && stored.shelfQ == null)
            require(!wrapQ30 && !qShelfFallback && shelfQScale == 1.0)
            require(acoustic.dspExecution.value == DspExecution.UNKNOWN &&
                acoustic.dspExecution.origin == LimitOrigin.UNVERIFIED_TEMPLATE)
            require(acoustic.shelfForm == null && acoustic.qScale == null && acoustic.designRateHz == null)
            require(stored.gainDb.origin == LimitOrigin.UNVERIFIED_TEMPLATE &&
                stored.preamp?.origin == LimitOrigin.UNVERIFIED_TEMPLATE)
        } else {
            require(types == MoondropCodec.TYPES.values.toSet())
            require(wrapQ30 && qShelfFallback && shelfQScale == sqrt(2.0))
            require(stored.shelfQ?.value == RangeBounds(minQ / shelfQScale, maxQ / shelfQScale))
            require(acoustic.dspExecution.value == DspExecution.REGISTERS)
            require(acoustic.shelfForm?.value == ShelfForm.Q && acoustic.qScale?.value == 1.0)
            require(acoustic.designRateHz?.value == 48000.0)
            require(listOf(wire.wrapQ30, wire.qShelfFallback, wire.shelfQScale, acoustic.dspExecution,
                acoustic.shelfForm, acoustic.designRateHz).all { it?.origin == LimitOrigin.MEASURED })
        }
        val rows = if (freedspMini) setOf("eq-index", "pre-gain") else setOf("eq-index", "global-gain", "pre-gain")
        require(record.settings.size == rows.size && record.settings.map { it.id }.toSet() == rows)
        for (row in record.settings) {
            val writable = !freedspMini && row.id == "pre-gain"
            require(row.storedWritable.value == writable && !row.reconnectsAfterWrite && !row.quietAudioRequired)
            require(if (writable) row.persist == false else row.persist != true)
        }
    }

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): MoondropBoundDevice {
        require(vid == usb.vid && pid == usb.pid && (!usb.matchByName || productName == usb.productName))
        return MoondropBoundDevice(record, unit.copy(serial = serial))
    }
}
