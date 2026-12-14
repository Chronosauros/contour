package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceCapabilities
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.core.ShelfLimits
import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.devices.KtMicroData
import io.github.chronosauros.contour.core.devices.PendingRecords
import io.github.chronosauros.contour.core.devices.UsbIdentity

/**
 * KT Micro register DACs: the Kiwi Ears Allegro Mini (chip KT_0211L: the one KT identity with a hardware read, DacLab 20.10.2026, and a vendor tool whose limits are known, Kiwi Ears Equalizer,
 * equalizer.kiwiears.com) and the JCally JM12 (chip KT02H20; same VID:PID, told apart by the USB product name). Register facts: devicePEQ 0617f382 (0BSD) ktmicroUsbHidHandler.js and
 * usbDeviceConfig.js, as ported from advBeta. No broader KT catalog, no probe of unknown KT identities.
 *
 * Every model has its own record (the device records via GeneratedDevices, one [KtMicroData] each): ranges, types, band registers, write ack, rates, Global Gain steps (null = none), `reconnectAfterSave`,
 * `hardwareVerified`. What all KT records share (report id, payload size, read and save commands, the EQ switch and digital gain registers) is asserted equal by the generator and lives once in [KtMicroCodec].
 * Allegro Mini limits are the vendor tool's, not devicePEQ's: 5 PK bands, +-12 dB, Q 0.1-10, 20-20000 Hz as REGISTER frequencies, an EQ switch (register 0x24), no preamp (its "Global Gain" is the analog DAC gain,
 * register 0x3B, written only by [KtMicroCodec.compileGlobalGain]). The JM12 offers PEAK and both shelves and no Global Gain; its limits beyond devicePEQ are candidates until the bench says. Exact USB names only.
 *
 * Frequency: the DSP designs its biquads for a fixed 24 000 Hz and runs them at the stream rate, so a band plays at register f x stream / 24 000 (measured 25.10.2026, runs 2026-10-25-kiwi-ears-allegro-mini-07 and -08).
 * Contour assumes a 48 kHz stream and writes the register f = intended f x 24 000 / 48 000 ([Model.registerFrequency]); a read is converted back ([Model.intendedFrequency]). The editor's frequency range is the
 * intended one: the register range x 2, capped at 20 000 Hz (Allegro Mini 40-20000 Hz; the JM12's register range starts at 10 Hz: 20-20000 Hz).
 */
object KtMicroCatalog {
    private val allegroData = GeneratedDevices.KIWI_EARS_ALLEGRO_MINI
    private val jm12Data = GeneratedDevices.JCALLY_JM12
    private val ad1Data = GeneratedDevices.KIWI_EARS_AD1
    private val chu2Data = GeneratedDevices.MOONDROP_CHU_II_DSP

    /**
     * THE write switch of the Kiwi Ears AD1 Pro (31B2:0113, USB name "Kiwi Ears AD1 Pro", https://github.com/Chronosauros/contour/issues/12), and with it the record itself. Nobody has sent an EQ to an AD1 Pro with Contour: its record
     * (`devices/kiwi-ears-ad1-pro.json`) holds the reads of two reports and the CHU II DSP's measurements, so no [Model.hardwareVerified] says it writes. true = the Beta builds with the record: the AD1 Pro is recognised by its name (Global Gain, the
     * EQ switch row), its EQ and both settings are written in every build ([Model.testerWrite], [Model.writesInRelease]) and its DAC page shows the risk notice of an added DAC, for the tester who asked for Global Gain (xicor22 in issue 12) to
     * confirm a send of a profile, an unplug and the REPORT card, and a tone probe at 48 000 Hz. false = the record is not in this build at all (no recognition, no model, no settings row): an AD1 Pro is what 1.9.2 made of it, ADD, TEST EQ and
     * ADD TO CONTOUR as a TEST DAC at 48 000 Hz from the table, without settings. The release switches it to false when nobody has confirmed; the one line to change. Once a unit has taken a send, the model's `hardwareVerified` becomes true and this switch decides nothing.
     * 09.12.2026 (1.9.6-test4): that happened. An AD1 Pro owner's unit took EQ sends, Global Gain and the EQ switch from the Beta and kept the EQ over an unplug (issue 12), so [ad1ProModels] is `hardwareVerified` and the AD1 Pro is a supported DAC:
     * no TEST mark, no unplug sheet, no risk notice. The switch then only decides whether the record is in the build at all, and must stay true in a release, or the AD1 Pro is gone from it.
     */
    const val AD1PRO_TESTER = true

