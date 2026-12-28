package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.addedTiny
import io.github.chronosauros.contour.family.ktmicro.*

/** Inputs shared by blocking fake-port tests. Bound records and validation come from the session module. */
data class TestDac(
    val case: CatalogCase,
    val added: AddedDac? = null,
    val recordTemplate: Boolean = false,
    val usbWritesOff: Boolean = case.readOnly,
    val addedRateUnresolved: Boolean = false,
    val echo: WalkPlayProfile? = null,
) : EqFitTarget by case.editor {
    val isTest get() = added != null && !recordTemplate
    val fiio = case.fiio?.let { config ->
        if (added != null) config.addedTiny(added.vid, added.pid, added.name, added.bands)
        else config.copy(settings = config.settings.map { row ->
            val editor = case.editor.settings.single { it.id == row.id }
            val stored = case.bound.record.settings.single { it.id == row.id }
            row.copy(section = editor.section, group = editor.group, reconnectsAfterWrite = stored.reconnectsAfterWrite)
        })
    }
    val ktMicro: KtModelSpec? = case.ktMicro?.let { if (added == null) it else AddedKt(added, it) }
    val gen1 = case.gen1
    val moondrop = case.moondrop
    val fosi = case.fosi
    val walkplay = case.model?.takeIf { echo == null }?.let {
        if (case.id == "nicehck-octave" && case.caps.shelfGainScale == 0.5) WalkCase.SCHEME_18_SHELVES
        else WalkCase.valueOf(it.protocol.name)
    }
    val bluetooth get() = if (RetroNanoBluetooth.enabled) fiio?.bluetooth else null
    val fiioTesterWrite get() = fiio?.hardwareVerified == false && !readOnly
    fun isUnderTest(octaveShelf: Boolean = AddedDacs.octaveShelfEnabled) =
        isTest || if (case.id == "nicehck-octave") octaveShelf else case.underTest
    val underTest get() = isUnderTest()
    val readOnly get() = usbWritesOff || addedRateUnresolved || echo?.writeOn == false
    val eqReadOnly get() = readOnly || fosi?.eqWrites == false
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
    val isFamily: Boolean get() = walkplay == null && fiio == null
    val readOnlyIssue: String get() = when {
        usbWritesOff && isTest -> ADDED_UAC2_ONLY_ISSUE.format(caps.name)
        usbWritesOff -> UAC2_ONLY_ISSUE.format(caps.name)
        else -> READ_ONLY_ISSUE.format(caps.name)
    }

    fun withUsbAudio(audioProtocols: List<Int>): TestDac =
        if (isTest && (echo != null || walkplay != null) && !isUac2(audioProtocols)) withoutWrites() else this

    internal val ofRecordIdentity: TestDac get() = when {
        this === RETRO_NANO_BT -> RETRO_NANO
        fosi?.uac1 == true -> FOSI_DS3
        usbWritesOff -> record(case.id)
        else -> this
    }
    private fun withoutWrites(): TestDac = copy(usbWritesOff = true)
    val hasPreamp: Boolean get() = ktMicro == null && gen1 == null
    val preampLabel: String get() = if (moondrop != null) "PRE GAIN" else "PREAMP"

    val supportsAb: Boolean get() = walkplay == WalkCase.MICRO
    val takesVolumeTrim: Boolean get() = walkplay?.takesVolumeTrim == true
    val experimental: Boolean get() = !supportsAb
    val stable: Boolean get() = walkplay != null
    val native: Boolean get() = walkplay == null
    val walkplayProfile: WalkPlayProfile? get() = echo ?: walkplay?.let { WalkPlayProfiles.of(it) }
    val settings: List<DacSetting> get() = (if (added != null) emptyList() else walkplayProfile?.let { WalkPlaySettings.offered(it) } ?: fiio?.settings ?: FamilySettings.of(this))
        .let { rows -> if (usbWritesOff) rows.map { it.copy(writeCommand = null) } else rows }
    val info: List<DacInfo> get() = fiio?.info.orEmpty()
    val settingsPreview: Map<String, Int> get() = case.editor.settingsPreview
    val preampMin: Double get() = maxOf(Preamp.FLOOR_DB, fiio?.preampMinDb ?: walkplay?.preampMin?.toDouble() ?: moondrop?.preGainMinDb ?: fosi?.preampMinDb?.toDouble() ?: echo?.protocol?.preampMin?.toDouble() ?: 0.0)
    val preampMax: Double get() = fiio?.preampMaxDb ?: walkplay?.preampMax?.toDouble() ?: moondrop?.preGainMaxDb ?: fosi?.preampMaxDb?.toDouble() ?: echo?.preampMaxDb?.toDouble() ?: 0.0
    val preampStep: Double get() = if (caps.preampWholeDb) 1.0 else 0.1
    fun heldPreamp(preampDb: Double): Double = if (preampStep == 0.1) preampDb else Preamp.floorTo(preampDb, preampStep)
    private val addedOffered: Set<FilterType> get() = added?.offeredTypes(octaveShelves = walkplay == WalkCase.SCHEME_18_SHELVES).orEmpty()
    override val caps: DeviceCapabilities get() = baseCaps.let { c ->
        added?.let { a -> c.copy(name = a.name, vendorId = a.vid, productId = a.pid, bands = a.bands, types = c.types.filterTo(linkedSetOf()) { it in addedOffered }) } ?: c
    }
    private val baseCaps get() = if (isTest && ktMicro != null) case.caps.copy(
        freqMinHz = ktMicro.minFrequencyHz, freqMaxHz = ktMicro.maxFrequencyHz, qMin = ktMicro.minQ,
        qMax = ktMicro.maxQ, types = ktMicro.nativeTypes, shelfLimits = ktMicro.shelfLimits, shelfForm = ktMicro.shelfForm
    ) else echo?.caps ?: if (walkplay == WalkCase.TRN) walkplay.caps else case.caps
    val destinationSlot: Int? get() = fiio?.userSlots?.minOrNull()
    private val preampRules: WalkCase? get() = walkplay ?: writableEcho?.protocol
    private val writableEcho: WalkPlayProfile? get() = echo?.takeIf { it.writeOn }
    val usesWalkPlayRules: Boolean get() = preampRules != null
    fun shelfOffset(bands: List<Band>): Double = preampRules?.shelfOffset(bands) ?: 0.0
    val emulatesHighShelf: Boolean get() = walkplay == WalkCase.MICRO || writableEcho != null
    override val highShelfStepDb: Double? get() = if (emulatesHighShelf) preampStep else null
    fun preampFits(bands: List<Band>, preampDb: Double): Boolean =
        writableEcho?.let { preampDb.isFinite() && ProtocolMicro.preampFits(bands, preampDb, it.preampMaxDb) }
            ?: preampRules?.preampFits(bands, preampDb) ?: (!hasPreamp || (preampDb.isFinite() && preampDb in preampMin..preampMax))
    fun preampRefusal(bands: List<Band>, preampDb: Double): String? =
        writableEcho?.let { e -> if (preampFits(bands, preampDb)) null else if (preampDb.isFinite()) ProtocolMicro.preampRefusal(bands, preampDb, e.preampMaxDb) else "Preamp $preampDb dB is not a number" }
            ?: preampRules?.preampRefusal(bands, preampDb)
    fun autoRefusal(bands: List<Band>): String? = preampRules?.autoRefusal(bands)
    fun manualForAuto(bands: List<Band>): Double? = preampRules?.manualForAuto(bands)
    fun fitImportedPreamp(bands: List<Band>, preampDb: Double): Double {
        if (!preampDb.isFinite()) return if (preampDb.isNaN()) 0.0 else if (preampDb > 0) preampMax else preampMin
        val down = Preamp.floorTo(preampDb, preampStep)
        return if (preampFits(bands, down) == preampFits(bands, preampDb)) down else preampDb
    }
    override fun shownPreamp(profile: Profile) = writableEcho?.let {
        ProtocolMicro.devicePreamp(profile.bands, profile.preampDb, it.preampMaxDb) - ProtocolMicro.highShelfGainSum(profile.bands)
    } ?: case.editor.shownPreamp(profile)
    override val shelfForm: ShelfForm get() = caps.shelfForm
    fun qRange(type: FilterType): ClosedFloatingPointRange<Double> = caps.qRange(type)

    fun invalidEqHeadline(profile: Profile, reasons: List<String> = issues(profile)) =
        caps.invalidEqHeadline(profile, reasons, ::acceptsQ)
    override fun issues(profile: Profile): List<String> {
        if (readOnly) return listOf(readOnlyIssue)
        if (!isTest && echo == null) return case.editor.issues(profile)
        if (added != null && addedOffered == AddedDac.OFFERED_TYPES) profile.bands.forEachIndexed { i, b -> if (b.enabled && b.type !in caps.types) return listOf("Band ${i + 1}: type unsupported") }
        if (walkplay != null) return ((if (added != null) walkplay.plan(profile.bands, profile.preampDb, caps) else walkplay.plan(profile)) as? DevicePlan.Rejected)?.issues.orEmpty() // an added DAC: the template's limits, its own name
        if (echo != null) return (ProtocolMicro.plan(profile, caps, echo.preampMaxDb) as? DevicePlan.Rejected)?.issues.orEmpty()
        if (ktMicro != null) return KtMicroCodec.issues(ktMicro, profile.copy(preampDb = 0.0))
        return case.editor.issues(profile)
    }

    companion object {
        val MOONDROP_TYPES get() = DAWN_PRO_2.caps.types
        val READ_ONLY_ISSUE: String get() = if (Proven.channel == BuildChannel.PERF) "%s is read only: not verified on hardware, Contour sends nothing to it" else "%s is read only in Contour"
        const val ADDED_UAC2_ONLY_ISSUE = "%s takes an EQ from Contour only in UAC 2.0"

        internal fun isUac2(audioProtocols: List<Int>) = audioProtocols.isNotEmpty() && audioProtocols.all { it == 0x20 }

        const val UAC2_ONLY_ISSUE = "%s takes an EQ only in UAC 2.0: set UAC version to UAC 2.0 in FiiO Control"
        internal fun num(x: Double) = DeviceFit.num(x)
        fun isBandCountReason(issue: String) = DeviceFit.isBandCountReason(issue)
        fun reasonRow(issue: String) = DeviceFit.reasonRow(issue)
        fun blockLabel(issues: List<String>) = DeviceFit.blockLabel(issues)
        private val fixtures = mutableMapOf<CatalogCase, TestDac>()
        private fun fixture(c: CatalogCase): TestDac = fixtures.getOrPut(c) {
            if (c.id == "moondrop-echo-a") return@getOrPut TestDac(c, echo = WalkPlayProfiles.echoA)
            if (c.model?.added != true) return@getOrPut TestDac(c)
            val usb = requireNotNull(c.bound.record.transports.single().usb)
            val kind = when (c.model.protocol.name) {
                "MICRO" -> AddedDac.Kind.WALKPLAY_ECHO
                "SCHEME_15" -> AddedDac.Kind.WALKPLAY_SCHEME15
                else -> AddedDac.Kind.WALKPLAY_MAX
            }
            val a = AddedDac(kind, usb.vid, usb.pid, requireNotNull(usb.productName), c.caps.bands)
            TestDac(c, a, true, echo = if (kind == AddedDac.Kind.WALKPLAY_ECHO) echoFor(a) else null)
        }
        private fun echoFor(a: AddedDac) = WalkPlayProfiles.echoA.let { e ->
                val caps = e.caps.copy(name = a.name, vendorId = a.vid, productId = a.pid, bands = a.bands, types = e.caps.types.filterTo(linkedSetOf()) { it in AddedDac.OFFERED_TYPES })
                e.copy(id = WalkPlayProfiles.ADDED_ID + a.pid, name = a.name, vendorId = a.vid, productId = a.pid, schemeNo = 11, hardwareVerified = true, usbName = a.name, capsOverride = caps, preampMaxOverride = 0)
        }
        private fun record(id: String, route: String = "usb-hid") = fixture(CatalogCase.get(id, routeId = route))
        val AFUL_EMBER_01 get() = record("aful-ember-01")
        val MAX get() = record("crinear-protocol-max")
        val MICRO get() = record("crinear-protocol-micro")
        val EPZ_TP65 get() = record("epz-tp65")
        val FIIO_AIR_LINK get() = ofRecord("fiio-air-link")
        val FIIO_JA11 get() = record("fiio-ja11")
        val FIIO_JIEZI get() = record("fiio-jiezi")
        val K13 get() = record("fiio-k13-r2r")
        val KA15 get() = record("fiio-ka15")
        val FOSI_DS3 get() = record("fosi-audio-ds3")
        val HI_MAX get() = record("hi-max")
        val JCALLY_JM12 get() = record("jcally-jm12")
        val KIWI_EARS_AD1 get() = record("kiwi-ears-ad1")
        val KIWI_EARS_AD1_PRO get() = record("kiwi-ears-ad1-pro")
        val ALLEGRO_MINI get() = record("kiwi-ears-allegro-mini")
        val LETSHUOER_LC01 get() = record("letshuoer-lc01")
        val MOONDROP_CHU_II_DSP get() = record("moondrop-chu-ii-dsp")
        val DAWN_PRO_2 get() = record("moondrop-dawn-pro-2")
        val MOONDROP_DUSK get() = record("moondrop-dusk")
        val ECHO_A get() = record("moondrop-echo-a")
        val FREEDSP_MINI get() = record("moondrop-freedsp-mini")
        val MOONDROP_MAY get() = record("moondrop-may")
        val NICEHCK_OCTAVE get() = record("nicehck-octave")
        val MELODY get() = record("snowsky-melody")
        val RETRO_NANO get() = record("snowsky-retro-nano")
        val TINY_A get() = record("snowsky-tiny-a")
        val SPACE_2 get() = record("tanchjim-space-ii")
        val TRN get() = record("trn-black-pearl")
        val TRUTHEAR_KEYX get() = record("truthear-keyx")
        val RETRO_NANO_BT get() = record("snowsky-retro-nano", "bt-rfcomm")
        val FOSI_DS3_UAC1 get() = record("fosi-audio-ds3", "usb-hid-uac1")
        fun forEcho(profile: WalkPlayProfile) = ECHO_A.copy(echo = profile)
        fun of(protocol: WalkCase) = fixture(protocol.case)
        fun ofRecord(recordId: String) = editorsFor().find(recordId)?.let { record(recordId) }
        fun recordIdOf(target: TestDac) = target.case.id.takeUnless { target.isTest || editorsFor().find(it) == null }
        val FAMILIES get() = listOf(DAWN_PRO_2, ALLEGRO_MINI, JCALLY_JM12, ECHO_A, MOONDROP_DUSK)
        fun find(vendorId: Int, productId: Int) =
            findRecordUnfiltered(vendorId, productId, null)?.takeIf { it.walkplay != null || it.fiio != null }
        fun findRecord(vendorId: Int, productId: Int, productName: String?): TestDac? =
            if (AddedDacs.recordsIgnored) null else findRecordUnfiltered(vendorId, productId, productName)

        fun findRecordUnfiltered(vendorId: Int, productId: Int, productName: String?): TestDac? =
            CatalogCase.resolve(vendorId, productId, productName)?.let {
                val primary = record(it.id, it.routeId)
                if (it.readOnly) primary.copy(usbWritesOff = true) else primary
            }
        fun findDevice(vendorId: Int, productId: Int, productName: String?): TestDac? =
            findRecord(vendorId, productId, productName)
                ?: AddedDacs.find(vendorId, productId, productName)?.let { forAdded(it) }
        internal fun forRecordTemplate(kind: AddedDac.Kind, usb: UsbCase, bands: Int, octaveShelf: Boolean = AddedDacs.octaveShelfEnabled): TestDac =
            fixture(CatalogCase.get(usb.recordId, if (octaveShelf) ReleaseChannel.BETA else ReleaseChannel.RELEASE)).also {
                require(it.added?.kind == kind && it.caps.bands == bands)
            }
        fun usbRows(ad1Pro: Boolean = true, may: Boolean = true, airLink: Boolean = true) = usbCases.filter {
            when (it.recordId) {
                "kiwi-ears-ad1-pro" -> ad1Pro
                "moondrop-may" -> may
                "fiio-air-link" -> airLink
                else -> it.visible(Proven.releaseChannel)
            }
        }
        fun forAdded(a: AddedDac, ktRateTester: Boolean = KtDesignRates.ktRateEnabled, u3Tester: Boolean = KtDesignRates.u3Enabled, kt3016Tester: Boolean = UnknownProbe.kt3016Enabled, octaveShelf: Boolean = AddedDacs.octaveShelfEnabled): TestDac? = when (a.kind) {
            AddedDac.Kind.WALKPLAY_ECHO -> TestDac(ECHO_A.case, a, echo = echoFor(a))
            AddedDac.Kind.WALKPLAY_MAX -> TestDac(if (octaveShelf && a.vid == 0x3302 && a.pid == AddedDacs.OCTAVE_PID)
                WalkCase.SCHEME_18_SHELVES.case else WalkCase.SCHEME_16.case, a)
            AddedDac.Kind.WALKPLAY_SCHEME15 -> TestDac(WalkCase.SCHEME_15.case, a)
            AddedDac.Kind.FIIO_TINY -> TestDac(TINY_A.case, a)
            AddedDac.Kind.CAYIN_RU3 -> null // its own session, see CayinRu3Test
            AddedDac.Kind.KT_MICRO -> when {
                a.vid == UnknownProbe.CM991_VID -> null
                a.vid == KtDesignRates.allegroBal.vid && KtDesignRates.rateFor(a.vid, a.pid, a.name, ktRateTester = ktRateTester)?.hz != a.designRateHz -> null
                !(a.designRateHz == 24000 || a.designRateHz == 48000) -> null
                UnknownProbe.isPj3(a.vid, a.pid) -> if (a.bands != Discovery.bands("jcally-pj3") ||
                    !UnknownProbe.pj3Matches(a.vid, a.pid, a.name)) null
                    else TestDac(ALLEGRO_MINI.case, a, addedRateUnresolved = !ktRateTester)
                UnknownTest.ktOtherLayout(a.pid) && !(kt3016Tester && UnknownProbe.is3016(a.vid, a.pid)) -> null
                else -> TestDac(ALLEGRO_MINI.case, a,
                    addedRateUnresolved = KtDesignRates.rateFor(a.vid, a.pid, a.name, emptyList(), ktRateTester, u3Tester, kt3016Tester) == null)
            }
        }
    }
}

