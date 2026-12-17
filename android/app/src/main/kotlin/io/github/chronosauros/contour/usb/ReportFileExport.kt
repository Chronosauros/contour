package io.github.chronosauros.contour.usb

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.session.TesterReport.Delivery
import java.io.File
import java.util.UUID

/** Separate paths prevent an earlier URI grant from exposing the next report for the same USB ID. */
internal object ReportFileExport {
    fun open(context: Context, delivery: Delivery.File, newTask: Boolean): ReportLink.Opened = runCatching {
        val root = File(context.cacheDir, "reports")
        root.listFiles()?.forEach { it.deleteRecursively() }
        val dir = File(root, UUID.randomUUID().toString())
        check(dir.mkdirs())
        val file = File(dir, delivery.fileName)
        file.writeText(delivery.sanitizedJson)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".reportprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        fun launch(intent: Intent) {
            if (newTask) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        // Leave the picker page behind the chooser. The browser never receives a URI grant.
        runCatching { launch(Intent(Intent.ACTION_VIEW, Uri.parse(delivery.uploadUrl))) }
        launch(Intent.createChooser(send, context.getString(R.string.report_send)))
        ReportLink.Opened.FILE
    }.getOrDefault(ReportLink.Opened.NONE)
}
