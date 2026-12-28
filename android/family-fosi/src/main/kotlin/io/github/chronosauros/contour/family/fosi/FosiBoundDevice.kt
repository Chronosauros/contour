package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.*

/** A DS3 enumeration owns exactly one bank. Resolve the literal product string on every attach. */
class FosiBoundDevice internal constructor(
    override val record: DeviceRecord,
    override val uac1: Boolean = false,
    val unit: UnitIdentity = UnitIdentity(record.id, routeId(uac1)),
) : BoundDevice, FosiModelSpec {
    private val route = requireNotNull(record.transports.singleOrNull())
    private val primary = requireNotNull(route.usb)
    private val alternate = requireNotNull(route.altIds.singleOrNull())
    val usb = if (uac1) alternate else primary
    private val driver = record.driver
    private val uac1Spec = driver.field("uac1").jsonObject
    private val layout = driver.field("slotLayout").jsonObject
    private val unused = driver.field("unusedBand").jsonObject
    private val stored = record.peq.stored
    private val preamp = requireNotNull(stored.preamp).value
    override val name = record.name
    override val writesBlocked = route.readOnly || usb.readOnly || !driver.field("hardwareVerified").jsonPrimitive.boolean
    override val eqWrites = !uac1 || uac1Spec.field("eqWrites").jsonPrimitive.boolean
    override val verifiedSettings = record.settings.filter { it.storedWritable.value }.map { it.id }.toSet()
    override val bandCount = if (uac1) uac1Spec.number("bands") else stored.bands.value
    override val minFrequencyHz = stored.freqHz.value.min
    override val maxFrequencyHz = stored.freqHz.value.max
    override val minGainDb = stored.gainDb.value.min
    override val maxGainDb = stored.gainDb.value.max
    override val minQ = stored.q.value.min
    override val maxQ = stored.q.value.max
    override val preampMinDb = preamp.min.toInt()
    override val preampMaxDb = preamp.max.toInt()
    override val slotsTotal = layout.number("total")
    override val slotsPredefined = layout.number("predefined")
    override val userSlots = record.slots.user.sorted()
    override val defaultUserSlot = 7
    override val slotLabels = record.slots.labels
    override val presetsVerified = true // 2026-12-12 DS3 runs -60 and -72
    override val selectableStockSlots get() = pickerSlots(simulated = false).toSet() - userSlots.toSet()
    override val renameVerified = false
    override val minFirmware = driver.field("minFirmware").jsonArray.map { it.jsonPrimitive.int }
    override val bandwidth = driver.field("bandwidthField").jsonPrimitive.double
    override val shelfNativeQ = driver.field("shelfNativeQ").jsonPrimitive.double
    override val shelfWantedQ = requireNotNull(stored.shelfQ).value.min
    override val unusedQ = unused.field("q").jsonPrimitive.double
    override val flatFrequenciesHz = driver.field("flatFrequenciesHz").jsonArray.map { it.jsonPrimitive.double }
    override val nameBytes = driver.number("nameBytes")
    // v2 timing retains the write gap. The other DS3 host delays are from the proven pacing table.
    override val replyAttempts = 6
    override val writeGapMs = record.timing.minWriteGapMs.toLong()
    override val afterSelectMs = 50L
    override val afterSwitchMs = 50L
    override val afterGainMs = 20L
    override val typeCodes = mapOf(
        FilterType.ALL_PASS to 1, FilterType.PEAK to 2, FilterType.LOW_PASS to 3,
        FilterType.HIGH_PASS to 4, FilterType.BAND_PASS to 5, FilterType.BAND_STOP to 6,
        FilterType.NOTCH to 7, FilterType.LOW_SHELF to 9, FilterType.HIGH_SHELF to 10,
    )

    init {
        require(record.id == "fosi-audio-ds3" && record.family == FamilyId.FOSI && record.variant == null)
        require(unit.recordId == record.id && unit.routeId == routeId(uac1))
        require(route.kind == TransportKind.USB_HID)
        require(primary.vid == 0x152A && primary.pid == 0x889B && alternate.vid == 0x20B1 && alternate.pid == 0x80D5)
        require(listOf(primary, alternate).all { it.matchByName && it.productName == "Fosi Audio DS3" && it.nameAliases.isEmpty() })
        require(driver.number("reportId") == FosiCodec.REPORT_ID && driver.number("reportBytes") == 64 &&
            driver.number("payloadBytes") == FosiCodec.PAYLOAD_BYTES && driver.field("replyCommandByte") == JsonPrimitive("0x77"))
        require(driver.field("transport") == JsonPrimitive("output-report-feature-reply"))
        require(uac1Spec.number("bands") == 8 && uac1Spec.number("hidInterface") == 2 && stored.bands.value == 32)
        require(!uac1Spec.field("eqWrites").jsonPrimitive.isString)
        require(minFirmware == listOf(1, 4, 15) && nameBytes == 16 && slotsTotal == 10 && slotsPredefined == 7)
        require(userSlots == listOf(7, 8, 9) && record.slots.stock == (0..6).toSet() && record.slots.bypass.isEmpty())
        require(preamp == RangeBounds(-50.0, 0.0, 1.0) && stored.preampWholeDb?.value == true)
        require(stored.freqHz.value == RangeBounds(20.0, 20000.0) && stored.gainDb.value == RangeBounds(-30.0, 30.0))
        require(stored.q.value == RangeBounds(0.1, 20.0) && stored.types.value == types)
        require(stored.shelfGainDb?.value == stored.gainDb.value)
        require(stored.shelfQ?.value == RangeBounds(0.71, 0.71) && shelfNativeQ == 0.7071)
        require(unused.number("type") == 0 && unusedQ == 0.707 && unused.field("gainDb").jsonPrimitive.double == 0.0)
        require(bandwidth == 1.0 && unused.field("bandwidth").jsonPrimitive.double == bandwidth)
        require(flatFrequenciesHz.size == 32 && flatFrequenciesHz.all { it in minFrequencyHz..maxFrequencyHz })
        require(record.persistence.writeMode == WriteMode.AUTO_COMMIT && writeGapMs in 20..Int.MAX_VALUE.toLong())
        require(record.settings.all { !it.storedWritable.value || it.reconnectsAfterWrite == (it.id in departures) })
    }

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): FosiBoundDevice {
        val match = requireNotNull(listOf(primary, alternate).singleOrNull {
            it.vid == vid && it.pid == pid && it.productName == productName
        }) { "Not a DS3 USB identity" }
        val mode = match == alternate
        return FosiBoundDevice(record, mode, UnitIdentity(record.id, routeId(mode), serial))
    }

    /** Supply to WriteGuard before the one terminal Output. Verify on the returned enumeration. */
    fun settingDeparture(id: String, value: Int, slot: Int): Departure.Planned {
        require(slot in userSlots || slot in record.slots.stock)
        require(id in departures && allowsSetting(id))
        FosiCodec.requireSendable(this, FosiCodec.modeWrite(id, value, 0).payload)
        val next = if (id == FosiSettings.GAME || value == 1) alternate else primary
        val matcher = RouteMatcher(record.id, setOf(routeId(next == alternate)), setOf(next.vid to next.pid))
        return Departure.Planned(setOf(matcher), record.timing.returnWithinMs,
            ExpectedState(slot, WriteGuard.settingFingerprint(id, value)))
    }

    private companion object {
        val departures = setOf(FosiSettings.GAME, FosiSettings.USB_MODE)
        fun routeId(uac1: Boolean) = if (uac1) "usb-hid-uac1" else "usb-hid"
        fun JsonObject.field(key: String) = requireNotNull(get(key)) { "Missing DS3 $key" }
        fun JsonObject.number(key: String) = field(key).jsonPrimitive.int
    }
}
