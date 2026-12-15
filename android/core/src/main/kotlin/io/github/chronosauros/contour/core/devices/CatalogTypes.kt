package io.github.chronosauros.contour.core.devices

import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.core.ShelfLimits

/*
 * The plain data the catalog generator (:core:generateDeviceCatalog, android/core/devices.gradle.kts) fills from the device records. The classes are
 * hand-written so the generator emits constructor calls only; the catalogs and drivers read these instead of typing the numbers again.
 * Behaviour stays in the drivers. A value the code uses while its record still says "unknown" is not here: see [PendingRecords].
 */

/** Which lookup of DeviceTarget finds a record: `find` is the 1.5 list (VID:PID only), `findDevice` adds the 1.6 devices (some need the USB product name). */
internal enum class Recognition { FIND, FIND_DEVICE }

/**
 * How a record is found on USB. [productName] is the literal USB product string (null = the record has none); [matchByName] says the name must
 * match as well (the product string or one of [nameAliases], exactly), otherwise VID:PID alone is enough.
 */
internal data class UsbIdentity(
    val recordId: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val matchByName: Boolean,
    val nameAliases: List<String>,
    val recognition: Recognition,
    /** False for an alternate identity (`usb.altIds[].writes`) under which the unit is read and never written (the JIEZI in UAC 1.0). */
    val writes: Boolean = true,
) {
    fun matches(vendorId: Int, productId: Int, productName: String?): Boolean =
        this.vendorId == vendorId && this.productId == productId &&
            (!matchByName || (productName != null && (productName == this.productName || productName in nameAliases)))
}

/** A factory-flat band: a peak at 0 dB, this frequency, this Q (the register Q for the TRN). */
internal data class FlatBand(val freqHz: Int, val q: Double)

/** A stable WalkPlay record (Micro, Max, TRN): the caps, the preamp policy, the factory flat of the spare slots and the read bounds. */
internal data class WalkPlayData(
    val id: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    /** The literal USB product string; null = not recorded. */
    val usbName: String?,
    val schemeNo: Int,
    val reportId: Int,
    /** The length byte of a filter write. */
    val bandLen: Int,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val types: Set<FilterType>,
    /** The register Q of a shelf is the intended Q times this (record `peq.shelfQScale`; the TRN: sqrt(2)); 1.0 = the register is the Q. */
    val shelfQScale: Double,
    /** How the DAC builds a shelf (record `peq.shelfForm`): the Micro plays Contour's coefficient bytes (slope), the Max and the TRN build it from the registers (Q). */
    val shelfForm: ShelfForm,
    /** The rate the DSP runs the coefficients Contour sends at (record `peq.coefficientRateHz`; the Micro: 93 750 Hz, the vendor's tool designs for 96 000). */
    val coefficientRateHz: Double,
    val preampWholeDb: Boolean,
    val preampMinDb: Int,
    val preampMaxDb: Int,
    val factoryFlat: List<FlatBand>,
    /** What a read accepts (the register format, not the editor caps); null = the record gives none and the read is held to the caps. */
    val readBoundsHz: IntRange?,
    val readBoundsDb: ClosedFloatingPointRange<Double>?,
    /** The gain register of a shelf over the gain played (record `peq.shelfGainScale`, optional; the AFUL EMBER-01: 0.5); 1.0 = the register is the gain. */
    val shelfGainScale: Double = 1.0,
    /** The DAC plays the registers and not the coefficient bytes, measured (record `peq.wrapQ30`, optional): a biquad that overflows signed Q30 is sent wrapped instead of refused ([DeviceCapabilities.wrapQ30]). */
    val wrapQ30: Boolean = false,
    val qShelfFallback: Boolean = false,
    val qHighShelfFallback: Boolean = false,
    val shelfQMaxOverride: Double? = null,
) {
    fun caps() = DeviceCapabilities(name, vendorId, productId, bands, gainMinDb, gainMaxDb, qMin, qMax, freqMinHz, freqMaxHz, types, preampWholeDb,
        shelfQScale = shelfQScale, shelfForm = shelfForm, coefficientRateHz = coefficientRateHz, shelfGainScale = shelfGainScale, wrapQ30 = wrapQ30,
        qShelfFallback = qShelfFallback, qHighShelfFallback = qHighShelfFallback, shelfQMaxOverride = shelfQMaxOverride)
}

