package io.github.chronosauros.contour.core

import io.github.chronosauros.contour.core.native.KtDesignRates
import io.github.chronosauros.contour.core.native.ProbePort
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.device.FeatureRegistry
import io.github.chronosauros.contour.device.RecordV2Loader
import io.github.chronosauros.contour.device.ReleaseChannel
import io.github.chronosauros.contour.device.Stage
import java.io.File
import kotlin.test.*

/** Default gates only. Release uses the 1.9.9 baseline, beta adds the published tester paths. */
class ChannelParityTest {
    private fun Set<FilterType>.names() = map { it.name }.sorted().joinToString(",")

    private fun CatalogCase.state(): String {
        val c = editor.caps
        return "ro=$readOnly eqRo=$eqReadOnly test=$underTest bt=${fiio?.bluetooth != null} types=${c.types.names()}" +
            " gain=${c.gainMinDb}..${c.gainMaxDb} preamp=${editor.preampMin}..${editor.preampMax} wrap=${c.wrapQ30}" +
            " qShelf=${c.qShelfFallback} qHigh=${c.qHighShelfFallback} settings=" +
            editor.settings.joinToString(",") { "${it.id}=${!readOnly && it.writeEnabled}" }
    }

    private fun devices(): Map<String, String> = buildMap {
        val visible = usbCases.filter { it.visible(Proven.releaseChannel) }
        val records = usbCases.groupBy { it.recordId }
        assertEquals(Discovery.catalog.entries.map { it.id }.toSet(), records.keys)
        for ((id, rows) in records.toSortedMap()) {
            val record = editorsFor().find(id)?.let { CatalogCase.get(id) }
            put(id, record?.state() ?: "absent")
            for (row in rows) {
                val found = CatalogCase.resolve(row.vendorId, row.productId, row.productName)
                assertEquals(row in visible, found != null, id)
                assertEquals(if (found == null) null else id, found?.id)
                val key = "$id/${row.vendorId.toString(16)}:${row.productId.toString(16)}"
                assertNull(put(key, "visible=${row in visible} " + (found?.state() ?: "absent")))
            }
        }
        put("RETRO_NANO_BT", CatalogCase.get("snowsky-retro-nano", routeId = "bt-rfcomm").state())
    }

    private fun probe(vid: Int, pid: Int, page: String, size: String, report: String = "4B", name: String? = null): UnknownProbe.Plan? {
        val descriptor = "$page 09 01 A1 01 85 $report 75 08 95 $size 09 01 81 02 95 $size 09 02 91 02 C0"
            .split(" ").map { it.toInt(16).toByte() }.toByteArray()
        return UnknownProbe.plan(vid, listOf(UnknownProbe.Hid(3, descriptor)), false, pid,
            productName = name, audioProtocols = listOf(0x20))
    }

    private fun template(pid: Int): AddedDac.Kind? {
        val plan = assertNotNull(probe(0x3302, pid, "06 01 FF", "3F"))
        val read = UnknownRead.Result(plan.family, plan.vid, true, null, 0, "Custom", 0.0, 8,
            List(8) { UnknownRead.Band(it, "PEAK", 100L * (it + 1), 0.0, 1.0, true) },
            true, null, emptyList(), emptyList())
        return AddedDacs.templateFor(read, plan, "Another DAC", pid)?.kind
    }

    private class KtPort(private val text: Boolean) : ProbePort {
        val extra = mutableListOf<Int>()
        override fun exchange(wire: ByteArray, timeoutMs: Int, match: (ByteArray) -> Boolean): ByteArray? {
            val reply = wire.copyOfRange(1, wire.size)
            val reg = reply[0].toInt() and 255
            if (reg in 0x34..0x3f) extra += reg
            when {
                text -> "TEXT".encodeToByteArray()
                reg % 2 == 1 -> byteArrayOf(100, 0, 8, 0)
                else -> byteArrayOf(0, 0, 100, 0)
            }.copyInto(reply, 6)
            return reply.takeIf(match)
        }
    }

