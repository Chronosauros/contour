package io.github.chronosauros.contour.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Opens [url] in the browser. No INTERNET permission here: the browser fetches the page; no browser installed = nothing happens. */
internal fun openLink(context: Context, url: String) {
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
}

/** The source marker on a soundblooms.com link: the same for every user, nothing about the user, the phone or the DAC (owner's plan 14.12.2026, stage 0). */
internal const val SOUNDBLOOMS_REF = "contour-app"

/**
 * Opens [url], a soundblooms.com page, in the browser with the app as its source: `ref=`[SOUNDBLOOMS_REF] in the address, and the app's package as the referrer
 * the browser reports (android-app://<package>; Vercel Web Analytics on soundblooms.com counts that as the visit's source, the query it drops - Chrome and Brave
 * checked 15.12.2026). Both are the same for everyone who taps; PRIVACY.md says so.
 */
internal fun openSoundblooms(context: Context, url: String) {
    val page = Uri.parse(url).buildUpon().appendQueryParameter("ref", SOUNDBLOOMS_REF).build()
    val intent = Intent(Intent.ACTION_VIEW, page).putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://${context.packageName}"))
    runCatching { context.startActivity(intent) }
}

/**
 * A web link in the app's text-action style (the accent colour, [Type.segment]) on a full-width row at least 48 dp tall, left-aligned with the English text around
 * it: the privacy policy and soundblooms.com under the About text. The tap opens [url] in the browser through [open] ([openSoundblooms] for soundblooms.com).
 */
@Composable
internal fun LinkRow(text: String, url: String, modifier: Modifier = Modifier, open: (Context, String) -> Unit = ::openLink) {
    val context = LocalContext.current
    Box(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open(context, url) },
        contentAlignment = AbsoluteAlignment.CenterLeft,
    ) { Text(text, style = Type.segment, color = pal.accent) }
}
