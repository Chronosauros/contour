package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.fiio.*
import io.github.chronosauros.contour.family.fosi.*
import io.github.chronosauros.contour.family.moondrop.*
import io.github.chronosauros.contour.family.walkplay.*
import io.github.chronosauros.contour.session.Families
import kotlinx.serialization.json.*
import kotlin.test.*

private data class Exchange(val tx: ByteArray, val rx: MutableList<ByteArray> = mutableListOf())

/** Raw capture includes report ID and transport padding. Do not mask, reorder or trim any bytes. */
private class Tape(val cell: String, text: String) : ReportLink {
    private val frames = mutableListOf<Exchange>()
    var cursor = 0
    var writes = 0
        private set
    private var verification = 0
    var extraRead: Tape? = null
    private val picker = FosiTestLink()
    var unexpected: String? = null
    init {
        for (raw in text.lines()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val bytes = line.substringAfter(' ').replace(" ", "").hexToByteArray()
            when (line.substringBefore(' ')) {
                "TX" -> frames += Exchange(bytes)
                "RX" -> frames.last().rx += bytes
                else -> error("Malformed capture")
            }
        }
    }
    private val size = frames.first().tx.size - 1
    override val capabilities = LinkCapabilities(true, false) { id, _ ->
        size.takeIf { id == (frames.first().tx.first().toInt() and 255) }
    }
    override suspend fun pause(ms: Int) = Unit
    override suspend fun getReport(reportId: Int, kind: ReportKind) = error("Unexpected GET")
    private fun take(id: Int, data: ByteArray): List<ByteArray> {
        val sent = byteArrayOf(id.toByte()) + data
        val frame = frames.getOrNull(cursor)
        if (frame == null || sent.size > frame.tx.size || !sent.copyOf(frame.tx.size).contentEquals(frame.tx)) {
            val issue = "$cell TX $cursor: ${frame?.tx?.toHexString()} != ${sent.toHexString()}"
            if (unexpected == null) unexpected = issue
            fail(issue)
        }
        cursor++
        return frame.rx
    }
    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        take(reportId, payload)
        writes++
    }
    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        extraRead?.let {
            if (payload.first() == 0x3b.toByte()) return it.request(reportId, payload, timeoutMs, matches)
        }
        // The v2 guard requests another full picker read after the captured DS3 write/read.
        // Re-use only the final 48 recorded reads, with display-only preset names from the test mailbox.
        val extra = cell.startsWith("fosi-") && cursor == frames.size
        if (extra && payload[1] == 0x8b.toByte() && payload[2].toInt() in 0..6)
            return picker.request(reportId, payload, timeoutMs, matches)
        val replies = if (extra) {
            val item = frames[frames.size - 48 + verification++]
            assertContentEquals(item.tx, byteArrayOf(reportId.toByte()) + payload)
            item.rx
        } else take(reportId, payload)
        for (rx in replies) {
            if (rx.first() != reportId.toByte()) continue
            val body = rx.copyOfRange(1, rx.size)
            if (matches(body)) return body
        }
        throw LinkTimeoutException("No matching reply at $cursor")
    }
    fun complete() {
        if (cell.startsWith("fosi-")) assertEquals(48, verification)
        extraRead?.complete()
        assertNull(unexpected)
        assertEquals(frames.size, cursor, cell)
        println("G3 proven $cell TX=$cursor RX=${frames.sumOf { it.rx.size }}")
    }
}

// Older captures start at HOLD, with the editor already connected. Supply that initial read
// separately. Once HOLD starts there is no fallback to the synthetic link.
private class Port(var link: ReportLink) : ReportLink {
    override val capabilities get() = link.capabilities
    override suspend fun pause(ms: Int) = link.pause(ms)
    override suspend fun getReport(reportId: Int, kind: ReportKind) = link.getReport(reportId, kind)
    // Capture what the driver actually sends (before Tape pads it) and the replies it receives.
    // Include repeated preflights and verification, but skip synthetic setup before the replay.
    val trace = StringBuilder()
    private fun record(direction: String, reportId: Int, payload: ByteArray) {
        if (link is Tape) trace.appendLine("$direction " + (byteArrayOf(reportId.toByte()) + payload).toHexString())
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        record("TX", reportId, payload)
        link.send(reportId, kind, payload)
    }
    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        record("TX", reportId, payload)
        return link.request(reportId, payload, timeoutMs, matches).also { record("RX", reportId, it) }
    }
}

class ProvenTest {
    @Test fun kt() = replay("jcally-jm12", "jm12/eq-pk")
    @Test fun fosi() = replay("fosi-audio-ds3", "fosi-audio-ds3/eq-pk")
    @Test fun gen1() = replay("moondrop-dusk", "moondrop-dusk/eq-hs-edge-low")
    @Test fun dawn() = replay("moondrop-dawn-pro-2", "dawn-pro-2/eq-pk")
    @Test fun walkplay() = replay("crinear-protocol-micro", "micro/eq-pk")
    @Test fun echo() = replay("moondrop-echo-a", "echo-a/eq-pk")
    @Test fun fiio() = replay("fiio-ka15", "ka15/eq-pk")

