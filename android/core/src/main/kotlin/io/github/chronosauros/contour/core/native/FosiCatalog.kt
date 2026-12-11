package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.devices.FosiData
import io.github.chronosauros.contour.core.devices.GeneratedDevices

/**
 * The Fosi Audio DS3 (152A:889B), from its record (`devices/fosi-audio-ds3.json`, via [GeneratedDevices]): the one model of the `fosi` family. Report 1, 63 payload bytes (`77 CMD ...`, float32, little
 * endian); a command goes out as an Output report and its reply is read with GET_REPORT Feature ([FosiCodec], [FosiSession]); the sources are the maker's web app, devicePEQ and the unit's own reads
 * (`research/protocol/PROTOCOL.md`, "Fosi Audio DS3"). Three user slots (7, 8 and 9: Custom1-3) of 32 bands each; the factory presets 0-6 are never written.
 */
object FosiCatalog {
    private val ds3Data: FosiData = GeneratedDevices.FOSI_AUDIO_DS3
    /** Fosi's VID, which Topping shares: the PID and the USB product name decide ([find]). */
    const val VENDOR_ID = GeneratedDevices.FOSI_AUDIO_DS3_VENDOR_ID
    const val REPORT_ID = 1
    /** The Output, Input and Feature report 1 of the unit: 63 bytes after the ID, 64 with it (the HID report descriptor read on a DS3, 11.12.2026). */
    const val PAYLOAD_BYTES = 63
    const val REPORT_BYTES = 64

    /**
     * THE write switch of the Fosi Audio DS3: true = the app and the bench send an EQ (the allow-list of [FosiCodec.isAllowed]: bands, overall gain and name, slot select, EQ switch, digital filter and LED of a user slot's
     * unit), false = every frame that changes anything is refused before it reaches the port and the DS3 is read only in every build. Nothing has been written to a DS3 yet (dac-lab step 1): it is true on the branch
     * that carries the driver, the release decides. A true switch still waits for the record: with `driver.hardwareVerified` false a release build reads the DS3 only ([Model.writesInRelease]); a review build writes it.
     */
    const val DS3_WRITE = true

    /** The text a refused write says while [DS3_WRITE] is false. */
    const val READ_ONLY_TEXT = "Fosi Audio DS3 is read only: Contour sends nothing to it in this build"

