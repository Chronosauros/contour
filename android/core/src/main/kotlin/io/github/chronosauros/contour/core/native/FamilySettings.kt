package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.DeviceTarget
import io.github.chronosauros.contour.core.devices.PendingRecords
import kotlin.math.roundToInt

/**
 * The DAC Settings page rows of the Contour 1.6 families, in the page's own [DacSetting] language. Kept apart from [DacSettings] (the FiiO and
 * WalkPlay lists); [DeviceTarget.settings] asks here for a target that has neither.
 *
 * The Dawn Pro 2 rows are reads. Its Pre Gain has a write path ([MoondropSession.writeGain], 0.1 dB, values in tenths of a dB here) and keeps [DacSetting.writeVerified] false until a unit
 * has proven the frame: enabling it later is that one flag. Its Global Gain is read only in every build (the unit ignores the write). The Allegro Mini's EQ switch (register 0x24) and its Global Gain
 * (register 0x3B, steps 1-15) have write paths ([KtMicroSession.writeSwitch] and [KtMicroSession.writeGlobalGain]); each counts as done only after the DAC is back on the bus and a read agrees.
 * Both passed the PC bench and the phone (EQ switch OFF/ON and Global Gain 1/15/13, each VERIFIED after the re-enumeration, and persistence over a replug: Pixel run 2026-10-24-kiwi-ears-allegro-mini-04-phone), so [DacSetting.writeVerified] is true. The readers are not
 * [SettingRead.FiiO]-style frames: the controller fills the rows from the read state ([FamilyState.readings]); the [SettingRead] is only the
 * page's "this row has a reader" mark.
 */
object FamilySettings {
    const val EQ_INDEX = "eq-index"
    const val GLOBAL_GAIN = "global-gain"
    const val PRE_GAIN = "pre-gain"
    const val EQ_SWITCH = "eq-switch"
    /** The active preset of a Moondrop gen-1 cable (DUSK-SP, MAY): option 0 is the Custom EQ Contour writes, 1-5 are the firmware presets. */
    const val PRESET = "preset"
    /** DS3 DAC page rows. The EQ switch uses [EQ_SWITCH]. */
    const val FILTER = "filter"
    const val LIGHT = "light"
    const val GAIN = "gain"
    const val VOLUME = "volume"
    const val UPSAMPLING = "upsampling"
    const val USB_MODE = "usb-mode"
    const val GAME = "game"
    const val LED_COLOUR = "led-colour"
    const val SAMPLE_FORMAT = "sample-format"

    /** The page's mark for a row whose value comes from the family read; [command] is the register the value lives in. */
    private fun mark(command: Int) = SettingRead.WalkPlayGet(command) { null }

    private val dawn = listOf(
        // The active EQ index (register 0x0F). Read on the owner's unit 21.10.2026: 9. The range is provisional: only the index the DAC reports is shown.
        DacSetting(EQ_INDEX, "EQ INDEX", SettingKind.LEVEL, EvidenceRank.HW, min = PendingRecords.DAWN_EQ_INDEX_RANGE.first, max = PendingRecords.DAWN_EQ_INDEX_RANGE.last, group = 0, read = mark(MoondropCodec.CMD_EQ_ACTIVE)),
        // Register 0x03, the manufacturer's GLOBAL GAIN (the DAC offset); the range is MoondropCatalog's, the value is in tenths of a dB (0.1 dB step).
        // Read only in every build, like the TRN microphone ([WalkPlaySettings]): the unit ignores `01 03 02 lo hi` (PC T14, runs/2026-10-21-moondrop-dawn-pro-2-02, RUN-DP3; the phone only read it,
        // RUN-DPP1), so no row writes it. No [DacSetting.writeCommand]. The EQ write still sends the register with the value read just before, as MOONDROP Hub's Write Cfg does
        // ([MoondropCodec.writeSteps]), which changes nothing on the unit; the bench's `setting-plan global-gain` stays a bench tool ([MoondropSession.writeGain]).
        DacSetting(GLOBAL_GAIN, "GLOBAL GAIN", SettingKind.LEVEL, EvidenceRank.HW, min = (MoondropCatalog.dawnPro2.globalGainMinDb * 10).roundToInt(),
            max = (MoondropCatalog.dawnPro2.globalGainMaxDb * 10).roundToInt(), unit = "dB", group = 0,
            read = mark(MoondropCodec.CMD_GLOBAL_GAIN), writeCommand = null, writeVerified = false, scale = 10),
        // Register 0x23, the manufacturer's PRE-GAIN (the preamp), MoondropCatalog's range in 0.1 dB, from Contour's floor (Preamp.FLOOR_DB, -30 dB) instead of the register's -128.
        // The read layout and the write are from the vendor tool, not yet proven on the unit.
        DacSetting(PRE_GAIN, "PRE GAIN", SettingKind.LEVEL, EvidenceRank.VB, min = (maxOf(MoondropCatalog.dawnPro2.preGainMinDb, io.github.chronosauros.contour.core.Preamp.FLOOR_DB) * 10).roundToInt(),
            max = (MoondropCatalog.dawnPro2.preGainMaxDb * 10).roundToInt(), unit = "dB", group = 0,
            read = mark(MoondropCodec.CMD_PRE_GAIN), writeCommand = MoondropCodec.CMD_PRE_GAIN, writeVerified = false, scale = 10),
    )

