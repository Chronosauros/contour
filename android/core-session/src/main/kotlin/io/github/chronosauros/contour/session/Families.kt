package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.fosi.C1BoundDevice
import io.github.chronosauros.contour.family.fosi.C1Codec
import io.github.chronosauros.contour.family.fosi.C1Controls
import io.github.chronosauros.contour.family.fosi.FosiControls
import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.family.ktmicro.KtCodec
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.moondrop.FreeDspMiniCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec
import io.github.chronosauros.contour.family.walkplay.*
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObject
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.*
import io.github.chronosauros.contour.family.fosi.FosiBoundDevice
import io.github.chronosauros.contour.family.fosi.FosiFamilyDriver
import io.github.chronosauros.contour.family.ktmicro.KtBoundDevice
import io.github.chronosauros.contour.family.ktmicro.KtMicroFamilyDriver
import io.github.chronosauros.contour.family.moondrop.MoondropBoundDevice
import io.github.chronosauros.contour.family.moondrop.MoondropFamilyDriver
import io.github.chronosauros.contour.family.moondropgen1.Gen1BoundDevice
import io.github.chronosauros.contour.family.moondropgen1.MoondropGen1FamilyDriver

object Families {
    private val drivers = listOf(
        WalkPlayFamilyDriver, FiioFamilyDriver, KtMicroFamilyDriver, MoondropFamilyDriver,
        MoondropGen1FamilyDriver, FosiFamilyDriver,
    )
    private val byId = drivers.associateBy { it.id }

    init {
        check(byId.size == drivers.size) { "Duplicate family driver" }
        check(byId.keys == FamilyId.entries.toSet()) { "Missing drivers for ${FamilyId.entries - byId.keys}" }
    }

    operator fun get(id: FamilyId): FamilyDriver = byId.getValue(id)

    /** Physical transport hints only. Keep the concrete bound types inside the registry. */
    data class HidHints(
        val audioStream: Boolean = false,
        val collectionInputs: Boolean = false,
        val fixedWalkPlay: Boolean = false,
        val strictInterrupt: Boolean = false,
    ) {
        val fixedReportBytes get() = WalkPlayWire.REPORT_SIZE.takeIf { fixedWalkPlay }
    }

    fun hidHints(device: BoundDevice): HidHints = when (device) {
        is FiioBoundDevice -> HidHints(device.config.needsAudioStream, device.config.replyOnCollectionInputs)
        is WalkPlayBoundDevice -> HidHints(fixedWalkPlay = device.model.id != "echo-a",
            strictInterrupt = device.model.experimental)
        else -> HidHints()
    }

    // Both register design rates use a 48 kHz stream in the bound codec.
    internal fun assumes48kStream(record: DeviceRecord) = record.family == KtMicroFamilyDriver.id &&
        record.peq.acoustic.designRateHz?.value in setOf(24000.0, 48000.0)

    internal fun bandCount(device: BoundDevice) =
        (device as? FosiBoundDevice)?.bandCount ?: device.record.peq.stored.bands.value

    internal fun eqAvailable(device: BoundDevice, state: DacState) =
        device !is FosiBoundDevice || device.eqWrites && state.settings["upsampling"] == 0

    internal fun effects(device: BoundDevice, state: DacState): List<EffectState> =
        if (device !is C1BoundDevice) emptyList() else C1Controls.effects.map { effect ->
            val detail = effect.details.mapNotNull { id ->
                val row = C1Controls.rows.single { it.id == id }
                state.settings[id]?.let { row.shortOptions.ifEmpty { row.options }.getOrNull(it) }
            }
            EffectState(effect.id, effect.label, effect.name, if (effect.steps) EffectIcon.STEPS else EffectIcon.LIMITER,
                state.settings[effect.id]?.let { it == 1 }, detail.joinToString(" ").ifEmpty { null })
        }

    internal fun usesSlotHistory(device: BoundDevice) =
        device is FiioBoundDevice && device.config.snowskyExchange

