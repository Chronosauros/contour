@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.chronosauros.contour.platform

import android.content.SharedPreferences
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.*
import io.github.chronosauros.contour.platform.storage.*
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.*
import kotlinx.coroutines.test.*

/** Rebuild the 1.9.12 preference strings from the simulator's exact read words.
 * The label, editor association and verification are three independent comparisons. */
internal class LegacySlotTest : AppSessionFixture() {
    private fun TestScope.checkAssociation(read: DacRead, slot: Int, legacy: String) {
        val scope = if (read.raw.unit.routeId == "usb-hid-uac1") "uac1:" else ""
        val key = "link:$scope${read.target.caps.name}:$slot"
        val data = mutableMapOf(key to "last\n$legacy")
        val type = SharedPreferences::class.java
        val prefs = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            check(method.name == "getString")
            data[args[0]] ?: args[1]
        } as SharedPreferences
        val profiles = SessionProfiles(app.hub, prefs, false, StandardTestDispatcher(testScheduler))
        val before = tx
        assertEquals("last", profiles.link(read))
        assertFalse(profiles.holds(read, assertNotNull(model.current)))
        data[key] = "last\n${legacy}0"
        assertNull(profiles.link(read))
        data["link:$scope${read.target.caps.name}:${read.slot}"] = "new\n${read.fingerprint}"
        assertEquals("new", profiles.link(read))
        assertEquals(before, tx)
    }

    private fun fiio(read: DacRead): String {
        val parts = read.fingerprint.split(':')
        return parts[3] + "|" + parts[4].split('|').joinToString(";") { it.substringAfter(',') }
    }

    @Test fun fiioUserSlotOpensTheLegacyLinkedProfile() = wiring {
        start("k13")
        val read = assertNotNull(device.snapshot)
        checkAssociation(read, assertNotNull(read.slot), fiio(read))
    }

    @Test fun appNamedFiioUserSlotKeepsItsLabelAfterUpgrade() = wiring {
        start("k13")
        val read = assertNotNull(device.snapshot)
        val slot = assertNotNull(read.slot)
        val ledger = AndroidLedgerStore(root)
        val migration = DataMigration(root, catalog, ReleaseChannel.RELEASE, ledger)
        assertEquals("FIIO K13 R2R", read.target.caps.name)
        val key = "FIIO K13 R2R:$slot"
        val prefs = mapOf(key to "Jazz\n${fiio(read)}", "sim:$key" to "Sim\n${fiio(read)}",
            "${read.target.caps.name}:0" to "Factory\n${fiio(read)}")
        migration.migrateSlots(prefs)
        val unit = read.raw.unit
        val row = assertNotNull(ledger.read(unit.recordId, unit.routeId))
        assertEquals(mapOf(slot to "Jazz"), row.names)
        assertEquals("v1:${fiio(read)}", row.fingerprints[slot])
        assertEquals(row.fingerprints[slot], read.raw.localNameKey)
        assertNotEquals(read.fingerprint, row.fingerprints[slot])
        assertFalse(device.localNames)
        ledger.write(row.copy(names = emptyMap()))
        migration.migrateSlots(prefs)
        assertTrue(ledger.read(unit.recordId, unit.routeId)!!.names.isEmpty())
    }

    @Test fun walkPlayUsesTheLegacyTagAndRegisterOrder() = wiring {
        start("micro")
        val read = assertNotNull(device.snapshot)
        val parts = read.fingerprint.split(':')
        val rows = parts[3].split('|').joinToString(";") {
            val (i, hz, gain, q, type) = it.split(',')
            "Registers(index=$i, freq=$hz, q256=$q, gain256=$gain, typeCode=$type)"
        }
        checkAssociation(read, parts[1].toInt(), "$rows|${parts[2]}")
    }

    @Test fun ds3ProfileLinkIncludesRateAndSlotUnlikeItsLabel() = wiring {
        start("ds3-uac1")
        device.editor.tapSlot(7)
        flush()
        val read = assertNotNull(device.snapshot)
        val parts = read.fingerprint.split('|')
        val head = parts.first().split(':')
        val rows = parts.drop(1).joinToString(", ", "[", "]") { hex ->
            val bytes = ByteBuffer.wrap(hex.hexToByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            "RawBand(slot=${bytes.get()}, index=${bytes.get()}, nativeType=${bytes.get()}, " +
                "frequencyBits=${bytes.int}, qBits=${bytes.int}, bandwidthBits=${bytes.int}, gainBits=${bytes.int})"
        }
        checkAssociation(read, 7, "${head.first()}|${head.last()}|$rows")
    }
}
