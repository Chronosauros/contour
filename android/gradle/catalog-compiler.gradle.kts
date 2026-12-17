import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/** Project the transitional envelope like RecordV2Loader. No generated sources or runtime I/O. */
abstract class CompileDeviceCatalog : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val records: ConfigurableFileCollection

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val features: RegularFileProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val supported: RegularFileProperty

    @get:OutputDirectory abstract val outputDir: DirectoryProperty

    private val families = setOf("fiio", "fosi", "ktmicro", "moondrop", "moondrop-gen1", "walkplay")
    private val stages = setOf("report", "beta", "stable")
    private val indexKeys = listOf("id", "name", "vendor", "family", "stage", "addedAt", "transports")

    private fun Map<*, *>.field(key: String): Any = this[key] ?: throw GradleException("Missing $key")
    private fun Map<*, *>.obj(key: String) = field(key) as Map<*, *>
    private fun Any.rows() = (this as List<*>).map { it as Map<*, *> }
    private fun Map<*, *>.text(key: String) = (field(key) as String).also { require(it.isNotBlank()) }
    private fun read(file: File) = JsonSlurper().parseText(file.readText()) as Map<*, *>

    private fun sorted(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.associate { it.key as String to sorted(it.value) }.toSortedMap()
        is List<*> -> value.map { sorted(it) }
        else -> value
    }

    private fun emit(path: String, data: Any) {
        val file = outputDir.file("catalog/$path.json").get().asFile
        file.parentFile.mkdirs()
        file.writeText(JsonOutput.toJson(sorted(data)) + "\n", Charsets.UTF_8)
    }

    private fun featureCatalog(): Map<*, *> {
        val source = read(features.get().asFile)
        require(source["schemaVersion"] == 1) { "Expected feature schemaVersion 1" }
        val rows = source.field("features").rows().sortedBy { it.text("id") }
        val ids = mutableSetOf<String>()
        require(rows.isNotEmpty())
        for (row in rows) {
            val id = row.text("id")
            require(ids.add(id)) { "Duplicate feature $id" }
            require(row["stage"] in stages) { "Invalid stage for feature $id" }
        }
        return source + ("features" to rows)
    }

    private fun slots(s: Map<*, *>) = buildMap<String, Any> {
        val user = s.field("user")
        val custom = user == listOf("Custom")
        val empty = emptyList<Int>()
        require("declaredWritable" !in s || s["declaredWritable"] == user)
        put("user", when {
            custom -> listOf(0)
            user == "unknown" -> empty
            else -> user as List<*>
        })
        val stock = if (custom && "stock" !in s) empty else s.field("stock")
        put("stock", if (stock == "unknown") empty else stock as List<*>)
        require("bypass" in s)
        put("bypass", when (val b = s["bypass"]) {
            null -> empty
            "unknown" -> {
                require(user == "unknown")
                empty
            }
            is List<*> -> b
            is String -> {
                require(b.startsWith("EQ switch,") || b.startsWith("EQ enable register "))
                empty
            }
            else -> listOf(b)
        })
        put("namesMode", when (val mode = s.text("names")) {
            "unknown" -> "none"
            "device-by-slot", "device-by-index" -> "device"
            else -> mode
        })
        if ("labels" in s && s["labels"] != "unknown") put("labels", s.obj("labels"))
    }

    private data class Usb(val vid: Int, val pid: Int, val name: String?, val aliases: Set<String>,
                           val byName: Boolean, val readOnly: Boolean)

    private fun number(raw: Any): Int {
        val s = raw.toString()
        val n = if (s.startsWith("0x", true)) s.drop(2).toInt(16) else s.toInt()
        require(n in 0..65535)
        return n
    }

    private fun identities(legacy: Map<*, *>, route: Map<*, *>): List<Usb> {
        fun usb(row: Map<*, *>, old: Boolean, alt: Boolean): Usb {
            val vid = if (old && alt) row["vid"] ?: legacy.field("vid") else row.field("vid")
            val name = row["productName"] as String?
            val aliases = (row["nameAliases"] as List<*>?).orEmpty().map { it as String }.toSet()
            val byName = (old && alt) || row["matchByName"] == true
            val readOnly = if (old) row["writes"] == false else row["readOnly"] == true
            return Usb(number(vid), number(row.field("pid")), name?.takeUnless { old && it == "unknown" },
                aliases, byName, readOnly)
        }
        fun alts(row: Map<*, *>, old: Boolean) = row["altIds"]?.rows().orEmpty().map { usb(it, old, true) }
        val primary = usb(route.obj("usb"), false, false)
        val alternatives = alts(route, false)
        val old = alts(legacy, true)
        val result = listOf(primary) + alternatives
        require(result.none { it.byName && it.name.isNullOrBlank() }) { "Name matching requires productName" }
        require(primary == usb(legacy, true, false) && alternatives.size == old.size &&
            alternatives.toSet() == old.toSet()) { "usb/altIds disagree with transports" }
        return result
    }

    private fun project(source: Map<*, *>, index: MutableList<Map<String, Any?>>,
                        seen: MutableMap<Pair<Int, Int>, MutableSet<String>>): Map<String, Any?> {
        val family = source.text("family")
        require(family in families) { "Unknown family $family" }
        val routes = source.field("transports").rows()
        require(source["stage"] in stages && routes.all { it["stage"] in stages }) { "Invalid stage" }
        val route = routes.single { it["kind"] == "usb-hid" }
        require(routes.all { it["readOnly"] is Boolean })
        require(routes.filterNot { it === route }.all { it["usb"] == null && it["altIds"]?.rows().isNullOrEmpty() }) {
            "Only USB HID routes can declare USB identities"
        }
        for (usb in identities(source.obj("usb"), route)) {
            val pair = usb.vid to usb.pid
            val names = if (usb.byName) usb.aliases + requireNotNull(usb.name) else emptySet()
            val previous = seen[pair]
            require(previous == null || (previous.isNotEmpty() && names.isNotEmpty() && names.none { it in previous })) {
                "USB collision at ${usb.vid}:${usb.pid} without disjoint product names"
            }
            seen.getOrPut(pair) { mutableSetOf() }.addAll(names)
        }
        val base = buildMap<String, Any?> {
            for (key in indexKeys) put(key, source.field(key))
            for (key in listOf("shortName", "variant")) if (key in source) put(key, source[key])
        }
        val driver = source.obj("driver")
        require("bluetooth" !in driver && "presetBands" !in driver)
        val presets = source.obj("slots")["presetBands"] as? Map<*, *>
        val bt = source["bluetooth"] as Map<*, *>?
        val rfcomm = routes.count { it["kind"] == "bt-rfcomm" }
        require(rfcomm == if (bt?.get("transport") == "rfcomm") 1 else 0)
        index += if (rfcomm == 0) base else base + mapOf(
            "bluetoothName" to requireNotNull(bt).text("name"), "bluetoothSdpUuid" to bt.text("sdpUuid"))
        return base + mapOf(
            "schemaVersion" to 2,
            "driver" to buildMap {
                putAll(driver)
                if (bt != null) put("bluetooth", bt.filterKeys { it != "notes" && it != "tested" })
                if (presets != null) put("presetBands", presets.obj("bands"))
            },
            "slots" to slots(source.obj("slots")),
            "peq" to source.field("peqModel"),
            "settings" to source.field("settingsModel"),
            "persistence" to source.field("persistence"),
            "ab" to source.field("ab"),
            "timing" to source.field("timing"),
            "tested" to mapOf("hardwareProofs" to source.obj("tested").field("hardwareProofs")),
        )
    }

    // Keep display-only data out of driver records. No presentation field authorizes a write.
    private fun presentation(source: Map<*, *>): Map<String, Any> = buildMap {
        if (source["family"] == "fiio") {
            put("placements", source.field("settings").rows().associate {
                it.text("id") to mapOf("section" to it["section"], "group" to it.field("group"))
            })
            put("preview", source.obj("preview"))
            put("info", source.field("info"))
        }
        if (source["family"] == "moondrop-gen1") {
            val slots = source.obj("slots")
            put("picker", slots["stockPicker"] == true)
            put("inline", slots["stockPickerInline"] == true)
        }
    }

    @TaskAction fun compile() {
        val presentation = mutableMapOf<String, Map<String, Any>>()
        val index = mutableListOf<Map<String, Any?>>()
        val seen = mutableMapOf<Pair<Int, Int>, MutableSet<String>>()
        val ids = mutableSetOf<String>()
        val rows = records.files.sortedBy { it.name }.map { file ->
            try {
                val source = read(file)
                val id = source.text("id")
                require(ids.add(id)) { "Duplicate device $id" }
                require(id == file.nameWithoutExtension) { "Unexpected device id $id" }
                presentation[id] = presentation(source)
                project(source, index, seen)
            } catch (e: Exception) {
                throw GradleException("${file.name}: ${e.message}", e)
            }
        }
        val flags = try { featureCatalog() } catch (e: Exception) {
            throw GradleException("features.json: ${e.message}", e)
        }
        val slugs = mutableMapOf<String, String>()
        for (page in JsonSlurper().parseText(supported.get().asFile.readText()).rows()) {
            val id = page.text("id")
            require(id in ids)
            val slug = page["soundbloomsSlug"] ?: continue
            require(slug is String && Regex("[a-z0-9]+(-[a-z0-9]+)*").matches(slug))
            require(slugs.put(id, slug) == null)
            presentation[id] = presentation.getValue(id) + ("slug" to slug)
        }
        emit("index", mapOf("schemaVersion" to 2, "devices" to index.sortedBy { it["id"] as String },
            "presentation" to presentation.filterValues { it.isNotEmpty() }))
        emit("features", flags)
        for (family in families) {
            emit("families/$family", rows.filter { it["family"] == family }.sortedBy { it["id"] as String })
        }
    }
}

