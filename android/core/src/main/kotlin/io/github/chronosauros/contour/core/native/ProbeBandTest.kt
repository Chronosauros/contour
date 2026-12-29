package io.github.chronosauros.contour.core.native

import io.github.chronosauros.contour.core.native.UnknownTest.MOONDROP_BAND_WRITE_LEN
import io.github.chronosauros.contour.core.native.UnknownTest.NOT_RESTORABLE
import io.github.chronosauros.contour.core.native.UnknownTest.TEST_FREQ
import io.github.chronosauros.contour.core.native.UnknownTest.TEST_GAIN_DB
import io.github.chronosauros.contour.core.native.UnknownTest.TEST_Q
import io.github.chronosauros.contour.family.fiio.FiioCodec
import io.github.chronosauros.contour.family.ktmicro.KtCodec as KtMicroCodec
import io.github.chronosauros.contour.family.walkplay.CayinRu3
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as WalkPlay

internal object ProbeBandTest {
    /** One write of a plan: the bytes after the report id, the acknowledgement to wait for (never required) and the pause after. */
    class W(val op: String, val bytes: ByteArray, val ack: ((ByteArray) -> Boolean)?, val settleMs: Long)

    /** Band 0 as read back: WalkPlay the 37 bytes of its reply, KT the two registers, FiiO the raw registers. */
    sealed interface Band0
    class WpBand0(val raw: ByteArray) : Band0
    class KtBand0(val r26: List<Int>, val r27: List<Int>) : Band0 // the two registers of band 0 (the plan's: 0x26 and 0x27, or the S-Link's 0x37 and 0x38)
    class FiioBand0(val gainTenths: Int, val freq: Int, val qHundredths: Int, val type: Int) : Band0
    class Ru3Band0(val body: ByteArray) : Band0

    val WP_APPLY: ByteArray get() = WalkPlay.TP65_APPLY.copyOfRange(1, 9)
    fun fiioAck(d: ByteArray) = d.size >= 16 && UnknownRead.u(d[4]) == FiioCodec.BAND && UnknownRead.u(d[5]) == 8 && UnknownRead.u(d[15]) == 0xEE
    fun ktAck(reg: Int): (ByteArray) -> Boolean = { d -> d.size >= 10 && UnknownRead.u(d[0]) == reg && UnknownRead.u(d[4]) == KtMicroCodec.WRITE }

    /** The writes that put band 0 of [backup] back, and the band-0 read that must equal them. FiiO frames are built on [link] (the sequence byte runs on). */
    fun restoreWrites(link: UnknownRead.Link, backup: UnknownRead.Backup, qAdjust: Int = 0): List<W> = when (backup) {
        is UnknownRead.WalkPlayBackup -> {
            val b0 = requireNotNull(backup.bands.firstOrNull { it.first == 0 }?.second) { "no band 0 in the backup" }
            require(UnknownRead.u(b0[35]) == backup.slot)
            val raw = ByteArray(37)
            byteArrayOf(0x01, 0x09, (if (backup.vid == UnknownProbe.VID_MOONDROP) MOONDROP_BAND_WRITE_LEN else WalkPlay.BAND_LEN).toByte(), 0, 0, 0, 0).copyInto(raw)
            for (i in 7..33) raw[i] = b0[i]
            raw[35] = requireNotNull(backup.slot).toByte()
            listOf(W("RESTORE_BAND0", raw, null, 20), W("APPLY", WP_APPLY, null, 250))
        }
        is UnknownRead.KtBackup -> {
            val by = backup.registers.toMap()
            val (a, b) = link.plan.ktBand0
            listOf(
                W("RESTORE_${hexWord(a)}", KtMicroCodec.rawRegisterWrite(a, requireNotNull(by[a])), ktAck(a), 20),
                W("RESTORE_${hexWord(b)}", KtMicroCodec.rawRegisterWrite(b, requireNotNull(by[b])), ktAck(b), 20),
            )
        }
        is UnknownRead.FiioBackup -> {
            val b0 = requireNotNull(backup.bands.firstOrNull { it.i == 0 }) { "no band 0 in the backup" }
            val q = b0.qHundredths + qAdjust
            require(b0.qHundredths in 1..0xFFFF && q in 1..0xFFFF)
            listOf(W("RESTORE_BAND0", link.fiio.rawBandWrite(0, b0.gainTenths, b0.freq, q, b0.type).payload(), ::fiioAck, 100))
        }
        is UnknownRead.Gen1Backup -> error("Moondrop gen 1 has no write test")
        is UnknownRead.Ru3Backup -> ProbeCayinRu3.writes("RESTORE_BAND0", backup.bands.first())
    }

