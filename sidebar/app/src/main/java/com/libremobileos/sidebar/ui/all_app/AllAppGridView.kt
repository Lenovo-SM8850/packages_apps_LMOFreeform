package com.libremobileos.sidebar.ui.all_app

import android.app.Activity
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.android.wm.shell.shared.animation.Interpolators
import com.android.wm.shell.shared.search.AppLabelSearch
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.service.SidebarService
import kotlinx.coroutines.launch

/** Sizes of the drawer's grid. */
internal data class DrawerCell(
    val iconSize: Dp,
    val minHeight: Dp,
    val horizontalPadding: Dp,
    val verticalPadding: Dp,
    val labelGap: Dp,
    val labelSize: TextUnit,
    val labelLineHeight: TextUnit,
    val labelLines: Int,
    val spacing: Dp,
    val rowSpacing: Dp,
    val gridPadding: PaddingValues,
)

// A compact launcher-style grid makes both icons and labels too small to use on a large screen.
internal val LARGE_CELL = DrawerCell(72.dp, 136.dp, 8.dp, 12.dp, 8.dp, 16.sp, TextUnit.Unspecified, 2,
    8.dp, 12.dp, PaddingValues(horizontal = 12.dp, vertical = 16.dp))
internal val COMPACT_CELL = DrawerCell(56.dp, 104.dp, 4.dp, 8.dp, 6.dp, 14.sp, 20.sp, 2,
    4.dp, 8.dp, PaddingValues(vertical = 8.dp))
// One row of these fits above a landscape phone's keyboard.
internal val SHORT_CELL = DrawerCell(40.dp, 72.dp, 4.dp, 4.dp, 4.dp, 14.sp, 20.sp, 1,
    4.dp, 4.dp, PaddingValues(0.dp))

/** Below this window height the search field sits beside the results instead of above them. */
private val SHORT_HEIGHT = 480.dp
private val SHORT_SEARCH_WIDTH = 220.dp

internal fun drawerCell(width: Dp, height: Dp): DrawerCell = when {
    height < SHORT_HEIGHT -> SHORT_CELL
    minOf(width, height) < 600.dp -> COMPACT_CELL
    else -> LARGE_CELL
}

internal fun drawerPanelWidth(windowWidth: Dp): Dp = minOf(600.dp, windowWidth * 0.85f)

/** Columns of about 96 dp, but never fewer than three. */
internal fun compactColumns(available: Int, spacing: Int, preferred: Int): Int =
    maxOf(3, (available + spacing) / (preferred + spacing))

private object CompactColumns : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val count = compactColumns(availableSize, spacing, 96.dp.roundToPx())
        val total = (availableSize - spacing * (count - 1)).coerceAtLeast(0)
        return List(count) { total / count + if (it < total % count) 1 else 0 }
    }
}