    /**
     * The FreeDSP Mini's rows (read only on the page: Contour writes its bands and the pre-gain to Custom EQ from a send, never the slot, and the page has no control for either row): the active EQ slot from the band replies, and the PRE GAIN register 0x23 when it answered. No GLOBAL GAIN row (register 0x03 is not
     * asked). Neither row has a write command, so the page shows a value with no control ([DacSetting.readOnly]). The PRE GAIN bounds are the record's `preamp.db`, what Contour writes (-30 to 0 dB); the maker's web tool gives the register -128 to 0 dB.
     */
    private val freedspMini = listOf(
        DacSetting(EQ_INDEX, "EQ INDEX", SettingKind.LEVEL, EvidenceRank.VB, min = PendingRecords.DAWN_EQ_INDEX_RANGE.first, max = PendingRecords.DAWN_EQ_INDEX_RANGE.last, group = 0,
            read = mark(FreeDspMiniCodec.CMD_BAND), valueText = ::freedspSlotText),
        DacSetting(PRE_GAIN, "PRE GAIN", SettingKind.LEVEL, EvidenceRank.VB, min = (MoondropCatalog.freedspMini.preGainMinDb * 10).roundToInt(),
            max = (MoondropCatalog.freedspMini.preGainMaxDb * 10).roundToInt(), unit = "dB", group = 0,
            read = mark(FreeDspMiniCodec.CMD_PRE_GAIN), writeCommand = null, writeVerified = false, scale = 10),
    )

    /**
     * The EQ switch row of a KT model, register 0x24. writeVerified here means: a write is accepted by the page and then proven by a read after the DAC re-enumerates
     * (KtMicroSession.writeSwitch). Allegro Mini: PC bench passed; the first phone run (runs/2026-10-22-kiwi-ears-allegro-mini-01-phone) could not open the 10-byte HID report, fixed in 289fbfb, and the phone then
     * switched EQ OFF and ON with a VERIFIED read-back each time (Pixel run 2026-10-24-kiwi-ears-allegro-mini-04-phone): on in every build. The JM12's register was only READ on the unit (10.11.2026): its
     * write is for a review build until the bench and the phone have proven it.
     */
    private fun ktSwitch(writeVerified: Boolean, register: Int = KtMicroCodec.EQ_ENABLE_REGISTER) = DacSetting(EQ_SWITCH, "EQ", SettingKind.TOGGLE, EvidenceRank.HW, options = listOf("OFF", "ON"), group = 0,
        read = mark(register), writeCommand = register, writeVerified = writeVerified)

    /** The Global Gain row of a KT model: the model's steps; [writeVerified] as for the EQ switch (the Allegro Mini's passed on the unit; the JM12's was only measured in RAM). */
    private fun ktGlobalGain(model: KtMicroCatalog.Model, writeVerified: Boolean) = ktGlobalGainRow(requireNotNull(model.globalGainUserSteps), writeVerified)

