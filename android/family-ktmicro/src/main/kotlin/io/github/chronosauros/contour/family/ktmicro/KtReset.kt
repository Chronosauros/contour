package io.github.chronosauros.contour.family.ktmicro

/**
 * Vendor CLEAR (devicePEQ COMMAND_CLEAR). Backup and consent precede a single
 * ticket. Never follow CLEAR with SAVE. The Allegro Mini log from 2026-10-24
 * shows an echo and a return with unchanged registers, not proof of erasure.
 * Keep restoration byte-exact and bench-only.
 */
object KtReset {
    /** The vendor's clear-flash command; the record holds it as `driver.clearCommand`. */
    const val COMMAND = 0x43

    /** How long a session waits after CLEAR and after a SAVE before it asks the DAC anything (it may restart or leave the bus; Contour's number, the vendor has none). */
    const val SETTLE_MS = 3000L

    val ERASE_NOTE = "CLEAR (the vendor's flash clear) erases the EQ the Allegro Mini saved and puts the manufacturer's bands back; what else it erases is unknown. " +
        "Contour reads the EQ switch, all five bands and the Global Gain first and writes them back afterwards."

    /** The registers a restore may write: the EQ switch and the band registers. Digital gain (0x66) and the channel flags (0x01) are read only. */
    internal fun restorable(model: KtModelSpec): Set<Int> = setOf(model.registers.enableRegister) + model.registers.bands.flatMap { listOf(it.gainFrequency, it.qType) }

    private fun hex(v: List<Int>) = v.joinToString(" ") { it.hexByte() }

    /**
     * What changed between [before] (the backup) and [after] (the read after CLEAR), one line per register that differs and for the Global Gain. Empty = nothing differs
     * (CLEAR did not run, or erased nothing). Registers are named as the vendor tool names them.
     */
    fun diff(before: KtResetBackup<*>, after: KtResetBackup<*>): List<String> {
        val out = ArrayList<String>()
        val a = after.snapshot.registers.associateBy { it.register }
        for (r in before.snapshot.registers) {
            val now = a[r.register]
            if (now == null) out += "register 0x${r.register.hexByte()} (${name(r.register)}): not read after the reset"
            else if (now.value != r.value) out += "register 0x${r.register.hexByte()} (${name(r.register)}): ${hex(r.value)} -> ${hex(now.value)}"
        }
        val g0 = before.globalGain; val g1 = after.globalGain
        if (g0?.value != g1?.value) out += "register 0x3b (Global Gain): ${g0?.value?.let(::hex) ?: "no reply"} -> ${g1?.value?.let(::hex) ?: "no reply"}"
        return out
    }

    fun name(register: Int): String = when (register) {
        KtCodec.EQ_ENABLE_REGISTER -> "EQ switch"
        in 0x26..0x2F -> "band ${(register - 0x26) / 2 + 1} " + if ((register - 0x26) % 2 == 0) "gain and frequency" else "Q and type"
        KtCodec.DIGITAL_GAIN_REGISTER -> "digital DAC gain"
        KtCodec.GLOBAL_GAIN_REGISTER -> "Global Gain"
        KtCodec.CHANNEL_FLAGS_REGISTER -> "channel flags"
        else -> "register"
    }
}

/**
 * Everything Contour reads from the Allegro Mini before a CLEAR: the whole [snapshot] (EQ switch, the ten band registers, digital gain, channel flags) and the Global Gain (0x3B, [globalGain]).
 * [toText] is the copy for the owner's file (plain lines, register by register), so a reset that was interrupted can still be undone by hand.
 */
class KtResetBackup<out M : KtModelSpec>(val takenAtMs: Long, val snapshot: KtSnapshot<M>, val globalGain: KtRegisterValue?) {
    /**
     * Why a reset must not start with this backup (empty = it may): the Global Gain was not read as a plain step 1-15 (it could not be written back, and the layout of 0x3B is not the one
     * Contour knows), or a register the restore writes is missing.
     */
    fun problems(model: KtModelSpec): List<String> {
        val out = ArrayList<String>()
        if (snapshot.model != model) out += "The backup is of another KT model"
        val have = snapshot.registers.map { it.register }.toSet()
        KtReset.restorable(model).filterNot { it in have }.forEach { out += "Register 0x${it.hexByte()} (${KtReset.name(it)}) was not read" }
        if (globalGain == null) out += "The Global Gain (0x3B) gave no valid reply: it could not be written back"
        else if (KtCodec.globalGainStep(globalGain) == null) out += "The Global Gain (0x3B) reads ${globalGain.value.joinToString(" ") { it.hexByte() }}, not a step 1-15: it could not be written back"
        return out
    }

