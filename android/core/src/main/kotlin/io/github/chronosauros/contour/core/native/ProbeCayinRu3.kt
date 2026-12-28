package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

/** The NEW DAC read and TEST EQ frames of the Cayin RU3 (issue #114). The WalkPlay reads would ask it something else. */
internal object ProbeCayinRu3 {
    /** PEAK -1.0 dB, Q 1.0, 1000 Hz on band 0. */
    val testBody: ByteArray get() = CayinRu3.encode(0, UnknownTest.TEST_FREQ.toDouble(), UnknownTest.TEST_GAIN_DB, UnknownTest.TEST_Q)

    /** One band in RAM and its apply. Never a save. */
    fun writes(op: String, body: ByteArray): List<ProbeBandTest.W> = listOf(
        ProbeBandTest.W(op, CayinRu3.writeFrame(body), null, 25),
        ProbeBandTest.W("APPLY", CayinRu3.applyOne(), null, 250),
    )

    fun mode(link: UnknownRead.Link): Int? = link.ask("MODE", CayinRu3.modeRead(), CayinRu3::isMode)?.let { CayinRu3.mode(it) }

    fun read(link: UnknownRead.Link, acc: UnknownRead.Acc) {
        link.note("Cayin RU3: its own commands, not the WalkPlay ones")
        val version = link.ask("VERSION", CayinRu3.versionRead(), CayinRu3::isVersion) ?: return
        acc.answered = true
        acc.firmware = CayinRu3.version(version).ifEmpty { null }
        val mode = mode(link)
        acc.slot = mode
        if (mode != null && mode != CayinRu3.CUSTOM_PEQ) link.note("mode $mode: Custom PEQ is off, its bank does not play")
        acc.firmware?.takeIf { it != CayinRu3.FIRMWARE }?.let { link.note("firmware $it: Contour writes only ${CayinRu3.FIRMWARE}") }
        val bodies = ArrayList<ByteArray>()
        for (i in 0 until CayinRu3.BANDS) {
            val d = link.ask("BAND$i", CayinRu3.bandRead(i)) { CayinRu3.isBand(it, i) } ?: break
            val body = CayinRu3.body(d)
            bodies += body
            val raw = CayinRu3.raw(body)
            if (!CayinRu3.readable(body)) link.note("BAND$i holds a type, frequency or Q Contour does not know")
            acc.bands += UnknownRead.Band(i, CayinRu3.TYPES[raw.type]?.name ?: "TYPE_${raw.type}", raw.hz.toLong(),
                WalkPlay.jsRound(raw.gainDb * 100) / 100, WalkPlay.jsRound(raw.q * 100) / 100, true)
        }
        acc.bandCount = acc.bands.size
        acc.complete = mode != null && acc.firmware != null && bodies.size == CayinRu3.BANDS && bodies.all(CayinRu3::readable)
        if (mode != null) acc.backup = UnknownRead.Ru3Backup(acc.vid, mode, acc.firmware, bodies)
    }

    /** Why TEST EQ is not offered on a DAC that answered, for the person at the sheet. The bank of another mode is not what plays, so its curve is not shown. */
    fun hint(read: UnknownRead.Result): String? = when {
        read.slot != null && read.slot != CayinRu3.CUSTOM_PEQ -> CayinRu3.CUSTOM_PEQ_OFF
        read.firmware != null && read.firmware != CayinRu3.FIRMWARE -> CayinRu3.otherFirmware(read.firmware)
        read.bands.size == CayinRu3.BANDS && !read.complete -> CayinRu3.UNREADABLE
        else -> null
    }

    /** The trial's strings: the bodies that were read (33 bytes) and the two band frames that were sent (36). */
    fun comparison(backup: UnknownRead.Ru3Backup, test: ByteArray?, back: ByteArray?, restore: ByteArray?, restored: ByteArray?): Map<String, String> =
        listOf("before" to backup.bands.first(), "test" to test?.copyOf(36), "back" to back, "restore" to restore?.copyOf(36), "restored" to restored)
            .mapNotNull { (key, bytes) -> bytes?.let { key to it.toHexString() } }.toMap()
}