/** The WalkPlay record of a device Contour only reads (the Echo-A): what its profile and its caps take from the record; the rest is [PendingRecords]. */
internal data class ReadOnlyWalkPlayData(
    val id: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val usbName: String,
    val schemeNo: Int,
    val reportId: Int,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val types: Set<FilterType>,
    /** How the DAC builds a shelf (record `peq.shelfForm`; the Echo-A plays Contour's coefficient bytes like the Micro: slope). */
    val shelfForm: ShelfForm,
    /** The rate the DSP runs the coefficients at (record `peq.coefficientRateHz`), measured on the Echo-A like on the Micro. */
    val coefficientRateHz: Double,
)

/** The Moondrop record (Dawn Pro 2). [offeredTypes] are what Contour offers; [nativeTypes] every code the manufacturer's tool knows (offered and held). */
internal data class MoondropData(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val reportId: Int,
    val reportBytes: Int,
    /** The EQ index the Hub's Write Cfg first frame asks for (record `driver.peqBank`). */
    val writableIndex: Int,
    /** Every EQ index whose bank Contour writes (record `slots.writableIndexes`): the vendor catalog's PEQ index and the one the owner's unit stays on. */
    val writableIndexes: Set<Int>,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val offeredTypes: Set<FilterType>,
    val nativeTypes: Map<Int, FilterType>,
    /** The register Q of a shelf is the intended Q times this (record `peq.shelfQScale`; measured on the Dawn Pro 2, run 2026-10-25-moondrop-dawn-pro-2-08-mac-eqtest-48k: sqrt(2)); 1.0 = the register is the Q. */
    val shelfQScale: Double,
    /** How the DAC builds a shelf (record `peq.shelfForm`; the Dawn Pro 2 plays the registers: Q). */
    val shelfForm: ShelfForm,
    val preGainMinDb: Double,
    val preGainMaxDb: Double,
    val globalGainMinDb: Double,
    val globalGainMaxDb: Double,
    /** The DAC plays the registers and not the coefficient bytes, measured (record `peq.wrapQ30`, optional): a band whose biquad overflows signed Q30 is sent wrapped instead of refused ([io.github.chronosauros.contour.core.native.MoondropCodec.bandWrite]). */
    val wrapQ30: Boolean = false,
    val qShelfFallback: Boolean = false,
)

