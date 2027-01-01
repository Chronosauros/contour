package io.github.chronosauros.contour.platform

import io.github.chronosauros.contour.core.*
import io.github.chronosauros.contour.device.*
import io.github.chronosauros.contour.model.customDestination
import io.github.chronosauros.contour.session.*
import kotlin.math.abs
import kotlin.math.round
import kotlin.test.*

/** All editor entry points must agree, including alternate transports. */
class DeviceEditorConsistencyTest {
    private val catalog = realCatalog()
    private val differences = mutableListOf<String>()
    private var path = ""

    private fun same(key: String, projected: Any?, editor: Any?) {
        if (projected != editor) differences += "$path $key: $projected -> $editor"
    }

    @Test fun release() = compare(ReleaseChannel.RELEASE)
    @Test fun beta() = compare(ReleaseChannel.BETA)
    @Test fun review() = compare(ReleaseChannel.REVIEW)

    @Test fun ja11CloseEqAndVocalLeaveUser1AsTheSendDestination() {
        val slots = catalog.record("fiio-ja11").slots
        // JA11 firmware 2.20, 0x16 replies in runs 2026-11-11-fiio-ja11-01-mac and -08-mac-presets.
        assertEquals(3, slots.customDestination(SlotRef(4, SlotKind.BYPASS)))
        assertEquals(3, slots.customDestination(SlotRef(0, SlotKind.STOCK)))
    }

    private fun compare(channel: ReleaseChannel) = Proven.asReleaseChannel(channel) {
        val editors = DeviceEditors(catalog, channel)
        var visible = 0
        for (entry in catalog.entries) {
            path = "$channel ${entry.id}"
            val projected = if (ChannelPolicy.allows(entry.stage, channel)) editors.forRecord(catalog.record(entry.id)) else null
            val editor = editors.find(entry.id)
            same("visibility", projected != null, editor != null)
            if (projected != null && editor != null) {
                visible++
                compareEditor(projected, editor)
                compareEditor(editors.forBound(catalog.bind(entry.id, channel)), editor)
            }
        }
        assertEquals(catalog.entries.count { ChannelPolicy.allows(it.stage, channel) }, visible)
        for (id in listOf("fiio-ka15", "fosi-audio-ds3")) {
            path = "$channel $id UAC1"
            val alt = catalog.record(id).transports.single().altIds.single()
            val resolved = assertIs<UsbResolution.Matched>(DeviceResolver(catalog).resolveUsb(alt.vid, alt.pid, alt.productName, channel))
            assertEquals(id, resolved.entry.id)
            val route = if (id == "fosi-audio-ds3") "usb-hid-uac1" else "usb-hid"
            val base = catalog.bind(resolved.entry.id, channel)
            val bound = if (id == "fiio-ka15") assertIs<EndpointBinding>(base)
                .onEndpoint(UnitIdentity(id, route), resolved.route, resolved.usbId) else base
            compareEditor(editors.forBound(bound, route), editors[id, route])
            compareEditor(editors.forRecord(catalog.record(id), route), editors[id, route])
        }
        path = "$channel snowsky-retro-nano BT"
        val retro = catalog.bind("snowsky-retro-nano", channel)
        val bt = retro.record.transports.single { it.kind == TransportKind.BT_RFCOMM }
        val bluetooth = assertIs<EndpointBinding>(retro).onEndpoint(UnitIdentity(retro.record.id, "bt-rfcomm"), bt, null)
        compareEditor(editors.forBound(bluetooth, "bt-rfcomm"), editors.forRecord(retro.record, "bt-rfcomm"))
        println("$channel ${catalog.entries.size} records ($visible visible), 3 variants, ${differences.size} differences")
        assertTrue(differences.isEmpty(), differences.joinToString("\n"))
    }