    /** The test write(s) of band 0. */
    fun testWrites(link: UnknownRead.Link, backup: UnknownRead.Backup): List<W> = when (backup) {
        is UnknownRead.WalkPlayBackup -> {
            val frame = WalkPlay.bandWriteReport(WalkPlay.BandWrite(0, TEST_FREQ.toDouble(), TEST_GAIN_DB, TEST_Q, WalkPlay.TYPE_PK), requireNotNull(backup.slot),
                if (backup.vid == UnknownProbe.VID_MOONDROP) MOONDROP_BAND_WRITE_LEN else WalkPlay.BAND_LEN)
            listOf(W("WRITE_BAND0", frame.copyOfRange(1, 38), null, 20), W("APPLY", WP_APPLY, null, 250))
        }
        is UnknownRead.KtBackup -> link.plan.ktBand0.let { (a, b) -> listOf(
            W("WRITE_${hexWord(a)}", KtMicroCodec.rawRegisterWrite(a, listOf(0xF6, 0xFF, 0xE8, 0x03)), ktAck(a), 20),
            W("WRITE_${hexWord(b)}", KtMicroCodec.rawRegisterWrite(b, listOf(0xE8, 0x03, 0x00, 0x00)), ktAck(b), 20),
        ) }
        is UnknownRead.FiioBackup -> listOf(W("WRITE_BAND0", link.fiio.rawBandWrite(0, -10, TEST_FREQ, 100, 0).payload(), ::fiioAck, 100))
        is UnknownRead.Gen1Backup -> error("Moondrop gen 1 has no write test")
        is UnknownRead.Ru3Backup -> ProbeCayinRu3.writes("WRITE_BAND0", ProbeCayinRu3.testBody)
    }

    fun readBand0(link: UnknownRead.Link, family: UnknownProbe.Family, vid: Int): Band0? = if (link.plan.row === UnknownProbe.ru3)
        link.ask("BAND0", CayinRu3.bandRead(0)) { CayinRu3.isBand(it, 0) }?.let { Ru3Band0(CayinRu3.body(it)) } else when (family) {
        UnknownProbe.Family.WALKPLAY -> {
            val moondrop = vid == UnknownProbe.VID_MOONDROP
            link.ask("BAND0", UnknownRead.wp(WalkPlay.READ, WalkPlay.CMD_PEQ, if (moondrop) UnknownRead.MOONDROP_BAND_LEN else 0, 0, 0, 0), UnknownRead.wpBandReply(0))
                ?.let { WpBand0(it.copyOfRange(0, minOf(it.size, 37))) }
        }
        UnknownProbe.Family.KT_MICRO -> {
            val (r0, r1) = link.plan.ktBand0
            val a = link.ask(UnknownRead.regName(r0), UnknownRead.ktRead(r0), UnknownRead.ktReply(r0))
            val b = link.ask(UnknownRead.regName(r1), UnknownRead.ktRead(r1), UnknownRead.ktReply(r1))
            if (a != null && b != null) KtBand0((6..9).map { UnknownRead.u(a[it]) }, (6..9).map { UnknownRead.u(b[it]) }) else null
        }
        UnknownProbe.Family.FIIO -> link.ask("BAND0", link.fiio.queryBand(0).payload(), UnknownRead.fiioReply(FiioCodec.BAND, 8) { d -> UnknownRead.u(d[6]) == 0 })?.let { b ->
            FiioBand0(UnknownRead.i16be(b, 7), UnknownRead.u16be(b, 9), UnknownRead.u16be(b, 11), UnknownRead.u(b[13]))
        }
        UnknownProbe.Family.MOONDROP_GEN1, UnknownProbe.Family.SYNAPTICS_CAPE, UnknownProbe.Family.MOONDROP_GEN2_READ -> null
    }