/** A KT Micro record (Allegro Mini, JCally JM12): up to five bands as register pairs consecutive from [bandRegisterBase] (gain and frequency, then Q and type). One per record; each model has its own. */
internal data class KtMicroData(
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val nameAliases: List<String>,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val types: Set<FilterType>,
    val bandRegisterBase: Int,
    val enableRegister: Int,
    val digitalGainRegister: Int,
    val writeAck: Int,
    /** The Global Gain steps the vendor tool offers (register 0x3B); null = the record offers no Global Gain and the code never writes 0x3B for it. */
    val globalGainUserSteps: IntRange?,
    /** The rate the DSP designs its biquads for (record `peq.designRateHz`, measured: 24 000 Hz on the Allegro Mini, 48 000 Hz on the CHU II DSP, 28.11.2026): a band plays at register frequency x stream rate / design rate. */
    val designRateHz: Double,
    /** The stream rate Contour assumes (record `peq.assumedStreamHz`, 48 000 Hz) when it converts an intended frequency to the register. */
    val assumedStreamHz: Double,
    /** The register Q of a shelf is the intended Q times this (record `peq.shelfQScale`; 1.0 = the register is the Q). Only meaningful for a record whose `peq.types` has a shelf. */
    val shelfQScale: Double,
    /** How the DAC builds a shelf (record `peq.shelfForm`; the JM12: Q; the Allegro Mini offers no shelf, its record says "unknown" and the code uses the slope form). */
    val shelfForm: ShelfForm,
    /** `driver.reconnectAfterSave`: the USB device leaves the bus after SAVE. null = the record says "unknown" and the code's own value is used ([PendingRecords]). */
    val reconnectAfterSave: Boolean?,
    /** `reset.offered`: the vendor software offers CLEAR (0x43) and Contour's bench may build it. False = Contour never sends it to this model. */
    val resetOffered: Boolean,
    /** `driver.eqEnableStatusBytes`: bytes 1-3 of the EQ switch register (0x24) are device status that changes on its own (JM12, run 2026-11-10-jcally-jm12-01-mac). A write sends `[eq, 0, 0, 0]` and a read-back is compared on byte 0 only. False = the bytes are echoed and compared (Allegro Mini). */
    val eqEnableStatusBytes: Boolean,
    /** `driver.sendTurnsEqOn`: the app's send turns the EQ switch (0x24) ON when it reads OFF; false = it is left as found (Allegro Mini). */
    val sendTurnsEqOn: Boolean,
    /** `peq.shelfGainDb` and `peq.shelfQ`: a shelf's own, narrower limits (measured); null = a shelf has the device-wide ones. */
    val shelfLimits: ShelfLimits? = null,
    /** An ADDED KT DAC (TEST) only: the types the READ decodes (PEAK, LOW_SHELF, HIGH_SHELF: a slot that holds a shelf shows as it is); Null = [types] (an added KT DAC offers PEAK, LOW_SHELF and HIGH_SHELF, which is what the read decodes as well). */
    val readTypes: Set<FilterType>? = null,
    /** `driver.eqSwitchBit`, and every ADDED KT DAC (TEST): register 0x24 is read by its bit 0 (the switch; bit 1 is a state the unit keeps, the maker's `play_eq_para.all_en`: 0 off, 1 on, any other value than 0 reads as on). Contour writes 2 and 3; the Kiwi Ears tool at equalizer.kiwiears.com writes 0 and 1 and the units keep it (10.12.2026). ON writes the value read with bit 0 set, OFF with bit 0 clear. false = only 2 and 3 are read. */
    val eqSwitchBit: Boolean = false,
    /** An ADDED KT DAC (TEST) only, never a record: a digital DAC gain (0x66) that is known and not zero does not refuse a send; it is read, never written, and stays as it is (the MUSE HiFi U3 of issue 25 holds 01). An unknown one (0x01 silent) still does. */
    val digitalGainAsFound: Boolean = false,
)

/** One band of a firmware preset of a gen-1 cable: a PEAK filter in Hz, dB and Q. */
internal data class Gen1PresetBand(val freqHz: Double, val gainDb: Double, val q: Double)

/**
 * A Moondrop gen-1 record (DUSK-SP, MAY; the FreeDSP and Echo-B speak the same protocol): nine bands, a meta record and five coefficient sets per band, a firmware preset list,
 * and the control-pipe pacing. [factoryFrequenciesHz], [factoryQ] and [factoryType] are what the Custom EQ holds from the factory, by band position (0 dB): a band Contour does not use is written as that.
 */
internal data class MoondropGen1Data(
    val id: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val reportId: Int,
    val reportBytes: Int,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val types: Set<FilterType>,
    /** The cable plays the biquad coefficients Contour computes: slope (record `peq.shelfForm`, which the generator requires to say "slope"). */
    val shelfForm: ShelfForm,
    /** The firmware presets and the Custom EQ by index (record `slots.labels`): 0 is the Custom EQ Contour writes. */
    val presetLabels: Map<Int, String>,
    /** The Custom EQ index (record `driver.customIndex`). */
    val customIndex: Int,
    /** `slots.stockPicker`: the DAC page offers the firmware presets as a row. */
    val stockPicker: Boolean,
    /** `slots.stockPickerInline`: the DAC page shows the presets as buttons on the page. */
    val stockPickerInline: Boolean,
    /** The factory bank by band position (record `slots.factoryBank`): the frequency of each band, all [factoryType], 0 dB, Q = [factoryQ]. */
    val factoryFrequenciesHz: List<Int>,
    val factoryQ: Double,
    /** The type of every factory band: PEAK on the DUSK-SP, LOW_SHELF on the MAY. */
    val factoryType: FilterType,
    /** `pacing`: the wait between SET_REPORT and GET_REPORT of every request, the pause after a band or coefficient write, after the commit of a write, and after a preset select. */
    val replyWaitMs: Long,
    val writeGapMs: Long,
    val afterCommitMs: Long,
    val afterSelectMs: Long,
    /** The commit stores the Custom bank and restarts the cable (measured on a DUSK-SP, runs 2026-11-11-moondrop-dusk-02/04-mac; null = not measured, the MAY): it leaves the bus [restartLeavesAfterMs] after the commit's reply and is back after [restartAwayMinMs]..[restartAwayMaxMs]; the rig waits [reconnectGoneWaitMs] for it to leave and [reconnectBackWaitMs] for it to return. */
    val restartLeavesAfterMs: Long?,
    val restartAwayMinMs: Long?,
    val restartAwayMaxMs: Long?,
    val reconnectGoneWaitMs: Long,
    val reconnectBackWaitMs: Long,
    /** `slots.powerUpPreset`: the preset the cable plays after every restart and every plug-in (DUSK-SP: 1, DUSK-Default); null = nobody knows (the record says "unknown": the MAY). */
    val powerUpPreset: Int?,
    /** `slots.presetBands`: the bands each firmware preset plays by index (all PEAK, no preamp), which the cable cannot report; the Custom EQ has no entry. Empty = nobody published them (the MAY). */
    val presetBands: Map<Int, List<Gen1PresetBand>>,
    /** `driver.hardwareVerified`: false keeps the app from writing the cable in a release build (a review build writes it). */
    val hardwareVerified: Boolean,
)

