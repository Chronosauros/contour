package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class WalkPlayReadbackTest {
    private enum class Sample { INVALID, SILENT, MATCH, DIFFERENT }

    private enum class Row(val device: String, val id: String, val target: Int, val commands: List<Int>) {
        FILTER("aful-ember-01", "ember-filter", 4, listOf(0x11)),
        VOLUME("tanchjim-space-ii", "volume", 31, listOf(0x85, 0x04)),
        MIC("tanchjim-space-ii", "mic", 15, listOf(0x02, 0x01)),
        BALANCE("aful-ember-01", "balance", 5, listOf(0x16, 0x16));

        fun reply(sample: Sample, channel: Int): ByteArray {
            val match = sample == Sample.MATCH
            val invalid = sample == Sample.INVALID
            val data = when (this) {
                FILTER -> intArrayOf(1, if (invalid) 0 else if (match) 5 else 1)
                VOLUME -> intArrayOf(0, if (invalid) 61 else if (match) 31 else 20)
                // Every two-byte signed mic reading decodes. +15 is 00 7f.
                MIC -> intArrayOf(2, 0, if (match) 0x7f else 0)
                // EMBER-01 has channel 1 on the left. f0 would attenuate by 16 steps.
                BALANCE -> intArrayOf(4, channel, 0, if (invalid) 0xf0 else if (match && channel == 1) 0xfb else 0, 0)
            }
            return WalkPlayWire.report(0x80, commands.first(), *data).copyOfRange(1, 64)
        }
    }

    @Test fun invalidEmberFilterCannotRepeatSet() = runTest {
        checkReadback(Row.FILTER, listOf(Sample.INVALID))
    }

    @Test fun invalidSpaceVolumeCannotRepeatSetOrFlash() = runTest {
        checkReadback(Row.VOLUME, listOf(Sample.INVALID))
    }

    @Test fun lostOutputsStillCountAsAttempts() = runTest {
        checkReadback(Row.VOLUME, listOf(Sample.INVALID), drop = true)
    }

    @Test fun timeoutsAndInvalidRepliesShareThreeAttempts() = runTest {
        checkReadback(Row.VOLUME, listOf(Sample.SILENT, Sample.INVALID, Sample.SILENT))
        checkReadback(Row.FILTER, listOf(Sample.INVALID, Sample.SILENT, Sample.INVALID))
    }

    @Test fun validMatchAfterInvalidReplyNeedsNoMoreWrites() = runTest {
        for (row in listOf(Row.FILTER, Row.VOLUME)) {
            checkReadback(row, listOf(Sample.INVALID, Sample.MATCH))
            checkReadback(row, listOf(Sample.INVALID, Sample.SILENT, Sample.MATCH))
        }
    }

    @Test fun onlyMeasuredDifferenceAllowsOneRetryFollowedByANewComparison() = runTest {
        for (row in listOf(Row.FILTER, Row.VOLUME)) {
            checkReadback(row, listOf(Sample.INVALID, Sample.DIFFERENT, Sample.MATCH), retryAfter = 2)
        }
    }

    @Test fun unreadableFilterAfterRetryIsNotTheEarlierDifference() = runTest {
        checkReadback(Row.FILTER, listOf(Sample.INVALID, Sample.DIFFERENT, Sample.INVALID), retryAfter = 2)
    }

    @Test fun unreadableVolumeAfterRetryIsNotTheEarlierDifference() = runTest {
        checkReadback(Row.VOLUME, listOf(Sample.INVALID, Sample.DIFFERENT, Sample.INVALID), retryAfter = 2)
    }

    @Test fun measuredVolumeDifferenceAfterRetryPublishesTheActualLevel() = runTest {
        checkReadback(Row.VOLUME, listOf(Sample.DIFFERENT, Sample.DIFFERENT), retryAfter = 1)
    }

    @Test fun eachBalanceChannelNeedsItsOwnValidReply() = runTest {
        for (channel in 0..1) {
            checkReadback(Row.BALANCE, listOf(Sample.INVALID, Sample.MATCH), affected = channel)
        }
    }

    @Test fun invalidFirstBalanceChannelLeavesBalanceUnknown() = runTest {
        checkReadback(Row.BALANCE, listOf(Sample.INVALID), affected = 0)
    }

    @Test fun invalidSecondBalanceChannelLeavesBalanceUnknown() = runTest {
        checkReadback(Row.BALANCE, listOf(Sample.INVALID), affected = 1)
    }

    @Test fun micSaveRequiresADecodedDifferenceToRepeat() = runTest {
        checkReadback(Row.MIC, listOf(Sample.SILENT))
        checkReadback(Row.MIC, listOf(Sample.DIFFERENT, Sample.MATCH), retryAfter = 1)
    }

    @Test fun oneByteOnTheSecondStereoChannelIsStillSilence() = runTest {
        val f = HubFixture(this)
        val id = "aful-ember-01"
        val raw = f.walk(id)
        val transfers = mutableListOf<String>()
        var verifying = false
        var refreshing = false
        var freshGets = 0
        try {
            f.attach(f.usb(id), object : ReportLink by raw {
                override suspend fun request(
                    reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
                ): ByteArray {
                    if (refreshing) freshGets++ else assertFalse(verifying)
                    return raw.request(reportId, payload, timeoutMs, matches)
                }

                override suspend fun classRequest(req: ClassRequest): Int {
                    if (!req.input) verifying = true
                    if (refreshing) {
                        assertTrue(req.input)
                        freshGets++
                    } else transfers += req.frame().toHexString()
                    val count = raw.classRequest(req)
                    return if (verifying && !refreshing && req.input && req.value == 0x0202) 1 else count
                }
            })
            transfers.clear()
            val sent = assertIs<SendResult.Completed>(f.hub.settings.write("volume", -47, f.epoch, true))
            println("UAC SHORT $transfers")
            assertEquals(listOf("A1010102000A0200", "A1010202000A0200", "21010102000A020080E8",
                "21010202000A020080E8", "A1010102000A0200", "A1010202000A0200"), transfers)
            f.checkUnconfirmedSetting(sent.verification, NotConfirmedKind.SILENT, BusyKind.SETTING, "volume", -47) {
                assertEquals(6, transfers.size)
                refreshing = true
            }
            assertTrue(raw.sent.isEmpty())
            println("FRESH UAC SHORT GET=$freshGets SET=0 SAVE=0")
        } finally {
            f.hub.close()
        }
    }

    @Test fun completeOffGridStereoMeasurementAllowsOneFullyCheckedRetry() = runTest {
        val f = HubFixture(this)
        val id = "aful-ember-01"
        val raw = f.walk(id)
        val transfers = mutableListOf<String>()
        var sets = 0
        try {
            f.attach(f.usb(id), object : ReportLink by raw {
                override suspend fun classRequest(req: ClassRequest): Int {
                    val count = raw.classRequest(req)
                    if (!req.input) sets++
                    if (sets > 0) {
                        val channel = req.value - 0x0200
                        if (req.input && channel == 2 && sets == 2) req.data[0]++
                        transfers += (if (req.input) "GET" else "SET") + "$channel=${req.data.toHexString()}"
                    }
                    return count
                }
            })
            val sent = assertIs<SendResult.Completed>(f.hub.settings.write("volume", -47, f.epoch, true))
            val writes = listOf("SET1=80e8", "SET2=80e8")
            assertEquals(writes + listOf("GET1=80e8", "GET2=81e8") + writes + listOf("GET1=80e8", "GET2=80e8"), transfers)
            assertEquals(-47, assertIs<VerificationResult.Verified>(sent.verification).state.settings["volume"])
            println("UAC $transfers")
        } finally {
            f.hub.close()
        }
    }

    /** The script applies only to the selected GET after SET. Its last sample persists. */
    private suspend fun TestScope.checkReadback(
        row: Row, samples: List<Sample>, retryAfter: Int? = null, affected: Int = 0, drop: Boolean = false,
    ) {
        val f = HubFixture(this)
        val raw = f.walk(row.device)
        val attempts = mutableListOf<Int>()
        val gets = mutableListOf<Int>()
        val readsBeforeOutput = mutableListOf<Int>()
        val trace = mutableListOf<String>()
        val fresh = mutableListOf<String>()
        var refreshing = false
        val link = object : ReportLink by raw {
            override suspend fun send(reportId: Int, kind: ReportKind, payload: ByteArray) {
                assertFalse(refreshing)
                readsBeforeOutput += gets.size
                attempts += payload[1].toInt() and 255
                trace += "OUT ${reportId.toByte().toHexString()}${payload.toHexString()} delivered=${!drop}"
                if (!drop) raw.send(reportId, kind, payload)
            }

            override suspend fun classRequest(req: ClassRequest): Int {
                assertTrue(req.input)
                if (refreshing) fresh += req.frame().toHexString()
                return raw.classRequest(req)
            }

            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                assertEquals(0x4b, reportId)
                if (refreshing) fresh += "4b${payload.toHexString()}"
                else if (attempts.isEmpty()) trace += "PREFLIGHT 4b${payload.toHexString()}"
                if (refreshing || attempts.isEmpty()) return raw.request(reportId, payload, timeoutMs, matches)
                assertEquals(row.commands.first(), payload[1].toInt() and 255)
                val ch = if (row == Row.BALANCE) payload[3].toInt() else 0
                val sample = if (ch != affected) Sample.MATCH else
                    samples.getOrElse(gets.count { it == ch }) { samples.last() }
                gets += ch
                trace += "GET 4b${payload.toHexString()} $sample"
                if (sample == Sample.SILENT) throw LinkTimeoutException("No reply")
                val bytes = row.reply(sample, ch)
                val accepted = matches(bytes)
                trace += "RX 4b${bytes.toHexString()} matched=$accepted"
                assertTrue(accepted, trace.last())
                return bytes
            }
        }
        try {
            f.attach(f.usb(row.device), link)
            assertNotEquals(row.target, assertNotNull(f.read.settings[row.id]))
            trace.clear()
            val result = assertIs<SendResult.Completed>(f.hub.settings.write(row.id, row.target, f.epoch, true, true))
            val verdict = result.verification
            val tag = "${row.device} ${row.id} ch=$affected $samples drop=$drop"
            println("READBACK $tag attempts=$attempts delivered=${raw.sent.size} gets=$gets " +
                "result=${verdict::class.simpleName}\n${trace.joinToString("\n")}")
            val writes = if (retryAfter == null) row.commands else row.commands + row.commands
            assertEquals(writes, attempts, "$tag SET/save attempts")
            assertEquals(List(row.commands.size) { 0 }, readsBeforeOutput.take(row.commands.size))
            assertEquals(if (drop) emptyList() else writes, raw.sent.map { it[1].toInt() and 255 })
            val reads = if (samples.last() in listOf(Sample.MATCH, Sample.DIFFERENT)) samples.size else (retryAfter ?: 0) + 3
            assertEquals(reads, gets.count { it == affected }, tag)
            if (row == Row.BALANCE) {
                val expected = if (affected == 1) listOf(0) + List(reads) { 1 }
                    else List(reads) { 0 } + if (samples.last() == Sample.MATCH) listOf(1) else emptyList()
                assertEquals(expected, gets, tag)
            }
            if (retryAfter != null) {
                assertEquals(List(row.commands.size) { retryAfter }, readsBeforeOutput.drop(row.commands.size), tag)
            }
            assertEquals(verdict, f.hub.uiState.value.verification)
            assertNull(f.store.read())
            assertEquals(1, f.store.writes)
            assertEquals(1, f.store.clears)
            when (samples.last()) {
                Sample.MATCH -> {
                    assertEquals(row.target, assertIs<VerificationResult.Verified>(verdict).state.settings[row.id])
                }
                Sample.SILENT, Sample.INVALID -> {
                    val kind = if (samples.last() == Sample.SILENT) NotConfirmedKind.SILENT else NotConfirmedKind.UNKNOWN
                    val size = trace.size
                    f.checkUnconfirmedSetting(verdict, kind, BusyKind.SETTING, row.id, row.target) {
                        assertEquals(size, trace.size)
                        refreshing = true
                    }
                    assertTrue(fresh.isNotEmpty())
                    assertEquals(writes, attempts)
                    println("FRESH $tag GET=${fresh.size} SET=0 SAVE=0")
                }
                Sample.DIFFERENT -> {
                    val actual = assertIs<VerificationResult.Mismatch>(verdict).readBack
                    assertEquals(20, actual.settings["volume"])
                    assertSame(actual, f.read)
                    assertEquals(FailureCode.MISMATCH, f.hub.uiState.value.failure?.code)
                }
            }
        } finally {
            f.hub.close()
        }
    }
}