    /** A KT model without Global Gain: the EQ switch alone (no model today; the generator allows it). */
    private val ktSwitchOnly = listOf(ktSwitch(writeVerified = false))

    private val allegro = listOf(
        ktSwitch(writeVerified = true),
        // Register 0x3B, the vendor tool's GLOBAL GAIN (analog DAC gain): the record's steps (13 = 0 dB per the vendor tool); the page shows the step as its dB (1-15 = -18.0..+3.0 dB in 1.5 dB steps), the value and the write stay the step. The write (KtMicroSession.writeGlobalGain,
        // step 0 never) passed the PC bench: runs/2026-10-21-kiwi-ears-allegro-mini-02 T14, 13 -> 12 -> 13, each written, saved and read back after the DAC re-enumerated. Like the EQ switch,
        // the phone then wrote steps 1, 15 and 13 with a VERIFIED read-back each (Pixel run 2026-10-24-kiwi-ears-allegro-mini-04-phone), so writeVerified is true.
        ktGlobalGain(KtMicroCatalog.models.first(), writeVerified = true),
    )

    /**
     * The JCally JM12: the same two rows, writes on (the phone run 2026-11-10-jcally-jm12-11-phone verified the EQ switch OFF and ON). The EQ switch was written and verified in every bench run (runs 2026-11-10-jcally-jm12-02 and -03, the EQ played in the acoustic runs); register 0x3B took
     * [step, 0, 0, 0] for steps 1-15 and the level followed it by about 1.5 dB per step (run -06), and the Global Gain with SAVE passed 9 -> 8 -> 9 on the Mac (run -10, T14). The unit ships at step 9.
     */
    private val jm12 = listOf(ktSwitch(writeVerified = true), ktGlobalGain(KtMicroCatalog.jm12Models.first(), writeVerified = true))

    /** The Kiwi Ears AD1: the JM12's two rows, both writes on. The Global Gain was written 13 -> 12 -> 13, saved, read back after the reconnect and restored on the unit (run 2026-11-13-kiwi-ears-ad1-01-mac T14); the EQ switch OFF was written from the DAC page on a phone and read back VERIFIED (phone check 13.11.2026). */
    private val ad1 = listOf(ktSwitch(writeVerified = true), ktGlobalGain(KtMicroCatalog.ad1Models.first(), writeVerified = true))

    /** The Moondrop CHU II DSP: the same two rows, both writes off. Global Gain 13 -> 12 -> 13 was written and read back on the Mac (run 2026-11-20-moondrop-chu-ii-dsp-02-mac T14) and, with the EQ switch ON -> OFF -> ON, from a phone's DAC page (20.11.2026), but neither effect on the sound is measured. */
    private val chu2 = listOf(ktSwitch(writeVerified = false), ktGlobalGain(KtMicroCatalog.chu2Models.first(), writeVerified = false))

    /**
     * The Kiwi Ears AD1 Pro: the same two rows, both writes as the model's EQ write is ([KtMicroCatalog.Model.writesInRelease]: open in every build while [KtMicroCatalog.AD1PRO_TESTER], as the MAY's preset row is). The Global Gain row is the family's (register 0x3B, steps 1-15, 13 = 0 dB), which the AD1 and
     * the CHU II DSP took on a unit, not an AD1 Pro; neither row was written on one. Empty while the record is not in this build.
     */
    private val ad1Pro = KtMicroCatalog.ad1ProModels.firstOrNull()?.let { m -> listOf(ktSwitch(writeVerified = m.writesInRelease), ktGlobalGain(m, writeVerified = m.writesInRelease)) }.orEmpty()

