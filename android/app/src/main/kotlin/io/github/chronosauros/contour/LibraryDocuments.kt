package io.github.chronosauros.contour

import android.content.ContentResolver
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.snapshotFlow
import io.github.chronosauros.contour.core.ApoText
import io.github.chronosauros.contour.session.DeviceEditorSpec
import io.github.chronosauros.contour.core.LibraryFile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.libraryBackupSnapshot
import io.github.chronosauros.contour.model.restoreLibrary
import io.github.chronosauros.contour.model.ImportFile
import io.github.chronosauros.contour.model.Notice
import io.github.chronosauros.contour.ui.kit.latinDigitLocales
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Register all document contracts before the permission contract on every recreation. */
internal class LibraryDocuments(
    private val activity: ComponentActivity,
    private val persistenceScope: CoroutineScope,
    private val current: () -> AppModel,
) {
    private val model get() = current()
    private companion object {
        private const val KEY_SAVE_ID = "saveTxt.profileId"
        private const val KEY_SAVE_TARGET = "saveTxt.target"
    }

    fun restore(state: Bundle?) {
        pendingSaveId = state?.getString(KEY_SAVE_ID)
        pendingSaveTarget = state?.getBundle(KEY_SAVE_TARGET)?.let(::restoreTarget)
    }

    fun save(out: Bundle) {
        pendingSaveId?.let { out.putString(KEY_SAVE_ID, it) }
        pendingSaveTarget?.let { out.putBundle(KEY_SAVE_TARGET, saveTarget(it)) }
    }

    private var pendingSaveId: String? = null
    private var pendingSaveTarget: DeviceEditorSpec? = null
    private val saveTxt = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> finishSaveTxt(uri) }

    fun startSaveTxt(profileId: String, fileName: String) {
        pendingSaveId = profileId
        pendingSaveTarget = model.protocol
        saveTxt.launch(fileName)
    }

    private fun saveTarget(target: DeviceEditorSpec) = Bundle().apply {
        putString("record", target.recordId)
        putString("route", target.routeId)
    }

    private fun restoreTarget(state: Bundle): DeviceEditorSpec? {
        val id = state.getString("record") ?: return null
        val route = state.getString("route") ?: if (state.getBoolean("ds3Uac1")) "usb-hid-uac1" else "usb-hid"
        return model.editors.find(id, route)
    }

    private fun finishSaveTxt(uri: Uri?) {
        val id = pendingSaveId
        val capturedTarget = pendingSaveTarget
        pendingSaveId = null
        pendingSaveTarget = null
        if (uri == null) return
        val resolver = activity.contentResolver
        val app = activity.applicationContext
        persistenceScope.launch {
            snapshotFlow { model.loading }.first { !it }
            val text = id?.let(model::byId)?.let {
                runCatching { ApoText.fileText(it, capturedTarget ?: model.protocol) }.getOrNull()
            }
            var opened = false
            val ok = text != null && withContext(Dispatchers.IO) {
                runCatching {
                    val out = resolver.openOutputStream(uri, "wt")!!
                    opened = true // "wt" has truncated the document: a half-written file must not stay
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
            }
            if (!ok) withContext(Dispatchers.IO) { if (opened || isEmptyDocument(resolver, uri)) runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
            Toast.makeText(app, app.getString(if (ok) R.string.save_txt_saved else R.string.save_txt_failed), Toast.LENGTH_SHORT).show()
        }
    }
    private val backupFile = activity.registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> finishBackup(uri) }
    private val restoreFile = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> finishRestore(uri) }

    fun startBackup() {
        if (model.loading || model.loadError) return
        backupFile.launch("contour-library-${LocalDate.now()}.json")
    }

    private fun finishBackup(uri: Uri?) {
        if (uri == null) return
        val resolver = activity.contentResolver
        val app = activity.applicationContext
        persistenceScope.launch {
            snapshotFlow { model.loading }.first { !it }
            val exportedAt = System.currentTimeMillis()
            val entries = model.libraryBackupSnapshot()
            val error = withContext(Dispatchers.IO) {
                var opened = false
                val error = runCatching {
                    if (entries == null) return@runCatching R.string.backup_failed
                    val bytes = LibraryFile.encodeBackup(entries, BuildConfig.VERSION_NAME, exportedAt)
                        ?: return@runCatching R.string.backup_too_big
                    val out = resolver.openOutputStream(uri, "wt")!!
                    opened = true // "wt" has truncated the document: a half-written file must not stay
                    out.use { it.write(bytes) }
                    null
                }.getOrElse { R.string.backup_failed }
                if (error != null && (opened || isEmptyDocument(resolver, uri))) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                error
            }
            val words = textContext(app)
            val n = entries?.size ?: 0
            val message = if (error == null) words.resources.getQuantityString(R.plurals.backup_saved, n, n) else words.getString(error)
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun isEmptyDocument(resolver: ContentResolver, uri: Uri): Boolean =
        runCatching { resolver.openInputStream(uri)?.use { it.read() == -1 } ?: false }.getOrDefault(false)

    fun startRestore() {
        if (model.loading || model.loadError) return
        restoreFile.launch(arrayOf("application/json", "application/octet-stream", "text/plain", "*/*"))
    }

    private fun finishRestore(uri: Uri?) {
        if (uri == null) return
        val resolver = activity.contentResolver
        persistenceScope.launch {
            val (library, error) = withContext(Dispatchers.IO) { ImportFile.libraryFromUri(resolver, uri) }
            snapshotFlow { model.loading }.first { !it }
            if (model.loadError) return@launch
            if (library != null) model.restoreLibrary(library) else model.notice = Notice(error ?: ImportFile.UNREADABLE, long = true)
        }
    }

    private fun textContext(app: Context): Context =
        latinDigitLocales(app.resources.configuration)?.let { app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocales(it) }) } ?: app
}