    /**
     * THE switch of the Kiwi Ears S-Link (31B2:3016, https://github.com/Chronosauros/contour/issues/28), whose chip KT_3016L keeps its EQ switch at 0x34 and its bands out of order from 0x35 ([kt3016Map]), while 0x24-0x2F hold its name and a date. true = the Beta
     * reads it with that map (plus 0x24-0x2F as frames of the report), runs TEST EQ on band 0 at its own registers, adds it as TEST (ADD TO CONTOUR) and writes a send with SAVE, at the design rate [KtDesignRates.rateFor] gives it (an assumed one, while
     * [KtDesignRates.KT_RATE_TESTER]; without one it is read only, with the map). false = as 1.9.2: refused for the test ([UnknownTest.KT_OTHER_LAYOUT]), report only, and an entry stored earlier is no target at all ([io.github.chronosauros.contour.core.DeviceTarget.forAdded] null:
     * it would read the text as bands). The Beta is built with true and the release switches it to false when nobody has confirmed: the reporter of issue 28 compares the read with https://equalizer.kiwiears.com and makes a tone probe. The other product ids of that layout
     * group (0x3006, 0x3001, 0x3030) stay report only whatever this says; 0x1132 has its own switch, [KT1132_TESTER].
     */
    const val KT3016_TESTER = true

    /**
     * THE switch of the JCALLY PJ3 (31B2:1132, USB name "KT0231H HIFI Audio", https://github.com/Chronosauros/contour/issues/96), whose chip KT0231H keeps its EQ switch at 0x34 and six bands as consecutive pairs from 0x35 to 0x40 ([kt1132Map]), while 0x24-0x2F hold text
     * and the write acknowledgement is 0x4F, not 0x03. true = the Beta reads it with that map (plus 0x24-0x2F as frames of the report), runs TEST EQ on band 0 at 0x35 and 0x36, adds it as TEST (ADD TO CONTOUR) and writes a send ([KT1132_SAVE]), at the design rate
     * [KtDesignRates.rateFor] gives it (an assumed one, while [KtDesignRates.KT_RATE_TESTER]; without one it is read only, with the map). Only when all six bands and the switch read plausibly: a unit of the Kiwi Ears Chorus layout (devicePEQ's KT_1132L, the same product id,
     * Q of the sixth band at 0x3F) fails that and stays a report. false = as 1.9.8: refused for the test ([UnknownTest.KT_OTHER_LAYOUT]), report only, and an entry stored earlier is no target at all ([io.github.chronosauros.contour.core.DeviceTarget.forAdded] null).
     * The Beta is built with true and the release switches it to false when nobody has confirmed: the reporter of issue 96 confirms ADD, a send, a tone probe and what an unplug keeps. The other product ids of that layout group (0x3006, 0x3001, 0x3030) stay report only whatever this says.
     */
    const val KT1132_TESTER = true

    /**
     * Whether the send to an added KT0231H ([kt1132Map]) ends with SAVE (0x53). Nobody has sent SAVE to this chip: eyad-elghareeb/kt0231h marks it "unverified", devicePEQ sends it to this product id and the maker's tool takes the reply 0x4F as success; the reporter's own write
     * without SAVE was gone after an unplug. true = a send is the EQ switch (when it reads OFF), the six pairs and SAVE; the unit may leave the USB bus and the read after it is back proves the send, like every KT unit. false = a send is the same frames without SAVE, in RAM, read
     * back in the same session ([KtMicroCodec.compile], [KtMicroSession.write], like [KtMicroSession.writeGlobalGain] with save false): nothing of it survives an unplug. The owner chooses; the Beta is built with true.
     */
    const val KT1132_SAVE = true

