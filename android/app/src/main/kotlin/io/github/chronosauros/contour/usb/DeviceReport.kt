package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import android.os.Build
import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.core.native.UnknownProbe
import io.github.chronosauros.contour.core.native.UnknownRead
import io.github.chronosauros.contour.core.native.UnknownReport
import io.github.chronosauros.contour.core.native.TesterAnswers
import io.github.chronosauros.contour.core.native.UnknownTest
import io.github.chronosauros.contour.session.ReportSanitizer
import io.github.chronosauros.contour.session.TesterReport
import kotlinx.serialization.json.*

/** Build the same complete app v2 report for immediate delivery and local replug storage. */
object DeviceReport {
    /** Where this app's own build comes from, as the page and the report list it. */
    /** [ver] the full version name (`1.9.6-test5`): [app] drops the suffix, and the betas of one version differ only there. */
    class Env(val phone: String, val android: String, val sdk: Int, val app: String, val channel: String, val ver: String? = null) {
        companion object {
            fun current(): Env = Env(
                phone = Build.MANUFACTURER + " " + Build.MODEL,
                android = Build.VERSION.RELEASE,
                sdk = Build.VERSION.SDK_INT,
                // the version without its channel suffix (1.8.4-perf, 1.8.4-cn.1): the channel has its own field
                app = BuildConfig.VERSION_NAME.substringBefore('-'),
                channel = when (BuildConfig.BUILD_TYPE) { "debug", "perf" -> "perf"; else -> BuildConfig.BUILD_TYPE },
                ver = BuildConfig.VERSION_NAME,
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

    private fun coreEnv(e: Env) = UnknownReport.Env(e.phone, e.android, e.sdk, e.app, e.channel, e.ver)

    /** This app and phone now, as the report writes them (a report of a DAC under test is built when it is sent, [io.github.chronosauros.contour.core.native.UnderTestReport]). */
    fun coreEnvNow(): UnknownReport.Env = coreEnv(Env.current())

    private fun typeWord(t: Int) = when (t) {
        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "ctl"
        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "iso"
        UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
        else -> "int"
    }

    internal fun tag(nonce: String, key: String?) = key?.takeIf { it.isNotEmpty() }?.let {
        java.security.MessageDigest.getInstance("SHA-256").digest("$nonce:$it".encodeToByteArray()).toHexString()
    }

    // Pin the original trial, not the later version that opens REPORT.
    private fun JsonObject.withTrial(test: UnknownTest.Outcome?): JsonObject {
        val nonce = test?.attempt ?: return this
        return JsonObject(this + ("trial" to buildJsonObject {
            put("build", BuildConfig.VERSION_CODE); put("ver", BuildConfig.VERSION_NAME)
            put("attempt", nonce); test.unitTag?.let { put("unit", it) }
            for ((key, bytes) in test.comparison) put(key, bytes)
            if (test.noSerial) put("unitCheck", "none")
        }))
    }

    fun delivery(base: String, d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null,
                 test: UnknownTest.Outcome? = null, rateNote: String? = null, watchNote: String? = null,
                 answers: TesterAnswers? = null): TesterReport.Delivery {
        val full = UnknownReport.fullPayload(coreUsb(d), coreEnv(env), chip, test, rateNote, watchNote, answers)
        return TesterReport.deliver(base, full.withTrial(test), fragment = UnknownReport::fragment)
    }

    fun payloadJson(d: UnknownDac, env: Env, chip: UnknownProbe.Outcome?, test: UnknownTest.Outcome?,
                    rateNote: String? = null): String = ReportSanitizer.sanitize(
        UnknownReport.fullPayload(coreUsb(d), coreEnv(env), chip, test, rateNote).withTrial(test)
    ).toString()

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

internal fun designRateNote(dac: UnknownDac, outcome: UnknownProbe.Outcome?) =
    if (outcome?.plan?.family == UnknownProbe.Family.KT_MICRO) io.github.chronosauros.contour.core.native.KtDesignRates.note(dac.vid, dac.pid, dac.name, outcome.read?.bands.orEmpty().map { it.f.toInt() }) else null