val repo = (project.findProperty("catalogRepo") as? File) ?: rootProject.projectDir.parentFile
tasks.withType<CompileDeviceCatalog>().configureEach {
    supported.set(repo.resolve("docs/devices/supported.json"))
}
val deviceFiles = fileTree(repo.resolve("devices")) { include("*.json") }
tasks.register<CompileDeviceCatalog>("compileDeviceCatalog") {
    records.from(deviceFiles)
    features.set(repo.resolve("config/features.json"))
    outputDir.set(layout.buildDirectory.dir("generated/deviceCatalog"))
}

// The applied script's task type is private to its classloader. Give AGP its typed directory accessor.
extra["catalogOutput"] = { task: Task -> (task as CompileDeviceCatalog).outputDir }

// Two independent 29+1 builds per dialect. Only the test resource set sees these outputs.
if (project.name == "core-session") {
    for (family in listOf("ktmicro", "walkplay")) {
        val inputsDir = tasks.register<Sync>("prepareTrackA_$family") {
            from(deviceFiles)
            from("src/test/trackA/$family")
            into(layout.buildDirectory.dir("trackA/$family/records"))
        }
        for (run in 1..2) {
            val catalog = tasks.register<CompileDeviceCatalog>("compileTrackA_${family}_$run") {
                records.from(inputsDir.map { it.outputs.files.asFileTree })
                features.set(repo.resolve("config/features.json"))
                outputDir.set(layout.buildDirectory.dir("trackA/$family/$run"))
            }
            tasks.named<Copy>("processTestResources") {
                from(catalog) { into("trackA/$family/$run") }
            }
        }
    }
}