/**
 * The Fosi Audio DS3 record (family `fosi`): report 1 with 63 payload bytes, 32 bands in each of three user slots, the filter type codes, the slot layout the unit must report and the factory-flat band frequencies of the
 * maker's own app, and the pacing of the requests. [typeCodes] is the map a write and a read use between [FilterType] and the unit's code (the record's `peq.types`): changing it changes what a band plays as.
 */
internal data class FosiData(
    val id: String,
    val name: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val reportId: Int,
    val reportBytes: Int,
    val payloadBytes: Int,
    val bands: Int,
    val gainMinDb: Double,
    val gainMaxDb: Double,
    val qMin: Double,
    val qMax: Double,
    val freqMinHz: Double,
    val freqMaxHz: Double,
    val uac1Bands: Int,
    val uac1EqWrites: Boolean,
    val uac1HidInterface: Int,
    /** Only the bench can opt into held filter codes or an unverified setting. */
    val heldTypeCodes: Map<FilterType, Int>,
    val verifiedSettings: Set<String>,
    val heldProductIds: Set<Int>,
    /** `peq.types`: the types Contour offers and the code each is written as (and read from). */
    val typeCodes: Map<FilterType, Int>,
    val shelfForm: ShelfForm,
    /** `preamp.db`: the whole-dB register range (Contour's own floor [io.github.chronosauros.contour.core.Preamp.FLOOR_DB] applies on top). */
    val preampMinDb: Int,
    val preampMaxDb: Int,
    /** `driver.slotLayout`: the unit must answer 91 with these totals before a slot is written. */
    val slotsTotal: Int,
    val slotsPredefined: Int,
    val presetsVerified: Boolean,
    val renameVerified: Boolean,
    /** `slots.user`, `slots.defaultUser` and `slots.labels` (slot number to name). */
    val userSlots: List<Int>,
    val defaultUserSlot: Int,
    val slotLabels: Map<Int, String>,
    /** `driver.minFirmware`: the firmware (major, minor, patch) from which a user slot has [bands] bands. */
    val minFirmware: List<Int>,
    /** `driver.bandwidthField` and `driver.unusedBand.q`: the bandwidth every written band carries and the Q of a band that is off. */
    val bandwidth: Double,
    val unusedQ: Double,
    /** `driver.flatFrequenciesHz`: the frequency of each band position when the band is off. */
    val flatFrequenciesHz: List<Double>,
    val nameBytes: Int,
    /** `pacing`: the wait before a GET_REPORT, how often a reply is asked for, the pause between band frames, after the slot select, after the EQ switch and after the overall gain. */
    val replyWaitMs: Long,
    val replyAttempts: Int,
    val writeGapMs: Long,
    val afterSelectMs: Long,
    val afterSwitchMs: Long,
    val afterGainMs: Long,
    /** `driver.hardwareVerified`: false keeps the app from writing the DS3 in a release build (a review build writes it). */
    val hardwareVerified: Boolean,
    /** `peq.shelfGainDb` and `peq.shelfQ`: the one Q the editor offers for a shelf (the unit plays its own Q whatever is typed). */
    val shelfLimits: ShelfLimits,
    /** `driver.shelfNativeQ`: the Q a shelf is written with. */
    val shelfNativeQ: Double,
)
