package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import android.os.Build
import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.UnknownTest

/**
 * The report of a USB audio device Contour does not support, in the link format v2 of `docs/shared/webhid-probe.js` (validateReport, decodeFragment) shared with the page contoureq.app/add/:
 * `#v=2&d=` and the base64url of the deflate-raw compressed JSON. The app never talks to the internet: SEND REPORT only opens the browser on [link]; the data stay in the fragment of the
 * address, which no server sees until the person sends the report on the page. The name for the device list and the contact are typed on the page: the link never carries personal data
 * (no serial number, profiles, file names, accounts, name or contact). The JSON, the shrinking to 6000 characters and the encoding are [UnknownReport] (pure JVM, so a test builds the same
 * link and the page's own code decodes it); this object gives it what Android tells and writes the plain-text form.
 */
object DeviceReport {
    /** Where this app's own build comes from, as the page and the report list it. */
    class Env(val phone: String, val android: String, val sdk: Int, val app: String, val channel: String) {
        companion object {
            fun current(): Env = Env(
                phone = Build.MANUFACTURER + " " + Build.MODEL,
                android = Build.VERSION.RELEASE,
                sdk = Build.VERSION.SDK_INT,
                // the version without its channel suffix (1.8.4-perf, 1.8.4-cn.1): the channel has its own field
                app = BuildConfig.VERSION_NAME.substringBefore('-'),
                channel = when (BuildConfig.BUILD_TYPE) { "debug", "perf" -> "perf"; else -> BuildConfig.BUILD_TYPE },
            )
        }
    }

    /** The EQ CONTROL words of the report: always the English ones, whatever language the sheet is shown in. */
    fun eqSummary(d: UnknownDac): String = when (d.eqControl) {
        EqControl.HID_REPORTS -> "HID · ${d.largestReport}-byte reports"
        EqControl.HID -> "HID"
        EqControl.BUTTONS_ONLY -> "Buttons only"
        EqControl.NO_HID -> "No HID interface"
    }

    /** What the device is called when the USB name is empty. */
    fun fallbackName(d: UnknownDac): String = "USB DAC " + usbId(d)

    fun usbId(d: UnknownDac): String = "%04X:%04X".format(d.vid, d.pid)

    /** Bytes as the report writes them: two uppercase hex digits each, a space between. */
    fun hex(b: ByteArray): String = UnknownReport.hex(b)

    private fun coreUsb(d: UnknownDac) = UnknownReport.Usb(
        d.vid, d.pid, d.name ?: "", d.maker, d.version, eqSummary(d),
        d.interfaces.map { i -> UnknownReport.Interface(i.id, i.alt, i.cls, i.sub, i.pro, i.endpoints.map { e -> UnknownReport.Endpoint(e.address, e.type, e.inbound, e.maxPacket) }) },
    )

    private fun coreEnv(e: Env) = UnknownReport.Env(e.phone, e.android, e.sdk, e.app, e.channel)

    private fun typeWord(t: Int) = when (t) {
        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "ctl"
        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "iso"
        UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
        else -> "int"
    }

    /** The address SEND REPORT opens: [base] (the page of this build's language) and the fragment. */
    fun link(base: String, d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null, test: UnknownTest.Outcome? = null, rateNote: String? = null, watchNote: String? = null): String =
        UnknownReport.link(base, coreUsb(d), coreEnv(env), chip, test, rateNote, watchNote)

    /** The report as JSON text, kept with an added DAC so the KEPT / LOST card can send it again with the result of the replug ([UnknownReport.link] encodes it). */
    fun payloadJson(d: UnknownDac, env: Env, chip: UnknownProbe.Outcome?, test: UnknownTest.Outcome?, rateNote: String? = null): String = UnknownReport.payload(coreUsb(d), coreEnv(env), chip, 0, test, rateNote).toString()

