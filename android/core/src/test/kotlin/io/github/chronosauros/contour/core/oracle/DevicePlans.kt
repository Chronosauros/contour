package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.family.ktmicro.*
import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.family.fiio.FiioConfig
import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.fiio.FiioFrame
import io.github.chronosauros.contour.family.moondrop.MoondropCodec
import io.github.chronosauros.contour.family.moondropgen1.Gen1Codec as MoondropGen1Codec
import io.github.chronosauros.contour.family.walkplay.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.device.Stage

private val review = setOf("moondrop-echo-a", "kiwi-ears-ad1-pro", "fiio-air-link", "moondrop-freedsp-mini")

internal fun profiles(target: CatalogCase): List<Profile> {
    val caps = target.caps
    val peak = Band("pk", FilterType.PEAK, 1000.0, 3.0, 1.0)
    val mixed = buildList {
        add(peak)
        fun include(type: FilterType, freq: Double, gain: Double) {
            if (type in caps.types) add(Band(type.name, type, freq, gain, caps.fixedShelfQ(type) ?: 0.71))
        }
        include(FilterType.LOW_SHELF, 120.0, 2.0)
        include(FilterType.HIGH_SHELF, 6000.0, -2.0)
        include(FilterType.LOW_PASS, 12000.0, 0.0)
        include(FilterType.HIGH_PASS, 60.0, 0.0)
        // Peak-only devices still exercise distinct positions, gains and Q values.
        if (size == 1) add(peak.copy(id = "cut", freqHz = 4000.0, gainDb = -2.0, q = 1.5))
    }
    val auto = target.editor.hasPreamp && target.model?.protocol != WalkPlayVariant.EPZ_TP65
    fun profile(name: String, bands: List<Band>) = Profile(name, name, bands = bands,
        preampDb = if (auto) null else 0.0, createdAt = 0, updatedAt = 0)
    return listOf(
        profile("flat", listOf(peak.copy(gainDb = 0.0))),
        profile("peak-single", listOf(peak)),
        profile("mixed-shelves", mixed),
        profile("out-of-range-rejected", listOf(peak.copy(gainDb = 100.0))),
    )
}

/** Keep the register limit and the coefficient limit distinct. A small cut lets
 * a shelf reach its Q ceiling even where the auxiliary slope must stay real. */
internal fun edgeBounds(
    target: CatalogCase,
    caps: DeviceCapabilities = target.caps,
    // A review-only plan must not borrow a review-only positive preamp.
    preamp: Double = target.editor.record.peq.stored.preamp?.value?.max ?: 0.0,
): Profile {
    // Dawn carries its coefficient flags on the codec model, outside DeviceCapabilities.
    val wrap = caps.wrapQ30 || target.moondrop?.wrapQ30 == true
    val fallback = caps.qShelfFallback || target.moondrop?.qShelfFallback == true
    val bands = buildList {
        add(Band("cut", FilterType.PEAK, caps.freqMinHz, caps.gainMinDb, 1.0))
        for (type in FilterType.entries) {
            if (type !in caps.types || type == FilterType.PEAK) continue
            if (type.isPass) {
                add(Band(type.name, type, 1000.0, 0.0, 0.71))
                continue
            }
            val high = type == FilterType.HIGH_SHELF
            val q = caps.fixedShelfQ(type) ?: caps.qRange(type).endInclusive
            val gain = when {
                // An emulated high shelf folds its gain into the preamp register.
                high && target.editor.highShelfStepDb != null -> 0.0
                fallback || (high && caps.qHighShelfFallback) ||
                    caps.shelfLimits != null || target.fiio?.shelfAlphaCompensation == false -> caps.gainRange(type).start
                else -> -2.0
            }
            add(Band(type.name, type, if (high) 2560.0 else 320.0, gain, q))
        }
        // Real slope, but b1 overflows signed Q30 independently of the steep cuts above.
        if (wrap) add(Band("wrap", FilterType.HIGH_SHELF, 3000.0, 5.0, 0.35))
    }
    check(bands.size <= caps.bands && bands.map { it.type }.toSet() == caps.types) { caps.name }
    return Profile("edge-bounds", "edge-bounds", bands = bands, preampDb = preamp, createdAt = 0, updatedAt = 0)
}

internal fun walkPlan(target: CatalogCase, profile: Profile, caps: DeviceCapabilities = target.caps): WalkPlayPlan.Ready {
    val model = requireNotNull(target.model)
    val options = model.copy(caps = model.caps.copy(types = caps.types, gainMinDb = caps.gainMinDb,
        shelfQMaxOverride = caps.shelfQMaxOverride, shelfQScale = caps.shelfQScale,
        qShelfFallback = caps.qShelfFallback, wrapQ30 = caps.wrapQ30))
    return WalkPlayPlanner(options).plan(profile.bands, profile.preampDb) as WalkPlayPlan.Ready
}

private fun List<Wire.Step>.tx() = map { Tx(it.report, it.delayAfterMs) }

