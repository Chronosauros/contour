package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.ktmicro.KtTestLink
import kotlin.test.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Separate from the cut sweep: supply a whole but corrupt answer to a required
 * comparison GET, then exercise the same field with a valid different value. */
class InvalidReplyMatrixTest {
    private enum class Field(val id: String, val offset: Int, val invalid: Int) {
        ENABLE("jcally-jm12", 6, 0xff),
        SWITCH("fosi-audio-ds3", 2, 2),
        COUNT("fiio-ka15", 6, 0xff),
        CUSTOM_TYPE("moondrop-dusk", 25, 0x7f),
        DAWN_TYPE("moondrop-dawn-pro-2", 33, 0xff),
        MAX_TYPE("crinear-protocol-max", 33, 0xff);

        fun query(p: ByteArray): Boolean = when (this) {
            ENABLE -> p[0].toInt() == 0x24 && p[4].toInt() == 0x52
            SWITCH -> p[1] == 0x9e.toByte()
            COUNT -> p[4].toInt() == 0x18
            CUSTOM_TYPE -> p[3] == 0xdd.toByte() && p[9].toInt() == 1
            DAWN_TYPE, MAX_TYPE -> p[1].toInt() == 9 && p[4].toInt() == 0
        }

        fun different(original: Byte): Int = when (this) {
            ENABLE, SWITCH -> original.toInt() xor 1
            COUNT -> 1
            CUSTOM_TYPE, MAX_TYPE -> 1 // low shelf
            DAWN_TYPE -> 0 // disabled
        }
    }

    @Test fun jm12EnableAfterReturn() = exercise(Field.ENABLE)
    @Test fun ds3FinalEqSwitch() = exercise(Field.SWITCH)
    @Test fun ka15ActiveCount() = exercise(Field.COUNT)
    @Test fun duskCustomMetadataAfterReturn() = exercise(Field.CUSTOM_TYPE)
    @Test fun dawnNativeBand() = exercise(Field.DAWN_TYPE)
    @Test fun maxEnabledBand() = exercise(Field.MAX_TYPE)

    private enum class Input { CONTROL, INVALID, DIFFERENT }

    private fun exercise(field: Field) = runTest {
        val normal = trial(field, Input.CONTROL)
        val lastWrite = normal.indexOfLast { it.mutation }
        assertTrue(lastWrite >= 0)
        val reads = normal.indices.filter { it > lastWrite && normal[it].replied && field.query(normal[it].frame.bytes) }
        // KT requires the same enable byte on opening and closing. For DS3 use
        // the final state, not the earlier poll while the switch settles.
        val cut = if (field == Field.ENABLE) reads.first() else reads.last()
        for (input in listOf(Input.INVALID, Input.DIFFERENT)) {
            val actual = trial(field, input, cut)
            assertEquals(normal.take(cut + 1).map { it.frame }, actual.take(cut + 1).map { it.frame })
            // the Max sends a readback that differs whole once more (a measured difference); never after an unusable reply
            val after = if (resends(field, input)) normal.count { it.mutation } else 0
            assertEquals(after, actual.drop(cut + 1).count { it.mutation }, "Mutation after bad readback")
        }
    }

    private fun resends(field: Field, input: Input) = field == Field.MAX_TYPE && input == Input.DIFFERENT

