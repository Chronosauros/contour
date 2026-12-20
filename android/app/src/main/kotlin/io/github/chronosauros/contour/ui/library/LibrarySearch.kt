package io.github.chronosauros.contour.ui.library

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import io.github.chronosauros.contour.R
import io.github.chronosauros.contour.core.Profile
import io.github.chronosauros.contour.core.searchProfiles
import io.github.chronosauros.contour.ui.Grid
import io.github.chronosauros.contour.ui.Type
import io.github.chronosauros.contour.ui.pal
import io.github.chronosauros.contour.ui.sink

// Header and pinned field keep their indices even when folded. Cards precede the full block only.
internal const val SEARCH_BLOCK = 2

internal class LibrarySearch(
    private val list: LazyListState,
    private val rowPx: Int,
    private val text: MutableState<String>,
    private val place: Bundle,
    private val clearFocus: () -> Unit,
) {
    val query get() = text.value
    var focused by mutableStateOf(false)
        private set
    val on get() = focused || query.isNotEmpty()
    val chosen get() = place.getBoolean("chosen")
    val headerScroll get() = if (place.getInt("item") == 0) place.getInt("scroll") else 0

    fun focus(value: Boolean, profiles: List<Profile>, fullBlock: Int) {
        if (value == focused) return
        if (value && !on) {
            place.clear()
            val index = list.firstVisibleItemIndex
            place.putInt("item", index)
            place.putInt("scroll", list.firstVisibleItemScrollOffset)
            place.putInt("block", fullBlock)
            val block = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "block" }
            if (index > 0 && block != null) {
                val first = ((rowPx - block.offset) / rowPx).coerceIn(0, profiles.size)
                place.putInt("y", block.offset + first * rowPx)
                place.putStringArrayList("ids", ArrayList(profiles.subList(first, minOf(first + 48, profiles.size)).map { it.id }))
            }
        }
        focused = value
        if (!on && !chosen && list.firstVisibleItemIndex <= 1 && list.firstVisibleItemScrollOffset == 0) {
            list.requestScrollToItem(0, headerScroll)
        }
    }

    private fun restore(profiles: List<Profile>, block: Int) {
        val ids = place.getStringArrayList("ids")
        if (ids != null) {
            for (id in ids) {
                val i = profiles.indexOfFirst { it.id == id }
                if (i >= 0) {
                    list.requestScrollToItem(block, i * rowPx - place.getInt("y"))
                    return
                }
            }
        }
        val index = place.getInt("item")
        val oldBlock = place.getInt("block")
        val target = when {
            index >= oldBlock -> block + index - oldBlock
            else -> minOf(index, block)
        }
        list.requestScrollToItem(target, if (index == 0 && on) 0 else place.getInt("scroll"))
    }

    fun change(value: String, profiles: List<Profile>, fullBlock: Int, filtering: Boolean) {
        if (value == query) return
        text.value = value
        if (searchProfiles(value, emptyList()) != null) list.requestScrollToItem(0)
        else if (filtering) restore(profiles, if (on) SEARCH_BLOCK else fullBlock)
    }

    fun choose(index: Int, resultIndex: Int, fullBlock: Int) {
        // Row y = block offset + index * pitch. Keep that y when the list order changes.
        val offset = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "block" }?.offset ?: rowPx
        place.putBoolean("chosen", true)
        text.value = ""
        blur()
        list.requestScrollToItem(fullBlock, (index - resultIndex) * rowPx - offset)
    }

    fun blur() {
        if (focused) clearFocus()
    }

    fun release() { place.remove("chosen") }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberLibrarySearch(
    list: LazyListState,
    profiles: List<Profile>,
    fullBlock: Int,
    enabled: Boolean,
    reorder: Boolean,
    closeStrip: () -> Unit,
): LibrarySearch {
    val focus = LocalFocusManager.current
    val rowPx = with(LocalDensity.current) { ROW_H.roundToPx() }
    val query = rememberSaveable { mutableStateOf("") }
    val place = rememberSaveable { Bundle() }
    val search = remember(list, rowPx, focus) { LibrarySearch(list, rowPx, query, place) { focus.clearFocus() } }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    val ime = WindowInsets.isImeVisible
    LaunchedEffect(ime) { if (!ime) search.blur() }
    LaunchedEffect(dragged, enabled, reorder) {
        if (dragged || reorder) search.release()
        if (dragged || !enabled || reorder) search.blur()
        if (reorder) query.value = ""
    }
    BackHandler(enabled && !reorder && search.on && !ime) {
        closeStrip()
        search.blur()
        search.change("", profiles, fullBlock, searchProfiles(query.value, emptyList()) != null)
    }
    val activity = LocalActivity.current
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        if (search.chosen && activity?.isChangingConfigurations != true) {
            search.release()
            list.requestScrollToItem(0)
        }
    }
    return search
}

@Composable
internal fun SearchField(
    search: LibrarySearch,
    show: Boolean,
    animate: Boolean,
    onFocus: (Boolean) -> Unit,
    onChange: (String) -> Unit,
) {
    val duration = if (animate) 220 else 0
    AnimatedVisibility(show, enter = expandVertically(tween(duration), Alignment.Top) + fadeIn(tween(if (animate) 150 else 0)),
        exit = shrinkVertically(tween(duration), Alignment.Top) + fadeOut(tween(if (animate) 150 else 0))) {
        val c = pal
        val label = stringResource(R.string.library_search_profiles)
        BasicTextField(
            value = search.query,
            onValueChange = { onChange(it.take(64)) },
            modifier = Modifier.fillMaxWidth().height(ROW_H).background(c.bg)
                .padding(start = SIDE, end = SIDE, bottom = Grid.GAP)
                .clip(BLOCK).background(c.track).sink(BLOCK)
                .onFocusChanged { onFocus(it.isFocused) }
                .semantics { contentDescription = label },
            textStyle = ROW_NAME.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Text, imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { search.blur() }),
        ) { inner ->
            Row(Modifier.fillMaxSize().padding(start = 17.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Search, null, Modifier.size(22.dp), tint = if (search.on) c.text else c.textDim)
                Box(Modifier.weight(1f).padding(horizontal = 12.dp)) { inner() }
                if (search.query.isNotEmpty()) {
                    IconButton(onClick = { onChange("") }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.library_clear_search), Modifier.size(20.dp), tint = c.textDim)
                    }
                }
            }
        }
    }
}

@Composable
internal fun NoMatchingProfiles() {
    Box(Modifier.fillMaxWidth().height(36.dp).padding(horizontal = SIDE + 6.dp), contentAlignment = Alignment.CenterStart) {
        Text(stringResource(R.string.library_no_matches), style = Type.label, color = pal.textDim, maxLines = 1)
    }
}