    /**
     * THE switch of the extra read of a KT unit whose registers 0x24-0x2F hold text (the Tangzu HE-ZBSM, 3302:232D, https://github.com/Chronosauros/contour/issues/30; [UnknownRead.ktRegistersAreText]) and that is not an S-Link: true = the read also asks 0x34-0x3F (the read
     * command only), so that what those registers hold goes into the report; nothing decodes them (the layout of that unit is not known), no test, no ADD. false = no such frames. The Beta is built with true; the reporter of issue 30 confirms it with the frames of the report.
     */
    const val KT_TEXT_READ_TESTER = true

    /**
     * THE switch of the type byte "8 + type" (the Audiocular EDX Pro, 3302:2055, https://github.com/Chronosauros/contour/issues/65): the WalkPlay page writes a KT02H20 band's type as `8 + (7 and type)` (devicePEQ walkplayJS/walkplay-online.js f4630d2 L65378-65394, class KT02H20 `setEqInfo`;
     * research/protocol/PROTOCOL.md), and the EDX Pro holds 8 in every band. true = a type byte of 8..15 is read as `type = byte and 7` (0 PEAK, 3 LOW_SHELF, 4 HIGH_SHELF; any other result stays the unknown code it is) by the unknown-DAC read ([UnknownRead], with a note that the byte had the bit)
     * and by the read of an ADDED unit ([KtMicroCodec.snapshot]); the registers themselves are kept as the DAC gave them (the TEST EQ put-back writes those very bytes) and a write is still the pure type 0, 3 or 4, as on the AD1 and the JM12. false = as 1.9.4: a type byte above 4 is an unknown type
     * (`TYPE_8`, bands not plausible, an added unit unreadable). The Beta is built with true; the reporter of issue 65 confirms it with TEST EQ, ADD and a tone probe.
     */
    const val KT_TYPE8_READ_TESTER = true

    /**
     * UGREEN CM991 (issue #82). Read the KT registers for the report only. A release sets this false
     * until the first report with the unit's bands. No write test, restore or addition.
     */
    const val CM991_READ_TESTER = true
    internal const val CM991_VID = 0x2B89

    /** The S-Link: VID 0x31B2, PID 0x3016. */
    fun is3016(vid: Int, pid: Int): Boolean = vid == 0x31B2 && pid == 0x3016

    /** The JCALLY PJ3: VID 0x31B2, PID 0x1132 (the chip KT0231H; the Kiwi Ears Chorus has the same product id and another layout). */
    fun is1132(vid: Int, pid: Int): Boolean = vid == 0x31B2 && pid == 0x1132

    /** The register map of a product id that has one of its own ([kt3016Map], [kt1132Map]), whatever the switches say; null = the layout from 0x26. */
    fun mapOfProduct(vid: Int, pid: Int): RegisterMap? = when {
        is3016(vid, pid) -> kt3016Map
        is1132(vid, pid) -> kt1132Map
        else -> null
    }

    /** [mapOfProduct] while the switch of that product ([KT3016_TESTER], [KT1132_TESTER]; the tests give them) is on: the map a unit is read, tested and added with; null = refused or the layout from 0x26. */
    fun layoutMap(vid: Int, pid: Int, kt3016Tester: Boolean = KT3016_TESTER, kt1132Tester: Boolean = KT1132_TESTER): RegisterMap? =
        mapOfProduct(vid, pid)?.takeIf { if (is1132(vid, pid)) kt1132Tester else kt3016Tester }

    /** The AD1 Pro's record data; its register 0x24 is read by bit 0 like every KT record's (`driver.eqSwitchBit`): both reports of issue 12 read it as 01. */
    private val ad1ProData = GeneratedDevices.KIWI_EARS_AD1_PRO
    const val VENDOR_ID = GeneratedDevices.KIWI_EARS_ALLEGRO_MINI_VENDOR_ID
    data class RegisterPair(val gainFrequency: Int, val qType: Int)
    data class RegisterMap(val name: String, val bands: List<RegisterPair>, val enableRegister: Int,
                           val writeAck: Int, val digitalGainRegister: Int)

