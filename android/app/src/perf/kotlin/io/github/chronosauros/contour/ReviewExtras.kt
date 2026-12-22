package io.github.chronosauros.contour

import android.content.Intent
import io.github.chronosauros.contour.usb.UsbLog
import kotlinx.coroutines.delay
import io.github.chronosauros.contour.model.Page
import io.github.chronosauros.contour.ui.sheets.Sheet
import io.github.chronosauros.contour.ui.tune.Param
import io.github.chronosauros.contour.usb.UnknownDacSimulation

internal fun MainActivity.runReviewChecks(i: Intent) {
    if (!reviewBuild) return
    i.getStringExtra("probe")?.takeIf { it.isNotBlank() }?.let(device.actions::probe)
    val seconds = i.getStringExtra("quiettest")?.toIntOrNull()?.coerceIn(1, 60) ?: return
    val level = i.getStringExtra("quietlevel")?.toFloatOrNull()?.takeIf { it.isFinite() }?.coerceAtMost(-80f)
    val session = device
    val epoch = session.connectionEpoch
    if (session.busy || session.abBypassed || epoch < 0) return
    session.actions.run {
        val done = session.app.usb?.quietWrite(level) {
            if (epoch != session.connectionEpoch) return@quietWrite false
            delay(seconds * 1000L)
            true
        }
        UsbLog.line(if (done == true) "quiet test: noise ran $seconds s, nothing written" else "quiet test: refused")
    }
}

