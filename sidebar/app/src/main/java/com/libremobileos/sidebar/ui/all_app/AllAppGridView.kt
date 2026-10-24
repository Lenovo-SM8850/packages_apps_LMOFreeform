package com.libremobileos.sidebar.ui.all_app

import android.app.Activity
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import com.android.wm.shell.shared.search.AppLabelSearch
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.android.wm.shell.shared.animation.Interpolators
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.service.SidebarService
import com.libremobileos.sidebar.ui.theme.pressScale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AllAppGridView(
    viewModel: AllAppViewModel,
    onClick: (AppInfo, () -> Unit) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val appList by viewModel.appListFlow.collectAsState()
    val isLoading by viewModel.isLoadingFlow.collectAsState()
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
        val panelWidth = minOf(600.dp, maxWidth * 0.85f)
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
            Column(Modifier.fillMaxSize().windowInsetsPadding(
                WindowInsets.systemBars.only(WindowInsetsSides.Vertical)).imePadding().padding(16.dp)) {
                Text(stringResource(R.string.sidebar_all_apps), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 16.dp))
                AllAppSearchField(
                    query = query,
                    onQueryChange = { query = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                        .onFocusChanged { searchFocused = it.isFocused }
                )
                if (isLoading) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        LoadingIndicator()
                    }
                } else if (filtered.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(stringResource(R.string.sidebar_app_search_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 75.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(filtered, key = { "${it.packageName}/${it.activityName}:${it.userId}" }) { appInfo ->
                            AllAppGridItem(
                                appInfo = appInfo,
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
                contentDescription = stringResource(R.string.sidebar_all_app_search_clear)
            )
        }
    }
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text(stringResource(R.string.sidebar_all_app_search)) },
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
fun AllAppGridItem(
    appInfo: AppInfo,
    onClick: (AppInfo) -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .padding(4.dp)
            .pressScale(interactionSource)
            .clip(MaterialTheme.shapes.large)
            .clickable(interactionSource = interactionSource, indication = ripple()) {
                onClick(appInfo)
            }
            .padding(4.dp)
    ) {
        Image(
            painter = rememberDrawablePainter(appInfo.icon),
            contentDescription = appInfo.label,
            modifier = Modifier.size(50.dp)
        )
        Text(
            text = appInfo.label,
            maxLines = 1,
            style = MaterialTheme.typography.labelMedium,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}