    /** One Fosi model. The four constructor properties are what the golden dumps; the rest of the record is reached through [data]. */
    data class Model(
        val productName: String,
        val productIds: Set<Int>,
        val reportBytes: Int,
        /** True once a unit has taken an EQ write from the phone app and read it back (`driver.hardwareVerified` of the record): until then a release only reads it. */
        val hardwareVerified: Boolean,
        /**
         * A PEAK is written as this native code instead of the record's (null = the record's, 2): the bench's `--fosi-peak8` (constant Q, code 8) for the acoustic test that compares the two codes. Never set by the app. A read maps both
         * [PEAK_CODES] to PEAK whatever this says.
         */
        val peakAs: Int? = null,
    ) {
        init { require(peakAs == null || peakAs in PEAK_CODES) { "A PEAK is written as code ${PEAK_CODES.joinToString(" or ")}, not $peakAs" } }
        internal val data: FosiData get() = ds3Data
        /** This model with PEAK written as [code] (see [peakAs]); only the bench asks. */
        fun withPeakAs(code: Int): Model = copy(peakAs = code)
        val name: String get() = data.name
        val vendorId: Int get() = data.vendorId
        val bandCount: Int get() = data.bands
        val minGainDb: Double get() = data.gainMinDb
        val maxGainDb: Double get() = data.gainMaxDb
        val minQ: Double get() = data.qMin
        val maxQ: Double get() = data.qMax
        val minFrequencyHz: Double get() = data.freqMinHz
        val maxFrequencyHz: Double get() = data.freqMaxHz
        /** The types Contour offers and the code the unit gets for each (the record's `peq.types`). */
        val typeCodes: Map<FilterType, Int> get() = if (peakAs == null) data.typeCodes else data.typeCodes.mapValues { (t, c) -> if (t == FilterType.PEAK) peakAs else c }
        val types: Set<FilterType> get() = data.typeCodes.keys
        /** How the DS3 builds a shelf (record `peq.shelfForm`): what the graph draws and AUTO preamp computes; the registers never follow it. */
        val shelfForm: io.github.chronosauros.contour.core.ShelfForm get() = data.shelfForm
        /** The type a code reads back as, or null for a code the record does not offer (off, all-pass, band-pass, band-stop, notch or anything else). Both peak codes (2, and 8 the constant-Q peak) read as PEAK. */
        fun typeOf(code: Int): FilterType? = data.typeCodes.entries.firstOrNull { it.value == code }?.key ?: if (code in PEAK_CODES) FilterType.PEAK else null
        /** The overall gain register, whole dB (the record's `preamp.db`; Contour's own floor of -30 dB applies on top). */
        val preampMinDb: Int get() = data.preampMinDb
        val preampMaxDb: Int get() = data.preampMaxDb
        /** The unit must say it has [slotsTotal] slots, [slotsPredefined] of them factory presets, before a slot is written. */
        val slotsTotal: Int get() = data.slotsTotal
        val slotsPredefined: Int get() = data.slotsPredefined
        /** The user slots (7, 8, 9), the one a write goes to when nothing else is chosen, and the names of every slot. */
        val userSlots: List<Int> get() = data.userSlots
        val defaultUserSlot: Int get() = data.defaultUserSlot
        val slotLabels: Map<Int, String> get() = data.slotLabels
        fun slotName(slot: Int): String = slotLabels[slot] ?: "slot $slot"
        /** The firmware (major, minor, patch) from which a user slot has [bandCount] bands. */
        val minFirmware: List<Int> get() = data.minFirmware
        val bandwidth: Double get() = data.bandwidth
        /** The Q a shelf is written with (record `driver.shelfNativeQ`): the unit plays its own Q whatever is sent, so the editor offers [shelfWantedQ] only ([FosiPlay]). */
        val shelfNativeQ: Double get() = data.shelfNativeQ
        val shelfWantedQ: Double get() = data.shelfLimits.qMin
        val unusedQ: Double get() = data.unusedQ
        val flatFrequenciesHz: List<Double> get() = data.flatFrequenciesHz
        val nameBytes: Int get() = data.nameBytes
        val replyWaitMs: Long get() = data.replyWaitMs
        val replyAttempts: Int get() = data.replyAttempts
        val writeGapMs: Long get() = data.writeGapMs
        val afterSelectMs: Long get() = data.afterSelectMs
        val afterSwitchMs: Long get() = data.afterSwitchMs
        val afterGainMs: Long get() = data.afterGainMs
        /** Nothing is sent to this unit: [DS3_WRITE] is false. */
        val writesBlocked: Boolean get() = !DS3_WRITE
        /** Every build writes this unit (the record's `driver.hardwareVerified`); anything else is written by a review build only ([io.github.chronosauros.contour.core.Proven.on]). */
        val writesInRelease: Boolean get() = hardwareVerified
        fun caps(): DeviceCapabilities = DeviceCapabilities(name, vendorId, productIds.min(), bandCount, minGainDb, maxGainDb, minQ, maxQ, minFrequencyHz, maxFrequencyHz, types, true,
            shelfForm = data.shelfForm, shelfQScale = 1.0, peakQScale = 1.0, shelfLimits = data.shelfLimits)
    }

    /** The two native codes of a peak: 2 (peaking, the record's) and 8 (constant Q): the unit's own words are not known to tell which is the plain peak, the first acoustic test decides. */
    val PEAK_CODES: Set<Int> = setOf(2, 8)

    val ds3 = Model(ds3Data.productName, setOf(ds3Data.productId), ds3Data.reportBytes, hardwareVerified = ds3Data.hardwareVerified)
    val models = listOf(ds3)

    /** Exact VID, exact PID and the literal USB product name ("Fosi Audio DS3"): the record's `usb` identity, name match included. A Fosi ZH3 (same PID) and a Topping DX5 II (same VID) are not it. */
    fun find(vendorId: Int, productId: Int, productName: String?): Model? =
        if (GeneratedDevices.FOSI_AUDIO_DS3_USB.matches(vendorId, productId, productName)) ds3 else null
}