    /**
     * The preset row of a Moondrop gen-1 cable: the Custom EQ and the firmware presets of the record (`slots.labels`), when the record offers the stock picker (`slots.stockPicker`). Choosing one selects it
     * (`5a 00 [5a, idx]`, the commit `dc 00 [ff]`) and reads the index back ([MoondropGen1Session.selectPreset]); a send always goes to the Custom EQ and leaves the cable on it. The row's write is
     * for a review build until a unit has taken it (`driver.hardwareVerified` of the record opens it everywhere, [MoondropGen1Catalog.MAY_TESTER_WRITE] the MAY's for its testers).
     */
    private fun gen1(model: MoondropGen1Catalog.Model): List<DacSetting> =
        if (!model.stockPicker) emptyList() else listOf(DacSetting(PRESET, "PRESET", SettingKind.CHOICE, EvidenceRank.OS,
            options = model.presetLabels.toSortedMap().values.map { it.uppercase(java.util.Locale.ROOT) }, group = 0, inlineChoice = model.stockPickerInline,
            read = mark(MoondropGen1Codec.CMD_PRESET), writeCommand = MoondropGen1Codec.CMD_PRESET, writeVerified = model.writesInRelease))

    private val gen1Rows = MoondropGen1Catalog.models.associateWith(::gen1)

    // Held DS3 rows have no write command even in perf, where Proven.on would otherwise enable them.
    private val fosiFilterNames = listOf("MINIMUM PHASE", "LINEAR PHASE APODIZING FAST ROLL-OFF", "LINEAR PHASE FAST ROLL-OFF", "LINEAR PHASE FAST ROLL-OFF LOW RIPPLE", "LINEAR PHASE SLOW ROLL-OFF",
        "MINIMUM PHASE FAST ROLL-OFF", "MINIMUM PHASE SLOW ROLL-OFF", "MINIMUM PHASE FAST ROLL-OFF LOW DISPERSION")
    private val fosiFilterShort = listOf("MIN", "LIN APOD", "LIN FAST", "LIN FAST LR", "LIN SLOW", "MIN FAST", "MIN SLOW", "MIN FAST LD")
    private fun fosiRows(model: FosiCatalog.Model): List<DacSetting> =
        listOf(
            DacSetting(EQ_SWITCH, "EQ", SettingKind.TOGGLE, EvidenceRank.VB, options = listOf("OFF", "ON"), group = 0, read = mark(FosiCodec.CMD_SWITCH_READ), writeCommand = FosiCodec.CMD_SWITCH_WRITE),
            DacSetting(FILTER, "FILTER", SettingKind.CHOICE, EvidenceRank.VB, options = fosiFilterNames, shortOptions = fosiFilterShort, group = 1, read = mark(FosiCodec.CMD_FILTER_READ), writeCommand = FosiCodec.CMD_FILTER_WRITE),
            DacSetting(LIGHT, "LIGHT", SettingKind.TOGGLE, EvidenceRank.VB, options = listOf("OFF", "ON"), group = 1, read = mark(FosiCodec.CMD_LED_READ), writeCommand = FosiCodec.CMD_LED_WRITE),
            DacSetting(GAIN, "GAIN", SettingKind.CHOICE, EvidenceRank.VB, options = listOf("LOW", "HIGH"), group = 2, read = mark(FosiCodec.CMD_GAIN), writeCommand = FosiCodec.CMD_GAIN_WRITE),
            DacSetting(VOLUME, "VOLUME", SettingKind.LEVEL, EvidenceRank.VB, min = 0, max = FosiCodec.VOLUME_MAX, group = 2, read = mark(FosiCodec.CMD_VOLUME), writeCommand = FosiCodec.CMD_VOLUME_WRITE),
            DacSetting(UPSAMPLING, "UPSAMPLING", SettingKind.TOGGLE, EvidenceRank.VB, options = listOf("OFF", "ON"), group = 2,
                read = mark(FosiCodec.CMD_UPSAMPLING), writeCommand = FosiCodec.CMD_UPSAMPLING_WRITE),
            DacSetting(USB_MODE, "USB MODE", SettingKind.CHOICE, EvidenceRank.VB, options = listOf("UAC 2.0", "UAC 1.0"), group = 2,
                read = mark(FosiCodec.CMD_USB_MODE), writeCommand = FosiCodec.CMD_USB_MODE_WRITE, reconnectsAfterWrite = true),
            DacSetting(GAME, "GAME EFFECT", SettingKind.CHOICE, EvidenceRank.VB, options = listOf("NONE", "FPS", "VIRTUAL 7.1"), group = 2,
                read = mark(FosiCodec.CMD_GAME), writeCommand = FosiCodec.CMD_GAME_WRITE, reconnectsAfterWrite = true),
            DacSetting(LED_COLOUR, "LED COLOUR", SettingKind.LEVEL, EvidenceRank.VB, max = 0xffffff, group = 3,
                read = mark(FosiCodec.CMD_LED_COLOUR), valueText = { "#%06X".format(it) }),
            DacSetting(SAMPLE_FORMAT, "SAMPLE FORMAT", SettingKind.LEVEL, EvidenceRank.VB, max = 768000, unit = "Hz", group = 3,
                read = mark(FosiCodec.CMD_FORMAT)),
        ).map { row ->
            if (row.writeCommand != null && model.allowsSetting(row.id)) row.copy(writeVerified = model.writesInRelease)
            else row.copy(writeCommand = null)
        }

