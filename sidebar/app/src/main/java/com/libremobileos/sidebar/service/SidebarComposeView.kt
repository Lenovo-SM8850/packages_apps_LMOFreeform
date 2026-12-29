package com.libremobileos.sidebar.service

import android.content.Context
import android.graphics.BitmapFactory
import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.room.SmartClipboardEntity
import kotlin.math.roundToInt

/** Width the clipboard sheet adds to the panel where the screen has room for it. */
val CLIPBOARD_SHEET_WIDTH = 280.dp

/** Narrowest sheet that keeps an item's four actions in one row of 48 dp targets. */
internal val MIN_CLIPBOARD_SHEET_WIDTH = 232.dp

/** Displays whose smallest width is below this get the phone layouts. */
internal const val COMPACT_WIDTH_DP = 600

/** Width of the icon columns, everything in dp. */
internal fun iconColumnsWidth(columns: Int, iconSize: Int, iconPadding: Int, spacing: Int) =
    (iconSize + iconPadding * 2) * columns + spacing * (columns - 1) + 8

internal fun clipboardActionsPerRow(sheetWidth: Dp) =
    if (sheetWidth >= MIN_CLIPBOARD_SHEET_WIDTH) 4 else 2

// M3 expressive springs: spatial for the sheet width, effects for its alpha
private val clipboardSpatialSpring = spring<IntSize>(dampingRatio = 0.8f, stiffness = 380f)
private val clipboardEffectsSpring = spring<Float>(dampingRatio = 1f, stiffness = 1600f)

@Composable
internal fun SidebarComposeView(
    viewModel: ServiceViewModel,
    launchApp: (AppInfo) -> Unit,
    dragApp: (AppInfo, Int, android.graphics.Rect) -> Unit,
    setAppBounds: (AppInfo, android.graphics.Rect?) -> Unit,
    closeSidebar: () -> Unit,
    clipboardExpanded: Boolean,
    setClipboardExpanded: (Boolean) -> Unit,
    onClipboardCollapsed: () -> Unit,
    panelOnRight: Boolean,
    fit: PanelFit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)

    // Get customization settings
    val iconSize = sharedPrefs.getInt("sidebar_icon_size", SidebarService.DEFAULT_ICON_SIZE)
    val iconPadding = sharedPrefs.getInt("sidebar_icon_padding", SidebarService.DEFAULT_ICON_PADDING)
    val columnSpacing = sharedPrefs.getInt("sidebar_column_spacing", 4)

    val sidebarAppList by viewModel.sidebarAppListFlow.collectAsState()

    val smartClipboardItems by viewModel.smartClipboardItemsFlow.collectAsState()
    val smartClipboardEnabled by viewModel.smartClipboardEnabledFlow.collectAsState()
    val hostView = LocalView.current

    // Create all items list
    val allItems = buildList {
        addAll(sidebarAppList.map { SidebarItem.App(it) })
        add(SidebarItem.AllApps(viewModel.allAppActivity))
        if (smartClipboardEnabled) add(SidebarItem.Clipboard)
        add(SidebarItem.Settings)
    }

    if (!smartClipboardEnabled && clipboardExpanded) {
        SideEffect { setClipboardExpanded(false) }
    }
    val sheetState = remember { MutableTransitionState(false) }
    val showSheet = clipboardExpanded && smartClipboardEnabled
    SideEffect { sheetState.targetState = showSheet }
    val collapsed by rememberUpdatedState(onClipboardCollapsed)
    LaunchedEffect(sheetState) {
        // Also fires at animator duration scale 0, where the transition settles at once
        snapshotFlow { sheetState.isIdle && !sheetState.currentState }
            .collect { idleCollapsed -> if (idleCollapsed) collapsed() }
    }

    val sheetTakesRoom = showSheet || sheetState.currentState || !sheetState.isIdle
    val columnCount = if (sheetTakesRoom) fit.sheetColumns else fit.columns
    val drawerWidth = iconColumnsWidth(columnCount, iconSize, iconPadding, columnSpacing)
    val iconColumn: @Composable () -> Unit = {
        LazyVerticalGrid(
            columns = GridCells.Fixed(columnCount),
            contentPadding = PaddingValues(4.dp),
            horizontalArrangement = Arrangement.spacedBy(columnSpacing.dp),
            verticalArrangement = Arrangement.spacedBy(if (columnCount == 1) 0.dp else columnSpacing.dp),
            modifier = Modifier.fillMaxHeight().width(drawerWidth.dp),
        ) {
            items(allItems) { item ->
                SidebarItemView(item, iconSize, iconPadding, viewModel, launchApp, dragApp, setAppBounds,
                    closeSidebar, showSheet, setClipboardExpanded)
            }
        }
    }

    if (!smartClipboardEnabled) {
        Box(modifier = modifier) { iconColumn() }
    } else {
        // The sheet opens toward the screen inside the same surface; the icon column stays at
        // the outer edge whatever the locale's layout direction is.
        val layoutDirection = LocalLayoutDirection.current
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Row(modifier = modifier) {
                val sheet: @Composable () -> Unit = {
                    AnimatedVisibility(
                        visibleState = sheetState,
                        // Measured after the icon column, so the spring's overshoot cannot
                        // take width from the icons and shift them
                        modifier = Modifier.weight(1f, fill = false),
                        enter = expandHorizontally(
                            clipboardSpatialSpring,
                            if (panelOnRight) Alignment.End else Alignment.Start
                        ) + fadeIn(clipboardEffectsSpring),
                        exit = shrinkHorizontally(
                            clipboardSpatialSpring,
                            if (panelOnRight) Alignment.End else Alignment.Start
                        ) + fadeOut(clipboardEffectsSpring)
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                            SmartClipboardSheet(smartClipboardItems, viewModel, hostView,
                                with(LocalDensity.current) { fit.sheetWidth.toDp() })
                        }
                    }
                }
                if (panelOnRight) sheet()
                CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                    iconColumn()
                }
                if (!panelOnRight) sheet()
            }
        }
    }
}

