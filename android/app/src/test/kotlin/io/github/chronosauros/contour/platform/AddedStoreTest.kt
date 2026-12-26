package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.AddedDac
import io.github.chronosauros.contour.core.AddedDacs
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.session.DeviceResolver
import io.github.chronosauros.contour.usb.AddedStore
import kotlinx.serialization.json.*
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class AddedStoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val sample = """{"kind":"KT_MICRO","vid":1,"pid":2,"name":"A\/B","bands":8}"""
    private val bad = listOf("null", "4", "[]", """{"kind":"future","nested":[null,false]}""",
        sample.replace("KT_MICRO", "FUTURE"), sample.replace("\"KT_MICRO\"", "false")) +
        listOf("null", "true", "3", "[]", "{}").map { sample.replace("\"A\\/B\"", it) } +
        listOf("null", "[]", "{}", "false", "1.5", "2147483648", "\"abc\"").flatMap { value ->
            listOf(sample.replace(":1,", ":$value,"), sample.replace(":2,", ":$value,"),
                sample.replace(":8}", ":$value}")) + listOfNotNull(if (value == "null") null else sample.dropLast(1) + ""","rate":$value}""")
        }
    private val skipped get() = bad.map(Json::parseToJsonElement)

    @Test fun legacyRowsAndInvalidTypes() {
        val file = folder.newFile()
        val rows = listOf(sample, sample.dropLast(1) + ""","rate":24000}""",
            sample.replace(":1,", ":\"1\",").dropLast(1) + ""","rate":null}""")
        file.writeText((rows + bad).joinToString(",", "[", "]"))
        val result = AddedStore.load(file)
        assertEquals(listOf(null, 24000, null), result.entries.map { it.designRateHz })
        assertTrue(result.entries.all { it.name == "A/B" && it.vid == 1 })
        assertEquals(skipped, result.skipped)
    }

    @Test fun atomicRoundTripAndChannelPruningPreserveSkipped() {
        val prior = AddedDacs.list()
        try {
            val file = folder.newFile()
            // The PJ3 is put back in the Beta, so the two channels prune different rows.
            val catalog = betaCatalog()
            val usb = catalog.record("jcally-pj3").transports.first().usb!!
            val a = AddedDac(AddedDac.Kind.KT_MICRO, 1, 2, "A/B", 8)
            val b = a.copy(vid = usb.vid, pid = usb.pid, name = usb.productName!!, designRateHz = 24000)
            assertTrue(AddedStore.write(file, listOf(a, b), skipped))
            val prefix = """[{"kind":"KT_MICRO","vid":1,"pid":2,"name":"A/B","bands":8},""" +
                """{"kind":"KT_MICRO","vid":${b.vid},"pid":${b.pid},"name":"${b.name}","bands":8,"rate":24000},"""
            assertTrue(file.readText().startsWith(prefix))
            fun check(vararg entries: AddedDac) {
                val read = AddedStore.load(file)
                assertEquals(entries.toList(), read.entries)
                assertEquals(skipped, read.skipped)
                assertEquals(listOf(file), folder.root.listFiles()!!.toList())
            }
            check(a, b)
            assertTrue(AddedStore.update(file, a, false))
            check(b)
            assertTrue(AddedStore.update(file, a, true))
            check(b, a)
            val resolver = DeviceResolver(catalog)
            assertTrue(AddedStore.tryInit(file, resolver, ReleaseChannel.RELEASE))
            check(b, a)
            assertTrue(AddedStore.tryInit(file, resolver, ReleaseChannel.BETA))
            check(a)
            assertFalse(AddedStore.canPrune)
        } finally {
            AddedDacs.set(prior)
        }
    }

    @Test fun failedReplaceLeavesDestinationAndNoTemp() {
        val dir = folder.newFolder()
        assertFalse(AddedStore.write(dir, emptyList(), skipped))
        assertTrue(dir.isDirectory)
        assertEquals(listOf(dir), folder.root.listFiles()!!.toList())
    }
}
