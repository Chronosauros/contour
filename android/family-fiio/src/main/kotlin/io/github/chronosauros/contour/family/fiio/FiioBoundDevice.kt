package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.Dsp
import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.core.ShelfForm
import io.github.chronosauros.contour.device.*
import kotlin.math.sqrt
import kotlinx.serialization.json.*

class FiioBoundDevice internal constructor(
    override val record: DeviceRecord,
    val config: FiioConfig,
    val unit: UnitIdentity = UnitIdentity(record.id, "usb-hid"),
    val usbId: UsbIdSpec = requireNotNull(record.transports.single { it.kind == TransportKind.USB_HID }.usb),
    private val pinned: Boolean = false,
    override val requiresTesterWatch: Boolean = record.id.startsWith("user-added:"),
) : EndpointBinding, BackupSlotSelector {
    val bluetoothUnit get() = if (pinned) unit else UnitIdentity(record.id, "bt-rfcomm")
    val usb = record.transports.single { it.kind == TransportKind.USB_HID }
    val bt = record.transports.singleOrNull { it.kind == TransportKind.BT_RFCOMM }
    // Melody UAC1 writes remain unconfirmed until the record carries this restriction.
    val readOnly = usb.readOnly || usbId.readOnly ||
        (usbId in usb.altIds && record.id == "snowsky-melody")
    // The alternate IDs that take no writes are the UAC 1.0 identities, except on the Air Link: 0158 is its firmware 1.x, which has no EQ.
    override val uac2Control get() = "FiiO Control".takeIf { usbId in usb.altIds && readOnly && !withoutEq }
    /** The Air Link as 0158 runs firmware 1.x. FiiO added the EQ in 2.2.0, which enumerates as 4033. */
    val withoutEq get() = record.id == "fiio-air-link" && usbId in usb.altIds

    fun forUsb(vid: Int, pid: Int, productName: String?, serial: String? = null): FiioBoundDevice {
        val id = requireNotNull((listOfNotNull(usb.usb) + usb.altIds).singleOrNull {
            vid == it.vid && pid == it.pid && productName == it.productName
        })
        return FiioBoundDevice(record, config, UnitIdentity(record.id, "usb-hid", serial), id, true)
    }

    override fun onEndpoint(unit: UnitIdentity, route: TransportSpec, usbId: UsbIdSpec?): FiioBoundDevice {
        require(unit.recordId == record.id && route in record.transports)
        if (pinned) require(unit == this.unit && usbId == this.usbId)
        if (route == bt) {
            require(usbId == null)
            return FiioBoundDevice(record, config, unit, pinned = true)
        }
        require(route == usb && usbId != null && (usbId == usb.usb || usbId in usb.altIds))
        return FiioBoundDevice(record, config, unit, usbId, true)
    }

    override fun isUserSelection(frame: WireFrame): Boolean =
        frame.transport == TransportKind.USB_HID && frame.reportId == config.reportId &&
            frame.bytes.size == 9 && (frame.bytes[4].toInt() == FiioCodec.SLOT &&
            (frame.bytes[6].toInt() and 255) in config.userSlots ||
            config.eqSwitch && frame.bytes[4].toInt() == FiioCodec.EQ_SWITCH && frame.bytes[6].toInt() == 1)
}

