package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.core.native.GaiaCodec
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.session.*
import io.github.chronosauros.contour.family.walkplay.*
import io.github.chronosauros.contour.family.walkplay.WalkPlayWire as Wire
import kotlin.test.*

class FrameOracleTest {
    private val fixtures = root.resolve("fixtures")
    private val update = System.getenv("CONTOUR_UPDATE_FIXTURES") == "1"

    private fun verify(id: String, path: String, current: String): List<Mismatch> {
        val file = fixtures.resolve(path)
        if (update) {
            file.parentFile.mkdirs()
            file.writeText(current)
        }
        if (!file.isFile) return listOf(Mismatch(id, "lock", 0, path, "missing", "file"))
        return FrameOracle.differences(id, file.readBytes().decodeToString(throwOnInvalidSequence = true), current)
    }

    @Test fun `identity lock matches current catalog and filter`() {
        assertEquals(ids, catalog.entries.map { it.id }.toSet(), "Incomplete catalogue")
        val diffs = verify("identity", "identity.lock", identityLock())
        assertTrue(diffs.isEmpty(), diffs.joinToString("\n"))
    }

    @Test fun `every device plans lock matches byte for byte`() {
        val failures = mutableListOf<String>()
        val plans = ids.mapNotNull { id ->
            runCatching {
                if (catalog.record(id).driver["afterTestTemplate"] != null) compareAddition(id)
                id to planLock(id, update)
            }.getOrElse {
                failures += "FAIL $id planning: $it"
                null
            }
        }
        if (update && failures.isNotEmpty()) fail(failures.joinToString("\n"))
        for ((id, plan) in plans) {
            exportParity("$id.plan", plan)
            runCatching { verify(id, "$id/plans.lock", plan) }
                .onSuccess { diffs -> failures += diffs.map { it.toString() } }
                .onFailure { failures += "FAIL $id/lock: $it" }
        }
        val paths = fixtures.walkTopDown().filter { it.isFile && it.name == "plans.lock" }
            .map { it.relativeTo(fixtures).invariantSeparatorsPath }.toSet()
        val extras = paths - ids.map { "$it/plans.lock" }.toSet()
        if (extras.isNotEmpty()) failures += "FAIL orphan plans: $extras"
        failures.forEach(::println)
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    private fun compareAddition(id: String) {
        val r = catalog.record(id)
        val usb = requireNotNull(r.transports.single().usb)
        val kind = when (r.driver["schemeNo"].toString()) {
            "11" -> AddedDac.Kind.WALKPLAY_ECHO
            "15" -> AddedDac.Kind.WALKPLAY_SCHEME15
            else -> AddedDac.Kind.WALKPLAY_MAX
        }
        val a = AddedDac(kind, usb.vid, usb.pid, requireNotNull(usb.productName), r.peq.stored.bands.value)
        for (ch in listOf(ReleaseChannel.RELEASE, ReleaseChannel.BETA)) {
            val saved = requireNotNull(a.runtimeRecord(catalog.enabledFeatures(ch), id))
            val local = RuntimeDeviceOverlay(catalog, ch, listOf(saved))
            val stock = RuntimeDeviceOverlay(catalog, ch)
            val ep = AttachedEndpoint(PhysicalEndpointId(id), TransportKind.USB_HID, true, a.vid, a.pid, a.name, uac2Audio = true)
            // The record replaces the entry its owner added, and writes in UAC 2.0 only, as the test did.
            for (overlay in listOf(local, stock)) {
                check((overlay.resolveUsb(ep) as UsbResolution.Matched).run { entry.id == id && !readOnly })
                val denied = overlay.resolveUsb(ep.copy(uac2Audio = false)) as UsbResolution.Matched
                check(denied.entry.id == id && denied.readOnly && (overlay.bind(id, true) as WalkPlayBoundDevice).model.readOnly)
            }
            val manual = (local.bind(saved.id, false) as WalkPlayBoundDevice).model
            val target = CatalogCase.get(id, ch)
            val built = requireNotNull(target.model)
            check(manual.added && built.added && !built.readOnly && !manual.readOnly && !built.ram && !built.canReset)
            check(manual.caps == built.caps.copy(name = manual.caps.name) && manual.flat == built.flat)
            fun read(m: WalkPlayModelSpec) = buildList {
                add(Tx(Wire.versionRequest())); add(Tx(Wire.slotRequest()))
                repeat(m.bands) { add(Tx(Wire.bandRequest(it))) }; add(Tx(m.preampRequest()))
            }
            val reads = read(manual)
            check(reads == read(built))
            val ops = operations(id, target)
            val editor = DeviceEditors(catalog, ch) { local }[saved.id]
            for (p in profiles(target) + edgeBounds(target)) {
                val op = ops.single { it.name == p.id }
                check(editor.issues(p) == op.issues)
                if (op.issues.isNotEmpty()) continue
                val plan = WalkPlayPlanner(manual).plan(p.bands, p.preampDb) as WalkPlayPlan.Ready
                check(manual.writeSequence(plan, 0).map { Tx(it.report, it.delayAfterMs) } == op.frames)
            }
            val probe = Wire.bandWriteReport(Wire.BandWrite(0, 1000.0, -1.0, 1.0, Wire.TYPE_PK), 0)
            println("ADD_EQ $id $ch ${reads.size} ${ops.sumOf { it.frames.size }} ${probe.copyOfRange(1,38).toHexString()}")
        }
    }

    @Test fun `hardware recording coverage report PASS FAIL MISSING STALE`() = hardwareCoverage()

    @Test fun `negative control - edge-bounds catches narrower cuts, shelf limits and coefficient policy changes`() {
        val id = "trn-black-pearl"
        val target = CatalogCase.get(id)
        val caps = target.caps
        val protocol = requireNotNull(target.model)
        val expected = operations(id, target).single { it.name == "edge-bounds" }
        // Rebuild both the stimulus and the wire plan under the mutated limits.
        // Each variant must still be writable and differ in a TX byte, not just status.
        fun render(limits: DeviceCapabilities): String {
            val edge = edgeBounds(target, limits)
            val plan = walkPlan(target, edge, limits)
            val tx = protocol.writeSequence(plan, slot = 0).map { Tx(it.report, it.delayAfterMs) }
            return "# $id\n" + Operation(edge.id, tx).render()
        }
        val original = "# $id\n" + expected.render()
        assertEquals(original, render(caps))
        fun expectByteChange(before: String, after: String) {
            val mismatch = assertIs<Mismatch>(FrameOracle.compare(id, before, after))
            assertEquals("edge-bounds", mismatch.operation)
            assertContains(mismatch.detail, "byte ")
        }
        expectByteChange(original, render(caps.copy(gainMinDb = -10.0)))
        expectByteChange(original, render(caps.copy(shelfQMaxOverride = null)))
        expectByteChange(original, render(caps.copy(shelfQScale = 1.0)))
        val noFallback = caps.copy(qShelfFallback = false)
        val plainCuts = render(noFallback)
        expectByteChange(original, plainCuts)
        // Isolate wrapping: the same plain cuts must work with or without the overflow probe.
        expectByteChange(plainCuts, render(noFallback.copy(wrapQ30 = false)))
    }

    @Test fun `edge-bounds writes the release preamp on Micro and Echo-A and fractional tenths on GAIA`() {
        for ((target, db) in listOf(CatalogCase.get("crinear-protocol-micro") to 6.0, CatalogCase.get("moondrop-echo-a") to 0.0)) {
            val id = target.id
            val edge = operations(id, target).single { it.name == "edge-bounds" }
            assertTrue(edge.frames.any { it.hex == WalkPlay.preampWriteReport(db).toHexString() }, id)
        }
        val bt = operations(RETRO, CatalogCase.get(RETRO)).single { it.name == "bt-gaia/write-edge-bounds" }
        assertTrue(bt.frames.any { it.hex == GaiaCodec.writePreamp(1, -35).encode().toHexString() })
    }

    @Test fun `negative control - oracle catches single-byte, length, missing-frame and identity mutations`() {
        fun expect(id: String, op: String, index: Int, expected: String, actual: String, detail: String) {
            val mismatch = assertIs<Mismatch>(FrameOracle.compare(id, expected, actual))
            assertEquals(op, mismatch.operation)
            assertEquals(index, mismatch.frameIndex)
            assertContains(mismatch.detail, detail)
            assertContains(mismatch.toString(), "FAIL ${mismatch.deviceId}/$op frame $index: expected ${mismatch.expected} actual ${mismatch.actual}")
            if (id != "identity") assertEquals(id, mismatch.deviceId)
        }
        for (id in listOf("crinear-protocol-micro", "fiio-ka15", RETRO, "jcally-jm12", "fosi-audio-ds3")) {
            val name = if (id == RETRO) "bt-gaia/write-mixed-shelves" else "mixed-shelves"
            val op = operations(id, CatalogCase.get(id)).single { it.name == name }
            val tx = op.frames
            val index = tx.size / 2
            val original = "# $id\n" + op.render()
            assertEquals(Match, FrameOracle.compare(id, original, original))
            fun mutate(changed: List<Tx>, at: Int, detail: String) {
                expect(id, name, at, original, "# $id\n" + op.copy(frames = changed).render(), detail)
            }
            val bytes = tx[index].hex.hexToByteArray()
            val one = bytes.copyOf()
            one[1] = (one[1].toInt() xor 1).toByte()
            fun replace(frame: Tx) = tx.toMutableList().apply { set(index, frame) }
            mutate(replace(tx[index].copy(hex = one.toHexString())), index, "byte 1")
            mutate(replace(tx[index].copy(hex = bytes.copyOf(bytes.size - 1).toHexString())), index, "length")
            mutate(replace(tx[index].copy(delayAfterMs = tx[index].delayAfterMs + 1)), index, "delayAfterMs")
            mutate(tx.dropLast(1), tx.lastIndex, "frame count")
            expect(id, name, 0, original, original.replace("READY", "REJECTED"), "status")
        }
        val catalog = identityLock()
        val row = catalog.lines().indexOfFirst { it.startsWith("fiio-ka15\t") }
        val changed = catalog.lines().toMutableList().apply { this[row] = this[row].replace("\tfiio\t", "\tother\t") }
        val altered = changed.joinToString("\n")
        expect("identity", "identity", row, catalog, altered, "row")
        assertEquals("fiio-ka15", assertIs<Mismatch>(FrameOracle.compare("identity", catalog, altered)).deviceId)
    }
}
