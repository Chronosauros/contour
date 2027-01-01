package io.github.chronosauros.contour.family.walkplay

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayVariant.*
import kotlin.math.sqrt
import kotlinx.serialization.json.JsonPrimitive

class WalkPlayBoundDevice internal constructor(
    override val record: DeviceRecord,
    val model: WalkPlayModelSpec,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
    override val requiresTesterWatch: Boolean = false,
) : BoundDevice {
    // The KEYX was measured to lose band frames and plays every type from its registers: its B flattens a pass filter too.
    override val abFlattensPass get() = model.protocol == WalkPlayVariant.KEYX

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): WalkPlayBoundDevice {
        val usb = requireNotNull(record.transports.single().usb)
        require(vid == usb.vid && pid == usb.pid)
        require(!usb.matchByName || productName != null &&
            (productName == usb.productName || productName in usb.nameAliases))
        return WalkPlayBoundDevice(record, model, unit.copy(serial = serial), requiresTesterWatch)
    }
}

internal const val TP35_PRO = "epz-tp35-pro"

/** Per-record dialects. A lookup by scheme alone must never grant commands. */
private class Identity(
    val key: String, val product: String, val pid: Int, val usbName: String?, val byName: Boolean,
    val variant: WalkPlayVariant, val scheme: Int, val user: Int = 0, val template: Boolean = false,
)

private fun identity(id: String) = when (id) {
    "crinear-protocol-micro" -> Identity("micro", "CrinEar Protocol Micro", 0xc20f, null, false, MICRO, 11)
    "moondrop-echo-a" -> Identity("echo-a", "Moondrop Echo-A", 0x12c5, "ECHO-A", false, MICRO, 11)
    "crinear-protocol-max" -> Identity("max", "CrinEar Protocol Max", 0x43cc, "Protocol Max", false, MAX, 16)
    "trn-black-pearl" -> Identity("trn", "TRN Black Pearl", 0x43e8, "TE-C", false, TRN, 16)
    "tanchjim-space-ii" -> Identity("space-2", "TANCHJIM SPACE II", 0x4381, "TANCHJIM-SPACE II", true, SPACE_2, 16)
    "epz-tp65" -> Identity("tp65", "EPZ TP65", 0x4325, "TP65", true, EPZ_TP65, 16)
    "aful-ember-01" -> Identity("ember-01", "AFUL EMBER-01", 0x44d9, "AFUL EMBER-01", true, EMBER_01, 18)
    "hi-max" -> Identity(id, "TTGK Technology Hi-MAX", 0x12ca, "Hi-MAX", true, MICRO, 11, template = true)
    "letshuoer-lc01" -> Identity(id, "LETSHUOER LC01", 0x43ef, "LC01", true, SCHEME_16, 16, 101, true)
    "nicehck-octave" -> Identity(id, "NiceHCK Octave", 0x39c3, "Octave", true, OCTAVE, 18)
    "truthear-keyx" -> Identity("keyx", "Truthear KEYX", 0x4362, "Truthear KEYX", true, KEYX, 15, 23)
    else -> null
}