private enum class Model(
    val key: String, val displayName: String, val product: String, val pid: Int, val alternate: Int?,
    val users: Iterable<Int>, val bypass: Int, val gap: Int, val probe: Int?,
    val settings: String = "",
) {
    KA17("fiio-ka17", "FiiO KA17", "FIIO KA17", 0x0093, null, setOf(4, 8, 9), 10, 40, null,
        "volume volume-steps volume-limit balance filter gain buttons brightness screen-off rotation language"),
    KA15("fiio-ka15", "FiiO KA15", "FIIO KA15", 0x104, 0x103, 7..9, 10, 0, 200,
        "volume volume-steps balance filter output dre uac brightness screen-off rotation language"),
    K13("fiio-k13-r2r", "FiiO K13 R2R", "FIIO K13 R2R", 0x120, null, 160..169, 240, 300, null),
    MELODY("snowsky-melody", "SnowSky Melody", "SNOWSKY Melody", 0x126, 0x127, 160..162, 240, 0, 100,
        "volume volume-steps balance filter gain output dre mic light buttons uac"),
    TINY("snowsky-tiny-a", "SnowSky Tiny A", "SNOWSKY TINY A", 0x147, 0x146, 160..162, 240, 0, 50,
        "volume volume-steps balance mic light uac"),
    JA11("fiio-ja11", "FiiO JadeAudio JA11", "JadeAudio JA11", 0x102, 0x101, 3..3, 4, 200, 200, "volume mic uac"),
    RETRO("snowsky-retro-nano", "SnowSky RETRO NANO", "RETRO NANO", 0x4007, null, 160..162, 11, 150, 100),
    JIEZI("fiio-jiezi", "FiiO JadeAudio JIEZI", "JadeAudio JIEZI", 0x151, 0x150, 160..162, 240, 0, 50,
        "volume volume-steps balance mic uac"),
    AIR("fiio-air-link", "FiiO Air Link", "FIIO Air Link", 0x4033, 0x158, 160..162, 11, 40, 200,
        "led-brightness ldac-mode aptx-mode");

    val snow get() = this in setOf(MELODY, TINY, JIEZI)
    val vid get() = if (this == RETRO) 0x0a12 else 0x2972
    val byName get() = this in setOf(JA11, JIEZI, RETRO, AIR, KA17)
    val report get() = when (this) {
        KA17 -> 1
        JA11 -> 2
        else -> 7
    }
}

private val codes = mapOf(FilterType.PEAK to 0, FilterType.LOW_SHELF to 1, FilterType.HIGH_SHELF to 2,
    FilterType.BAND_PASS to 3, FilterType.LOW_PASS to 4, FilterType.HIGH_PASS to 5, FilterType.ALL_PASS to 6)

private fun bluetooth(driver: JsonObject): FiioBluetooth {
    val row = requireNotNull(driver["bluetooth"] as? JsonObject)
    fun field(key: String) = requireNotNull(row[key] as? JsonPrimitive).content
    require(field("transport") == "rfcomm" && field("protocol") == "fiio-gaia-v1")
    require(field("vendor") == "0x000A" && field("name") == "RETRO NANO")
    require(field("sdpUuid") == "00001101-0000-1000-8000-00805f9b34fb" && field("ackTimeoutMs") == "1500")
    val slots = (160..162).associateWith { it - 160 }
    val types = codes.filterValues { it in setOf(0, 1, 2, 4, 5) }
    require(row["userSlotIndex"] == buildJsonObject { slots.forEach { (k, v) -> put(k.toString(), v) } })
    require(row["presetIds"] == buildJsonObject { slots.forEach { (k, v) -> put(k.toString(), "0xA$v") } })
    require(row["types"] == buildJsonObject { types.forEach { (k, v) -> put(k.name, v) } })
    return FiioBluetooth(field("transport"), field("sdpUuid"), field("name"), field("protocol"),
        10, slots, slots.keys.associateWith { it }, types, field("ackTimeoutMs").toInt())
}