    /** The address a report kept as JSON text opens: [base] and the fragment of [payload] ([withReplugResult] when [persisted] is not null, the TestWatch line [watchNote] in its notes when it is not null). */
    fun linkOf(base: String, payload: String, persisted: Boolean?, watchNote: String? = null): String {
        val kept = (if (persisted != null) io.github.chronosauros.contour.core.native.withReplugResult(payload, persisted) else null)
            ?: kotlinx.serialization.json.Json.parseToJsonElement(payload) as kotlinx.serialization.json.JsonObject
        val o = if (watchNote != null) io.github.chronosauros.contour.core.native.withWatchNote(kept, watchNote) else kept
        return base + UnknownReport.fragment(o)
    }

    /** The chip check in one line of the plain text, English: "WalkPlay, version 0.2", "KT Micro, answered", "FiiO shape, no answer", "none". */
    private fun chipLine(o: UnknownProbe.Outcome): String {
        val plan = o.plan ?: return "none"
        val version = o.version
        return when {
            version != null -> "${plan.family.label}, version $version"
            o.answered -> "${plan.family.label}, answered"
            else -> "${plan.family.label} shape, no answer"
        }
    }

    /** The EQ the read found, one line per band, as the report carries it. */
    private fun StringBuilder.appendEq(r: UnknownRead.Result) {
        if (!r.answered) return
        r.firmware?.let { appendLine("Firmware: $it") }
        r.slot?.let { appendLine("Slot: $it" + (r.slotLabel?.let { l -> " ($l)" } ?: "")) }
        r.preampDb?.let { appendLine("Preamp: ${num(it)} dB") }
        r.bandCount?.let { appendLine("Bands: $it") }
        r.bands.forEach { b -> appendLine("Band ${b.i + 1}: ${b.type} ${b.f} Hz ${if (b.g > 0) "+" else ""}${num(b.g)} dB Q ${num(b.q)}" + if (b.enabled) "" else " (off)") }
        r.notes.forEach { appendLine("Note: $it") }
    }

    private fun num(x: Double): String = if (x == Math.rint(x)) x.toLong().toString() else "%.3f".format(java.util.Locale.ROOT, x).trimEnd('0').trimEnd('.')

    /** The write test in one line of the plain text, English, like the page's: "passed (read-back match, original restored)", "not run". */
    private fun testLine(t: UnknownTest.Outcome?): String = when {
        t == null -> "not run"
        t.status == UnknownTest.Status.SKIPPED -> "not run (${t.reason ?: "refused"})"
        else -> {
            val details = ArrayList<String>()
            t.readbackMatch?.let { details += if (it) "read-back match" else "read-back mismatch" }
            t.restoredMatch?.let { details += if (it) "original restored" else "restore mismatch" }
            if (t.backupKept) details += "restore owed"
            t.status.word + if (details.isEmpty()) "" else " (" + details.joinToString(", ") + ")"
        }
    }

    /** The plain-text form (COPY), in the order of the page's issue body. */
    fun text(d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null, test: UnknownTest.Outcome? = null): String = buildString {
        val name = d.name?.takeIf { it.isNotEmpty() } ?: fallbackName(d)
        appendLine("Device report: $name")
        appendLine("Name: $name")
        d.maker?.let { appendLine("Maker: $it") }
        appendLine("USB ID: ${usbId(d)}")
        appendLine("USB name: \"${d.name ?: ""}\"")
        appendLine("EQ control: ${eqSummary(d)}")
        appendLine("Phone: ${env.phone}, Android ${env.android}")
        appendLine("Contour: ${env.app} (${env.channel})")
        appendLine("Chip check: " + (chip?.let { chipLine(it) } ?: "not run"))
        chip?.read?.let { appendEq(it) }
        appendLine("Write test: " + testLine(test))
        appendLine("Interfaces:")
        for (i in d.interfaces) {
            val eps = i.endpoints.joinToString("") { e -> ", ${typeWord(e.type)} ${if (e.inbound) "in" else "out"} 0x%02X ${e.maxPacket}".format(e.address) }
            appendLine("IF ${i.id} alt ${i.alt}: class ${i.cls}/${i.sub}/${i.pro}$eps")
        }
        chip?.hids?.forEach { appendLine("HID report descriptor IF ${it.id}: ${hex(it.descriptor.copyOf(minOf(it.descriptor.size, UnknownProbe.MAX_DESCRIPTOR_BYTES)))}") }
    }.trimEnd()
}
