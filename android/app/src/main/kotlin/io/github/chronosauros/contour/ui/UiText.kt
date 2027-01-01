package io.github.chronosauros.contour.ui

import android.content.Context
import io.github.chronosauros.contour.session.FailureCode
import io.github.chronosauros.contour.session.SessionFailure
import io.github.chronosauros.contour.session.BusyKind
import io.github.chronosauros.contour.device.NotConfirmedKind
import io.github.chronosauros.contour.device.VerificationResult
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import io.github.chronosauros.contour.R

/**
 * A text the person reads, kept apart from the words themselves until it is drawn: code that is not a composable (the model, the sender, the importer, the USB controller) says WHAT to show
 * and the UI turns it into a string with the resources of the build ([asString], [resolve]). That is what lets a build give the same screens other words (res/values in src/cn) and what keeps
 * the logic from ever comparing a text that may be translated: the code compares kinds and flags, never a [UiText] or its string.
 *
 * - [Plain]: a text as it is (a profile name, a device name, a DAC's own words).
 * - [Res] / [Plural]: a string or plurals resource with arguments. An argument that is itself a [UiText] is resolved first.
 * - [Core]: a message of :core (English); [CoreText] turns it into a resource where the build asks for it (`translate_core_text`), otherwise it is shown as it is.
 * - [Joined]: several texts with the list separator of the build.
 */
sealed interface UiText {
    fun resolve(context: Context): String

    data class Plain(val text: String) : UiText {
        override fun resolve(context: Context): String = text
    }

    data class Res(@StringRes val id: Int, val args: List<Any> = emptyList()) : UiText {
        override fun resolve(context: Context): String = context.getString(id, *resolveArgs(context, args))
    }

    data class Plural(@PluralsRes val id: Int, val count: Int, val args: List<Any> = emptyList()) : UiText {
        override fun resolve(context: Context): String = context.resources.getQuantityString(id, count, *resolveArgs(context, args))
    }

    data class Core(val raw: String) : UiText {
        override fun resolve(context: Context): String = CoreText.translate(context, raw)
    }

    data class Joined(val parts: List<UiText>) : UiText {
        override fun resolve(context: Context): String = parts.joinToString(context.getString(R.string.list_separator)) { it.resolve(context) }
    }

    companion object {
        fun res(@StringRes id: Int, vararg args: Any): UiText = Res(id, args.toList())
        fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): UiText = Plural(id, count, args.toList())
        fun core(raw: String): UiText = Core(raw)
        fun plain(text: String): UiText = Plain(text)
    }
}

private fun resolveArgs(context: Context, args: List<Any>): Array<Any> = Array(args.size) { i -> (args[i] as? UiText)?.resolve(context) ?: args[i] }

/** The text for the screen it is drawn on. */
@Composable
fun UiText.asString(): String = resolve(LocalContext.current)

/** [UiText.Core] of every message of :core, joined by the build's list separator. */
fun coreTexts(raw: List<String>): UiText = UiText.Joined(raw.map { UiText.Core(it) })

fun FailureCode.text(): UiText.Res = UiText.Res(when (this) {
    FailureCode.EPOCH_MISMATCH, FailureCode.UNIT_MISMATCH, FailureCode.LINK_CLOSED -> R.string.failure_gone
    FailureCode.SLOT_MISMATCH -> R.string.failure_slot
    FailureCode.FINGERPRINT_MISMATCH, FailureCode.MISMATCH -> R.string.failure_mismatch
    FailureCode.SLOT_NOT_USER -> R.string.hold_choose_slot
    FailureCode.READ_ONLY_TRANSPORT, FailureCode.SETTING_NOT_WRITABLE -> R.string.dac_read_only
    FailureCode.RAM_AB_NOT_PROVEN, FailureCode.PERSISTENT_FRAME_IN_TEMP_RAM -> R.string.ab_blocked
    FailureCode.TIMEOUT -> R.string.failure_no_answer
    FailureCode.FIRMWARE_WITHOUT_EQ -> R.string.failure_old_firmware
    FailureCode.AMBIGUOUS, FailureCode.NOT_CONFIRMED, FailureCode.UNVERIFIABLE_PLATFORM -> R.string.reason_dac_state_unknown
    FailureCode.PERMISSION_REQUIRED -> R.string.reason_no_permission
    FailureCode.INVALID_PROFILE -> R.string.core_label_invalid_eq_edit_band
    FailureCode.TOKEN_USED, FailureCode.CANCELLED, FailureCode.PLATFORM_BLOCKED,
    FailureCode.FRAME_FORBIDDEN, FailureCode.IO -> R.string.failure_generic
})

fun SessionFailure.text(dacName: String? = null): UiText {
    val detail = when {
        code == FailureCode.INVALID_PROFILE && operation == BusyKind.SEND ->
            issues.firstNotNullOfOrNull(CoreText::sendRefusal) ?: code.text()
        code == FailureCode.SLOT_MISMATCH && actualSlot != null && expectedSlot != null ->
            UiText.res(R.string.failure_slot_numbers, requireNotNull(actualSlot), requireNotNull(expectedSlot))
        code == FailureCode.RAM_AB_NOT_PROVEN && !dacName.isNullOrBlank() -> UiText.res(R.string.ab_unavailable, dacName)
        else -> code.text()
    }
    return when (operation) {
        BusyKind.READ -> UiText.res(R.string.error_read_failed, detail)
        BusyKind.SELECT -> UiText.res(R.string.error_switch_failed, detail)
        BusyKind.RENAME -> UiText.res(R.string.error_rename_failed, detail)
        else -> detail
    }
}

fun VerificationResult.text(): UiText.Res = when (this) {
    is VerificationResult.Verified -> UiText.Res(R.string.tune_on_dac_marker)
    is VerificationResult.Mismatch -> FailureCode.MISMATCH.text()
    is VerificationResult.NotConfirmed -> when (kind) {
        NotConfirmedKind.TIMEOUT -> UiText.Res(R.string.reason_not_confirmed_timeout, listOf(waitedSeconds ?: 1))
        NotConfirmedKind.PERMISSION -> UiText.Res(R.string.reason_not_confirmed_permission, listOf(waitedSeconds ?: 1))
        NotConfirmedKind.SILENT -> UiText.Res(R.string.reason_not_confirmed_silent)
        NotConfirmedKind.UNKNOWN -> FailureCode.NOT_CONFIRMED.text()
    }
    VerificationResult.UnverifiedTempRam -> UiText.Res(R.string.reason_dac_state_unknown)
}
