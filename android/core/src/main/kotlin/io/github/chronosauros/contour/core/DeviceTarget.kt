package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.devices.GeneratedDevices
import io.github.chronosauros.contour.core.devices.Recognition
import io.github.chronosauros.contour.core.native.*

/**
 * The DAC the app talks to: a WalkPlay DAC ([walkplay]: Protocol Micro, Protocol Max, TRN Black Pearl) or a
 * FiiO ([fiio]: native FiiO HID protocol; the KA15 was hardware-tested on a Pixel 04.10.2026, the K13 R2R, the
 * SnowSky Melody and Tiny A are routed the same way). Family identity is separate from WalkPlay's wire representation; no native register coercion.
 *
 * Contour 1.6 adds three targets (and the JCally JM12, a second KT Micro) that only [findDevice] knows (they need the USB product name, and the 1.5 recognition list of [find] stays
 * as it was): the Moondrop Dawn Pro 2 ([moondrop], one bank), the Kiwi Ears Allegro Mini ([ktMicro], the DAC leaves the bus after SAVE) and the Moondrop
 * Echo-A ([echo]; the Protocol Micro's planner and write sequence drive it, held to the Echo-A's own limits). None of the three is proven on hardware for a write,
 * so each is [readOnly] in a release and writable in a review build ([Proven]).
 */
