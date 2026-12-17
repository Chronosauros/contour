package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.FamilyState
import io.github.chronosauros.contour.core.native.FosiFixtures
import io.github.chronosauros.contour.family.fosi.FosiCodec
import io.github.chronosauros.contour.core.native.FosiSession
import io.github.chronosauros.contour.core.native.NativePort
import io.github.chronosauros.contour.core.native.WriteRefused
import io.github.chronosauros.contour.usb.sim.SimFosi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SimFosiTest {
    private val model = FosiFixtures.ds3

    @Test fun `perf DS3 starts at the captured factory state and a whole send persists across sessions`() {
        val port = SimFosi()
        val session = FosiSession(model, port)
        val captured = FosiSession(model, SimDs3())
        for (slot in model.userSlots) {
            val expected = captured.read(slot)
            val actual = session.read(slot)
            assertEquals(expected.firmware, actual.firmware)
            assertEquals(expected.layout, actual.layout)
            assertEquals(expected.active, actual.active)
            assertEquals(expected.eqSwitch, actual.eqSwitch)
            assertEquals(expected.slots, actual.slots)
            assertEquals(expected.settings, actual.settings)
            assertEquals(expected.bands, actual.bands)
        }

        val bands = listOf(Band("peak", FilterType.PEAK, 1000.0, -4.0, 1.5), Band("bass", FilterType.LOW_SHELF, 100.0, 2.0, 0.71))
        val result = session.write(null, bands, -3.0, explicitHold = true)
        assertTrue(result.verified, result.reason)
        val reopened = FosiSession(model, port)
        val back = reopened.read()
        assertEquals(7, back.active.slot)
        assertEquals("user 1", back.active.name)
        assertEquals(-3, back.active.gainDb)
        assertTrue(back.eqSwitch.on)
        assertEquals(FosiCodec.plan(model, 7, bands, 44100), back.bands)
        assertEquals(captured.read(8).bands, reopened.read(8).bands)
        assertEquals(0, reopened.writeSetting("light", 0, explicitUserAction = true))
        assertEquals(0, reopened.read().settings.ledColour?.state)
    }

    @Test fun `mailbox shows the previous slot first and all seven presets have eight bands`() {
        val port = SimFosi()
        fun ask(frame: FosiCodec.Frame) = port.request(FosiCodec.REPORT_ID, frame.payload, frame::accepts)
        ask(FosiCodec.slotInfoQuery(9))
        val active = FosiCodec.slotInfoQuery(FosiCodec.ACTIVE_SLOT)
        assertEquals(9, FosiCodec.parseSlotInfo(ask(active)).slot)
        assertEquals(0, FosiCodec.parseSlotInfo(ask(active)).slot)
        for (slot in 0..6) {
            val info = FosiCodec.parseSlotInfo(ask(FosiCodec.slotInfoQuery(slot)))
            assertEquals(slot, info.slot)
            for (i in 0..7) {
                val type = if (slot == 5 && i == 0) 9 else if (slot == 5 && i == 6) 10 else 2
                assertEquals(type, FosiCodec.parseBand(ask(FosiCodec.bandQuery(slot, i)), slot, i).nativeType)
            }
        }
    }

    @Test fun `picker reads all names and only the active curve and a preset is never a send or rename target`() {
        val sim = SimFosi()
        val writes = mutableListOf<Pair<Int, Int>>()
        val port = object : NativePort by sim {
            override fun request(id: Int, payload: ByteArray, matches: (ByteArray) -> Boolean): ByteArray {
                val cmd = payload[1].toInt() and 255
                if (cmd in FosiCodec.MUTATING) writes += cmd to (payload[2].toInt() and 255)
                return sim.request(id, payload, matches)
            }
        }
        val session = FosiSession(model, port)
        val start = session.readPicker()
        assertTrue(writes.isEmpty())
        assertEquals(0, start.active.slot)
        assertEquals((0..9).toList(), start.slots.keys.toList())
        assertEquals(listOf("JAZZ", "POP", "ROCK", "CLASIC", "R&B", "3A Game", "FPS", "user 1", "user 2", "user3"), start.slots.values.map { it.name })
        assertFalse(start.eqSwitch.on)
        for (slot in 0..6) {
            val read = session.selectAndRead(slot, true)
            assertEquals(slot, read.active.slot)
            assertEquals(slot, read.slot)
            assertEquals(8, read.bandsRead)
            assertTrue(read.bands.all { it.slot == slot })
            assertFalse(read.eqSwitch.on)
            val state = FamilyState.Fosi(model, read)
            assertTrue(state.importable)
            val eq = assertNotNull(state.importExact())
            assertEquals(8, eq.bands.size)
            if (slot == 5) {
                assertEquals(1.2f.toDouble(), read.bands[0].q)
                assertEquals(1.15f.toDouble(), read.bands[6].q)
                assertEquals(model.shelfWantedQ, eq.bands[0].q)
                assertEquals(model.shelfWantedQ, eq.bands[6].q)
            }
            val profile = Profile("p", "preset", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)
            assertTrue(state.holds(profile))
            assertFalse(state.matches(profile))
            assertTrue("read only" in read.writeBlocker.orEmpty())
            assertFailsWith<IllegalArgumentException> { session.write(slot, eq.bands, 0.0, true) }
            assertFailsWith<IllegalArgumentException> { session.rename(slot, "edit", true) }
            val back = session.readPicker()
            assertEquals(read.active, back.active)
            assertEquals(read.bands, back.bands)
        }
        assertEquals((0..6).map { 0x92 to it }, writes)
        val before = session.readPicker()
        assertTrue(session.writeSwitch(true, true))
        val checked = session.read().withPickerInfo(before)
        assertTrue(checked.eqSwitch.on)
        assertEquals(6, checked.slot)
        assertEquals(before.bands, checked.bands)
        assertEquals(before.slots, checked.slots)
        val playing = FamilyState.Fosi(model, checked)
        val eq = assertNotNull(playing.importExact())
        assertTrue(playing.matches(Profile("p", "FPS", bands = eq.bands, preampDb = eq.preampDb, createdAt = 0, updatedAt = 0)))
        val jazz = session.selectAndRead(0, true)
        assertTrue(jazz.eqSwitch.on)
        assertEquals(-6.0, assertNotNull(FamilyState.Fosi(model, jazz).importExact()).preampDb)
        assertEquals(0x92 to 0, writes.last())
    }

    @Test fun `rename keeps the gain and the chosen slot and a send goes only to that Custom slot`() {
        val port = SimFosi()
        val session = FosiSession(model, port, simulated = true)
        val other = session.read(7)
        val picked = session.selectAndRead(9, true)
        assertEquals(9, picked.active.slot)
        assertEquals(32, picked.bandsRead)
        assertFalse(picked.eqSwitch.on)
        val name = "🎵".repeat(4)
        for (bad in listOf(" ", "a\u0000b", name + "a")) assertFailsWith<IllegalArgumentException> { session.rename(9, bad, true) }
        val renamed = session.rename(9, name, true)
        assertTrue(renamed.verified)
        val held = picked.withSlotInfo(requireNotNull(renamed.readback))
        assertEquals(name, held.active.name)
        assertEquals(held.slots, session.readPicker().slots)
        val bands = listOf(Band("peak", FilterType.PEAK, 400.0, -4.0, 1.0))
        val send = session.write(held.active.slot, bands, -5.0, true)
        assertTrue(send.verified, send.reason)
        val back = requireNotNull(send.readback).withPickerInfo(held)
        assertTrue(back.eqSwitch.on)
        assertEquals(name, back.active.name)
        assertEquals("JAZZ", back.slots.getValue(0).name)
        assertEquals(FosiCodec.plan(model, 9, bands, 44100), back.bands)
        session.selectAndRead(8, true)
        assertTrue(session.rename(9, "Studio 3", true).verified)
        val reopened = FosiSession(model, port, simulated = true).readPicker()
        assertEquals(8, reopened.active.slot)
        assertEquals(-5, reopened.slots.getValue(9).gainDb)
        assertEquals("Studio 3", reopened.slots.getValue(9).name)
        assertEquals(back.bands, session.read(9).bands)
        assertEquals(other.bands, session.read(7).bands)
    }

    @Test fun `BP and band-stop sends use 9F or 48 kHz when idle and read the width back from the mailbox`() {
        val bench = model
        val bands = listOf(FilterType.BAND_PASS, FilterType.BAND_STOP).map { Band(it.name, it, 10000.0, 0.0, 2.0) }
        for ((rate, width) in mapOf(0 to 0.5268973693f, 48000 to 0.5268973693f, 96000 to 0.6641395991f)) {
            val port = SimFosi(rate)
            assertTrue(FosiSession(bench, port).write(7, bands, 0.0, true).verified)
            val read = FosiSession(bench, port).read()
            assertEquals(listOf(width, width), read.audible.map { it.bandwidth.toFloat() })
            assertEquals(listOf(2.0, 2.0), assertNotNull(FamilyState.Fosi(bench, read).importExact()).bands.map { it.q })
        }
    }

    @Test fun `verified upsampling reads back both changes and blocks EQ writes while on`() {
        val session = FosiSession(model, SimFosi())
        assertFailsWith<IllegalArgumentException> { session.writeSetting("upsampling", 1, false) }
        assertEquals(0, session.readSetting("upsampling"))
        assertEquals(1, session.writeSetting("upsampling", 1, true))
        assertEquals(FosiCodec.UPSAMPLING_ON, session.read().writeBlocker)
        assertFailsWith<WriteRefused> { session.write(null, emptyList(), 0.0, true) }
        assertEquals(0, session.writeSetting("upsampling", 0, true))
        assertEquals(0, session.read().settingValue("upsampling"))
    }

    @Test fun `USB mode keeps separate eight-band and 32-band user slots with a shared selection and switch`() {
        val port = SimFosi()
        val session = FosiSession(port.identity, port)
        session.selectAndRead(7, true)
        val before = session.readPicker()
        assertFailsWith<IllegalArgumentException> { session.sendSettingThenLeave("game", 1, true) }
        assertFailsWith<IllegalArgumentException> { session.sendSettingThenLeave("usb-mode", 1, false) }
        session.sendSettingThenLeave("usb-mode", 1, true)
        val alt = port.identity
        assertEquals(FosiFixtures.ds3Uac1.usb, alt.usb)
        assertTrue(alt.uac1)
        val returned = FosiSession(alt, port, simulated = true)
        val snap = returned.readPicker()
        assertEquals(before.bands.take(8), snap.bands)
        assertEquals(8, assertNotNull(FamilyState.Fosi(alt, snap).importExact()).bands.size)
        assertEquals(1, snap.settings.usbMode)
        assertEquals(0xffff00, snap.settings.ledColour?.rgb)
        assertEquals(before.settings.volume, snap.settings.volume)
        assertEquals(null, snap.writeBlocker)
        assertEquals(5, returned.selectAndRead(5, true).slot)
        assertEquals(7, returned.selectAndRead(7, true).slot)
        val sent = returned.write(7, emptyList(), -2.0, true)
        assertTrue(sent.verified)
        assertEquals(8, assertNotNull(sent.readback).bandsRead)
        assertFailsWith<IllegalArgumentException> { returned.rename(7, "name", true) }
        assertFailsWith<IllegalArgumentException> { returned.writeSetting("upsampling", 1, true) }
        assertFalse(FosiCodec.isAllowed(alt, FosiCodec.bandQuery(7, 8).payload))
        assertFalse(FosiCodec.isAllowed(alt, FosiCodec.bandWritePayload(snap.bands.first().copy(index = 8))))
        assertFalse(FosiCodec.isAllowed(alt, FosiCodec.slotWritePayload(6, 0, ByteArray(16))))
        for (game in listOf(1, 2, 0)) {
            returned.sendSettingThenLeave("game", game, true)
            assertEquals(game, FosiSession(port.identity, port).readPicker().settings.game)
        }
        returned.sendSettingThenLeave("usb-mode", 0, true)
        assertEquals(model.usb, port.identity.usb)
        assertFalse(port.identity.uac1)
        val after = FosiSession(port.identity, port).readPicker()
        assertTrue(after.eqSwitch.on)
        assertEquals(before.active, after.active)
        assertEquals(before.settings, after.settings)
        assertEquals(before.bands, after.bands)
    }

    @Test fun `a detach during mode output leaves a single write to verify on the new identity`() {
        val sim = SimFosi()
        var attempts = 0
        val port = object : NativePort by sim {
            override fun send(id: Int, kind: io.github.chronosauros.contour.core.native.NativeHidReports.Kind, payload: ByteArray) {
                attempts++
                sim.send(id, kind, payload)
                throw java.io.IOException("USB disconnected during output")
            }
        }
        FosiSession(model, port).sendSettingThenLeave("usb-mode", 1, true)
        assertEquals(1, attempts)
        assertEquals(1, FosiSession(sim.identity, sim).readPicker().settings.usbMode)
    }

    @Test fun `a BP and band-stop profile and a rename persist on the simulated unit without changing the app record`() {
        val port = SimFosi()
        val bench = model.forBench()
        val session = FosiSession(bench, port)
        val bands = listOf(FilterType.BAND_PASS, FilterType.BAND_STOP).mapIndexed { i, t -> Band("b$i", t, 500.0 * (i + 1), 0.0, 1.0) }
        assertTrue(session.write(9, bands, -5.0, true).verified)
        assertTrue(session.rename(9, "Studio 🎵", true).verified)
        val back = FosiSession(model, port).read()
        assertEquals("Studio 🎵", back.active.name)
        assertEquals(-5, back.active.gainDb)
        assertEquals(listOf(5, 6), back.audible.map { it.nativeType })
        assertTrue(FamilyState.Fosi(model, back).importable)
    }
}
