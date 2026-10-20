package com.libremobileos.sidebar.service

import android.content.Context
import android.graphics.BitmapFactory
import android.text.format.DateUtils
import androidx.compose.foundation.Image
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.room.SmartClipboardEntity
import kotlin.math.roundToInt

@Composable
fun SidebarComposeView(
    viewModel: ServiceViewModel,
    launchApp: (AppInfo) -> Unit,
    dragApp: (AppInfo, Int, android.graphics.Rect) -> Unit,
    closeSidebar: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)

    // Get customization settings
    val columnCount = sharedPrefs.getInt("sidebar_columns", 1)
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
        add(SidebarItem.Settings)
    }

    val drawerWidth = (iconSize + iconPadding * 2) * columnCount +
        columnSpacing * (columnCount - 1) + 8
    // The clipboard cards need more room than a column of icons.
    val panelWidth = if (smartClipboardEnabled) maxOf(drawerWidth, 320) else drawerWidth
    LazyVerticalGrid(
        columns = GridCells.Fixed(columnCount),
        contentPadding = PaddingValues(4.dp),
        horizontalArrangement = Arrangement.spacedBy(columnSpacing.dp),
        verticalArrangement = Arrangement.spacedBy(if (columnCount == 1) 0.dp else columnSpacing.dp),
        modifier = modifier.width(panelWidth.dp),
    ) {
        items(allItems) { item ->
            SidebarItemView(item, iconSize, iconPadding, viewModel, launchApp, dragApp, closeSidebar)
        }
        if (smartClipboardEnabled) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                SmartClipboardSection(smartClipboardItems, viewModel, hostView)
            }
        }
    }
}

@Composable
private fun SmartClipboardSection(
    smartClipboardItems: List<SmartClipboardEntity>,
    viewModel: ServiceViewModel,
    hostView: android.view.View
) {
    Column {
        Text(
            text = stringResource(R.string.smart_clipboard_label),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 4.dp)
        )
        if (smartClipboardItems.isEmpty()) {
            Text(
                text = stringResource(R.string.smart_clipboard_empty),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
            )
        } else {
            smartClipboardItems.forEach { item ->
                key(item.id) {
                    SmartClipboardListItem(
                        item = item,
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
}

@Composable
private fun SidebarItemView(
    item: SidebarItem,
    iconSize: Int,
    iconPadding: Int,
    viewModel: ServiceViewModel,
    launchApp: (AppInfo) -> Unit,
    dragApp: (AppInfo, Int, android.graphics.Rect) -> Unit,
    closeSidebar: () -> Unit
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
    data object Settings : SidebarItem()
}

@Composable
private fun SmartClipboardListItem(
    item: SmartClipboardEntity,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onStartDrag: () -> Boolean,
    onPin: () -> Unit
) {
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
                .padding(12.dp),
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
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SmartClipboardAction(
                        iconRes = R.drawable.smart_clipboard_copy_24,
                        contentDescription = stringResource(R.string.smart_clipboard_copy_description),
                        onClick = onCopy
                    )
                    SmartClipboardAction(
                        iconRes = R.drawable.smart_clipboard_share_24,
                        contentDescription = stringResource(R.string.smart_clipboard_share_description),
                        onClick = onShare
                    )
                    SmartClipboardAction(
                        iconRes = R.drawable.smart_clipboard_delete_24,
                        contentDescription = stringResource(R.string.smart_clipboard_delete_description),
                        onClick = onDelete
                    )
                    SmartClipboardAction(
                        iconRes = R.drawable.smart_clipboard_pin_24,
                        contentDescription = stringResource(R.string.smart_clipboard_pin_description),
                        onClick = onPin,
                        tint = if (item.isPinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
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
    tint: androidx.compose.ui.graphics.Color = androidx.compose.material3.LocalContentColor.current
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(36.dp)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = contentDescription,
            tint = tint
        )
    }
}