    private val fosi = fosiRows(FosiCatalog.ds3)
    private val fosiUac1 = fosiRows(FosiCatalog.ds3Uac1)

    fun of(target: DeviceTarget): List<DacSetting> = when {
        target.moondrop != null -> if (target.moondrop.freedspMini) freedspMini else dawn
        target.gen1 != null -> gen1Rows.getValue(target.gen1)
        target.fosi != null -> if (target.fosi.uac1) fosiUac1 else fosi
        target.ktMicro != null -> when {
            // the EQ switch of the model's own map: 0x24, or 0x34 of the S-Link ([KtMicroCatalog.kt3016Map]) and the PJ3 ([KtMicroCatalog.kt1132Map]); the row of a unit nobody has verified stays off in a release
            target.ktMicro.globalGainUserSteps == null -> if (target.ktMicro.registers.enableRegister == KtMicroCodec.EQ_ENABLE_REGISTER) ktSwitchOnly else listOf(ktSwitch(writeVerified = false, register = target.ktMicro.registers.enableRegister))
            target.ktMicro in KtMicroCatalog.jm12Models -> jm12
            target.ktMicro in KtMicroCatalog.ad1Models -> ad1
            target.ktMicro in KtMicroCatalog.chu2Models -> chu2
            target.ktMicro in KtMicroCatalog.ad1ProModels -> ad1Pro
            else -> allegro
        }
        else -> emptyList()
    }
}

private fun ktGlobalGainRow(steps: IntRange, writeVerified: Boolean) =
    DacSetting(FamilySettings.GLOBAL_GAIN, "GLOBAL GAIN", SettingKind.LEVEL, EvidenceRank.VB, min = steps.first, max = steps.last, unit = "dB", group = 1,
        read = SettingRead.WalkPlayGet(KtMicroCodec.GLOBAL_GAIN_REGISTER) { null }, writeCommand = KtMicroCodec.GLOBAL_GAIN_REGISTER, writeVerified = writeVerified, valueText = ::globalGainText)

/** The KT Micro Global Gain step as its dB, the way the other dB rows read: `-18.0`, `0.0`, `+3.0` (the unit is the row's); a value outside the steps stays the number. */
internal fun globalGainText(step: Int): String {
    if (step !in KtMicroCodec.GLOBAL_GAIN_STEP_MIN..KtMicroCodec.GLOBAL_GAIN_STEP_MAX) return step.toString()
    val db = KtMicroCodec.globalGainDb(step)
    return if (db > 0) String.format(java.util.Locale.ROOT, "+%.1f", db) else String.format(java.util.Locale.ROOT, "%.1f", db + 0.0)
}

/** How the page words the FreeDSP Mini's active EQ slot: the number and, for the slots FreeDSP-Studio names (0-4 and 7), the name ("7 Custom EQ"); any other number stays the number. Display only. */
internal fun freedspSlotText(slot: Int): String = FreeDspMiniCodec.slotName(slot)?.let { "$slot $it" } ?: slot.toString()