    /**
     * One KT model. The five constructor properties are what the golden dumps; everything else of the record is reached through [data] (no backing field: the record is looked up by the USB product
     * name, which is unique across the models).
     */
    data class Model(
        val productName: String,
        val productIds: Set<Int>,
        val registers: RegisterMap,
        /** The USB device drops off the bus after SAVE; the proof of a write is a read after it is back. The record's value, [PendingRecords] while the record says "unknown" (the Allegro Mini). */
        val reconnectAfterSave: Boolean = PendingRecords.ALLEGRO_RECONNECT_AFTER_SAVE,
        /** False until the owner's unit has taken a write from the phone app and read it back: the JCally JM12 has (Nothing Phone (3a) 10.11.2026, run 2026-11-10-jcally-jm12-11-phone: five-band edge profile VERIFIED after the reconnect, cold read equal, EQ switch OFF/ON VERIFIED), and the Allegro Mini has (Nothing Phone 25.10.2026, run 2026-10-25-kiwi-ears-allegro-mini-05-phone-nothing: registers = intended f x 24000 / 48000, VERIFIED; EQ switch and Global Gain on the Pixel run 2026-10-24-kiwi-ears-allegro-mini-04-phone). */
        val hardwareVerified: Boolean = false,
    ) {
        /** The record's data; an ADDED model of the same USB name (an AD1 Pro added by hand, under the review hook or before this record existed) has its own, never the record's. */
        internal val data: KtMicroData get() = if (addedModels[productName] == this) addedData.getValue(productName) else dataByProductName[productName] ?: addedData.getValue(productName)
        /** Nobody has confirmed a send to this model yet (no `hardwareVerified`) and [AD1PRO_TESTER] lets its owners try one: the AD1 Pro's record before 1.9.6-test4 (it is `hardwareVerified` now, so this is false for every model). */
        val testerWrite: Boolean get() = !hardwareVerified && this in ad1ProModels
        /** Every build writes this model's EQ and settings: proven on a unit ([hardwareVerified]) or opened for its testers ([testerWrite]). Anything else is written by a review build only ([Proven.on]). */
        val writesInRelease: Boolean get() = hardwareVerified || testerWrite
        /** The display name of the record ("Kiwi Ears Allegro Mini", "JCally JM12"). */
        val name: String get() = data.name
        val nativeTypes: Set<FilterType> get() = data.types
        /** The types a read decodes: [nativeTypes], and for an added DAC every type the KT family knows (0, 3 and 4), so a shelf another tool stored shows as it is; a send is still limited to [nativeTypes]. */
        val readTypes: Set<FilterType> get() = data.readTypes ?: data.types
        val bandCount: Int get() = registers.bands.size
        val minGainDb: Double get() = data.gainMinDb
        val maxGainDb: Double get() = data.gainMaxDb
        val minQ: Double get() = data.qMin
        val maxQ: Double get() = data.qMax
        /** The register Q of a shelf is the intended Q times this (record `peq.shelfQScale`); 1.0 where the record offers no shelf. */
        val shelfQScale: Double get() = data.shelfQScale
        /** How the DAC builds a shelf (record `peq.shelfForm`): the JM12 builds it from its registers (Q); the Allegro Mini offers none and uses the slope form. */
        val shelfForm: ShelfForm get() = data.shelfForm
        /** The rate the DSP designs its biquads for (record `peq.designRateHz`), and the stream rate Contour assumes (record `peq.assumedStreamHz`). */
        val designRateHz: Double get() = data.designRateHz
        val assumedStreamHz: Double get() = data.assumedStreamHz
        /** The register frequency (unrounded) that plays [intendedHz] at the assumed stream rate. */
        fun registerFrequency(intendedHz: Double): Double = intendedHz * designRateHz / assumedStreamHz
        /** The frequency a band with this register plays at the assumed stream rate. */
        fun intendedFrequency(register: Int): Double = register * assumedStreamHz / designRateHz
        /** The intended (acoustic) frequency range: the register range (Allegro Mini: the vendor tool's 20-20000 Hz) converted, and capped at the upper register edge. */
        val minFrequencyHz: Double get() = intendedFrequency(data.freqMinHz.toInt())
        val maxFrequencyHz: Double get() = minOf(data.freqMaxHz, intendedFrequency(data.freqMaxHz.toInt()))
        /** The Global Gain steps (register 0x3B) the vendor tool offers; null = this model has no Global Gain (never written, no row). The layout of the register is not proven on hardware, so a read is shown only inside this range. */
        val globalGainUserSteps: IntRange? get() = data.globalGainUserSteps
        /** The app's send turns the EQ switch ON when it reads OFF (record `driver.sendTurnsEqOn`, JM12: a factory unit ships with it OFF); false = left as found (Allegro Mini). */
        val sendTurnsEqOn: Boolean get() = data.sendTurnsEqOn
        /** What the app's send passes as `eqEnabled` to [KtMicroSession.write]: true (a write only when the switch reads OFF) or null (never touch register 0x24). */
        val sendEqEnabled: Boolean? get() = if (sendTurnsEqOn) true else null
        /** A send and a switch write end with SAVE: every model but an added PJ3 built with [KT1132_SAVE] false ([addedModel]); false = the same frames without it, read back in the same session. */
        val saveOnSend: Boolean get() = productName !in addedWithoutSave
        /** A shelf's own limits (record `peq.shelfGainDb`, `peq.shelfQ`), narrower than the model's, or null. */
        val shelfLimits: ShelfLimits? get() = data.shelfLimits
        /** The gain a band of [type] may have (the model's, narrowed for a shelf by [shelfLimits]) and its intended Q range (the register range divided by the type's Q scale, narrowed the same way). */
        fun gainRange(type: FilterType): ClosedFloatingPointRange<Double> = caps().gainRange(type)
        fun qRange(type: FilterType): ClosedFloatingPointRange<Double> = caps().qRange(type)
        private fun caps() = DeviceCapabilities(name, 0, 0, bandCount, minGainDb, maxGainDb, minQ, maxQ, minFrequencyHz, maxFrequencyHz, nativeTypes, false, shelfForm = shelfForm, shelfQScale = shelfQScale, shelfLimits = shelfLimits)
        /** The vendor software offers a reset (CLEAR 0x43) for this model: false = Contour never builds that frame for it. */
        val resetOffered: Boolean get() = data.resetOffered
        /** Bytes 1-3 of register 0x24 are device status, not setting: a switch write sends `[eq, 0, 0, 0]` and verification compares byte 0 only (JM12). False: echoed and compared whole (Allegro Mini). */
        val eqEnableStatusBytes: Boolean get() = data.eqEnableStatusBytes
        /**
         * The switch is bit 0 of register 0x24 and the value read is 0-3 ([KtMicroCodec.eqOn], [KtMicroCodec.eqOff]): every KT record (`driver.eqSwitchBit`) and every added DAC. Contour's own writes give 2 and 3; the Kiwi Ears tool at
         * equalizer.kiwiears.com writes 1 (0 when its EQ is turned off) and saves it, and the units keep it (runs 2026-12-10-kiwi-ears-ad1-04-mac-preset and 2026-12-10-kiwi-ears-allegro-mini-01-mac-kiwitool): without the bit such a unit could not be read.
         */
        val eqSwitchBit: Boolean get() = data.eqSwitchBit
        /** The read-back of register 0x24 is compared on bit 0 only: an added DAC and the AD1 Pro (no unit of it on the rig). The other records compare it as before (byte 0 whole, and bytes 1-3 unless [eqEnableStatusBytes]). */
        val eqSwitchLooseVerify: Boolean get() = eqSwitchBit && (KtMicroCatalog.isAdded(this) || this in ad1ProModels)
        /** An added DAC: a known digital DAC gain (0x66) other than 0 is left as found and does not refuse a send; a record refuses it. */
        val digitalGainAsFound: Boolean get() = data.digitalGainAsFound
    }