    internal fun canSelect(device: BoundDevice) =
        device is FiioBoundDevice || device is FosiBoundDevice || device is C1BoundDevice || device is Gen1BoundDevice

    // DS3 SELECT stores the choice. GAIA's indexed read is not a DeviceSession operation.
    internal fun canVisit(c: Connection) = c.binding.device is FiioBoundDevice &&
        c.candidate.route.kind == TransportKind.USB_HID

    internal fun settingAvailable(device: BoundDevice, route: TransportSpec, id: String) =
        route.kind == TransportKind.USB_HID && (device !is FosiBoundDevice || device.allowsSetting(id))

    /** No blind sweep. A host-supplied FiiO candidate can answer the documented slot GET.
     * This establishes protocol compatibility only. It never binds the unknown unit. */
    internal fun probeDriver(device: BoundDevice): FamilyDriver {
        val driver = get(device.record.family)
        if (device !is FiioBoundDevice || FiioProbe.fiioGapMs(device.config) == null) return driver
        return object : FamilyDriver by driver {
            override suspend fun probe(link: ReportLink): ProbeResult? {
                val codec = FiioCodec(device.config)
                val frame = FiioProbe.fiioFrame(codec, FiioProbe.FIIO_SLOT)
                val output = link.capabilities.payloadSize(frame.reportId, ReportKind.OUTPUT) ?: return null
                val input = link.capabilities.payloadSize(frame.reportId, ReportKind.INPUT) ?: return null
                if (output < frame.bytes.size || input < 9) return null
                val reply = link.request(frame.reportId, frame.payload(), 200) { bytes ->
                    bytes.size >= 9 && bytes[0] == 0xbb.toByte() && bytes[1].toInt() == 11 &&
                        bytes[4].toInt() == FiioProbe.FIIO_SLOT
                }
                val slot = try { codec.parseSlot(codec.logicalReply(frame.reportId, reply, reply.size)) }
                    catch (_: IllegalArgumentException) { return null }
                return ProbeResult(id, "USER/preset register $slot", emptyList())
            }
        }
    }

