package io.github.chronosauros.contour.family.fiio

import io.github.chronosauros.contour.core.native.SettingRead
import kotlin.test.*

class Ka17BypassTest {
    private val device = bound("fiio-ka17")
    private val config = device.config

    @Test fun capturedSettingsMatchTheirWriteCommands() {
        assertFalse(device.readOnly)
        assertEquals(1, config.reportId)
        assertEquals(setOf(4, 8, 9), config.userSlots)
        val replies = mapOf(
            "volume" to "bb0b000002011000ee", "volume-steps" to "bb0b00000c010000ee",
            "volume-limit" to "bb0b000001013c00ee", "balance" to "bb0b00000702000000ee",
            "filter" to "bb0b000003010000ee", "gain" to "bb0b000004010000ee",
            "buttons" to "bb0b00000d010000ee", "brightness" to "bb0b00000e010500ee",
            "screen-off" to "bb0b00000f011e00ee", "rotation" to "bb0b000010010100ee",
            "language" to "bb0b000011010100ee")
        assertEquals(replies.keys, config.settings.map { it.id }.toSet())
        for (row in config.settings) {
            assertFalse(row.readOnly)
            val read = row.read as SettingRead.FiioGet
            val bytes = replies.getValue(row.id).hexToByteArray()
            assertEquals(read.command, row.writeCommand)
            assertEquals(read.command, bytes[4].toInt())
            assertEquals(bytes[6].toInt(), read.decode(bytes))
        }
    }

    @Test fun balanceMovesTowardTheChosenSide() {
        val row = config.settings.single { it.id == "balance" }
        val get = row.read as SettingRead.FiioGet
        for ((direction, bytes) in listOf(-3 to listOf(3, 0), 0 to listOf(0, 0), 3 to listOf(0, 3))) {
            assertEquals(bytes, DacWrite.payload(row, direction))
            assertTrue(device.settingAllowed(7, bytes))
            val reply = "bb0b00000702".hexToByteArray() + bytes.map(Int::toByte).toByteArray() + byteArrayOf(0, -18)
            assertEquals(direction, get.decode(reply))
        }
        assertFalse(device.settingAllowed(7, listOf(1, 1)))
        assertFalse(device.settingAllowed(7, listOf(7, 0)))
    }

    // 2026-12-30-fiio-ka17, raw-9BnLFS. The ten inactive bands are flat, but the preamp reports AC 44.
    @Test fun bypassReadKeepsUserPreampValidation() {
        val codec = FiioCodec(config)
        val off = "bb0b000016010a00ee".hexToByteArray()
        val user = "bb0b000016010400ee".hexToByteArray()
        val count = "bb0b000018010a00ee".hexToByteArray()
        val preamp = "bb0b00001702ac4400ee".hexToByteArray()
        val bands = listOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000).mapIndexed { i, hz ->
            byteArrayOf(0xbb.toByte(), 11, 0, 0, 21, 8, i.toByte(), 0, 0, (hz shr 8).toByte(),
                hz.toByte(), 0, 71, 0, 0, 0xee.toByte())
        }
        assertFailsWith<IllegalArgumentException> { codec.snapshot(user, count, preamp, bands, user) }
        assertFailsWith<IllegalArgumentException> { codec.snapshot(off, count, preamp, bands, user) }
        assertFailsWith<IllegalArgumentException> { codec.selectUserSlot(7) }
        val read = codec.snapshot(off, count, preamp, bands, off)
        assertEquals(10, read.activeSlot)
        assertEquals(0, read.preampTenths)
        assertEquals(10, read.bands.size)
    }
}