internal fun MainActivity.applyReviewExtras(i: Intent?, first: Boolean) {
    if (i == null || !reviewBuild || model.loadError) return
    // before "simulate": whether a DAC may write, and what its screens say, depends on the channel
    applyChannelExtra(i)
    // `--es emulate 320x1.3`: a narrow / zoomed phone (width in dp, font scale); `--es emulate off` = the real screen
    i.getStringExtra("emulate")?.let { e ->
        val parts = e.split("x")
        emulate = parts.getOrNull(0)?.toFloatOrNull()?.let { w -> w to (parts.getOrNull(1)?.toFloatOrNull() ?: 1f) }
    }
    when (i.getStringExtra("theme")) {
        "light" -> forcedDark = false
        "dark" -> forcedDark = true
    }
    // before "dac" and "screen": the DAC pages exist only while a DAC (the simulated one included) is connected
    i.getStringExtra("simulate")?.let { value ->
        // a comma list (`micro,keyx`) combines a simulated DAC with a simulated unknown device; keyx, plain and unknown-real are unknown devices (no DAC link), every other name is a simulated DAC or `off`
        val names = value.split(',').map { it.trim() }
        // Existing additions are shown on the TEST page and excluded from the NEW DAC list.
        val simulatedUnknown = names.firstNotNullOfOrNull { UnknownDacSimulation.open(it) ?: io.github.chronosauros.contour.usb.DacSimulation.unknown(it) }
        val unknown = simulatedUnknown ?: if ("off" !in names && "unknown-real" !in names) emptyList() else null
        val real = names.any { UnknownDacSimulation.realAsUnknown(it) }
        // `unknown-real` turns the device records off (perf builds only: the release and beta stub does nothing); turning it off brings them back and drops what was added meanwhile
        val wasReal = io.github.chronosauros.contour.core.AddedDacs.recordsIgnored
        UnknownDacSimulation.applyRealHardware(real)
        if (real && !wasReal) app.container.replaceAdded(io.github.chronosauros.contour.core.AddedDacs.list())
        if (wasReal && !real && !device.isSimulated && loadAddedDacs(applicationContext)) {
            io.github.chronosauros.contour.usb.TestWatch.prune(applicationContext, io.github.chronosauros.contour.core.AddedDacs.list())
        }
        unknownDacs?.simulate(unknown)
        unknownDacs?.treatRealAsUnknown(real)
    }
    // `--es testcard kept|lost|both`: the card of the Library for an added DAC after the unplug test (EQ STAYED / EQ LOST AFTER UNPLUGGING)
    i.getStringExtra("testcard")?.let { v ->
        val base = UnknownDacSimulation.open("keyx")?.firstOrNull()
        if (base != null) {
            val payload = io.github.chronosauros.contour.usb.DeviceReport.payloadJson(base, io.github.chronosauros.contour.usb.DeviceReport.Env.current(), null, io.github.chronosauros.contour.core.native.UnknownTest.Outcome(io.github.chronosauros.contour.core.native.UnknownTest.Status.PASSED, true, true, null, false))
            fun demo(name: String, pid: Int, kept: Boolean) = io.github.chronosauros.contour.usb.TestWatch.simulateCard(applicationContext,
                io.github.chronosauros.contour.core.AddedDac(io.github.chronosauros.contour.core.AddedDac.Kind.WALKPLAY_ECHO, 0x3302, pid, name, 8), payload, kept)
            if (v == "kept" || v == "both") demo("KEYX KEPT DEMO", 0x4341, true)
            if (v == "lost" || v == "both") demo("KEYX LOST DEMO", 0x4342, false)
        }
    }
    // `--es undertest 3302:43E8` (perf channel only): the supported DAC with these USB ids (hex vid:pid) counts as under test until the process ends: record at its read, the sheet after a verified send, the verdict after a real replug
    i.getStringExtra("undertest")?.let { v ->
        val ids = v.split(':').mapNotNull { it.trim().toIntOrNull(16) }
        if (ids.size == 2) io.github.chronosauros.contour.usb.TestWatch.armReview(ids[0], ids[1])
    }
    // `--es testsheet unplug|kept|lost|kept-tone`: the sheet after a verified send on a DAC under test (UNPLUG THE DAC AND PLUG IT BACK IN) or after the verdict (EQ STAYED / LOST AFTER UNPLUGGING, REPORT), no DAC needed
    i.getStringExtra("testsheet")?.let { v ->
        val base = UnknownDacSimulation.open("keyx")?.firstOrNull()
        if (base != null && v in listOf("unplug", "kept", "lost", "kept-tone")) {
            val payload = io.github.chronosauros.contour.usb.DeviceReport.payloadJson(base, io.github.chronosauros.contour.usb.DeviceReport.Env.current(), null, io.github.chronosauros.contour.core.native.UnknownTest.Outcome(io.github.chronosauros.contour.core.native.UnknownTest.Status.PASSED, true, true, null, false))
            io.github.chronosauros.contour.usb.TestWatch.simulateGuide(applicationContext,
                io.github.chronosauros.contour.core.AddedDac(io.github.chronosauros.contour.core.AddedDac.Kind.WALKPLAY_ECHO, 0x3302, 0x4343, "KEYX SHEET DEMO", 8), payload, when (v) { "kept", "kept-tone" -> true; "lost" -> false; else -> null }, tone = v == "kept-tone")
        }
    }
    // `--es reportpage none|page` (perf channel only): a REPORT treats the page as not opened, so the link goes to the share menu (1.9.6), or back to the browser
    i.getStringExtra("reportpage")?.let { v -> io.github.chronosauros.contour.usb.ReportLink.reviewNoPage = v == "none" }
    // before "screen": the DAC page exists only while the preview (or a DAC with settings) is there
    when (i.getStringExtra("dac")) {
        "tinya" -> device.settings.preview = "snowsky-tiny-a"
        "melody" -> device.settings.preview = "snowsky-melody"
        "ka15" -> device.settings.preview = "fiio-ka15"
        "off" -> device.settings.preview = null
    }
    val page = when (i.getStringExtra("page") ?: i.getStringExtra("screen")) {
        "tune" -> Page.TUNE
        "library" -> Page.LIBRARY
        "dac" -> Page.DAC
        else -> null
    }
    val sheet = when (i.getStringExtra("sheet")) {
        "edit" -> model.currentId?.let { Sheet.Edit(it) }
        "new" -> Sheet.New
        "value" -> Sheet.Value(Param.FREQ)
        "band" -> Sheet.BandActions(model.selectedBand)
        else -> null
    }
    val sheetPage = when (sheet) {
        is Sheet.Value, is Sheet.BandActions -> Page.TUNE
        Sheet.New -> Page.LIBRARY
        else -> null
    }
    (page ?: sheetPage)?.let { if (first) initialPage = it else model.pageRequest = it }
    if (sheet != null) sheetRequest = sheet
}

internal fun reviewHostBusy() = io.github.chronosauros.contour.lab.LabActivity.active