    /** Bridge older binding APIs in the registry only. WriteGuard calls onEndpoint for
     * EndpointBinding implementations, including FiiO's USB alternate IDs and RFCOMM. */
    internal fun bindEndpoint(device: BoundDevice, candidate: Candidate, serial: String?): Binding {
        val usb = candidate.usb
        val routeId = if (usb == null) "bt-rfcomm" else "usb-hid"
        val unit = UnitIdentity(device.record.id, routeId, serial)
        if (device is EndpointBinding) return Binding(device, unit)
        requireNotNull(usb)
        val product = candidate.endpoint.productName
        val bound = when (device) {
            is FosiBoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial).let {
                return Binding(it, it.unit)
            }
            is C1BoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial)
            is KtBoundDevice -> device.forUnit(unit)
            is WalkPlayBoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial)
            is CayinRu3BoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial)
            is MoondropBoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial)
            is Gen1BoundDevice -> device.forUsb(usb.vid, usb.pid, product, serial)
            else -> error("Missing endpoint binding")
        }
        return Binding(bound, unit)
    }

    internal class Binding(val device: BoundDevice, val unit: UnitIdentity) {
        fun settingDeparture(session: DeviceSession, id: String, value: Int, slot: Int?): Departure.Planned? {
            val record = device.record
            if (record.settings.none { it.id == id && it.reconnectsAfterWrite }) return null
            return when (device) {
                is FosiBoundDevice -> device.settingDeparture(id, value, requireNotNull(slot))
                is KtBoundDevice -> {
                    val usb = requireNotNull(record.transports.single().usb)
                    val match = RouteMatcher(record.id, setOf(unit.routeId), setOf(usb.vid to usb.pid))
                    Departure.Planned(setOf(match), record.timing.returnWithinMs,
                        ExpectedState(slot, WriteGuard.settingFingerprint(id, value)))
                }
                else -> session.settingDeparture(id, value)
            }
        }
    }

    fun sanitizeSlotName(text: String, length: Int) = FiioCodec.slotName(text, length)

    internal fun resetPolicy(device: BoundDevice, channel: ReleaseChannel): ResetPolicy {
        if (device.record.id.startsWith("user-added:")) return ResetPolicy()
        val review = channel == ReleaseChannel.REVIEW
        return when (device) {
            is FiioBoundDevice -> {
                val proven = FiioReset.proven(device.config)
                val offered = FiioReset.inApp(device.config)
                ResetPolicy(offered, proven, offered && (review || proven))
            }
            is WalkPlayBoundDevice -> {
                val offered = WalkPlayResetCodec.offered(device.model)
                val proven = device.model.id in WalkPlayResetCodec.VERIFIED
                ResetPolicy(offered, proven, offered && (review || proven))
            }
            else -> ResetPolicy()
        }
    }

    internal fun editor(base: BoundDevice, routeId: String, channel: ReleaseChannel, ui: CatalogPresentation,
                        userAdded: Boolean = false): DeviceEditorSpec {
        val record = base.record
        val kind = when (routeId) {
            "bt-rfcomm" -> TransportKind.BT_RFCOMM
            "usb-hid" -> TransportKind.USB_HID
            "usb-hid-uac1" -> {
                require(base is FosiBoundDevice)
                TransportKind.USB_HID
            }
            else -> error("Unknown editor route")
        }
        val route = record.transports.single { it.kind == kind }
        require(userAdded || ChannelPolicy.allows(route.stage, channel))
        val device = if (base is FosiBoundDevice && routeId == "usb-hid-uac1") {
            val alt = route.altIds.single()
            base.forUsb(alt.vid, alt.pid, alt.productName)
        } else base
        val f = (device as? FiioBoundDevice)?.config?.let { if (routeId == "bt-rfcomm") it.forBluetooth() else it }
        val model = (device as? WalkPlayBoundDevice)?.model
        val review = channel == ReleaseChannel.REVIEW
        // Review controls only. Never widen the bound model used by the session.
        val caps = limits(device, f).let {
            if (review && model?.protocol == WalkPlayVariant.TRN)
                it.copy(types = it.types + FilterType.LOW_PASS + FilterType.HIGH_PASS) else it
        }
        val pre = record.peq.stored.preamp?.value
        // TP65 has no stored preamp. Keep the editor floor for AUTO and its specific refusal.
        val min = maxOf(Preamp.FLOOR_DB, pre?.min ?: if (model?.protocol == WalkPlayVariant.EPZ_TP65) Preamp.FLOOR_DB else 0.0)
        // Historical Echo-A preview only. The record's send ceiling remains 0 dB.
        val max = if (review && model?.id == "echo-a") 6.0 else pre?.max ?: 0.0
        val editorModel = model?.copy(caps = model.caps.copy(name = caps.name, types = caps.types),
            preampMin = min.toInt(), preampMaxDb = max.toInt())
        val rules = editorModel?.let(::registerRules)
        // MAX VOLUME is a cut sent in the preamp frame: the DAC needs a preamp Contour writes, its law proved by a measurement, and no VOLUME of its own.
        val volumeTrim = editorModel != null && !userAdded && !editorModel.readOnly && record.settings.none { it.id == "volume" } &&
            record.peq.stored.preamp?.origin == LimitOrigin.MEASURED
        return DeviceEditorSpec(record, routeId, caps, min, max,
            device !is KtBoundDevice && device !is Gen1BoundDevice && device !is CayinRu3BoundDevice,
            if (device is MoondropBoundDevice) "PRE GAIN" else "PREAMP",
            device is FosiBoundDevice || device is C1BoundDevice || (f?.userSlots?.size ?: 0) > 1,
            f?.nameLength ?: 0, volumeTrim, rows(device, ui, review),
            DacSettings.infoFor(ui.info).map { EditorInfo(it.id, it.format) }, ui.preview, ui.slug,
            resetPolicy(device, channel), { id, value -> (device as? FosiBoundDevice)?.switchesOff(id, value) },
            if (device is Gen1BoundDevice) { q -> Gen1Codec.acceptsQ(device, q) } else null, rules) { p ->
            if (userAdded && model != null && route.readOnly)
                return@DeviceEditorSpec listOf("${caps.name} takes an EQ from Contour only in UAC 2.0")
            if (userAdded && p.bands.any { it.enabled && it.type !in caps.types })
                return@DeviceEditorSpec listOf("Unsupported filter type")
            if (editorModel != null) {
                if (editorModel.added && caps.types.any { it.isShelf }) {
                    val i = p.bands.indexOfFirst { it.enabled && it.type !in caps.types }
                    if (i >= 0) return@DeviceEditorSpec listOf("Band ${i + 1}: type unsupported")
                }
                val planner = WalkPlayPlanner(editorModel, requireNotNull(rules)::refusal)
                (planner.plan(p.bands, p.preampDb) as? WalkPlayPlan.Rejected)?.issues.orEmpty()
            } else if (device is FosiBoundDevice && !device.eqWrites) listOf(FosiCodec.UAC1_EQ_READ_ONLY)
            else {
                val mini = (device as? MoondropBoundDevice)?.freedspMini == true
                fun codec(gain: Double?) = when (device) {
                    is MoondropBoundDevice -> if (mini) FreeDspMiniCodec.issues(device, FreeDspMiniCodec.outgoing(p.bands), gain)
                        else MoondropCodec.planFor(device, p.bands, gain).issues
                    is KtBoundDevice -> KtCodec.issues(device, p.copy(preampDb = 0.0))
                    is CayinRu3BoundDevice -> CayinRu3.issues(device, p.bands)
                    is Gen1BoundDevice -> Gen1Codec.issues(device, p.bands)
                    is FosiBoundDevice -> FosiCodec.issues(device, p.bands)
                    is C1BoundDevice -> C1Codec.issues(device, p.bands)
                    else -> runCatching {
                        FiioCodec(requireNotNull(f)).planOnExplicitSend(p.copy(preampDb = gain), f.userSlots.min(), true)
                    }.exceptionOrNull()?.let { listOf(it.message ?: "Unrepresentable EQ") }.orEmpty()
                }
                nativeIssues(p, ::codec, { i, b ->
                    val unsafe = b.exceedsShelfCeiling(caps.shelfForm) || mini && FreeDspMiniCodec.bandWrite(i, FreeDspMiniCodec.outgoing(listOf(b)).bands[0]).let {
                        b.copy(q = it.qQ8 / 256.0, gainDb = it.gainQ8 / 256.0).exceedsShelfCeiling(caps.shelfForm)
                    }
                    if (unsafe) SendBlocked.band(caps.name, i + 1, b.type) else null
                }, checkCurveAfterBadRows = f != null, curveFailure = {
                    if (device is MoondropBoundDevice) codec(null) else emptyList()
                })
            }
        }
    }

    private fun registerRules(model: WalkPlayModelSpec): RegisterPreamp {
        val shelf = !model.experimental
        fun auto(bands: List<Band>) = model.autoRegister(bands)
        return RegisterPreamp(model.preampMin, model.preampMaxDb, shelf, shelf && (model.added || model.id == "echo-a"),
            { bands, db -> model.outgoing(bands, db).levelDb },
            ::auto, { bands ->
                val active = bands.filter { it.enabled }
                runCatching {
                    if (model.autoInsideEq) EmberHeadroom.refusal(active, model.caps)
                    else auto(active).takeIf { it < model.preampMin }?.let { SendBlocked.auto(it, model.preampMin) }
                        ?: model.ownCut?.let { OwnCutHeadroom.refusal(active, model) }
                }.getOrNull()
            }, { p -> (WalkPlayPlanner(model).plan(p.bands, p.preampDb) as? WalkPlayPlan.Ready)?.preampDb },
            if (model.autoInsideEq) { bands, db ->
                runCatching { EmberHeadroom.send(bands.filter { it.enabled }, db, model.caps).levelDb }.getOrNull()
            } else if (model.ownCut != null) { bands, db ->
                runCatching { OwnCutHeadroom.shownDb(bands.filter { it.enabled }, db, model) }.getOrNull()
            } else null, model.preampStep)
    }

    private fun limits(device: BoundDevice, f: FiioConfig?): DeviceCapabilities {
        val r = device.record
        val usb = if (device is FosiBoundDevice) device.usb else requireNotNull(r.transports.firstNotNullOf { it.usb })
        val s = r.peq.stored
        val w = (device as? WalkPlayBoundDevice)?.model
        val d = w?.caps
        val g = s.gainDb.value
        val q = s.q.value
        val hz = s.freqHz.value
        val sg = s.shelfGainDb?.value
        val sq = s.shelfQ?.value
        val shelf = if (sg != null && sq != null) ShelfLimits(sg.min, sg.max, sq.min, sq.max) else null
        val added = r.id.startsWith("user-added:")
        val captured = added || f == null || r.driver["capture"] is JsonObject
        // Octave profile links use the USB product name from the original ADD entry.
        val name = if (added || w?.added == true || w?.protocol == WalkPlayVariant.OCTAVE) requireNotNull(usb.productName) else f?.productName ?: r.name
        return DeviceCapabilities(name, if (captured) usb.vid else 0, if (captured) usb.pid else 0,
            bandCount(device), g.min, g.max, q.min, q.max, hz.min, hz.max,
            if (added) s.types.value else f?.typeCodes?.keys ?: d?.types ?: s.types.value, f?.preampWholeDb ?: s.preampWholeDb?.value ?: (w != null),
            f?.shelfForm ?: d?.shelfForm ?: r.peq.acoustic.shelfForm?.value
                ?: if (device is FosiBoundDevice) ShelfForm.Q else ShelfForm.SLOPE,
            f?.shelfQScale ?: d?.shelfQScale ?: r.peq.wireEncoding.shelfQScale?.value ?: 1.0,
            f?.peakQScale ?: 1.0, d?.coefficientRateHz ?: Q30Biquad.DESIGN_FS, shelf,
            d?.wrapQ30 ?: false, d?.shelfGainScale ?: 1.0, d?.qShelfFallback ?: false, d?.qHighShelfFallback ?: false,
            f?.shelfQMaxOverride ?: d?.shelfQMaxOverride?.takeIf { it != d.qMax / d.shelfQScale },
            r.peq.acoustic.curveRateHz?.value ?: Dsp.FS, f?.peakQLimit, r.peq.acoustic.blockTransform?.value)
    }

    private fun rows(device: BoundDevice, ui: CatalogPresentation, review: Boolean): List<EditorSetting> {
        val settings = device.record.settings.associateBy { it.id }
        fun EditorSetting.available(allowed: Boolean = true, verified: Boolean = true): EditorSetting {
            val spec = settings.getValue(key)
            val writable = allowed && spec.storedWritable.value
            return copy(readOnly = !writable, writeVerified = writable && verified,
                writeEnabled = writable && (verified || review), reconnectsAfterWrite = device !is KtBoundDevice && spec.reconnectsAfterWrite,
                confirmRestart = spec.reconnectsAfterWrite && id in setOf(EditorSetting.GAME, EditorSetting.USB_MODE))
        }
        fun toggle(id: String, label: String, group: Int = 0) =
            EditorSetting(id, label, EditorKind.TOGGLE, listOf("OFF", "ON"), group = group)

        return when (device) {
            is CayinRu3BoundDevice -> emptyList()
            is FiioBoundDevice -> device.config.settings.map { bound ->
                val row = bound.copy(reconnectsAfterWrite = settings.getValue(bound.id).reconnectsAfterWrite)
                val placement = ui.placements[row.id]
                EditorSetting(row.id, row.label, EditorKind.valueOf(row.kind.name), row.options, row.shortOptions,
                    row.min, row.max, row.step, row.unit, placement?.group ?: row.group, placement?.section, row.scale,
                    row.valueText, row.maxRule?.let { EditorSetting.MaxRule(it.settingId, it.maxima) },
                    row.inlineChoice, row.quietWrite, row.reconnectsAfterWrite, readable = row.read != null,
                    readOnly = row.readOnly, writeVerified = row.writeVerified,
                    writeEnabled = !row.readOnly && (row.writeVerified || review))
            }
            is WalkPlayBoundDevice -> WalkPlaySettingsCodec.of(device.model).filter {
                it.writeVerified || review && !it.quietWrite
            }.map { row ->
                EditorSetting(row.id, row.label, EditorKind.valueOf(row.kind.name), row.options, row.shortOptions,
                    row.min, row.max, unit = row.unit, group = row.group, scale = row.scale, quietWrite = row.quietWrite,
                    readable = row.read != null, readOnly = row.writeCommand == null, writeVerified = row.writeVerified,
                    writeEnabled = row.writeCommand != null && (review || row.writeVerified),
                    key = if (row.quietWrite) "ember-filter" else row.id)
            }
            is Gen1BoundDevice -> if (!ui.picker) emptyList() else listOf(
                EditorSetting("preset", "PRESET", EditorKind.CHOICE,
                    device.presetLabels.entries.sortedBy { it.key }.map { it.value.uppercase() },
                    inlineChoice = ui.inline, writeVerified = device.writeOn, writeEnabled = device.writeOn || review))
            is KtBoundDevice -> buildList {
                // Nobody has tried the switch alone on a KT0231H: outside a review build its row shows the state and offers no tap.
                val switchTried = device.globalGainUserSteps != null
                if ("eq-switch" in settings) add(toggle("eq-switch", "EQ").available(switchTried || review, switchTried))
                device.globalGainUserSteps?.let { steps ->
                    add(EditorSetting("global-gain", "GLOBAL GAIN", EditorKind.LEVEL,
                        min = steps.first, max = steps.last, unit = "dB", group = 1, valueText = {
                            if (it !in steps) it.toString() else KtCodec.globalGainDb(it).let { db ->
                                (if (db > 0) "+" else "") + fixed(db + 0.0, 1)
                            }
                        }).available())
                }
            }
            is MoondropBoundDevice -> buildList {
                add(EditorSetting("eq-index", "EQ INDEX", EditorKind.LEVEL, max = 15,
                    valueText = if (device.freedspMini) { slot ->
                        FreeDspMiniCodec.slotName(slot)?.let { "$slot $it" } ?: slot.toString()
                    } else null).available())
                fun level(id: String, label: String, min: Double, max: Double) = EditorSetting(id, label,
                    EditorKind.LEVEL, min = (maxOf(min, Preamp.FLOOR_DB) * 10).roundToInt(),
                    max = (max * 10).roundToInt(), unit = "dB", scale = 10).available()
                if ("global-gain" in settings) add(level("global-gain", "GLOBAL GAIN", device.globalGainMinDb, device.globalGainMaxDb))
                add(level("pre-gain", "PRE GAIN", device.preGainMinDb, device.preGainMaxDb))
            }
            is FosiBoundDevice -> FosiControls.rows.map { row ->
                EditorSetting(row.id, row.label, EditorKind.valueOf(row.kind.name), row.options, row.shortOptions,
                    max = row.max, unit = row.unit, group = row.group, valueText = row.valueText)
                    .available(row.write != null && device.allowsSetting(row.id))
            }
            is C1BoundDevice -> C1Controls.rows.map { row ->
                EditorSetting(row.id, row.label, if (row.isLevel) EditorKind.LEVEL else if (row.isToggle) EditorKind.TOGGLE
                    else EditorKind.CHOICE, row.options, row.shortOptions, max = row.max?.invoke(device) ?: 0, group = row.group)
                    .available()
            }
            else -> error("Missing editor rows")
        }
    }
}
