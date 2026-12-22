package io.github.chronosauros.contour.usb

import io.github.chronosauros.contour.DocumentWriter
import io.github.chronosauros.contour.session.TesterReport
import io.github.chronosauros.contour.session.TesterReport.Delivery
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class ReportSaveTest {
    private val root = createTempDirectory("reports").toFile()
    private var export = ReportSave(root)
    private val events = mutableListOf<String>()
    private val bytes = object : ByteArrayOutputStream() {
        override fun close() {
            events += "closed"
            super.close()
        }
    }
    private val document = DocumentWriter({ bytes }, { false }, { events += "deleted" })
    private val report = delivery("試験 🎧")
    private val url = "https://example.test/add/?upload=1"

    @AfterTest fun clean() {
        root.deleteRecursively()
    }

    private fun delivery(name: String): Delivery.File {
        val raw = Json.parseToJsonElement("""{
            "v":2,"src":"app","usb":{"vid":"AB01","pid":"00CD","name":"$name","serial":"removed"},
            "probe":{"frames":[]},"replay":{"format":"contour-replay-v1","frames":[
            {"op":"READ","mode":"READ_ONLY","tx":"0100","rx":"FF00","path":"removed"}]}
        }""").jsonObject
        return assertIs<Delivery.File>(TesterReport.deliver("https://example.test/add/", raw) { error("link") })
    }

    private suspend fun pick(file: Delivery.File = report) {
        assertTrue(export.start(file, { events += it; true }, { fail("unexpected share") }))
    }

    private suspend fun finish(target: DocumentWriter? = document) {
        export.finish(target, { events += "saved=$it" }, { events += it })
    }

    private fun recreate() {
        val state = mutableMapOf<String, String>()
        export.save { key, value -> state[key] = value }
        assertTrue(state.values.sumOf { it.length } < 150)
        export = ReportSave(root).apply { restore(state::get) }
    }

    @Test fun jsonNameTypeAndExactUtf8BeforeUploadPage() = runTest {
        pick()
        assertEquals("application/json", ReportSave.MIME)
        assertEquals(listOf("contour-report-AB01-00CD.json"), events)
        assertFalse("removed" in report.sanitizedJson)
        finish()
        assertContentEquals(report.sanitizedJson.toByteArray(), bytes.toByteArray())
        assertEquals(listOf(report.fileName, "closed", "saved=true", url), events)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun cancellationIsSilentAndRetryGetsTheNewSnapshot() = runTest {
        pick()
        finish(null)
        assertEquals(listOf(report.fileName), events)
        assertTrue(root.listFiles()!!.isEmpty())
        val retry = delivery("new answers")
        pick(retry)
        finish()
        assertContentEquals(retry.sanitizedJson.toByteArray(), bytes.toByteArray())
        assertEquals(1, events.count { it == url })
    }

    @Test fun rotationInPlaceAndRapidSecondTapKeepTheOriginalRequest() = runTest {
        pick()
        // MainActivity handles orientation changes in place, even when the picker is in front.
        export.save { _, _ -> }
        pick(delivery("different"))
        finish()
        finish()
        assertContentEquals(report.sanitizedJson.toByteArray(), bytes.toByteArray())
        assertEquals(listOf(report.fileName, "closed", "saved=true", url), events)
    }

    @Test fun recreationDuringPickerNeedsOnlySavedStateAndCache() = runTest {
        pick()
        recreate()
        recreate()
        finish()
        assertContentEquals(report.sanitizedJson.toByteArray(), bytes.toByteArray())
        assertEquals(listOf(report.fileName, "closed", "saved=true", url), events)
    }

    @Test fun cancelAfterRecreationConsumesTheTicket() = runTest {
        pick()
        recreate()
        finish(null)
        recreate()
        finish()
        assertEquals(listOf(report.fileName), events)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun outOfSpaceDeletesPartialFileAndAllowsRetry() = runTest {
        pick()
        val full = object : OutputStream() {
            override fun write(b: Int) { throw IOException("no space left") }
        }
        finish(DocumentWriter({ full }, { false }, { events += "deleted" }))
        assertEquals(listOf(report.fileName, "deleted", "saved=false"), events)
        assertTrue(root.listFiles()!!.isEmpty())
        pick()
        finish()
        assertEquals(url, events.last())
    }

    @Test fun closeFailureCannotOpenPageEvenIfCleanupFails() = runTest {
        pick()
        val broken = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("flush failed") }
        }
        finish(DocumentWriter({ broken }, { false }, { throw SecurityException() }))
        assertContentEquals(report.sanitizedJson.toByteArray(), broken.toByteArray())
        assertEquals(listOf(report.fileName, "saved=false"), events)
    }

    @Test fun revokedPermissionPreservesAnExistingDocument() = runTest {
        pick()
        finish(DocumentWriter({ throw SecurityException() }, { throw SecurityException() }, { events += "deleted" }))
        assertEquals(listOf(report.fileName, "saved=false"), events)
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test fun nullOutputRemovesOnlyAnEmptyPlaceholder() = runTest {
        for (empty in listOf(false, true)) {
            events.clear()
            pick()
            finish(DocumentWriter({ null }, { empty }, { events += "deleted" }))
            assertEquals(empty, "deleted" in events)
            assertEquals("saved=false", events.last())
            assertFalse(url in events)
        }
    }

    @Test fun evictedSnapshotNeverTruncatesTheDestination() = runTest {
        pick()
        recreate()
        root.deleteRecursively()
        finish(DocumentWriter({ events += "opened"; bytes }, { true }, { events += "deleted" }))
        assertEquals(listOf(report.fileName, "deleted", "saved=false"), events)
    }

    @Test fun stagingFailureDoesNotLaunchEitherIntentOrBlockRetry() = runTest {
        val unavailable = File(root, "unavailable").apply { writeText("not a directory") }
        export = ReportSave(unavailable)
        assertFalse(export.start(report, { events += "picker"; true }, { events += "shared" }))
        assertTrue(events.isEmpty())
        assertTrue(unavailable.delete())
        pick()
        finish()
        assertEquals(url, events.last())
    }

    @Test fun truncatedReplayIsRejectedAfterRecreation() = runTest {
        pick()
        val snapshot = root.walkTopDown().single { it.isFile }
        snapshot.writeBytes(snapshot.readBytes().dropLast(1).toByteArray())
        recreate()
        finish()
        assertEquals(listOf(report.fileName, "saved=false"), events)
        assertEquals(0, bytes.size())
    }

    @Test fun missingPickerSharesTheSameFileAndNextExportRetiresTheGrantPath() = runTest {
        val shared = mutableListOf<File>()
        repeat(2) {
            assertTrue(export.start(report, { false }, { shared += it }))
            val file = shared.last()
            assertEquals(report.fileName, file.name)
            assertContentEquals(report.sanitizedJson.toByteArray(), file.readBytes())
            recreate()
            finish(null)
            export.shared { events += it }
            assertTrue(file.exists())
        }
        assertEquals(listOf(url, url), events)
        assertNotEquals(shared.first(), shared.last())
        assertFalse(shared.first().exists())
        pick()
        assertFalse(shared.last().exists())
    }

    @Test fun deniedPickerDoesNotShareAndFailedChooserLeavesNoGrantFile() = runTest {
        assertFalse(export.start(report, { throw SecurityException() }, { events += "shared" }))
        assertTrue(events.isEmpty())
        assertFalse(export.start(report, { false }, { throw IOException() }))
        assertTrue(root.listFiles()!!.isEmpty())
        pick()
        finish()
        assertEquals(url, events.last())
    }
}