/** Freeze the complete codec plan, including both query lists and the selection barrier. */
private fun fiio(config: FiioConfig, profile: Profile, slot: Int): List<Tx> {
    val codec = FiioCodec(config)
    val plan = codec.planOnExplicitSend(codec.padToDeviceCount(profile.bands),
        profile.effectivePreampDb(config.dsp), slot, explicitUserAction = true)
    fun FiioFrame.tx(delay: Int = 0) = Tx(reportId, payload(), delay.toLong())
    return buildList {
        add(plan.selection.tx(plan.delayAfterSelectMs))
        add(plan.selectionVerification.tx())
        plan.backupQueries.forEach { add(it.tx()) }
        plan.writes.forEachIndexed { index, frame ->
            val count = if (frame.bytes[4] == FiioCodec.COUNT) plan.delayAfterCountMs else 0
            val save = if (index == plan.writes.lastIndex) plan.delayBeforeSaveMs else 0
            add(frame.tx(config.writeGapMs + count + save))
        }
        add(plan.save.tx(if (config.disconnectOnSave) 0 else plan.delayAfterSaveMs))
        plan.verificationQueries.forEach { add(it.tx()) }
    }
}

private fun kt(model: KtBoundDevice, profile: Profile): List<Tx> {
    // The app keeps the existing EQ switch and never changes the analogue gain.
    val enabled = KtCodec.EQ_ON
    val control = KtRegisterValue(model.registers.enableRegister, listOf(enabled, 0, 0, 0))
    val baseline = if (model.isKt0231h) listOf(61, 122, 184, 248, 316, 392).mapIndexed { i, hz ->
        KtRawBand(i, 0, hz, 700, 0)
    } else emptyList()
    val before = KtSnapshot(model, "oracle", baseline, listOf(control), enabled, KtDigitalGain(0.0, null))
    return KtCodec.compile(profile, before, eqEnabled = null).frames.map {
        Tx(it.reportId, it.payload, it.delayAfterMs.toLong())
    }
}

private fun frames(target: CatalogCase, profile: Profile): List<Tx> {
    target.model?.let { return it.writeSequence(walkPlan(target, profile), slot = 0).tx() }
    target.fiio?.let { return fiio(it, profile, it.userSlots.min()) }
    target.ktMicro?.let { return kt(it, profile) }
    target.gen1?.let { model ->
        val bands = MoondropGen1Codec.plan(model, profile.bands)
        return MoondropGen1Codec.writeSteps(model, bands).map { Tx(it.report, it.delayAfterMs) }
    }
    target.moondrop?.let { model ->
        if (model.freedspMini) return miniFrames(model, profile)
        val plan = MoondropCodec.planFor(model, profile.bands, profile.effectivePreampDb(model.dsp))
        return MoondropCodec.writeSteps(model, plan.bands, plan.preGainDb).map { Tx(model.reportId, it.payload, it.delayAfterMs) }
    }
    target.c1?.let { return c1Frames(it, profile) }
    return fosiFrames(requireNotNull(target.fosi), profile)
}

internal fun operations(id: String, target: CatalogCase): List<Operation> = buildList {
    val input = profiles(target)
    for (profile in input) {
        val issues = target.editor.issues(profile)
        val tx = if (issues.isEmpty()) frames(target, profile) else emptyList()
        add(Operation(profile.id, tx, issues))
    }
    if (id == "crinear-protocol-micro") {
        val plan = walkPlan(target, input.single { it.id == "mixed-shelves" })
        add(Operation("ab-temp-ram", Wire.temporaryBandSequence(plan.bands, slot = 0, latch = true).tx()))
    }
    if (id == RETRO) {
        firmwares.forEach { add(recordedRead(it)) }
        input.filter { it.id == "flat" || it.id == "mixed-shelves" }.forEach { add(gaiaWrite(it)) }
    }
    val edge = edgeBounds(target)
    val issues = target.editor.issues(edge)
    check(issues.isEmpty()) { "$id/edge-bounds: $issues" }
    add(Operation(edge.id, frames(target, edge)))
    if (id == RETRO) {
        val bt = CatalogCase.get(RETRO, routeId = "bt-rfcomm")
        val profile = edgeBounds(bt, preamp = -3.5)
        val btIssues = bt.editor.issues(profile)
        check(btIssues.isEmpty()) { "$id/bt-gaia/edge-bounds: $btIssues" }
        add(gaiaWrite(profile))
    }
}

internal fun planLock(id: String, updating: Boolean): String {
    val channel = when (catalog.record(id).stage) {
        Stage.STABLE -> ReleaseChannel.RELEASE
        Stage.BETA -> ReleaseChannel.BETA
        Stage.REPORT -> ReleaseChannel.REVIEW
    }
    return Proven.asReleaseChannel(channel) { renderPlans(id, updating) }
}

private fun renderPlans(id: String, updating: Boolean): String {
    val target = CatalogCase.get(id)
    val status = if (target.eqReadOnly) "READ_ONLY" else "WRITABLE"
    val channel = if (id in review) ReleaseChannel.REVIEW else Proven.releaseChannel
    return buildString {
        appendLine("$id channel=${Proven.releaseChannel} status=$status readOnly=${target.readOnly} eqReadOnly=${target.eqReadOnly}")
        appendLine("plans channel=${if (channel == ReleaseChannel.REVIEW) "PERF" else channel.name} | TX hex +delayAfterMs")
        Proven.asReleaseChannel(channel) {
            val planning = CatalogCase.get(id, channel)
            check(!planning.eqReadOnly) { "$id has no writable variant" }
            for (op in operations(id, planning)) {
                if (updating) check((op.name == "out-of-range-rejected") == op.issues.isNotEmpty()) {
                    "Refusing to freeze unexpected status for $id/${op.name}: ${op.issues}"
                }
                append(op.render())
            }
        }
    }
}