    private val usbByRecord: List<Pair<UsbIdentity, KtMicroData>> = listOf(
        GeneratedDevices.KIWI_EARS_ALLEGRO_MINI_USB to allegroData,
        GeneratedDevices.JCALLY_JM12_USB to jm12Data,
        GeneratedDevices.KIWI_EARS_AD1_USB to ad1Data,
        GeneratedDevices.MOONDROP_CHU_II_DSP_USB to chu2Data,
    ) + if (AD1PRO_TESTER) listOf(GeneratedDevices.KIWI_EARS_AD1_PRO_USB to ad1ProData) else emptyList()

    /** Band i: gain-and-frequency register `base + 2 i`, Q-and-type register `base + 2 i + 1` (the record's `driver.bandRegisters`). */
    private fun registerMap(chip: String, d: KtMicroData) =
        RegisterMap(chip, List(d.bands) { RegisterPair(d.bandRegisterBase + 2 * it, d.bandRegisterBase + 2 * it + 1) }, d.enableRegister, d.writeAck, d.digitalGainRegister)
    val kt0211 = registerMap("KT_0211L", allegroData)
    val kt02h20 = registerMap("KT02H20", jm12Data)
    /** The Kiwi Ears AD1 answered the register reads like the JM12 (13.11.2026); its chip is not named, so its map carries the model name. */
    val ad1Map = registerMap("AD1", ad1Data)
    /** The Moondrop CHU II DSP is the Allegro Mini's chip: devicePEQ files PID 0x0113 under its KT_0211L group. */
    val chu2Map = registerMap("KT_0211L", chu2Data)
    /** The Kiwi Ears AD1 Pro is the CHU II DSP's chip (the same PID, devicePEQ's KT_0211L group). */
    private val ad1ProMap = registerMap("KT_0211L", ad1ProData)

