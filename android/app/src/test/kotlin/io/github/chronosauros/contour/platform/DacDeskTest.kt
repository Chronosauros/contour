@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.SettingWriteOutcome
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.tune.*
import io.github.chronosauros.contour.usb.DacSimulation
import io.github.chronosauros.contour.usb.TestWatch
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.usb.sim.SimWalkPlay
import io.github.chronosauros.contour.core.native.NativePort
import java.io.File
import java.util.Base64
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.test.*
import org.junit.Before
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.serialization.json.*

/**
 * The desk test of one DAC, without the DAC: every record of the catalogue, or one with `-Pdac=<id>`. Seven checks, each prints its table and compares it with [KNOWN]:
 *
 *  1. SEND: unusual profiles through the editor's own inputs and HOLD TO SEND. ON DAC with the simulated DAC holding what the editor shows, or a refusal that names the band or the range.
 *  2. STATE: a read-only identity gets no write frame, a silent DAC ends in an error, a write by another tool is noticed, the report carries the sent EQ.
 *  3. BYTES: each byte of every kind of read reply changed in turn. A byte that no other value can take is compared with a constant by our parser.
 *  4. CHANNEL: types and settings rows of the release channel against the review build.
 *  5. ORIGIN: every limit and sound law of the record has an origin. Listed for every record, a failure for the one given with `-Pdac`.
 *  6. MAX VOLUME: every DAC that has the row, with a preamp set by hand and with AUTO: the preamp frame under the cut, ON DAC, a cold read without the cut, the cut back to 0.
 *  7. A/B: every DAC whose record offers it. B and back through the app's button: the frames, what the DAC holds, what a power cycle brings back, a lost band frame, a setting or a send
 *     while B plays, the app left, the DAC unplugged, the app started again with the DAC still on B; and, on a DAC that takes its preamp register into the
 *     filters, A/B only on an EQ this app sent or after a plug-in it saw.
 *  8. MUTED SEND: every DAC that takes its preamp register into the filters: the order of the frames, a lost frame at each step, a send cut off after each
 *     step (no preamp of the mute, no save by anything else, a send or a power cycle puts it right), a boost in the last band.
 *
 * Counts, ids and ranges come from the records. A finding that is a real defect stays in [KNOWN] with its reason until it is fixed; a finding no longer seen fails too.
 */
internal class DacDeskTest : AppSessionFixture() {
    private val only = System.getProperty("contour.dac")?.takeIf { it.isNotBlank() }
    private val entries = catalog.entries.filter { only == null || it.id == only }

    /** One frame the app sent: [request] waits for a reply, a send does not. */
    private class Frame(val reportId: Int, val payload: ByteArray, val kind: ReportKind?) {
        val request get() = kind == null
    }

    /** The simulated DAC behind a tap on the wire: every frame the app sends is kept, and from [silentAfter] on the DAC answers nothing and keeps nothing. */
    private class Tap(private val dac: ReviewLink, private val added: List<AddedDac> = emptyList()) : ReviewLink {
        val frames = ArrayList<Frame>()
        /** The pauses the driver asked for. The simulator does not wait for them. */
        var pausedMs = 0L
        var silentAfter = Int.MAX_VALUE
        /** A frame the DAC never gets, although the app sent it. */
        var lost: (ByteArray) -> Boolean = { false }
        lateinit var raw: ReportLink
        /** The enumeration the app opened last. */
        lateinit var endpoint: AttachedEndpoint

        override fun attach(container: ContourAppContainer) {
            if (added.isNotEmpty()) container.replaceAdded(added)
            dac.attach(container)
        }

