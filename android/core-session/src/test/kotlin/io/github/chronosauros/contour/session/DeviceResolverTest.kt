package io.github.chronosauros.contour.session

import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.device.ReleaseChannel.*
import kotlin.test.*
import kotlinx.serialization.json.Json

class DeviceResolverTest {
    private val catalog = DeviceCatalog(::resourceText)
    private val resolver = DeviceResolver(catalog)

    @Test fun releaseMatchesIdentityLockIncludingAliasesAndNearMisses() {
        val rows = resourceText("identity.lock").lines().drop(1)
        val identities = rows.takeWhile { !it.startsWith("# Near misses") }
        val misses = rows.drop(identities.size + 1).takeWhile { !it.startsWith("# device_filter") }
        assertTrue(identities.size >= 36)
        assertTrue(misses.size >= 81)
        assertEquals(identities.size, catalog.entries.sumOf { entry ->
            entry.transports.sumOf { (if (it.usb == null) 0 else 1) + it.altIds.size }
        })
        for (line in identities) {
            val r = line.split('\t')
            val name = r[5].takeUnless { it == "null" }
            fun resolve(product: String?) = resolver.resolveUsb(r[2].toInt(16), r[3].toInt(16), product, RELEASE)
            if (r[9] == "null") {
                assertEquals(UsbResolution.NotFound, resolve(name), line)
                continue
            }
            val hit = assertIs<UsbResolution.Matched>(resolve(name), line)
            assertEquals(r[0], hit.entry.id)
            assertEquals(r[9], hit.entry.id)
            assertEquals(r[1], hit.entry.family.name.lowercase().replace('_', '-'))
            assertEquals(TransportKind.USB_HID, hit.route.kind)
            assertEquals(r[4].toBooleanStrict(), hit.usbId.matchByName)
            assertEquals(name, hit.usbId.productName)
            assertEquals(r[6], hit.usbId.nameAliases.sorted().toString())
            assertEquals(r[7].toBooleanStrict(), hit.readOnly, line)
            assertEquals(r[8].toBooleanStrict(), hit.readOnly, line)
            for (alias in hit.usbId.nameAliases) assertEquals(hit, resolve(alias))
            if (!hit.usbId.matchByName) assertEquals(hit, resolve("unrelated name"))
        }
        for (line in misses) {
            val r = line.split('\t')
            assertEquals("null", r[4])
            assertEquals(UsbResolution.NotFound,
                resolver.resolveUsb(r[1].toInt(16), r[2].toInt(16), r[3].takeUnless { it == "null" }, RELEASE), line)
        }
        println("USB parity: ${identities.size} identities, ${misses.size} near misses")
    }

    private fun synthetic(vararg entries: CatalogEntry) = DeviceResolver(DeviceCatalog {
        if (it == "catalog/index.json") Json.encodeToString(CatalogIndex(2, entries.toList()))
        else resourceText(it)
    })

    @Test fun uniqueNameWinsButTiesAreNeverResolvedByOrder() {
        val entry = assertNotNull(catalog.entry("fiio-ka15"))
        val route = entry.transports.single().copy(altIds = emptyList())
        val usb = assertNotNull(route.usb)
        fun candidate(id: String, byName: Boolean) = entry.copy(id = id,
            transports = listOf(route.copy(usb = usb.copy(matchByName = byName))))
        val generic = candidate("any", false)
        val exact = candidate("exact", true)
        fun match(vararg rows: CatalogEntry) = synthetic(*rows).resolveUsb(usb.vid, usb.pid, usb.productName, RELEASE)
        assertIs<UsbResolution.Ambiguous>(match(generic, generic.copy(id = "other")))
        assertEquals(exact, assertIs<UsbResolution.Matched>(match(generic, exact)).entry)
        val other = exact.copy(id = "alias", transports = listOf(route.copy(usb = usb.copy(
            productName = "another", nameAliases = setOf(requireNotNull(usb.productName)), matchByName = true))))
        assertEquals(listOf(other, exact), assertIs<UsbResolution.Ambiguous>(match(other, exact)).candidates)
    }

    @Test fun bothDeviceAndRouteMustBeAvailable() {
        val entry = assertNotNull(catalog.entry("fiio-ka15"))
        val route = entry.transports.single()
        for (row in listOf(entry.copy(stage = Stage.REPORT),
            entry.copy(transports = listOf(route.copy(stage = Stage.REPORT))))) {
            fun match(channel: ReleaseChannel) = synthetic(row).resolveUsb(0x2972, 0x104, null, channel)
            assertEquals(UsbResolution.NotFound, match(RELEASE))
            assertEquals(UsbResolution.NotFound, match(BETA))
            assertIs<UsbResolution.Matched>(match(REVIEW))
        }
        val locked = entry.copy(transports = listOf(route.copy(readOnly = true)))
        assertTrue(assertIs<UsbResolution.Matched>(synthetic(locked).resolveUsb(0x2972, 0x104, null, RELEASE)).readOnly)
    }

    @Test fun bluetoothRequiresExactNameAndAnySuppliedUuid() {
        val name = "RETRO NANO"
        val uuid = "00001101-0000-1000-8000-00805f9b34fb"
        val entry = assertNotNull(catalog.entry("snowsky-retro-nano"))
        val route = entry.transports.single { it.kind == TransportKind.BT_RFCOMM }
        for (channel in ReleaseChannel.entries) {
            val hit = assertIs<BtResolution.Matched>(resolver.resolveBluetooth(name, uuid, channel))
            assertEquals(entry, hit.entry)
            assertEquals(route, hit.route)
            assertFalse(hit.readOnly)
            assertEquals(hit, resolver.resolveBluetooth(name, null, channel))
            assertEquals(BtResolution.NotFound, resolver.resolveBluetooth("another", uuid, channel))
            assertEquals(BtResolution.NotFound, resolver.resolveBluetooth(null, uuid, channel))
            assertEquals(BtResolution.NotFound, resolver.resolveBluetooth(name, "wrong", channel))
        }
        val duplicate = entry.copy(id = "duplicate")
        assertIs<BtResolution.Ambiguous>(synthetic(entry, duplicate).resolveBluetooth(name, uuid, RELEASE))
        for (row in listOf(entry.copy(stage = Stage.BETA),
            entry.copy(transports = listOf(route.copy(stage = Stage.BETA))))) {
            val r = synthetic(row)
            assertEquals(BtResolution.NotFound, r.resolveBluetooth(name, uuid, RELEASE))
            assertIs<BtResolution.Matched>(r.resolveBluetooth(name, uuid, BETA))
        }
    }
}
