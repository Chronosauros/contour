package io.github.chronosauros.contour.ui.library

import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.withFrameMillis
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.ui.UiText
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.model.AppModel
import io.github.chronosauros.contour.model.canRevertToSent
import io.github.chronosauros.contour.model.moveActive
import io.github.chronosauros.contour.model.savedBands
import io.github.chronosauros.contour.model.savedProfile
import io.github.chronosauros.contour.model.Sender
import io.github.chronosauros.contour.ui.rememberOptionWidth
import io.github.chronosauros.contour.ui.simplifiedNote
import io.github.chronosauros.contour.ui.Lift
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.kit.LocalHaptics
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.rememberLiftAnyHeight
import io.github.chronosauros.contour.model.AppSession
import io.github.chronosauros.contour.usb.UnknownDac
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What the Library asks of the app shell (sheets, snackbar, service screen). */
interface LibraryActions {
    fun edit(id: String)
    fun newProfile()
    fun syncAll()
    fun archive(p: Profile)
    fun restore(p: Profile)
    /** RESTORE: the profile's EQ (the working copy) back to its SAVED version, from any row. True when it changed something (UNDO is offered). */
    fun restoreSent(p: Profile): Boolean
    /** SAVE: the profile's EQ as it is now becomes its SAVED version. True when it changed something (UNDO is offered). */
    fun overwriteSent(p: Profile): Boolean
    fun delete(p: Profile)
    fun service()
    fun licences()
    /** BACKUP: the whole library to one file, through the system save dialog. */
    fun backup()
    /** REPORT THIS DAC: the sheet for a USB audio device Contour does not support (the NEW DAC pill and card). */
    fun report(dac: UnknownDac)
    /** A short message at the bottom of the screen (the snackbar), e.g. a REPORT whose page did not open. */
    fun notice(text: UiText)
}
internal const val NEW_SLOT_ID = "library-new-slot"
/** The index of SOFTER VOCALS among the first-run profiles ([io.github.chronosauros.contour.model.ProfileNames.seeds]) and the name it had before 1.6.1: the profile that hints the swipe. */
private const val SEED_SOFTER_VOCALS = 1

/**
 * Library: choosing and managing profiles only - it never sends anything to the DAC.
 * Variant D (owner 16.11.2026, `_Projects/contour-refs/library-redesign-2026-11-16/`): LIBRARY and the connect chip on top, under them while a DAC is
 * connected its name and the profile on it; the active profiles as one block of 64 dp rows with hairlines across the full width (the current one a step
 * lighter, ON DAC an accent line under the name, an accent dot after the name for unsaved changes), the empty slot as the last row of the block, the
 * collapsible archive and the bottom: REORDER PROFILES (a grey button, as the empty slot has), the two settings as rows of the DAC pages' kind, and ABOUT.
 * Tap = current + Tune, long-press = edit sheet, swipe left = ARCHIVE / DELETE (UNARCHIVE / DELETE in the archive), swipe right = SAVE / RESTORE the
 * SAVED version (active rows only), the empty slot = new profile (swipe left: SAVE ALL). A row draws its SAVED version, whatever the EQ screen's
 * working copy holds.
 */