internal fun bindWalkPlay(record: DeviceRecord): WalkPlayBoundDevice = with(record) {
    require(family == FamilyId.WALKPLAY && RecordV2Validator.validate(this).isValid)
    if (id == TP35_PRO) {
        val route = transports.single()
        require(stage == Stage.STABLE && route.stage == stage)
        require(route.usb == UsbIdSpec(0x3302, 0x43e6, "TP35 Pro", matchByName = true, readOnly = route.readOnly))
        require(name == "EPZ TP35 Pro" && driver["schemeNo"] == JsonPrimitive(16))
        require(driver["importMode"] == JsonPrimitive("strict") && peq.stored.bands.value == 10)
        require(slots.user == setOf(0) && ab.ramWrite == RamWriteStatus.UNKNOWN)
        require(persistence.writeMode == WriteMode.EXPLICIT_SAVE && timing == TimingSpec(20, 200, 0))
        require(peq.stored.preamp?.value == RangeBounds(-30.0, 0.0, 1.0))
        require(driver["writeSequence"] == JsonPrimitive(TP35_PRO))
        require(peq.stored.freqHz.value == RangeBounds(20.0, 20000.0))
        require(peq.stored.gainDb.value == RangeBounds(-12.0, 12.0) && peq.stored.q.value == RangeBounds(0.1, 10.0))
        require(peq.stored.types.value == setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF,
            FilterType.LOW_PASS, FilterType.HIGH_PASS))
        val rows = WalkPlaySettingsCodec.rows(id)
        require(rows.all { it.writeCommand != null && it.writeVerified } && settings.map { it.id } == rows.map { it.id })
        require(settings.all { it.storedWritable.value && it.storedWritable.origin == LimitOrigin.READBACK })
        require(peq.acoustic.ownCut?.value == OwnCutSpec(5, 1.0) && peq.acoustic.preampInFront?.value == 0.0)
        require(peq.acoustic.dspExecution.value == DspExecution.REGISTERS && peq.acoustic.curveRateHz?.value == 48000.0)
        require(peq.wireEncoding.shelfGainScale?.value == 0.5 && peq.wireEncoding.preampRegisterMax?.value == 0)
        require(peq.wireEncoding.preampScale?.value == 1.0 && peq.wireEncoding.preampScale?.origin == LimitOrigin.MEASURED)
        return bindScheme()
    }
    val part = identity(id) ?: return bindTemplate()
    val v = part.variant
    val route = requireNotNull(transports.singleOrNull())
    val usb = requireNotNull(route.usb)
    require(name == part.product && variant == null && route.kind == TransportKind.USB_HID && route.altIds.isEmpty())
    require(usb.copy(readOnly = false) == UsbIdSpec(0x3302, part.pid, part.usbName, matchByName = part.byName))
    require(slots.user == setOf(part.user) && slots.stock.isEmpty() && slots.bypass.isEmpty())
    val ram = ab.mode == AbMode.RAM
    val echo = part.key == "echo-a"
    val auto = v in setOf(EPZ_TP65, SPACE_2, EMBER_01)
    require(persistence.writeMode == if (auto) WriteMode.AUTO_COMMIT else WriteMode.EXPLICIT_SAVE)
    // A/B is the record's word: proven RAM writes and whether they need the latch. A DAC that stores a band frame by itself (auto) has none.
    require(ab.mode in setOf(AbMode.RAM, AbMode.NONE) && !(ram && auto))
    require(ab.ramWrite in when {
        ram -> setOf(RamWriteStatus.PROVEN)
        auto -> setOf(RamWriteStatus.DISPROVEN)
        else -> setOf(RamWriteStatus.UNKNOWN, RamWriteStatus.DISPROVEN)
    })
    require(timing == TimingSpec(when (v) { TRN -> 25; OCTAVE -> 30; else -> 20 }, if (v == EPZ_TP65 || v == OCTAVE) 250 else 200, 0))
    val unknown = JsonPrimitive("unknown")
    require(driver["reportId"] == JsonPrimitive(75) && driver["schemeNo"] == JsonPrimitive(part.scheme))
    require(driver["bandLen"] == if (echo) unknown else JsonPrimitive(if (v == TRN || v == OCTAVE) 33 else 24))
    require(driver["designRateHz"] == if (echo) unknown else JsonPrimitive(96000))
    require(driver["ab"] == if (echo && !ram) unknown else JsonPrimitive(ram))
    require(driver["strictParse"] == if (echo) unknown else JsonPrimitive(v != MICRO))
    require(driver["importMode"] == if (echo) unknown else JsonPrimitive(when (v) {
        MICRO -> "micro"
        TRN -> "trn"
        else -> "strict"
    }))
    require(driver["writeSequence"] == JsonPrimitive(when {
        echo -> "unknown"
        v == TRN -> "trn"
        v == KEYX -> "keyx"
        v == OCTAVE -> "octave"
        part.template || v == EMBER_01 || v == MAX || v == SPACE_2 -> "devicepeq-v022"
        else -> "devicepeq"
    }))
    val rows = WalkPlaySettingsCodec.rows(part.key).filter { it.writeCommand != null }
    require(settings.size == rows.size)
    for (row in rows) {
        val key = if (row.quietWrite) "ember-filter" else row.id
        val spec = requireNotNull(settings.singleOrNull { it.id == key })
        require(spec.storedWritable.value && spec.storedWritable.origin == LimitOrigin.READBACK)
        require(!spec.reconnectsAfterWrite && spec.quietAudioRequired == row.quietWrite && spec.persist == null)
        if (row.quietWrite) require(key in route.platformLimits["web"].orEmpty())
    }
    val limits = part.limits(this)
    val flat = factoryFlat(v)
    val pre = peq.stored.preamp?.value
    WalkPlayBoundDevice(this, WalkPlayModelSpec(part.key, name, v, limits, pre?.min?.toInt() ?: 0,
        pre?.max?.toInt() ?: 0, flat, part.template, route.readOnly || usb.readOnly, ram, ramLatch = ab.latch == true,
        preampStep = pre?.step?.toInt() ?: 1, preampScale = peq.wireEncoding.preampScale?.value ?: 1.0,
        preampInFront = peq.acoustic.preampInFront?.value ?: 1.0, ownCut = peq.acoustic.ownCut?.value,
        preampRegisterMax = peq.wireEncoding.preampRegisterMax?.value))
}

