package io.github.chronosauros.contour.family.fosi

import io.github.chronosauros.contour.device.*

/**
 * An in-memory C1 on firmware 1.3.10, portable to the browser tests, with the unit's habits as tried on 28.12.2026: only reads
 * and `B7` are answered and any other write empties the reply mailbox; `B9` lands in the active mode; `B5` with a module on
 * raises the FPS switch and `B5 0 0 0` drops it; `A4 0` makes `B6` read zeros but remembers the modules; `C8` switches
 * nothing; a switch write after new bands shows about a second late; after [boot] it answers with defaults for 1.4 s.
 * It starts as a unit from the factory: five peaks on and five bands off in every working mode, every switch off.
 */
internal class C1TestLink : ReportLink {
    private fun u(p: ByteArray, i: Int) = p[i].toInt() and 255
    private fun ByteArray.putInt(i: Int, value: Int) {
        for (n in 0..3) this[i + n] = (value ushr (8 * n)).toByte()
    }
    private fun ByteArray.putFloat(i: Int, value: Double) = putInt(i, value.toFloat().toRawBits())

    override val capabilities = LinkCapabilities(false, false) { id, kind ->
        if (id == 1 && kind != ReportKind.INPUT) 63 else null
    }
    /** Every command that went out, sent or asked, in order. */
    val commands = mutableListOf<Int>()
    /** The mode of every band read, and the [clock] at every change of volume or mode with what was asked for. */
    val bandReads = mutableListOf<Int>()
    val changes = mutableListOf<Triple<Int, Int, Int>>()
    /** Runs before the unit takes a command: a hand on the unit, a hold or a lost connection. */
    var before: (Int) -> Unit = {}
    /** The sum of the pauses, the only time this unit knows. */
    var clock = 0
        private set
    var firmware = listOf(1, 3, 0x0a)
    var active = 0
    var fps = 0
    var limiter = 0
    var footsteps = 0
    var eqModule = 0
    var peq8 = 0
    var volume = 46
    var gain = 1
    var mic = 17
    /** How many of the next `BF` the unit loses, as a real one does now and then. */
    var dropSteps = 0
    /** The StepSense game the unit is set to. No reply names it. */
    var game = 0
    val stepLevels = IntArray(5) { 2 }
    var limiterLevel = 1
    /** Runs after each band write: a press of the mode button on the unit. */
    var onBand: () -> Unit = {}
    /** A `C8` the unit loses. */
    var dropSave = false
    private var bootedAt: Int? = null
    private var newBands = false
    private var lateUntil = 0
    /** After new bands a real unit now and then reads its old switches for about a second. */
    var switchLagMs = 0
    var onVolume: () -> Unit = {}
    /** After this many changes of mode the unit takes none; negative: never. */
    var stuckAfter = -1
    /** A write the unit answers late: the adapter's clock, not this one's. */
    override var heldUpMs = 0L
    private var shown = listOf(0, 0, 0, 0, 0)
    private val names = Array(35) { m -> "fps_eq_$m".encodeToByteArray() }
    private val preamps = IntArray(35) { m -> (if (m >= 20) -3.5 else 0.0).toFloat().toRawBits() }
    /** Per mode and band: enabled, type, then the three float32 words. */
    private val bands = Array(35) {
        Array(10) { b ->
            ByteArray(14).also {
                val used = b < 5
                it[0] = if (used) 1 else 0
                it.putFloat(2, if (used) doubleArrayOf(35.0, 120.0, 1000.0, 6000.0, 18000.0)[b] else 1000.0)
                it.putFloat(6, 0.707); it.putFloat(10, 0.0)
            }
        }
    }
    private val kept = Array(35) { m -> ByteArray(57).also { it[0] = m.toByte() } }
    private var mailbox = ByteArray(63)

    /** A plug-in now: the unit answers with defaults until it has started. */
    fun boot() { bootedAt = clock }
    fun name(mode: Int, text: String) { names[mode] = text.encodeToByteArray() }
    fun preamp(mode: Int) = Float.fromBits(preamps[mode])
    fun setPreamp(mode: Int, db: Double) { preamps[mode] = db.toFloat().toRawBits() }
    fun setBand(mode: Int, band: Int, type: Int, hz: Double, q: Double, db: Double) = bands[mode][band].let {
        it[0] = 1; it[1] = type.toByte(); it.putFloat(2, hz); it.putFloat(6, q); it.putFloat(10, db)
    }
    /** What the unit keeps for a mode: footsteps, limiter, EQ. */
    fun keptSwitches(mode: Int) = listOf(kept[mode][1].toInt(), kept[mode][4].toInt(), kept[mode][6].toInt())
    /** And the game, its level and the limiter's. */
    fun keptLevels(mode: Int) = listOf(kept[mode][2].toInt(), kept[mode][3].toInt(), kept[mode][5].toInt())

