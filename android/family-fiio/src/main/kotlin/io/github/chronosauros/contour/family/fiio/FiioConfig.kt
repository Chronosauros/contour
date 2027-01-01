package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.DacDsp
import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.PeakQLimit
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.core.isShelf

/** Source rules are evidence, not transport authorisation or hardware support claims. */
data class FiioCaptureIdentity(val vendorId: Int, val productId: Int, val productName: String, val fixturePath: String)
data class FiioConfig(
    val productName: String,
    val vendorIds: Set<Int>,
    val reportId: Int,
    val maxFilters: Int,
    val minGainDb: Double,
    val maxGainDb: Double,
    val minQ: Double,
    val maxQ: Double,
    val saveCommand: Int,
    val userSlots: Set<Int>,
    val declaredWritableSlots: Set<Int>,
    val stockSlots: Set<Int>,
    val slotLabels: Map<Int, String>,
    val bypassSlot: Int?,
    val disconnectOnSave: Boolean,
    val peakingGainCompensation: Boolean,
    val shelfAlphaCompensation: Boolean,
    val sourceUrl: String,
    val constraintsUrl: String,
    val constraintsRef: String,
    val upstreamExperimental: Boolean,
    val bestGuessProductName: Boolean,
    // How the DAC builds a shelf (record `peq.shelfForm`): "q" for every FiiO DAC measured so far (the DAC builds the shelf from its registers, RBJ alpha = sin(w0)/(2Q)); the graph and AUTO follow it, the registers never do.
    val shelfForm: ShelfForm,
    val capture: FiioCaptureIdentity?,
    val codecBlockers: List<String>,
    val evidenceCaveats: List<String>,
    val status: String = "beta-unverified",
    // Default = what the upstream handler writes and the KA15 capture shows: PK=0, LSQ=1, HSQ=2. The JSON advertises
    // more types, but a device takes the others only with captured bytes: BP/LP/HP/AP are set per device from
    // [FIIO_ALL_TYPE_CODES] (research/snowsky-names-types-2026-10-14/FINDINGS.md). The KA15 and the Melody stay on these three: a device gets pass types only when FiiO's own app offers them for it.
    val typeCodes: Map<FilterType, Int> = mapOf(FilterType.PEAK to 0, FilterType.LOW_SHELF to 1, FilterType.HIGH_SHELF to 2),
    // Conservative source connector input range, not an acoustic/firmware guarantee.
    val minFrequencyHz: Int = 20,
    val maxFrequencyHz: Int = 20000,
    // Hardware-observed (KA15, 03.10.2026): the DAC ignores a lower filter count and keeps reading back
    // maxFilters, so the unused tail must be written as neutral filters instead of shortening the count.
    val fixedBandCount: Boolean = false,
    // KA15, Melody and K13 R2R read Q back slightly off: KA15 605 -> 607 and 390 -> 391 on hardware, the Melody 300 -> 301
    // (PC probe 13.10.2026), the K13 R2R one lower, 990 -> 989 and 424 -> 423 (phone run 2026-10-25-fiio-k13-r2r-phone-nothing, Nothing, 25.10.2026;
    // a peak's register is intended Q x sqrt2, so 7.0 and 3.0 landed on those). Allowed drift is 1 + q/250 hundredths; more, or any other field, is a mismatch. The same drift is allowed at the
    // Q range edges when reading (KA15 USER2, Pixel 21.10.2026: 0.10 -> 0.09, 10.00 -> 10.03, 9.99 -> 10.02), see FiioCodec.validateRegisters.
    val qReadbackSlack: Boolean = false,
    // KA15 echoes every AA write; reading each echo keeps request and reply in lockstep.
    val consumeWriteEchoes: Boolean = false,
    // Pause after every AA write, for DACs that do not echo writes (consumeWriteEchoes paces the KA15 instead).
    val writeGapMs: Int = 0,
    // Wait after the flash save (0x19) before the first read: the KA15 stays busy about 2 s after it (devices/fiio-ka15.json pacing, hang analysis 22.10.2026: a name-read poll
    // 845 ms after the save met a DAC that never answered again), the other models answer within 800 ms. Per model, from the device record's pacing.afterSaveMs.
    val afterSaveMs: Int = 800,
    // Wait between a slot switch that has settled and the preamp query. The K13 R2R answers the bands of the new slot at once but the preamp of the
    // slot before it until 380-620 ms after the select frame (43 switches on the DAC, 22.12.2026), so a read at the usual 300 ms took the wrong one.
    // The KA15 never did in 105 logged switches, but was never asked before 528 ms: a background read skips the names and would ask sooner. SnowSky: right from 436 ms.
    val preampSettleMs: Int = 0,
    // Official web app (fiiocontrol.fiio.com, captured 03.10.2026): byte 3 = host sequence, byte before EE =
    // CRC-8/MAXIM over header..data. The device also answers zeros, so this is fidelity, not a requirement.
    val checksumFrames: Boolean = false,
    // Hardware-observed (KA15 on Android, 03.10.2026): HID replies stop while no USB audio is streaming;
    // the app keeps a silent output track on the DAC for the whole HID session.
    val needsAudioStream: Boolean = false,
    // Official web app (KA15 capture, 03.10.2026): command 0x30 reads and writes the USER slot names,
    // index = position in the sorted userSlots (USER1 = 0).
    val userSlotNames: Boolean = false,
    // Lets the user choose a USER slot without FiiO name commands (no 0x30 reads or writes). Set per device, after a hardware test.
    val userSlotPicker: Boolean = false,
    // Hardware-measured (KA15, 04.10.2026, line-in sweeps against Close EQ): LS/HS shelves play Q = register / sqrt(2)
    // for every type, frequency, gain and Q, so the register holds intended Q * shelfQScale. PK Q is played as stored.
    // Not combinable with shelfAlphaCompensation (the devicePEQ slope law measured wrong on the KA15).
    val shelfQScale: Double = 1.0,
    // Hardware-measured (K13 R2R, 25.10.2026, run 2026-10-25-fiio-k13-r2r-02-mac-eqtest): the peaking filter plays Q = register / sqrt(2) (shelves and pass filters play the register as Q),
    // so the register holds intended Q * peakQScale. Not combinable with peakingGainCompensation.
    val peakQScale: Double = 1.0,
    // Hardware-measured (KA15, 04.10.2026): with any USER preset active, output = input - 12 dB + preamp register,
    // so the register holds intended preamp + preampOffsetDb.
    val preampOffsetDb: Double = 0.0,
    // Hardware-measured (SnowSky Melody and Tiny A, 22.10.2026): the DAC keeps whole dB of the preamp only (a write of -3.5 dB reads back -3.0 and the send was NOT VERIFIED), so the plan
    // rounds the preamp DOWN to a whole dB before it is sent (-3.5 -> -4, quieter, as the WalkPlay family's `floor(preamp + 1e-6)`) and the read-back compares whole dB. Record `preamp.wholeDb`.
    val preampWholeDb: Boolean = false,
    // Read, write and persistence confirmed on the real DAC (KA15 04.10.2026, K13 R2R 10.10.2026, Melody 13.10.2026, Tiny A 14.10.2026): the
    // Tune page drops its "not hardware tested" line. [status] stays the catalog's source-evidence label.
    val hardwareVerified: Boolean = false,
    // SnowSky firmware (Melody 1.20, Tiny A 1.10; PC probes 13.10.2026): the slot reply goes stale after band or preamp
    // traffic on a USER slot and SAVE answers without an AA echo, so these DACs take the [FiioMelodyExchange] path.
    val snowskyExchange: Boolean = false,
    // Measured on the SnowSky RETRO NANO (13.11.2026, Mac): while the unit sits on its Close EQ slot it answers the preamp query (0x17) with one frame `bb 0b .. .. 18 01 00 .. ee`
    // (command 0x18, one data byte 0) instead of a 0x17 reply. That frame, and only that frame, on the bypass slot of a model with this flag, reads as "no EQ active": the session
    // takes the preamp as register 0 and reads no bands (nothing plays there). Any other DAC, slot or reply still has to be a 0x17 reply.
    val bypassPreampAnswersAsCount: Boolean = false,
    // Short device name for messages on the [snowskyExchange] path ("Reconnect Melody").
    val shortName: String? = null,
    // SnowSky names (FiiO web app capture on the Tiny A, 14.10.2026): command 0x30 is addressed by the slot id (a0-a2),
    // not the KA15 position; the reply carries the slot and an 8-byte field; a write sends the name unpadded and the DAC
    // clears the rest of the field. Names are read after the band reads, so they never sit before a slot query.
    val nameBySlotId: Boolean = false,
    // Longest USER name the DAC stores: KA15 7, SnowSky 8 (the FiiO web app allows 8).
    val nameLength: Int = 7,
    // The DAC Settings page is generated from this list (see [DacSettings]); empty = the device has no such page.
    val settings: List<DacSetting> = emptyList(),
    // The DAC probe (review builds): pause between its 1-byte GETs, FiiO Control's own deviceCommandInterval for the model (Tiny A 50 ms,
    // Melody 100 ms, KA15 200 ms; FIIO-CONTROL-APP.md). null = FiiO Control drives this model with another protocol (K13 R2R: 24-bit command
    // IDs), so our 1-byte GETs mean nothing there and the probe skips the FiiO frame layer.
    val probeGapMs: Int? = 100,
    // Reads shown in the DAC Settings page header (sample rate, firmware), the review preview's values per setting id (the hardware values).
    val info: List<DacInfo> = emptyList(),
    val settingsPreview: Map<String, Int> = emptyMap(),
    // The FiiO Air Link only (set in [FiioAirLink.CONFIG], never by the generator): the unit declares Output [reportId] and NO Input [reportId]; what it answers comes on the Input reports of the collection
    // that owns Output [reportId] (Input 8 and 9 in issue 17). false = every other DAC: Input and Output [reportId] in one collection, replies on Input [reportId] only ([NativeHidReports.Shape.qualify]).
    val replyOnCollectionInputs: Boolean = false,
    // The FiiO Air Link only (set in [FiioAirLink.CONFIG]): a send with no slot chosen in the app goes to the USER slot the DAC is on when it is one of [userSlots], with no preset switch (devicePEQ
    // writes the active preset the same way); on any other slot it switches to the fixed destination as every FiiO does. false = every other DAC: the fixed destination (or the picker's slot).
    val writesActiveUserSlot: Boolean = false,
    // The FiiO Air Link only: after a preset switch the slot is queried up to this many times, [NativeSession.SLOT_CONFIRM_GAP_MS] apart, until the DAC names the slot asked for (a slow switch or a
    // stale first reply; read-only queries). 1 = every other DAC: the one reply decides.
    val slotConfirmQueries: Int = 1,
    // The Air Link (run 2026-12-23-fiio-air-link-06-mac-switch, firmware 2.2.0): command 0x1A is the EQ switch. While it reads 0 the unit stores an EQ and plays none of it.
    // A read then shows [bypassSlot]. A slot selection and a send turn the EQ on and check it. false = every other DAC: 0x1A is never sent.
    val eqSwitch: Boolean = false,
    // The Air Link stores a band whose type it does not have (BAND PASS, which other EQ tools offer) as this type byte. It reads as a flat peak, so the slot can be read and written again. null = every other DAC: an unknown type stops the read.
    val droppedTypeCode: Int? = null,
    // The Air Link plays a frequency register up to 0.7 % off and a PEAK wider than its Q register towards the top (see [AirLinkLaw]), so a band is sent as the registers that play it. false = every other DAC.
    val airLinkLaw: Boolean = false,
    // The Air Link: a send turns the preamp down to [FiioCodec.MUTE_TENTHS], writes the bands and sets the preamp last, about 0.5 s of silence. In the usual order (preamp, then the bands) an old boost
    // plays without its cut and bands that move pass through both EQs: up to 6.7 dB above the louder of the two, 0.1 dB this way (run 2026-12-25-fiio-air-link-15-mac-settings). false = every other DAC.
    val mutedSend: Boolean = false,
    // The Air Link's filters have no headroom between them: a +4 dB band in front of a -4 dB one at the same frequency clips a full-scale tone (-20 dB harmonics), the other order is clean (-78 dB;
    // run 2026-12-25-fiio-air-link-16-mac-fw230, order.txt). Written cuts first, then pass filters, then boosts, no step is louder than the whole EQ, which AUTO makes room for. false = every other DAC.
    val cutsFirst: Boolean = false,
    // The optional `bluetooth` block of the record (the RETRO NANO): how the unit is reached over Bluetooth Classic (GAIA over RFCOMM). null = USB only. Whether a build offers it is [RetroNanoBluetooth.enabled].
    val bluetooth: FiioBluetooth? = null,
    // Catalog records specify the acoustic preamp range independently of the filter gain range.
    val preampMinDb: Double = minGainDb - preampOffsetDb,
    val preampMaxDb: Double = maxGainDb - preampOffsetDb,
    val shelfQMaxOverride: Double? = null,
    // A user-added unit can report types that its TEST EQ did not qualify for writing.
    val writeTypes: Set<FilterType>? = null,
    // The rate the DAC computes its filters at while a phone plays (record `peqModel.acoustic.curveRateHz`), for the graph and AUTO only.
    val curveRateHz: Double = Dsp.FS,
) {
    val dsp: DacDsp = DacDsp(shelfForm, curveRateHz)
    val peakQLimit: PeakQLimit? get() = if (airLinkLaw) AirLinkLaw else null
    val registerPreampMinDb: Double get() = preampMinDb + preampOffsetDb
    val registerPreampMaxDb: Double get() = preampMaxDb + preampOffsetDb
    /** Intended (acoustic) shelf Q range: the register Q range divided by [shelfQScale]. */
    val shelfQMin: Double get() = minQ / shelfQScale
    val shelfQMax: Double get() = shelfQMaxOverride ?: (maxQ / shelfQScale)
    internal fun nativeMaxQ(type: FilterType): Double =
        when {
            type.isShelf && shelfQMaxOverride != null -> shelfQMaxOverride * shelfQScale
            type == FilterType.PEAK && productName == "FIIO KA17" && peakingGainCompensation -> 20.0
            else -> maxQ
        }
    /** Intended (acoustic) peak Q range: the register Q range divided by [peakQScale]. */
    val peakQMin: Double get() = minQ / peakQScale
    val peakQMax: Double get() = maxQ / peakQScale
    val hardwareGates: List<String> get() = listOf(
        "Verify exact USB identity and HID interface/descriptor/report size before I/O",
        "Verify selection, complete backup, post-save native readback on actual firmware",
        "Persistence across power cycle and acoustic behaviour unverified",
    )
}