data class DeviceTarget private constructor(
    val walkplay: DeviceProtocol? = null,
    private val fiioRecord: FiioConfig? = null,
    val moondrop: MoondropCatalog.Model? = null,
    val ktMicro: KtMicroCatalog.Model? = null,
    val echo: WalkPlayProfile? = null,
    /** A Moondrop gen-1 cable (DUSK-SP, MAY: report 1 over the control pipe): its own session, no preamp, nine bands. */
    val gen1: MoondropGen1Catalog.Model? = null,
    /** The Fosi Audio DS3 (`fosi` family: report 1, 63-byte `77 CMD` frames, reply by GET_REPORT Feature): its own session, 32 bands in each of the user slots 7-9 (eight in UAC 1.0), an overall gain in whole dB. */
    val fosi: FosiCatalog.Model? = null,
    /** A DAC the person added after a passed TEST EQ (marked TEST): the template of a supported relative with this identity ([forAdded]); null for every supported DAC. */
    val added: AddedDac? = null,
    /**
     * An added KT DAC whose design rate nothing settles ([KtDesignRates.rateFor] null for its VID, PID and USB name: 31B2:0111 under a name that is not the Allegro Mini's or the JM12's, a product id outside the table, 3302:2017) while [KtDesignRates.KT_RATE_TESTER]
     * is off: it is read and never written, as a unit whose own bands contradict its rate is ([KtMicroCodec]'s write blocker). Set by [forAdded]; false for every record.
     */
    val addedRateUnresolved: Boolean = false,
    /**
     * The target of a device RECORD whose write is an ADD template (the NiceHCK Octave and the Hi-MAX since 1.9.4, [forRecordTemplate]): [added] still holds the template identity, so the caps, the write, the early
     * checks and the read-back are exactly the added DAC's (one code path, no frames of its own), but the DAC is a supported one: no TEST mark, no TestWatch, no AddedStore entry. False for every other target.
     */
    val recordTemplate: Boolean = false,
    /**
     * The unit was found under a USB identity its record marks `writes: false` (`usb.altIds[].writes`: the JIEZI in UAC 1.0, 2972:0150): it is read exactly as under its main identity and never
     * written, so it is [readOnly] in every build and every DAC-page row is a value with no control. Also set by [withUsbAudio] for added WalkPlay DACs outside UAC 2.0; false for every record's own target ([ofRecord], [recordIdOf]).
     */
    val usbWritesOff: Boolean = false,
) {
    /** The DAC is an added one, marked TEST until a Contour version supports it itself (a record that runs on a template, [recordTemplate], is supported: not TEST). */
    val isTest: Boolean get() = added != null && !recordTemplate

    /**
     * The DAC is under test: Contour asks its owner to unplug it after a send and report the result (TestWatch). An added DAC ([isTest]), or a known one whose write is open only because a tester switch is on and nobody has confirmed a send
     * to it: the NiceHCK Octave while its shelf gain is the tester's
     * ([AddedDacs.OCTAVE_SHELF_TESTER], [octaveShelf]). The other tester switches (SchemeNo15, the inferred WalkPlay ids, the KT rate, the U3, the S-Link, the KT text read) only widen what ADD TO CONTOUR offers, so what they let in is [isTest]
     * already; the FreeDSP Mini, the EPZ TP65, the Kiwi Ears AD1 Pro (since 1.9.6-test4, [KtMicroCatalog.Model.hardwareVerified]) the FiiO Air Link (since 1.9.6-test7, its record's hardwareVerified) and the Moondrop MAY (since 1.9.9-test1, its record's hardwareVerified) are confirmed and never under test. A release (every switch false) has only the added DACs.
     */
    fun isUnderTest(octaveShelf: Boolean = AddedDacs.OCTAVE_SHELF_TESTER): Boolean =
        isTest || gen1?.testerWrite == true || ktMicro?.testerWrite == true || fiioTesterWrite ||
            (recordTemplate && octaveShelf && added?.let { it.vid == 0x3302 && it.pid == AddedDacs.OCTAVE_PID } == true)
    val underTest: Boolean get() = isUnderTest()


    /**
     * The FiiO config the app drives this DAC with now: the record's, except that the SnowSky Melody's follows its pass-filter gate
     * ([SnowSkyMelody.PASS_FILTERS_VERIFIED] or a review build, see [Proven]): LP, HP, BP and AP in the offered types and in what a read decodes.
     * The FiiO KA15's follows [FiioKa15.PASS_FILTERS_VERIFIED] or a review build ([FiioKa15.passFiltersOn], see [Proven]), like the Melody's: a release offered PEAK and the two shelves until a unit had taken the four (it has: the flag is true since 25.10.2026).
     * The FiiO JA11's follows [FiioJa11.PASS_FILTERS_VERIFIED] the same way (true: LOW PASS and HIGH PASS in every build; false, a release offers PEAK and the two shelves).
     * The FiiO Air Link's is [FiioAirLink.CONFIG]: the record with its replies taken from the Input reports of Output 7's collection.
     */
    val fiio: FiioConfig? get() = fiioRecord?.let { if (SnowSkyMelody.isRecord(it)) SnowSkyMelody.CONFIG else if (FiioKa15.isRecord(it)) FiioKa15.CONFIG else if (FiioJa11.isRecord(it)) FiioJa11.CONFIG else if (FiioAirLink.isRecord(it)) FiioAirLink.CONFIG else it }

    /**
     * The Bluetooth (GAIA over RFCOMM) side of this DAC: the record's `bluetooth` block while [RetroNanoBluetooth.RETRO_NANO_BT_TESTER] is true (every build since 1.9.9, the Beta since 1.9.8-test1), else null, so a build with the switch false
     * offers no Bluetooth transport for any DAC. Only the SnowSky RETRO NANO has the block. [FiioGaiaSession] reads the block from [fiio], not from here: the switch decides what the app shows, not what the session can do.
     */
    val bluetooth: FiioBluetooth? get() = if (RetroNanoBluetooth.RETRO_NANO_BT_TESTER) fiio?.bluetooth else null

    /** Which family of code drives this DAC. */
    enum class Family { WALKPLAY, FIIO, MOONDROP, KT_MICRO, WALKPLAY_READ_ONLY, MOONDROP_GEN1, FOSI }
    val family: Family get() = when {
        walkplay != null -> Family.WALKPLAY
        fiio != null -> Family.FIIO
        moondrop != null -> Family.MOONDROP
        ktMicro != null -> Family.KT_MICRO
        gen1 != null -> Family.MOONDROP_GEN1
        fosi != null -> Family.FOSI
        else -> Family.WALKPLAY_READ_ONLY
    }
    /** One of the three Contour 1.6 targets (Dawn Pro 2, Allegro Mini, Echo-A): driven by its own :core session, not by FiiO's or WalkPlay's. */
    val isFamily: Boolean get() = walkplay == null && fiio == null
    /**
     * Read only: the app reads this DAC's EQ and never writes it. A 1.6 family DAC is read only until its write is proven on hardware (its own flag) or the build is a
     * review build ([Proven.on]): the Echo-A ([WalkPlayProfile.hardwareVerified]), the Dawn Pro 2 and the Allegro Mini ([MoondropCatalog.Model.hardwareVerified]).
     * A FiiO-family DAC is read only the same way while its record says `hardwareVerified` false (the JA11, until a unit has taken a write); the four proven FiiO records (KA15, K13 R2R, Melody, Tiny A) say true, so they are never read only.
     */
    val readOnly: Boolean get() = when {
        // found under an identity the record never writes (the JIEZI in UAC 1.0): read only whatever the record's flags and the build say
        usbWritesOff -> true
        // an added DAC passed the write test: it is driven like its relative, and a send is written and read back like any other; but a KT unit whose design rate nothing settles is only read (every band would play at an unknown frequency)
        added != null -> addedRateUnresolved
        echo != null -> !echo.writeOn
        // the FreeDSP Mini writes only through its own allow-list (MoondropCatalog.FREEDSP_MINI_TESTER_WRITE), in every channel: it is not "proven" by a bench run and a release does not wait for Proven, a review build does not widen it
        moondrop != null -> moondrop.writesBlocked || (!moondrop.freedspMini && !Proven.on(moondrop.hardwareVerified))
        // a KT model writes in every build when a unit has taken a send (hardwareVerified) or its testers may try one (KtMicroCatalog.AD1PRO_TESTER: the Kiwi Ears AD1 Pro's record); the others only in a review build
        ktMicro != null -> !Proven.on(ktMicro.writesInRelease)
        gen1 != null -> !Proven.on(gen1.writesInRelease)
        // the Fosi Audio DS3 writes only through its own allow-list (FosiCatalog.DS3_WRITE, false = read only in every build) and, like the other families, in a release only once a unit has taken a write (its record's hardwareVerified)
        fosi != null -> fosi.writesBlocked || !Proven.on(fosi.writesInRelease)
        walkplay != null -> !WalkPlayProfiles.of(walkplay).writeOn
        // every FiiO record follows its own hardwareVerified (the FiiO Air Link's is true since 1.9.6-test7); FiioAirLink.testerWrite opened an unverified Air Link record for its testers before that
        fiioRecord != null -> !Proven.on(fiioRecord.hardwareVerified || FiioAirLink.testerWrite(fiioRecord))
        else -> false
    }
    /** A DS3 identity can allow settings independently of EQ writes. */
    val eqReadOnly: Boolean get() = readOnly || fosi?.eqWrites == false
    /** The FiiO Air Link while its record is not verified ([FiioAirLink.testerWrite]): its write is open for its testers, and its DAC page shows the risk notice of an added DAC. False for every DAC since 1.9.6-test7 (the Air Link record is verified). */
    val fiioTesterWrite: Boolean get() = fiioRecord?.let { FiioAirLink.testerWrite(it) } == true
    /** Why this read-only DAC is not written: the FreeDSP Mini says so in its own words while its write switch is off (not in a shipped build); every other DAC uses [READ_ONLY_ISSUE]. */
    val readOnlyIssue: String get() = when {
        usbWritesOff && isTest -> ADDED_UAC2_ONLY_ISSUE.format(caps.name)
        usbWritesOff -> UAC2_ONLY_ISSUE.format(caps.name)
        moondrop?.writesBlocked == true -> MoondropCatalog.FREEDSP_MINI_READ_ONLY_TEXT
        fosi?.writesBlocked == true -> FosiCatalog.READ_ONLY_TEXT
        else -> READ_ONLY_ISSUE.format(caps.name)
    }

    /** Apply the current connection's class-1 protocols only to user-added WalkPlay templates, including the Echo path. */
    fun withUsbAudio(audioProtocols: List<Int>): DeviceTarget =
        if (isTest && (echo != null || walkplay != null) && !isUac2(audioProtocols)) withoutWrites() else this

    /** The target of the record itself: this one without the [usbWritesOff] a lookup under an alternate identity set. */
    internal val ofRecordIdentity: DeviceTarget get() = when {
        this === RETRO_NANO_BT -> RETRO_NANO
        fosi?.uac1 == true -> FOSI_DS3
        usbWritesOff -> copy(usbWritesOff = false)
        else -> this
    }
    /** This target as found under an identity the record never writes ([readOnly] whatever the build says); see [usbWritesOff]. */
    private fun withoutWrites(): DeviceTarget = copy(usbWritesOff = true)

    /** The DAC has a preamp the app writes; the Allegro Mini has none (its Global Gain is the analog DAC gain, never written). */
    val hasPreamp: Boolean get() = ktMicro == null && gen1 == null
    /** What the preamp is called on this DAC: the Moondrop manufacturer's name for register 0x23. */
    val preampLabel: String get() = if (moondrop != null) "PRE GAIN" else "PREAMP"

    val supportsAb: Boolean get() = walkplay == DeviceProtocol.MICRO
    /** MAX VOLUME (a fixed cut under every profile, [ProtocolMicro.trimmedRegister]): the Protocol Micro only; the Echo-A runs the Micro's planner but is not given one. */
    val takesVolumeTrim: Boolean get() = walkplay?.takesVolumeTrim == true
    val experimental: Boolean get() = !supportsAb
    /** Micro, Protocol Max and TRN Black Pearl: the WalkPlay targets, with their editor/import/preamp policy. */
    val stable: Boolean get() = walkplay != null
    val native: Boolean get() = walkplay == null
    /** The WalkPlay profile of this target (Micro, Max, TRN, Echo-A), or null for a FiiO, a Dawn Pro 2 and an Allegro Mini. */
    val walkplayProfile: WalkPlayProfile? get() = echo ?: walkplay?.let { WalkPlayProfiles.of(it) }
    /**
     * What the DAC Settings page shows for this device; empty = no such page. A WalkPlay target shows [WalkPlaySettings.offered] (in a release the TRN's four
     * proven rows), a FiiO its list, a 1.6 family its [FamilySettings] rows.
     */
    val settings: List<DacSetting> get() = (if (added != null) emptyList() else walkplayProfile?.let { WalkPlaySettings.offered(it) } ?: fiio?.settings ?: FamilySettings.of(this))
        // found under an identity the record never writes: every row stays (the page reads and shows the values) but none has a write command, so [DacSetting.writeEnabled] is false in every build
        .let { rows -> if (usbWritesOff) rows.map { it.copy(writeCommand = null) } else rows }
    /** Header reads of the DAC Settings page (sample rate, firmware), read with the settings; and the values the review preview shows (the hardware's). */
    val info: List<DacInfo> get() = fiio?.info.orEmpty()
    val settingsPreview: Map<String, Int> get() = fiio?.settingsPreview.orEmpty()
    /** KA15: the intended (acoustic) range, register range minus [FiioConfig.preampOffsetDb] (-24..0 dB). */
    /** Never below [Preamp.FLOOR_DB]: only the Dawn Pro 2's register goes lower (-128 dB), and Contour offers it down to -30 like the WalkPlay DACs. */
    val preampMin: Double get() = maxOf(Preamp.FLOOR_DB, fiio?.preampMinDb ?: walkplay?.preampMin?.toDouble() ?: moondrop?.preGainMinDb ?: fosi?.preampMinDb?.toDouble() ?: echo?.protocol?.preampMin?.toDouble() ?: 0.0)
    val preampMax: Double get() = fiio?.preampMaxDb ?: walkplay?.preampMax?.toDouble() ?: moondrop?.preGainMaxDb ?: fosi?.preampMaxDb?.toDouble() ?: echo?.preampMaxDb?.toDouble() ?: 0.0
    /**
     * The grid the editor keeps a manual preamp on: 0.1 dB, or a whole dB for a DAC that keeps whole dB only ([DeviceCapabilities.preampWholeDb]: the KA15, SnowSky Melody
     * and Tiny A, and since 1.6.2 the WalkPlay targets - Protocol Micro, Protocol Max, TRN Black Pearl, Echo-A), so the number on screen is the number the DAC holds after a send.
     * On the WalkPlay targets the planner sends `floor(preamp + 1e-6)` (plus an emulated high shelf's gain, kept on the same grid by [highShelfStepDb]): a manual -2.5 dB went out
     * as -3 while the editor showed -2.5 (user report 27.10.2026).
     */
    val preampStep: Double get() = if (caps.preampWholeDb) 1.0 else 0.1
    /** A stored manual preamp as the DAC holds it: [preampDb] rounded down to [preampStep] (a value saved before the editor kept the grid, or one of a file). */
    fun heldPreamp(preampDb: Double): Double = if (preampStep == 0.1) preampDb else Preamp.floorTo(preampDb, preampStep)
    /** What an added DAC offers on this target: all three types on the Octave's shelf template ([DeviceProtocol.SCHEME_18_SHELVES]), [AddedDac.offeredTypes] with the Octave switch off everywhere else. */
    private val addedOffered: Set<FilterType> get() = added?.offeredTypes(octaveShelves = walkplay == DeviceProtocol.SCHEME_18_SHELVES).orEmpty()
    val caps: DeviceCapabilities get() = baseCaps.let { c ->
        // an added DAC: its own name and identity, the band count it answered and PEAK, LOW SHELF and HIGH SHELF (never a pass filter); everything else (ranges, shelf limits and conventions, preamp, rate) is its template's
        added?.let { a -> c.copy(name = a.name, vendorId = a.vid, productId = a.pid, bands = a.bands, types = c.types.filterTo(linkedSetOf()) { it in addedOffered }) } ?: c
    }
    private val baseCaps: DeviceCapabilities get() = walkplay?.caps ?: fiio?.let { f ->

        DeviceCapabilities(f.productName, f.capture?.vendorId ?: 0, f.capture?.productId ?: 0, f.maxFilters,
            f.minGainDb, f.maxGainDb, f.minQ, f.maxQ, f.minFrequencyHz.toDouble(), f.maxFrequencyHz.toDouble(),
            f.typeCodes.keys, f.preampWholeDb, shelfForm = f.shelfForm, shelfQScale = f.shelfQScale, peakQScale = f.peakQScale, shelfQMaxOverride = f.shelfQMaxOverride)
    } ?: familyCaps()
    /** The limits of the 1.6 families, from their :core catalogs; only what Contour offers is in [DeviceCapabilities.types] (the Dawn Pro 2: PEAK, plus its shelves and pass filters behind their flags). */
    private fun familyCaps(): DeviceCapabilities = when {
        // the FreeDSP Mini: its own name and what it offers (PEAK, plus the shelves while MoondropCatalog.FREEDSP_MINI_SHELVES), the record's ranges
        moondrop != null && moondrop.freedspMini -> DeviceCapabilities(MoondropCatalog.FREEDSP_MINI_NAME, MoondropCatalog.VENDOR_ID, moondrop.productIds.min(), moondrop.bandCount,
            moondrop.minGainDb, moondrop.maxGainDb, moondrop.minQ, moondrop.maxQ, moondrop.minFrequencyHz, moondrop.maxFrequencyHz, MoondropCatalog.FREEDSP_MINI_OFFERED_TYPES, false, shelfForm = moondrop.shelfForm, shelfQScale = moondrop.shelfQScale)
        moondrop != null -> DeviceCapabilities(MOONDROP_NAME, MoondropCatalog.VENDOR_ID, moondrop.productIds.min(), moondrop.bandCount,
            moondrop.minGainDb, moondrop.maxGainDb, moondrop.minQ, moondrop.maxQ, moondrop.minFrequencyHz, moondrop.maxFrequencyHz, MOONDROP_TYPES, false, shelfForm = moondrop.shelfForm, shelfQScale = moondrop.shelfQScale)
        ktMicro != null -> DeviceCapabilities(ktMicro.name, ktMicro.data.vendorId, ktMicro.productIds.min(), ktMicro.bandCount,
            ktMicro.minGainDb, ktMicro.maxGainDb, ktMicro.minQ, ktMicro.maxQ, ktMicro.minFrequencyHz, ktMicro.maxFrequencyHz, ktMicro.nativeTypes, false, shelfForm = ktMicro.shelfForm, shelfQScale = ktMicro.shelfQScale, shelfLimits = ktMicro.shelfLimits)
        gen1 != null -> gen1.caps()
        fosi != null -> fosi.caps()
        // The Echo-A's record gives the band count, gain, Q and types; its frequency range is still "unknown" there (PendingRecords), and its preamp
        // policy is the Protocol Micro's, whose code drives it (see [WalkPlayProfiles.echoA]).
        else -> requireNotNull(echo).caps
    }
    /** The USER slot a send goes to when the app has not chosen one (KA15: USER1). */
    val destinationSlot: Int? get() = fiio?.userSlots?.minOrNull()
    /** The WalkPlay code whose preamp rules apply: the stable protocol, or the Protocol Micro's for a writable Echo-A (a read-only one keeps the plain range). */
    private val preampRules: DeviceProtocol? get() = walkplay ?: writableEcho?.protocol
    /** The Echo-A while its write is on ([WalkPlayProfiles.ECHO_A_HARDWARE_VERIFIED]); its preamp rules are the Protocol Micro's, held to the profile's own top. */
    private val writableEcho: WalkPlayProfile? get() = echo?.takeIf { it.writeOn }
    /** The preamp control, the clipboard import and the send checks follow the WalkPlay planner's rules for this target (Micro, Max, TRN, and an Echo-A whose write is on). */
    val usesWalkPlayRules: Boolean get() = preampRules != null
    fun shelfOffset(bands: List<Band>): Double = preampRules?.shelfOffset(bands) ?: 0.0
    /** The HIGH SHELF is emulated here: a LOW SHELF of the opposite gain plus the shelf gain folded into the preamp ([ProtocolMicro.deviceBands]): the Protocol Micro, and the Echo-A while its write is on. */
    val emulatesHighShelf: Boolean get() = walkplay == DeviceProtocol.MICRO || writableEcho != null
    /**
     * The grid the gain of an emulated HIGH SHELF is kept on, or null where the shelf is native: the preamp resolution of the DAC (a whole dB on the Micro and the Echo-A), because the
     * gain goes into the preamp register. Off the grid the register rounds down and the level ends below what the editor shows (Echo-A phone run 25.10.2026: -3 dB preamp and a -1.5 dB
     * shelf wrote -5, 0.5 dB low).
     */
    val highShelfStepDb: Double? get() = if (emulatesHighShelf) preampStep else null
    /** Does this stored explicit preamp fit the device with these bands? The planner's own rule (WalkPlay) or the KA15 range. */
    fun preampFits(bands: List<Band>, preampDb: Double): Boolean =
        writableEcho?.let { preampDb.isFinite() && ProtocolMicro.preampFits(bands, preampDb, it.preampMaxDb) }
            ?: preampRules?.preampFits(bands, preampDb) ?: (!hasPreamp || (preampDb.isFinite() && preampDb in preampMin..preampMax))
    /** Why [preampDb] does not fit with these [bands] (the planner's own refusal text), or null; null too for a target that does not use the WalkPlay rules. */
    fun preampRefusal(bands: List<Band>, preampDb: Double): String? =
        writableEcho?.let { e -> if (preampFits(bands, preampDb)) null else if (preampDb.isFinite()) ProtocolMicro.preampRefusal(bands, preampDb, e.preampMaxDb) else "Preamp $preampDb dB is not a number" }
            ?: preampRules?.preampRefusal(bands, preampDb)
    /** AUTO's refusal for [bands] (the preamp it needs is below the floor), or null; the WalkPlay rules only. */
    fun autoRefusal(bands: List<Band>): String? = preampRules?.autoRefusal(bands)
    /** The lowest 0.1 dB manual preamp whose register equals AUTO's (AUTO to MANUAL never changes the sound), or null; the WalkPlay rules only. */
    fun manualForAuto(bands: List<Band>): Double? = preampRules?.manualForAuto(bands)
    /**
     * Import of a file's explicit preamp, as [DeviceProtocol.fitImportedPreamp] does it, with this target's own [preampFits]: rounded DOWN to 0.1 dB, the exact
     * file value kept when rounding would flip the verdict. Nothing is capped.
     */
    fun fitImportedPreamp(bands: List<Band>, preampDb: Double): Double {
        if (!preampDb.isFinite()) return if (preampDb.isNaN()) 0.0 else if (preampDb > 0) preampMax else preampMin
        val down = Preamp.floorTo(preampDb, preampStep)
        return if (preampFits(bands, down) == preampFits(bands, preampDb)) down else preampDb
    }
    fun shownPreamp(profile: Profile): Double = if (!hasPreamp) 0.0 else writableEcho?.let { e ->
        ProtocolMicro.devicePreamp(profile.bands, profile.preampDb, e.preampMaxDb) - ProtocolMicro.highShelfGainSum(profile.bands)
    } ?: preampRules?.shownPreamp(profile) ?: profile.effectivePreampDb(shelfForm)
    /**
     * How this DAC builds a shelf (record `peq.shelfForm`, see [ShelfForm]): what the graph draws and what AUTO preamp computes for it. With no DAC attached the app's target is the Protocol Micro (slope), so the
     * editor looks and computes as it did before the field existed. Band registers and coefficient bytes never follow it.
     */
    val shelfForm: ShelfForm get() = caps.shelfForm
    /** The Q this DAC takes for a [type] band: a type has its own range where the DAC stores a scaled Q (KA15 and TRN shelves, K13 peaks: the register range divided by sqrt(2)). */
    fun qRange(type: FilterType): ClosedFloatingPointRange<Double> = caps.qRange(type)

    /** The graph's short headline for the first refusal; the detailed planner reasons stay untouched. */
    fun invalidEqHeadline(profile: Profile, reasons: List<String> = issues(profile)): String {
        // The graph shows this headline when it cannot draw the curve: that failure names its cause before any send blocker.
        val curveFailure = runCatching { Dsp.responseDb(profile.bands, shelfForm) }.exceptionOrNull()?.message
        val issue = (curveFailure ?: reasons.firstOrNull()).orEmpty().trim().lowercase(java.util.Locale.ROOT)
        val band = Regex("""^band (\d+):""").find(issue)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { profile.bands.getOrNull(it - 1) }
            ?: if ("no finite response" in issue) profile.bands.firstOrNull {
                it.enabled && (!it.freqHz.isFinite() || it.freqHz !in caps.freqMinHz..caps.freqMaxHz ||
                    !it.gainDb.isFinite() || (!it.type.isPass && it.gainDb !in caps.gainRange(it.type)) ||
                    !caps.acceptsQ(it.type, it.q))
            } else null
        val cause = when {
            Regex("""^\d+ (enabled )?bands;""").containsMatchIn(issue) -> "band count"
            // A shelf without a real response also fails the preamp calculation: name the shelf, not the preamp.
            band == null && "no finite response" in issue &&
                profile.bands.any { it.enabled && (it.type == FilterType.LOW_SHELF || it.type == FilterType.HIGH_SHELF) } -> "shelf gain or Q"
            issue.startsWith("pregain") || issue.startsWith("preamp") || issue.startsWith("auto preamp") ||
                issue.startsWith("manual/auto attenuation") || issue.startsWith("this eq needs") -> "preamp"
            // Max/catalog refusals group the fields into one range reason. Resolve that reason from its band.
            band != null && (!band.freqHz.isFinite() || band.freqHz !in caps.freqMinHz..caps.freqMaxHz) -> "frequency"
            band != null && (!band.gainDb.isFinite() || (!band.type.isPass && band.gainDb !in caps.gainRange(band.type))) -> "gain"
            band != null && !caps.acceptsQ(band.type, band.q) -> "Q"
            "shelf" in issue || (band?.type in setOf(FilterType.LOW_SHELF, FilterType.HIGH_SHELF) &&
                "non-finite biquad" in issue) -> "shelf gain or Q"
            " hz outside " in issue || issue.startsWith("frequency") -> "frequency"
            " db outside " in issue -> "gain"
            Regex("""\bq\b""").containsMatchIn(issue) && "outside" in issue -> "Q"
            else -> return "INVALID EQ - EDIT BAND"
        }
        return "INVALID EQ - adjust $cause"
    }

    /** A fit may reduce the band count, but keeps a native DAC's manual preamp. */
    private fun overCapacityIssues(profile: Profile): List<String> {
        val gain = profile.preampDb
        if (gain != null && !preampFits(profile.bands, gain))
            return listOf("Pregain %.1f outside %.1f..%.1f dB".format(java.util.Locale.ROOT, gain, preampMin, preampMax))
        return listOf("${profile.bands.size} bands; ${caps.name} accepts ${caps.bands}; no truncation")
    }

    fun issues(profile: Profile): List<String> {
        // found under an identity the record never writes (the JIEZI in UAC 1.0): nothing is planned, whatever the profile holds
        if (usbWritesOff) return listOf(readOnlyIssue)
        // an added DAC offers PEAK and the two shelves only, whatever its template's planner would take (the pass filters of the Echo-A, the Max and the Tiny A are refused here)
        // (a SchemeNo18, PEAK only: the planner below refuses the type with the DAC's name)
        if (added != null && addedOffered == AddedDac.OFFERED_TYPES) profile.bands.forEachIndexed { i, b -> if (b.enabled && b.type !in caps.types) return listOf("Band ${i + 1}: type unsupported") }
        if (walkplay != null) return ((if (added != null) walkplay.plan(profile.bands, profile.preampDb, caps) else walkplay.plan(profile)) as? DevicePlan.Rejected)?.issues.orEmpty() // an added DAC: the template's limits, its own name
        val f = fiio ?: return familyIssues(profile)
        return runCatching {
            require(f.codecBlockers.isEmpty()) { f.codecBlockers.joinToString("; ") }
            require(f.userSlots.isNotEmpty()) { if (Proven.channel == BuildChannel.PERF) "No proven writable user slot" else "This DAC has no slot Contour can write to." }
            if (profile.bands.size > caps.bands) return overCapacityIssues(profile)
            // Every concrete problem is listed (each field of each band, then the preamp): the first one is what HOLD TO SEND shows.
            val found = mutableListOf<String>()
            profile.bands.forEachIndexed { i, b ->
                val n = i + 1
                if (!b.enabled) return@forEachIndexed // FiioCodec pads incompatible OFF bands
                // Shelves and peaks have their own intended Q range when the DAC stores a scaled Q (KA15 shelves, K13 peaks: up to 7.07).
                val scaled = caps.qScale(b.type) != 1.0
                val (qLo, qHi) = caps.qRange(b.type).let { it.start to it.endInclusive }
                if (b.type !in caps.types) found += "Band $n: type unsupported"
                if (!b.freqHz.isFinite() || b.freqHz !in caps.freqMinHz..caps.freqMaxHz)
                    found += "Band $n: freq ${num(b.freqHz)} Hz outside ${num(caps.freqMinHz)}-${num(caps.freqMaxHz)} Hz"
                // A pass filter has no gain: it is written as 0 and its stored value is not checked against the range.
                if (!b.gainDb.isFinite() || (!b.type.isPass && b.gainDb !in caps.gainRange(b.type)))
                    found += "Band $n: gain ${num(b.gainDb)} dB outside ${num(caps.gainRange(b.type).start)}..${num(caps.gainRange(b.type).endInclusive)} dB"
                if (!b.q.isFinite() || b.q !in qLo..qHi)
                    found += "Band $n: ${if (!scaled) "" else if (b.type.isShelf) "shelf " else "peak "}Q %.2f outside %.2f-%.2f".format(java.util.Locale.ROOT, b.q, qLo, qHi)
            }
            val gain = profile.effectivePreampDb(shelfForm)
            if (!(gain.isFinite() && gain in preampMin..preampMax))
                found += "Pregain %.1f outside %.1f..%.1f dB".format(java.util.Locale.ROOT, gain, preampMin, preampMax)
            if (found.isNotEmpty()) return found
            FiioCodec(f).planOnExplicitSend(profile.copy(preampDb = gain), destinationSlot!!, true)
        }.exceptionOrNull()?.let { listOf(it.message ?: "Unrepresentable EQ") }.orEmpty()
    }
    /** Why [profile] cannot be sent to a 1.6 family DAC (empty = it can): the ranges of the DAC's catalog in the wording of the FiiO block, then the codec's own checks. */
    private fun familyIssues(profile: Profile): List<String> {
        if (readOnly) return listOf(readOnlyIssue)
        if (fosi?.eqWrites == false) return listOf(FosiCodec.UAC1_EQ_READ_ONLY)
        // A writable Echo-A is planned by the Protocol Micro's planner with its own limits, exactly as the session writes it.
        echo?.let { return (ProtocolMicro.plan(profile, it.caps, it.preampMaxDb) as? DevicePlan.Rejected)?.issues.orEmpty() }
        val found = mutableListOf<String>()
        if (profile.bands.size > caps.bands) return overCapacityIssues(profile)
        profile.bands.forEachIndexed { i, b ->
            if (!b.enabled) return@forEachIndexed
            val n = i + 1
            if (b.type !in caps.types) found += "Band $n: type unsupported"
            if (!b.freqHz.isFinite() || b.freqHz !in caps.freqMinHz..caps.freqMaxHz)
                found += "Band $n: freq ${num(b.freqHz)} Hz outside ${num(caps.freqMinHz)}-${num(caps.freqMaxHz)} Hz"
            if (!b.gainDb.isFinite() || (!b.type.isPass && b.gainDb !in caps.gainRange(b.type)))
                found += "Band $n: gain ${num(b.gainDb)} dB outside ${num(caps.gainRange(b.type).start)}..${num(caps.gainRange(b.type).endInclusive)} dB"
            // a shelf's intended Q range is the register range divided by the DAC's shelf scale (the Dawn Pro 2: up to 7.07); a DS3 shelf near its one Q is that Q ([DeviceCapabilities.acceptsQ]: FosiPlay writes its own)
            val qRange = caps.qRange(b.type)
            if (!caps.acceptsQ(b.type, b.q))
                found += "Band $n: ${if (caps.qScale(b.type) != 1.0) "shelf " else ""}Q %.2f outside %.2f-%.2f".format(java.util.Locale.ROOT, b.q, qRange.start, qRange.endInclusive)
        }
        // AUTO is computed from the curve, and a band with no real response (a strong, steep shelf inside the DAC's own ranges) has no curve: that is a reason
        // to name, like the same band with a manual preamp, never an exception for the page that asks while it draws (1.6.5 threw it from here).
        val gain = if (!hasPreamp && moondrop == null) null else runCatching { profile.effectivePreampDb(shelfForm) }.getOrElse { e ->
            if (found.isNotEmpty()) return found
            // the FreeDSP Mini has its own writer's rules (a shelf with no real response, a band that does not fit Q30); the Dawn Pro 2's planner is not asked about it
            return moondrop?.let { if (it.freedspMini) FreeDspMiniCodec.issues(it, profile.bands) else MoondropCodec.planFor(it, profile.bands, null).issues }.orEmpty().ifEmpty { listOf(e.message ?: "Unrepresentable EQ") }
        }
        if (hasPreamp && gain != null && !(gain.isFinite() && gain in preampMin..preampMax))
            found += "Pregain %.1f outside %.1f..%.1f dB".format(java.util.Locale.ROOT, gain, preampMin, preampMax)
        if (found.isNotEmpty()) return found
        val issues = when {
            moondrop != null -> if (moondrop.freedspMini) FreeDspMiniCodec.issues(moondrop, profile.bands) else MoondropCodec.planFor(moondrop, profile.bands, gain).issues
            gen1 != null -> MoondropGen1Codec.issues(gen1, profile.bands)
            fosi != null -> FosiCodec.issues(fosi, profile.bands)
            else -> KtMicroCodec.issues(requireNotNull(ktMicro), profile.copy(preampDb = 0.0))
        }
        if (issues.isNotEmpty() || shelfForm != ShelfForm.SLOPE) return issues
        return profile.bands.mapIndexedNotNull { i, b ->
            if (!b.enabled || !b.type.isShelf || b.q <= 1.0) return@mapIndexedNotNull null
            // The Mini designs its coefficients from the rounded registers. Check those values too.
            val unsafe = b.exceedsShelfCeiling(shelfForm) || (moondrop?.freedspMini == true &&
                FreeDspMiniCodec.bandWrite(i, b).let { w ->
                    b.copy(q = w.qQ8 / 256.0, gainDb = w.gainQ8 / 256.0).exceedsShelfCeiling(shelfForm)
                })
            if (unsafe) SendBlocked.band(caps.name, i + 1, b.type) else null
        }
    }

    companion object {
        /** The display names of the 1.6 families, from their records. */
        val MOONDROP_NAME: String = GeneratedDevices.MOONDROP_DAWN_PRO_2.name
        /** The Allegro Mini's display name; a KT target's own is its caps name ([KtMicroCatalog.Model.name]). */
        val KT_NAME: String = GeneratedDevices.KIWI_EARS_ALLEGRO_MINI.name
        /** 1.6: the Dawn Pro 2 offers PEAK; its pass filters (LP, HP) where [MoondropCatalog.passFiltersOn] and its shelves (LS, HS) where [MoondropCatalog.shelvesOn] (proven or a review build). */
        val MOONDROP_TYPES: Set<FilterType> get() = MoondropCatalog.OFFERED_TYPES
        /** Why a read-only DAC is not written: a review build names the gate, a release only says it is read only. */
        val READ_ONLY_ISSUE: String get() = if (Proven.channel == BuildChannel.PERF) "%s is read only: not verified on hardware, Contour sends nothing to it" else "%s is read only in Contour"
        const val ADDED_UAC2_ONLY_ISSUE = "%s takes an EQ from Contour only in UAC 2.0"

        /** Missing, mixed and unknown audio interface protocols do not establish UAC 2.0. */
        internal fun isUac2(audioProtocols: List<Int>) = audioProtocols.isNotEmpty() && audioProtocols.all { it == 0x20 }

        /** Why a DAC found under an identity its record never writes (the JIEZI in UAC 1.0) is not written; `%s` = the DAC's name. Same text in every build. */
        const val UAC2_ONLY_ISSUE = "%s takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control"
        /** A number in an issue text: whole values without decimals ("0", "25000"), others to one place. */
        internal fun num(x: Double): String =
            if (x.isFinite() && x == Math.rint(x) && Math.abs(x) < 1e9) x.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, x)
        private const val BLOCK_LABEL_MAX = 30 // as wide as the longest label HOLD TO SEND already shows
        private const val BLOCK_LABEL_GENERIC = "INVALID EQ - EDIT BAND"
        private val bandIssue = Regex("""^Band (\d+): (.*?)(?: outside .*)?$""")
        private val bandCountIssue = Regex("""^(\d+) bands; .* accepts (\d+);""")
        private val bandCountReason = Regex("""^\d+ (enabled )?bands; .+ (has|accepts) \d+""")
        private val bandRowReason = Regex("""^(?:Band )?(\d+): """)

        /**
         * True for a refusal that says only that the profile has more bands than the DAC: WalkPlay "N enabled bands; X has M" ([DeviceProtocol.plan], [ProtocolMicro.plan]) and the FiiO and 1.6 families'
         * "N bands; X accepts M; no truncation" (here). [DeviceFit] treats it as fixable: the band count is what the simplified profile changes.
         */
        fun isBandCountReason(issue: String): Boolean = bandCountReason.containsMatchIn(issue.trim())

        /**
         * The editor row (1-based) a refusal is about ("Band N: type unsupported", "Band N: freq ... outside", WalkPlay's "Band N: outside X supported types/ranges" and "N: SHELF is not supported by X"), or null for a refusal
         * that names no band (the band count, the preamp). [DeviceFit] judges the band itself, not the words of the text.
         */
        fun reasonRow(issue: String): Int? = bandRowReason.find(issue.trim())?.groupValues?.get(1)?.toIntOrNull()

        /**
         * The text HOLD TO SEND shows for the first of [issues] (short, uppercase), e.g. "BAND 10: FREQ 0 HZ - EDIT BAND"
         * or "PREAMP OUT OF RANGE". Anything it does not recognise, or that would not fit, stays the generic label.
         */
        fun blockLabel(issues: List<String>): String {
            val issue = issues.firstOrNull()?.trim() ?: return BLOCK_LABEL_GENERIC
            if (issue == "Read the DAC first") return "READ THE DAC FIRST"
            // an added KT Micro whose bands contradict the design rate of the table ([KtMicroCodec.Snapshot.writeBlocker]): read, never written
            if (issue.contains(Regex(""" is read only(:| in Contour$)"""))) return FamilyDevices.READ_ONLY_LABEL
            // a DAC found under an identity its record never writes (the JIEZI in UAC 1.0): read only by design, not "not verified"
            if (issue.contains(" takes an EQ only in UAC 2.0:") || issue.endsWith(ADDED_UAC2_ONLY_ISSUE.removePrefix("%s"))) return "READ ONLY"
            if (issue.startsWith("Pregain") || issue.contains("preamp", ignoreCase = true)) return "PREAMP OUT OF RANGE"
            bandCountIssue.find(issue)?.let { return "${it.groupValues[1]} BANDS - MAX ${it.groupValues[2]}" }
            val m = bandIssue.find(issue) ?: return BLOCK_LABEL_GENERIC
            val base = "BAND ${m.groupValues[1]}: ${m.groupValues[2].uppercase(java.util.Locale.ROOT)}"
            return when {
                "$base - EDIT BAND".length <= BLOCK_LABEL_MAX -> "$base - EDIT BAND"
                base.length <= BLOCK_LABEL_MAX -> base
                else -> BLOCK_LABEL_GENERIC
            }
        }
        val MICRO = DeviceTarget(walkplay = DeviceProtocol.MICRO)
        val MAX = DeviceTarget(walkplay = DeviceProtocol.MAX)
        val TRN = DeviceTarget(walkplay = DeviceProtocol.TRN)
        val KA15 = DeviceTarget(fiioRecord = FiioCatalog.KA15)
        val K13 = DeviceTarget(fiioRecord = FiioCatalog.K13)
        val MELODY = DeviceTarget(fiioRecord = FiioCatalog.MELODY)
        val TINY_A = DeviceTarget(fiioRecord = FiioCatalog.TINY_A)
        /** The FiiO JadeAudio JA11 (found by its USB name; [readOnly] in a release until its record says `hardwareVerified`). */
        val FIIO_JA11 = DeviceTarget(fiioRecord = FiioCatalog.JA11)
        /** The SnowSky RETRO NANO (0A12:4007, found by its USB name) and the FiiO JadeAudio JIEZI (2972:0151, found by its USB name): both written and read back from a phone on 13.11.2026, so their records say `hardwareVerified` true. */
        val RETRO_NANO = DeviceTarget(fiioRecord = FiioCatalog.RETRO_NANO)
        /** GAIA has its own verified type map and 0.1 dB preamp (firmware 6.7, BT write followed by USB read). */
        val RETRO_NANO_BT = DeviceTarget(fiioRecord = FiioCatalog.RETRO_NANO.let { usb ->
            usb.copy(typeCodes = usb.typeCodes.filterKeys { it in requireNotNull(usb.bluetooth).types }, preampWholeDb = false)
        })
        val FIIO_JIEZI = DeviceTarget(fiioRecord = FiioCatalog.JIEZI)
        /** The FiiO Air Link (2972:0158, found by its USB name "FIIO Air Link"; Output 7 and no Input 7, replies on Input 8 or 9): null while [FiioAirLink.AIRLINK_TESTER] is false, the record is then not in this build. Verified since 1.9.6-test7 (issue 56: an owner's unit on firmware 2.3.0 kept a send over an unplug), so every build writes it. */
        val FIIO_AIR_LINK: DeviceTarget? = if (FiioAirLink.AIRLINK_TESTER) DeviceTarget(fiioRecord = FiioAirLink.record) else null
        private val MELODY_WITH_PASS = DeviceTarget(fiioRecord = SnowSkyMelody.config(true))
        private val KA15_WITH_PASS = DeviceTarget(fiioRecord = FiioKa15.config(true))
        /** The KA15 as the app plans with it now is [KA15]; this is it with LP, HP, BP and AP offered whatever the flag says (the bench's `--pass-filters` and the tests). */
        fun ka15(passFilters: Boolean): DeviceTarget = if (passFilters) KA15_WITH_PASS else KA15
        /** The Melody as the app plans with it now is [MELODY]; this is it with LP, HP, BP and AP offered whatever the flag says (the bench's `--pass-filters` and the tests). */
        fun melody(passFilters: Boolean): DeviceTarget = if (passFilters) MELODY_WITH_PASS else MELODY
        val DAWN_PRO_2 = DeviceTarget(moondrop = MoondropCatalog.dawnPro2)
        /** The Moondrop FreeDSP Mini (35D8:98D4, found by VID and PID; supported since 1.9.0, tested by two Mini owners on their units with the tester versions 1.8.2-freedsptest1, 1.8.3-freedsptest2 and 1.8.5-freedsptest3, issue 2): PEAK and shelf bands and the pre-gain to Custom EQ (slot 7) in every build through its own allow-list ([MoondropCatalog.FREEDSP_MINI_TESTER_WRITE], [MoondropCatalog.FREEDSP_MINI_SHELVES]); nothing was measured by Contour. */
        val FREEDSP_MINI = DeviceTarget(moondrop = MoondropCatalog.freedspMini)
        val ALLEGRO_MINI = DeviceTarget(ktMicro = KtMicroCatalog.models.first())
        /** The JCally JM12 (KT02H20, same VID:PID as the Allegro Mini, found by its USB name): written and read back from a phone on 10.11.2026 (run 2026-11-10-jcally-jm12-11-phone), so it writes in every build. */
        val JCALLY_JM12 = DeviceTarget(ktMicro = KtMicroCatalog.jm12Models.first())
        /** The Kiwi Ears AD1 (3302:20E3, a KT Micro register DAC on the WalkPlay vendor id, found by its USB name): written and read back from a phone on 13.11.2026, so it writes in every build. */
        val KIWI_EARS_AD1 = DeviceTarget(ktMicro = KtMicroCatalog.ad1Models.first())
        /** The Moondrop CHU II DSP (31B2:0113, KT_0211L like the Allegro Mini, found by its USB name "Chu2 DSP"; its DSP designs at the 48 kHz stream rate, unlike the Allegro Mini): written and read back from a phone and kept over a replug on 28.11.2026, so it writes in every build. */
        val MOONDROP_CHU_II_DSP = DeviceTarget(ktMicro = KtMicroCatalog.chu2Models.first())
        /** The Kiwi Ears AD1 Pro (31B2:0113, found by its USB name "Kiwi Ears AD1 Pro"; the CHU II DSP's PID): null while [KtMicroCatalog.AD1PRO_TESTER] is false, the record is then not in this build. An AD1 Pro owner's unit took EQ sends, Global Gain and the EQ switch from the Beta and kept the EQ over an unplug (issue 12), so since 1.9.6 it is [KtMicroCatalog.Model.hardwareVerified]: it writes in every build and is not under test. */
        val KIWI_EARS_AD1_PRO: DeviceTarget? = KtMicroCatalog.ad1ProModels.firstOrNull()?.let { DeviceTarget(ktMicro = it) }
        /** The Tanchjim Space II (3302:4381, WalkPlay SchemeNo16 on the Protocol Max's code, found by its USB name): written and read back from a phone on 13.11.2026, so it writes in every build. */
        val SPACE_2 = DeviceTarget(walkplay = DeviceProtocol.SPACE_2)
        /** The EPZ TP65 (3302:4325, found by its USB name; supported since 1.8.2): read by Contour on a TP65 owner's unit (1.8.0-tp65test2) and written there with its own sequence ([WalkPlayProfiles.TP65_TESTER_WRITE]; PEAK with 1.8.1-tp65test3, the shelves with tp65test4, each VERIFIED); no DAC settings, the preamp read only. */
        val EPZ_TP65 = DeviceTarget(walkplay = DeviceProtocol.EPZ_TP65)
        /** The AFUL EMBER-01 (3302:44D9, WalkPlay SchemeNo18, found by its USB name): [WalkPlayProfiles.EMBER_01_VERIFIED] says whether a release writes it. */
        val AFUL_EMBER_01 = DeviceTarget(walkplay = DeviceProtocol.EMBER_01)
        val ECHO_A = DeviceTarget(echo = WalkPlayProfiles.echoA)
        /**
         * The target of a device record whose write is an ADD template: the record gives the USB identity and the band count, [forAdded] gives everything else (the sessions, the planner, the frames, the types it offers), so the frames
         * of the record and of the added DAC are one code ([RecordTemplateTest] compares them byte for byte). The USB name of the record is the name the added entry had, so the per-DAC keys of the app ([caps] name) stay.
         */
        internal fun forRecordTemplate(kind: AddedDac.Kind, usb: io.github.chronosauros.contour.core.devices.UsbIdentity, bands: Int, octaveShelf: Boolean = AddedDacs.OCTAVE_SHELF_TESTER): DeviceTarget =
            requireNotNull(forAdded(AddedDac(kind, usb.vendorId, usb.productId, requireNotNull(usb.productName), bands), octaveShelf = octaveShelf)) { "${usb.recordId}: no template for $kind" }.copy(recordTemplate = true)
        /** The NiceHCK Octave (3302:39C3, WalkPlay SchemeNo18, found by its USB name; supported since 1.9.4): the SchemeNo16 template, PEAK only; while [AddedDacs.OCTAVE_SHELF_TESTER] is true (the Beta) the SchemeNo18 shelf template, PEAK and both shelves with the shelf gain register at half, exactly what an added Octave offers then. */
        val NICEHCK_OCTAVE = forRecordTemplate(AddedDac.Kind.WALKPLAY_MAX, GeneratedDevices.NICEHCK_OCTAVE_USB, GeneratedDevices.NICEHCK_OCTAVE_BANDS)
        /** The Hi-MAX (3302:12CA, WalkPlay SchemeNo11, found by its USB name; supported since 1.9.4): the Echo-A's path of the added DACs, PEAK and both shelves. */
        val HI_MAX = forRecordTemplate(AddedDac.Kind.WALKPLAY_ECHO, GeneratedDevices.HI_MAX_USB, GeneratedDevices.HI_MAX_BANDS)
        // Community sends and unplug checks on 2026-12-09, issues #23 and #49. Keep the tested template frames.
        val TRUTHEAR_KEYX = forRecordTemplate(AddedDac.Kind.WALKPLAY_SCHEME15, GeneratedDevices.TRUTHEAR_KEYX_USB, GeneratedDevices.TRUTHEAR_KEYX_BANDS)
        val LETSHUOER_LC01 = forRecordTemplate(AddedDac.Kind.WALKPLAY_MAX, GeneratedDevices.LETSHUOER_LC01_USB, GeneratedDevices.LETSHUOER_LC01_BANDS)
        /** The templates of added DACs without an identity: what [of] answers for a read of an added one; no lookup returns them. */
        private val SCHEME_15 = DeviceTarget(walkplay = DeviceProtocol.SCHEME_15)
        private val SCHEME_16 = DeviceTarget(walkplay = DeviceProtocol.SCHEME_16)
        private val SCHEME_18_SHELVES = DeviceTarget(walkplay = DeviceProtocol.SCHEME_18_SHELVES)
        /** The Moondrop DUSK-SP (35D8:1499, found by its USB name; [readOnly] in a release until its record says `hardwareVerified`). */
        val MOONDROP_DUSK = DeviceTarget(gen1 = MoondropGen1Catalog.duskSp)
        /** The Moondrop MAY (35D8:1497, found by its USB name, the DUSK-SP's protocol): read by two owners with 1.9.1 and written by one with the Beta 1.9.9-test1 (unplug check, issue 26: its record is hardwareVerified, every build writes it); while [MoondropGen1Catalog.MAY_TESTER_WRITE] is false no lookup finds it ([usbRows]). */
        val MOONDROP_MAY = DeviceTarget(gen1 = MoondropGen1Catalog.may)
        /** One DS3 record, two exact-name USB identities. UAC 1.0 reads eight bands and writes USB mode and game effect only. */
        val FOSI_DS3 = DeviceTarget(fosi = FosiCatalog.ds3)
        val FOSI_DS3_UAC1 = DeviceTarget(fosi = FosiCatalog.ds3Uac1)
        /** An Echo-A target for [profile] (tests: the writable variant, `echoA.copy(hardwareVerified = true)`). */
        internal fun forEcho(profile: WalkPlayProfile) = DeviceTarget(echo = profile)

        /**
         * The target of an added DAC ([AddedDac]): the template of its relative with its identity. WALKPLAY_ECHO is the Echo-A's profile (the Protocol Micro's code and coefficient rate), WALKPLAY_MAX the Protocol Max's
         * code with the libraries' limits, WALKPLAY_SCHEME15 the same with 8 bands ([AddedTemplates]); all three have the write of an added DAC ([WalkPlay.addedWriteSequence]) and a preamp up to 0 dB in every channel. FIIO_TINY the Tiny A's config. Null for a kind this version cannot drive. A KT Micro entry whose rate nothing settles ([KtDesignRates.rateFor] with [ktRateTester], [u3Tester] and [kt3016Tester], the switches by default) is a target that is [readOnly]; one of a chip with another register layout is null (the S-Link's has its map while [kt3016Tester]).
         */
        fun forAdded(a: AddedDac, ktRateTester: Boolean = KtDesignRates.KT_RATE_TESTER, u3Tester: Boolean = KtDesignRates.U3_TESTER, kt3016Tester: Boolean = KtMicroCatalog.KT3016_TESTER, octaveShelf: Boolean = AddedDacs.OCTAVE_SHELF_TESTER): DeviceTarget? = when (a.kind) {
            AddedDac.Kind.WALKPLAY_ECHO -> WalkPlayProfiles.echoA.let { e ->
                val caps = e.caps.copy(name = a.name, vendorId = a.vid, productId = a.pid, bands = a.bands, types = e.caps.types.filterTo(linkedSetOf()) { it in AddedDac.OFFERED_TYPES })
                DeviceTarget(echo = e.copy(id = WalkPlayProfiles.ADDED_ID + a.pid, name = a.name, vendorId = a.vid, productId = a.pid, schemeNo = 11, hardwareVerified = true, usbName = a.name, capsOverride = caps, preampMaxOverride = 0), added = a)
            }
            AddedDac.Kind.WALKPLAY_MAX -> DeviceTarget(walkplay = if (octaveShelf && a.vid == 0x3302 && a.pid == AddedDacs.OCTAVE_PID) DeviceProtocol.SCHEME_18_SHELVES else DeviceProtocol.SCHEME_16, added = a)
            AddedDac.Kind.WALKPLAY_SCHEME15 -> DeviceTarget(walkplay = DeviceProtocol.SCHEME_15, added = a)
            AddedDac.Kind.FIIO_TINY -> DeviceTarget(fiioRecord = AddedDacs.tinyConfig(a), added = a)
            // the rate of the entry is the one it was added with; whether anything settles it for its product is [KtDesignRates.rateFor] (no bands to look at here: the contradiction check stays at the send): none = the target is there, reads, and is read only.
            // A chip whose bands are not at 0x26 is no target at all, never read or written from 0x26 (its text would be bands): the S-Link has the map of its own while [KtMicroCatalog.KT3016_TESTER] (an entry stored earlier is then null)
            AddedDac.Kind.KT_MICRO -> when {
                // A stored Beta entry must not reopen an exact-name probe when its switch is off.
                a.vid == KtMicroCatalog.CM991_VID -> null
                a.vid == KtDesignRates.allegroBal.vid && KtDesignRates.rateFor(a.vid, a.pid, a.name, ktRateTester = ktRateTester)?.hz != a.designRateHz -> null
                !(a.designRateHz == 24000 || a.designRateHz == 48000) -> null
                UnknownTest.ktOtherLayout(a.pid) && !(kt3016Tester && KtMicroCatalog.is3016(a.vid, a.pid)) -> null
                else -> DeviceTarget(ktMicro = KtMicroCatalog.addedModel(a), added = a,
                    addedRateUnresolved = KtDesignRates.rateFor(a.vid, a.pid, a.name, emptyList(), ktRateTester, u3Tester, kt3016Tester) == null)
            }
        }

        /** The target of the device RECORDS only (no added DAC): what [findDevice] asks first. */
        fun findRecord(vendorId: Int, productId: Int, productName: String?): DeviceTarget? =
            if (AddedDacs.recordsIgnored) null else findRecordUnfiltered(vendorId, productId, productName)

        /** The records whatever the review hook says: what must never be reached by the unknown-device path (the FreeDSP Mini) is asked here. */
        fun findRecordUnfiltered(vendorId: Int, productId: Int, productName: String?): DeviceTarget? =
            find(vendorId, productId)
                ?: USB_ROWS.firstOrNull { it.recognition == Recognition.FIND_DEVICE && it.matches(vendorId, productId, productName) }
                    ?.let { row ->
                        val target = if (row in GeneratedDevices.FOSI_AUDIO_DS3_ALT_USB) FOSI_DS3_UAC1 else byRecord.getValue(row.recordId)
                        if (row.writes) target else target.withoutWrites()
                    }
        /** The 1.6 families whose write is proven in every build, which [find] does not know (the DUSK-SP since its phone run of 11.11.2026, run 2026-11-11-moondrop-dusk-09-phone). */
        val FAMILIES = listOf(DAWN_PRO_2, ALLEGRO_MINI, JCALLY_JM12, ECHO_A, MOONDROP_DUSK)
        fun of(protocol: DeviceProtocol) = when (protocol) {
            DeviceProtocol.MICRO -> MICRO
            DeviceProtocol.MAX -> MAX
            DeviceProtocol.TRN -> TRN
            DeviceProtocol.SPACE_2 -> SPACE_2
            DeviceProtocol.EPZ_TP65 -> EPZ_TP65
            DeviceProtocol.EMBER_01 -> AFUL_EMBER_01
            DeviceProtocol.SCHEME_15 -> SCHEME_15
            DeviceProtocol.SCHEME_16 -> SCHEME_16
            DeviceProtocol.SCHEME_18_SHELVES -> SCHEME_18_SHELVES
        }

        /**
         * The USB identities of the records this build has: [GeneratedDevices.USB_IDS], but the Kiwi Ears AD1 Pro's while [KtMicroCatalog.AD1PRO_TESTER] is false, the Moondrop MAY's while
         * [MoondropGen1Catalog.MAY_TESTER_WRITE] is false and the FiiO Air Link's while [FiioAirLink.AIRLINK_TESTER] is false (the record is then nowhere: not recognised, no model, no settings row).
         * [ad1Pro], [may] and [airLink] are those switches (the tests give them).
         */
        internal fun usbRows(ad1Pro: Boolean = KtMicroCatalog.AD1PRO_TESTER, may: Boolean = MoondropGen1Catalog.MAY_TESTER_WRITE, airLink: Boolean = FiioAirLink.AIRLINK_TESTER): List<io.github.chronosauros.contour.core.devices.UsbIdentity> =
            GeneratedDevices.USB_IDS.filter { (it.recordId != GeneratedDevices.KIWI_EARS_AD1_PRO_USB.recordId || ad1Pro) && (it.recordId != GeneratedDevices.MOONDROP_MAY_USB.recordId || may) && (it.recordId != GeneratedDevices.FIIO_AIR_LINK_USB.recordId || airLink) }
        private val USB_ROWS: List<io.github.chronosauros.contour.core.devices.UsbIdentity> = usbRows()

        /** The target of each device record, by record id; the identities themselves are [USB_ROWS], the records' `usb` sections. */
        private val byRecord: Map<String, DeviceTarget> = mapOf(
            GeneratedDevices.CRINEAR_PROTOCOL_MICRO_USB.recordId to MICRO,
            GeneratedDevices.CRINEAR_PROTOCOL_MAX_USB.recordId to MAX,
            GeneratedDevices.TRN_BLACK_PEARL_USB.recordId to TRN,
            GeneratedDevices.FIIO_KA15_USB.recordId to KA15,
            GeneratedDevices.FIIO_K13_R2R_USB.recordId to K13,
            GeneratedDevices.SNOWSKY_MELODY_USB.recordId to MELODY,
            GeneratedDevices.SNOWSKY_TINY_A_USB.recordId to TINY_A,
            GeneratedDevices.FIIO_JA11_USB.recordId to FIIO_JA11,
            GeneratedDevices.SNOWSKY_RETRO_NANO_USB.recordId to RETRO_NANO,
            GeneratedDevices.FIIO_JIEZI_USB.recordId to FIIO_JIEZI,
            GeneratedDevices.MOONDROP_DAWN_PRO_2_USB.recordId to DAWN_PRO_2,
            GeneratedDevices.KIWI_EARS_ALLEGRO_MINI_USB.recordId to ALLEGRO_MINI,
            GeneratedDevices.JCALLY_JM12_USB.recordId to JCALLY_JM12,
            GeneratedDevices.KIWI_EARS_AD1_USB.recordId to KIWI_EARS_AD1,
            GeneratedDevices.MOONDROP_CHU_II_DSP_USB.recordId to MOONDROP_CHU_II_DSP,
            GeneratedDevices.TANCHJIM_SPACE_II_USB.recordId to SPACE_2,
            GeneratedDevices.EPZ_TP65_USB.recordId to EPZ_TP65,
            GeneratedDevices.AFUL_EMBER_01_USB.recordId to AFUL_EMBER_01,
            GeneratedDevices.MOONDROP_ECHO_A_USB.recordId to ECHO_A,
            GeneratedDevices.MOONDROP_DUSK_USB.recordId to MOONDROP_DUSK,
            GeneratedDevices.MOONDROP_FREEDSP_MINI_USB.recordId to FREEDSP_MINI,
            GeneratedDevices.FOSI_AUDIO_DS3_USB.recordId to FOSI_DS3,
            GeneratedDevices.NICEHCK_OCTAVE_USB.recordId to NICEHCK_OCTAVE,
            GeneratedDevices.HI_MAX_USB.recordId to HI_MAX,
            GeneratedDevices.TRUTHEAR_KEYX_USB.recordId to TRUTHEAR_KEYX,
            GeneratedDevices.LETSHUOER_LC01_USB.recordId to LETSHUOER_LC01,
        ).plus(KIWI_EARS_AD1_PRO?.let { mapOf(GeneratedDevices.KIWI_EARS_AD1_PRO_USB.recordId to it) }.orEmpty())
            .plus(FIIO_AIR_LINK?.let { mapOf(GeneratedDevices.FIIO_AIR_LINK_USB.recordId to it) }.orEmpty())
            .plus(if (MoondropGen1Catalog.MAY_TESTER_WRITE) mapOf(GeneratedDevices.MOONDROP_MAY_USB.recordId to MOONDROP_MAY) else emptyMap())
            .also { m -> require(m.keys == USB_ROWS.map { it.recordId }.toSet()) { "a device record has no DeviceTarget (or the other way round)" } }

        /**
         * Strict VID:PID allow-list, the only discovery API of the 1.5 devices: the device records whose `usb.recognisedBy` is "find" (Protocol Micro,
         * Protocol Max, TRN Black Pearl, FiiO KA15, FiiO K13 R2R, SnowSky Melody and Tiny A). Every other identity is unrecognised (NO DAC).
         */
        fun find(vendorId: Int, productId: Int): DeviceTarget? =
            USB_ROWS.firstOrNull { it.recognition == Recognition.FIND && it.vendorId == vendorId && it.productId == productId }
                ?.let { byRecord.getValue(it.recordId) }

        /**
         * [find] and then the three 1.6 families (`usb.recognisedBy` "findDevice"): the Dawn Pro 2 and the Allegro Mini by VID, PID and the exact USB product name
         * (a record's `usb.productName` and `usb.nameAliases`), the Echo-A by VID:PID. A product name that is missing or differs recognises the first two
         * never. The app uses this; [find] keeps the 1.5 list.
         */
        fun findDevice(vendorId: Int, productId: Int, productName: String?): DeviceTarget? =
            findRecord(vendorId, productId, productName)
                // a record beats an added DAC of the same identity: the added ones are asked last
                ?: AddedDacs.find(vendorId, productId, productName)?.let { forAdded(it) }

        /**
         * The id of the device record [target] stands for: a key the app can keep across versions (the last DAC found, for an import with none attached). Null for a
         * target no record names (the pass-filter variants of the tests and the bench).
         */
        fun recordIdOf(target: DeviceTarget): String? = target.ofRecordIdentity.let { t -> byRecord.entries.firstOrNull { it.value == t }?.key }

        /**
         * The page of [target] in the soundblooms.com DAC catalog (https://soundblooms.com/dacs/<slug>, the slug from docs/devices/supported.json through
         * [GeneratedDevices.SOUNDBLOOMS_SLUGS]), or null: an added (TEST) DAC, a record no catalog page names. The bare page address: the app adds only its
         * source marker when it opens it (openSoundblooms in the app), nothing about who opened it.
         */
        fun soundbloomsUrlOf(target: DeviceTarget): String? =
            recordIdOf(target)?.let { GeneratedDevices.SOUNDBLOOMS_SLUGS[it] }?.let { "$SOUNDBLOOMS_DACS$it" }

        /** The DAC catalog of soundblooms.com; a record's page is this plus its slug ([soundbloomsUrlOf]). */
        const val SOUNDBLOOMS_DACS = "https://soundblooms.com/dacs/"

        /** The target of a device record id ([recordIdOf]); null for an id no record has (any longer). */
        fun ofRecord(recordId: String): DeviceTarget? = byRecord[recordId]
    }
}