    /** The JavaScript's `matches`: [slack] allows the FiiO Q drift (the DAC stores 0.10 as 0.09), of the test band and of a restore: the Tiny A reads a Q of 3.67 that is written back as 3.68 (02.12.2026), so an exact compare never ends. */
    fun matches(read: Band0?, expected: Band0, slack: Boolean): Boolean = when {
        read == null -> false
        read is WpBand0 && expected is WpBand0 -> (7..33).all { read.raw.getOrElse(it) { 0 } == expected.raw.getOrElse(it) { 0 } } && read.raw.getOrElse(35) { 0 } == expected.raw.getOrElse(35) { 0 }
        read is Ru3Band0 && expected is Ru3Band0 -> read.body.contentEquals(expected.body)
        read is KtBand0 && expected is KtBand0 -> read.r26 == expected.r26 && read.r27 == expected.r27
        read is FiioBand0 && expected is FiioBand0 -> {
            val qOk = if (slack) kotlin.math.abs(read.qHundredths - expected.qHundredths) <= 1 + expected.qHundredths / 250 else read.qHundredths == expected.qHundredths
            qOk && read.gainTenths == expected.gainTenths && read.freq == expected.freq && read.type == expected.type
        }
        else -> false
    }

    /** What band 0 must read like after the writes of [writes]/[backup] (the test band, or the backup's own band 0). */
    fun expectedTest(backup: UnknownRead.Backup, testFrame: ByteArray?): Band0 = when (backup) {
        is UnknownRead.WalkPlayBackup -> WpBand0(requireNotNull(testFrame))
        is UnknownRead.KtBackup -> KtBand0(listOf(0xF6, 0xFF, 0xE8, 0x03), listOf(0xE8, 0x03, 0x00, 0x00))
        is UnknownRead.FiioBackup -> FiioBand0(-10, TEST_FREQ, 100, 0)
        is UnknownRead.Gen1Backup -> error("no write test")
        is UnknownRead.Ru3Backup -> Ru3Band0(ProbeCayinRu3.testBody)
    }

    fun expectedRestore(backup: UnknownRead.Backup, restoreFrame: ByteArray?, plan: UnknownProbe.Plan): Band0 = when (backup) {
        is UnknownRead.WalkPlayBackup -> WpBand0(requireNotNull(restoreFrame))
        is UnknownRead.KtBackup -> backup.registers.toMap().let { KtBand0(requireNotNull(it[plan.ktBand0.first]), requireNotNull(it[plan.ktBand0.second])) }
        is UnknownRead.FiioBackup -> backup.bands.first { it.i == 0 }.let { FiioBand0(it.gainTenths, it.freq, it.qHundredths, it.type) }
        is UnknownRead.Gen1Backup -> error("no write test")
        is UnknownRead.Ru3Backup -> Ru3Band0(backup.bands.first())
    }

    fun testBand(b: UnknownRead.Backup, link: UnknownRead.Link) =
        expectedTest(b, if (b is UnknownRead.WalkPlayBackup) testWrites(link, b).first().bytes else null)

    /** A read-back that would already pass cannot prove that the DAC accepted a write. */
    fun baselineRefusal(b: UnknownRead.Backup, link: UnknownRead.Link): String? {
        val raw = (b as? UnknownRead.WalkPlayBackup)?.bands?.first { it.first == 0 }?.second
        val original = expectedRestore(b, raw, link.plan)
        if (original is FiioBand0 && original.qHundredths == 0) return NOT_RESTORABLE
        return if (matches(original, testBand(b, link), b is UnknownRead.FiioBackup)) "test-band-already-matches" else null
    }

    /** A KT disconnect can split either the test or the restore between its two register writes. */
    fun ours(cur: Band0, b: UnknownRead.Backup, link: UnknownRead.Link): Boolean {
        val test = testBand(b, link)
        if (cur is KtBand0 && test is KtBand0) {
            val original = expectedRestore(b, null, link.plan) as KtBand0
            return (cur.r26 == test.r26 || cur.r26 == original.r26) && (cur.r27 == test.r27 || cur.r27 == original.r27)
        }
        return matches(cur, test, b is UnknownRead.FiioBackup)
    }

    fun slotOf(b: UnknownRead.Backup): Int? = when (b) { is UnknownRead.WalkPlayBackup -> b.slot; is UnknownRead.FiioBackup -> b.slot; is UnknownRead.Gen1Backup -> b.slot; is UnknownRead.Ru3Backup -> b.mode; is UnknownRead.KtBackup -> null }
}
