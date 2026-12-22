package io.github.chronosauros.contour.device

import io.github.chronosauros.contour.core.Band
import io.github.chronosauros.contour.core.Profile
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.Json

internal fun runSync(block: suspend () -> Unit) {
    var completed: Result<Unit>? = null
    block.startCoroutine(object : Continuation<Unit> {
        override val context = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) { completed = result }
    })
    checkNotNull(completed) { "Unexpected suspension" }.getOrThrow()
}

internal class GuardFixture(
    packet: Boolean = false,
    alternate: Boolean = false,
    readOnly: Boolean = false,
    val platform: String = "android",
    limits: Map<String, Set<String>> = emptyMap(),
    private val presets: Set<Int> = emptySet(),
    modify: (DeviceRecord) -> DeviceRecord = { it },
) : FamilyDriver, ReportLink, PacketLink {
    private val source = Json.decodeFromString<DeviceRecord>(guardRecordJson())
    val transport = source.transports[if (packet) 1 else 0].copy(readOnly = readOnly, platformLimits = limits)
    val record = modify(source.copy(transports = listOf(transport)))
    val unit = UnitIdentity(record.id, if (packet) "bt-rfcomm" else "usb", "synthetic")
    val slot = SlotRef(3, SlotKind.USER)
    val before = DacState(unit, slot, emptyList(), null, fingerprint = "old")
    val plan = WritePlan.Ready(slot, "new", VerificationPolicy.READ_BACK_AND_COMPARE)
    var readBack = before.copy(fingerprint = plan.fingerprint)
    var verification: VerificationResult? = null
    var reads = 0
    var writes: List<FrameClass> = listOf(FrameClass.WRITE, FrameClass.SAVE)
    var control: ClassRequest? = null
    var temp = FrameClass.TEMP_RAM
    val events = mutableListOf<String>()
    var framesSent = 0
    private lateinit var link: DeviceLink
    val hid get() = (link as DeviceLink.UsbHid).link
    val bt get() = (link as DeviceLink.BtRfcomm).link

    override val id = record.family
    override val transports = setOf(transport.kind)
    override fun bind(record: DeviceRecord) = object : BoundDevice {
        override val record = record
        override val selectableStockSlots = presets
    }
    override suspend fun probe(link: ReportLink): ProbeResult? = null
    override fun classifyFrame(device: BoundDevice, frame: WireFrame): FrameClass {
        if (frame.transport == TransportKind.USB_HID && frame.reportId == null) return when (frame.toHexString()) {
            "A1010102000A0200" -> FrameClass.READ
            "21010102000A020080FF" -> FrameClass.WRITE_PERSISTENT
            else -> FrameClass.FORBIDDEN
        }
        return FrameClass.entries[frame.bytes.first().toInt()]
    }

    override val capabilities = LinkCapabilities(true, true)
    override val maxPacket = 64
    override suspend fun pause(ms: Int) { events += "pause $ms" }

    private fun sent(bytes: ByteArray) {
        framesSent++
        events += FrameClass.entries[bytes.first().toInt()].name
    }

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) = sent(payload)
    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        sent(payload)
        return listOf(byteArrayOf(8), byteArrayOf(9)).firstOrNull(matches) ?: throw LinkTimeoutException("timeout")
    }

    override suspend fun getReport(reportId: Int, kind: ReportKind) = byteArrayOf(10).also { events += "get" }
    override suspend fun classRequest(req: ClassRequest): Int {
        events += "control"
        if (req.input) "80ff".hexToByteArray().copyInto(req.data)
        return req.data.size
    }
    override suspend fun write(bytes: ByteArray) = sent(bytes)
    override suspend fun read(timeoutMs: Int) = byteArrayOf(11).also { events += "read" }

    fun bytes(type: FrameClass) = byteArrayOf(type.ordinal.toByte())

    suspend fun emit(type: FrameClass) {
        when (val io = link) {
            is DeviceLink.UsbHid -> io.link.send(1, ReportKind.OUTPUT, bytes(type))
            is DeviceLink.BtRfcomm -> io.link.write(bytes(type))
            else -> error("Unexpected link")
        }
    }

    override fun openSession(device: BoundDevice, link: DeviceLink): DeviceSession {
        this.link = link
        return object : DeviceSession {
            override suspend fun readState(): DacState { reads++; return readBack }
            override fun planWrite(profile: Profile, slot: SlotRef, current: DacState) = plan

            @GuardedWrite override suspend fun applyWrite(plan: WritePlan.Ready): AppliedWrite {
                control?.let { hid.classRequest(it) } ?: writes.forEach { emit(it) }
                return AppliedWrite(writes.size, plan.verification, plan.plannedDeparture)
            }

            override fun verifyWrite(plan: WritePlan.Ready, readBack: DacState) =
                verification ?: VerificationResult.Verified(readBack)

            @GuardedWrite override suspend fun writeTempRam(bands: List<Band>): TempResult {
                emit(temp)
                return TempResult(1)
            }

            @GuardedWrite override suspend fun selectSlot(slot: SlotRef): DacState {
                emit(FrameClass.SETTING)
                return readBack
            }

            @GuardedWrite override suspend fun writeSetting(id: String, value: Int): AppliedWrite {
                control?.let { hid.classRequest(it) } ?: emit(FrameClass.SETTING)
                return AppliedWrite(1, VerificationPolicy.READ_BACK_AND_COMPARE)
            }

            override val reset: ResetDriver? = null
            override fun asPlayed(plan: WritePlan.Ready, streamHz: Int) = error("Unused")
        }
    }

    val guard = WriteGuard(
        this, bind(record), if (packet) DeviceLink.BtRfcomm(this) else DeviceLink.UsbHid(this),
        7, unit, transport, platform, if (alternate) transport.altIds.single() else transport.usb,
        registerDeparture = { events += "expect return" },
    )
    val session get() = guard.session

    fun token(fingerprint: String = plan.fingerprint, slot: Int? = this.slot.index) =
        ActionToken(7, unit, slot, fingerprint)

    suspend fun apply(
        target: WritePlan.Ready = plan,
        approval: ActionToken = token(target.fingerprint, target.slot.index),
        current: DacState = before,
        via: DeviceSession = session,
    ) = guard.applyWrite(approval, 7, unit, transport, platform, target, current, via)

    suspend fun ram(approval: ActionToken = token(WriteGuard.tempFingerprint(emptyList()))) =
        guard.writeTempRam(approval, 7, unit, transport, emptyList(), session)

    suspend fun setting(id: String, approval: ActionToken = token(WriteGuard.settingFingerprint(id, 1))) =
        guard.writeSetting(approval, 7, unit, transport, platform, id, 1, before, session, quietAudioConfirmed = true)

    suspend fun select(target: SlotRef, approval: ActionToken = token(WriteGuard.slotFingerprint(target), target.index)) =
        guard.selectSlot(approval, 7, unit, transport, platform, target, before, session)

    suspend fun refused(code: WriteRefusalCode, block: suspend () -> Unit) {
        assertEquals(code, assertFailsWith<WriteRefusedException> { block() }.code)
        assertEquals(0, framesSent)
        assertEquals(emptyList(), events)
        assertEquals(emptyList(), guard.log.snapshot())
    }
}
