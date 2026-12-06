package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.devices.MoondropGen1Data

/**
 * Moondrop gen-1 cables (report 0x01 over the control pipe): the DUSK-SP and the MAY, each from its record (`devices/moondrop-dusk.json`, `devices/moondrop-may.json`, via [GeneratedDevices]). The protocol is the one
 * FreeDSP-Studio calls gen 1 (tools/app/src/dsp.rs, MIT, its README lists both cables as tested) and devicePEQ "Conexant"; the Moondrop FreeDSP and ECHO-B speak it too and are not
 * in Contour. NOT the Dawn Pro 2's 0x4B protocol ([MoondropCatalog]). One codec and one session drive every model: the frames of a write are the same for the same nine bands; a model brings its names, its
 * factory bank and its flags.
 *
 * Nine bands, each a meta record (type 0 PK / 1 low shelf / 2 high shelf, integer Hz, Q x 256, whole-dB gain) and five coefficient sets (44.1, 48, 96, 192, 384 kHz); the sound comes from the
 * coefficients, the meta record is a label the tools read back. Contour writes the Custom EQ (index 0) only; 1-5 are firmware presets.
 */
object MoondropGen1Catalog {
    private val dusk = GeneratedDevices.MOONDROP_DUSK
    private val mayData = GeneratedDevices.MOONDROP_MAY
    private val dataByProductName: Map<String, MoondropGen1Data> = listOf(dusk, mayData).associateBy { it.productName }
    /** Moondrop's VID, the same on every gen-1 cable. */
    const val VENDOR_ID = GeneratedDevices.MOONDROP_DUSK_VENDOR_ID
    const val REPORT_ID = 1
    /** The report with its ID, Input and Output (the HID report descriptor read on a DUSK-SP 11.11.2026; two MAY owners' reports hold the same descriptor, byte for byte). */
    const val REPORT_BYTES = 62

    /**
     * THE write switch of the Moondrop MAY (35D8:1497, https://github.com/Chronosauros/contour/issues/26) until an owner has confirmed a send: nobody has written a MAY with Contour, so its record says
     * `driver.hardwareVerified` false, which alone means read only in a release ([Proven]; a beta is a release there). true = every build writes the MAY like the DUSK-SP (HOLD TO SEND to the Custom EQ and the PRESET
     * row) and shows the risk notice of an added DAC on its DAC page ([Model.testerWrite]), for the beta its owners test; false = the MAY is not in the build at all, not even read only (a DAC nobody
     * has confirmed never ships): [find] and [models] leave it out and [io.github.chronosauros.contour.core.DeviceTarget.usbRows] drops its identity, so it is NO DAC. The one line to change before a
     * stable release when nobody has confirmed a send; once an owner has, the record's `hardwareVerified` becomes true and this switch no longer decides anything (set it true then).
     */
    const val MAY_TESTER_WRITE = false