private fun factoryFlat(v: WalkPlayVariant) = when (v) {
        SCHEME_15, KEYX -> List(8) { 100 } // the KEYX: the spare bands as Contour 2.0.1 wrote them, so an EQ it sent still counts as ON DAC
        MICRO -> listOf(31, 62, 125, 250, 500, 1000, 2000, 4000)
        EMBER_01 -> listOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        else -> listOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
    }.mapIndexed { i, hz ->
        val q = when (v) { MICRO -> 0.75; SCHEME_15, KEYX -> 1.0; else -> 182.0 / 256 }
        WalkPlayWire.BandWrite(i, hz.toDouble(), 0.0, q, WalkPlayWire.TYPE_PK)
    }

private fun Identity.limits(record: DeviceRecord): WalkPlayLimits {
    val s = record.peq.stored
    val w = record.peq.wireEncoding
    val a = record.peq.acoustic
    val scaled = variant in setOf(MAX, TRN, SPACE_2, KEYX)
    val wraps = w.wrapQ30?.value == true
    val unknown = template || variant == EPZ_TP65
    val unverified = LimitOrigin.UNVERIFIED_TEMPLATE
    val readback = LimitOrigin.READBACK
    val echo = key == "echo-a"
    require(s.freqHz.origin == if (unknown || echo) unverified else readback)
    require(s.q.origin == s.gainDb.origin && s.q.origin == if (unknown) unverified else readback)
    s.preamp?.let { require(it.origin in when {
        variant == OCTAVE || variant == KEYX || variant == MAX || key == "micro" -> setOf(LimitOrigin.MEASURED)
        else -> setOf(if (template || echo) unverified else readback)
    }) }
    s.preampWholeDb?.let { require(it.origin == if (template) unverified else readback) }
    s.shelfQ?.let { require(it.origin == if (variant in setOf(TRN, MAX, KEYX, SPACE_2)) LimitOrigin.MEASURED else unverified) }
    require(listOfNotNull(a.dspExecution, a.designRateHz, a.shelfForm, a.qScale)
        .all { it.origin == if (unknown) unverified else LimitOrigin.MEASURED })
    require(s.bands.value == if (scheme == 11 || scheme == 15) 8 else 10)
    require(s.bands.origin == LimitOrigin.READBACK && s.shelfGainDb == null)
    require(s.freqHz.value == RangeBounds(20.0, 20000.0) && s.q.value == RangeBounds(0.1, if (variant == OCTAVE) 12.0 else 10.0))
    require(s.gainDb.value == when (variant) {
        MAX -> RangeBounds(-24.0, 12.0)
        SPACE_2, EMBER_01, OCTAVE, TRN -> RangeBounds(-12.0, 12.0)
        KEYX -> RangeBounds(-18.0, 12.0)
        else -> RangeBounds(-10.0, 10.0)
    })
    val base = setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)
    require(s.types.value == if (unknown || variant == TRN) base else base + FilterType.LOW_PASS + FilterType.HIGH_PASS)
    require(s.types.origin == if (template) LimitOrigin.UNVERIFIED_TEMPLATE else LimitOrigin.READBACK)
    require(s.preamp?.value == if (variant == EPZ_TP65) null else RangeBounds(-30.0, if (key == "micro") 6.0 else 0.0, if (variant == KEYX) 2.0 else 1.0))
    require(w.preampScale?.value == when (variant) { KEYX -> 0.5; MAX, SPACE_2, TRN, OCTAVE -> 1.0; else -> null })
    require(a.preampInFront?.value == when (variant) { KEYX -> 0.5; MAX, SPACE_2, TRN -> 0.0; OCTAVE -> 1.0; else -> null } && a.preampInFront?.origin.let { it == null || it == LimitOrigin.MEASURED })
    require(a.ownCut?.value == OwnCutSpec(5, 1.0).takeIf { variant == MAX || variant == SPACE_2 || variant == TRN } && a.ownCut?.origin.let { it == null || it == LimitOrigin.MEASURED })
    require(w.preampRegisterMax?.value == 5.takeIf { variant == MAX || variant == OCTAVE } && w.preampRegisterMax?.origin.let { it == null || it == LimitOrigin.MEASURED })
    require(s.preampWholeDb?.value == if (variant == EPZ_TP65) null else true)
    require(a.dspExecution.value == when {
        unknown -> DspExecution.UNKNOWN
        scaled || variant == EMBER_01 || variant == OCTAVE -> DspExecution.REGISTERS
        else -> DspExecution.COEFFICIENTS
    })
    require(a.designRateHz?.value == if (!unknown && scheme == 11) 93750.0 else null)
    require(a.shelfForm?.value == when (a.dspExecution.value) {
        DspExecution.UNKNOWN -> null
        DspExecution.REGISTERS -> ShelfForm.Q
        else -> ShelfForm.SLOPE
    })
    require(a.qScale?.value == if (unknown) null else 1.0)
    require(!wraps || a.dspExecution.value == DspExecution.REGISTERS)
    require(w.shelfGainScale?.value == 0.5.takeIf { variant == EMBER_01 || variant == OCTAVE })
    require(w.shelfQScale?.value == when { scaled -> sqrt(2.0); variant == EMBER_01 || variant == OCTAVE -> 1.0; else -> null })
    require(w.qShelfFallback?.value == true.takeIf { scaled })
    require(w.qHighShelfFallback == null)
    require(listOfNotNull(w.wrapQ30, w.shelfGainScale, w.shelfQScale, w.qShelfFallback, w.qHighShelfFallback, w.preampScale)
        .all { it.origin == LimitOrigin.MEASURED })
    val shelfScale = w.shelfQScale?.value ?: if (variant == SCHEME_15 || variant == SCHEME_16) sqrt(2.0) else 1.0
    require(s.shelfQ?.value == when {
        variant == TRN || variant == MAX -> RangeBounds(0.1 / shelfScale, 8.0)
        scaled || variant == SCHEME_15 || key == "letshuoer-lc01" -> RangeBounds(0.1 / shelfScale, 10.0 / shelfScale)
        else -> null
    })
    val types = s.types.value
    return WalkPlayLimits(record.name, s.bands.value, s.gainDb.value.min, s.gainDb.value.max,
        s.q.value.min, s.q.value.max, s.freqHz.value.min, s.freqHz.value.max, types,
        a.shelfForm?.value ?: if (scheme == 11) ShelfForm.SLOPE else ShelfForm.Q,
        shelfScale, 1.0, a.designRateHz?.value ?: if (scheme == 11) 93750.0 else 96000.0,
        wraps, w.shelfGainScale?.value ?: 1.0, w.qShelfFallback?.value == true,
        w.qHighShelfFallback?.value == true, s.shelfQ?.value?.max, curveRateHz = a.curveRateHz?.value ?: Dsp.FS)
}

