package io.github.chronosauros.contour.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class RecordV2ValidatorTest {
    private val source = requireNotNull(javaClass.getResource("/example-v2.json")).readText()
    private val record = Json.decodeFromString<DeviceRecord>(source)
    private val peq = record.peq
    private val stored = peq.stored
    private val setting = record.settings.single()

    private fun invalid(candidate: DeviceRecord, vararg expected: String) {
        val report = RecordV2Validator.validate(candidate)
        assertFalse(report.isValid)
        assertEquals(expected.toList(), report.errors)
    }

    private fun withStored(value: PeqBounds) = record.copy(peq = peq.copy(stored = value))

    @Test fun roundTrip() {
        val encoded = Json.encodeToString(record)
        assertEquals(record, Json.decodeFromString<DeviceRecord>(encoded))
        assertTrue("\"schemaVersion\":2" in encoded)
        assertTrue("\"kind\":\"bt-rfcomm\"" in encoded)
        assertTrue(record.transports.first().altIds.single().readOnly)
        assertEquals(DspExecution.REGISTERS, peq.acoustic.dspExecution.value)
        assertEquals(true, peq.wireEncoding.wrapQ30?.value)
        assertEquals(true, setting.storedWritable.value)
        assertFalse(setting.acousticVerified)
        assertEquals(ValidationReport("example-dac", emptyList(), emptyList()), RecordV2Validator.validate(record))
    }

    @Test fun requiredMetadata() {
        invalid(record.copy(schemaVersion = 1), "schemaVersion must be 2")
        invalid(record.copy(id = " "), "id is required")
        invalid(record.copy(name = ""), "name is required")
        invalid(record.copy(vendor = "\t"), "vendor is required")
        invalid(record.copy(transports = emptyList()), "transports must contain at least one entry")
        for (date in listOf("", "2024-2-29", "1900-02-29", "2024-04-31", "2024-13-01", "2024-01-00")) {
            invalid(record.copy(addedAt = date), "addedAt must be a valid YYYY-MM-DD date")
        }
    }

    @Test fun blankLimitEvidenceAcrossLayers() {
        val vendor = requireNotNull(peq.vendorSpec)
        invalid(
            record.copy(
                peq = peq.copy(
                    vendorSpec = vendor.copy(types = vendor.types.copy(evidence = " ")),
                    stored = stored.copy(preampWholeDb = stored.preampWholeDb?.copy(evidence = "")),
                    acoustic = peq.acoustic.copy(dspExecution = peq.acoustic.dspExecution.copy(evidence = "")),
                    wireEncoding = peq.wireEncoding.copy(wrapQ30 = peq.wireEncoding.wrapQ30?.copy(evidence = "")),
                ),
                settings = listOf(setting.copy(storedWritable = setting.storedWritable.copy(evidence = "\n"))),
            ),
            "peq.vendorSpec.types.evidence is required",
            "peq.stored.preampWholeDb.evidence is required",
            "peq.acoustic.dspExecution.evidence is required",
            "peq.wireEncoding.wrapQ30.evidence is required",
            "settings[0].storedWritable.evidence is required",
        )
    }

    @Test fun provenNeedsEvidenceEvenWhenModeIsNone() {
        for (proof in listOf(null, " ")) {
            invalid(record.copy(ab = AbSpec(RamWriteStatus.PROVEN, AbMode.NONE, proof)),
                "ab.evidence is required for proven RAM writes")
        }
    }

    @Test fun ramRequiresProof() {
        for (status in RamWriteStatus.entries - RamWriteStatus.PROVEN) {
            invalid(record.copy(ab = record.ab.copy(ramWrite = status)), "ab.mode ram requires ab.ramWrite proven")
        }
    }

    @Test fun ramStatesWhetherItsBandsNeedTheLatch() {
        invalid(record.copy(ab = record.ab.copy(latch = null)), "ab.latch is required for mode ram")
    }

    private val stableCases = listOf(
        record.copy(stage = Stage.STABLE),
        record.copy(transports = record.transports + TransportSpec(TransportKind.BLE_GATT, Stage.STABLE, true)),
    )

    @Test fun stableRequiresHardwareProof() {
        for (stable in stableCases) {
            assertTrue(RecordV2Validator.validate(stable).isValid)
            for (proofs in listOf(emptyList(), listOf(" "))) {
                invalid(stable.copy(tested = TestedEvidence(proofs)),
                    "tested.hardwareProofs requires hardware evidence for a stable record or transport")
            }
        }
    }

    private fun <T> SourcedLimit<T>.template() = copy(origin = LimitOrigin.UNVERIFIED_TEMPLATE, evidence = "template A")

    @Test fun stableMustDeclareEveryStoredTemplate() {
        for (stable in stableCases) {
            val candidate = stable.copy(peq = peq.copy(stored = stored.copy(gainDb = stored.gainDb.template())))
            invalid(candidate, "peq.stored.gainDb requires an entry in peq.unknown")
            val declared = candidate.copy(peq = candidate.peq.copy(unknown = setOf("stored.gainDb")))
            assertTrue(RecordV2Validator.validate(declared).isValid)
            assertEquals(listOf("peq.stored.gainDb"), RecordV2Validator.validate(candidate).unverifiedFields)
        }
    }

    @Test fun betaAndReportListEveryTemplate() {
        val model = peq.copy(
            vendorSpec = peq.vendorSpec?.run { copy(bands = bands.template()) },
            stored = stored.copy(gainDb = stored.gainDb.template(), shelfQ = stored.shelfQ?.template()),
            acoustic = peq.acoustic.copy(designRateHz = peq.acoustic.designRateHz?.template()),
            wireEncoding = peq.wireEncoding.copy(wrapQ30 = peq.wireEncoding.wrapQ30?.template()),
        )
        for (stage in listOf(Stage.BETA, Stage.REPORT)) {
            val candidate = record.copy(
                stage = stage, peq = model, tested = TestedEvidence(),
                settings = listOf(setting, setting.copy(id = "eq", storedWritable = setting.storedWritable.template())),
            )
            val report = RecordV2Validator.validate(candidate)
            assertTrue(report.isValid, report.errors.toString())
            assertEquals(listOf(
                "peq.vendorSpec.bands", "peq.stored.gainDb", "peq.stored.shelfQ", "peq.acoustic.designRateHz",
                "peq.wireEncoding.wrapQ30", "settings[1].storedWritable",
            ), report.unverifiedFields)
        }
    }

    @Test fun disjointSlots() {
        val slots = record.slots
        invalid(record.copy(slots = slots.copy(user = setOf(1))), "slots.user overlaps slots.stock")
        invalid(record.copy(slots = slots.copy(user = setOf(0))), "slots.user overlaps slots.bypass")
        invalid(record.copy(slots = slots.copy(stock = setOf(0))), "slots.stock overlaps slots.bypass")
    }

    @Test fun reversedRange() {
        invalid(withStored(stored.copy(q = stored.q.copy(value = RangeBounds(2.0, 1.0)))),
            "peq.stored.q.value.min must be <= max")
    }

    @Test fun nonFiniteRange() {
        for (range in listOf(
            RangeBounds(Double.NaN, 1.0), RangeBounds(1.0, Double.POSITIVE_INFINITY),
            RangeBounds(1.0, 2.0, Double.NEGATIVE_INFINITY),
        )) {
            val vendor = requireNotNull(peq.vendorSpec)
            invalid(record.copy(peq = peq.copy(vendorSpec = vendor.copy(freqHz = vendor.freqHz.copy(value = range)))),
                "peq.vendorSpec.freqHz.value must have finite bounds and step")
        }
    }
}
