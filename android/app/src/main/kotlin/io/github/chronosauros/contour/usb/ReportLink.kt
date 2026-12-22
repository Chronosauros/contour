package io.github.chronosauros.contour.usb

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import io.github.chronosauros.contour.core.BuildChannel
import io.github.chronosauros.contour.core.Proven
import io.github.chronosauros.contour.MainActivity
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.session.TesterReport.Delivery

/**
 * Opens a report link: the browser takes the page; when nothing takes it (no browser, a link the browser refuses), the same link goes to the system share menu,
 * which has Copy too, so a REPORT never ends with nothing (audit point 3 of the reporting review, 09.12.2026; the owner's pick for 1.9.6 "Otwórz menu Udostępnij").
 * Every REPORT and SEND REPORT goes through here: the sheet after the unplug check and the TEST DAC page ([TestWatch.open]), REPORT THIS DAC and ADD TO CONTOUR.
 * A file needs the activity that owns the document picker. For links a non-activity [Context] starts a new task (up to 1.9.6-test2 the application context without it made Android refuse the page, GitHub #12).
 */
object ReportLink {
    enum class Opened { PAGE, SHARED, FILE, NONE }

    fun open(context: Context, delivery: Delivery): Opened = when (delivery) {
        is Delivery.Url -> open(context, delivery.url)
        is Delivery.File -> (context.activity() as? MainActivity)?.reportFiles?.open(delivery) ?: Opened.NONE
    }

    /** Review hook only (`--es reportpage none`, perf builds): the page is treated as not opened, so the share menu shows. */
    @Volatile var reviewNoPage = false

    fun open(context: Context, url: String): Opened {
        val newTask = context.activity() == null
        val page = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        val skipPage = reviewNoPage && Proven.channel == BuildChannel.PERF
        if (!skipPage && runCatching { context.startActivity(page) }.isSuccess) return Opened.PAGE
        val send = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, url) }
        val menu = Intent.createChooser(send, null).apply { if (newTask) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return if (runCatching { context.startActivity(menu) }.isSuccess) Opened.SHARED else Opened.NONE
    }

    /** The message after a REPORT: none when the page opened, [R.string.report_link_shared] when the link went to the share menu, [none] when nothing opened. */
    fun message(opened: Opened, none: Int): Int? = when (opened) {
        Opened.PAGE, Opened.FILE -> null
        Opened.SHARED -> R.string.report_link_shared
        Opened.NONE -> none
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }
}