internal fun bindFiio(record: DeviceRecord): FiioBoundDevice = with(record) {
    require(family == FamilyId.FIIO && variant == null && RecordV2Validator.validate(this).isValid)
    if (id.startsWith("user-added:")) return bindAddedFiio(record)
    val m = requireNotNull(Model.entries.singleOrNull { it.key == id })
    require(name == m.displayName)
    val ka = m == Model.KA15
    val ka17 = m == Model.KA17
    val ja = m == Model.JA11
    val retro = m == Model.RETRO
    val air = m == Model.AIR
    val melody = m == Model.MELODY
    val route = requireNotNull(transports.singleOrNull { it.kind == TransportKind.USB_HID })
    require(route.usb?.copy(readOnly = false) == UsbIdSpec(m.vid, m.pid, m.product, matchByName = m.byName))
    require(route.altIds.size == if (m.alternate == null) 0 else 1)
    m.alternate?.let { pid ->
        val alt = route.altIds.single()
        require(alt.copy(readOnly = false) == UsbIdSpec(m.vid, pid, m.product, matchByName = true))
        if (ja || air || m == Model.JIEZI) require(alt.readOnly)
    }
    require(transports.size == if (retro) 2 else 1)
    require(("bluetooth" in driver) == retro)
    if (retro) {
        val bt = requireNotNull(transports.singleOrNull { it.kind == TransportKind.BT_RFCOMM })
        require(bt.usb == null && bt.altIds.isEmpty() && bt.idleCloseMs == 1000)
    }
    require(driver["reportId"] == JsonPrimitive(m.report) && driver["saveCommand"] == JsonPrimitive(0x19))
    require(driver["snowskyExchange"] == JsonPrimitive(m.snow) && driver["disconnectOnSave"] == JsonPrimitive(ja))
    require((driver["bypassPreampAnswersAsCount"] ?: JsonPrimitive(false)) == JsonPrimitive(retro))
    require(driver["peakingGainCompensation"] == JsonPrimitive(ka17))
    require(driver["shelfAlphaCompensation"] == JsonPrimitive(false))
    if (ka17) {
        require(slots.stock == setOf(0, 1, 2, 3, 5, 6, 7))
        require(driver["outputReportBytesWithId"]?.jsonObject?.get("value") == JsonPrimitive(33))
    }
    require(driver["hardwareVerified"] == JsonPrimitive(true))
    require(slots.user == m.users.toSet() && slots.bypass == setOf(m.bypass))
    require(slots.namesMode == when {
        ka || m.snow -> NamesMode.DEVICE
        retro || m == Model.K13 -> NamesMode.APP
        else -> NamesMode.NONE
    })
    require(ab.mode == AbMode.NONE && ab.ramWrite == RamWriteStatus.UNKNOWN)
    require(persistence.writeMode == if (ja) WriteMode.SAVE_DISCONNECTS else WriteMode.EXPLICIT_SAVE)
    require(timing == TimingSpec(m.gap, if (ka || air) 2000 else 800, if (ja || ka) 45000 else 0))
    require(settings.map { it.id } == m.settings.split(' ').filter { it.isNotEmpty() })
    for (row in settings) {
        val reconnects = (row.id == "uac" && (ka || melody)) || (ja && row.id == "mic")
        require(row.reconnectsAfterWrite == reconnects)
        require(row.storedWritable.value == when (row.id) {
            "uac" -> ka
            "volume-steps" -> m != Model.JIEZI
            else -> true
        })
    }
    val stored = peq.stored
    val preamp = requireNotNull(stored.preamp).value
    val types = codes.filterKeys { it in stored.types.value }
    require(types.keys == when {
        ja -> codes.filterValues { it != 3 && it != 6 }.keys
        retro || air -> codes.filterValues { it != 3 }.keys
        else -> codes.keys
    } && types.keys == stored.types.value)
    require(stored.bands.value == if (ja) 5 else 10)
    val users = slots.user
    require(users.intersect(slots.stock).isEmpty())
    val labels = slots.labels
    val spec = FiioConfig(
        productName = m.product, vendorIds = setOf(m.vid), reportId = m.report, maxFilters = stored.bands.value,
        minGainDb = stored.gainDb.value.min, maxGainDb = stored.gainDb.value.max,
        minQ = stored.q.value.min, maxQ = stored.q.value.max, saveCommand = 0x19,
        userSlots = users, declaredWritableSlots = users, stockSlots = slots.stock, slotLabels = labels,
        bypassSlot = m.bypass, disconnectOnSave = ja, peakingGainCompensation = ka17, shelfAlphaCompensation = false,
        sourceUrl = "", constraintsUrl = "", constraintsRef = "", upstreamExperimental = false,
        bestGuessProductName = false, shelfForm = peq.acoustic.shelfForm?.value ?: ShelfForm.Q,
        curveRateHz = peq.acoustic.curveRateHz?.value ?: Dsp.FS,
        capture = null, codecBlockers = emptyList(), evidenceCaveats = emptyList(), status = stage.name.lowercase(),
        typeCodes = types, minFrequencyHz = stored.freqHz.value.min.toInt(), maxFrequencyHz = stored.freqHz.value.max.toInt(),
        fixedBandCount = true, qReadbackSlack = true, consumeWriteEchoes = ka || m.snow,
        writeGapMs = timing.minWriteGapMs, afterSaveMs = timing.afterSaveMs, checksumFrames = ka,
        preampSettleMs = when { m == Model.K13 -> 700; ka -> 200; else -> 0 },
        needsAudioStream = ka || air, userSlotNames = slots.namesMode == NamesMode.DEVICE,
        userSlotPicker = ka17 || m.snow || retro || m == Model.K13,
        shelfQScale = if (ka || m.snow) sqrt(2.0) else 1.0, peakQScale = if (m == Model.K13) sqrt(2.0) else 1.0,
        preampOffsetDb = when { ka || ja || melody -> 12.0; air -> 6.0; ka17 -> 3.5; else -> 0.0 }, preampWholeDb = requireNotNull(stored.preampWholeDb).value,
        hardwareVerified = true, snowskyExchange = m.snow, bypassPreampAnswersAsCount = retro,
        shortName = shortName, nameBySlotId = m.snow, nameLength = if (m.snow) 8 else 7,
        // Melody describes a possible re-enumeration, but UAC SET is unproven.
        // Only a writable setting gets the reconnecting SET capability in v2.
        settings = DacSettings.forModel(settings.map {
            SettingPlacement(it.id, null, 0, it.storedWritable.value, it.storedWritable.value && it.reconnectsAfterWrite)
        }, ka17 = ka17),
        probeGapMs = m.probe, info = DacSettings.infoFor(when {
            ka17 -> emptyList()
            ja -> listOf("rate", "fw2")
            m == Model.JIEZI -> listOf("rate")
            air -> listOf("fw")
            settings.isEmpty() -> emptyList()
            else -> listOf("rate", "fw")
        }),
        bluetooth = if (retro) bluetooth(driver) else null,
        preampMinDb = preamp.min, preampMaxDb = preamp.max, shelfQMaxOverride = stored.shelfQ?.value?.max,
    ).let { if (air) it.forAirLink() else it }
    FiioCodec(spec)
    FiioBoundDevice(this, spec)
}