    /**
     * The register map of the Kiwi Ears S-Link's chip KT_3016L (31B2:3016): the EQ switch at 0x34, and the five bands in the order of their frequencies at these registers (gain and frequency, Q and type): band 0 0x37 and 0x38, band 1 0x3B and 0x3C, band 2 0x3D and 0x3F,
     * band 3 0x39 and 0x3A, band 4 0x35 and 0x36. Register 0x3E is never written (devicePEQ: "0x3E is phantom"). Sources: devicePEQ `usbDeviceConfig.js` "Kiwi Ears KT_3016L" (lines 1202-1219 of 0617f382, "verified on-device: this mapping yields ascending band frequencies,
     * and a write-readback confirmed band2 Q lives at 0x3F"), and the maker's table of register maps by product id (switch 0x34 and bands from 0x35 for 31B2:3016; research/protocol/PROTOCOL.md). devicePEQ writes the switch to 0x24, where this unit keeps its name and a date: never here.
     */
    val kt3016Map = RegisterMap("KT_3016L", listOf(RegisterPair(0x37, 0x38), RegisterPair(0x3B, 0x3C), RegisterPair(0x3D, 0x3F), RegisterPair(0x39, 0x3A), RegisterPair(0x35, 0x36)),
        enableRegister = 0x34, writeAck = 3, digitalGainRegister = 0x66)

    /**
     * The register map of the JCALLY PJ3's chip KT0231H (31B2:1132, issue 96): the EQ switch at 0x34 and six bands as consecutive pairs of gain-and-frequency and Q-and-type registers, 0x35-0x36 to 0x3F-0x40, in the order of their frequencies; the write acknowledgement is 0x4F (not 0x03).
     * Sources: the reporter's read of the unit (issue 96, comment of 14.12.2026: 0x34 = 1, six pairs 61, 122, 184, 248, 316 and 392 Hz, 0 dB, Q 0.7, and a write of 0x003DFFC4 to 0x35 that read back), https://github.com/eyad-elghareeb/kt0231h (register map, "Support matrix": ACK 0x4F on the chip,
     * its factory bands) and the maker's own table of register maps by product id (research/protocol/PROTOCOL.md). NOT devicePEQ's "Kiwi Ears KT_1132L" (the Chorus, the same product id): it has five bands and the Q of band 4 at 0x3F, so it would write a Q into this unit's frequency register.
     * Never written to this unit: 0x43 (CLEAR: it hangs the HID pipe of this chip), 0x41-0x4D (the microphone's ADC EQ bank), 0x24 and everything below 0x34, 0x3A and 0x3B as a Global Gain (here they are band registers), anything above 0x40.
     */
    val kt1132Map = RegisterMap("KT0231H", List(6) { RegisterPair(0x35 + 2 * it, 0x36 + 2 * it) },
        enableRegister = 0x34, writeAck = 0x4F, digitalGainRegister = 0x66)

    private fun modelsOf(d: KtMicroData, map: RegisterMap, verified: Boolean): List<Model> =
        (listOf(d.productName) + d.nameAliases).map { Model(it, setOf(d.productId), map, d.reconnectAfterSave ?: PendingRecords.ALLEGRO_RECONNECT_AFTER_SAVE, hardwareVerified = verified) }