    /** One gen-1 model. The four constructor properties are what the golden dumps; the rest of the record is reached through [data]. */
    data class Model(
        val productName: String,
        val productIds: Set<Int>,
        val reportBytes: Int,
        /** True once a cable has taken an EQ write from the phone app and read it back (`driver.hardwareVerified` of the record): until then the app only reads it in a release, unless [testerWrite]. */
        val hardwareVerified: Boolean,
    ) {
        internal val data: MoondropGen1Data get() = dataByProductName.getValue(productName)
        /** Nobody has confirmed a send to this cable yet and [MAY_TESTER_WRITE] lets its owners try one. */
        val testerWrite: Boolean get() = !hardwareVerified && productName == mayData.productName && MAY_TESTER_WRITE
        /** Every build writes this cable (the EQ and the preset row): proven on a unit, or opened for its testers. Anything else is written by a review build only ([Proven.on]). */
        val writesInRelease: Boolean get() = hardwareVerified || testerWrite
        val name: String get() = data.name
        val bandCount: Int get() = data.bands
        val minGainDb: Double get() = data.gainMinDb
        val maxGainDb: Double get() = data.gainMaxDb
        val minQ: Double get() = data.qMin
        val maxQ: Double get() = data.qMax
        val minFrequencyHz: Double get() = data.freqMinHz
        val maxFrequencyHz: Double get() = data.freqMaxHz
        val types: Set<FilterType> get() = data.types
        /** The firmware presets and the Custom EQ by index; the Custom EQ ([customIndex]) is the one bank Contour writes. */
        val presetLabels: Map<Int, String> get() = data.presetLabels
        val customIndex: Int get() = data.customIndex
        val stockPicker: Boolean get() = data.stockPicker
        /** The DAC page lists the presets as buttons on the page itself, not behind a dropdown (record `slots.stockPickerInline`). */
        val stockPickerInline: Boolean get() = data.stockPickerInline
        /** The factory bank by band position: what a band Contour does not use is written as ([factoryType], 0 dB, [factoryQ]). */
        val factoryFrequenciesHz: List<Int> get() = data.factoryFrequenciesHz
        val factoryQ: Double get() = data.factoryQ
        val factoryType: FilterType get() = data.factoryType
        val replyWaitMs: Long get() = data.replyWaitMs
        val writeGapMs: Long get() = data.writeGapMs
        val afterCommitMs: Long get() = data.afterCommitMs
        val afterSelectMs: Long get() = data.afterSelectMs
        /** The commit restarts the cable: it leaves the bus about this long after the commit's reply and is back after [restartAwayMinMs]..[restartAwayMaxMs] (measured on a DUSK-SP; null = not measured, the MAY); the rig's waits for it. The app needs none of these: it waits until the cable is back, or reads it where it is when it did not leave. */
        val restartLeavesAfterMs: Long? get() = data.restartLeavesAfterMs
        val restartAwayMinMs: Long? get() = data.restartAwayMinMs
        val restartAwayMaxMs: Long? get() = data.restartAwayMaxMs
        val reconnectGoneWaitMs: Long get() = data.reconnectGoneWaitMs
        val reconnectBackWaitMs: Long get() = data.reconnectBackWaitMs
        /** The preset the cable plays after every restart and every plug-in (record `slots.powerUpPreset`; DUSK-SP: 1), or null when nobody knows (the MAY: one report found it on 1, the other on 0). No code path assumes it. */
        val powerUpPreset: Int? get() = data.powerUpPreset

        /**
         * The bands the firmware preset [index] plays (record `slots.presetBands`; the DUSK-SP: Crinacle's published values, all PEAK, no preamp), or null for the Custom EQ and any index the record does not list
         * (the MAY: nobody published its presets). The cable cannot report them: this table is what the app shows as playing while the cable is on that preset; with none, it names the preset and draws nothing for it.
         */
        fun presetBands(index: Int): List<Band>? = data.presetBands[index]?.mapIndexed { i, b -> Band("preset$index-${i + 1}", FilterType.PEAK, b.freqHz, b.gainDb, b.q) }

        /** The name of preset [index] ("Custom EQ", "DUSK-Default", ...). */
        fun presetName(index: Int): String = presetLabels[index] ?: "preset $index"
        /** The index is one of the firmware presets (not the Custom EQ): the cable plays what is in its firmware, whatever the Custom bank holds. */
        fun isFirmwarePreset(index: Int): Boolean = index != customIndex
        fun caps(): DeviceCapabilities = DeviceCapabilities(name, data.vendorId, productIds.min(), bandCount, minGainDb, maxGainDb, minQ, maxQ, minFrequencyHz, maxFrequencyHz, types, false, shelfForm = data.shelfForm)
    }

    private fun model(d: MoondropGen1Data) = Model(d.productName, setOf(d.productId), d.reportBytes, hardwareVerified = d.hardwareVerified)
    val duskSp = model(dusk)
    val may = model(mayData)
    val models = listOf(duskSp, may)

    /** Exact VID, exact PID and the literal USB product name ("DUSK-SP", "MAY"): the record's `usb` identity, name match included. The MAY only while [mayOn] ([MAY_TESTER_WRITE]). */
    fun find(vendorId: Int, productId: Int, productName: String?, mayOn: Boolean = MAY_TESTER_WRITE): Model? = when {
        GeneratedDevices.MOONDROP_DUSK_USB.matches(vendorId, productId, productName) -> duskSp
        mayOn && GeneratedDevices.MOONDROP_MAY_USB.matches(vendorId, productId, productName) -> may
        else -> null
    }
}
