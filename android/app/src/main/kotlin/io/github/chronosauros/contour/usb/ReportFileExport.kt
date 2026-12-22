package io.github.chronosauros.contour.usb

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import io.github.chronosauros.contour.DocumentWriter
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.session.TesterReport.Delivery
import io.github.chronosauros.contour.showFileResult
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class ReportFileExport(
    private val activity: ComponentActivity,
    private val persistenceScope: CoroutineScope,
) {
    private val export by lazy { ReportSave(File(activity.cacheDir, "reports")) }
    var pageChoice by mutableStateOf<PageChoice?>(null)
        private set

    inner class PageChoice(private val url: String) {
        fun answer(open: Boolean) {
            if (pageChoice !== this) return
            pageChoice = null
            if (open && !activity.isFinishing && !activity.isDestroyed) openPage(url)
        }
    }

    private val picker = activity.registerForActivityResult(ActivityResultContracts.CreateDocument(ReportSave.MIME)) { uri ->
        val app = activity.applicationContext
        val document = uri?.let { DocumentWriter(app.contentResolver, it) }
        persistenceScope.launch { export.finish(document, app::showFileResult, ::openPage) }
    }
    private val chooser = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // ACTION_SEND supplies no reliable success result. Leave the report available for retry.
        export.shared { pageChoice = PageChoice(it) }
    }

    fun save(out: Bundle) = export.save(out::putString)

    fun restore(state: Bundle?) {
        if (state != null) export.restore(state::getString)
    }

    fun open(delivery: Delivery.File): ReportLink.Opened {
        pageChoice = null
        activity.lifecycleScope.launch {
            if (!export.start(delivery, ::create, ::share)) activity.showFileResult(false)
        }
        return ReportLink.Opened.FILE
    }

    private fun create(name: String): Boolean = try {
        picker.launch(name)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".reportprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = ReportSave.MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        chooser.launch(Intent.createChooser(send, activity.getString(R.string.report_send)))
    }

    private fun openPage(url: String) {
        // Only the upload URL goes to the browser. The tester selects the saved document there.
        val context = if (activity.isDestroyed || activity.isFinishing) activity.applicationContext else activity
        val message = ReportLink.message(ReportLink.open(context, url), R.string.test_card_not_opened)
        if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
}