private fun bindAddedFiio(record: DeviceRecord): FiioBoundDevice = with(record) {
    val usb = requireNotNull(transports.single().usb)
    val stored = peq.stored
    require(usb.matchByName && usb.productName == name && settings.isEmpty())
    require(slots.user == (160..162).toSet() && slots.bypass == setOf(240) && slots.namesMode == NamesMode.NONE)
    require(stored.bands.value == 10 && stored.types.value == codes.filterValues { it < 3 }.keys)
    require(driver["reportId"] == JsonPrimitive(7) && driver["saveCommand"] == JsonPrimitive(0x19))
    val config = FiioConfig(
        productName = name, vendorIds = setOf(usb.vid), reportId = 7, maxFilters = 10,
        minGainDb = -12.0, maxGainDb = 12.0, minQ = 0.25, maxQ = 8.0, saveCommand = 0x19,
        userSlots = slots.user, declaredWritableSlots = slots.user, stockSlots = emptySet(),
        slotLabels = slots.labels, bypassSlot = 240, disconnectOnSave = false,
        peakingGainCompensation = false, shelfAlphaCompensation = false, sourceUrl = "",
        constraintsUrl = "", constraintsRef = "", upstreamExperimental = false, bestGuessProductName = false,
        shelfForm = ShelfForm.Q, curveRateHz = peq.acoustic.curveRateHz?.value ?: Dsp.FS,
        capture = FiioCaptureIdentity(usb.vid, usb.pid, name, "added"),
        codecBlockers = emptyList(), evidenceCaveats = emptyList(), typeCodes = codes,
        writeTypes = stored.types.value, fixedBandCount = true, qReadbackSlack = true,
        consumeWriteEchoes = true, writeGapMs = 0, userSlotPicker = true, shelfQScale = sqrt(2.0),
        preampWholeDb = true, snowskyExchange = true, nameLength = 0, probeGapMs = 50)
    FiioCodec(config)
    FiioBoundDevice(record, config)
}