@Composable
private fun SmartClipboardSheet(
    smartClipboardItems: List<SmartClipboardEntity>,
    viewModel: ServiceViewModel,
    hostView: android.view.View,
    width: Dp
) {
    val compact = LocalConfiguration.current.smallestScreenWidthDp < COMPACT_WIDTH_DP
    LazyColumn(
        contentPadding = PaddingValues(vertical = 4.dp),
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
    ) {
        item {
            Text(
                text = stringResource(R.string.smart_clipboard_label),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 4.dp)
            )
        }
        if (smartClipboardItems.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.smart_clipboard_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        } else {
            items(smartClipboardItems, key = { it.id }) { item ->
                SmartClipboardListItem(
                    item = item,
                    compact = compact,
                    actionsPerRow = clipboardActionsPerRow(width),
                    onCopy = { viewModel.copySmartClipboardItem(item) },
                    onShare = { viewModel.shareSmartClipboardItem(item) },
                    onDelete = { viewModel.deleteSmartClipboardItem(item) },
                    onStartDrag = { viewModel.startSmartClipboardDrag(hostView, item) },
                    onPin = { viewModel.toggleSmartClipboardItemPinned(item) }
                )
            }
        }
    }
}

@Composable
private fun SidebarItemView(
    item: SidebarItem,
    iconSize: Int,
    iconPadding: Int,
    viewModel: ServiceViewModel,
    launchApp: (AppInfo) -> Unit,
    dragApp: (AppInfo, Int, android.graphics.Rect) -> Unit,
    setAppBounds: (AppInfo, android.graphics.Rect?) -> Unit,
    closeSidebar: () -> Unit,
    clipboardExpanded: Boolean,
    setClipboardExpanded: (Boolean) -> Unit
) {
    Box(
        modifier = Modifier.padding(iconPadding.dp),
        contentAlignment = Alignment.Center
    ) {
        when (item) {
            is SidebarItem.AllApps -> {
                Icon(
                    painter = rememberDrawablePainter(
                        drawable = item.appInfo.icon
                    ),
                    contentDescription = stringResource(R.string.sidebar_all_apps_description),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(iconSize.dp)
                        .clickable {
                            launchApp(item.appInfo)
                        }
                )
            }
            is SidebarItem.App -> {
                val host = LocalView.current
                var dragBounds by remember { mutableStateOf(android.graphics.Rect()) }
                var rootBounds by remember { mutableStateOf(android.graphics.Rect()) }
                DisposableEffect(item.appInfo, rootBounds) {
                    setAppBounds(item.appInfo, rootBounds)
                    onDispose { setAppBounds(item.appInfo, null) }
                }
                val iconSizePx = with(LocalDensity.current) { iconSize.dp.roundToPx() }
                Image(
                    painter = rememberDrawablePainter(item.appInfo.icon),
                    contentDescription = item.appInfo.label,
                    modifier = Modifier
                        .size(iconSize.dp)
                        .onGloballyPositioned { coordinates ->
                            val position = IntArray(2)
                            host.getLocationOnScreen(position)
                            val bounds = coordinates.boundsInRoot()
                            rootBounds = android.graphics.Rect(
                                bounds.left.roundToInt(), bounds.top.roundToInt(),
                                bounds.right.roundToInt(), bounds.bottom.roundToInt())
                            dragBounds = android.graphics.Rect(
                                position[0] + bounds.left.roundToInt(), position[1] + bounds.top.roundToInt(),
                                position[0] + bounds.right.roundToInt(), position[1] + bounds.bottom.roundToInt())
                        }
                        .combinedClickable(
                            onLongClick = { dragApp(item.appInfo, iconSizePx, dragBounds) },
                            onClick = { launchApp(item.appInfo) }
                        )
                )
            }
            is SidebarItem.Clipboard -> {
                val colors = MaterialTheme.colorScheme
                Icon(
                    painter = painterResource(R.drawable.materialsymbols_ic_content_paste_rounded_filled),
                    contentDescription = stringResource(R.string.smart_clipboard_label),
                    tint = if (clipboardExpanded) colors.onPrimary else colors.primary,
                    modifier = Modifier
                        .size(iconSize.dp)
                        .background(if (clipboardExpanded) colors.primary else Color.Transparent, CircleShape)
                        .toggleable(value = clipboardExpanded, onValueChange = setClipboardExpanded)
                        .padding((iconSize * 0.2f).dp)
                )
            }
            is SidebarItem.Settings -> {
                Icon(
                    painter = painterResource(R.drawable.edit_24px),
                    contentDescription = stringResource(R.string.sidebar_settings_description),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size((iconSize - 4).dp)
                        .clickable {
                            viewModel.openSidebarSettings()
                            closeSidebar()
                        }
                )
            }
        }
    }
}