    /** The owner's Allegro Mini reports "Kiwi Ears-Allegro Mini"; devicePEQ also lists the spelling without the hyphen (the record's product name and its alias). */
    val models: List<Model> = modelsOf(allegroData, kt0211, verified = true)

    /**
     * The JCally JM12 reports "KT02H20 HIFI Audio". Verified on the owner's unit: the perf app on a Nothing Phone (3a) wrote a five-band edge profile and read it back VERIFIED after the reconnect, the cold read after an
     * unplug and plug-in equalled the frames sent, and the EQ switch OFF and ON were VERIFIED from the phone (run 2026-11-10-jcally-jm12-11-phone; Mac runs -02, -03, -10).
     */
    val jm12Models: List<Model> = modelsOf(jm12Data, kt02h20, verified = true)

    /**
     * The Kiwi Ears AD1 (3302:20E3, found by its USB name). Verified on the owner's unit: the perf app on a Nothing A065 wrote a five-band edge profile (within the record's narrowed limits), the SAVE re-enumerated
     * the unit and the read after the reconnect was VERIFIED, a replug kept the profile and EQ ON, and the EQ switch OFF was VERIFIED from the DAC page (phone check 13.11.2026; Mac runs 2026-11-13-kiwi-ears-ad1-01-mac to -03-mac-max).
     */
    val ad1Models: List<Model> = modelsOf(ad1Data, ad1Map, verified = true)

    /**
     * The Moondrop CHU II DSP (31B2:0113, USB name "Chu2 DSP"). Identity from the devicePEQ "Chu2 DSP" entry and its KT_0211L group and from FreeDSP-Studio dsp_kt.rs (PID 0x0113); read on the owner's unit
     * with READ frames only on 19.11.2026 (run 2026-11-19-moondrop-chu-ii-dsp-01-mac-read). Verified on the owner's unit: the perf app on a Pixel 9 Pro wrote a five-band edge profile (both shelves, 10 Hz,
     * 20 kHz, +12 / -12 dB, Q 0.1 and 10) and the unit's own tuning, the SAVE re-enumerated the unit and each read after the reconnect was VERIFIED, and the cold read after an unplug and replug equalled
     * the last send (phone check 28.11.2026, run 2026-11-28-moondrop-chu-ii-dsp-11-phone; Mac runs -05 to -10: the DSP designs at the 48 kHz stream rate).
     */
    val chu2Models: List<Model> = modelsOf(chu2Data, chu2Map, verified = true)

    /**
     * The Kiwi Ears AD1 Pro (31B2:0113, USB name "Kiwi Ears AD1 Pro"): empty while [AD1PRO_TESTER] is false, and then it is nowhere. Verified on an owner's unit (issue 12, the tester xicor22, 07.12 and 09.12.2026): the Beta wrote the tester's EQ, the EQ switch and Global Gain, and the EQ stayed after an unplug and plug-in; nothing was measured on a test rig, so the
     * ranges and the 48 kHz rate are the CHU II DSP's (same PID and chip), and the tone check asked of the tester was not answered. [Model.testerWrite] is false for it.
     */
    val ad1ProModels: List<Model> = if (AD1PRO_TESTER) modelsOf(ad1ProData, ad1ProMap, verified = true) else emptyList()

    /** Every KT model of every record: what a plan, a switch write or a reset restore must be for. */
    val allModels: List<Model> = models + jm12Models + ad1Models + chu2Models + ad1ProModels

    private val dataByProductName: Map<String, KtMicroData> = (listOf(allegroData, jm12Data, ad1Data, chu2Data) + if (AD1PRO_TESTER) listOf(ad1ProData) else emptyList()).flatMap { d -> (listOf(d.productName) + d.nameAliases).map { it to d } }.toMap()
        .also { require(it.size == allModels.size) { "two KT models share a USB product name" } }

