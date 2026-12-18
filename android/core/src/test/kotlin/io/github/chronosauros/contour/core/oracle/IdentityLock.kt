package io.github.chronosauros.contour.core.oracle

import io.github.chronosauros.contour.core.*
import kotlinx.serialization.json.*
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

internal val root = File(requireNotNull(System.getProperty("contour.repoRoot")))
internal val records = requireNotNull(root.resolve("devices").listFiles())
    .filter { it.isFile && it.extension == "json" }.sortedBy { it.name }
    .associate { it.nameWithoutExtension to Json.parseToJsonElement(it.readText()).jsonObject }
internal val ids = records.keys

private fun Int.usbHex() = toString(16).uppercase().padStart(4, '0')
private fun UsbCase.find(name: String?) = CatalogCase.resolve(vendorId, productId, name)

private fun filterEntries(): List<String> {
    val xml = File(requireNotNull(System.getProperty("contour.usbFilterXml")))
    val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).getElementsByTagName("usb-device")
    return List(nodes.length) { i ->
        val attrs = nodes.item(i).attributes
        fun id(key: String) = attrs.getNamedItem(key).nodeValue.toInt().usbHex()
        listOf(id("vendor-id"), id("product-id"), attrs.getNamedItem("product-name")?.nodeValue).joinToString("\t")
    }.sorted()
}

internal fun identityLock(): String = Proven.asChannel(BuildChannel.RELEASE) {
    val rows = usbCases.sortedWith(compareBy({ it.recordId }, { it.vendorId }, { it.productId }, { it.productName }))
    val counts = records.mapValues { (_, record) ->
        val hid = record.getValue("transports").jsonArray.single {
            it.jsonObject.getValue("kind").jsonPrimitive.content == "usb-hid"
        }.jsonObject
        1 + (hid["altIds"]?.jsonArray?.size ?: 0)
    }
    check(counts == rows.groupingBy { it.recordId }.eachCount()) { "Device files and generated primary/alternate IDs disagree" }
    val enabled = rows.filter { it.visible(Proven.releaseChannel) }
    val misses = mutableListOf<String>()
    buildString {
        appendLine("recordId\tfamily\tvid\tpid\tmatchByName\tproductName\tnameAliases\treadOnly\teqReadOnly\tfindDevice")
        for (row in rows) {
            val id = row.recordId
            val family = records.getValue(id).getValue("family").jsonPrimitive.content
            val target = row.find(row.productName)
            val found = target?.id
            check(found == (if (row in enabled) id else null)) { "$id resolved to $found" }
            for (alias in row.nameAliases) check(row.find(alias) == target) { "$id alias $alias" }
            val vid = row.vendorId.usbHex()
            val pid = row.productId.usbHex()
            appendLine(listOf(id, family, vid, pid, row.matchByName, row.productName, row.nameAliases.sorted(),
                target?.readOnly, target?.eqReadOnly, found).joinToString("\t"))
            if (row.matchByName) {
                val name = requireNotNull(row.productName)
                val wrongCase = if (name.lowercase() != name) name.lowercase() else name.uppercase()
                for (bad in listOf(null, "$name!", wrongCase).filter { it != name && it !in row.nameAliases }) {
                    check(row.find(bad) == null) { "$id recognised near miss '$bad'" }
                    misses += "$id\t$vid\t$pid\t$bad\tnull"
                }
            }
        }
        appendLine("# Near misses: recordId, vid, pid, productName, findDevice")
        misses.forEach { appendLine(it) }
        appendLine("# device_filter.xml: vid, pid, product-name")
        filterEntries().forEach { appendLine(it) }
    }
}