    private fun replay(id: String, cell: String) = oracleRun {
        val log = provenResource("$cell.log")
        assertTrue("# verdict: PASS" in log)
        val tape = Tape(cell, log)
        // v2 reads JM12 global gain before HOLD. Consume this separate recording once,
        // without inserting frames into the original EQ recording.
        if (id == "jcally-jm12") {
            val aux = provenResource("jm12/setting-global-gain-8.log").lines()
            val n = aux.indexOfFirst { it.startsWith("TX 4b 3b ") }
            require(n >= 0 && aux[n + 1].startsWith("RX 4b 3b "))
            tape.extraRead = Tape("jm12/gain-preflight", aux[n] + "\n" + aux[n + 1])
        }
        val json = Json.parseToJsonElement(provenResource("$cell.json")).jsonObject
        val profile = Profile("test", json["name"]?.jsonPrimitive?.content.orEmpty(),
            bands = json.getValue("bands").jsonArray.mapIndexed { i, b ->
                val row = b.jsonObject
                fun num(key: String) = row.getValue(key).jsonPrimitive.double
                val type = row.getValue("type").jsonPrimitive.content
                Band("b$i", ApoText.typeOf(type) ?: FilterType.valueOf(type), num("freq"), num("gain"), num("q"))
            }, preampDb = json["preamp"]?.jsonPrimitive?.doubleOrNull, createdAt = 0, updatedAt = 0)
        val d = catalog.bind(id, ReleaseChannel.RELEASE)
        val route = d.record.transports.single { it.kind == TransportKind.USB_HID }
        val target = if (d is MoondropBoundDevice) 9 else json["slot"]?.jsonPrimitive?.int ?: d.record.slots.user.min()
        val slot = SlotRef(target, SlotKind.USER)
        val unit = UnitIdentity(id, "usb-hid")
        val port = Port(when (d) {
            is FiioBoundDevice -> FiioTestLink(d)
            is WalkPlayBoundDevice -> {
                val fake = WalkPlayTestLink(d)
                object : ReportLink by fake {
                    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int,
                        matches: (ByteArray) -> Boolean) = fake.request(reportId, payload, timeoutMs, matches)
                        .also { if (payload[1].toInt() == 9) it[35] = 0 }
                }
            }
            is FosiBoundDevice -> FosiTestLink().apply { defaultName = "user 1" }
            is MoondropBoundDevice -> MoondropTestLink(d, target)
            else -> tape
        })
        val family = Families[d.record.family]
        val driver = if (d is MoondropBoundDevice) BandsOnly(family, d, profile, tape) else family
        var departure: Departure.Planned? = null
        // Replay the original host's policy. The public facade always supplies "web".
        fun guard(epoch: Long) = WriteGuard(driver, d, DeviceLink.UsbHid(port), epoch, unit, route,
            "android", route.usb, registerDeparture = { departure = it })
        val g = guard(1)
        val current = g.session.readState()
        if (d.record.family == FamilyId.MOONDROP_GEN1) {
            assertEquals(10, tape.cursor)
            tape.cursor = 0 // The cable's HOLD begins with a second full preflight.
        }
        port.link = tape
        val plan = assertIs<WritePlan.Ready>(g.session.planWrite(profile, slot, current))
        val token = ActionToken(1, unit, slot.index, plan.fingerprint)
        when (val result = g.applyWrite(token, 1, unit, route, "android", plan, current, g.session)) {
            is GuardedWriteOutcome.Completed -> assertIs<VerificationResult.Verified>(result.verification)
            is GuardedWriteOutcome.AwaitingReturn -> {
                assertEquals(result.departure, departure)
                if (g.hasReturnVerifier) assertIs<VerificationResult.Verified>(guard(2).verifyAfterReturn(g, plan))
                else assertEquals(FamilyId.KTMICRO, d.record.family) // This recording ends at SAVE.
            }
            else -> fail("The capture contains a write")
        }
        tape.complete()
        exportParity("$id.${cell.substringAfter('/')}.proven", port.trace.toString())
    }

    /** The historical Dawn command explicitly left pre-gain untouched. Use that overload of
     * the real session, including its preflight and full register comparison, inside the guard. */
    private class BandsOnly(val family: FamilyDriver, val model: MoondropBoundDevice, val source: Profile, val tape: Tape) : FamilyDriver by family {
        override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
            val delegate = family.openSession(device, link)
            val wire = MoondropSuspendSession(model, (link as DeviceLink.UsbHid).link)
            return object : DeviceSession by delegate {
                private var back: DacState? = null
                override suspend fun readState() = back ?: delegate.readState()
                private val command = MoondropCodec.planFor(model, source.bands, null)
                override fun planWrite(profile: Profile, slot: SlotRef, current: DacState): WritePlan {
                    val plan = assertIs<WritePlan.Ready>(delegate.planWrite(profile, slot, current))
                    return plan.copy(fingerprint = command.bands.joinToString(":") {
                        MoondropCodec.bandPayload(it, model.writableIndex).toHexString(7, 34)
                    })
                }
                @GuardedWrite override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
                    check(source.preampDb == null)
                    val result = wire.write(command.bands, null, true)
                    assertTrue(result.verified, result.reason)
                    val read = requireNotNull(result.readback)
                    assertTrue(MoondropCodec.matches(requireNotNull(wire.lastExpected), read.activeIndex, read.bands).isEmpty())
                    val fingerprint = read.registers.filter { it.kind == MoondropCodec.Kind.BAND }.joinToString(":") {
                        it.bytes.subList(7, 34).joinToString("") { b -> b.toByte().toHexString() }
                    }
                    val bands = read.bands.map { Band("b${it.index}", requireNotNull(it.type), it.frequencyHz.toDouble(), it.gainDb, it.q) }
                    back = DacState(model.unit, SlotRef(read.activeIndex, SlotKind.USER), bands, null, fingerprint = fingerprint)
                    return AppliedWrite(tape.writes, plan.verification)
                }
                override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState) =
                    if (readBack === back && readBack.fingerprint == plan.fingerprint && readBack.activeSlot == plan.slot)
                        VerificationResult.Verified(readBack)
                    else VerificationResult.Mismatch("Dawn band registers or slot changed", readBack)
            }
        }
    }
}