    private fun features(): Map<String, String> {
        fun rate(vid: Int, pid: Int) = KtDesignRates.rateFor(vid, pid, null)?.let { "${it.hz}/${it.basis}" } ?: "none"
        fun kt(vid: Int, pid: Int) = assertNotNull(probe(vid, pid, "06 01 FF", "0A"))
        fun offer(pid: Int) = AddedDac(AddedDac.Kind.WALKPLAY_MAX, 0x3302, pid, "DAC", 10).offeredTypes.names()
        val text = KtPort(true)
        UnknownRead.read(kt(0x3302, 0x232D), text)
        val type = UnknownRead.read(kt(0x3302, 0x2055), KtPort(false)).bands.first().type
        val sLink = kt(0x31B2, 0x3016)
        val cm = probe(0x2B89, 0x7565, "06 01 FF", "0A", name = "UGREEN CM991 USB Audio")
        val position = probe(0x35D8, 0x0123, "05 0C", "3F")
        val ru3 = probe(0x2D87, 0x003B, "06 01 FF", "3F", name = "Cayin RU3 (U2)")
        return sortedMapOf(
            "cape-read" to probe(0x06CB, 0x1595, "05 0C", "3D", "01")?.family.toString(),
            "cm991-read" to "${cm?.family} refused=${cm?.writeRefusal != null}",
            "echo-bp-read" to probe(0x35D8, 0x0F05, "06 02 FF", "3F")?.family.toString(),
            "kt-rate" to "${rate(0x31B2, 0x0021)} rows=${KtDesignRates.TABLE.size} probes=${UnknownProbe.TABLE.size}",
            "kt-text-read" to text.extra.toString(),
            "kt-type8-read" to type,
            "kt3016" to "${sLink.ktBand0} ${rate(0x31B2, 0x3016)}",
            "octave-shelf" to "${offer(0x39C3)} test=${CatalogCase.get("nicehck-octave").underTest} litz=${offer(0x39A4)}",
            "position-read" to "${position?.family} refused=${position?.writeRefusal != null}",
            "scheme15" to template(0x4362).toString(),
            "u3" to rate(0x3302, 0x2043),
            "walkplay-inferred" to template(0x129E).toString(),
        ).apply {
            // without a plan there is no line: the 1.9.9 lock stays as it was
            ru3?.let { put("cayin-ru3", "${it.family} refused=${it.writeRefusal != null}") }
        }
    }

    /** CONTOUR_UPDATE_FIXTURES=1 rewrites the lock, as it does for identity.lock and plans.lock. */
    private fun matchesLock(path: String) {
        val file = File(System.getProperty("contour.repoRoot"), path)
        val actual = buildString {
            devices().forEach { (key, value) -> appendLine("device $key $value") }
            features().forEach { (key, value) -> appendLine("feature $key $value") }
        }
        if (System.getenv("CONTOUR_UPDATE_FIXTURES") == "1") file.writeText(actual)
        assertEquals(file.readText(), actual)
    }

    @Test fun releaseMatches199() = Proven.asReleaseChannel(ReleaseChannel.RELEASE) {
        matchesLock("fixtures/channel-parity-199.lock")
    }

    @Test fun betaMatchesPublishedBetas() = Proven.asReleaseChannel(ReleaseChannel.BETA) {
        matchesLock("fixtures/channel-parity-beta.lock")
    }

    @Test fun compiledCataloguesMatchSource() {
        val root = File(System.getProperty("contour.repoRoot"))
        val catalog = FeatureRegistry.parse(root.resolve("config/features.json").readText())
        assertEquals(catalog, Discovery.catalog.features)
        val ids = usbCases.map { it.recordId }.distinct().sorted()
        assertEquals(ids, Discovery.catalog.entries.associateBy { it.id }.keys.toList())
        for (id in ids) {
            val record = RecordV2Loader.load(root.resolve("devices/$id.json").readText(), id)
            assertEquals(record, Discovery.catalog.record(id), id)
        }
    }

    private fun checkPermissions(review: Boolean) {
        assertEquals(if (review) BuildChannel.PERF else BuildChannel.RELEASE, Proven.channel)
        assertEquals(review, Proven.on(false))
        for (type in listOf(FilterType.LOW_PASS, FilterType.HIGH_PASS)) {
            assertEquals(review, type in editorsFor()["trn-black-pearl"].caps.types, type.name)
        }
        assertEquals(if (review) 6.0 else 0.0, editorsFor()["moondrop-echo-a"].preampMax)
    }

