package io.github.chronosauros.contour.core.native

/**
 * The one line of a device report about what TestWatch knows of an added (TEST) DAC, e.g. `TestWatch 3302:39C3: first send saved=yes, unplug seen=yes, card=shown`. It goes into `probe.notes` of the report
 * (the page takes up to 8 notes of 1-120 characters, so the format of the report does not change) and says whether the first send was saved, why not, whether an unplug was seen and what became of the card.
 * Only yes/no states, the vid:pid and the reason of a refused read-back: no EQ, no path, no serial number, no other device. Pure JVM, so a test pins the line.
 */
object WatchNote {
    /** Every note of this kind starts with it; a report carries one. */
    const val PREFIX = "TestWatch "

    /** The longest reason of a refused read-back the line carries (the line stays under the page's 120 characters). */
    private const val REASON_MAX = 34

    /** What became of the first send on the added DAC. */
    sealed interface Send {
        /** Nothing was sent to the DAC since it was added. */
        data object None : Send
        /** The first send was verified and its read-back is what the next plug-in is compared with. */
        data object Saved : Send
        /** The send ended without a verified read-back. */
        data object Unverified : Send
        /** The send was verified, but `importExact` refused its read-back (so there is nothing to compare the next plug-in with): its first issue, written by the function `reason`. */
        data class Rejected(val reason: String) : Send
    }

    /** The Library card of the unplug test: [NONE] no verdict yet, [SHOWN] open in the Library, [CLOSED] closed with X or by REPORT. */
    enum class Card(val word: String) { NONE("none"), SHOWN("shown"), CLOSED("closed") }

    /** [issue] as the line carries it: the numbers are left out (a band number, a gain, a preamp), control characters too, at most [REASON_MAX] characters. */
    fun reason(issue: String): String =
        issue.replace(Regex("[-+]?\\d+(?:\\.\\d+)?"), "#").filterNot { it.code <= 0x1F || it.code == 0x7F }.trim().take(REASON_MAX)

    private fun hex4(v: Int) = "%04X".format(v)

    fun line(vid: Int, pid: Int, send: Send, unplugSeen: Boolean, card: Card): String {
        val saved = when (send) {
            Send.Saved -> "yes"
            Send.None -> "no (not sent yet)"
            Send.Unverified -> "no (unverified)"
            is Send.Rejected -> "no (rejected: ${send.reason})"
        }
        return "${PREFIX}${hex4(vid)}:${hex4(pid)}: first send saved=$saved, unplug seen=${if (unplugSeen) "yes" else "no"}, card=${card.word}"
    }
}

/**
 * What the replug test of one DAC under test keeps: the EQ the DAC read back at the LAST verified send before the unplug ([reference], as the app's profile text), the USB key of the connection that send was made on ([key], null once the unplug
 * was seen), the answer ([verdict], null until the first read after the replug) and what that read found ([after], an [EqRead] as JSON text, or [afterNote] = why it is not an EQ Contour can open; both null before the verdict and in
 * records written up to 1.9.6-test4, which did not keep it). Pure JVM, so a test pins the order of events; TestWatch keeps one per DAC in its file.
 */
class ReplugWatch(var reference: String? = null, var key: String? = null, var verdict: Boolean? = null, var after: String? = null, var afterNote: String? = null) {
    /** The app saw the DAC leave after the reference was taken: the next connect read is compared with it. */
    val unplugSeen: Boolean get() = reference != null && key == null

    /**
     * A verified send read back [eq] on the connection [connection]: it becomes the reference (a second send before the unplug replaces the first, so the comparison is made with what the DAC holds), and a send after a verdict starts the
     * test again, so a tester can always produce a fresh result (up to 1.9.6-test4 the first verdict was final, and its report could not be made again with the right data). True = taken, so a sheet may ask for the unplug.
     */
    fun onVerifiedSend(eq: String, connection: String): Boolean {
        reference = eq
        key = connection
        verdict = null
        after = null
        afterNote = null
        return true
    }

    /** A verified send whose read-back cannot be taken as an EQ to compare with: what was kept no longer says what the DAC holds, so it is dropped (no verdict can follow). */
    fun onUnusableSend() {
        reference = null
        key = null
        verdict = null
        after = null
        afterNote = null
    }

    /**
     * The DAC left the bus. [sending]: a send is running, so this is the DAC's own SAVE and restart (KT Micro, Moondrop cables), not the owner's unplug. True = the unplug was taken as seen.
     */
    fun onDetached(sending: Boolean): Boolean {
        if (sending || reference == null || verdict != null || key == null) return false
        key = null
        return true
    }

    /**
     * The first read of a connection: after an unplug that was seen, [matches] says whether what the DAC holds is the reference, and [read] what it holds (an [EqRead] as JSON text, or null and the reason). Null = no verdict is due.
     */
    fun onConnectRead(read: () -> Pair<String?, String?> = { null to null }, matches: (reference: String) -> Boolean): Boolean? {
        val ref = reference ?: return null
        if (verdict != null || key != null) return null
        val (eq, why) = read()
        after = eq
        afterNote = if (eq == null) why else null
        return matches(ref).also { verdict = it }
    }
}