@Composable
fun AllAppGridView(
    viewModel: AllAppViewModel,
    onClick: (AppInfo, () -> Unit) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val appList by viewModel.appListFlow.collectAsState()
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var searchFocused by remember { mutableStateOf(false) }
    val locale = LocalConfiguration.current.locales[0]
    val matcher = remember(locale) { AppLabelSearch(locale) }
    val filtered = remember(appList, query, locale) { appList.filter { matcher.matches(it.label, query) } }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val fromLeft = remember {
        context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
            .getInt(SidebarService.SIDELINE_POSITION_X, 1) < 0
    }
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val motion = tween<Float>(500, easing = Easing { Interpolators.EMPHASIZED.getInterpolation(it) })
    fun dismiss(restoreImmediately: Boolean = true, after: () -> Unit = onDismiss) {
        if (closing) return
        closing = true
        scope.launch {
            progress.animateTo(0f, motion)
            after()
            if (restoreImmediately && context is Activity && !context.isFinishing) {
                closing = false
                progress.animateTo(1f, motion)
            }
        }
    }
    LaunchedEffect(Unit) { progress.animateTo(1f, motion) }
    BackHandler { dismiss() }
    BackHandler(enabled = !closing && (searchFocused || query.isNotEmpty() || imeVisible)) {
        if (imeVisible) keyboard?.hide()
        else {
            query = ""
            focus.clearFocus()
        }
    }
    BoxWithConstraints(modifier = modifier) {
        val scrim = Color(context.getColor(com.android.internal.R.color.shade_panel_scrim))
        Box(Modifier.fillMaxSize().drawBehind {
            drawRect(scrim.copy(alpha = scrim.alpha * progress.value))
        }
            .clickable(onClickLabel = stringResource(android.R.string.cancel)) { dismiss() })
        val panelWidth = drawerPanelWidth(maxWidth)
        val cell = drawerCell(maxWidth, maxHeight)
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = if (fromLeft) androidx.compose.foundation.shape.AbsoluteRoundedCornerShape(
                topRight = 26.dp, bottomRight = 26.dp)
                else androidx.compose.foundation.shape.AbsoluteRoundedCornerShape(
                    topLeft = 26.dp, bottomLeft = 26.dp),
            modifier = Modifier.align(if (fromLeft) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight)
                .width(panelWidth).fillMaxHeight().graphicsLayer {
                    translationX = (if (fromLeft) -1 else 1) * size.width * (1f - progress.value)
                }
        ) {
            // The panel is flush with one side edge, where a landscape phone has its button bar.
            val content = Modifier.fillMaxSize().windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout).only(
                WindowInsetsSides.Vertical +
                    if (fromLeft) WindowInsetsSides.Left else WindowInsetsSides.Right)).imePadding()
            val title: @Composable () -> Unit = {
                Text(stringResource(R.string.sidebar_all_apps), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp))
            }
            val searchField: @Composable (Modifier) -> Unit = { fieldModifier ->
                AllAppSearchField(
                    query = query,
                    onQueryChange = { query = it },
                    modifier = fieldModifier
                        .fillMaxWidth()
                        .onFocusChanged { searchFocused = it.isFocused }
                )
            }
            val results: @Composable () -> Unit = {
                // The app list loads asynchronously: an empty list is not an empty result.
                if (appList.isNotEmpty() && filtered.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.sidebar_app_search_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = if (cell == LARGE_CELL) GridCells.Adaptive(minSize = 120.dp)
                            else CompactColumns,
                        contentPadding = cell.gridPadding,
                        horizontalArrangement = Arrangement.spacedBy(cell.spacing),
                        verticalArrangement = Arrangement.spacedBy(cell.rowSpacing),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filtered, key = { "${it.packageName}/${it.activityName}:${it.userId}" }) { appInfo ->
                            AllAppGridItem(
                                appInfo = appInfo,
                                cell = cell,
                                onClick = { selected -> dismiss(restoreImmediately = false) {
                                    onClick(selected) {
                                        closing = false
                                        scope.launch { progress.animateTo(1f, motion) }
                                    }
                                } }
                            )
                        }
                    }
                }
            }
            // Chosen by the window, not by the keyboard: moving the field would close the keyboard.
            if (cell == SHORT_CELL) {
                Row(content.padding(horizontal = 16.dp, vertical = if (imeVisible) 0.dp else 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.width(SHORT_SEARCH_WIDTH)) {
                        if (!imeVisible) title()
                        searchField(Modifier)
                    }
                    Box(Modifier.weight(1f)) { results() }
                }
            } else {
                Column(content.padding(16.dp)) {
                    title()
                    searchField(Modifier.padding(bottom = 12.dp))
                    results()
                }
            }
        }
    }
}

@Composable
private fun AllAppSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val clearButton: @Composable () -> Unit = {
        IconButton(onClick = { onQueryChange("") }) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.all_app_search_clear)
            )
        }
    }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(stringResource(R.string.all_app_search)) },
        leadingIcon = { Icon(imageVector = Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) clearButton else null,
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { keyboard?.hide() }),
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent
        ),
        modifier = modifier
    )
}

@Composable
private fun AllAppGridItem(
    appInfo: AppInfo,
    cell: DrawerCell,
    onClick: (AppInfo) -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(cell.labelGap, Alignment.CenterVertically),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = cell.minHeight)
            .clickable { onClick(appInfo) }
            .padding(horizontal = cell.horizontalPadding, vertical = cell.verticalPadding)
    ) {
        Image(
            painter = rememberDrawablePainter(appInfo.icon),
            contentDescription = appInfo.label,
            modifier = Modifier.size(cell.iconSize)
        )
        Text(
            text = appInfo.label,
            maxLines = cell.labelLines,
            fontSize = cell.labelSize,
            lineHeight = cell.labelLineHeight,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