    private fun compareEditor(projected: DeviceEditorSpec, editor: DeviceEditorSpec) {
        same("caps", projected.caps, editor.caps)
        same("route", projected.routeId, editor.routeId)
        same("preamp", projected.preampMin..projected.preampMax, editor.preampMin..editor.preampMax)
        same("reset", projected.reset, editor.reset)
        same("slot", projected.perSlot, editor.perSlot)
        same("rows", projected.settings.map { it.id }, editor.settings.map { it.id })
        same("preview", projected.settingsPreview, editor.settingsPreview)
        same("info", projected.info.map { it.id }, editor.info.map { it.id })
        same("URL", projected.soundbloomsUrl, editor.soundbloomsUrl)
        val expectedBands = if (projected.routeId == "usb-hid-uac1") 8 else projected.record.peq.stored.bands.value
        assertEquals(expectedBands, editor.caps.bands)
        val peak = Band("p", FilterType.PEAK, 1000.0, 3.0, 1.0)
        val simple = Profile("test", "test", bands = listOf(peak), preampDb = -2.0, createdAt = 0, updatedAt = 0)
        assertTrue(ApoText.fileText(simple, editor).isNotBlank(), path)
        assertNull(editor.trimmed(simple, 1))
        // MAX VOLUME follows the record: a WalkPlay DAC whose preamp is measured and that has no VOLUME of its own.
        val record = editor.record
        val offered = record.family == FamilyId.WALKPLAY && record.settings.none { it.id == "volume" } &&
            record.peq.stored.preamp?.origin == LimitOrigin.MEASURED
        assertEquals(offered, editor.takesVolumeTrim, "$path MAX VOLUME")
        if (editor.takesVolumeTrim) {
            val step = editor.trimStep
            assertEquals(step, editor.volumeRow().step, path)
            // TP35 Pro: the 3 dB peak triggers the unit's own 5 dB cut before MAX VOLUME.
            val base = if (record.id == "epz-tp35-pro") -5.0 else -2.0
            assertEquals(base, editor.shownPreamp(simple))
            assertEquals(base - 8, assertNotNull(editor.trimmed(simple, -8)).preampDb)
            assertEquals(editor.preampMin, assertNotNull(editor.trimmed(simple, -30)).preampDb)
            // a cut off the DAC's grid is refused, never rounded
            if (step > 1) assertNull(editor.trimmed(simple, -7)) else assertEquals(base - 7, assertNotNull(editor.trimmed(simple, -7)).preampDb)
        } else assertNull(editor.trimmed(simple, -8))
        val high = peak.copy(id = "s", type = FilterType.HIGH_SHELF, gainDb = 2.0, q = 0.7)
        val bad = high.copy(freqHz = 0.0, gainDb = 50.0, q = 32.0)
        for (db in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            same("nonfinite", projected.preampRefusal(listOf(peak), db), editor.preampRefusal(listOf(peak), db))
        }
        val rows = listOf(listOf(peak), listOf(peak, high), listOf(bad), listOf(bad.copy(enabled = false), peak),
            listOf(peak.copy(type = FilterType.LOW_PASS)), listOf(high.copy(q = 10.1)),
            listOf(high.copy(gainDb = -9.5)), listOf(peak.copy(q = 51.0 / 256)), listOf(peak.copy(freqHz = 40000.0, gainDb = 15.0)),
            List(projected.caps.bands + 1) { peak.copy(id = "b$it") })
        for ((i, bands) in rows.withIndex()) {
            same("offset", projected.shelfOffset(bands), editor.shelfOffset(bands))
            same("auto", projected.autoRefusal(bands), editor.autoRefusal(bands))
            same("manual", projected.manualForAuto(bands), editor.manualForAuto(bands))
            for (db in listOf(null, -3.2, 20.0, -31.0)) {
                val p = Profile("test", "test", bands = bands, preampDb = db, createdAt = 0, updatedAt = 0)
                val tag = "profile $i preamp $db"
                if (db != null) {
                    same("$tag fits", projected.preampFits(bands, db), editor.preampFits(bands, db))
                    same("$tag refusal", projected.preampRefusal(bands, db), editor.preampRefusal(bands, db))
                }
                if (projected.takesVolumeTrim) for (cut in listOf(-30, -8, -7, -1)) {
                    val expected = projected.trimmed(p, cut)
                    expected?.let {
                        val register = requireNotNull(it.preampDb) + editor.shelfOffset(bands)
                        assertTrue(register in editor.preampMin..0.0)
                        // on the DAC's grid; the shelf offset is added in doubles
                        assertTrue(abs(register / editor.trimStep - round(register / editor.trimStep)) < 1e-6, "$path $register")
                    }
                    same("$tag trim $cut", expected, editor.trimmed(p, cut))
                }
                same("$tag shown", runCatching { projected.shownPreamp(p) }.getOrNull(), runCatching { editor.shownPreamp(p) }.getOrNull())
                same("$tag issues", projected.issues(p), editor.issues(p))
                val before = DeviceFit.blockIssues(projected, p)
                val after = DeviceFit.blockIssues(editor, p)
                same("$tag block", before, after)
                same("$tag headline", projected.invalidEqHeadline(p, before), editor.invalidEqHeadline(p, after))
                same("$tag label", DeviceFit.blockLabel(before), DeviceFit.blockLabel(after))
                same("$tag APO", runCatching { ApoText.fileText(p, projected) }.getOrNull(), runCatching { ApoText.fileText(p, editor) }.getOrNull())
            }
        }
    }
}
