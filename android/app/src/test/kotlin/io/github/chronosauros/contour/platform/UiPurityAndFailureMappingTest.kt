package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.ui.text
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.*

class UiPurityAndFailureMappingTest {
    @Test fun allFailuresAndReceiptsHaveStandaloneText() {
        val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/values/strings.xml")).getElementsByTagName("string")
        val values = (0 until strings.length).map(strings::item)
            .associate { it.attributes.getNamedItem("name").nodeValue to it.textContent }
        val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        val read = DacState(UnitIdentity("test", "usb-hid"), null, emptyList(), null, fingerprint = "read")
        val receipts = listOf(VerificationResult.Verified(read), VerificationResult.UnverifiedTempRam,
            VerificationResult.Mismatch("different", read), VerificationResult.NotConfirmed("lost"))
        val all = FailureCode.entries.map { it.text() } + receipts.map { it.text() }
        for (res in all) {
            val name = assertNotNull(names[res.id])
            val value = assertNotNull(values[name], name)
            assertTrue(value.isNotBlank() && '%' !in value, name)
        }
        assertEquals(UiText.res(R.string.tune_on_dac_marker), receipts.first().text())
        assertEquals(UiText.res(R.string.failure_mismatch), receipts[2].text())
        val ram = VerificationResult.UnverifiedTempRam.text()
        assertEquals(UiText.res(R.string.reason_dac_state_unknown), ram)
        assertNotEquals(receipts.first().text(), ram)
        assertNotEquals(R.string.tune_ab_preamp_kept, ram.id)
        for (kind in NotConfirmedKind.entries) {
            val result = VerificationResult.NotConfirmed("ignored", kind, 12)
            val expected = when (kind) {
                NotConfirmedKind.UNKNOWN -> UiText.res(R.string.reason_dac_state_unknown)
                NotConfirmedKind.TIMEOUT -> UiText.res(R.string.reason_not_confirmed_timeout, 12)
                NotConfirmedKind.PERMISSION -> UiText.res(R.string.reason_not_confirmed_permission, 12)
                NotConfirmedKind.SILENT -> UiText.res(R.string.reason_not_confirmed_silent)
            }
            assertEquals(expected, result.text())
        }
    }

    @Test fun operationAndStructuredFailureDetailsArePreserved() {
        for ((kind, id) in listOf(BusyKind.READ to R.string.error_read_failed,
            BusyKind.SELECT to R.string.error_switch_failed, BusyKind.RENAME to R.string.error_rename_failed)) {
            assertEquals(UiText.res(id, UiText.res(R.string.failure_no_answer)),
                SessionFailure(FailureCode.TIMEOUT, kind).text())
        }
        val slot = SessionFailure.from(SlotMismatchException(8, 7))
        assertEquals(UiText.res(R.string.failure_slot_numbers, 8, 7), slot.text())
        assertEquals(UiText.res(R.string.failure_slot), SessionFailure(FailureCode.SLOT_MISMATCH).text())
        assertEquals(UiText.res(R.string.ab_unavailable, "Unit"), SessionFailure(FailureCode.RAM_AB_NOT_PROVEN).text("Unit"))
        assertEquals(UiText.res(R.string.ab_blocked), SessionFailure(FailureCode.PERSISTENT_FRAME_IN_TEMP_RAM).text("Unit"))
        assertEquals(UiText.res(R.string.ab_blocked), SessionFailure(FailureCode.RAM_AB_NOT_PROVEN).text())
    }

    @Test fun noDriverBranchingInUi() {
        val ui = File("src/main/kotlin/io/github/chronosauros/contour/ui")
        val files = ui.walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(files.isNotEmpty())
        val forbidden = Regex("""DeviceController|DacClient|BtDac|FamilyState|FamilyId|when\s*\(\s*(?:\w+\.)?family\b""")
        val branch = Regex("""\bprotocol\.(fiio|fosi|echo|moondrop|ktMicro|gen1)\b""")
        val byModel = Regex("""(?:when\s*\(\s*(?:\w+\.)*(?:protocol|record\??\.(?:id|name))\s*\)|(?:protocol|record)\??\.(?:id|name)\s*[!=]=\s*")""")
        files.forEach {
            val source = it.readText()
            assertFalse(forbidden.containsMatchIn(source), it.name)
            assertFalse(branch.containsMatchIn(source), it.name)
            assertFalse(byModel.containsMatchIn(source), it.name)
        }
    }
}