/** Track A has no per-model settings, reset or RAM commands. Never infer them from the scheme. */
private fun DeviceRecord.bindTemplate(): WalkPlayBoundDevice {
    require(settings.isEmpty() && WalkPlaySettingsCodec.rows(id).isEmpty())
    return bindScheme()
}

private fun DeviceRecord.bindScheme(): WalkPlayBoundDevice {
    require(variant == null)
    require(ab.mode == AbMode.NONE && ab.ramWrite != RamWriteStatus.PROVEN)
    require(persistence.writeMode in setOf(WriteMode.EXPLICIT_SAVE, WriteMode.AUTO_COMMIT))
    val route = transports.single()
    require(route.kind == TransportKind.USB_HID && route.altIds.isEmpty())
    val usb = requireNotNull(route.usb)
    require(slots.user.size <= 1 && slots.stock.isEmpty() && slots.bypass.isEmpty())

    require(driver["reportId"] == JsonPrimitive(WalkPlayWire.REPORT_ID))
    val userAdded = id.startsWith("user-added:")
    val addTemplate = userAdded || driver["afterTestTemplate"] == JsonPrimitive(true)
    val rate = if (addTemplate && driver["schemeNo"] == JsonPrimitive(11)) 93750 else 96000
    require(driver["designRateHz"] == JsonPrimitive(rate) && driver["ab"] == JsonPrimitive(false))
    val scheme = requireNotNull(listOf(11, 15, 16, 18).singleOrNull { driver["schemeNo"] == JsonPrimitive(it) })
    val protocol = when (driver["importMode"]) {
        JsonPrimitive("micro") -> MICRO
        JsonPrimitive("strict") -> if (scheme == 15) SCHEME_15 else SCHEME_16
        JsonPrimitive("trn") -> TRN
        else -> throw IllegalArgumentException("Unsupported WalkPlay import mode")
    }
    require(driver["strictParse"] == JsonPrimitive(protocol != MICRO))
    require(driver["bandLen"] == JsonPrimitive(if (protocol == TRN) 33 else 24))
    val sequence = driver["writeSequence"]
    val tp35 = id == TP35_PRO
    require(tp35 || sequence == JsonPrimitive("devicepeq") || sequence == JsonPrimitive("devicepeq-v022") ||
        sequence == JsonPrimitive("trn"))
    require((sequence == JsonPrimitive("trn")) == (protocol == TRN))

    val s = peq.stored
    val w = peq.wireEncoding
    val a = peq.acoustic
    val wraps = w.wrapQ30?.value == true
    require(!wraps || a.dspExecution.value == DspExecution.REGISTERS)
    require(a.dspExecution.value == DspExecution.UNKNOWN || a.shelfForm != null)
    require(s.bands.value in setOf(8, 10) && FilterType.PEAK in s.types.value)
    s.types.value.forEach { WalkPlayWire.typeCode(it) }
    val freq = s.freqHz.value
    val gain = s.gainDb.value
    val q = s.q.value
    val pre = s.preamp?.value
    require(freq.min >= 1 && freq.max < 48000 && q.min > 0 && gain.min <= 0 && gain.max >= 0)
    require(s.shelfGainDb == null) { "Separate shelf gain limits need a custom planner" }
    if (pre != null) {
        require(s.preampWholeDb?.value == true && (pre.step == null || pre.step == 1.0))
        require(pre.min in -128.0..0.0 && pre.max in 0.0..127.0 && pre.min % 1 == 0.0 && pre.max % 1 == 0.0)
    }
    val caps = WalkPlayLimits(name, s.bands.value, gain.min, gain.max, q.min, q.max, freq.min, freq.max,
        s.types.value, a.shelfForm?.value ?: if (protocol == MICRO) ShelfForm.SLOPE else ShelfForm.Q,
        shelfQScale = w.shelfQScale?.value ?: 1.0, peakQScale = a.qScale?.value ?: 1.0,
        coefficientRateHz = a.designRateHz?.value ?: rate.toDouble(), wrapQ30 = wraps,
        shelfGainScale = w.shelfGainScale?.value ?: 1.0,
        qShelfFallback = w.qShelfFallback?.value == true, qHighShelfFallback = w.qHighShelfFallback?.value == true,
        shelfQMaxOverride = s.shelfQ?.value?.max, shelfQMinOverride = s.shelfQ?.value?.min,
        curveRateHz = a.curveRateHz?.value ?: Dsp.FS)
    require(caps.shelfQScale > 0 && caps.peakQScale > 0 && caps.shelfGainScale > 0)
    require(caps.coefficientRateHz > 2 * freq.max)
    for (type in caps.types) {
        val scale = caps.qScale(type)
        val range = caps.qRange(type)
        require(!range.isEmpty() && range.start * scale >= 1.0 / 256 && range.endInclusive * scale <= 65535.0 / 256)
        require(gain.min * caps.gainScale(type) >= -128 && gain.max * caps.gainScale(type) <= 32767.0 / 256)
    }
    // EPZ device dictionary, entry 17. Frequencies for unused, zero-gain bands.
    val tp35Hz = if (tp35) listOf(20, 50, 200, 500, 1000, 3000, 8000, 10000, 12000, 16000) else null
    val flat = if (addTemplate) factoryFlat(protocol).also { require(it.size == caps.bands) } else List(caps.bands) { index ->
        val hz = (tp35Hz?.get(index) ?: (31 shl index)).toDouble().coerceIn(freq.min, freq.max)
        val band = Band("flat$index", FilterType.PEAK, hz, 0.0, 1.0.coerceIn(caps.qRange(FilterType.PEAK)))
        WalkPlayWire.bandWrite(index, band, caps)
    }
    // Only the shorter v0.22 commit is documented for added devices. Never substitute it for
    // a full devicePEQ/TRN sequence or send a preamp frame without a declared preamp.
    val readOnly = route.readOnly || usb.readOnly || slots.user.isEmpty() || pre == null ||
        (!tp35 && sequence != JsonPrimitive("devicepeq-v022"))
    return WalkPlayBoundDevice(this, WalkPlayModelSpec(id, name, protocol, caps,
        pre?.min?.toInt() ?: 0, pre?.max?.toInt() ?: 0, flat, added = !tp35, readOnly = readOnly,
        ownCut = if (tp35) a.ownCut?.value else null, preampInFront = if (tp35) 0.0 else 1.0,
        preampScale = if (tp35) requireNotNull(w.preampScale).value else 1.0),
        requiresTesterWatch = userAdded)
}