    private suspend fun TestScope.trial(field: Field, input: Input, cut: Int = -1): List<Transfer> {
        val route = InterruptionRoute(field.id)
        val f = HubFixture(this)
        val device = f.catalog.bind(route.id, ReleaseChannel.BETA)
        val raw = assertNotNull(route.reports(f, device))
        val wire = InterruptionWire(this, device) { error("Unexpected cut") }
        var armed = false
        val injected = mutableListOf<Transfer>()
        val link = wire.wrap(object : ReportLink by raw {
            override suspend fun request(
                reportId: Int, payload: ByteArray, timeoutMs: Int, matches: (ByteArray) -> Boolean,
            ): ByteArray {
                // InterruptionWire passes the changed bytes to the driver's matcher
                // and sets Transfer.replied only on acceptance.
                val answer = raw.request(reportId, payload, timeoutMs, matches)
                if (!armed || wire.attempts.lastIndex < cut || !field.query(payload)) return answer
                val tx = wire.attempts.last()
                assertFalse(tx.mutation)
                injected += tx
                val changed = answer.copyOf()
                val original = answer[field.offset]
                changed[field.offset] = (if (input == Input.INVALID) field.invalid else field.different(original)).toByte()
                assertNotEquals(original, changed[field.offset])
                println("CONTENT ${route.id} $input #${wire.attempts.lastIndex} id=$reportId " +
                    "GET=${payload.toHexString()} raw=${answer.toHexString()} RX=${changed.toHexString()}")
                return changed
            }
        })
        suspend fun attach(handle: String) {
            if (raw is KtTestLink) raw.disconnected = false
            val endpoint = route.endpoint(f, handle)
            f.map(endpoint, link)
            f.show(endpoint)
        }
        try {
            attach("start")
            val copy = route.prepare(f, link)
            wire.arm(null)
            armed = input != Input.CONTROL
            val outcome = runCatching {
                when (val sent = route.perform(f, copy)) {
                    is SendResult.AwaitingReturn -> {
                        f.show()
                        attach("return")
                        sent.awaitVerification()
                    }
                    else -> assertIs<SendResult.Completed>(sent).verification
                }
            }
            val result = outcome.getOrNull()
            val error = outcome.exceptionOrNull()
            println("CONTENT RESULT ${route.id} $input TX=${wire.attempts.size} " +
                "mutations=${wire.attempts.count { it.mutation }} injected=${injected.size} " +
                "accepted=${injected.count { it.replied }} result=${result?.let { it::class.simpleName } ?: error?.message}")
            assertNull(f.store.read())
            if (input == Input.CONTROL) {
                assertIs<VerificationResult.Verified>(outcome.getOrThrow())
                return wire.attempts
            }
            assertTrue(injected.isNotEmpty())
            val rejectedByMatcher = field == Field.DAWN_TYPE && input == Input.INVALID
            // the Max's resend reads band 0 twice more: the slot request and the band share their bytes
            assertEquals(if (field == Field.ENABLE && input == Input.DIFFERENT) 2 else if (resends(field, input)) 3 else 1, injected.size)
            assertTrue(injected.all { it.replied != rejectedByMatcher })
            assertFalse(f.hub.uiState.value.verification is VerificationResult.Verified)
            if (input == Input.DIFFERENT) {
                val back = assertIs<VerificationResult.Mismatch>(outcome.getOrThrow()).readBack
                assertFalse(back.readOnly)
            } else when (field) {
                Field.ENABLE -> {
                    assertEquals(NotConfirmedKind.UNKNOWN, assertIs<VerificationResult.NotConfirmed>(outcome.getOrThrow()).kind)
                    assertIs<HubState.Error>(f.state)
                }
                Field.CUSTOM_TYPE -> {
                    val back = assertIs<VerificationResult.Mismatch>(outcome.getOrThrow()).readBack
                    assertTrue(back.readOnly && back.bands.isEmpty())
                }
                Field.DAWN_TYPE -> assertEquals(NotConfirmedKind.SILENT,
                    assertIs<VerificationResult.NotConfirmed>(outcome.getOrThrow()).kind)
                Field.SWITCH, Field.COUNT, Field.MAX_TYPE -> {
                    val message = assertNotNull(assertIs<IllegalArgumentException>(error).message)
                    when (field) {
                        Field.SWITCH -> assertEquals("Not a DS3 EQ switch reply", message)
                        Field.COUNT -> assertEquals("Invalid active count: 255", message)
                        Field.MAX_TYPE -> assertTrue(message.endsWith("native type"), message)
                        else -> fail("Unexpected parser failure")
                    }
                    assertNull(f.connected.dacState)
                }
            }
            return wire.attempts
        } finally {
            f.hub.close()
        }
    }
}