    /** The data of the added DACs ([addedModel]), by USB product name: only what a TEST DAC needs, built at runtime from the Allegro Mini's record. */
    private val addedData = java.util.concurrent.ConcurrentHashMap<String, KtMicroData>()
    private val addedModels = java.util.concurrent.ConcurrentHashMap<String, Model>()
    /** The USB names of the added PJ3s whose send has no SAVE ([addedModel] with [KT1132_SAVE] false): [Model.saveOnSend]. */
    private val addedWithoutSave = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * The model of a KT Micro DAC the person added after TEST EQ ([io.github.chronosauros.contour.core.AddedDac], kind KT_MICRO): the register layout of the test (base 0x26, two registers per band; the S-Link's and the PJ3's own map, [mapOfProduct]; [kt1132Save] is [KT1132_SAVE], the tests give it),
     * PEAK, LOW SHELF and HIGH SHELF (the shelves as the JM12, AD1 and CHU II DSP take them: type codes 3 and 4, shelf Q = the register, within +-6 dB and Q 0.7-1.0; not measured on the unit itself), peaks -12..+12 dB, Q 0.2-10, no preamp, the DAC leaves the bus after SAVE; [io.github.chronosauros.contour.core.AddedDac.designRateHz] comes from [KtDesignRates] (24 000 or 48 000 Hz) and decides the register
     * of every band. Everything else is the Allegro Mini's record, which never reaches a setting of this DAC (no Global Gain, no reset).
     */
    fun addedModel(a: io.github.chronosauros.contour.core.AddedDac, kt1132Save: Boolean = KT1132_SAVE): Model {
        require(a.kind == io.github.chronosauros.contour.core.AddedDac.Kind.KT_MICRO) { "not a KT Micro" }
        val rate = requireNotNull(a.designRateHz) { "the design rate is not known" }
        require(rate == 24000 || rate == 48000) { "the design rate is 24000 or 48000 Hz" }
        val data = allegroData.copy(
            name = a.name, vendorId = a.vid, productId = a.pid, productName = a.name, nameAliases = emptyList(), bands = a.bands, types = io.github.chronosauros.contour.core.AddedDac.OFFERED_TYPES,
            gainMinDb = -12.0, gainMaxDb = 12.0, qMin = 0.2, qMax = 10.0, globalGainUserSteps = null, designRateHz = rate.toDouble(), assumedStreamHz = 48000.0,
            enableRegister = mapOfProduct(a.vid, a.pid)?.enableRegister ?: allegroData.enableRegister,
            // the shelves are the JM12's, AD1's and CHU II DSP's (their three records agree): type codes 3 and 4, the register Q is the shelf Q, within +-6 dB and Q 0.7 to 1.0
            shelfForm = jm12Data.shelfForm, shelfQScale = jm12Data.shelfQScale, shelfLimits = jm12Data.shelfLimits,
            reconnectAfterSave = true, resetOffered = false, eqEnableStatusBytes = true, sendTurnsEqOn = true, eqSwitchBit = true, digitalGainAsFound = true, readTypes = null,
        )
        addedData[a.name] = data
        // the S-Link's chip ([kt3016Map]) and the PJ3's ([kt1132Map]) keep their bands elsewhere; every other added unit has the layout from 0x26 ([UnknownTest.ktOtherLayout] keeps the other chips away)
        val map = mapOfProduct(a.vid, a.pid)?.copy(name = "ADDED") ?: registerMap("ADDED", data)
        if (is1132(a.vid, a.pid) && !kt1132Save) addedWithoutSave += a.name else addedWithoutSave -= a.name
        return Model(a.name, setOf(a.pid), map, true, hardwareVerified = true).also { addedModels[a.name] = it }
    }

    /** A model built by [addedModel]: a DAC the person added, not a record. */
    fun isAdded(m: Model): Boolean = m !in allModels && addedModels[m.productName] == m

    /** A model Contour may compile frames for: one of the records, or one built by [addedModel] in this process. */
    fun qualified(m: Model): Boolean = m in allModels || addedModels[m.productName] == m

    /** Exact VID, exact PID and the literal USB product name across all KT models;
 no VID-only or fuzzy-name route: the records' `usb` identities, name match included. */
    fun find(vendorId: Int, productId: Int, productName: String?): Model? =
        usbByRecord.firstNotNullOfOrNull { (usb, _) ->
            if (!usb.matches(vendorId, productId, productName)) null else allModels.singleOrNull { it.productName == productName }
        }
}