        override suspend fun open(endpoint: AttachedEndpoint): OpenedLink {
            val opened = dac.open(endpoint)
            this.endpoint = endpoint
            raw = (opened.link as DeviceLink.UsbHid).link
            val tapped = object : ReportLink by raw {
                override suspend fun pause(ms: Int) {
                    pausedMs += ms
                    raw.pause(ms)
                }

                override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                    frames += Frame(reportId, payload.copyOf(), kind)
                    if (frames.size <= silentAfter && !lost(payload)) raw.send(reportId, kind, payload)
                }

                override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
                    frames += Frame(reportId, payload.copyOf(), null)
                    if (frames.size > silentAfter) throw LinkTimeoutException("The DAC stopped answering")
                    return raw.request(reportId, payload, timeoutMs, matches)
                }
            }
            return object : OpenedLink by opened {
                override val link = DeviceLink.UsbHid(tapped)
            }
        }
    }

    private lateinit var tap: Tap
    private val record get() = device.record!!

    /** The channel people get this record in. */
    private fun channelOf(id: String) = when (catalog.record(id).stage) {
        Stage.STABLE -> ReleaseChannel.RELEASE
        Stage.BETA -> ReleaseChannel.BETA
        else -> ReleaseChannel.REVIEW
    }

    private fun route(id: String) = catalog.record(id).transports.single { it.kind == TransportKind.USB_HID }

    /** Every USB identity of the record by the simulator's name for it. */
    private fun identities(id: String) = listOf(id) + if (route(id).altIds.size == 1) listOf("$id-alt") else emptyList()

    private fun TestScope.plugIn(id: String, name: String = id, silentAfter: Int = Int.MAX_VALUE,
                                 units: MutableMap<String, NativePort> = mutableMapOf(), again: Boolean = false, plugged: Boolean = again) {
        channel = channelOf(id)
        Proven.releaseChannel = channel
        tap = Tap(assertNotNull(DacSimulation.open(name, catalog, units), name))
        tap.silentAfter = silentAfter
        start(name, cable = tap, kept = if (again) root else null, plugged = plugged)
    }

    private suspend fun TestScope.unplug() {
        app.dispose()
        device.scope.cancel()
        flush()
    }

    /** The DS3 is found on a factory preset. A person picks a Custom slot first. */
    private fun TestScope.pickSlot() {
        if (device.destinationSlot() == null && device.slotPicker && !device.readOnly) {
            device.editor.tapSlot(device.protocol.record.slots.user.min())
            later()
        }
    }

    private fun TestScope.later(ms: Long = 5_000) {
        flush()
        advanceTimeBy(ms)
        flush()
    }

    private fun button(p: Profile) = tuneButton(tunePlayback(p, device, device.sender), sendStatus(p, device, device.sender), device.sendIssues(p))

    private fun TuneButton.onDac() = this is TuneButton.OnDac || this is TuneButton.Preset && onDac

    // ---- what the DAC holds against what the editor shows ---------------------------------------------------------------------------------

    private fun line(b: Band) = "${b.type} ${b.freqHz} Hz ${b.gainDb} dB Q ${b.q}" + if (b.enabled) "" else " (off)"

    /** The editor's own precision: whole hertz, a tenth of a dB, two decimals of Q. */
    private fun sameBand(want: Band, held: Band): Boolean {
        val q = device.protocol.caps.fixedShelfQ(want.type) ?: want.q
        return want.type == held.type && abs(want.freqHz - held.freqHz) <= 1.0 &&
            (want.type.isPass || abs(want.gainDb - held.gainDb) <= 0.051) && abs(q - held.q) <= 0.0051
    }

    /** Null when a fresh read of the DAC holds [want] with [preamp] and nothing else that plays. */
    private fun TestScope.holds(want: Profile, preamp: Double?): String? {
        device.read()
        later()
        val read = device.snapshot ?: return "no read after the send"
        val eq = (read.importExact() as? DacImport.Ready)?.eq ?: return "the read after the send cannot be imported: ${read.raw.importIssues}"
        val left = eq.bands.filter { it.enabled }.toMutableList()
        var level = 0.0
        for (b in want.bands.filter { it.enabled }) {
            var i = left.indexOfFirst { sameBand(b, it) }
            if (i < 0 && b.type.isShelf) {
                // The opposite shelf with the opposite gain is the same curve, that gain higher (emulated high shelf, EMBER-01 headroom).
                i = left.indexOfFirst { sameBand(b.copy(type = opposite(b.type), gainDb = -b.gainDb), it) }
                if (i >= 0) level += b.gainDb
            }
            if (i < 0) {
                // The record's gain step is coarser than the editor's: say so when that is the only difference.
                val step = device.protocol.record.peq.stored.gainDb.value.step
                if (step != null && left.any { it.type == b.type && abs(it.freqHz - b.freqHz) <= 1.0 && abs(it.gainDb - b.gainDb) <= step / 2 + 0.001 })
                    return "gain step: the DAC holds ${line(b)} rounded to $step dB"
                return "${line(b)} is not on the DAC, which holds ${left.joinToString("; ", transform = ::line)}"
            }
            left.removeAt(i)
        }
        // A low shelf cut at the top of the audio band is a level cut (the EMBER-01's headroom band).
        val cut = left.filter { it.type == FilterType.LOW_SHELF && it.freqHz >= 19_999.0 && it.gainDb < 0 }
        left.removeAll(cut)
        left.firstOrNull { it.type.isPass || abs(it.gainDb) > 0.051 }?.let { return "the DAC also plays ${line(it)}" }
        if (preamp != null) {
            val held = (eq.preampDb ?: Double.NaN) + cut.sumOf { it.gainDb }
            if (abs(held - (preamp + level)) > 0.051) return "preamp ${eq.preampDb} and level cut ${cut.sumOf { it.gainDb }} on the DAC, ${preamp + level} expected"
        }
        return null
    }

    private fun opposite(type: FilterType) = if (type == FilterType.LOW_SHELF) FilterType.HIGH_SHELF else FilterType.LOW_SHELF

    // ---- 1. unusual profiles through the app's own send ---------------------------------------------------------------------------------

    /** A refusal says which band or which range stops it. */
    private val namesIt = Regex("""(?i)band \d+|^\d+: |\d+ (enabled )?bands|outside|range|preamp|supports down to""")

    /** The exact level behind the PREAMP row of Tune, which reads it to 0.1 dB ([io.github.chronosauros.contour.ui.tune.preampRow]). */
    private fun preampRow(p: Profile): Double {
        val stored = p.preampDb ?: return model.shownPreamp(p)
        return when {
            !device.protocol.preampFits(p.bands, stored) -> stored
            model.roundedPreamp -> model.shownPreamp(p)
            else -> device.protocol.heldPreamp(stored)
        }
    }

    /** HOLD TO SEND, or the refusal. Null = right. A profile the app ships ([mustSend]) may not be refused at all. */
    private fun TestScope.hold(p: Profile, mustSend: Boolean = false): String? {
        flush()
        val issues = device.sendIssues(p)
        val before = button(p)
        if (before is TuneButton.Blocked) {
            refusals += "${record.id} | ${p.bands.joinToString { line(it) }} | preamp ${p.preampDb ?: "AUTO"} | ${issues.firstOrNull()}"
            return when {
                mustSend -> "the app's own preset is refused: ${issues.firstOrNull()}"
                issues.any(namesIt::containsMatchIn) -> null
                else -> "refused without naming the band or the range: $issues"
            }
        }
        if (before !is TuneButton.Send && !before.onDac()) return "no HOLD TO SEND: $before $issues"
        // What goes out: the profile, or the bands the app says it simplified it to.
        val out = DeviceFit.forSend(device.protocol, p)
        if (out is DeviceFit.Out.Refused) return "HOLD TO SEND is open, the send refuses: ${out.issues}"
        val preamp = if (device.protocol.hasPreamp) preampRow(out.profile) else null
        device.sender.send(p)
        later()
        val after = button(p)
        if (!after.onDac()) return "HOLD TO SEND, then $after (${device.sender.failure ?: device.error ?: "no error"}; ${device.state.verification})"
        if (out is DeviceFit.Out.Simplified && device.sender.simplifiedOnDac(p) == null) return "bands were simplified and the app does not say so"
        return holds(out.profile, preamp)
    }

    /** A new profile made in the editor: a flat band per row, then the type and the typed values, as the sheets set them. */
    private fun TestScope.typed(vararg rows: Row, preamp: String? = null, name: String? = null): Profile {
        model.create(List(rows.size) { model.flatBand() }, null, name = name)
        flush()
        rows.forEachIndexed { i, row ->
            model.selectBand(i)
            model.setType(row.type)
            fun type(param: Param, text: String) {
                val band = model.current!!.bands[i]
                model.setBand(i, param.set(band, assertNotNull(param.parse(text, model.protocol.caps, band.type), "$param $text")))
            }
            type(Param.FREQ, row.freq)
            if (!row.type.isPass) type(Param.GAIN, row.gain)
            type(Param.Q, row.q)
            if (row.off) model.current!!.let { model.toggleBypass(it.id, i, it.bands[i].id) }
        }
        if (preamp != null) {
            model.setPreampAuto(false)
            model.setPreamp(preamp.toDouble())
        }
        flush()
        return model.current!!
    }

    private class Row(val type: FilterType, val freq: String = "1000", val gain: String = "0", val q: String = "1", val off: Boolean = false)

    private suspend fun TestScope.sendCases(id: String, found: MutableList<Finding>) {
        plugIn(id)
        if (device.snapshot == null) {
            found += Finding(id, "SEND", "plug in", "no first read: ${device.state.hub}")
            return unplug()
        }
        pickSlot()
        val caps = device.protocol.caps
        fun case(name: String, run: () -> String?) {
            val said = try { run() } catch (e: Exception) { "crash: $e" } catch (e: AssertionError) { "editor: ${e.message}" }
            cases++
            if (said != null) found += Finding(id, "SEND", name, said)
        }

        model.active.toList().forEach { preset ->
            case("preset ${preset.bands.joinToString { "${it.type} ${it.freqHz.toInt()}" }}") { model.choose(preset.id); hold(model.current!!, mustSend = true) }
        }

        for (type in FilterType.entries.filter { it in caps.types }) {
            val q = caps.qRange(type)
            val gain = caps.gainRange(type)
            val gains = if (type.isPass) listOf(0.0) else listOf(gain.start, gain.endInclusive).distinct()
            for ((qName, qv) in listOf("low Q" to q.start, "high Q" to q.endInclusive).distinctBy { it.second })
                gains.forEach { g ->
                    val gName = if (type.isPass) "" else if (g == gain.start) " low gain" else " high gain"
                    case("$type $qName$gName") { hold(typed(Row(type, gain = "$g", q = "$qv"))) }
                    // The range a refusal names has to be one the DAC takes.
                    val named = refusals.lastOrNull()?.takeIf { it.startsWith("$id | ${line(Band("", type, 1000.0, g, qv))} ") }
                        ?.let { Regex("""shelf Q \S+ outside \S+-(\S+)$""").find(it) }?.groupValues?.get(1)
                    if (named != null) case("$type at Q $named, the highest named$gName") {
                        val p = typed(Row(type, gain = "$g", q = named))
                        device.sendIssues(p).firstOrNull { "shelf" in it || "safely" in it }
                    }
                }
            case("$type switched off") {
                hold(typed(Row(FilterType.PEAK, "200", "-3"), Row(type, "2000", "-2", off = true)))
            }
            if (q.start == q.endInclusive) case("$type one-value Q range") {
                val p = typed(Row(type, gain = "-2", q = "1.5"))
                hold(p)
            }
            if (q.start == q.endInclusive) case("$type imported Q outside its one value") {
                val p = model.create(listOf(Band("x", type, 1000.0, -2.0, q.start * 2)), null)
                flush()
                if (button(p) is TuneButton.Send) "open although Q ${p.bands[0].q} is outside ${q.start}" else hold(p)
            }
        }

        // Boosts whose coefficients do not fit Q30 as a high shelf, on a gain that is not a whole dB.
        if (FilterType.HIGH_SHELF in caps.types && caps.fixedShelfQ(FilterType.HIGH_SHELF) == null) {
            case("HIGH_SHELF boost at 1 kHz, Q 0.71") { hold(typed(Row(FilterType.HIGH_SHELF, "1000", "6", "0.71"))) }
            case("HIGH_SHELF boost at 3 kHz") { hold(typed(Row(FilterType.HIGH_SHELF, "3000", "4.3", "0.7"))) }
            case("two HIGH_SHELF boosts, a peak and a preamp by hand") {
                hold(typed(Row(FilterType.HIGH_SHELF, "2000", "3.5", "0.7"), Row(FilterType.PEAK, "200", "2", "1"), Row(FilterType.HIGH_SHELF, "6000", "4.2", "0.8"), preamp = "-12"))
            }
        }
        case("typed fractions") {
            hold(typed(Row(FilterType.PEAK, "1000", "-3.37", "1.234"), Row(FilterType.PEAK, "3000", "1.15", "0.777"), preamp = "-3.6"))
        }
        case("AutoEQ text import") {
            val text = """
                Preamp: -6.4 dB
                Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.70
                Filter 2: ON PK Fc 2000 Hz Gain -2.3 dB Q 1.41
                Filter 3: ON PK Fc 500 Hz Gain 2.0 dB BW Oct 1.0
                Filter 4: OFF PK Fc 800 Hz Gain -3.0 dB Q 2.0
                Filter 5: ON HSC Fc 10000 Hz Gain -1.2 dB Q 0.70
            """.trimIndent()
            // Contour does not read a bandwidth: the line is left out and the import's report names it.
            val incoming = ImportFile.fromText(text, "autoeq.txt")
            if (incoming.eq?.notes.orEmpty().none { "3" in it }) return@case "the BW Oct filter is left out without a word"
            if (!ImportFile.create(model, incoming)) return@case "the import made no profile"
            flush()
            val p = model.current!!
            val bands = p.bands.map { "${it.type} ${it.freqHz} ${it.gainDb} ${Decimal.fixed(it.q, 2)} ${it.enabled}" }
            val file = listOf("LOW_SHELF 105.0 5.5 0.70 true", "PEAK 2000.0 -2.3 1.41 true",
                "PEAK 800.0 -3.0 2.00 false", "HIGH_SHELF 10000.0 -1.2 0.70 true")
            if (bands != file || p.preampDb != -6.4) "the editor holds $bands preamp ${p.preampDb}" else hold(p)
        }
        case("Chinese profile name") {
            val name = "低音增强"
            val p = typed(Row(FilterType.PEAK, "100", "-3"), name = name)
            fun slot() = device.playingSlot?.let { device.snapshot?.raw?.slotNames?.get(it) }
            val before = slot()
            hold(p) ?: slot()?.takeIf { it != before && it != sanitizedSlotName(name, device.nameLength) }
                ?.let { "the slot's name on the DAC went from '$before' to '$it'" }
        }
        case("AUTO preamp on two stacked boosts") {
            val top = "${caps.gainMaxDb}"
            hold(typed(Row(FilterType.PEAK, "1000", top), Row(FilterType.PEAK, "1000", top)))
        }
        case("more bands than the DAC has") {
            val n = minOf(caps.bands + 2, LibraryFile.MAX_BANDS)
            val bands = List(n) { i -> Band("b$i", FilterType.PEAK, Math.round(30.0 * Math.pow(500.0, i / (n - 1.0))).toDouble(), -2.0, 1.0) }
            val p = model.create(bands, null)
            flush()
            hold(p)
        }
        unplug()
    }

    private var cases = 0
    private val refusals = ArrayList<String>()

    @Test fun unusualProfilesGoThroughTheAppsSend() = wiring {
        val found = ArrayList<Finding>()
        entries.forEach { sendCases(it.id, found) }
        println("SEND: ${entries.size} record(s), $cases cases, ${refusals.size} refused before the send")
        println("record | profile | preamp | refusal")
        refusals.forEach(::println)
        verdict("SEND", found)
    }

    // ---- 2. states ------------------------------------------------------------------------------------------------------------------------

    private fun writes(id: String, frames: List<Frame>): List<Frame> {
        val bound = catalog.bind(id, channelOf(id))
        val driver = Families[bound.record.family]
        return frames.filter { driver.classifyFrame(bound, WireFrame(TransportKind.USB_HID, it.reportId, it.payload)) != FrameClass.READ }
    }

    private fun peak(hz: Double, db: Double, q: Double = 1.0) = Band("p$hz", FilterType.PEAK, hz, db, q)

    private fun TestScope.make(bands: List<Band>, preamp: Double? = null): Profile = model.create(bands, preamp).also { flush() }
    private fun TestScope.first() = make(listOf(peak(200.0, -3.0), peak(3000.0, -2.0, 1.5)))
    private fun TestScope.second() = make(listOf(peak(500.0, -4.0, 2.0), peak(5000.0, -1.0)))

    private suspend fun TestScope.readOnlyCases(id: String, found: MutableList<Finding>) {
        val route = route(id)
        if (route.altIds.size > 1) found += Finding(id, "STATE", "identities", "${route.altIds.size} alternate identities, the simulator takes one")
        for (name in identities(id)) {
            val usb = if (name == id) route.usb!! else route.altIds.single()
            val declared = route.readOnly || usb.readOnly
            plugIn(id, name)
            // An identity can also be refused at the read (the Air Link on a firmware without EQ): no read, no EQ to write.
            if (declared && !device.readOnly && device.snapshot != null)
                found += Finding(id, "STATE", "$name read-only", "the record says read only, the app does not")
            if (declared || device.readOnly) {
                readOnlyIdentities++
                val p = first()
                if (button(p).let { it is TuneButton.Send || it.onDac() }) found += Finding(id, "STATE", "$name read-only", "button ${button(p)}")
                device.sender.send(p)
                later()
                device.pickerSlots.forEach { device.editor.tapSlot(it); later() }
                device.record?.slots?.user?.forEach { device.renameSlot(it, "DESK"); later() }
                val sent = writes(id, tap.frames)
                if (sent.isNotEmpty()) found += Finding(id, "STATE", "$name read-only",
                    "${sent.size} write frame(s), first ${sent[0].payload.copyOf(8).toHexString()}")
            }
            unplug()
        }
    }

    private var readOnlyIdentities = 0

    /** A few points of a transfer of [n] frames: its start, its inside and its end. */
    private fun points(n: Int) = listOf(0, 1, n / 4, n / 2, 3 * n / 4, n - 2, n - 1).filter { it in 0 until n }.distinct()

    private fun errorShown(p: Profile?) = device.error != null || device.interruptedSend != null || device.state.hub is HubState.Error ||
        p != null && (device.sender.failedFor(p) || button(p).let { it is TuneButton.Failed || it is TuneButton.TapToRead || it is TuneButton.NoDac })

    private suspend fun TestScope.silentCases(id: String, found: MutableList<Finding>) {
        plugIn(id)
        val connect = tap.frames.size
        unplug()
        for (k in points(connect)) {
            plugIn(id, silentAfter = k)
            later(120_000)
            if (device.busy) found += Finding(id, "STATE", "silent during the first read", "still busy 2 min after frame $k of $connect")
            else if (device.snapshot == null && !errorShown(null))
                found += Finding(id, "STATE", "silent during the first read", "no EQ and no error after frame $k of $connect: ${device.state.hub}")
            unplug()
        }
        plugIn(id)
        pickSlot()
        val start = tap.frames.size
        val clean = second()
        device.sender.send(clean)
        later()
        val length = tap.frames.size - start
        unplug()
        for (k in points(length)) {
            plugIn(id)
            pickSlot()
            val p = second()
            tap.silentAfter = tap.frames.size + k
            device.sender.send(p)
            later(120_000)
            val at = "frame $k of $length of the send"
            if (device.busy || device.sender.sendingId != null) found += Finding(id, "STATE", "silent during a send", "still busy 2 min after $at")
            else if (button(p).onDac()) {
                tap.silentAfter = Int.MAX_VALUE
                holds(p, null)?.let { found += Finding(id, "STATE", "silent during a send", "ON DAC after $at, but $it") }
            } else if (!errorShown(p)) found += Finding(id, "STATE", "silent during a send", "${button(p)} and no error after $at")
            unplug()
        }
    }

    /** Frames written past the app, straight into the simulated DAC. */
    private suspend fun otherTool(frames: List<Frame>) = frames.forEach {
        if (it.request) tap.raw.request(it.reportId, it.payload, 1_000) { true } else tap.raw.send(it.reportId, it.kind!!, it.payload)
    }

    private suspend fun TestScope.otherToolCases(id: String, found: MutableList<Finding>) {
        plugIn(id)
        pickSlot()
        fun recorded(p: Profile): List<Frame> {
            val from = tap.frames.size
            device.sender.send(p)
            later()
            return tap.frames.drop(from)
        }
        val a = first()
        val b = second()
        val framesA = recorded(a)
        val framesB = recorded(b)
        // without this the read-only check above could pass on a classifier that calls everything a read
        if (writes(id, framesA).isEmpty()) found += Finding(id, "STATE", "another tool", "no frame of a send counts as a write")
        if (!button(b).onDac()) {
            found += Finding(id, "STATE", "another tool", "the profile did not reach ON DAC: ${button(b)}")
            return unplug()
        }
        // HOLD TO SEND of what the DAC holds reads it again and writes nothing. The gen 1 Moondrops cannot read their coefficients back, so they are written every time.
        val from = tap.frames.size
        val paused = tap.pausedMs
        device.sender.send(b)
        later()
        val again = tap.frames.drop(from)
        val wrote = writes(id, again).size
        repeats += "$id | ${again.size - wrote} | $wrote | ${tap.pausedMs - paused}"
        if (again.isEmpty() || wrote > 0 && record.family != FamilyId.MOONDROP_GEN1 || !button(b).onDac())
            found += Finding(id, "STATE", "HOLD of the EQ on the DAC", "${again.size} frame(s), $wrote of them writes, then ${button(b)}")
        fun behindItsBack(frames: List<Frame>) {
            kotlinx.coroutines.runBlocking { otherTool(frames) }
            later()
        }
        // The next read notices it.
        behindItsBack(framesA)
        device.read()
        later()
        if (device.sender.isOnDac(b)) found += Finding(id, "STATE", "another tool", "still ON DAC after a read")
        // Without a read in between, HOLD TO SEND of the profile the app believes is on the DAC.
        device.sender.send(b)
        later()
        behindItsBack(framesA)
        device.sender.send(b)
        later()
        if (button(b).onDac()) holds(b, null)?.let {
            found += Finding(id, "STATE", "another tool, HOLD again", "ON DAC, but $it")
        }
        // And HOLD TO SEND of a different profile.
        behindItsBack(framesB)
        device.read()
        later()
        behindItsBack(framesA)
        val c = make(listOf(peak(800.0, -5.0), peak(6000.0, -2.0)))
        device.sender.send(c)
        later()
        if (button(c).onDac()) holds(c, null)?.let { found += Finding(id, "STATE", "another tool, then another profile", "ON DAC, but $it") }
        else if (!errorShown(c)) found += Finding(id, "STATE", "another tool, then another profile", "${button(c)} and no error")
        unplug()
    }

    /** A setting changed by another tool, then a tap on the value the page still shows: the DAC has to end on that value. */
    private suspend fun TestScope.settingCases(id: String, found: MutableList<Finding>) {
        plugIn(id)
        pickSlot()
        // A setting that leaves the bus is read again on its return, and a quiet one needs the phone's audio.
        val rows = device.settings.rows.filter { row ->
            row.writeEnabled && !row.reconnectsAfterWrite && !row.quietWrite && !row.confirmRestart && row.id != EditorSetting.TRIM &&
                device.snapshot?.raw?.settings?.get(row.key) != null
        }
        fun held(row: EditorSetting) = device.snapshot?.raw?.settings?.get(row.key)
        fun tap(row: EditorSetting, value: Int): List<Frame> {
            val from = tap.frames.size
            device.settings.writeSetting(row.id, value, confirmed = true) {}
            later()
            return tap.frames.drop(from)
        }
        for (row in rows) {
            val shown = held(row) ?: continue
            val range = if (row.options.isEmpty()) row.min..row.max else row.options.indices
            val other = listOf(shown + 1, shown - 1).firstOrNull { it in range && device.settings.switchesOff(row.id, it) == null } ?: continue
            val change = tap(row, other)
            // Some rows the simulator does not keep: nothing to compare there.
            if (held(row) != other) { settingsSkipped += "$id ${row.id}"; continue }
            tap(row, shown)
            if (held(row) != shown) { settingsSkipped += "$id ${row.id}"; continue }
            kotlinx.coroutines.runBlocking { otherTool(change) }
            later()
            tap(row, shown)
            device.read()
            later()
            settingTaps++
            if (held(row) != shown) found += Finding(id, "STATE", "another tool, setting ${row.id}", "the page shows $shown, the DAC holds ${held(row)}")
        }
        unplug()
    }

    private var settingTaps = 0
    private val settingsSkipped = ArrayList<String>()

    /** The JSON a REPORT carries, out of its link or its file. */
    private fun json(delivery: TesterReport.Delivery): JsonObject = Json.parseToJsonElement(when (delivery) {
        is TesterReport.Delivery.File -> delivery.sanitizedJson
        is TesterReport.Delivery.Url -> {
            val inflater = Inflater(true).apply { setInput(Base64.getUrlDecoder().decode(delivery.url.substringAfter("&d="))) }
            val out = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (!inflater.finished()) {
                val n = inflater.inflate(chunk)
                if (n == 0) break
                out.write(chunk, 0, n)
            }
            out.toString("UTF-8")
        }
    }).jsonObject

    /**
     * A DAC under test: the report it sends after a replug carries the EQ that was sent to it. For a record the test makes TestWatch's calls itself (the app makes them only for an added DAC or with an Android context),
     * so this covers the report, not [SessionActions.watch]; [addedReportCase] goes through that.
     */
    private suspend fun TestScope.reportCase(id: String, found: MutableList<Finding>) {
        plugIn(id)
        pickSlot()
        val usb = route(id).usb!!
        val name = usb.productName ?: record.name
        val who = TestWatch.Id(usb.vid, usb.pid, name)
        TestWatch.useMemory()
        TestWatch.onAdded(null, AddedDac(AddedDac.Kind.WALKPLAY_MAX, usb.vid, usb.pid, name, device.protocol.caps.bands), payload(usb.vid, usb.pid))
        val p = first()
        device.sender.send(p)
        later()
        fun finding(said: String) { found += Finding(id, "STATE", "report", said) }
        if (!button(p).onDac()) {
            finding("the profile did not reach ON DAC: ${button(p)}")
            return unplug()
        }
        TestWatch.onVerifiedSend(null, who, "desk-1", device.snapshot!!)
        TestWatch.onDetached(null, usb.vid, usb.pid, name)
        TestWatch.onConnectRead(null, who, device.snapshot!!, true)
        reportCarries(id, p, usb.vid, usb.pid, name, found)
        TestWatch.useMemory()
        unplug()
    }

    private fun payload(vid: Int, pid: Int) = """{"v":2,"src":"app","usb":{"vid":"%04X","pid":"%04X"},"probe":{"frames":[]},"verify":{}}""".format(vid, pid)

    private fun reportCarries(id: String, p: Profile, vid: Int, pid: Int, name: String, found: MutableList<Finding>) {
        fun finding(said: String) { found += Finding(id, "STATE", "report", said) }
        val delivery = TestWatch.deliveryFor("https://example.invalid/add/", vid, pid, name,
            UnknownReport.Env("desk", "0", 28, "0", "desk"))
        val sent = delivery?.let { json(it)["replug"]?.jsonObject?.get("sent") as? JsonObject }
        if (sent == null) finding("the report has no sent EQ")
        else {
            val bands = sent.getValue("bands").jsonArray.map { it.jsonObject }
            for (b in p.bands) if (bands.none {
                    it.getValue("type").jsonPrimitive.content == b.type.name &&
                        abs(it.getValue("f").jsonPrimitive.double - b.freqHz) <= 1.0 &&
                        abs(it.getValue("g").jsonPrimitive.double - b.gainDb) <= 0.051 && abs(it.getValue("q").jsonPrimitive.double - b.q) <= 0.0051
                }) finding("the report's sent EQ lacks ${line(b)}")
            val preamp = (sent["preampDb"] as? JsonPrimitive)?.doubleOrNull
            if (device.protocol.hasPreamp && (preamp == null || abs(preamp - preampRow(p)) > 0.051))
                finding("the report's sent preamp is $preamp, the editor shows ${preampRow(p)}")
        }
    }

    /** The app's own path, with the simulator's added DAC: ADD, send, unplug, plug in. [SessionActions.watch] makes every TestWatch call. */
    private suspend fun TestScope.addedReportCase(found: MutableList<Finding>) {
        // the identity of DacSimulation's "added-walkplay"
        val added = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, 0x4317, "Kart Aura Pro", 10)
        val before = AddedDacs.list()
        try {
            AddedDacs.set(listOf(added))
            channel = ReleaseChannel.RELEASE
            Proven.releaseChannel = channel
            TestWatch.useMemory()
            TestWatch.onAdded(null, added, payload(added.vid, added.pid))
            tap = Tap(assertNotNull(DacSimulation.open("added-walkplay", catalog), "added-walkplay"), listOf(added))
            start("added-walkplay", cable = tap)
            later()
            val p = first()
            device.sender.send(p)
            later()
            if (!button(p).onDac()) found += Finding("added-walkplay", "STATE", "report", "the profile did not reach ON DAC: ${button(p)}")
            else {
                app.simulate(TransportKind.USB_HID, emptyList())
                later()
                tap.attach(app)
                later()
                reportCarries("added-walkplay", p, added.vid, added.pid, added.name, found)
            }
            TestWatch.useMemory()
            unplug()
        } finally {
            AddedDacs.set(before)
        }
    }

    private val repeats = ArrayList<String>()

    @Test fun readOnlySilenceAnotherToolAndTheReport() = wiring {
        val found = ArrayList<Finding>()
        entries.forEach {
            readOnlyCases(it.id, found)
            silentCases(it.id, found)
            otherToolCases(it.id, found)
            settingCases(it.id, found)
            reportCase(it.id, found)
        }
        if (only == null) addedReportCase(found)
        println("STATE: ${entries.size} record(s), $readOnlyIdentities read-only identities")
        println("Settings changed by another tool, then tapped: $settingTaps, not kept by the simulator: $settingsSkipped")
        println("HOLD of the EQ on the DAC: record | read queries | writes | ms of the driver's own pauses, without the USB")
        repeats.forEach(::println)
        verdict("STATE", found)
    }

    // ---- 3. bytes of the read replies ---------------------------------------------------------------------------------------------------

    /** Every reply to [target] has [value] at [byte], as a unit of another firmware would answer. */
    private class Bender(private val raw: ReportLink) : ReportLink by raw {
        val asked = LinkedHashMap<String, Pair<ByteArray, ByteArray>>()
        var target: String? = null
        var byte = 0
        var value = 0

        override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
            val key = "$reportId:" + payload.toHexString()
            fun bend(reply: ByteArray) =
                if (key != target || byte >= reply.size) reply else reply.copyOf().also { it[byte] = value.toByte() }
            val reply = raw.request(reportId, payload, timeoutMs) { matches(bend(it)) }
            if (target == null) asked[key] = payload.copyOf() to reply.copyOf()
            return bend(reply)
        }
    }

    /** Which reply it is (its command), and the bytes the maker's protocol defines as command (with its read marker), length or index. */
    private fun shape(family: FamilyId, reply: ByteArray): Pair<Int, Set<Int>> {
        fun at(i: Int) = reply[i].toInt() and 255
        return when (family) {
            // 80 = read, command, length, byte 3, band index
            FamilyId.WALKPLAY, FamilyId.MOONDROP -> at(1) to if (at(1) == 0x09) setOf(0, 1, 2, 4) else setOf(0, 1, 2)
            // BB = read, 0B, 00 00, command, length, band or slot index
            FamilyId.FIIO -> at(4) to if (at(4) == 0x15 || at(4) == 0x30) setOf(0, 4, 5, 6) else setOf(0, 4, 5)
            // register, three zeros, command: one layout for every register
            FamilyId.KTMICRO -> 0 to setOf(0, 4)
            // 00, length, 00, command, flag (read reply), ..., band number as an int32 at 13
            FamilyId.MOONDROP_GEN1 -> at(3) to if (at(3) == 0xDD) setOf(1, 3, 4, 13, 14, 15, 16) else setOf(1, 3, 4)
            // 77, command, slot, band
            FamilyId.FOSI -> at(1) to setOf(1, 2, 3)
        }
    }

    private suspend fun TestScope.byteCases(id: String, bytes: MutableList<Byte0>) {
        plugIn(id)
        val bound = catalog.bind(id, channel)
        val family = bound.record.family
        val bender = Bender(tap.raw)
        val driver = Families[family]
        suspend fun read(): Any? = try {
            driver.openSession(bound, DeviceLink.UsbHid(bender)).readState().let { Triple(it.bands, it.preampDb, it.playback) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val clean = read()
        if (clean == null || bender.asked.isEmpty()) {
            unreadable += id
            return unplug()
        }
        // one layout per command, except KT Micro where each register holds other things
        val kinds = bender.asked.entries.groupBy { if (family == FamilyId.KTMICRO) it.value.second[0].toInt() and 255 else shape(family, it.value.second).first }
        for ((kind, requests) in kinds) for (request in listOf(requests.first(), requests.last()).distinctBy { it.key }) {
            val reply = request.value.second
            val allowed = shape(family, reply).second
            val used = reply.indexOfLast { it.toInt() != 0 }
            for (i in reply.indices) {
                if (i in allowed) continue
                val was = reply[i].toInt() and 255
                // past the last byte that says something, one other value is enough to see a comparison
                val others = if (i > used + 4) listOf(0x32) else listOf(was xor 1, (was + 1) and 255, 0x32, 0x00, 0xFF, was xor 0x80).distinct().filter { it != was }
                bender.target = request.key
                bender.byte = i
                val failed = ArrayList<Int>()
                var changes = false
                for (v in others) {
                    bender.value = v
                    val got = read()
                    reads++
                    if (got == null) failed += v else if (got != clean) changes = true
                }
                // a byte some other value of which gives another EQ is a value, with its own range check
                if (failed.isNotEmpty() && !changes)
                    bytes += Byte0(id, "%s %02X byte %d".format(family.name, shape(family, reply).first, i), was, failed.size == others.size)
            }
            bender.target = null
        }
        unplug()
    }

    /** One byte of one reply of which no other value gives an EQ: some or all are refused. */
    private class Byte0(val id: String, val where: String, val was: Int, val every: Boolean)

    private var reads = 0
    private val unreadable = ArrayList<String>()

    @Test fun replyBytesComparedWithAConstant() = wiring {
        val bytes = ArrayList<Byte0>()
        entries.forEach { byteCases(it.id, bytes) }
        println("BYTES: ${entries.size} record(s), $reads bent reads")
        println("reply and byte | value | refused | records")
        bytes.groupBy { it.where }.forEach { (where, rows) ->
            println("$where | ${rows.map { "%02X".format(it.was) }.distinct().joinToString("/")} | " +
                "${if (rows.all { it.every }) "every other value" else "some other values"} | ${rows.map { it.id }.distinct().joinToString(" ")}")
        }
        assertEquals(emptyList<String>(), unreadable, "no read through the session")
        val fresh = bytes.filter { b -> KNOWN_BYTES[b.where]?.let { it.records == null || b.id in it.records } != true }
            .map { "${it.id} ${it.where}" }.distinct()
        // a parser is shared by a family: one record alone cannot say which entry went stale
        val seen = bytes.map { it.where to it.id }.toSet()
        val gone = if (only != null) emptyList() else KNOWN_BYTES.entries.flatMap { (where, known) ->
            if (known.records == null) listOfNotNull(where.takeIf { w -> seen.none { it.first == w } })
            else known.records.filter { where to it !in seen }.map { "$it $where" }
        }
        KNOWN_BYTES.filterKeys { where -> bytes.any { it.where == where } }.forEach { (where, known) -> println("known: $where: ${known.why}") }
        assertTrue(fresh.isEmpty() && gone.isEmpty(), "new (${fresh.size}): $fresh\nno longer seen: $gone")
    }

    // ---- 4. channels ----------------------------------------------------------------------------------------------------------------------

    private fun repoFile(path: String) = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, path) }.first { it.isFile }

    private fun raw(id: String) = Json.parseToJsonElement(repoFile("devices/$id.json").readText()).jsonObject

    /** Why the record holds [name] (a filter type or a settings row) back from a channel, or null. */
    private fun reason(id: String, name: String): String? {
        val peq = catalog.record(id).peq
        val held = (raw(id)["peqMetadata"]?.jsonObject?.get("value")?.jsonObject?.get("heldTypes") as? JsonObject)?.keys.orEmpty()
        return if (name in held) "heldTypes"
        else peq.unknown.firstOrNull { name in it }?.let { "unknown: $it" }
            ?: peq.appPolicy.firstOrNull { name in it.key || name in it.value }?.let { "appPolicy: ${it.key}" }
    }

    @Test fun releaseOffersWhatTheReviewBuildOffers() {
        val found = ArrayList<Finding>()
        val explained = ArrayList<String>()
        for (entry in entries) {
            val id = entry.id
            val released = channelOf(id)
            fun specs(channel: ReleaseChannel) = Proven.asReleaseChannel(channel) {
                val editors = DeviceEditors(catalog, channel)
                val routes = listOf("usb-hid") + if (entry.id == "fosi-audio-ds3") listOf("usb-hid-uac1") else emptyList()
                routes.associateWith { editors[id, it] }
            }
            val review = specs(ReleaseChannel.REVIEW)
            val release = specs(released)
            for ((route, perf) in review) {
                val public = release.getValue(route)
                val pairs = listOf("type" to (perf.caps.types.map { it.name }.toSet() to public.caps.types.map { it.name }.toSet()),
                    "row" to (perf.settings.map { it.id }.toSet() to public.settings.map { it.id }.toSet()),
                    "info" to (perf.info.map { it.id }.toSet() to public.info.map { it.id }.toSet()))
                for ((what, sets) in pairs) for (name in (sets.first - sets.second) + (sets.second - sets.first)) {
                    val side = if (name in sets.first) "review build only" else "$released only"
                    val why = reason(id, name)
                    if (why == null) found += Finding(id, "CHANNEL", "$what $name", "$side ($route), the record does not say why")
                    else explained += "$id $what $name: $side, $why"
                }
                fun writable(spec: DeviceEditorSpec) = spec.settings.filter { it.writeEnabled }.map { it.id }.toSet()
                for (name in (writable(perf) - writable(public)).filter { row -> public.settings.any { it.id == row } }) {
                    val why = reason(id, name)
                    if (why == null) found += Finding(id, "CHANNEL", "write $name", "writable in the review build only ($route), the record does not say why")
                    else explained += "$id write $name: review build only, $why"
                }
                if (perf.caps.copy(types = emptySet()) != public.caps.copy(types = emptySet()))
                    found += Finding(id, "CHANNEL", "limits", "review ${perf.caps}, $released ${public.caps} ($route)")
                if (perf.preampMin..perf.preampMax != public.preampMin..public.preampMax || perf.hasPreamp != public.hasPreamp)
                    found += Finding(id, "CHANNEL", "preamp", "review ${perf.preampMin}..${perf.preampMax}, $released ${public.preampMin}..${public.preampMax} ($route)")
            }
        }
        explained.forEach(::println)
        entries.filter { channelOf(it.id) != ReleaseChannel.RELEASE }.forEach { println("${it.id}: not on the release channel, compared with ${channelOf(it.id)}") }
        println("CHANNEL: ${entries.size} record(s)")
        verdict("CHANNEL", found)
    }

    // ---- 5. origins -------------------------------------------------------------------------------------------------------------------------

    private val runName = Regex("""\d{4}-\d{2}-\d{2}-([a-z0-9]+(?:-[a-z0-9]+)*?)-\d{2}(?!\d)""")

    /** Every limit and law of [id] that has no origin of its own: "none" (the app takes a default), "template" (never measured here) or "sibling" (another record's run). */
    private fun origins(id: String): List<String> {
        val record = catalog.record(id)
        val stored = record.peq.stored
        val acoustic = record.peq.acoustic
        val wire = record.peq.wireEncoding
        val spec = Proven.asReleaseChannel(ReleaseChannel.REVIEW) { DeviceEditors(catalog, ReleaseChannel.REVIEW)[id] }
        val shelves = spec.caps.types.any { it.isShelf }
        val ids = catalog.entries.map { it.id }.toSet()
        /** name to (value or null when absent, whether its absence counts) */
        val laws = listOf<Triple<String, SourcedLimit<*>?, Boolean>>(
            Triple("stored.bands", stored.bands, true), Triple("stored.freqHz", stored.freqHz, true), Triple("stored.gainDb", stored.gainDb, true),
            Triple("stored.q", stored.q, true), Triple("stored.types", stored.types, true), Triple("stored.shelfGainDb", stored.shelfGainDb, false),
            Triple("stored.shelfQ", stored.shelfQ, false), Triple("stored.preamp", stored.preamp, spec.hasPreamp),
            Triple("stored.preampWholeDb", stored.preampWholeDb, false),
            Triple("acoustic.dspExecution", acoustic.dspExecution, true), Triple("acoustic.qScale", acoustic.qScale, false),
            Triple("acoustic.shelfForm", acoustic.shelfForm, shelves), Triple("acoustic.designRateHz", acoustic.designRateHz, false),
            Triple("acoustic.curveRateHz", acoustic.curveRateHz, true), Triple("acoustic.preampInFront", acoustic.preampInFront, spec.hasPreamp),
            Triple("wireEncoding.wrapQ30", wire.wrapQ30, false), Triple("wireEncoding.shelfQScale", wire.shelfQScale, shelves),
            Triple("wireEncoding.shelfGainScale", wire.shelfGainScale, false), Triple("wireEncoding.qShelfFallback", wire.qShelfFallback, false),
            Triple("wireEncoding.qHighShelfFallback", wire.qHighShelfFallback, false), Triple("wireEncoding.preampScale", wire.preampScale, spec.hasPreamp),
        ) + record.settings.map { Triple("settings.${it.id}", it.storedWritable, true) }
        return laws.mapNotNull { (name, law, needed) ->
            if (law == null) return@mapNotNull if (needed) "$name: none" else null
            val runs = runName.findAll(law.evidence).map { it.groupValues[1] }.toSet()
            when {
                law.origin == LimitOrigin.UNVERIFIED_TEMPLATE -> "$name: template"
                id !in runs && runs.any { it in ids } -> "$name: sibling (${runs.filter { it in ids }.joinToString()})"
                else -> null
            }
        }
    }

    @Test fun everyLimitAndSoundLawHasItsOwnOrigin() {
        println("ORIGIN: none = no value in the record, the app takes a default; template = unverified_template; sibling = another record's run")
        val listed = entries.associate { it.id to origins(it.id) }
        listed.forEach { (id, rows) ->
            println("$id (${rows.size})")
            rows.groupBy { it.substringAfter(": ") }.forEach { (kind, of) -> println("  $kind: ${of.joinToString { it.substringBefore(": ") }}") }
        }
        if (only != null) assertEquals(emptyList(), listed.getValue(only), "$only: limits or sound laws without an origin of their own")
    }

    // ---- 6. MAX VOLUME ----------------------------------------------------------------------------------------------------------------------

    /** The WalkPlay preamp frames among [frames]: where each sits in the send, and the whole dB of its register. */
    private fun preampFrames(frames: List<Frame>) = frames.mapIndexedNotNull { i, f ->
        val p = f.payload
        // 01 = write, 03 = global gain (PROTOCOL.md, WalkPlay); the app's tests do not see the family modules
        if (!f.request && p[0].toInt() == 0x01 && p[1].toInt() == 0x03) i to p[4].toInt() else null
    }

    private val trimRows = ArrayList<String>()
    private var trimDacs = 0

    private suspend fun TestScope.trimCases(id: String, found: MutableList<Finding>) {
        plugIn(id)
        if (!device.protocol.takesVolumeTrim) return unplug()
        trimDacs++
        pickSlot()
        val target = device.protocol
        val floor = target.preampMin.toInt()
        val step = target.trimStep
        val scale = record.peq.wireEncoding.preampScale?.value ?: 1.0
        /** What a send wrote: the played dB of the last preamp frame and its place among the frames. */
        class Sent(val played: Double, val register: Int, val at: Int, val of: Int)
        /** The dB the register stands above what plays: the DAC's own cut under a boost and the cut band in front of the filters (`acoustic.ownCut`, the Protocol Max), from the registers the DAC holds. */
        fun lift(): Int {
            val own = record.peq.acoustic.ownCut?.value ?: return 0
            val held = ram(target.caps.bands).dropLast(1)
            val reference = if (id == "trn-black-pearl") -8 else 0
            val shelfStep = if (id == "epz-tp35-pro") 128 else 256
            return reference + (if (held.any { it[2] > own.aboveDb * 256 }) own.db else 0) + (held.first().takeIf { it[0] == 23500 && it[2] < 0 }?.let { -it[2] / shelfStep } ?: 0)
        }
        fun sent(from: Int): Sent? {
            val frames = tap.frames.drop(from)
            if (id == "nicehck-octave") {
                // Check the ten actual offset bytes and the independent output trim.
                val rows = frames.withIndex().filter { (_, f) ->
                    !f.request && f.payload[0].toInt() == 1 && f.payload[1].toInt() == 9
                }
                if (rows.isEmpty()) return null
                val last = rows.last()
                val offset = last.value.payload[34].toInt()
                val bank = rows.takeLast(10).map { it.value.payload }
                check(bank.map { it[4].toInt() } == (0..9).toList())
                check(bank.all { it[34].toInt() == offset && it[35].toInt() == 32 })
                check(preampFrames(frames).last().second == 0)
                val boost = bank.any { ((it[31].toInt() and 255) or (it[32].toInt() shl 8)) > 256 }
                return Sent(offset / scale - (if (boost) 5 else 0), offset, last.index, frames.size)
            }
            return preampFrames(frames).lastOrNull()?.let { (at, register) ->
                val reference = if (id == "epz-tp35-pro") -1 else 0
                if (id == "epz-tp35-pro") check(register in -31..-1)
                Sent((register - reference) / scale - lift(), register, at, frames.size)
            }
        }
        fun setCut(cut: Int): Pair<SettingWriteOutcome?, Sent?> {
            val from = tap.frames.size
            var outcome: SettingWriteOutcome? = null
            device.settings.writeSetting(EditorSetting.TRIM, cut) { outcome = it }
            later()
            return outcome to sent(from)
        }
        /** Unplug the DAC and plug it back: the next read has no send of this app behind it. */
        fun replug() {
            app.simulate(TransportKind.USB_HID, emptyList())
            later()
            tap.attach(app)
            later()
            pickSlot()
        }
        val row = device.settings.rows.singleOrNull { it.id == EditorSetting.TRIM }
        if (row == null || !row.writeEnabled || row.min != floor || row.max != 0 || row.step != step)
            found += Finding(id, "TRIM", "row", "MAX VOLUME row: $row")

        fun boost(freq: String = "1000") = typed(Row(FilterType.PEAK, freq, "6"))
        /** AUTO with a boost that leaves less than the cut before the floor. */
        fun deep() = typed(Row(FilterType.PEAK, "1000", "10"), Row(FilterType.PEAK, "1000", "2"))
        val cases = listOf<Triple<String, Int, () -> Profile>>(
            Triple("MANUAL -4 with a boost", -10) { typed(Row(FilterType.PEAK, "1000", "3"), preamp = "-4") },
            Triple("AUTO with a boost", -10) { boost() },
            // another frequency: the same EQ again would not be written
            Triple("AUTO with a boost, a deeper cut", -20) { boost("2000") },
            Triple("AUTO, the floor eats the cut", -20, ::deep),
        )
        for ((name, cut, make) in cases) {
            fun fail(said: String) { found += Finding(id, "TRIM", name, said) }
            val p = make()
            val from = tap.frames.size
            device.sender.send(p)
            later()
            val plain = sent(from)
            if (!button(p).onDac() || plain == null) { fail("without a cut: ${button(p)}"); continue }
            val own = plain.played.toInt()
            val shown = preampRow(p)
            val under = maxOf(floor, minOf(0, own) + cut)

            val (on, cutSent) = setCut(cut)
            if (on != SettingWriteOutcome.Verified) fail("MAX VOLUME $cut: $on")
            if (cutSent?.played != under.toDouble()) fail("MAX VOLUME $cut: the preamp frame plays ${cutSent?.played}, $under expected")
            if (device.trims.of(target) != cut) fail("kept ${device.trims.of(target)}, $cut expected")
            if (!button(p).onDac()) fail("not ON DAC under the cut: ${button(p)}")
            if (preampRow(p) != shown) fail("the PREAMP row moved from $shown to ${preampRow(p)}")

            replug()
            if (!button(p).onDac()) fail("not ON DAC after a replug: ${button(p)}")
            val cold = (device.snapshot?.importExact() as? DacImport.Ready)?.eq
            // the loudest preamp that writes the same register: the profile's own, or floor less cut where the floor ate some of it
            val back = if (own + cut >= floor) own else floor - cut
            if (cold == null) fail("the cold read cannot be opened: ${device.snapshot?.raw?.importIssues}")
            else {
                if (cold.preampDb != back.toDouble()) fail("the cold read gives preamp ${cold.preampDb}, $back expected")
                p.bands.filter { it.enabled }.firstOrNull { b -> cold.bands.none { sameBand(b, it) } }?.let { fail("the cold read lacks ${line(it)}") }
            }

            val (off, zeroSent) = setCut(0)
            if (off != SettingWriteOutcome.Verified) fail("MAX VOLUME 0: $off")
            // the profile linked to the DAC is sent again, so its own preamp comes back, not the one read at the floor
            if (zeroSent?.played != own.toDouble()) fail("MAX VOLUME 0: the preamp frame plays ${zeroSent?.played}, $own expected")
            if (!button(p).onDac()) fail("not ON DAC with the cut at 0: ${button(p)}")
            trimRows += "$id | $name | $own (register ${plain.register}) | $cut | ${cutSent?.played} (register ${cutSent?.register}, frame ${cutSent?.at} of ${cutSent?.of}) " +
                "| ${cold?.preampDb} | ${zeroSent?.played} (register ${zeroSent?.register}, frame ${zeroSent?.at} of ${zeroSent?.of})"
        }

        // A cut off the DAC's own steps is not sent.
        if (step > 1) {
            val from = tap.frames.size
            val (outcome, frame) = setCut(-7)
            if (outcome == SettingWriteOutcome.Verified || frame != null || device.trims.of(target) != 0)
                found += Finding(id, "TRIM", "a cut off the grid", "$outcome, ${tap.frames.size - from} frames, preamp ${frame?.played}, kept ${device.trims.of(target)}")
        }

        // A cut remembered while the DAC was written without it (another tool, a reset): the read is what the DAC holds, never a raised preamp, and nothing
        // makes the DAC louder. Above the cut the register proves the cut is not there and the row says 0. At or below the cut the register alone proves
        // nothing: only the read-back of a send verified under the cut comes back without it.
        for ((name, freq, preamp, row) in listOf(Uncut("written without the cut, above it", "500", -4, 0), Uncut("written without the cut, below it", "700", -12, -10))) {
            fun fail(said: String) { found += Finding(id, "TRIM", name, said) }
            device.trims.set(target, 0)
            replug()
            val p = typed(Row(FilterType.PEAK, freq, "-2"), preamp = "$preamp")
            device.sender.send(p)
            later()
            device.trims.set(target, -10)
            replug()
            val read = (device.snapshot?.importExact() as? DacImport.Ready)?.eq?.preampDb
            if (read != preamp.toDouble() || button(p).onDac()) fail("preamp $read, $preamp expected, ${button(p)}")
            val shownRow = device.settings.values[EditorSetting.TRIM]?.value
            if (shownRow != row) fail("the MAX VOLUME row says $shownRow, $row expected")
            val (zero, louder) = setCut(0)
            if (zero == SettingWriteOutcome.Verified || louder != null) fail("MAX VOLUME 0: $zero, the preamp frame plays ${louder?.played}")
            if (device.trims.of(target) != -10) fail("kept ${device.trims.of(target)}, -10 expected")
            // the next send brings the cut back
            val from = tap.frames.size
            device.sender.send(p)
            later()
            val again = sent(from)
            val under = maxOf(floor, preamp - 10)
            if (again?.played != under.toDouble() || device.settings.values[EditorSetting.TRIM]?.value != -10)
                fail("HOLD TO SEND plays ${again?.played}, $under expected, the row says ${device.settings.values[EditorSetting.TRIM]?.value}")
        }
        device.trims.set(target, 0)
        unplug()
    }

    private data class Uncut(val name: String, val freq: String, val preamp: Int, val row: Int)

    @Test fun maxVolumeOnEveryDacThatHasIt() = wiring {
        val found = ArrayList<Finding>()
        entries.forEach { trimCases(it.id, found) }
        println("MAX VOLUME: ${entries.size} record(s), $trimDacs with the row")
        println("record | profile | own preamp | cut | sent under the cut | cold read | sent at 0")
        trimRows.forEach(::println)
        if (only == null) assertTrue(trimDacs > 0, "no DAC has MAX VOLUME")
        verdict("TRIM", found)
    }

    // ---- 7. A/B -----------------------------------------------------------------------------------------------------------------------------

    private val abRows = ArrayList<String>()

    private fun command(f: Frame, cmd: Int) = !f.request && f.payload[0] == 1.toByte() && f.payload[1] == cmd.toByte()
    private fun saves(frames: List<Frame>) = frames.count { command(it, 0x01) }

    /** A frame as hex, without the zeros that pad it. */
    private fun short(f: Frame) = f.payload.copyOf(f.payload.indexOfLast { it.toInt() != 0 } + 1).toHexString()

    /** What the simulated DAC holds right now, asked past the app: per band the registers (frequency, Q, gain, type), then the preamp register. */
    private fun ram(bands: Int): List<List<Int>> = kotlinx.coroutines.runBlocking {
        suspend fun ask(vararg head: Int): IntArray {
            val request = ByteArray(63).also { out -> head.forEachIndexed { i, b -> out[i] = b.toByte() } }
            return tap.raw.request(75, request, 1_000) { true }.map { it.toInt() and 255 }.toIntArray()
        }
        List(bands) { i ->
            val r = ask(0x80, 0x09, 0x00, 0x00, i)
            listOf(r[27] + 256 * r[28], r[29] + 256 * r[30], (r[31] + 256 * r[32]).toShort().toInt(), r[33])
        } + listOf(listOf(ask(0x80, 0x03)[4].toByte().toInt()))
    }

    private fun flat(a: List<List<Int>>, b: List<List<Int>>) = a.size == b.size && a.last() == b.last() &&
        a.dropLast(1).zip(b.dropLast(1)).all { (was, now) -> now[2] == 0 && now[0] == was[0] && now[3] !in setOf(4, 5) }

    private suspend fun TestScope.abCases(id: String, found: MutableList<Finding>) {
        val bound = catalog.bind(id, channelOf(id))
        val latch = assertNotNull(bound.record.ab.latch, "$id: A/B without ab.latch")
        // Measured on the unit: 1-3 % of the band writes are lost (run 2026-12-23-truthear-keyx-02-mac-law).
        val losesFrames = id == "truthear-keyx"
        val units = mutableMapOf<String, NativePort>()
        fun dac() = units.getValue(id) as SimWalkPlay
        fun fail(case: String, said: String) { found += Finding(id, "AB", case, said) }
        fun check(case: String, ok: Boolean, said: () -> String) { if (!ok) fail(case, said()) }
        plugIn(id, units = units)
        pickSlot()
        val types = device.protocol.caps.types
        val rows = listOfNotNull(Row(FilterType.PEAK, "200", "-3"), Row(FilterType.LOW_SHELF, "105", "4", "0.7"),
            Row(FilterType.HIGH_SHELF, "8000", "-2", "0.7"),
            Row(FilterType.LOW_PASS, "16000", q = "0.7").takeIf { bound.abFlattensPass && it.type in types },
            Row(FilterType.HIGH_PASS, "25", q = "0.7").takeIf { bound.abFlattensPass && it.type in types })
        val p = typed(*rows.toTypedArray(), preamp = "-8")
        val bands = device.protocol.caps.bands

        fun hold(profile: Profile = p) {
            device.sender.send(profile)
            later()
        }
        /** A tap on A/B and everything the app put on the wire for it, with the driver's own pauses. */
        fun tapAb(on: Profile = p): Pair<List<Frame>, Long> {
            val from = tap.frames.size
            val paused = tap.pausedMs
            device.sender.toggleAb(on)
            later()
            return tap.frames.drop(from) to tap.pausedMs - paused
        }
        /** Only band frames, the latch where the record asks for it, and band reads. */
        fun onlyRam(case: String, frames: List<Frame>) {
            val others = frames.filter { if (it.request) it.payload[1] != 9.toByte() else !command(it, 0x09) && !(latch && command(it, 0x0A)) }
            check(case, others.isEmpty()) { "a frame that is no RAM frame: ${others.map(::short)}" }
            check(case, frames.count { command(it, 0x0A) } == if (latch) 1 else 0) { "${frames.count { command(it, 0x0A) }} latch frames" }
        }
        /** The unit loses its power: the app reads the DAC it then finds. */
        fun powerCycle() {
            app.simulate(TransportKind.USB_HID, emptyList())
            later()
            dac().replug()
            tap.attach(app)
            later()
            pickSlot()
        }

        hold()
        if (!button(p).onDac() || !device.sender.canAb(p)) {
            fail("the button", "${button(p)}, A/B ${device.sender.canAb(p)}")
            return unplug()
        }
        val a = ram(bands)

        // B and back
        val (toB, msB) = tapAb()
        check("B", device.sender.bypassed) { "the button is not on B: ${device.sender.failure}" }
        check("B", flat(a, ram(bands))) { "the DAC holds ${ram(bands)}, A was $a" }
        onlyRam("B", toB)
        val (toA, msA) = tapAb()
        check("back to A", !device.sender.bypassed && ram(bands) == a) { "the DAC holds ${ram(bands)}, A was $a; ${device.sender.abRestoreFailure}" }
        onlyRam("back to A", toA)
        // without the latch each band plays as it lands: boosts leave first and come back last
        fun boosts(frames: List<Frame>) = frames.filter { command(it, 0x09) }.map { f ->
            val was = a[f.payload[4].toInt()]
            was[2] > 0 && was[3] !in setOf(4, 5)
        }
        if (!latch) {
            check("boosts leave first", boosts(toB) == boosts(toB).sortedDescending()) { "towards B: ${boosts(toB)}" }
            check("boosts come back last", boosts(toA) == boosts(toA).sorted()) { "back to A: ${boosts(toA)}" }
        }
        abRows += "$id | to B: ${msB} ms of the driver's own pauses, ${toB.count { !it.request }} frames, ${toB.count { it.request }} reads | back: ${msA} ms"
        for ((name, frames) in listOf("B" to toB, "A" to toA)) frames.forEach { abRows += "$id | $name | ${if (it.request) "ask " else "tx  "}${short(it)}" }
        powerCycle()
        check("power cycle after A", ram(bands) == a && button(p).onDac()) { "the DAC holds ${ram(bands)}: ${button(p)}" }

        // B, then the power is cut
        tapAb()
        powerCycle()
        check("unplug during B", !device.sender.bypassed && device.state.ab == AbState.Idle) { "still on B: ${device.state.ab}" }
        check("unplug during B", ram(bands) == a && button(p).onDac()) { "the DAC wakes with ${ram(bands)}: ${button(p)}" }
        check("unplug during B", device.sender.abRestoreFailure == UiText.res(R.string.reason_dac_detached)) { "the line is ${device.sender.abRestoreFailure}" }
        device.sender.dismissAbRestoreFailure()

        // the app left (screen off too: onStop)
        tapAb()
        device.sender.onStop()
        later()
        check("app left", !device.sender.bypassed && ram(bands) == a) { "the DAC holds ${ram(bands)}" }
        device.sender.onResume()

        // a second DAC on a hub: the app lets go of both, the first keeps its power and B stays in its RAM
        fun see(vararg endpoints: AttachedEndpoint) {
            app.simulate(TransportKind.USB_HID, endpoints.toList())
            later()
        }
        tapAb()
        val one = tap.endpoint
        see(one, one.copy(id = PhysicalEndpointId("second-dac")))
        check("a second DAC during B", device.state.hub is HubState.Ambiguous) { "${device.state.hub}" }
        see(one)
        pickSlot()
        check("a second DAC during B", device.snapshot != null && flat(a, ram(bands))) { "${device.state.hub}; the DAC holds ${ram(bands)}" }
        fun nothingSaves(case: String) {
            val from = tap.frames.size
            device.settings.rows.firstOrNull { it.id == "mic" && it.writeEnabled }?.let { mic ->
                val now = device.snapshot?.raw?.settings?.get(mic.key) ?: return@let
                device.settings.writeSetting(mic.id, if (now < mic.max) now + 1 else now - 1, confirmed = true) {}
                later()
            }
            if (device.protocol.takesVolumeTrim) {
                check(case, device.settings.trimNeedsSend()) { "MAX VOLUME would send what was read" }
                device.settings.writeSetting(EditorSetting.TRIM, -10) {}
                later()
            }
            val sent = tap.frames.drop(from).filter { !it.request }
            check(case, sent.isEmpty()) { "${sent.map(::short)} left" }
        }
        nothingSaves("a setting after a second DAC")
        hold()
        check("HOLD TO SEND after a second DAC", button(p).onDac() && ram(bands) == a) { "${button(p)}, the DAC holds ${ram(bands)}" }
        powerCycle()
        check("power cycle after a second DAC", ram(bands) == a && button(p).onDac()) { "the DAC holds ${ram(bands)}: ${button(p)}" }
        device.sender.dismissAbRestoreFailure()

        // settings: first without B, so that "nothing left" means something
        val settings = device.settings.rows.filter { it.writeEnabled && !it.reconnectsAfterWrite && !it.quietWrite && !it.confirmRestart && it.id != EditorSetting.TRIM }
        fun other(row: EditorSetting): Int? {
            val now = device.snapshot?.raw?.settings?.get(row.key) ?: return null
            val range = if (row.options.isEmpty()) row.min..row.max else row.options.indices
            return listOf(now + 1, now - 1).firstOrNull { it in range && device.settings.switchesOff(row.id, it) == null }
        }
        fun tapSetting(row: String, value: Int): List<Frame> {
            val from = tap.frames.size
            device.settings.writeSetting(row, value, confirmed = true) {}
            later()
            return tap.frames.drop(from).filter { !it.request }
        }
        var written = 0
        for (row in settings) {
            val value = other(row) ?: continue
            val was = requireNotNull(device.snapshot?.raw?.settings?.get(row.key))
            tapAb()
            val during = tapSetting(row.id, value)
            check("setting ${row.id} during B", during.isEmpty()) { "${during.map(::short)} left while B played" }
            // past the app's own refusal, as a tap that was already queued would go
            val queued = runCatching { device.scope.async { device.hub.settings.write(row.key, value, device.connectionEpoch, explicitUserAction = true) } }
            val from = tap.frames.size
            later()
            check("setting ${row.id} queued during B", tap.frames.drop(from).none { !it.request }) { "${tap.frames.drop(from).map(::short)} left while B played" }
            queued.getOrNull()?.cancel()
            tapAb()
            val after = tapSetting(row.id, value)
            check("setting ${row.id} on A", after.isNotEmpty()) { "the same tap writes nothing on A either" }
            if (after.isNotEmpty()) written++
            abRows += "$id | setting ${row.id} on A: ${after.joinToString { short(it) }} | during B: nothing"
            tapSetting(row.id, was)
        }
        check("settings", written == settings.count { device.snapshot?.raw?.settings?.get(it.key) != null }) { "$written of ${settings.size} rows were tried" }
        // a tap still in its 300 ms when A/B is tapped
        settings.firstOrNull { it.id == "mic" }?.let { mic ->
            val value = other(mic) ?: return@let
            val from = tap.frames.size
            device.settings.writeSetting(mic.id, value, confirmed = true) {}
            flush()
            device.sender.toggleAb(p)
            later()
            // the app is busy until the setting has gone, so the tap on A/B does nothing and the setting saves A
            val sent = tap.frames.drop(from)
            check("setting waiting when A/B is tapped", !device.sender.bypassed && saves(sent) == 1) { "B ${device.sender.bypassed}, sent ${sent.map(::short)}" }
            powerCycle()
            check("setting waiting when A/B is tapped", ram(bands) == a) { "after a power cycle the DAC holds ${ram(bands)}" }
        }
        // MAX VOLUME sends the whole EQ and saves it
        if (device.protocol.takesVolumeTrim) {
            tapAb()
            val sent = tapSetting(EditorSetting.TRIM, -10)
            check("MAX VOLUME during B", sent.isEmpty()) { "${sent.map(::short)} left while B played" }
            tapAb()
            // and B under a cut leaves the preamp register, the cut in it, alone
            tapSetting(EditorSetting.TRIM, -10)
            val cut = ram(bands)
            check("MAX VOLUME", cut.last() != a.last() && device.sender.canAb(p)) { "no cut on the DAC (${cut.last()}), A/B ${device.sender.canAb(p)}" }
            val (under, _) = tapAb()
            check("B under MAX VOLUME", ram(bands).last() == cut.last()) { "preamp register ${ram(bands).last()}, ${cut.last()} before" }
            onlyRam("B under MAX VOLUME", under)
            tapAb()
            check("back under MAX VOLUME", ram(bands) == cut) { "the DAC holds ${ram(bands)}, $cut before B" }
            tapSetting(EditorSetting.TRIM, 0)
        }

        // a band frame that never arrives
        if (losesFrames) {
            fun band(i: Int): (ByteArray) -> Boolean = { it[0] == 1.toByte() && it[1] == 9.toByte() && it[4] == i.toByte() }
            fun once(i: Int) {
                var left = 1
                tap.lost = { band(i)(it) && left-- > 0 }
            }
            once(1)
            val (again, _) = tapAb()
            check("one frame lost towards B", device.sender.bypassed && flat(a, ram(bands))) { "${device.sender.failure}; the DAC holds ${ram(bands)}" }
            check("one frame lost towards B", again.count { command(it, 0x09) } == toB.count { command(it, 0x09) } + 1) { "${again.map(::short)}" }
            onlyRam("one frame lost towards B", again)
            once(1)
            val (back, _) = tapAb()
            check("one frame lost on the way back", !device.sender.bypassed && ram(bands) == a) { "the DAC holds ${ram(bands)}" }
            onlyRam("one frame lost on the way back", back)

            tap.lost = band(2)
            val (never, _) = tapAb()
            check("a band that never takes B", !device.sender.bypassed && ram(bands) == a) { "bypassed ${device.sender.bypassed}, the DAC holds ${ram(bands)}" }
            if (!latch) check("a band that never takes B", never.last { command(it, 0x09) }.payload[4] == 1.toByte()) { "the boost does not come back last: ${never.map(::short)}" }
            check("a band that never takes B", saves(never) == 0 && never.count { command(it, 0x09) && it.payload[4] == 2.toByte() } >= 4) { "${never.map(::short)}" }
            abRows += "$id | a band never takes B: ${device.sender.failure} | then ${button(p)}"
            check("a band that never takes B", device.sender.failure == UiText.res(R.string.failure_mismatch)) { "the word is ${device.sender.failure}" }
            tap.lost = { false }
            device.read()
            later()
            // the button keeps the word of the failure; the DAC reads as A again and A/B works
            check("a band that never takes B, read again", device.sender.isOnDac(p) && device.sender.canAb(p)) { button(p).toString() }

            tapAb()
            tap.lost = band(2)
            tapAb()
            val stuck = ram(bands)
            check("a band that never comes back", !device.sender.bypassed && stuck.indices.all { if (it == 2) stuck[it][2] == 0 else stuck[it] == a[it] }) {
                "the DAC holds $stuck, A was $a"
            }
            check("a band that never comes back", device.sender.abRestoreFailure == UiText.res(R.string.failure_mismatch)) { "the line is ${device.sender.abRestoreFailure}" }
            abRows += "$id | a band never comes back: the line says ${device.sender.abRestoreFailure} | then ${button(p)}"
            tap.lost = { false }
            device.sender.dismissAbRestoreFailure()
            device.read()
            later()
            // the DAC holds part of A and part of B: a setting's save would keep that
            settings.firstOrNull { it.id == "mic" }?.let { mic ->
                other(mic)?.let { value ->
                    val sent = tapSetting(mic.id, value)
                    check("setting after a failed return", sent.isEmpty()) { "${sent.map(::short)} left" }
                    abRows += "$id | a setting after a failed return is refused: ${device.error}"
                }
            }
            // MAX VOLUME sends what was read and saves it: here that is the mix
            if (device.protocol.takesVolumeTrim) {
                check("MAX VOLUME after a failed return", device.settings.trimNeedsSend()) { "it would send the mix" }
                val sent = tapSetting(EditorSetting.TRIM, -10)
                check("MAX VOLUME after a failed return", sent.isEmpty()) { "${sent.map(::short)} left" }
            }
            hold()
            check("HOLD TO SEND after a failed return", button(p).onDac() && ram(bands) == a) { "${button(p)}, the DAC holds ${ram(bands)}" }
        }

        // HOLD TO SEND of another EQ while B plays: A comes back first, then the send
        val second = typed(Row(FilterType.PEAK, "500", "-4", "2"), Row(FilterType.PEAK, "5000", "-1"), preamp = "-8")
        model.choose(p.id)
        flush()
        tapAb()
        val from = tap.frames.size
        hold(second)
        val sent = tap.frames.drop(from).filter { !it.request }
        val firstSave = sent.indexOfFirst { command(it, 0x01) }
        val secondBands = ram(bands)
        check("send during B", button(second).onDac() && firstSave >= 0) { "${button(second)}; ${device.sender.failure}" }
        powerCycle()
        check("send during B", ram(bands) == secondBands && button(second).onDac()) { "after a power cycle: ${button(second)}" }

        // the app is gone while B plays, without leaving: the DAC keeps its power and B, and the same app starts again to find it plugged in
        suspend fun appStartsAgain() {
            unplug()
            plugIn(id, units = units, again = true)
            later()
            pickSlot()
        }
        fun mine() = assertNotNull(model.byId(p.id), "$id: the profile is gone after a new start")
        fun simulate(frame: Frame) = kotlinx.coroutines.runBlocking { tap.raw.send(75, assertNotNull(frame.kind), frame.payload) }
        model.choose(p.id)
        flush()
        hold()
        // back from B with every band read: nothing is owed, whatever another tool puts on the DAC before the next start
        if (!latch) {
            tapAb()
            tapAb()
            val band = toB.first { command(it, 0x09) }
            simulate(band)
            unplug()
            plugIn(id, units = units, again = true)
            later()
            pickSlot()
            settings.firstOrNull { it.id == "mic" }?.let { mic ->
                other(mic)?.let { check("a start after a return and another tool", tapSetting(mic.id, it).isNotEmpty()) { "refused: ${device.error}" } }
            }
            simulate(toA.first { command(it, 0x09) && it.payload[4] == band.payload[4] })
            device.read()
            later()
            hold(mine())
        }
        tapAb()
        appStartsAgain()
        check("start while the DAC plays B", flat(a, ram(bands))) { "the DAC holds ${ram(bands)}" }
        check("start while the DAC plays B", !device.sender.bypassed && !device.sender.isOnDac(mine()) && !device.sender.canAb(mine())) {
            "bypassed ${device.sender.bypassed}, ${button(mine())}"
        }
        abRows += "$id | app started while the DAC plays B: it reads the flat bands, A's button ${button(mine())}, A/B not offered"
        // only what the app kept tells this start that the flat bands are not saved
        fun kept() = ram(bands).dropLast(1) == a.dropLast(1)
        fun stored() = if (kept()) "A" else if (ram(bands).dropLast(1).all { it[2] == 0 }) "the flat B" else ram(bands).toString()
        settings.firstOrNull { it.id == "mic" }?.let { mic ->
            other(mic)?.let { tapSetting(mic.id, it) }
            powerCycle()
            check("a MIC GAIN tap after a start on B", kept()) { "after a power cut the DAC holds ${stored()}" }
            // the DAC woke with A: nothing is owed, and the same tap writes
            other(mic)?.let { check("a setting after the power cut", tapSetting(mic.id, it).isNotEmpty()) { "refused: ${device.error}" } }
            // B played and the app gone once more, for the next save
            hold(mine())
            tapAb(mine())
            appStartsAgain()
        }
        if (device.protocol.takesVolumeTrim) {
            nothingSaves("MAX VOLUME after a start on B")
            powerCycle()
            check("MAX VOLUME after a start on B", kept()) { "after a power cut the DAC holds ${stored()}" }
            hold(mine())
            tapAb(mine())
            appStartsAgain()
        }
        // HOLD TO SEND is the way out without a power cut
        hold(mine())
        check("HOLD TO SEND after a start on B", button(mine()).onDac() && ram(bands) == a) { "${button(mine())}, the DAC holds ${ram(bands)}" }
        settings.firstOrNull { it.id == "mic" }?.let { mic ->
            other(mic)?.let { check("a setting after that send", tapSetting(mic.id, it).isNotEmpty()) { "refused: ${device.error}" } }
        }

        // A DAC that takes its preamp register into its filters plays both alike after a plug-in and after Contour's own send, not after
        // bands first and the preamp last (Contour 2.0.1, devicePEQ). No read tells the two apart, and the first A/B frame would change the level.
        val takesIn = bound.record.peq.acoustic.preampInFront?.value?.let { it > 0.0 && it < 1.0 } == true
        val sentFrames = tap.frames.filter { !it.request }
        fun register() = ram(bands).last().single()
        /** Another tool's order: the register from before is what band 1 takes in, the wanted one comes after it. [between] runs in the middle. */
        fun otherOrder(between: () -> Unit = {}) {
            val preamp = sentFrames.last { command(it, 0x03) }
            simulate(Frame(preamp.reportId, preamp.payload.copyOf().also { it[4] = (it[4] - 5).toByte() }, preamp.kind))
            between()
            simulate(sentFrames.last { command(it, 0x09) && it.payload[4] == 0.toByte() })
            simulate(preamp)
            simulate(sentFrames.last { command(it, 0x01) })
        }
        /** A new install: nothing is kept, and the library gets the EQ the DAC holds. */
        suspend fun newApp(plugged: Boolean): Profile {
            unplug()
            plugIn(id, units = units, plugged = plugged)
            later()
            pickSlot()
            return typed(*rows.toTypedArray(), preamp = "-8")
        }
        if (takesIn) {
            otherOrder()
            check("another order", dac().taken != register()) { "the set-up left the DAC alike: ${dac().taken}" }
        }
        val held = newApp(plugged = true)
        check("start with the DAC plugged in", device.sender.isOnDac(held) && device.sender.canAb(held) != takesIn) {
            "${button(held)}, A/B ${device.sender.canAb(held)}"
        }
        if (takesIn) {
            val before = tap.frames.size
            hold(held)
            val out = tap.frames.drop(before).filter { !it.request }
            check("send of the EQ the DAC holds", saves(out) > 0 && dac().taken == register()) { "${out.size} frames, taken ${dac().taken}, register ${register()}" }
            check("A/B after one send", button(held).onDac() && device.sender.canAb(held)) { "${button(held)}; ${device.sender.failure}" }
            appStartsAgain()
            check("A/B after a send and a new start", device.sender.canAb(assertNotNull(model.byId(held.id)))) { "not offered" }

            // plugged in while the app runs: alike without a send, until something else is seen on the DAC
            dac().replug()
            val seen = newApp(plugged = false)
            check("plug-in the app saw", device.sender.isOnDac(seen) && device.sender.canAb(seen)) { "${button(seen)}, A/B ${device.sender.canAb(seen)}" }
            otherOrder { device.read(); later() }
            device.read()
            later()
            check("another tool after the plug-in", device.sender.isOnDac(seen) && !device.sender.canAb(seen)) { "${button(seen)}, A/B ${device.sender.canAb(seen)}" }
        }
        unplug()
    }

    @Test fun abOnEveryDacThatOffersIt() = wiring {
        val found = ArrayList<Finding>()
        val offered = entries.filter { catalog.record(it.id).ab.mode == AbMode.RAM }
        offered.forEach { abCases(it.id, found) }
        println("A/B: ${entries.size} record(s), ${offered.size} with A/B")
        abRows.forEach(::println)
        if (only == null) assertTrue(offered.isNotEmpty(), "no DAC has A/B")
        verdict("AB", found)
    }

    // ---- 8. the muted send ------------------------------------------------------------------------------------------------------------------

    /** The register that mutes a send, and what a read of it says. */
    private val muteRegister = -40

    private suspend fun TestScope.mutedCases(id: String, found: MutableList<Finding>) {
        val units = mutableMapOf<String, NativePort>()
        fun dac() = units.getValue(id) as SimWalkPlay
        fun check(case: String, ok: Boolean, said: () -> String) { if (!ok) found += Finding(id, "MUTED", case, said()) }
        plugIn(id, units = units)
        pickSlot()
        val bands = device.protocol.caps.bands
        fun preamp(f: ByteArray) = f[0] == 1.toByte() && f[1] == 3.toByte()
        fun band(f: ByteArray) = if (f[0] == 1.toByte() && f[1] == 9.toByte()) f[4].toInt() else null
        fun rows(hz: Int) = Array(bands) { i -> Row(FilterType.PEAK, "${hz + 100 * i}", if (i == bands - 1) "4" else "-2") }
        /** Two EQs on other frequencies, the last band a boost in both, which takes the register in as band 0 does. */
        fun old() = typed(*rows(200), preamp = "-8")
        fun new() = typed(*rows(2000), preamp = "-12")
        val before = old()
        val after = new()
        fun register() = ram(bands).last().single()
        fun hold(p: Profile) {
            device.sender.send(p)
            later()
        }
        fun powerCycle() {
            app.simulate(TransportKind.USB_HID, emptyList())
            later()
            dac().replug()
            tap.attach(app)
            later()
            pickSlot()
        }
        hold(after)
        val wanted = ram(bands)
        hold(before)
        val kept = ram(bands)
        check("the two sends", button(before).onDac() && wanted != kept) { "${button(before)}: ${device.sender.failure}" }

        /** Sends [p] and keeps every frame that left with what the filters held when it did. [lost] frames never reach the DAC. */
        fun watched(p: Profile, lost: (ByteArray) -> Boolean = { false }): List<Pair<Frame, Int>> {
            val from = tap.frames.size
            val held = ArrayList<Int>()
            tap.lost = { f ->
                held += dac().taken
                lost(f)
            }
            hold(p)
            tap.lost = { false }
            return tap.frames.drop(from).filter { !it.request }.zip(held)
        }
        /** No band of the new EQ, and no register but the mute, may reach filters that are not muted: only the real band 0 unmutes, last. */
        fun quiet(case: String, frames: List<Pair<Frame, Int>>) {
            val moved = frames.filter { (f, _) -> band(f.payload).let { it != null && it > 0 } }
            check(case, moved.all { it.second == muteRegister }) { "a band left while the filters held ${moved.map { it.second }}" }
        }
        fun shape(frames: List<Pair<Frame, Int>>) = frames.map { (f, _) ->
            when {
                preamp(f.payload) -> "p${f.payload[4].toInt()}"
                band(f.payload) != null -> "b${band(f.payload)}"
                else -> short(f).take(4)
            }
        }

        val from = tap.frames.size
        val sent = watched(after)
        val order = listOf("p$muteRegister", "b0") + (1 until bands).map { "b$it" } + listOf("p-6", "b0", "010a", "0101")
        check("the order", shape(sent) == order) { "${shape(sent)}" }
        check("the order", button(after).onDac() && ram(bands) == wanted && dac().taken == register()) { "${button(after)}, taken ${dac().taken}" }
        // every write is read back before the next one leaves
        val wire = tap.frames.drop(from).dropWhile { !(preamp(it.payload) && !it.request) }.take(2 * (order.size - 2))
        check("read back", wire.chunked(2).all { (w, r) -> !w.request && r.request && w.payload[1] == r.payload[1] }) { "${wire.map { (if (it.request) "ask " else "tx ") + short(it) }}" }
        quiet("the order", sent)
        mutedRows += "$id | " + sent.joinToString(" / ") { (f, _) -> short(f) }

        // a send of the same EQ again, under MAX VOLUME and back: the same order
        if (device.protocol.takesVolumeTrim) {
            val at = tap.frames.size
            device.settings.writeSetting(EditorSetting.TRIM, -10) {}
            later()
            val trim = tap.frames.drop(at).filter { !it.request }
            check("MAX VOLUME", trim.firstOrNull()?.let { preamp(it.payload) && it.payload[4].toInt() == muteRegister } == true) { "${trim.map(::short)}" }
            device.settings.writeSetting(EditorSetting.TRIM, 0) {}
            later()
        }

        /** One lost frame at one step: the step's frame is the [nth] one [isIt] matches. */
        val steps = listOf<Triple<String, (ByteArray) -> Boolean, Int>>(
            Triple("a, the mute", { preamp(it) }, 0), Triple("b, the stand-in", { band(it) == 0 }, 0), Triple("c, band 4", { band(it) == 3 }, 0),
            Triple("c, the last band", { band(it) == bands - 1 }, 0), Triple("d, the register", { preamp(it) }, 1), Triple("e, the real band 1", { band(it) == 0 }, 1))
        fun nth(isIt: (ByteArray) -> Boolean, n: Int): (ByteArray) -> Boolean {
            var seen = 0
            return { isIt(it) && seen++ == n }
        }
        for ((step, isIt, n) in steps) {
            hold(before)
            val frames = watched(after, nth(isIt, n))
            check("a frame lost at $step", button(after).onDac() && ram(bands) == wanted && dac().taken == register()) {
                "${button(after)} (${device.sender.failure}), taken ${dac().taken}, the DAC holds ${ram(bands)}"
            }
            check("a frame lost at $step", frames.count { isIt(it.first.payload) } > n + 1) { "not sent again: ${shape(frames)}" }
            quiet("a frame lost at $step", frames)
        }

        // cut off for good after each step: from that frame on the step's writes never arrive
        fun nothingElseSaves(case: String) {
            val at = tap.frames.size
            device.settings.rows.firstOrNull { it.id == "mic" && it.writeEnabled }?.let { mic ->
                val now = device.snapshot?.raw?.settings?.get(mic.key) ?: return@let
                device.settings.writeSetting(mic.id, if (now < mic.max) now + 1 else now - 1, confirmed = true) {}
                later()
            }
            if (device.protocol.takesVolumeTrim) {
                check(case, device.settings.trimNeedsSend()) { "MAX VOLUME would send what was read" }
                device.settings.writeSetting(EditorSetting.TRIM, -10) {}
                later()
            }
            val out = tap.frames.drop(at).filter { !it.request }
            check(case, out.isEmpty()) { "${out.map(::short)} left" }
        }
        var targetSeen = 0
        val cuts = listOf<Triple<String, () -> ((ByteArray) -> Boolean), Pair<Int, Int>>>(
            // the step, what is lost from there on, and the register and the filters it leaves
            Triple("a", { { f: ByteArray -> band(f) != null } }, muteRegister to -4),
            Triple("b", { { f: ByteArray -> band(f).let { it != null && it > 0 } } }, muteRegister to muteRegister),
            Triple("c", { { f: ByteArray -> preamp(f) && f[4].toInt() != muteRegister } }, muteRegister to muteRegister),
            Triple("d", { targetSeen = 0; { f: ByteArray -> band(f) == 0 && targetSeen++ > 0 } }, -6 to muteRegister),
        )
        for ((step, lost, left) in cuts) {
            val case = "cut off after $step"
            hold(before)
            val frames = watched(after, lost())
            check(case, !button(after).onDac() && saves(frames.map { it.first }) == 0) { "${button(after)}, ${saves(frames.map { it.first })} saves" }
            check(case, register() to dac().taken == left) { "register ${register()}, filters ${dac().taken}" }
            device.read()
            later()
            val read = device.snapshot
            if (register() == muteRegister) check(case, read != null && read.importExact() is DacImport.Rejected &&
                model.profiles.none { (it.preampDb ?: 0.0) < -30.0 }) { "the mute reads as a preamp: ${read?.raw?.preampDb}" }
            nothingElseSaves(case)
            hold(after)
            check("$case, then a send", button(after).onDac() && ram(bands) == wanted && dac().taken == register()) {
                "${button(after)} (${device.sender.failure}), the DAC holds ${ram(bands)}"
            }
        }

        // the app dies with the DAC in the state no read can tell from an EQ, and a new start must not save it
        hold(before)
        var band0 = 0
        watched(after, { band(it) == 0 && band0++ > 0 })
        unplug()
        plugIn(id, units = units, again = true)
        later()
        pickSlot()
        nothingElseSaves("a new start after a cut off send")
        powerCycle()
        check("a power cycle after a cut off send", ram(bands) == kept && dac().taken == register()) { "the DAC holds ${ram(bands)}" }
        device.settings.rows.firstOrNull { it.id == "mic" && it.writeEnabled }?.let { mic ->
            val now = assertNotNull(device.snapshot?.raw?.settings?.get(mic.key))
            val at = tap.frames.size
            device.settings.writeSetting(mic.id, if (now < mic.max) now + 1 else now - 1, confirmed = true) {}
            later()
            check("a power cycle after a cut off send", tap.frames.drop(at).any { !it.request }) { "a setting is still refused: ${device.error}" }
        }
        unplug()
    }

    private val mutedRows = ArrayList<String>()

    @Test fun aSendRunsMutedWhereTheDacTakesItsPreampIn() = wiring {
        val found = ArrayList<Finding>()
        val muted = entries.filter { catalog.record(it.id).takesPreampIn }
        muted.forEach { mutedCases(it.id, found) }
        println("MUTED SEND: ${entries.size} record(s), ${muted.size} with a muted send")
        mutedRows.forEach(::println)
        if (only == null) assertTrue(muted.isNotEmpty(), "no DAC has a muted send")
        verdict("MUTED", found)
    }

    // ---- findings ---------------------------------------------------------------------------------------------------------------------------

    private class Finding(val id: String, val check: String, val case: String, val said: String) {
        val key get() = "$id | $check | $case"
    }

    @Before fun knownDac() {
        if (only != null) assertTrue(entries.isNotEmpty(), "-Pdac=$only is not a record of the catalogue")
    }

    private fun verdict(check: String, found: List<Finding>) {
        val rows = found.groupBy { it.key }
        println("record | check | case | what a person sees")
        rows.forEach { (key, of) -> println("$key | ${of.first().said}" + if (of.size > 1) " (+${of.size - 1} more)" else "") }
        val known = KNOWN.filter { it.check == check }
        val fresh = found.filter { f -> known.none { it.covers(f) } }.distinctBy { it.key }
        // an entry for many records cannot say whether one of them alone still shows it
        val gone = if (only != null) emptyList() else known.filter { k -> found.none(k::covers) }
        known.filter { k -> found.any(k::covers) }.forEach { k -> println("known: ${k.id} | ${k.case}: ${k.why}") }
        assertTrue(fresh.isEmpty() && gone.isEmpty(), "new findings (${fresh.size}):\n" +
            fresh.joinToString("\n") { "${it.key} | ${it.said}" } + "\nno longer seen: ${gone.map { "${it.id} | ${it.case}" }}")
    }

    /** A defect or a deliberate difference that stays: [id] and [case] are patterns, [said] a piece of what the finding says. */
    private class Known(val id: String, val check: String, val case: String, val said: String, val why: String) {
        fun covers(f: Finding) = f.check == check && Regex(id).matches(f.id) && Regex(case).matches(f.case) && said in f.said
    }

    private companion object {
        val KNOWN = listOf(
            Known("aful-ember-01", "SEND", ".*_SHELF low Q high gain|AutoEQ text import", "preamp",
                "EmberHeadroom: the DAC takes 5 dB itself once a boost register is up, so the preamp it holds differs from the row by that"),
            Known("moondrop-(dusk|may)", "SEND", "preset PEAK 3196, PEAK 6001|typed fractions|AutoEQ text import|more bands than the DAC has|HIGH_SHELF boost at 3 kHz|two HIGH_SHELF boosts.*", "gain step:",
                "Gen1Codec.meta: the DAC's record of a band holds a whole-dB gain; the coefficients carry the typed one and cannot be read back"),
            Known("crinear-protocol-micro|moondrop-echo-a", "CHANNEL", "row mic", "review build only",
                "the unit takes the mic write for some values only (tested.settings.note), the record has no structured reason"),
            Known("moondrop-echo-a", "CHANNEL", "preamp", "RELEASE -30.0..0.0",
                "the review build takes a preamp up to +6 dB, people up to 0; the record does not say why"),
            Known("fiio-jiezi|jcally-pj3|snowsky-melody", "CHANNEL", "write (volume-steps|eq-switch|uac)", "writable in the review build only",
                "Families: a row whose write is not verified is writable in the review build only; the record has no structured reason"),
        )

        private const val HEADER = "frame header or terminator of the maker's protocol"
        private const val ECHO = "the reply must echo the request's zero bytes"

        /** Why the parser compares the byte; [records] where that is so for some models of the family only, so another one fails here. */
        private class Byte1(val why: String, val records: Set<String>? = null)

        private fun each(where: String, why: String, vararg bytes: Int, records: Set<String>? = null) =
            bytes.map { "$where byte $it" to Byte1(why, records) }

        /** "FAMILY reply byte n" to why the parser refuses other values there. */
        private val KNOWN_BYTES: Map<String, Byte1> = listOf(
            each("WALKPLAY 0C", "the firmware version is text: a byte outside printable ASCII fails the read (WalkPlayModelSpec.parseVersion)", 3, 4, 5),
            each("WALKPLAY 09", "each band must retain the EQ tag read before the bank (TP35 Pro, Custom 0, investigation 02)", 35,
                records = setOf("epz-tp35-pro")),
            each("WALKPLAY 09", "zero after the length, compared (WalkPlayModelSpec.parseBand, \"Invalid PEQ reply header\")", 3),
            listOf("15", "16", "17", "18", "1A", "30").flatMap { each("FIIO $it", HEADER, 1) },
            each("FIIO 1A", HEADER, 8), each("FIIO 16", HEADER, 8), each("FIIO 18", HEADER, 8), each("FIIO 17", HEADER, 9),
            each("FIIO 15", HEADER, 15), each("FIIO 30", HEADER, 17),
            each("FIIO 15", "high byte of the band gain: any other value is out of range", 7),
            each("FIIO 17", "high byte of the preamp: any other value is out of range", 6),
            each("FIIO 16", "the active slot: the KA15 refuses a number outside its slots", 6, records = setOf("fiio-ka15")),
            listOf("8B", "8E", "91", "9E", "A6").flatMap { each("FOSI $it", HEADER, 0) },
            listOf("A5", "B6", "B8", "BA", "BC", "C7", "C9").flatMap { each("FOSI $it", HEADER, 0) },
            each("FOSI B6", "the three C1 module switches are 0 or 1 (C1Codec.parseModules)", 4),
            each("KTMICRO 00", ECHO + " (KtCodec.parseRegister, \"Malformed KT header\")", 1, 2, 3, 5),
            each("KTMICRO 00", "the EQ switch takes its own values only", 6),
            each("KTMICRO 00", "filter type of a band register: 0, 3 and 4 are read", 8),
            each("MOONDROP 0F", "the active EQ index: another bank does not match the bands read", 3),
            each("MOONDROP 09", "zeros of the band reply header, compared (MoondropCodec)", 3, 5, 6),
            each("MOONDROP 09", "the bank of the band must be the active one (MoondropCodec)", 35),
        ).flatten().toMap()
    }
}