data class FiioBluetooth(
    /** "rfcomm": Bluetooth Classic serial channel found by [sdpUuid]. */
    val transport: String,
    /** The SDP service class the RFCOMM channel is looked up by (Serial Port Profile, 00001101-0000-1000-8000-00805f9b34fb). */
    val sdpUuid: String,
    /** The Bluetooth device name the unit advertises. */
    val name: String,
    /** "fiio-gaia-v1". */
    val protocol: String,
    /** The GAIA vendor id every frame carries (Qualcomm, 0x000A). */
    val vendor: Int,
    /** USB USER slot (160-162) -> the slot byte of the Bluetooth band and preamp commands (0-2). */
    val userSlotIndex: Map<Int, Int>,
    /** USB USER slot -> the preset id `04 13 04` selects and `04 03 04` answers (0xA0-0xA2). */
    val presetIds: Map<Int, Int>,
    /** Filter type -> the type byte of a band over Bluetooth. Every type here is also in the record's `peq.types` (the USB code); the two maps are joined by type, never by number. */
    val types: Map<FilterType, Int>,
    /** How long one request waits for its reply. The unit answers 30-450 ms after the request. */
    val ackTimeoutMs: Int,
)

/** Legacy FIIO_TINY template. Preserve all decoded types. The caller limits sends
 * to the three proven types and supplies the count read from the unit. */
fun FiioConfig.addedTiny(vid: Int, pid: Int, name: String, bands: Int): FiioConfig {
    require(productName == "SNOWSKY TINY A" && bands == maxFilters)
    return copy(productName = name, capture = FiioCaptureIdentity(vid, pid, name, "added"),
        userSlotNames = false, nameBySlotId = false, settings = emptyList(), info = emptyList(),
        settingsPreview = emptyMap(), hardwareVerified = true, maxFilters = bands)
}

/** The reply report follows the descriptor. A send goes to the USER slot the unit is on, from a factory preset to USER1. */
fun FiioConfig.forAirLink(): FiioConfig {
    require(productName == "FIIO Air Link")
    return copy(replyOnCollectionInputs = true, writesActiveUserSlot = true, slotConfirmQueries = 6, eqSwitch = true, droppedTypeCode = 255, airLinkLaw = true, mutedSend = true, cutsFirst = true)
}
