package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.core.FilterType
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayBoundDevice
import kotlin.test.*

internal fun resourceText(path: String) = requireNotNull(Families::class.java.getResource("/$path")) { path }.readText()
internal val catalogPaths = listOf("catalog/index.json", "catalog/features.json") +
    FamilyId.entries.map { "catalog/families/${it.name.lowercase().replace('_', '-')}.json" }

class DeviceCatalogTest {
    @Test fun allRecordsMatchTheSourceAndBindInEveryChannel() {
        val catalog = DeviceCatalog(::resourceText)
        val ids = catalog.entries.map { it.id }
        val lockedIds = resourceText("identity.lock").lineSequence().drop(1).takeWhile { !it.startsWith("#") }
            .map { it.substringBefore('\t') }.distinct().sorted().toList()
        assertEquals(30, ids.size)
        val resolver = DeviceResolver(catalog)
        for (channel in ReleaseChannel.entries) {
            val count = catalog.entries.count { ChannelPolicy.allows(it.stage, channel) }
            assertEquals(if (channel == ReleaseChannel.RELEASE) 29 else 30, count)
            fun resolve(name: String?) = resolver.resolveUsb(0x31B2, 0x1132, name, channel)
            assertIs<UsbResolution.NotFound>(resolve("Kiwi Ears Chorus"))
            assertIs<UsbResolution.NotFound>(resolve(null))
            val pj3 = resolve("KT0231H HIFI Audio")
            if (channel == ReleaseChannel.RELEASE) assertIs<UsbResolution.NotFound>(pj3)
            else {
                assertEquals("jcally-pj3", assertIs<UsbResolution.Matched>(pj3).entry.id)
                assertTrue(catalog.bind("jcally-pj3", channel).requiresTesterWatch)
            }
        }
        assertEquals(lockedIds, ids)
        assertEquals(FeatureRegistry.parse(resourceText("features.json")).features.sortedBy { it.id },
            catalog.features.features)
        for (entry in catalog.entries) {
            val record = testRecord(entry.id)
            assertEquals(record, catalog.record(entry.id), entry.id)
            assertEquals(CatalogEntry(record.id, record.name, record.vendor, record.family, record.stage,
                record.addedAt, record.transports, record.shortName, record.variant),
                entry.copy(bluetoothName = null, bluetoothSdpUuid = null))
            for (channel in ReleaseChannel.entries) {
                if (!ChannelPolicy.allows(entry.stage, channel)) {
                    assertFailsWith<IllegalArgumentException> { catalog.bind(entry.id, channel) }
                    continue
                }
                val bound = catalog.bind(entry.id, channel)
                // Air Link expands its logical slot map at bind time. Compare both paths after binding.
                val direct = Families[record.family].bind(record, catalog.enabledFeatures(channel))
                assertEquals(direct.record, bound.record)
                assertEquals(direct.requiresTesterWatch, bound.requiresTesterWatch)
                if (entry.id == "nicehck-octave") {
                    val types = assertIs<WalkPlayBoundDevice>(bound).model.caps.types
                    val shelves = channel != ReleaseChannel.RELEASE
                    assertEquals(shelves, bound.requiresTesterWatch)
                    assertEquals(if (shelves) setOf(FilterType.PEAK, FilterType.LOW_SHELF, FilterType.HIGH_SHELF)
                        else setOf(FilterType.PEAK), types)
                }
            }
        }
        println("Catalog parity: ${ids.size} records x ${ReleaseChannel.entries.size} channels")
    }

    @Test fun onlyLoadEachRequestedFamilyOnce() {
        val reads = mutableListOf<String>()
        val catalog = DeviceCatalog { reads += it; resourceText(it) }
        val startup = listOf("catalog/index.json", "catalog/features.json")
        assertEquals(startup, reads)
        val resolver = DeviceResolver(catalog)
        assertIs<UsbResolution.Matched>(resolver.resolveUsb(0x2972, 0x104, null, ReleaseChannel.RELEASE))
        assertIs<BtResolution.Matched>(resolver.resolveBluetooth("RETRO NANO", null, ReleaseChannel.RELEASE))
        assertEquals(startup, reads)
        val ka15 = catalog.record("fiio-ka15")
        assertSame(ka15, catalog.record(ka15.id))
        assertSame(ka15, catalog.recordsFor(FamilyId.FIIO).single { it.id == ka15.id })
        catalog.bind("snowsky-retro-nano", ReleaseChannel.REVIEW)
        assertEquals(startup + "catalog/families/fiio.json", reads)
    }

    @Test fun runtimeFilesExcludeSourceProse() {
        for (path in catalogPaths) {
            val text = resourceText(path)
            println("$path ${text.encodeToByteArray().size} bytes")
            assertFalse('\r' in text)
            assertTrue(text.endsWith('\n'))
            for (key in listOf("notes", "upstream", "evidenceCaveats", "rangesAccepted")) {
                assertFalse("\"$key\"" in text, "$path contains $key")
            }
        }
    }
}
