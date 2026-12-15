// Device catalog generator for :core (applied from core/build.gradle.kts).
//
// Reads the strict-JSON records in <repo>/devices/*.json (and, for the soundblooms.com catalog slugs only, <repo>/docs/devices/supported.json) and writes one Kotlin file, GeneratedDevices, into the build
// directory; build.gradle.kts makes that directory a Kotlin source dir of :core, so compileKotlin runs this task first. Values are emitted as the
// EXISTING types (FiioConfig, FiioCaptureIdentity, SettingPlacement) or the plain data classes of core/devices/CatalogTypes.kt - no runtime JSON,
// no reflection. Behaviour (decoders, codecs, write sequences, the Micro high-shelf emulation) stays hand-written; only data moves here.
// See devices/README.md.
//
// What is generated, per family: every record -> its USB identity row (GeneratedDevices.USB_IDS, in `usb.listOrder`) and the <ID>_VENDOR_ID and
// <ID>_PRODUCT_ID constants; fiio -> FiioConfig; walkplay -> WalkPlayData (caps, preamp policy, factory flat, read bounds) or, for a record that is
// not stable, ReadOnlyWalkPlayData; moondrop -> MoondropData; ktmicro -> KtMicroData (one per record: Allegro Mini, JCally JM12, ...);
// moondrop-gen1 -> MoondropGen1Data (DUSK-SP, MAY: the report-0x01 control-pipe protocol FreeDSP-Studio calls gen 1); fosi -> FosiData (the Fosi Audio DS3: report 1, 63-byte `77 CMD` frames, reply by GET_REPORT Feature).
//
// Gate: a record must carry every key its driver needs, and none of them may be the placeholder "unknown" - the task throws, so the build
// fails. A value the code uses while its record still says "unknown" is not read from the record: it lives in core/devices/PendingRecords.kt
// until the record has a source for it. Free text (notes, conflicts, evidence, reset, hwVolume, src) is never read.
//
// No plugin and no network: groovy.json.JsonSlurper ships with Gradle's own classpath, so F-Droid builds stay offline.
import groovy.json.JsonSlurper
import java.io.File