private data class AddedKt(val a: AddedDac, val template: KtModelSpec) : KtModelSpec by template {
    override val readOnlyIssue get() = TestDac.READ_ONLY_ISSUE.format(a.name)
    override val name = a.name
    override val productName = a.name
    override val registers = when {
        UnknownProbe.is3016(a.vid, a.pid) -> KtRegisterMap.kt3016
        UnknownProbe.isPj3(a.vid, a.pid) -> KtRegisterMap.kt0231h
        else -> KtRegisterMap.standard
    }
    override val bandCount = registers.bands.size
    override val isKt0231h = registers == KtRegisterMap.kt0231h
    override val added = true
    override val qualified = true
    override val resetOffered = false
    override val sendTurnsEqOn = true
    override val eqSwitchLooseVerify = true
    override val eqEnableStatusBytes = true
    override val digitalGainAsFound = true
    override val globalGainUserSteps: IntRange? = null
    override val type8ReadEnabled get() = UnknownProbe.ktType8ReadEnabled
    override val nativeTypes = AddedDac.OFFERED_TYPES
    override val designRateHz = requireNotNull(a.designRateHz).toDouble()
    override val minFrequencyHz = 20 * assumedStreamHz / designRateHz
    override val maxFrequencyHz = 20000.0
    override val minQ = 0.2
    override val maxQ = 10.0
    override val shelfForm = ShelfForm.Q
    override val hasShelfLimits = true
    override fun gainRange(type: FilterType) = if (type.isShelf) -6.0..6.0 else -12.0..12.0
    override fun qRange(type: FilterType) = if (type.isShelf) 0.7..1.0 else minQ..maxQ
    override fun registerFrequency(intendedHz: Double) = intendedHz * designRateHz / assumedStreamHz
    override fun intendedFrequency(register: Int) = register * assumedStreamHz / designRateHz
}