    fun toText(): String = buildString {
        appendLine(HEADER)
        appendLine("model ${snapshot.model.productName}")
        appendLine("taken $takenAtMs")
        for (r in snapshot.registers.sortedBy { it.register } + listOfNotNull(globalGain)) {
            appendLine("register 0x${r.register.hexByte()} ${r.value.joinToString(" ") { it.hexByte() }}")
        }
    }

    companion object { const val HEADER = "contour-ktmicro-reset-backup 1" }
}

/** The one right to build the CLEAR frame, issued by [KtResetFlow.confirm] and spent by [KtCodec.compileClear] (one frame per ticket). Its constructor is module-internal. */
class KtResetTicket internal constructor(
    val backupTakenAtMs: Long,
    internal val model: KtModelSpec,
    internal val deviceKey: String,
) {
    private var spent = false
    internal fun spend() {
        require(!spent) { "A reset confirmation is good for one reset" }
        spent = true
    }
}

/** What [KtSuspendSession.factoryClear] saw: [acknowledged] = the DAC echoed CLEAR with byte 6 = 3; [note] says what is unknown. Neither proves the reset: the read after it does. */
data class KtResetSent(val acknowledged: Boolean, val note: String?)

/** What [KtSuspendSession.restoreAfterReset] did, line by line; [ok] = everything that had to be written read back as saved. */
data class KtRestoreResult(val lines: List<String>, val ok: Boolean)

/**
 * The state of one reset, in the order it must happen: a complete backup ([begin]), the owner's consent ([confirm], the only source of a [KtResetTicket]), CLEAR sent ([sent]), the
 * read after it compared with the backup ([compared]), the restore ([restored]). Any step out of order is refused. No I/O: the bench tool drives [KtSuspendSession] and tells the flow what happened.
 */
class KtResetFlow<M : KtModelSpec>(private val model: M) {
    enum class Step { START, BACKED_UP, CONFIRMED, SENT, COMPARED, RESTORED }

    var step: Step = Step.START
        private set
    var backup: KtResetBackup<M>? = null
        private set
    var after: KtResetBackup<M>? = null
        private set
    /** What the reset changed (see [KtReset.diff]); empty = nothing, which says the reset may not have run. */
    var changes: List<String> = emptyList()
        private set

    /** The backup is complete and kept: the reset may be asked for. */
    fun begin(taken: KtResetBackup<M>) {
        require(step == Step.START) { "A reset is already under way" }
        require(model.qualified) { "Unqualified KT model" }
        require(model.resetOffered) { "${model.productName} has no reset in Contour: CLEAR (0x43) is never sent to it" }
        val problems = taken.problems(model)
        require(problems.isEmpty()) { "Backup incomplete, nothing sent: " + problems.joinToString("; ") }
        backup = taken
        step = Step.BACKED_UP
    }

    /** The owner confirmed that the DAC may be erased ([ownerConsent] is the owner's yes, never a default). */
    fun confirm(ownerConsent: Boolean): KtResetTicket {
        require(step == Step.BACKED_UP) { "Back the DAC up first" }
        require(ownerConsent) { "The owner has not confirmed the reset" }
        step = Step.CONFIRMED
        val taken = requireNotNull(backup)
        return KtResetTicket(taken.takenAtMs, model, taken.snapshot.deviceKey)
    }

    fun sent() {
        require(step == Step.CONFIRMED) { "No confirmed reset to send" }
        step = Step.SENT
    }

    /** The read after the reset: what it changed, as [KtReset.diff] lists it. */
    fun compared(read: KtResetBackup<M>): List<String> {
        require(step == Step.SENT) { "Nothing was sent" }
        after = read
        changes = KtReset.diff(requireNotNull(backup), read)
        step = Step.COMPARED
        return changes
    }

    fun restored() {
        require(step == Step.COMPARED) { "Compare the DAC with the backup first" }
        step = Step.RESTORED
    }
}