abstract class GenerateDeviceCatalog : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val records: ConfigurableFileCollection

    /** docs/devices/supported.json: the site generator's list of supported DACs, read only for each record's soundblooms.com catalog page ([soundbloomsSlugs]). */
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val supported: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val recs = mutableListOf<Pair<String, Map<String, Any?>>>()
        for (f in records.files.sortedBy { it.name }) recs += f.name to obj(JsonSlurper().parse(f), f.name)
        val ids = recs.map { str(it.second, "id", it.first) }
        if (ids.toSet().size != ids.size) fail("duplicate record ids: $ids")
        if (recs.none { str(it.second, "family", it.first) == "fiio" }) fail("no record with family \"fiio\" in devices/*.json")
        val walkplayReportIds = recs.filter { str(it.second, "family", it.first) == "walkplay" }
            .map { int(obj(field(it.second, "driver", it.first), "${it.first}.driver"), "reportId", it.first) }.toSet()
        if (walkplayReportIds.size > 1) fail("walkplay records disagree on driver.reportId: $walkplayReportIds (the WalkPlay code has one report id)")
        // The WalkPlay code has one design rate, and one band length per write sequence (WalkPlay.DESIGN_FS, BAND_LEN, TRN_BAND_LEN).
        val stableWalkplay = recs.filter { str(it.second, "family", it.first) == "walkplay" && str(it.second, "status", it.first) == "stable" }
            .map { obj(field(it.second, "driver", it.first), "${it.first}.driver") }
        if (stableWalkplay.map { field(it, "designRateHz", "driver") }.toSet().size > 1) fail("stable walkplay records disagree on driver.designRateHz")
        for ((sequence, group) in stableWalkplay.groupBy { field(it, "writeSequence", "driver") })
            if (group.map { field(it, "bandLen", "driver") }.toSet().size > 1) fail("stable walkplay records with writeSequence \"$sequence\" disagree on driver.bandLen")

        // The KT Micro code has one set of protocol constants (KtMicroCodec): every ktmicro record must state the same ones. Per model are the band register base, the write ack,
        // the types, the ranges, the rates, the Global Gain block and reconnectAfterSave.
        val ktDrivers = recs.filter { str(it.second, "family", it.first) == "ktmicro" }.map { str(it.second, "id", it.first) to obj(field(it.second, "driver", it.first), "${it.first}.driver") }
        for (k in listOf("reportId", "payloadBytes", "readOp", "saveCommand", "eqEnableRegister", "eqEnableOn", "eqEnableOff", "digitalGainRegister", "globalGainRegister"))
            if (ktDrivers.map { (id, d) -> usbId(field(d, k, "$id.driver"), "$id.driver.$k") }.toSet().size > 1)
                fail("ktmicro records disagree on driver.$k (the KT code has one value; KtMicroCodec): ${ktDrivers.map { (id, d) -> "$id=${d[k]}" }}")

        val out = StringBuilder()
        out.append("// GENERATED by :core:generateDeviceCatalog from devices/*.json - do not edit; change the record.\n")
        out.append("package io.github.chronosauros.contour.core.devices\n\n")
        out.append("import io.github.chronosauros.contour.core.FilterType\n")
        out.append("import io.github.chronosauros.contour.core.ShelfForm\n")
        out.append("import io.github.chronosauros.contour.core.ShelfLimits\n")
        out.append("import io.github.chronosauros.contour.core.native.DacSettings\n")
        out.append("import io.github.chronosauros.contour.core.native.FiioBluetooth\n")
        out.append("import io.github.chronosauros.contour.core.native.FiioCaptureIdentity\n")
        out.append("import io.github.chronosauros.contour.core.native.FiioConfig\n")
        out.append("import io.github.chronosauros.contour.core.native.SettingPlacement\n")
        out.append("import kotlin.math.sqrt\n\n")
        out.append("internal object GeneratedDevices {\n")
        usbIds(out, recs)
        soundbloomsSlugs(out, JsonSlurper().parse(supported.get().asFile), ids)
        for ((file, rec) in recs) when (val family = str(rec, "family", file)) {
            "fiio" -> fiioRecord(out, file, rec)
            "walkplay" -> if (str(rec, "status", file) == "stable") walkplayRecord(out, file, rec) else readOnlyWalkplayRecord(out, file, rec)
            "moondrop" -> moondropRecord(out, file, rec)
            "ktmicro" -> ktmicroRecord(out, file, rec)
            "moondrop-gen1" -> moondropGen1Record(out, file, rec)
            "fosi" -> fosiRecord(out, file, rec)
            else -> fail("$file: family \"$family\" has no driver in the generator (fiio | walkplay | moondrop | ktmicro | moondrop-gen1 | fosi)")
        }
        out.append("}\n")

        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        val target = File(dir, "io/github/chronosauros/contour/core/devices/DeviceCatalog.kt")
        target.parentFile.mkdirs()
        target.writeBytes(out.toString().toByteArray(Charsets.UTF_8))
    }

    // ---- USB identity of every record -------------------------------------------------------------------------------

    private fun usbIds(out: StringBuilder, recs: List<Pair<String, Map<String, Any?>>>) {
        class Row(val order: Int, val text: String, val key: String, val valName: String, val id: String, val matchByName: Boolean, val names: List<String>)
        val rows = recs.map { (file, rec) ->
            val id = str(rec, "id", file)
            val usb = obj(field(rec, "usb", id), "$id.usb")
            for (k in listOf("vid", "pid")) noUnknown(field(usb, k, "$id.usb"), "$id.usb.$k")
            val vid = usbId(field(usb, "vid", "$id.usb"), "$id.usb.vid")
            val pid = usbId(field(usb, "pid", "$id.usb"), "$id.usb.pid")
            val matchByName = bool(usb, "matchByName", "$id.usb")
            val productName = when (val v = field(usb, "productName", "$id.usb")) {
                "unknown" -> if (matchByName) fail("$id.usb.productName is \"unknown\" but usb.matchByName is true: a name match needs the name") else null
                is String -> v
                else -> fail("$id.usb.productName must be a string")
            }
            val aliases = if (usb.containsKey("nameAliases")) list(usb["nameAliases"], "$id.usb.nameAliases").map { it as? String ?: fail("$id.usb.nameAliases must hold strings") } else emptyList()
            if (aliases.isNotEmpty() && !matchByName) fail("$id.usb.nameAliases only count when usb.matchByName is true")
            val recognisedBy = when (val r = str(usb, "recognisedBy", "$id.usb")) {
                "find" -> "FIND"
                "findDevice" -> "FIND_DEVICE"
                else -> fail("$id.usb.recognisedBy \"$r\" is not find | findDevice")
            }
            if (recognisedBy == "FIND" && matchByName) fail("$id.usb.recognisedBy is \"find\" (VID:PID only, no product name) but usb.matchByName is true: use \"findDevice\"")
            val order = int(usb, "listOrder", "$id.usb")
            val main = Row(order, "    val ${ident(id)}_USB: UsbIdentity = UsbIdentity(${ks(id)}, ${ks(str(rec, "name", id))}, $vid, $pid, ${productName?.let { ks(it) } ?: "null"}, $matchByName, " +
                "${if (aliases.isEmpty()) "emptyList()" else "listOf(" + aliases.joinToString(", ") { ks(it) } + ")"}, Recognition.$recognisedBy)\n",
                "%04X:%04X".format(vid, pid), "${ident(id)}_USB", id, matchByName, listOfNotNull(productName) + aliases)
            // `usb.altIds`: the same unit under another VID:PID (the KA15 with USB AUDIO set to UAC 1.0 enumerates as 2972:0103). An alternate identity is always
            // found by VID, PID and its exact USB name (findDevice), whatever the main identity uses, so a PID another product may also use is never taken alone.
            val alts = if (usb.containsKey("altIds")) list(usb["altIds"], "$id.usb.altIds").mapIndexed { i, e ->
                val at = "$id.usb.altIds[$i]"
                val a = obj(e, at)
                (a.keys - setOf("vid", "pid", "productName", "listOrder", "note", "writes")).takeIf { it.isNotEmpty() }?.let { fail("$at has unknown keys $it (vid | pid | productName | listOrder | note | writes)") }
                noUnknown(field(a, "pid", at), "$at.pid")
                val altVid = if ("vid" in a) usbId(a["vid"], "$at.vid") else vid
                val altPid = usbId(field(a, "pid", at), "$at.pid")
                if (altVid == vid && altPid == pid) fail("$at repeats the primary USB identity")
                val altName = str(a, "productName", at)
                if (altName == "unknown") fail("$at.productName is \"unknown\": an alternate identity is found by its exact USB name")
                str(a, "note", at)
                // `writes` (optional, default true): false = the unit is recognised and read under this PID but never written (the JIEZI in UAC 1.0, test of 06.12.2026)
                val writes = if (a.containsKey("writes")) (a["writes"] as? Boolean ?: fail("$at.writes must be true or false")) else true
                val valName = if (altVid == vid) "${ident(id)}_USB_%04X".format(altPid) else "${ident(id)}_USB_%04X_%04X".format(altVid, altPid)
                Row(int(a, "listOrder", at), "    val $valName: UsbIdentity = UsbIdentity(${ks(id)}, ${ks(str(rec, "name", id))}, $altVid, $altPid, ${ks(altName)}, true, emptyList(), Recognition.FIND_DEVICE${if (writes) "" else ", writes = false"})\n",
                    "%04X:%04X".format(altVid, altPid), valName, id, true, listOf(altName))
            } else emptyList()
            listOf(main) + alts
        }.flatten()
        if (rows.map { it.order }.toSet().size != rows.size) fail("usb.listOrder is not unique across the records")
        // One VID:PID may serve several records only when the USB product name tells them apart: every record of that VID:PID matches by name and no exact name is shared.
        for ((key, group) in rows.groupBy { it.key }.filter { it.value.size > 1 }) {
            val unnamed = group.filter { !it.matchByName }
            if (unnamed.isNotEmpty()) fail("records ${group.map { it.id }} share USB $key but ${unnamed.map { it.id }} has usb.matchByName false: a shared VID:PID needs a name match in every record")
            val names = group.flatMap { g -> g.names.map { it to g.id } }
            names.groupBy { it.first }.filter { it.value.size > 1 }.forEach { (n, who) -> fail("records ${who.map { it.second }} share USB $key and the USB name \"$n\": the names must be disjoint") }
        }
        out.append("\n")
        for (r in rows) out.append(r.text)
        out.append("\n    /** The USB identity of every record, in `usb.listOrder` (the order of the Android attach filter). */\n")
        out.append("    val USB_IDS: List<UsbIdentity> = listOf(${rows.sortedBy { it.order }.joinToString(", ") { it.valName }})\n")
        // The alternate identities of each record that has some (`usb.altIds`), in the record's order: <ID>_ALT_USB.
        for ((id, alts) in rows.groupBy { it.id }.mapValues { (_, g) -> g.drop(1) }.filter { it.value.isNotEmpty() })
            out.append("    val ${ident(id)}_ALT_USB: List<UsbIdentity> = listOf(${alts.joinToString(", ") { it.valName }})\n")
    }

    // ---- soundblooms.com catalog page of every supported record ---------------------------------------------------------------------------

    /**
     * SOUNDBLOOMS_SLUGS: record id -> the slug of its page in the soundblooms.com DAC catalog, from `soundbloomsSlug` in docs/devices/supported.json (the site generator
     * writes it from the device page's specs link; soundblooms.com reads the same file through /api/contour-sync, so the app links the page the site has). A record the
     * list leaves out, or lists with no slug, gets no link. The slug must be plain [a-z0-9-]+: the app builds a bare https link from it, so no query string, tracking
     * or affiliate parameter can ever reach the browser (F-Droid anti-features Tracking and Ads). The file is in the public tree, so an F-Droid build has it.
     */
    private fun soundbloomsSlugs(out: StringBuilder, list: Any?, ids: List<String>) {
        val at = "docs/devices/supported.json"
        val rows = list(list, at).mapIndexedNotNull { i, e ->
            val entry = obj(e, "$at[$i]")
            val id = str(entry, "id", "$at[$i]")
            if (id !in ids) fail("$at[$i]: id \"$id\" has no device record in devices/*.json")
            val slug = entry["soundbloomsSlug"] ?: return@mapIndexedNotNull null
            if (slug !is String || !Regex("[a-z0-9]+(-[a-z0-9]+)*").matches(slug)) fail("$at[$i] ($id): soundbloomsSlug must be a plain slug [a-z0-9-], not $slug")
            id to slug
        }
        rows.groupBy { it.first }.filter { it.value.size > 1 }.keys.takeIf { it.isNotEmpty() }?.let { fail("$at lists $it more than once") }
        out.append("\n    /** The soundblooms.com catalog page of each record that has one (https://soundblooms.com/dacs/<slug>), by record id: docs/devices/supported.json `soundbloomsSlug`. */\n")
        out.append("    val SOUNDBLOOMS_SLUGS: Map<String, String> = mapOf(\n")
        for ((id, slug) in rows.sortedBy { it.first }) out.append("        ${ks(id)} to ${ks(slug)},\n")
        out.append("    )\n")
    }

    private fun idConsts(out: StringBuilder, name: String, vid: Int, pid: Int) {
        out.append("    const val ${name}_VENDOR_ID = $vid\n")
        out.append("    const val ${name}_PRODUCT_ID = $pid\n")
    }

    // ---- one FiiO-family record -------------------------------------------------------------------------------------

    private fun fiioRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val id = str(rec, "id", file)
        val at = id
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val slots = obj(field(rec, "slots", at), "$at.slots")
        val pacing = obj(field(rec, "pacing", at), "$at.pacing")
        val readback = obj(field(rec, "readback", at), "$at.readback")
        val upstream = obj(field(rec, "upstream", at), "$at.upstream")
        for ((name, section) in listOf("driver" to driver, "peq" to peq, "preamp" to preamp, "slots" to slots, "pacing" to pacing,
            "readback" to readback, "upstream" to upstream)) noUnknown(section, "$at.$name")
        noUnknown(field(rec, "settings", at), "$at.settings")
        noUnknown(field(rec, "info", at), "$at.info")
        noUnknown(field(rec, "preview", at), "$at.preview")
        for (k in listOf("vid", "pid", "productName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "productName", at), "$at.productName")

        val name = ident(id)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val productName = str(rec, "productName", at)
        val shortName = strOrNull(rec, "shortName", at)

        // Keep the generated config inside FiioCodec's constructor checks.
        val reportId = int(driver, "reportId", "$at.driver")
        val saveCommand = int(driver, "saveCommand", "$at.driver")
        if (reportId !in 1..255) fail("$at.driver.reportId must be in 1..255")
        if (saveCommand != 0x19) fail("$at.driver.saveCommand must be 0x19")
        val gain = range(peq, "gainDb", "$at.peq")
        val q = range(peq, "q", "$at.peq")
        val freq = range(peq, "freqHz", "$at.peq")
        val bands = int(peq, "bands", "$at.peq")
        if (bands !in 1..255) fail("$at.peq.bands must be in 1..255")
        if (!gain.first.isFinite() || !gain.second.isFinite()) fail("$at.peq.gainDb must be finite")
        if (q.first <= 0.0 || !q.first.isFinite() || !q.second.isFinite()) fail("$at.peq.q must be positive and finite")
        if (freq.first !in 1.0..65535.0 || freq.second !in 1.0..65535.0) fail("$at.peq.freqHz must be in 1..65535")
        val offset = dbl(preamp, "registerOffsetDb", "$at.preamp")
        if (!offset.isFinite() || !close(offset * 10, Math.round(offset * 10).toInt().toDouble()))
            fail("$at.preamp.registerOffsetDb must be in whole tenths of a dB")
        val preampDb = range(preamp, "db", "$at.preamp")
        for (db in listOf(preampDb.first, preampDb.second)) {
            val raw = (db + offset) * 10
            if (!raw.isFinite() || raw !in -32768.0..32767.0 || !close(raw, Math.rint(raw)))
                fail("$at.preamp.db must fit signed tenths after registerOffsetDb")
        }
        if (!bool(preamp, "present", "$at.preamp")) fail("$at.preamp.present must be true for a fiio record")

        val typeCodes = typeMap(obj(field(peq, "types", "$at.peq"), "$at.peq.types"), "$at.peq.types")
        if (typeCodes.isEmpty()) fail("$at.peq.types must offer at least one type")
        if (typeCodes.any { it.second !in 0..255 } || typeCodes.map { it.second }.toSet().size != typeCodes.size)
            fail("$at.peq.types must have distinct codes in 0..255")
        val shelfQScale = qScale(peq, "shelfQScale", "$at.peq")
        val peakQScale = qScale(peq, "peakQScale", "$at.peq")
        val shelfCompensation = bool(driver, "shelfAlphaCompensation", "$at.driver")
        val peakCompensation = bool(driver, "peakingGainCompensation", "$at.driver")
        if (shelfCompensation && shelfQScale != "1.0") fail("$at.driver.shelfAlphaCompensation requires peq.shelfQScale 1")
        if (peakCompensation && peakQScale != "1.0") fail("$at.driver.peakingGainCompensation requires peq.peakQScale 1")
        val shelfForm = shelfForm(peq, typeCodes.any { it.first != "PEAK" }, "$at.peq")

        val qSlack = when (val s = str(readback, "qSlack", "$at.readback")) {
            "fiio-1+q/250" -> true
            "none" -> false
            else -> fail("$at.readback.qSlack \"$s\" is not known to the fiio driver (fiio-1+q/250 | none)")
        }
        val names = str(slots, "names", "$at.slots")
        val userSlotNames = names == "device-by-index" || names == "device-by-slot"
        val nameBySlotId = names == "device-by-slot"
        if (!userSlotNames && names != "app" && names != "none") fail("$at.slots.names \"$names\" is not known to the fiio driver")

        val user = intList(slots, "user", "$at.slots")
        val writable = intList(slots, "declaredWritable", "$at.slots")
        val stock = intList(slots, "stock", "$at.slots")
        val bypass = intOrNull(slots, "bypass", "$at.slots")
        for (slot in user) if (slot !in 0..255 || slot !in writable || slot in stock || slot == bypass)
            fail("$at.slots.user slot $slot must be in 0..255 and declaredWritable, outside stock and bypass")
        val labels = obj(field(slots, "labels", "$at.slots"), "$at.slots.labels")
        val labelText = labels.entries.joinToString(", ") { (k, v) ->
            "${k.toIntOrNull() ?: fail("$at.slots.labels key \"$k\" is not a slot number")} to ${ks(v as? String ?: fail("$at.slots.labels.$k must be a string"))}"
        }

        val capture: String = when (val c = field(driver, "capture", "$at.driver")) {
            null -> "null"
            else -> {
                val cm = obj(c, "$at.driver.capture")
                "FiioCaptureIdentity(${name}_VENDOR_ID, ${name}_PRODUCT_ID, ${ks(str(usb, "productName", "$at.usb"))}, ${ks(str(cm, "fixturePath", "$at.driver.capture"))})"
            }
        }

        // DacSettings.forModel and infoFor look up these ids when GeneratedDevices is first loaded.
        val settingIds = setOf("volume", "volume-steps", "balance", "mic", "light", "uac", "filter", "gain", "output",
            "dre", "buttons", "brightness", "screen-off", "rotation", "language")
        val placements = list(field(rec, "settings", at), "$at.settings").mapIndexed { i, e ->
            val p = obj(e, "$at.settings[$i]")
            val setting = str(p, "id", "$at.settings[$i]")
            if (setting !in settingIds) fail("$at.settings[$i].id $setting has no DAC setting template")
            // USB AUDIO (0x20) is written only where the DAC comes back under an identity Contour knows: the other mode's PID in usb.altIds.
            if (p["id"] == "uac" && p["reconnectsAfterWrite"] == true && list(usb["altIds"] ?: emptyList<Any?>(), "$at.usb.altIds").isEmpty())
                fail("$at.settings[$i]: a USB AUDIO row that re-enumerates the DAC needs the other mode's identity in usb.altIds")
            "SettingPlacement(${ks(setting)}, ${strOrNullLit(p, "section", "$at.settings[$i]")}, " +
                "${int(p, "group", "$at.settings[$i]")}, ${bool(p, "writeVerified", "$at.settings[$i]")}, ${p["reconnectsAfterWrite"] == true})"
        }
        val infoIds = list(field(rec, "info", at), "$at.info").mapIndexed { i, e ->
            if (e !is String || e !in setOf("rate", "fw", "fw2")) fail("$at.info[$i] $e has no DAC info read")
            ks(e)
        }
        val preview = obj(field(rec, "preview", at), "$at.preview").entries.map { (k, v) ->
            "${ks(k)} to ${(v as? Int) ?: fail("$at.preview.$k must be an integer")}"
        }

        out.append("\n    // ---- $id (devices/${file}) ----\n")
        idConsts(out, name, vid, pid)
        out.append("\n    val $name: FiioConfig = FiioConfig(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("productName", ks(productName))
        p("vendorIds", setOfInts(list(field(upstream, "vendorIds", "$at.upstream"), "$at.upstream.vendorIds").map { (it as? Int) ?: fail("$at.upstream.vendorIds must hold integers") }))
        p("reportId", reportId.toString())
        p("maxFilters", bands.toString())
        p("minGainDb", dl(gain.first)); p("maxGainDb", dl(gain.second))
        p("minQ", dl(q.first)); p("maxQ", dl(q.second))
        p("saveCommand", saveCommand.toString())
        p("userSlots", setOfInts(user))
        p("declaredWritableSlots", setOfInts(writable))
        p("stockSlots", setOfInts(stock))
        p("slotLabels", if (labels.isEmpty()) "emptyMap()" else "mapOf($labelText)")
        p("bypassSlot", bypass?.toString() ?: "null")
        p("disconnectOnSave", bool(driver, "disconnectOnSave", "$at.driver").toString())
        p("peakingGainCompensation", peakCompensation.toString())
        p("shelfAlphaCompensation", shelfCompensation.toString())
        p("sourceUrl", ks(str(upstream, "sourceUrl", "$at.upstream")))
        p("constraintsUrl", ks(str(upstream, "constraintsUrl", "$at.upstream")))
        p("constraintsRef", ks(str(upstream, "constraintsRef", "$at.upstream")))
        p("upstreamExperimental", bool(upstream, "experimental", "$at.upstream").toString())
        p("bestGuessProductName", bool(upstream, "bestGuessProductName", "$at.upstream").toString())
        p("capture", capture)
        p("codecBlockers", stringList(upstream, "codecBlockers", "$at.upstream"))
        p("evidenceCaveats", stringList(upstream, "evidenceCaveats", "$at.upstream"))
        p("status", ks(str(upstream, "status", "$at.upstream")))
        p("typeCodes", "mapOf(" + typeCodes.joinToString(", ") { (t, c) -> "FilterType.$t to $c" } + ")")
        p("minFrequencyHz", freq.first.let { whole(it, "$at.peq.freqHz") }.toString())
        p("maxFrequencyHz", freq.second.let { whole(it, "$at.peq.freqHz") }.toString())
        p("fixedBandCount", bool(peq, "fixedBandCount", "$at.peq").toString())
        p("qReadbackSlack", qSlack.toString())
        p("consumeWriteEchoes", bool(pacing, "consumeEchoes", "$at.pacing").toString())
        p("writeGapMs", int(pacing, "writeGapMs", "$at.pacing").toString())
        p("afterSaveMs", int(pacing, "afterSaveMs", "$at.pacing").toString())
        p("checksumFrames", bool(pacing, "checksum", "$at.pacing").toString())
        p("needsAudioStream", bool(pacing, "needsAudioStream", "$at.pacing").toString())
        p("userSlotNames", userSlotNames.toString())
        p("userSlotPicker", bool(slots, "picker", "$at.slots").toString())
        p("shelfQScale", shelfQScale)
        shelfQMax(peq, at)?.let { p("shelfQMaxOverride", it) }
        p("peakQScale", peakQScale)
        p("shelfForm", shelfForm)
        p("preampOffsetDb", dl(offset))
        p("preampMinDb", dl(preampDb.first)); p("preampMaxDb", dl(preampDb.second))
        p("preampWholeDb", bool(preamp, "wholeDb", "$at.preamp").toString())
        p("hardwareVerified", bool(driver, "hardwareVerified", "$at.driver").toString())
        p("snowskyExchange", bool(driver, "snowskyExchange", "$at.driver").toString())
        // optional flag (absent = false): the DAC answers the preamp query on its bypass slot with the filter-count command (RETRO NANO)
        p("bypassPreampAnswersAsCount", (driver["bypassPreampAnswersAsCount"] == true).toString())
        p("shortName", if (shortName == null) "null" else ks(shortName))
        p("nameBySlotId", nameBySlotId.toString())
        p("nameLength", int(slots, "nameLength", "$at.slots").toString())
        p("settings", if (placements.isEmpty()) "emptyList()" else "DacSettings.forModel(listOf(\n" + placements.joinToString("") { "            $it,\n" } + "        ))")
        p("probeGapMs", intOrNull(pacing, "probeGapMs", "$at.pacing")?.toString() ?: "null")
        p("info", if (infoIds.isEmpty()) "emptyList()" else "DacSettings.infoFor(listOf(${infoIds.joinToString(", ")}))")
        p("settingsPreview", if (preview.isEmpty()) "emptyMap()" else "mapOf(${preview.joinToString(", ")})")
        // optional block (absent = USB only): the Bluetooth (GAIA over RFCOMM) side of the unit, see FiioBluetooth
        if (rec.containsKey("bluetooth")) p("bluetooth", bluetoothBlock(obj(rec["bluetooth"], "$at.bluetooth"), "$at.bluetooth", usbSlots = user, usbTypes = typeCodes))
        out.append("    )\n")
    }

    /**
     * The `bluetooth` block of a FiiO record as a [FiioBluetooth] constructor call. The gate is the one the session's whitelist enforces again at run time: transport "rfcomm", protocol "fiio-gaia-v1",
     * a Serial Port UUID, vendor a 16-bit id, `userSlotIndex` and `presetIds` for exactly the record's USER slots (slot byte 0..2, preset id 0xA0..0xA2, each used once), `types` a subset of the record's own
     * `peq.types` (a Bluetooth type byte is joined to the USB one through the filter type), `ackTimeoutMs` positive. Free text (notes, tested) is never read.
     */
    private fun bluetoothBlock(bt: Map<String, Any?>, at: String, usbSlots: List<Int>, usbTypes: List<Pair<String, Int>>): String {
        (bt.keys - setOf("transport", "sdpUuid", "name", "protocol", "vendor", "userSlotIndex", "presetIds", "types", "ackTimeoutMs", "notes", "tested")).takeIf { it.isNotEmpty() }
            ?.let { fail("$at has unknown keys $it (transport | sdpUuid | name | protocol | vendor | userSlotIndex | presetIds | types | ackTimeoutMs | notes | tested)") }
        for (k in listOf("transport", "sdpUuid", "name", "protocol", "vendor", "userSlotIndex", "presetIds", "types", "ackTimeoutMs")) noUnknown(field(bt, k, at), "$at.$k")
        val transport = str(bt, "transport", at)
        if (transport != "rfcomm") fail("$at.transport \"$transport\" is not known to the fiio driver (rfcomm)")
        val protocol = str(bt, "protocol", at)
        if (protocol != "fiio-gaia-v1") fail("$at.protocol \"$protocol\" is not known to the fiio driver (fiio-gaia-v1)")
        val uuid = str(bt, "sdpUuid", at)
        if (!Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(uuid)) fail("$at.sdpUuid \"$uuid\" is not a lower-case UUID")
        val vendor = usbId(field(bt, "vendor", at), "$at.vendor")
        if (vendor !in 0..0xFFFF) fail("$at.vendor $vendor is not a 16-bit GAIA vendor id")
        fun slotMap(key: String, valueOk: (Int) -> Boolean, what: String): List<Pair<Int, Int>> {
            val m = obj(field(bt, key, at), "$at.$key")
            val rows = m.entries.map { (k, v) -> (k.toIntOrNull() ?: fail("$at.$key key \"$k\" is not a USB slot number")) to usbId(v, "$at.$key.$k") }
            if (rows.map { it.first }.sorted() != usbSlots.sorted()) fail("$at.$key must cover exactly the record's USER slots $usbSlots")
            rows.forEach { (k, v) -> if (!valueOk(v)) fail("$at.$key.$k $v is not $what") }
            if (rows.map { it.second }.toSet().size != rows.size) fail("$at.$key uses a value twice")
            return rows.sortedBy { it.first }
        }
        val index = slotMap("userSlotIndex", { it in 0..2 }, "a slot byte 0..2")
        val presets = slotMap("presetIds", { it in 0xA0..0xA2 }, "a USER preset id 0xA0..0xA2")
        val types = typeMap(obj(field(bt, "types", at), "$at.types"), "$at.types")
        if (types.isEmpty()) fail("$at.types must name at least one type")
        types.forEach { (t, c) ->
            if (c !in 0..255) fail("$at.types.$t $c is not a byte")
            if (usbTypes.none { it.first == t }) fail("$at.types.$t is not in peq.types: a Bluetooth type must also be a type the record offers over USB")
        }
        if (types.map { it.second }.toSet().size != types.size) fail("$at.types gives one code to two types")
        val ack = int(bt, "ackTimeoutMs", at)
        if (ack <= 0) fail("$at.ackTimeoutMs must be positive")
        return "FiioBluetooth(transport = ${ks(transport)}, sdpUuid = ${ks(uuid)}, name = ${ks(str(bt, "name", at))}, protocol = ${ks(protocol)}, vendor = $vendor, " +
            "userSlotIndex = mapOf(${index.joinToString(", ") { "${it.first} to ${it.second}" }}), presetIds = mapOf(${presets.joinToString(", ") { "${it.first} to ${it.second}" }}), " +
            "types = mapOf(${types.joinToString(", ") { (t, c) -> "FilterType.$t to $c" }}), ackTimeoutMs = $ack)"
    }

    // ---- one WalkPlay record: stable (Micro, Max, TRN) = the caps, preamp policy, factory flat and read bounds the strict path needs ------------

    /** WalkPlay.typeCode is fixed. SchemeNo11 sends a high shelf as a low shelf (ProtocolMicro.deviceBands). */
    private fun walkplayTypes(peq: Map<String, Any?>, driver: Map<String, Any?>, at: String, stable: Boolean): List<Pair<String, Int>> {
        val emulated = int(driver, "schemeNo", "$at.driver") == 11
        val codes = mapOf("LOW_SHELF" to 1, "PEAK" to 2, "HIGH_SHELF" to (if (emulated) 1 else 3), "LOW_PASS" to 4, "HIGH_PASS" to 5)
        fun checked(key: String): List<Pair<String, Int>> {
            val path = "$at.peq.$key"
            val types = typeMap(obj(field(peq, key, "$at.peq"), path), path)
            for ((type, code) in types) {
                val expected = codes[type] ?: fail("$path.$type is not supported by WalkPlay")
                if (code != expected) fail("$path.$type must be $expected for this WalkPlay driver")
            }
            return types
        }
        if (stable || peq["heldTypes"] != "unknown") checked("heldTypes")
        return checked("types")
    }

    private fun walkplayRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val slots = obj(field(rec, "slots", at), "$at.slots")
        for (k in listOf("reportId", "schemeNo", "bandLen", "writeSequence", "designRateHz")) noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        for (k in listOf("bands", "freqHz", "gainDb", "q", "types", "shelfQScale", "coefficientRateHz")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("present", "db", "wholeDb")) noUnknown(field(preamp, k, "$at.preamp"), "$at.preamp.$k")
        noUnknown(field(slots, "factoryFlat", "$at.slots"), "$at.slots.factoryFlat")
        noUnknown(field(rec, "name", at), "$at.name")

        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val bands = int(peq, "bands", "$at.peq")
        if (bands < 1) fail("$at.peq.bands must be at least 1")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq"); val freq = range(peq, "freqHz", "$at.peq")
        val types = walkplayTypes(peq, driver, at, stable = true)
        if (types.isEmpty()) fail("$at.peq.types must offer at least one type")
        if (!bool(preamp, "present", "$at.preamp")) fail("$at.preamp.present must be true for a stable walkplay record")
        val wholeDb = bool(preamp, "wholeDb", "$at.preamp")
        val preampDb = range(preamp, "db", "$at.preamp")
        if (wholeDb && (preampDb.first != Math.rint(preampDb.first) || preampDb.second != Math.rint(preampDb.second))) fail("$at.preamp.db must be whole dB when preamp.wholeDb is true")
        val flat = list(field(slots, "factoryFlat", "$at.slots"), "$at.slots.factoryFlat").mapIndexed { i, e ->
            val row = list(e, "$at.slots.factoryFlat[$i]")
            if (row.size != 3 || row[0] !is Int || row[1] !is Number || row[2] != "PEAK") fail("$at.slots.factoryFlat[$i] must be [frequency Hz, Q, \"PEAK\"] (a flat band is a peak at 0 dB)")
            "FlatBand(${row[0]}, ${dl((row[1] as Number).toDouble())})"
        }
        if (flat.size != bands) fail("$at.slots.factoryFlat has ${flat.size} rows but peq.bands is $bands")
        val readback = obj(field(rec, "readback", at), "$at.readback")
        val readBounds = if (readback.containsKey("readBoundsHz") || readback.containsKey("readBoundsDb")) {
            noUnknown(field(readback, "readBoundsHz", "$at.readback"), "$at.readback.readBoundsHz")
            noUnknown(field(readback, "readBoundsDb", "$at.readback"), "$at.readback.readBoundsDb")
            val hz = range(readback, "readBoundsHz", "$at.readback"); val db = range(readback, "readBoundsDb", "$at.readback")
            "${whole(hz.first, "$at.readback.readBoundsHz")}..${whole(hz.second, "$at.readback.readBoundsHz")}" to "${dl(db.first)}..${dl(db.second)}"
        } else null
        val usbName = (field(usb, "productName", "$at.usb") as? String)?.takeIf { it != "unknown" }

        out.append("\n    // ---- $at (devices/${file}): WalkPlay, stable ----\n")
        idConsts(out, name, vid, pid)
        out.append("    const val ${name}_REPORT_ID = ${int(driver, "reportId", "$at.driver")}\n")
        out.append("    const val ${name}_BANDS = $bands\n")
        out.append("    const val ${name}_BAND_LEN = ${int(driver, "bandLen", "$at.driver")}\n")
        out.append("    const val ${name}_DESIGN_RATE_HZ = ${dl(int(driver, "designRateHz", "$at.driver").toDouble())}\n")
        out.append("    const val ${name}_PREAMP_MIN_DB = ${preampDb.first.toInt()}\n")
        out.append("    const val ${name}_PREAMP_MAX_DB = ${preampDb.second.toInt()}\n\n")
        out.append("    val $name: WalkPlayData = WalkPlayData(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("id", ks(at)); p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID")
        p("usbName", usbName?.let { ks(it) } ?: "null")
        p("schemeNo", int(driver, "schemeNo", "$at.driver").toString()); p("reportId", "${name}_REPORT_ID"); p("bandLen", "${name}_BAND_LEN"); p("bands", "${name}_BANDS")
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second))
        p("freqMinHz", dl(freq.first)); p("freqMaxHz", dl(freq.second))
        p("types", "setOf(" + types.joinToString(", ") { "FilterType.${it.first}" } + ")")
        p("shelfQScale", qScale(peq, "shelfQScale", "$at.peq")); p("shelfForm", shelfForm(peq, types.any { it.first != "PEAK" }, "$at.peq")); p("coefficientRateHz", rateHz(peq, "coefficientRateHz", "$at.peq"))
        p("preampWholeDb", wholeDb.toString()); p("preampMinDb", "${name}_PREAMP_MIN_DB"); p("preampMaxDb", "${name}_PREAMP_MAX_DB")
        p("factoryFlat", "listOf(" + flat.joinToString(", ") + ")")
        p("readBoundsHz", readBounds?.first ?: "null"); p("readBoundsDb", readBounds?.second ?: "null")
        // optional (absent = 1.0): the gain register of a shelf over the gain the DAC plays (AFUL EMBER-01: 0.5)
        if (peq.containsKey("shelfGainScale")) {
            val scale = (field(peq, "shelfGainScale", "$at.peq") as? Number)?.toDouble() ?: fail("$at.peq.shelfGainScale must be a number")
            if (!(scale > 0.0)) fail("$at.peq.shelfGainScale must be above 0")
            p("shelfGainScale", dl(scale))
        }
        // optional (absent = false): measured to play the registers, so a biquad that overflows signed Q30 goes out wrapped
        if (peq.containsKey("wrapQ30")) p("wrapQ30", bool(peq, "wrapQ30", "$at.peq").toString())
        shelfQMax(peq, at)?.let { p("shelfQMaxOverride", it) }
        for (flag in listOf("qShelfFallback", "qHighShelfFallback")) {
            if (flag in peq && bool(peq, flag, "$at.peq")) {
                if (peq["wrapQ30"] != true || peq["shelfForm"] != "q") fail("$at: Q fallback requires register-driven Q shelves")
                p(flag, "true")
            }
        }
        out.append("    )\n")
    }

    // ---- the WalkPlay record of a device that is read only: only what the read-only profile and its caps need ----------------------------------------

    private fun readOnlyWalkplayRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        for (k in listOf("reportId", "schemeNo")) noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        for (k in listOf("bands", "gainDb", "q", "types", "coefficientRateHz")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("vid", "pid", "productName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "name", at), "$at.name")
        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val bands = int(peq, "bands", "$at.peq")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq")
        val types = walkplayTypes(peq, driver, at, stable = false)
        if (types.isEmpty()) fail("$at.peq.types must offer at least one type")

        out.append("\n    // ---- $at (devices/${file}): WalkPlay, read only ----\n")
        idConsts(out, name, vid, pid)
        out.append("\n    val $name: ReadOnlyWalkPlayData = ReadOnlyWalkPlayData(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("id", ks(at)); p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID")
        p("usbName", ks(str(usb, "productName", "$at.usb")))
        p("schemeNo", int(driver, "schemeNo", "$at.driver").toString()); p("reportId", int(driver, "reportId", "$at.driver").toString()); p("bands", bands.toString())
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second))
        p("types", "setOf(" + types.joinToString(", ") { "FilterType.${it.first}" } + ")")
        p("shelfForm", shelfForm(peq, types.any { it.first != "PEAK" }, "$at.peq"))
        p("coefficientRateHz", rateHz(peq, "coefficientRateHz", "$at.peq"))
        out.append("    )\n")
    }

    // ---- one Moondrop record ----------------------------------------------------------------------------------------------------------------------

    private fun moondropRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val pacing = obj(field(rec, "pacing", at), "$at.pacing")
        val slots = obj(field(rec, "slots", at), "$at.slots")
        noUnknown(field(slots, "writableIndexes", "$at.slots"), "$at.slots.writableIndexes")
        val writableIndexes = intList(slots, "writableIndexes", "$at.slots")
        if (writableIndexes.isEmpty() || writableIndexes.any { it !in 0..255 } || writableIndexes.toSet().size != writableIndexes.size)
            fail("$at.slots.writableIndexes must list distinct EQ indexes 0..255")
        if (int(driver, "peqBank", "$at.driver") !in writableIndexes) fail("$at.driver.peqBank must be one of slots.writableIndexes $writableIndexes")
        // A record without a Global Gain register (`preamp.globalGain` null: the FreeDSP Mini, which is read only and never asked for it) needs no driver.globalGainRegister either.
        val hasGlobalGain = field(preamp, "globalGain", "$at.preamp") != null
        for (k in listOf("reportId", "reportBytes", "peqBank", "preGainRegister", "eqIndexRegister", "saveEqCommand", "designRateHz") + if (hasGlobalGain) listOf("globalGainRegister") else emptyList())
            noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        // Two values may stay "unknown" in a moondrop record whose code never sends a frame with them: peq.shelfQScale (only where no shelf is offered) and preamp.db; the code then
        // takes the placeholder of core/devices/PendingRecords.kt that carries the reason (its constants are <ID>_SHELF_Q_SCALE and <ID>_PRE_GAIN_DB).
        for (k in listOf("bands", "freqHz", "gainDb", "q", "types", "heldTypes")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("present", "globalGain")) noUnknown(field(preamp, k, "$at.preamp"), "$at.preamp.$k")
        for (k in listOf("writeGapMs", "opGapMs", "afterSaveMs", "afterSelectMs")) noUnknown(field(pacing, k, "$at.pacing"), "$at.pacing.$k")
        for (k in listOf("vid", "pid", "productName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "name", at), "$at.name")
        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq"); val freq = range(peq, "freqHz", "$at.peq")
        val offered = typeMap(obj(field(peq, "types", "$at.peq"), "$at.peq.types"), "$at.peq.types")
        if (offered.isEmpty()) fail("$at.peq.types must offer at least one type")
        val held = typeMap(obj(field(peq, "heldTypes", "$at.peq"), "$at.peq.heldTypes"), "$at.peq.heldTypes")
        val native = (offered + held).sortedBy { it.second }
        if (native.map { it.second }.toSet().size != native.size) fail("$at.peq.types and heldTypes share a native code")
        if (!bool(preamp, "present", "$at.preamp")) fail("$at.preamp.present must be true for the moondrop record")
        val preGainUnknown = field(preamp, "db", "$at.preamp") == "unknown"
        val preGain = if (preGainUnknown) 0.0 to 0.0 else range(preamp, "db", "$at.preamp")
        val globalGain: Pair<Double, Double>
        val ggRegister: Int?
        if (hasGlobalGain) {
            val gg = obj(field(preamp, "globalGain", "$at.preamp"), "$at.preamp.globalGain")
            noUnknown(gg, "$at.preamp.globalGain")
            globalGain = range(gg, "rangeDb", "$at.preamp.globalGain")
            ggRegister = hexInt(field(gg, "register", "$at.preamp.globalGain"), "$at.preamp.globalGain.register")
            if (ggRegister != hexInt(field(driver, "globalGainRegister", "$at.driver"), "$at.driver.globalGainRegister")) fail("$at.preamp.globalGain.register differs from driver.globalGainRegister")
        } else { globalGain = 0.0 to 0.0; ggRegister = null }
        val shelfQ = if (field(peq, "shelfQScale", "$at.peq") == "unknown") {
            if (offered.any { it.first != "PEAK" }) fail("$at.peq.shelfQScale is \"unknown\" but peq.types offers a shelf: measure the Q convention on the DAC")
            "PendingRecords.${name}_SHELF_Q_SCALE"
        } else qScale(peq, "shelfQScale", "$at.peq")

        out.append("\n    // ---- $at (devices/${file}): Moondrop ----\n")
        idConsts(out, name, vid, pid)
        out.append("    const val ${name}_REPORT_ID = ${int(driver, "reportId", "$at.driver")}\n")
        out.append("    const val ${name}_CMD_EQ_ACTIVE = ${hex(hexInt(field(driver, "eqIndexRegister", "$at.driver"), "$at.driver.eqIndexRegister"))}\n")
        if (ggRegister != null) out.append("    const val ${name}_CMD_GLOBAL_GAIN = ${hex(ggRegister)}\n")
        out.append("    const val ${name}_CMD_PRE_GAIN = ${hex(hexInt(field(driver, "preGainRegister", "$at.driver"), "$at.driver.preGainRegister"))}\n")
        out.append("    const val ${name}_CMD_EQ_SAVE = ${hex(hexInt(field(driver, "saveEqCommand", "$at.driver"), "$at.driver.saveEqCommand"))}\n")
        out.append("    const val ${name}_DELAY_BAND_MS = ${int(pacing, "writeGapMs", "$at.pacing")}L\n")
        out.append("    const val ${name}_DELAY_OP_MS = ${int(pacing, "opGapMs", "$at.pacing")}L\n")
        out.append("    const val ${name}_DELAY_FLASH_MS = ${int(pacing, "afterSaveMs", "$at.pacing")}L\n")
        out.append("    const val ${name}_DELAY_EQ_INDEX_MS = ${int(pacing, "afterSelectMs", "$at.pacing")}L\n")
        out.append("    const val ${name}_DESIGN_RATE_HZ = ${dl(int(driver, "designRateHz", "$at.driver").toDouble())}\n\n")
        out.append("    val $name: MoondropData = MoondropData(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID"); p("productName", ks(str(usb, "productName", "$at.usb")))
        p("reportId", "${name}_REPORT_ID"); p("reportBytes", int(driver, "reportBytes", "$at.driver").toString()); p("writableIndex", int(driver, "peqBank", "$at.driver").toString()); p("writableIndexes", setOfInts(writableIndexes))
        p("bands", int(peq, "bands", "$at.peq").toString())
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second)); p("freqMinHz", dl(freq.first)); p("freqMaxHz", dl(freq.second))
        p("offeredTypes", "setOf(" + offered.joinToString(", ") { "FilterType.${it.first}" } + ")")
        p("nativeTypes", "mapOf(" + native.joinToString(", ") { "${it.second} to FilterType.${it.first}" } + ")")
        p("shelfQScale", shelfQ)
        p("shelfForm", shelfForm(peq, offered.any { it.first != "PEAK" }, "$at.peq"))
        if (preGainUnknown) { p("preGainMinDb", "PendingRecords.${name}_PRE_GAIN_DB.start"); p("preGainMaxDb", "PendingRecords.${name}_PRE_GAIN_DB.endInclusive") }
        else { p("preGainMinDb", dl(preGain.first)); p("preGainMaxDb", dl(preGain.second)) }
        p("globalGainMinDb", dl(globalGain.first)); p("globalGainMaxDb", dl(globalGain.second))
        if (peq.containsKey("wrapQ30")) p("wrapQ30", bool(peq, "wrapQ30", "$at.peq").toString())
        if (peq.containsKey("qShelfFallback") && bool(peq, "qShelfFallback", "$at.peq")) {
            if (peq["wrapQ30"] != true || peq["shelfForm"] != "q") fail("$at: Q fallback requires register-driven Q shelves")
            p("qShelfFallback", "true")
        }
        out.append("    )\n")
    }

    // ---- one KT Micro record ----------------------------------------------------------------------------------------------------------------------

    private fun ktmicroRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val reset = obj(field(rec, "reset", at), "$at.reset")
        for (k in listOf("reportId", "payloadBytes", "readOp", "bandRegisters", "writeAck", "eqEnableRegister", "eqEnableOn", "eqEnableOff", "saveCommand", "digitalGainRegister", "globalGainRegister"))
            noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        for (k in listOf("bands", "freqHz", "gainDb", "q", "types", "designRateHz", "assumedStreamHz")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("vid", "pid", "productName", "matchByName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "name", at), "$at.name")
        noUnknown(field(reset, "offered", "$at.reset"), "$at.reset.offered")
        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq"); val freq = range(peq, "freqHz", "$at.peq")
        val types = typeMap(obj(field(peq, "types", "$at.peq"), "$at.peq.types"), "$at.peq.types")
        if (types.isEmpty()) fail("$at.peq.types must offer at least one type")
        // The native codes of the KT code (KtMicroCodec.typeCode): a record cannot give another code, and no other type exists on this family.
        val ktCodes = mapOf("PEAK" to 0, "LOW_SHELF" to 3, "HIGH_SHELF" to 4)
        val held = if (peq.containsKey("heldTypes")) typeMap(obj(peq["heldTypes"], "$at.peq.heldTypes"), "$at.peq.heldTypes") else emptyList()
        for ((t, c) in types + held) if (ktCodes[t] != c) fail("$at.peq: the KT code takes only PEAK 0, LOW_SHELF 3 and HIGH_SHELF 4, not $t $c")
        if (types.map { it.first }.toSet().intersect(held.map { it.first }.toSet()).isNotEmpty()) fail("$at.peq.types and heldTypes share a type")
        if (types.none { it.first == "PEAK" }) fail("$at.peq.types must offer PEAK")
        // The register Q of a shelf is the intended Q x shelfQScale; only a record that offers a shelf needs the number.
        val shelfQScale = if (types.any { it.first != "PEAK" }) qScale(peq, "shelfQScale", "$at.peq") else null
        // Optional per-type limits: a shelf may be offered a narrower gain and (intended) Q range than the peaks (what the unit was measured to play); both keys or none.
        val shelfLimits: String? = if (peq.containsKey("shelfGainDb") != peq.containsKey("shelfQ")) fail("$at.peq: shelfGainDb and shelfQ go together") else if (!peq.containsKey("shelfGainDb")) null else {
            if (types.none { it.first != "PEAK" }) fail("$at.peq.shelfGainDb and shelfQ need a shelf in peq.types")
            val sg = range(peq, "shelfGainDb", "$at.peq"); val sq = range(peq, "shelfQ", "$at.peq")
            if (sg.first < gain.first || sg.second > gain.second) fail("$at.peq.shelfGainDb $sg is not inside peq.gainDb $gain (a shelf limit narrows the device range)")
            "ShelfLimits(${dl(sg.first)}, ${dl(sg.second)}, ${dl(sq.first)}, ${dl(sq.second)})"
        }
        val br = obj(field(driver, "bandRegisters", "$at.driver"), "$at.driver.bandRegisters")
        if (int(br, "perBand", "$at.driver.bandRegisters") != 2 || list(field(br, "layout", "$at.driver.bandRegisters"), "$at.driver.bandRegisters.layout") != listOf("gainFrequency", "qType"))
            fail("$at.driver.bandRegisters: the generator knows one gain-and-frequency register and one Q-and-type register per band (perBand 2) only")
        // The Global Gain block is optional: a model without it (JM12) offers no Global Gain row and the code never writes register 0x3B for it.
        val ggRegister = hexInt(field(driver, "globalGainRegister", "$at.driver"), "$at.driver.globalGainRegister")
        val steps: List<Int>? = if (preamp["globalGain"] == null) null else {
            val gg = obj(preamp["globalGain"], "$at.preamp.globalGain")
            noUnknown(gg, "$at.preamp.globalGain")
            val st = intList(gg, "userSteps", "$at.preamp.globalGain")
            if (st.size != 2 || st[0] > st[1]) fail("$at.preamp.globalGain.userSteps must be [first, last]")
            if (hexInt(field(gg, "register", "$at.preamp.globalGain"), "$at.preamp.globalGain.register") != ggRegister) fail("$at.preamp.globalGain.register differs from driver.globalGainRegister")
            st
        }
        // "unknown" (or absent) = the record has no proven value: the code's own value is kept in PendingRecords (the Allegro Mini).
        val reconnect: String = when (val v = driver["reconnectAfterSave"]) {
            null, "unknown" -> "null"
            is Boolean -> v.toString()
            else -> fail("$at.driver.reconnectAfterSave must be true, false or \"unknown\"")
        }
        val aliases = list(field(usb, "nameAliases", "$at.usb"), "$at.usb.nameAliases").map { ks(it as? String ?: fail("$at.usb.nameAliases must hold strings")) }
        if (!bool(usb, "matchByName", "$at.usb")) fail("$at.usb.matchByName must be true: the KT driver is selected by the USB name")

        out.append("\n    // ---- $at (devices/${file}): KT Micro ----\n")
        idConsts(out, name, vid, pid)
        out.append("    const val ${name}_REPORT_ID = ${int(driver, "reportId", "$at.driver")}\n")
        out.append("    const val ${name}_PAYLOAD_BYTES = ${int(driver, "payloadBytes", "$at.driver")}\n")
        out.append("    const val ${name}_READ_OP = ${hex(hexInt(field(driver, "readOp", "$at.driver"), "$at.driver.readOp"))}\n")
        out.append("    const val ${name}_SAVE_COMMAND = ${hex(hexInt(field(driver, "saveCommand", "$at.driver"), "$at.driver.saveCommand"))}\n")
        out.append("    const val ${name}_EQ_ENABLE_REGISTER = ${hex(hexInt(field(driver, "eqEnableRegister", "$at.driver"), "$at.driver.eqEnableRegister"))}\n")
        out.append("    const val ${name}_EQ_ON = ${int(driver, "eqEnableOn", "$at.driver")}\n")
        out.append("    const val ${name}_EQ_OFF = ${int(driver, "eqEnableOff", "$at.driver")}\n")
        out.append("    const val ${name}_DIGITAL_GAIN_REGISTER = ${hex(hexInt(field(driver, "digitalGainRegister", "$at.driver"), "$at.driver.digitalGainRegister"))}\n")
        out.append("    const val ${name}_GLOBAL_GAIN_REGISTER = ${hex(ggRegister)}\n\n")
        out.append("    val $name: KtMicroData = KtMicroData(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID"); p("productName", ks(str(usb, "productName", "$at.usb")))
        p("nameAliases", if (aliases.isEmpty()) "emptyList()" else "listOf(" + aliases.joinToString(", ") + ")")
        p("bands", int(peq, "bands", "$at.peq").toString())
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second)); p("freqMinHz", dl(freq.first)); p("freqMaxHz", dl(freq.second))
        p("types", "setOf(" + types.joinToString(", ") { "FilterType.${it.first}" } + ")")
        p("bandRegisterBase", hex(hexInt(field(br, "base", "$at.driver.bandRegisters"), "$at.driver.bandRegisters.base")))
        p("enableRegister", "${name}_EQ_ENABLE_REGISTER"); p("digitalGainRegister", "${name}_DIGITAL_GAIN_REGISTER")
        p("writeAck", int(driver, "writeAck", "$at.driver").toString())
        p("globalGainUserSteps", if (steps == null) "null" else "${steps[0]}..${steps[1]}")
        p("designRateHz", rateHz(peq, "designRateHz", "$at.peq")); p("assumedStreamHz", rateHz(peq, "assumedStreamHz", "$at.peq"))
        p("shelfQScale", shelfQScale ?: "1.0")
        p("shelfForm", shelfForm(peq, types.any { it.first != "PEAK" }, "$at.peq"))
        p("reconnectAfterSave", reconnect)
        p("resetOffered", bool(reset, "offered", "$at.reset").toString())
        // optional: bytes 1-3 of the EQ switch register 0x24 are device status, not part of the setting (JCally JM12); absent = false (the Allegro Mini echoes them)
        val statusBytes = when (val v = driver["eqEnableStatusBytes"]) { null -> false; is Boolean -> v; else -> fail("$at.driver.eqEnableStatusBytes must be true or false") }
        p("eqEnableStatusBytes", statusBytes.toString())
        // optional: the app's send turns the EQ switch ON when it reads OFF (JCally JM12, owner decision 10.11.2026); absent = false, the switch is left as found (Allegro Mini)
        val turnsOn = when (val v = driver["sendTurnsEqOn"]) { null -> false; is Boolean -> v; else -> fail("$at.driver.sendTurnsEqOn must be true or false") }
        p("sendTurnsEqOn", turnsOn.toString())
        // optional: register 0x24 is read by its bit 0, any value 0-3 (the Kiwi Ears tool at equalizer.kiwiears.com writes 0 and 1 and the units keep it, runs 2026-12-10); absent = false, only 2 and 3 are read
        val switchBit = when (val v = driver["eqSwitchBit"]) { null -> false; is Boolean -> v; else -> fail("$at.driver.eqSwitchBit must be true or false") }
        p("eqSwitchBit", switchBit.toString())
        if (shelfLimits != null) p("shelfLimits", shelfLimits)
        out.append("    )\n")
    }

    // ---- one Moondrop gen-1 record (DUSK-SP, MAY) ------------------------------------------------------------------------------------------------------

    private fun moondropGen1Record(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val slots = obj(field(rec, "slots", at), "$at.slots")
        val pacing = obj(field(rec, "pacing", at), "$at.pacing")
        for (k in listOf("reportId", "reportBytes", "customIndex", "hardwareVerified")) noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        for (k in listOf("bands", "freqHz", "gainDb", "q", "types")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("replyWaitMs", "writeGapMs", "afterCommitMs", "afterSelectMs", "reconnectGoneWaitMs", "reconnectBackWaitMs")) noUnknown(field(pacing, k, "$at.pacing"), "$at.pacing.$k")
        // The gen-1 code ends a write at the commit and proves it once the cable is back, or once it has not left the bus in the time a restart takes. What was measured on a unit (the restart, its times, the preset after
        // it) is a value; on a cable nobody measured it is "unknown", never another cable's number.
        fun known(m: Map<String, Any?>, key: String, where: String) = field(m, key, where) != "unknown"
        if (known(driver, "restartsAfterCommit", "$at.driver") && !bool(driver, "restartsAfterCommit", "$at.driver")) fail("$at.driver.restartsAfterCommit must be true (measured) or \"unknown\": the gen-1 code ends a write at the commit, which restarts the cable (measured on a DUSK-SP)")
        val leavesAfter = if (known(pacing, "restartLeavesAfterMs", "$at.pacing")) "${int(pacing, "restartLeavesAfterMs", "$at.pacing")}L" else "null"
        val away = if (known(pacing, "restartAwayMs", "$at.pacing")) range(pacing, "restartAwayMs", "$at.pacing") else null
        val powerUp = if (known(slots, "powerUpPreset", "$at.slots")) int(slots, "powerUpPreset", "$at.slots") else null
        for (k in listOf("vid", "pid", "productName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "name", at), "$at.name")
        if (bool(preamp, "present", "$at.preamp")) fail("$at.preamp.present must be false: the gen-1 cable has no preamp register and Contour offers none")
        if (!bool(usb, "matchByName", "$at.usb")) fail("$at.usb.matchByName must be true: the gen-1 driver is selected by the USB name")
        if (int(driver, "reportId", "$at.driver") != 1 || int(driver, "reportBytes", "$at.driver") != 62) fail("$at.driver: the gen-1 code speaks report 1 with 62 bytes (the HID report descriptor read on the unit)")
        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val bands = int(peq, "bands", "$at.peq")
        if (bands != 9) fail("$at.peq.bands must be 9: the gen-1 code writes nine bands")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq"); val freq = range(peq, "freqHz", "$at.peq")
        val types = typeMap(obj(field(peq, "types", "$at.peq"), "$at.peq.types"), "$at.peq.types")
        val gen1Codes = mapOf("PEAK" to 0, "LOW_SHELF" to 1, "HIGH_SHELF" to 2)
        for ((t, c) in types) if (gen1Codes[t] != c) fail("$at.peq.types: the gen-1 code takes only PEAK 0, LOW_SHELF 1 and HIGH_SHELF 2, not $t $c")
        if (types.none { it.first == "PEAK" }) fail("$at.peq.types must offer PEAK")
        if (dbl(peq, "shelfQScale", "$at.peq") != 1.0) fail("$at.peq.shelfQScale must be 1.0: the shelf slope is the Q (FreeDSP-Studio dsp.rs, the same maths as Dsp.biquad)")
        if (field(peq, "shelfForm", "$at.peq") != "slope") fail("$at.peq.shelfForm must be \"slope\": the cable plays the biquad coefficients Contour computes (the same maths as Dsp.biquad with the slope form), as shelfQScale 1.0 says")
        val labels = obj(field(slots, "labels", "$at.slots"), "$at.slots.labels")
        val labelText = labels.entries.joinToString(", ") { (k, v) -> "${k.toIntOrNull() ?: fail("$at.slots.labels key \"$k\" is not a preset index")} to ${ks(v as? String ?: fail("$at.slots.labels.$k must be a string"))}" }
        val customIndex = int(driver, "customIndex", "$at.driver")
        if (!labels.containsKey(customIndex.toString())) fail("$at.slots.labels must name the Custom EQ index $customIndex")
        val factory = list(field(slots, "factoryBank", "$at.slots"), "$at.slots.factoryBank").mapIndexed { i, e ->
            val row = list(e, "$at.slots.factoryBank[$i]")
            if (row.size != 3 || row[0] !is Int || row[1] !is Number || types.none { it.first == row[2] }) fail("$at.slots.factoryBank[$i] must be [frequency Hz, Q, type] with a type of peq.types (a factory band is that filter at 0 dB)")
            Triple(row[0] as Int, (row[1] as Number).toDouble(), row[2] as String)
        }
        if (factory.size != bands) fail("$at.slots.factoryBank has ${factory.size} rows but peq.bands is $bands")
        if (factory.map { it.second to it.third }.toSet().size != 1) fail("$at.slots.factoryBank: the gen-1 code takes one Q and one type for every factory band")
        // The firmware presets' bands (the DUSK-SP: Crinacle's published values): what plays on preset 1-5, which the cable cannot report. Every label but the Custom EQ needs its table; all PEAK, inside the ranges.
        // "unknown" = nobody published them (the MAY): the app then names the preset and draws nothing for it.
        val presetTable = if (!known(slots, "presetBands", "$at.slots")) emptyMap() else
            obj(field(obj(field(slots, "presetBands", "$at.slots"), "$at.slots.presetBands"), "bands", "$at.slots.presetBands"), "$at.slots.presetBands.bands")
        val presetIndexes = labels.keys.map { it.toInt() }.filter { it != customIndex }.toSet()
        if (known(slots, "presetBands", "$at.slots") && presetTable.keys.map { it.toIntOrNull() ?: fail("$at.slots.presetBands.bands key \"$it\" is not a preset index") }.toSet() != presetIndexes) fail("$at.slots.presetBands.bands must have exactly the firmware presets $presetIndexes of slots.labels")
        val presetBands = presetTable.entries.sortedBy { it.key.toInt() }.map { (k, v) ->
            val rows = list(v, "$at.slots.presetBands.bands.$k")
            if (rows.isEmpty() || rows.size > bands) fail("$at.slots.presetBands.bands.$k must have 1-$bands bands")
            k.toInt() to rows.mapIndexed { i, e ->
                val row = list(e, "$at.slots.presetBands.bands.$k[$i]")
                if (row.size != 3 || row.any { it !is Number }) fail("$at.slots.presetBands.bands.$k[$i] must be [frequency Hz, gain dB, Q]")
                val (f, g, qq) = row.map { (it as Number).toDouble() }
                if (f !in freq.first..freq.second || g !in gain.first..gain.second || qq !in q.first..q.second) fail("$at.slots.presetBands.bands.$k[$i] is outside peq.freqHz, gainDb or q")
                "Gen1PresetBand(${dl(f)}, ${dl(g)}, ${dl(qq)})"
            }
        }

        out.append("\n    // ---- $at (devices/${file}): Moondrop gen 1 ----\n")
        idConsts(out, name, vid, pid)
        out.append("\n    val $name: MoondropGen1Data = MoondropGen1Data(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("id", ks(at)); p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID"); p("productName", ks(str(usb, "productName", "$at.usb")))
        p("reportId", "1"); p("reportBytes", "62"); p("bands", bands.toString())
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second)); p("freqMinHz", dl(freq.first)); p("freqMaxHz", dl(freq.second))
        p("types", "setOf(" + types.joinToString(", ") { "FilterType.${it.first}" } + ")")
        p("shelfForm", shelfForm(peq, types.any { it.first != "PEAK" }, "$at.peq"))
        p("presetLabels", "mapOf($labelText)"); p("customIndex", customIndex.toString())
        p("stockPicker", (slots["stockPicker"] == true).toString()); p("stockPickerInline", (slots["stockPickerInline"] == true).toString())
        p("factoryFrequenciesHz", "listOf(" + factory.joinToString(", ") { it.first.toString() } + ")"); p("factoryQ", dl(factory.first().second)); p("factoryType", "FilterType.${factory.first().third}")
        p("replyWaitMs", "${int(pacing, "replyWaitMs", "$at.pacing")}L"); p("writeGapMs", "${int(pacing, "writeGapMs", "$at.pacing")}L")
        p("afterCommitMs", "${int(pacing, "afterCommitMs", "$at.pacing")}L"); p("afterSelectMs", "${int(pacing, "afterSelectMs", "$at.pacing")}L")
        p("restartLeavesAfterMs", leavesAfter); p("restartAwayMinMs", away?.let { "${it.first.toLong()}L" } ?: "null"); p("restartAwayMaxMs", away?.let { "${it.second.toLong()}L" } ?: "null")
        p("reconnectGoneWaitMs", "${int(pacing, "reconnectGoneWaitMs", "$at.pacing")}L"); p("reconnectBackWaitMs", "${int(pacing, "reconnectBackWaitMs", "$at.pacing")}L")
        if (powerUp != null && !labels.containsKey(powerUp.toString())) fail("$at.slots.powerUpPreset $powerUp is not in slots.labels")
        p("powerUpPreset", powerUp.toString())
        p("presetBands", "mapOf(" + presetBands.joinToString(", ") { (k, rows) -> "$k to listOf(" + rows.joinToString(", ") + ")" } + ")")
        p("hardwareVerified", bool(driver, "hardwareVerified", "$at.driver").toString())
        out.append("    )\n")
    }

    // ---- one Fosi record (the Fosi Audio DS3) ----------------------------------------------------------------------------------------------------------

    private fun fosiRecord(out: StringBuilder, file: String, rec: Map<String, Any?>) {
        val at = str(rec, "id", file)
        val usb = obj(field(rec, "usb", at), "$at.usb")
        val driver = obj(field(rec, "driver", at), "$at.driver")
        val peq = obj(field(rec, "peq", at), "$at.peq")
        val preamp = obj(field(rec, "preamp", at), "$at.preamp")
        val slots = obj(field(rec, "slots", at), "$at.slots")
        val pacing = obj(field(rec, "pacing", at), "$at.pacing")
        for (k in listOf("reportId", "reportBytes", "payloadBytes", "minFirmware", "slotLayout", "bandwidthField", "shelfNativeQ", "unusedBand", "flatFrequenciesHz", "nameBytes", "hardwareVerified")) noUnknown(field(driver, k, "$at.driver"), "$at.driver.$k")
        for (k in listOf("bands", "freqHz", "gainDb", "q", "types", "shelfQScale", "peakQScale")) noUnknown(field(peq, k, "$at.peq"), "$at.peq.$k")
        for (k in listOf("replyWaitMs", "replyAttempts", "writeGapMs", "afterSelectMs", "afterSwitchMs", "afterGainMs")) noUnknown(field(pacing, k, "$at.pacing"), "$at.pacing.$k")
        for (k in listOf("vid", "pid", "productName")) noUnknown(field(usb, k, "$at.usb"), "$at.usb.$k")
        noUnknown(field(rec, "name", at), "$at.name")
        if (!bool(usb, "matchByName", "$at.usb")) fail("$at.usb.matchByName must be true: the VID:PID is shared with another Fosi DAC and with Topping, the driver is selected by the USB name")
        if (int(driver, "reportId", "$at.driver") != 1 || int(driver, "payloadBytes", "$at.driver") != 63 || int(driver, "reportBytes", "$at.driver") != 64) fail("$at.driver: the Fosi code speaks report 1 with 63 payload bytes (64 with the ID)")
        val name = ident(at)
        val vid = usbId(field(usb, "vid", "$at.usb"), "$at.usb.vid")
        val pid = usbId(field(usb, "pid", "$at.usb"), "$at.usb.pid")
        val bands = int(peq, "bands", "$at.peq")
        if (bands != 32) fail("$at.peq.bands must be 32: the Fosi code writes all 32 bands of a user slot")
        val gain = range(peq, "gainDb", "$at.peq"); val q = range(peq, "q", "$at.peq"); val freq = range(peq, "freqHz", "$at.peq")
        val types = typeMap(obj(field(peq, "types", "$at.peq"), "$at.peq.types"), "$at.peq.types")
        if (types.none { it.first == "PEAK" }) fail("$at.peq.types must offer PEAK")
        val held = typeMap(obj(field(peq, "heldTypes", "$at.peq"), "$at.peq.heldTypes"), "$at.peq.heldTypes")
        val all = types + held
        if (all.distinctBy { it.first }.size != all.size || all.distinctBy { it.second }.size != all.size || all.any { it.second !in 1..10 })
            fail("$at.peq.types and heldTypes must have distinct types and distinct codes in 1-10")
        val uac1 = obj(field(driver, "uac1", "$at.driver"), "$at.driver.uac1")
        val uac1Bands = int(uac1, "bands", "$at.driver.uac1")
        if (uac1Bands != 8) fail("$at.driver.uac1: expected eight bands")
        if (list(usb["altIds"], "$at.usb.altIds").size != 1) fail("$at needs one UAC 1.0 identity")
        // This list is for the bench inventory only. usb.altIds alone adds identities to USB_IDS and the attach filter.
        val heldPids = list(driver["heldAltIds"] ?: emptyList<Any?>(), "$at.driver.heldAltIds").mapIndexed { i, value ->
            val path = "$at.driver.heldAltIds[$i]"
            usbId(field(obj(value, path), "pid", path), "$path.pid")
        }
        val verified = list(field(rec, "settings", at), "$at.settings").mapIndexedNotNull { i, value ->
            val path = "$at.settings[$i]"
            val row = obj(value, path)
            if (bool(row, "writeVerified", path)) {
                str(row, "write", path)
                ks(str(row, "id", path))
            } else null
        }
        if (dbl(peq, "shelfQScale", "$at.peq") != 1.0 || dbl(peq, "peakQScale", "$at.peq") != 1.0) fail("$at.peq: shelfQScale and peakQScale must be 1.0 until a measurement says otherwise: the Fosi code writes the Q the person set")
        // The unit plays a shelf at a Q of its own whatever Q is typed (measured 11.12.2026): the Q the editor offers (peq.shelfQ, with peq.shelfGainDb: both keys) is one number and driver.shelfNativeQ is the Q the code writes.
        if (!peq.containsKey("shelfGainDb") || !peq.containsKey("shelfQ")) fail("$at.peq.shelfGainDb and shelfQ are required: the DS3 offers a shelf at one Q")
        val shelfGain = range(peq, "shelfGainDb", "$at.peq"); val shelfQRange = range(peq, "shelfQ", "$at.peq")
        if (shelfGain.first < gain.first || shelfGain.second > gain.second) fail("$at.peq.shelfGainDb $shelfGain is not inside peq.gainDb $gain")
        if (shelfQRange.first != shelfQRange.second || shelfQRange.first !in q.first..q.second) fail("$at.peq.shelfQ must be one Q inside peq.q: the typed shelf Q does nothing on the DS3")
        val shelfNativeQ = dbl(driver, "shelfNativeQ", "$at.driver")
        if (shelfNativeQ !in q.first..q.second) fail("$at.driver.shelfNativeQ $shelfNativeQ is outside peq.q $q")
        val pdb = range(preamp, "db", "$at.preamp")
        if (!bool(preamp, "present", "$at.preamp") || !bool(preamp, "wholeDb", "$at.preamp") || pdb.second != 0.0) fail("$at.preamp: the DS3's overall gain is a whole-dB register up to 0 dB")
        val layout = obj(field(driver, "slotLayout", "$at.driver"), "$at.driver.slotLayout")
        val total = int(layout, "total", "$at.driver.slotLayout"); val predefined = int(layout, "predefined", "$at.driver.slotLayout")
        val user = intList(slots, "user", "$at.slots")
        if (user.isEmpty() || user.any { it < predefined || it >= total }) fail("$at.slots.user must be slots from ${predefined} below ${total} (slotLayout)")
        val defaultUser = int(slots, "defaultUser", "$at.slots")
        if (defaultUser !in user) fail("$at.slots.defaultUser $defaultUser is not in slots.user")
        val labels = obj(field(slots, "labels", "$at.slots"), "$at.slots.labels")
        val labelText = labels.entries.joinToString(", ") { (k, v) -> "${k.toIntOrNull() ?: fail("$at.slots.labels key \"$k\" is not a slot number")} to ${ks(v as? String ?: fail("$at.slots.labels.$k must be a string"))}" }
        for (s in user) if (!labels.containsKey(s.toString())) fail("$at.slots.labels must name user slot $s")
        val fw = intList(driver, "minFirmware", "$at.driver")
        if (fw.size != 3) fail("$at.driver.minFirmware must be [major, minor, patch]")
        val flat = list(field(driver, "flatFrequenciesHz", "$at.driver"), "$at.driver.flatFrequenciesHz").map { (it as? Number)?.toDouble() ?: fail("$at.driver.flatFrequenciesHz must hold numbers") }
        if (flat.size != bands) fail("$at.driver.flatFrequenciesHz has ${flat.size} frequencies but peq.bands is $bands")
        if (flat.any { it !in freq.first..freq.second } || flat.zipWithNext().any { (a, b) -> a > b } || flat.toSet().size < 3) fail("$at.driver.flatFrequenciesHz must be ascending, inside peq.freqHz and not one frequency repeated")
        val unused = obj(field(driver, "unusedBand", "$at.driver"), "$at.driver.unusedBand")
        if (int(unused, "type", "$at.driver.unusedBand") != 0 || dbl(unused, "gainDb", "$at.driver.unusedBand") != 0.0) fail("$at.driver.unusedBand must be type 0 (off) at 0 dB")
        if (int(driver, "nameBytes", "$at.driver") != 16) fail("$at.driver.nameBytes must be 16")

        out.append("\n    // ---- $at (devices/${file}): Fosi Audio DS3 ----\n")
        idConsts(out, name, vid, pid)
        out.append("\n    val $name: FosiData = FosiData(\n")
        fun p(k: String, v: String) = out.append("        $k = $v,\n")
        p("id", ks(at)); p("name", ks(str(rec, "name", at))); p("vendorId", "${name}_VENDOR_ID"); p("productId", "${name}_PRODUCT_ID"); p("productName", ks(str(usb, "productName", "$at.usb")))
        p("reportId", "1"); p("reportBytes", "64"); p("payloadBytes", "63"); p("bands", bands.toString())
        p("uac1Bands", uac1Bands.toString())
        p("uac1EqWrites", bool(uac1, "eqWrites", "$at.driver.uac1").toString())
        p("uac1HidInterface", int(uac1, "hidInterface", "$at.driver.uac1").toString())
        p("heldTypeCodes", "mapOf(" + held.joinToString(", ") { "FilterType.${it.first} to ${it.second}" } + ")")
        p("verifiedSettings", "setOf(" + verified.joinToString(", ") + ")")
        p("heldProductIds", "setOf(" + heldPids.joinToString(", ") + ")")
        p("gainMinDb", dl(gain.first)); p("gainMaxDb", dl(gain.second)); p("qMin", dl(q.first)); p("qMax", dl(q.second)); p("freqMinHz", dl(freq.first)); p("freqMaxHz", dl(freq.second))
        p("typeCodes", "mapOf(" + types.joinToString(", ") { "FilterType.${it.first} to ${it.second}" } + ")")
        p("shelfForm", shelfForm(peq, types.any { it.first == "LOW_SHELF" || it.first == "HIGH_SHELF" }, "$at.peq"))
        p("preampMinDb", whole(pdb.first, "$at.preamp.db").toString()); p("preampMaxDb", whole(pdb.second, "$at.preamp.db").toString())
        p("slotsTotal", total.toString()); p("slotsPredefined", predefined.toString())
        p("presetsVerified", bool(slots, "presetsVerified", "$at.slots").toString())
        p("renameVerified", bool(slots, "renameVerified", "$at.slots").toString())
        p("userSlots", "listOf(" + user.joinToString(", ") + ")"); p("defaultUserSlot", defaultUser.toString()); p("slotLabels", "mapOf($labelText)")
        p("minFirmware", "listOf(" + fw.joinToString(", ") + ")")
        p("bandwidth", dl(dbl(driver, "bandwidthField", "$at.driver"))); p("unusedQ", dl(dbl(unused, "q", "$at.driver.unusedBand")))
        p("flatFrequenciesHz", "listOf(" + flat.joinToString(", ") { dl(it) } + ")"); p("nameBytes", "16")
        p("replyWaitMs", "${int(pacing, "replyWaitMs", "$at.pacing")}L"); p("replyAttempts", int(pacing, "replyAttempts", "$at.pacing").toString())
        p("writeGapMs", "${int(pacing, "writeGapMs", "$at.pacing")}L"); p("afterSelectMs", "${int(pacing, "afterSelectMs", "$at.pacing")}L")
        p("afterSwitchMs", "${int(pacing, "afterSwitchMs", "$at.pacing")}L"); p("afterGainMs", "${int(pacing, "afterGainMs", "$at.pacing")}L")
        p("hardwareVerified", bool(driver, "hardwareVerified", "$at.driver").toString())
        p("shelfLimits", "ShelfLimits(${dl(shelfGain.first)}, ${dl(shelfGain.second)}, ${dl(shelfQRange.first)}, ${dl(shelfQRange.second)})"); p("shelfNativeQ", dl(shelfNativeQ))
        out.append("    )\n")
    }

    // ---- reading helpers: every miss is a build failure with the record and the path ------------------------------------

    private fun fail(msg: String): Nothing = throw GradleException("devices/*.json: $msg")

    @Suppress("UNCHECKED_CAST")
    private fun obj(v: Any?, at: String): Map<String, Any?> = (v as? Map<String, Any?>) ?: fail("$at must be an object")

    private fun list(v: Any?, at: String): List<Any?> = (v as? List<Any?>) ?: fail("$at must be an array")

    private fun field(m: Map<String, Any?>, key: String, at: String): Any? {
        if (!m.containsKey(key)) fail("$at.$key is missing")
        return m[key]
    }

    private fun str(m: Map<String, Any?>, key: String, at: String): String = (field(m, key, at) as? String) ?: fail("$at.$key must be a string")

    private fun strOrNull(m: Map<String, Any?>, key: String, at: String): String? = when (val v = field(m, key, at)) {
        null -> null
        is String -> v
        else -> fail("$at.$key must be a string or null")
    }

    private fun strOrNullLit(m: Map<String, Any?>, key: String, at: String): String = strOrNull(m, key, at)?.let { ks(it) } ?: "null"

    private fun int(m: Map<String, Any?>, key: String, at: String): Int = (field(m, key, at) as? Int) ?: fail("$at.$key must be an integer")

    private fun intOrNull(m: Map<String, Any?>, key: String, at: String): Int? = when (val v = field(m, key, at)) {
        null -> null
        is Int -> v
        else -> fail("$at.$key must be an integer or null")
    }

    private fun bool(m: Map<String, Any?>, key: String, at: String): Boolean = (field(m, key, at) as? Boolean) ?: fail("$at.$key must be true or false")

    private fun dbl(m: Map<String, Any?>, key: String, at: String): Double = (field(m, key, at) as? Number)?.toDouble() ?: fail("$at.$key must be a number")

    private fun range(m: Map<String, Any?>, key: String, at: String): Pair<Double, Double> {
        val l = list(field(m, key, at), "$at.$key")
        if (l.size != 2 || l.any { it !is Number }) fail("$at.$key must be [min, max]")
        val a = (l[0] as Number).toDouble(); val b = (l[1] as Number).toDouble()
        if (a > b) fail("$at.$key min is above max")
        return a to b
    }

    private fun intList(m: Map<String, Any?>, key: String, at: String): List<Int> =
        list(field(m, key, at), "$at.$key").map { (it as? Int) ?: fail("$at.$key must hold integers") }

    private fun stringList(m: Map<String, Any?>, key: String, at: String): String {
        val l = list(field(m, key, at), "$at.$key").map { ks(it as? String ?: fail("$at.$key must hold strings")) }
        return if (l.isEmpty()) "emptyList()" else "listOf(" + l.joinToString(", ") + ")"
    }

    private val filterTypes = setOf("PEAK", "LOW_SHELF", "HIGH_SHELF", "LOW_PASS", "HIGH_PASS", "BAND_PASS", "ALL_PASS", "NOTCH", "BAND_STOP")

    private fun typeMap(m: Map<String, Any?>, at: String): List<Pair<String, Int>> =
        m.entries.map { (k, v) ->
            if (k !in filterTypes) fail("$at.$k is not a FilterType (${filterTypes.joinToString(" | ")})")
            k to ((v as? Int) ?: fail("$at.$k must be an integer code"))
        }

    /** "0x2972" or a plain integer. */
    private fun usbId(v: Any?, at: String): Int = when (v) {
        is Int -> v
        is String -> runCatching { Integer.decode(v) }.getOrNull() ?: fail("$at \"$v\" is not a number")
        else -> fail("$at must be a hex string or an integer")
    }

    /** A register or command byte: "0x24" or a plain integer. */
    private fun hexInt(v: Any?, at: String): Int = usbId(v, at).also { if (it !in 0..255) fail("$at $it is not a byte") }

    private fun whole(d: Double, at: String): Int = if (d == Math.rint(d)) d.toInt() else fail("$at must be whole numbers")

    private fun close(a: Double, b: Double) = Math.abs(a - b) < 1e-9

    private fun noUnknown(v: Any?, at: String) {
        when (v) {
            "unknown" -> fail("$at is \"unknown\" but its driver needs a value; fill it from evidence (a bench log or vendor code), or keep the code value in core/devices/PendingRecords.kt - do not default it here")
            is Map<*, *> -> v.forEach { (k, x) -> noUnknown(x, "$at.$k") }
            is List<*> -> v.forEachIndexed { i, x -> noUnknown(x, "$at[$i]") }
        }
    }

    // ---- emitting helpers ----------------------------------------------------------------------------------------------

    private fun ident(id: String): String {
        if (!Regex("[a-z][a-z0-9-]*").matches(id)) fail("record id \"$id\" must be lower-case letters, digits and dashes")
        return id.uppercase().replace('-', '_')
    }

    private fun dl(d: Double): String = d.toString()

    /**
     * A register-over-intended Q factor (`peq.shelfQScale`, `peq.peakQScale`): a positive finite number, or "sqrt2" for the factor the KA15 and the TRN were measured at.
     * "sqrt2" is emitted as the expression `sqrt(2.0)`, never a rounded literal (a literal would change the register bytes).
     */
    private fun qScale(m: Map<String, Any?>, key: String, at: String): String = when (val v = field(m, key, at)) {
        "sqrt2" -> "sqrt(2.0)"
        is Number -> if (v.toDouble().isFinite() && v.toDouble() > 0) dl(v.toDouble()) else fail("$at.$key must be a positive number or \"sqrt2\"")
        else -> fail("$at.$key must be a number or \"sqrt2\"")
    }

    /**
     * The shelf form of the DAC (`peq.shelfForm`): "q" (the DAC builds the shelf from its registers, RBJ `alpha = sin(w0)/(2Q)`, Q = register / shelfQScale) or "slope" (the DAC plays the biquad coefficients Contour computes, RBJ
     * shelf slope S = Q). "unknown" is allowed only where [hasShelf] is false (the record offers no shelf in `peq.types`); the code then uses the slope form. Emitted as `ShelfForm.Q` or `ShelfForm.SLOPE`.
     */
    private fun shelfForm(m: Map<String, Any?>, hasShelf: Boolean, at: String): String = when (val v = field(m, "shelfForm", at)) {
        "q" -> "ShelfForm.Q"
        "slope" -> "ShelfForm.SLOPE"
        "unknown" -> if (hasShelf) fail("$at.shelfForm is \"unknown\" but peq.types offers a shelf: measure the form on the DAC and state q or slope") else "ShelfForm.SLOPE"
        else -> fail("$at.shelfForm must be \"q\", \"slope\" or \"unknown\" (unknown only where the record offers no shelf), not $v")
    }

    /** The rate (Hz) the DSP runs the biquad coefficients at (`peq.coefficientRateHz`): a positive finite number. */
    private fun rateHz(m: Map<String, Any?>, key: String, at: String): String = when (val v = field(m, key, at)) {
        is Number -> if (v.toDouble().isFinite() && v.toDouble() > 0) dl(v.toDouble()) else fail("$at.$key must be a positive number of Hz")
        else -> fail("$at.$key must be a number of Hz")
    }

    // Optional intended Q ceiling for scaled shelves, independent of the PK/pass register range.
    private fun shelfQMax(peq: Map<String, Any?>, at: String): String? {
        if ("shelfQMax" !in peq) return null
        val top = dbl(peq, "shelfQMax", "$at.peq")
        val base = range(peq, "q", "$at.peq")
        if (peq["shelfQScale"] != "sqrt2" || peq["shelfForm"] != "q" || top !in (base.second / Math.sqrt(2.0))..base.second)
            fail("$at.peq.shelfQMax must extend scaled Q shelves within the base Q maximum")
        return dl(top)
    }

    private fun hex(i: Int): String = "0x%02X".format(i)

    private fun setOfInts(l: List<Int>): String = if (l.isEmpty()) "emptySet()" else "setOf(" + l.joinToString(", ") + ")"

    private fun ks(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '$' -> append("\\$")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
        append('"')
    }
}

tasks.register<GenerateDeviceCatalog>("generateDeviceCatalog") {
    group = "build"
    description = "Generates GeneratedDevices.kt from the device records in <repo>/devices/*.json"
    // Same root rule as repoRoot in build.gradle.kts: the repo root is android/.. .
    records.from(fileTree(rootProject.projectDir.parentFile.resolve("devices")) { include("*.json") })
    supported.set(rootProject.projectDir.parentFile.resolve("docs/devices/supported.json"))
    outputDir.set(layout.buildDirectory.dir("generated/devices/kotlin"))
}