    /** FPS switch, limiter, footsteps, EQ module and 8-band switch as they are. */
    private fun switches() = listOf(fps) + (if (fps == 1) listOf(limiter, footsteps, eqModule) else listOf(0, 0, 0)) + peq8

    private fun switching(change: () -> Unit) {
        val old = if (clock < lateUntil) shown else switches()
        change()
        if (newBands) { shown = old; lateUntil = clock + switchLagMs; newBands = false }
    }

    override suspend fun pause(ms: Int) { clock += ms }
    override suspend fun getReport(reportId: Int, kind: ReportKind): ByteArray? = null

    override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
        check(reportId == 1 && kind == ReportKind.OUTPUT)
        commands += u(payload, 1)
        before(u(payload, 1))
        if (u(payload, 1) == 0xba) bandReads += u(payload, 3)
        if (u(payload, 1) == 0x93 || u(payload, 1) == 0xb7) changes += Triple(clock, u(payload, 1), u(payload, 2))
        mailbox = answer(payload)
    }

    override suspend fun request(reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean): ByteArray {
        val previous = mailbox
        send(reportId, ReportKind.OUTPUT, payload)
        if (matches(previous)) return previous.copyOf()
        if (!matches(mailbox)) throw LinkTimeoutException("No matching reply")
        return mailbox.copyOf()
    }

    private fun answer(p: ByteArray): ByteArray {
        val cmd = u(p, 1)
        val a = u(p, 2)
        val b = u(p, 3)
        val booting = bootedAt?.let { clock - it < 1400 } == true
        val seen = if (booting) listOf(0, 0, 0, 0, 0) else if (clock < lateUntil) shown else switches()
        fun reply(vararg bytes: Int) = FosiCodec.payload(cmd, *bytes)
        fun written() = ByteArray(63)
        return when (cmd) {
            0xa6 -> reply(firmware[0], firmware[1], firmware[2])
            0xb8 -> reply(if (booting) 0 else active)
            0xa5 -> reply(seen[0])
            0xb6 -> reply(seen[1], seen[2], seen[3])
            0x9e -> reply(seen[4], 0)
            0x94 -> reply(if (booting) 55 else volume)
            0xa1 -> reply(gain)
            0x9b -> reply(if (booting) 30 else mic)
            0xbc -> reply(a).also { names[a].copyInto(it, 3) }
            0xc7 -> reply(a).also { it.putInt(3, preamps[a]) }
            0xba -> reply(a, b).also { bands[b][a].copyInto(it, 4, 0, 2); bands[b][a].copyInto(it, 6, 2, 14) }
            0xc9 -> reply(a).also { kept[a].copyInto(it, 2) }
            0xc0 -> reply(a, stepLevels[a])
            0xbe -> reply(limiterLevel)
            0xbf -> written().also { if (dropSteps > 0) dropSteps-- else { game = a; stepLevels[a] = b } }
            0xbd -> written().also { limiterLevel = a }
            0xb7 -> reply(a).also { if (stuckAfter != 0) { active = a; stuckAfter-- } }
            0xb9 -> written().also {
                val row = bands[active][a]
                val old = row.copyOf()
                p.copyInto(row, 0, 3, 5); p.copyInto(row, 2, 5, 17)
                if (!old.contentEquals(row)) newBands = true
                onBand()
            }
            0xc6 -> written().also { preamps[a] = (0..3).fold(0) { sum, n -> sum or (u(p, 3 + n) shl (8 * n)) } }
            0xbb -> written().also { names[a] = p.copyOfRange(3, 19).takeWhile { it != 0.toByte() }.toByteArray() }
            0xa4 -> written().also { switching { fps = a } }
            0xb5 -> written().also {
                switching { limiter = a; footsteps = b; eqModule = u(p, 4); fps = if (a + b + eqModule > 0) 1 else 0 }
            }
            0x9d -> written().also { switching { peq8 = a } }
            0xc8 -> written().also { if (!dropSave) p.copyInto(kept[a], 0, 2, 59) }
            0x93 -> written().also { volume = a; onVolume() }
            0xa0 -> written().also { gain = a }
            0x9a -> written().also { mic = a }
            else -> error("Unexpected C1 command $cmd")
        }
    }
}