    @Test fun changingChannelReevaluatesDiscoveryAndKeepsReviewPermissionsSeparate() {
        val catalog = Discovery.catalog.features.features
        val stable = mapOf("scheme15" to "WALKPLAY_SCHEME15", "walkplay-inferred" to "WALKPLAY_ECHO")
        val report = mapOf("cape-read" to "SYNAPTICS_CAPE")
        val beta = mapOf(
            "cayin-ru3" to "WALKPLAY refused=false",
            "cm991-read" to "KT_MICRO refused=true",
            "echo-bp-read" to "MOONDROP_GEN2_READ",
            "kt-rate" to "24000/ASSUMED rows=8 probes=9",
            "kt-text-read" to (0x34..0x3f).toList().toString(),
            "kt-type8-read" to "PEAK",
            "kt3016" to "(55, 56) 24000/ASSUMED",
            "octave-shelf" to "HIGH_SHELF,LOW_SHELF,PEAK test=true litz=PEAK",
            "position-read" to "WALKPLAY refused=true",
            "u3" to "24000/CHIP_NAME",
        )
        assertEquals(13, catalog.size)
        fun ids(stage: Stage) = catalog.filter { it.stage == stage }.map { it.id }.toSet()
        assertEquals(stable.keys, ids(Stage.STABLE))
        assertEquals(beta.keys, ids(Stage.BETA))
        assertEquals(report.keys, ids(Stage.REPORT))
        fun enabled() = catalog.map { it.id }.filter(FeatureGates::isEnabled).toSet()
        fun checkOctave(shelves: Boolean) {
            val target = CatalogCase.get("nicehck-octave")
            assertEquals(target, CatalogCase.resolve(0x3302, 0x39c3, "Octave"))
            assertEquals(if (shelves) "HIGH_SHELF,LOW_SHELF,PEAK" else "PEAK", target.caps.types.names())
            assertEquals(shelves, target.underTest)
        }
        val may = "moondrop-may"
        val policies = Discovery.catalog.entries.associateBy { it.id }
        assertFalse(policies.getValue(may).transports.single().readOnly)
        fun checkMay() {
            val target = CatalogCase.get(may)
            assertSame(target.editor, editorsFor()[may])
            assertEquals(may, target.id)
            assertEquals(target, CatalogCase.resolve(0x35D8, 0x1497, "MAY"))
            assertTrue(assertNotNull(target.gen1).writeOn)
            assertTrue(usbCases.filter { it.visible(Proven.releaseChannel) }.any { it.recordId == may })
            assertFalse(target.readOnly)
            assertFalse(target.eqReadOnly)
            assertTrue(target.editor.settings.single().writeEnabled)
            assertTrue(target.editor.settings.single().writeVerified)
            assertFalse(target.underTest)
        }
        val (release, releaseFeatures) = Proven.asReleaseChannel(ReleaseChannel.RELEASE) {
            checkPermissions(false)
            checkMay()
            checkOctave(shelves = false)
            assertEquals(stable.keys, enabled())
            devices() to features()
        }
        Proven.asReleaseChannel(ReleaseChannel.BETA) {
            checkPermissions(false)
            checkMay()
            checkOctave(shelves = true)
            assertEquals(stable.keys + beta.keys, enabled())
            assertEquals(releaseFeatures + beta, features())
            val discovered = devices()
            assertEquals(release.keys, discovered.keys)
            // Include every alternate USB identity and the independent Bluetooth route.
            // The Octave is a feature gate. Records that the Beta adds differ on every USB identity.
            val betaOnly = usbCases.filter { it.visible(ReleaseChannel.BETA) && !it.visible(ReleaseChannel.RELEASE) }
                .flatMap { listOf(it.recordId, "${it.recordId}/${it.vendorId.toString(16)}:${it.productId.toString(16)}") }
            assertEquals(setOf("nicehck-octave", "nicehck-octave/3302:39c3") + betaOnly,
                release.keys.filter { release[it] != discovered[it] }.toSet())
        }
        Proven.asReleaseChannel(ReleaseChannel.REVIEW) {
            checkPermissions(true)
            checkMay()
            checkOctave(shelves = true)
            assertEquals(stable + beta + report, features())
            assertEquals(stable.keys + beta.keys + report.keys, enabled())
            devices()
        }
        Proven.asReleaseChannel(ReleaseChannel.RELEASE) {
            checkPermissions(false)
            checkMay()
            checkOctave(shelves = false)
            assertEquals(stable.keys, enabled())
            assertEquals(release, devices())
            assertEquals(releaseFeatures, features())
        }
    }
}