@Composable
fun LibraryScreen(
    model: AppModel,
    device: AppSession,
    sender: Sender,
    actions: LibraryActions,
    archiveOpen: Boolean,
    onArchiveOpen: (Boolean) -> Unit,
    top: Dp,
    bottom: Dp,
    visible: Boolean = true,
    /** REORDER PROFILES is on (the shell keeps it: the page bar is DONE meanwhile and the pager stands still). */
    reorder: Boolean = false,
    onReorder: (Boolean) -> Unit = {},
    /** The USB audio devices Contour does not support that are attached ([io.github.chronosauros.contour.usb.UnknownDacs]). */
    unknown: List<UnknownDac> = emptyList(),
    /** Review hook (`simulate unknown-real`): the pill shows the unknown device whatever the DAC link is. */
    unknownAlways: Boolean = false,
) {
    val c = pal
    val listState = rememberLazyListState()
    var strip by remember { mutableStateOf<OpenStrip?>(null) }

    fun press(profile: Profile?, event: RowPress) {
        when (event) {
            RowPress.CHOOSE -> sender.leaveAb { model.choose(requireNotNull(profile).id) }
            RowPress.EDIT -> actions.edit(requireNotNull(profile).id)
            RowPress.CREATE -> { strip = null; actions.newProfile() }
            RowPress.CLOSE -> strip = strip.change(profile?.id ?: NEW_SLOT_ID, StripSide.NONE)
            RowPress.IGNORE -> Unit
        }
    }

    // The shipped SOFTER VOCALS profile (including its legacy name) hints the swipe until the first swipe, remembered
    // for good (app data survives updates), so the hint never returns, whatever happens to that profile.
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("ui", android.content.Context.MODE_PRIVATE) }
    var swiped by remember { mutableStateOf(prefs.getBoolean("swipeHintDone", false)) }
    var nudge by remember { mutableIntStateOf(0) }
    // the one width of an option of every well of the bottom (the OFF | ON well and the HAPTIC FEEDBACK menu are both two of them)
    val optionW = rememberOptionWidth()
    val hintId = if (swiped) null else model.active.firstOrNull { it.name == model.names.seeds[SEED_SOFTER_VOCALS] || model.legacyHint(it) }?.id
    // not while the cards are apart in REORDER (the hop and the strip behind it belong to the glued block; review 18.11.2026)
    val reorderNow = rememberUpdatedState(reorder)
    LaunchedEffect(visible, hintId) {
        if (!visible || hintId == null) return@LaunchedEffect
        delay(900)
        repeat(3) {
            if (strip == null && !reorderNow.value && !listState.isScrollInProgress) nudge++
            delay(6000)
        }
    }
    val markSwiped = {
        if (!swiped) {
            swiped = true
            prefs.edit().putBoolean("swipeHintDone", true).apply()
        }
    }
    // bounds in window coordinates, as plain values (no LayoutCoordinates kept across item reuse)
    val rowCoords = remember { HashMap<String, Rect>() }
    var rootOrigin by remember { mutableStateOf(Offset.Zero) }
    val openIdState = rememberUpdatedState(strip?.id)

    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) strip = null }

    val active = model.active
    val archived = model.archived
    val onDac = sender.savedOnDacIds
    val archBg = lerp(c.bg, c.surface, 0.7f)

    // REORDER PROFILES: the block comes apart into cards; a card held 150 ms follows the finger ([Reorder])
    val haptics = LocalHaptics.current
    val density = LocalDensity.current
    val view = LocalView.current
    val reorderCtl = remember(model) {
        Reorder { id, neighbour, after ->
            val at = model.active.filterNot { it.id == id }.indexOfFirst { it.id == neighbour }
            if (at >= 0) model.moveActive(id, if (after) at + 1 else at)
        }
    }
    // a card dropped just before the app went to the background (or the library left the screen) is saved in its new place now, not when frames come back
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { reorderCtl.landNow() }
    DisposableEffect(reorderCtl) { onDispose { reorderCtl.landNow() } }
    reorderCtl.density = density.density
    reorderCtl.haptics = haptics
    if (!reorderCtl.busy) reorderCtl.ids = active.map { it.id }
    var rootBottom by remember { mutableStateOf(0f) }
    val topPx = with(density) { top.toPx() }
    val bottomPx = with(density) { bottom.toPx() }
    LaunchedEffect(reorder) {
        if (reorder) {
            strip = null
            reorderCtl.calm = android.provider.Settings.Global.getFloat(view.context.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            // the one haptic of entering is the REORDER PROFILES button's own; leaving: DONE and back each play theirs (the shell)
            reorderCtl.enter()
            launch { listState.animateScrollToItem(0) }
        } else {
            reorderCtl.leave()
        }
        while (reorderCtl.running) {
            withFrameMillis { t -> reorderCtl.tick(t, { listState.dispatchRawDelta(it) }, rootOrigin.y + topPx, rootBottom - bottomPx) }
        }
    }
    val blockGlue by animateFloatAsState(if (reorder) 0f else 1f, tween(280, easing = Reorder.SEPARATE), label = "block")
    val slotOpen by animateFloatAsState(if (reorder) 0f else 1f, tween(220, easing = Reorder.SEPARATE), label = "slot")

    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { rootOrigin = it.positionInWindow(); rootBottom = rootOrigin.y + it.size.height }
            // REORDER: a card held still for 150 ms comes up and follows the finger; moving sooner leaves the touch to the list (a flick scrolls)
            .pointerInput(reorder) {
                if (!reorder) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val w = down.position + rootOrigin
                    val id = reorderCtl.cardAt({ rowCoords[it] }, w.x, w.y) ?: return@awaitEachGesture
                    val slop = viewConfiguration.touchSlop
                    val early = withTimeoutOrNull(Reorder.HOLD_MS) {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                            if (!ch.pressed || ch.isConsumed) return@withTimeoutOrNull true
                            if ((ch.position - down.position).getDistance() > slop) return@withTimeoutOrNull true
                        }
                        @Suppress("UNREACHABLE_CODE")
                        true
                    }
                    if (early != null) return@awaitEachGesture
                    val r = rowCoords[id] ?: return@awaitEachGesture
                    if (!reorderCtl.lift(id, w.x, w.y, r.left, r.width)) return@awaitEachGesture
                    var released = false
                    try {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (ch.isConsumed) break
                            released = ch.changedToUp()
                            ev.changes.forEach { it.consume() }
                            if (!ch.pressed) break
                            val p = ch.position + rootOrigin
                            reorderCtl.move(p.x, p.y)
                        }
                    } finally {
                        if (released) reorderCtl.drop() else reorderCtl.cancel()
                    }
                }
            }
            // One open row at a time: a touch anywhere outside it closes it and is used up by that.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val id = openIdState.value ?: return@awaitEachGesture
                    val row = rowCoords[id]
                    val inside = row != null && row.contains(down.position + rootOrigin)
                    if (inside) return@awaitEachGesture
                    strip = null
                    down.consume()
                    do {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        ev.changes.forEach { it.consume() }
                    } while (ev.changes.any { it.pressed })
                }
            },
    ) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(top = top, bottom = bottom + 16.dp),
        ) {
            item(key = "header") {
                LibraryHeader(model, device, onDac, actions, reorder, unknown.firstOrNull { it.likelyEq } ?: unknown.firstOrNull(), unknownAlways)
            }
            // an added (TEST) DAC that was plugged in again after its first verified send: EQ STAYED or EQ LOST AFTER UNPLUGGING; REPORT opens the report with that result, a tap or a swipe closes the card for good
            if (!reorder) io.github.chronosauros.contour.usb.TestWatch.cards.forEach { card ->
                item(key = "test-${card.vid}-${card.pid}-${card.name}") { TestCard(card, actions::notice) }
            }
            val reportCards = unknown.filter { it.likelyEq || it.passiveOnly }
            if (!reorder) reportCards.forEach { d ->
                item(key = "report-${d.key}") {
                    // a test that was interrupted left its band on the DAC: the card says so (the state of the check changes when the restore ends)
                    val owed = io.github.chronosauros.contour.usb.DacChecks.restoreOwed(d)
                    ReportCard(d, owed) { actions.report(d) }
                }
            }
            // the list's item indexes of the two blocks, from the same conditions that emit the items above them
            val blockIndex = 1 + (if (reorder) 0 else io.github.chronosauros.contour.usb.TestWatch.cards.size + reportCards.size)
            val archiveIndex = blockIndex + 2
            item(key = "block") {
                // One block: every active profile and the empty slot as its last row. The block draws the shadow; each row draws its own surface
                // and clips its own content, so a sliding row stays inside its slot.
                // In REORDER the block's own surface and shadow fade out and the rows part into cards ([RowFx]).
                // Only the rows near the screen are composed ([rememberRowWindow]); the layout knows every row's place and reports the full height.
                val blockShadow = rememberLiftAnyHeight(BLOCK, Lift.CARD)
                val window = rememberRowWindow(listState, "block", blockIndex, active.size)
                val dragged = reorderCtl.dragging
                Box(Modifier.fillMaxWidth().padding(horizontal = SIDE).testTag("library_block")) {
                RowWindow(
                    Modifier.fillMaxWidth().drawBehind { drawBlockSurface(blockShadow, c.surface, blockGlue) },
                    count = active.size,
                    apartOf = { i -> reorderCtl.fx(active[minOf(i, Reorder.STAGGER_CAP)].id).apart },
                ) {
                    // the card a finger holds stays composed wherever the list scrolls
                    val draggedAt = if (dragged == null) -1 else active.indexOfFirst { it.id == dragged }
                    for (i in composedRows(window.value, draggedAt, active.size)) {
                        val p = active[i]
                        key(p.id) {
                            val row = LibraryRowState(RowKind.ACTIVE, model.canRevertToSent(p), reorder, strip.sideFor(p.id))
                            SwipeRow(
                                modifier = Modifier.layoutId(i),
                                p = p,
                                current = p.id == model.currentId,
                                onDac = p.id in onDac,
                                onDacNote = if (p.id in onDac) simplifiedNote(sender.simplifiedOnDac(model.savedProfile(p))) else null,
                                saved = model.savedBands(p),
                                shelfForm = model.protocol.shelfForm,
                                shape = rowShape(first = i == 0, last = false),
                                hairline = i < active.lastIndex,
                                surface = if (p.id == model.currentId) c.surface2 else c.surface,
                                fx = reorderCtl.fx(p.id),
                                first = i == 0,
                                onMoveUp = if (row.canMoveUp(i)) ({ model.moveActive(p.id, i - 1) }) else null,
                                onMoveDown = if (row.canMoveDown(i, active.lastIndex)) ({ model.moveActive(p.id, i + 1) }) else null,
                                row = row,
                                onOpen = { strip = strip.change(p.id, it) },
                                onPress = { press(p, it) },
                                onButton = { actions.runButton(it, p) },
                                coords = rowCoords,
                                nudge = if (p.id == hintId) nudge else 0,
                                onSwipe = markSwiped,
                            )
                        }
                    }
                    // the empty slot folds away while the cards are apart
                    key(NEW_SLOT_ID) { Box(Modifier.layoutId(SLOT_ID).fillMaxWidth().clipToBounds().layout { m, cs ->
                        val pl = m.measure(cs)
                        layout(pl.width, (pl.height * slotOpen).roundToInt()) { pl.place(0, 0) }
                    }) {
                        SwipeRow(
                            p = null,
                            current = false,
                            onDac = false,
                            shelfForm = model.protocol.shelfForm,
                            shape = rowShape(first = active.isEmpty(), last = true),
                            hairline = false,
                            surface = c.surface,
                            row = LibraryRowState(RowKind.EMPTY, reorder = reorder, open = strip.sideFor(NEW_SLOT_ID)),
                            onOpen = { strip = strip.change(NEW_SLOT_ID, it) },
                            onPress = { press(null, it) },
                            onButton = { actions.runButton(it, null) },
                            coords = rowCoords,
                        )
                    } }
                }
                }
            }
            if (archived.isNotEmpty() && !reorder) {
                item(key = "archive-header") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .height(56.dp)
                            .clickable { onArchiveOpen(!archiveOpen) }
                            .padding(start = SIDE + 6.dp, end = SIDE + 6.dp)
                            .testTag("archive_header"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.library_archive_header), style = Type.label, color = c.textDim)
                        // the dot and the count as two words, so a right-to-left phone reads them in its own order
                        Spacer(Modifier.width(8.dp))
                        Text("·", style = Type.label, color = c.textMute)
                        Spacer(Modifier.width(6.dp))
                        Text("${archived.size}", style = Type.label, color = c.textMute)
                        Spacer(Modifier.weight(1f))
                        Icon(if (archiveOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = c.textDim)
                    }
                }
                if (archiveOpen) {
                    item(key = "archive-block") {
                        // the archive lies flat: no shadow, the block's surface at 70 % over the page
                        val window = rememberRowWindow(listState, "archive-block", archiveIndex, archived.size)
                        RowWindow(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = SIDE)
                                .background(archBg, BLOCK)
                                .testTag("archive_block"),
                            count = archived.size,
                            apartOf = null,
                        ) {
                            for (i in composedRows(window.value, -1, archived.size)) {
                                val p = archived[i]
                                key(p.id) {
                                    SwipeRow(
                                        modifier = Modifier.layoutId(i),
                                        p = p,
                                        current = false,
                                        onDac = p.id in onDac,
                                        onDacNote = if (p.id in onDac) simplifiedNote(sender.simplifiedOnDac(model.savedProfile(p))) else null,
                                        saved = model.savedBands(p),
                                        shelfForm = model.protocol.shelfForm,
                                        shape = rowShape(first = i == 0, last = i == archived.lastIndex),
                                        hairline = i < archived.lastIndex,
                                        surface = archBg,
                                        under = archBg,
                                        row = LibraryRowState(RowKind.ARCHIVED, model.canRevertToSent(p), open = strip.sideFor(p.id)),
                                        onOpen = { strip = strip.change(p.id, it) },
                                        onPress = { press(p, it) },
                                        onButton = { actions.runButton(it, p) },
                                        coords = rowCoords,
                                        onSwipe = markSwiped,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            item(key = "foot") {
                // The bottom (owner 26.11.2026): REORDER PROFILES, BACKUP, the two settings and ABOUT on the app's grid - every row 64 dp, every control 48 dp with 8 dp of air.
                // Away while the cards are apart.
                AnimatedVisibility(!reorder, enter = fadeIn(tween(220)), exit = fadeOut(tween(220))) {
                    LibraryBottom(optionW, onReorder = { strip = null; onReorder(true) }, onBackup = { strip = null; actions.backup() }, onAbout = { strip = null; actions.licences() })
                }
            }
        }
    }
}

/** Full SAVE gives feedback only if the saved copy changed. */
private fun LibraryActions.runButton(button: RowButton, profile: Profile?): Boolean {
    when (button) {
        RowButton.ARCHIVE -> archive(requireNotNull(profile))
        RowButton.UNARCHIVE -> restore(requireNotNull(profile))
        RowButton.DELETE -> delete(requireNotNull(profile))
        RowButton.SAVE -> return overwriteSent(requireNotNull(profile))
        RowButton.RESTORE -> return restoreSent(requireNotNull(profile))
        RowButton.SAVE_ALL -> syncAll()
    }
    return true
}
