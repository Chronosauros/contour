package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import kotlinx.serialization.json.*

/**
 * The Fosi Audio C1: one USB identity, ten working modes and the maker's factory modes behind them. Identity, ranges, firmware
 * floor and mode counts all come from the record. Nothing of the DS3 applies here: no [FosiModelSpec], no DS3 frame.
 */
class C1BoundDevice internal constructor(
    override val record: DeviceRecord,
    val unit: UnitIdentity = UnitIdentity(record.id, ROUTE_ID),
) : BoundDevice {
    private val route = requireNotNull(record.transports.singleOrNull())
    val usb: UsbIdSpec = requireNotNull(route.usb)
    private val driver = record.driver
    private val modes = driver.field("modes").jsonObject
    private val unused = driver.field("unusedBand").jsonObject
    private val stored = record.peq.stored
    private val preamp = requireNotNull(stored.preamp).value

    val name = record.name
    val writesBlocked = route.readOnly || usb.readOnly || !driver.field("hardwareVerified").jsonPrimitive.boolean
    val bandCount = stored.bands.value
    val frequencyHz = stored.freqHz.value
    val gainDb = stored.gainDb.value
    val q = stored.q.value
    val types = stored.types.value
    val preampMinDb = preamp.min
    val preampMaxDb = preamp.max
    val preampStepDb = preamp.step ?: 0.1
    val minFirmware = driver.numbers("minFirmware")
    val userModes = modes.number("user")
    val factoryModes = modes.number("factory")
    private val factoryFirst = modes.number("factoryFirst")
    private val factoryFirstFromSplit = modes.number("factoryFirstFromSplit")
    private val splitFirmware = modes.numbers("splitFirmware")
    /** Every wire mode number a read may name, on either firmware layout. */
    val wireModes = maxOf(factoryFirst, factoryFirstFromSplit) + factoryModes
    /** The switch for `C8`: the unit keeps the switches per mode, and the maker's page puts that record back when it connects. */
    val modeSave = driver.field("modeSave").jsonPrimitive.boolean
    val unusedFrequencyHz = unused.field("freqHz").jsonPrimitive.double
    val unusedQ = unused.field("q").jsonPrimitive.double
    val nameBytes = driver.number("nameBytes")
    val volumeMax = driver.number("volumeMax")
    val micMax = driver.number("micMax")
    val replyAttempts = driver.number("replyAttempts")
    /** The quiet time after a write before the read that checks it: a write gets no reply. */
    val writeGapMs = record.timing.minWriteGapMs.toLong()
    /** How long the switches may still read their old state after a send that changed bands. */
    val gateWaitMs = driver.number("gateWaitMs").toLong()
    /** After a plug-in the unit answers with defaults for a while. */
    val bootWaitMs = driver.number("bootWaitMs").toLong()
    val verifiedSettings = record.settings.filter { it.storedWritable.value }.map { it.id }.toSet()

    init {
        require(record.family == FamilyId.FOSI && record.variant == null)
        require(route.kind == TransportKind.USB_HID && usb.matchByName && !usb.productName.isNullOrBlank() && route.altIds.isEmpty())
        require(driver.number("reportId") == FosiCodec.REPORT_ID && driver.number("payloadBytes") == FosiCodec.PAYLOAD_BYTES &&
            driver.number("reportBytes") == FosiCodec.PAYLOAD_BYTES + 1)
        require(driver.field("transport") == JsonPrimitive("output-report-feature-reply"))
        // The record's user slots are the wire modes; its stock slots number the factory modes from there on.
        require(record.slots.user == (0 until userModes).toSet() && record.slots.bypass.isEmpty())
        require(record.slots.stock.isEmpty() || record.slots.stock == (userModes until userModes + factoryModes).toSet())
        require(record.persistence.writeMode == WriteMode.AUTO_COMMIT && record.ab.mode == AbMode.NONE)
        require(bandCount > 0 && types.all { it in C1Codec.typeCodes } && writeGapMs > 0 && gateWaitMs > 0)
        require(record.settings.none { it.reconnectsAfterWrite })
    }

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): C1BoundDevice {
        require(vid == usb.vid && pid == usb.pid && productName != null &&
            (productName == usb.productName || productName in usb.nameAliases)) { "Not a $name USB identity" }
        return C1BoundDevice(record, UnitIdentity(record.id, ROUTE_ID, serial))
    }

    private fun factoryBase(firmware: FosiCodec.Firmware) =
        if (firmware.atLeast(splitFirmware)) factoryFirstFromSplit else factoryFirst

    /** The app's slot of a wire mode: a working mode, a factory mode, else null (the library modes of 1.3.0 and newer). */
    fun slotOf(mode: Int, firmware: FosiCodec.Firmware): Int? {
        if (mode in 0 until userModes) return mode
        val index = mode - factoryBase(firmware)
        return if (index in 0 until factoryModes && userModes + index in record.slots.stock) userModes + index else null
    }

    fun slotLabel(slot: Int): String = record.slots.labels[slot] ?: "slot $slot"

    fun acceptsType(type: FilterType) = type in types

    fun firmwareRefusal(firmware: FosiCodec.Firmware): String? =
        if (firmware.atLeast(minFirmware)) null
        else "Update this ${record.shortName ?: name} from firmware ${firmware.text} to ${minFirmware.joinToString(".")} " +
            "at cc.fosiaudio.com: until then Contour only reads it"

    companion object {
        const val RECORD_ID = "fosi-audio-c1"
        private const val ROUTE_ID = "usb-hid"
        private fun JsonObject.field(key: String) = requireNotNull(get(key)) { "Missing C1 $key" }
        private fun JsonObject.number(key: String) = field(key).jsonPrimitive.int
        private fun JsonObject.numbers(key: String) = field(key).jsonArray.map { it.jsonPrimitive.int }
    }
}
