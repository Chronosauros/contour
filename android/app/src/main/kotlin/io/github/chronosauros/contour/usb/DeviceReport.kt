package io.github.chronosauros.contour.usb

import android.hardware.usb.UsbConstants
import android.os.Build
import android.util.Base64
import io.github.chronosauros.contour.BuildConfig
import io.github.chronosauros.contour.core.native.UnknownProbe
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/**
 * The report of a USB audio device Contour does not support, in the link format v2 of `docs/shared/webhid-probe.js` (validateReport, decodeFragment) shared with the page contoureq.app/add/:
 * `#v=2&d=` and the base64url of the deflate-raw compressed JSON. The app never talks to the internet: SEND REPORT only opens the browser on [link]; the data stay in the fragment of the
 * address, which no server sees until the person sends the report on the page. The name for the device list and the contact are typed on the page: the link never carries personal data
 * (no serial number, profiles, file names, accounts, name or contact).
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

    private const val NAME_MAX = 64
    private const val PHONE_MAX = 80
    private const val ANDROID_MAX = 16
    private const val FIRMWARE_MAX = 32
    private const val HID_MAX = 8
    private const val IFACES_MAX = 16
    private const val EPS_MAX = 8
    private const val FRAGMENT_MAX = 6000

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

    private fun hex4(v: Int) = "%04X".format(v)

    /** [s] without the control characters U+0000-U+001F and U+007F (the page rejects them), cut to [max] characters. */
    private fun clean(s: String, max: Int): String = s.filterNot { it.code <= 0x1F || it.code == 0x7F }.take(max)

    private val BCD = Regex("^[0-9A-Za-z.]{1,8}$")

    /** The `op` of the one frame of a family, as the page reads it. */
    private fun opName(f: UnknownProbe.Family) = when (f) {
        UnknownProbe.Family.WALKPLAY -> "VERSION"
        UnknownProbe.Family.KT_MICRO -> "REG_24"
        UnknownProbe.Family.FIIO -> "SLOT"
        UnknownProbe.Family.MOONDROP_GEN1 -> "PRESET"
    }

    private fun typeWord(t: Int) = when (t) {
        UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "ctl"
        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "iso"
        UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
        else -> "int"
    }

    /** Bytes as the report writes them: two uppercase hex digits each, a space between. */
    fun hex(b: ByteArray): String = b.joinToString(" ") { "%02X".format(it) }

    /**
     * The `usb.hid` key (stage 2, the chip check): the report descriptor of each HID interface that was read, [descLimit] bytes at most each, 512 by the format; null when none was read or
     * [descLimit] is 0.
     */
    private fun hid(o: UnknownProbe.Outcome, descLimit: Int): JSONArray? {
        if (descLimit <= 0 || o.hids.isEmpty()) return null
        val hid = JSONArray()
        for (h in o.hids.take(HID_MAX)) hid.put(JSONObject().put("i", h.id).put("desc", hex(h.descriptor.copyOf(minOf(h.descriptor.size, descLimit)))))
        return hid
    }

    /**
     * The `probe` key: `family` (the row that matched, or "none"; "none" too when the chip check did not run), `firmware` (the version read), `frames` (the one frame sent and its reply, the bytes
     * after the report id, `rx` "" for no answer; empty when no row matched) and, when the chip check did not run, the `notes`. The page rejects a report without `probe` and `frames`.
     */
    private fun probe(chip: UnknownProbe.Outcome?): JSONObject {
        val p = JSONObject()
        p.put("family", chip?.family?.label ?: "none")
        chip?.version?.let { v -> clean(v, FIRMWARE_MAX).takeIf { it.isNotEmpty() }?.let { p.put("firmware", it) } }
        val frames = JSONArray()
        chip?.let { c -> c.plan?.let { plan -> frames.put(JSONObject().put("op", opName(plan.family)).put("tx", hex(plan.tx)).put("rx", hex(c.rxData))) } }
        p.put("frames", frames)
        if (chip == null) p.put("notes", JSONArray().put("chip check not run in the app"))
        return p
    }

    private fun json(d: UnknownDac, env: Env, ifaceLimit: Int, chip: UnknownProbe.Outcome?, descLimit: Int): JSONObject {
        val usb = JSONObject()
        usb.put("vid", hex4(d.vid))
        usb.put("pid", hex4(d.pid))
        usb.put("name", clean(d.name ?: "", NAME_MAX))
        d.maker?.let { m -> clean(m, NAME_MAX).takeIf { it.isNotEmpty() }?.let { usb.put("maker", it) } }
        d.version?.takeIf { BCD.matches(it) }?.let { usb.put("bcd", it) }
        usb.put("eqControl", eqSummary(d))
        val ifaces = JSONArray()
        for (i in d.interfaces.take(ifaceLimit)) {
            val eps = JSONArray()
            for (e in i.endpoints.take(EPS_MAX)) {
                eps.put(JSONObject().put("a", "%02X".format(e.address)).put("t", typeWord(e.type)).put("d", if (e.inbound) "in" else "out").put("m", e.maxPacket))
            }
            ifaces.put(JSONObject().put("n", i.id).put("alt", i.alt).put("cls", i.cls).put("sub", i.sub).put("pro", i.pro).put("eps", eps))
        }
        usb.put("ifaces", ifaces)
        chip?.let { hid(it, descLimit) }?.let { usb.put("hid", it) }
        val e = JSONObject()
            .put("phone", clean(env.phone, PHONE_MAX))
            .put("android", clean(env.android, ANDROID_MAX))
            .put("sdk", env.sdk)
            .put("app", env.app)
            .put("channel", env.channel)
        return JSONObject().put("v", 2).put("src", "app").put("usb", usb).put("probe", probe(chip)).put("env", e)
    }

    /**
     * The report as the JSON object of the format, with the [chip] check when it ran. When the fragment would pass 6000 characters the report descriptors shrink first (512 bytes each by
     * the format, then 256, 128, none) and then the interface list goes down from the format's 16.
     */
    fun payload(d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null): JSONObject {
        for (desc in listOf(UnknownProbe.MAX_DESCRIPTOR_BYTES, 256, 128, 0)) {
            val o = json(d, env, IFACES_MAX, chip, desc)
            if (fragment(o).length <= FRAGMENT_MAX) return o
        }
        var limit = IFACES_MAX
        while (true) {
            val o = json(d, env, limit, chip, 0)
            if (fragment(o).length <= FRAGMENT_MAX || limit <= 1) return o
            limit--
        }
    }

    /** Raw deflate (no zlib header, no checksum), the best compression: what the page's `deflate-raw` inflates. */
    private fun deflateRaw(bytes: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(bytes)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(1024)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun fragment(o: JSONObject): String =
        "#v=2&d=" + Base64.encodeToString(deflateRaw(o.toString().toByteArray(Charsets.UTF_8)), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    /** The address SEND REPORT opens: [base] (the page of this build's language) and the fragment. */
    fun link(base: String, d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null): String = base + fragment(payload(d, env, chip))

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

    /** The plain-text form (COPY), in the order of the page's issue body. */
    fun text(d: UnknownDac, env: Env, chip: UnknownProbe.Outcome? = null): String = buildString {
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
        appendLine("Interfaces:")
        for (i in d.interfaces) {
            val eps = i.endpoints.joinToString("") { e -> ", ${typeWord(e.type)} ${if (e.inbound) "in" else "out"} 0x%02X ${e.maxPacket}".format(e.address) }
            appendLine("IF ${i.id} alt ${i.alt}: class ${i.cls}/${i.sub}/${i.pro}$eps")
        }
        chip?.hids?.forEach { appendLine("HID report descriptor IF ${it.id}: ${hex(it.descriptor.copyOf(minOf(it.descriptor.size, UnknownProbe.MAX_DESCRIPTOR_BYTES)))}") }
    }.trimEnd()
}