private sealed class SidebarItem {
    data class AllApps(val appInfo: AppInfo) : SidebarItem()
    data class App(val appInfo: AppInfo) : SidebarItem()
    data object Clipboard : SidebarItem()
    data object Settings : SidebarItem()
}

@Composable
private fun SmartClipboardListItem(
    item: SmartClipboardEntity,
    compact: Boolean,
    actionsPerRow: Int,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onStartDrag: () -> Boolean,
    onPin: () -> Unit
) {
    val actions: @Composable () -> Unit = {
        SmartClipboardActions(item, compact, actionsPerRow, onCopy, onShare, onDelete, onPin)
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = if (compact) 4.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SmartClipboardPreview(
                item = item,
                onLongPress = onStartDrag
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = when (item.type) {
                        SmartClipboardEntity.TYPE_IMAGE -> stringResource(R.string.smart_clipboard_image)
                        else -> item.text.orEmpty()
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = remember(item.createdAt) {
                        DateUtils.getRelativeTimeSpanString(
                            item.createdAt,
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS
                        ).toString()
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!compact) actions()
            }
        }
        if (compact) {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) { actions() }
        }
    }
}

@Composable
private fun SmartClipboardActions(
    item: SmartClipboardEntity,
    compact: Boolean,
    perRow: Int,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onPin: () -> Unit
) {
    val size = if (compact) 48.dp else 36.dp
    val actions = listOf<@Composable () -> Unit>(
        {
            SmartClipboardAction(
                iconRes = R.drawable.smart_clipboard_copy_24,
                contentDescription = stringResource(R.string.smart_clipboard_copy_description),
                onClick = onCopy,
                size = size
            )
        },
        {
            SmartClipboardAction(
                iconRes = R.drawable.smart_clipboard_share_24,
                contentDescription = stringResource(R.string.smart_clipboard_share_description),
                onClick = onShare,
                size = size
            )
        },
        {
            SmartClipboardAction(
                iconRes = R.drawable.smart_clipboard_delete_24,
                contentDescription = stringResource(R.string.smart_clipboard_delete_description),
                onClick = onDelete,
                size = size
            )
        },
        {
            SmartClipboardAction(
                iconRes = R.drawable.smart_clipboard_pin_24,
                contentDescription = stringResource(if (item.isPinned) R.string.smart_clipboard_unpin_description
                    else R.string.smart_clipboard_pin_description),
                onClick = onPin,
                size = size,
                tint = if (item.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    )
    Column {
        actions.chunked(perRow).forEach { row ->
            Row(
                modifier = if (compact) Modifier.fillMaxWidth() else Modifier,
                horizontalArrangement =
                    if (compact) Arrangement.SpaceBetween else Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                row.forEach { action -> action() }
            }
        }
    }
}

@Composable
private fun SmartClipboardPreview(
    item: SmartClipboardEntity,
    onLongPress: () -> Boolean
) {
    val imageBitmap = remember(item.imagePath) {
        item.imagePath?.let {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = 4
            }
            BitmapFactory.decodeFile(it, opts)?.asImageBitmap()
        }
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        ),
        modifier = Modifier
            .size(64.dp)
            .pointerInput(item.id) {
                detectTapGestures(
                    onLongPress = {
                        onLongPress()
                    }
                )
            }
    ) {
        if (item.type == SmartClipboardEntity.TYPE_IMAGE && imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = stringResource(R.string.smart_clipboard_image_description),
                modifier = Modifier.size(64.dp),
                contentScale = ContentScale.Crop
            )
        } else {
            Icon(
                painter = painterResource(
                    if (item.type == SmartClipboardEntity.TYPE_IMAGE) {
                        R.drawable.smart_clipboard_image_24
                    } else if (item.type == SmartClipboardEntity.TYPE_FILE) {
                        R.drawable.smart_clipboard_file_24
                    } else {
                        R.drawable.smart_clipboard_text_24
                    }
                ),
                contentDescription = if (item.type == SmartClipboardEntity.TYPE_IMAGE) {
                    stringResource(R.string.smart_clipboard_image_description)
                } else if (item.type == SmartClipboardEntity.TYPE_FILE) {
                    stringResource(R.string.smart_clipboard_file_description)
                } else {
                    stringResource(R.string.smart_clipboard_text_description)
                },
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(32.dp)
                    .padding(16.dp)
            )
        }
    }
}

@Composable
private fun SmartClipboardAction(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    size: Dp,
    tint: androidx.compose.ui.graphics.Color = androidx.compose.material3.LocalContentColor.current
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(size)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = tint
        )
    }
}
