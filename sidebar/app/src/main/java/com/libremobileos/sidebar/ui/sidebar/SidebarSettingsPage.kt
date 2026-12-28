package com.libremobileos.sidebar.ui.sidebar

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.rememberNavController
import com.android.settingslib.spa.framework.compose.localNavController
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.android.settingslib.spa.framework.theme.SettingsDimension
import com.android.settingslib.spa.widget.preference.ListPreference
import com.android.settingslib.spa.widget.preference.ListPreferenceModel
import com.android.settingslib.spa.widget.preference.ListPreferenceOption
import com.android.settingslib.spa.widget.preference.MainSwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreferenceModel
import com.android.settingslib.spa.widget.scaffold.SettingsScaffold
import com.android.settingslib.spa.widget.ui.Category
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.bean.SidebarAppInfo

@Composable
fun SidebarSettingsPage(viewModel: SidebarSettingsViewModel) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val mainChecked = remember { mutableStateOf(viewModel.getSidebarEnabled()) }
    val predictedChecked by viewModel.predictedAppsEnabledFlow.collectAsState()
    val clipboardChecked by viewModel.smartClipboardEnabledFlow.collectAsState()

    androidx.compose.runtime.CompositionLocalProvider(navController.localNavController()) {
        SettingsScaffold(
            title = stringResource(R.string.sidebar_label),
            // This activity is launched as a top-level Settings entry.  On large screens Android
            // 17 embeds it beside the Settings homepage, where the homepage already provides
            // navigation.  Treat it as a first-layer page so SettingsLib does not add a redundant
            // back button.  The customization activity remains a child page and keeps its back
            // affordance.
            isFirstLayerPageWhenEmbedded = true,
            actions = {
                IconButton(
                    onClick = {
                        context.startActivity(Intent(context, SidebarCustomizationActivity::class.java))
                    },
                    enabled = mainChecked.value,
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Sidebar customization",
                    )
                }
            },
        ) { paddingValues ->
            Column(modifier = Modifier.padding(paddingValues)) {
                MainSwitchPreference(object : SwitchPreferenceModel {
                    override val title = stringResource(R.string.enable_sideline)
                    override val checked = { mainChecked.value }
                    override val changeable = { viewModel.isEnabled }
                    override val onCheckedChange: (Boolean) -> Unit = {
                        mainChecked.value = it
                        viewModel.setSidebarEnabled(it)
                    }
                })
                if (mainChecked.value) {
                    SidebarSettingSwitch(
                        title = stringResource(R.string.sidebar_predicted_apps),
                        summary = stringResource(R.string.sidebar_predicted_apps_summary),
                        isChecked = predictedChecked,
                        onCheckedChange = viewModel::setPredictedAppsEnabled,
                    )
                    SidebarSettingSwitch(
                        title = stringResource(R.string.smart_clipboard_label),
                        summary = stringResource(R.string.smart_clipboard_summary),
                        isChecked = clipboardChecked,
                        onCheckedChange = viewModel::setSmartClipboardEnabled,
                    )
                    if (clipboardChecked) {
                        SidebarExpirationPreference(viewModel)
                        SidebarClearHistoryButton(viewModel)
                    }
                    SidebarAppList(viewModel)
                }
            }
        }
    }
}

@Composable
fun SidebarAppList(viewModel: SidebarSettingsViewModel) {
    val sidebarApps by viewModel.appListFlow.collectAsState()
    Category(title = stringResource(R.string.sidebar_app_setting_label)) {
        LazyColumn {
            items(sidebarApps, key = { "${it.userId}:${it.packageName}/${it.activityName}" }) { appInfo ->
                SidebarAppListItem(appInfo) { viewModel.setSidebarAppPinned(appInfo, it) }
            }
        }
    }
}

@Composable
fun SidebarAppListItem(appInfo: SidebarAppInfo, onPinChanged: (Boolean) -> Unit) {
    SwitchPreference(model = object : SwitchPreferenceModel {
        override val title = appInfo.label
        override val icon = @Composable {
            Image(
                painter = rememberDrawablePainter(appInfo.icon),
                contentDescription = appInfo.label,
                modifier = Modifier.size(SettingsDimension.appIconItemSize),
            )
        }
        override val checked = { appInfo.isSidebarApp }
        override val onCheckedChange: (Boolean) -> Unit = onPinChanged
    })
}

@Composable
fun SidebarSettingSwitch(
    title: String,
    summary: String?,
    isChecked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SwitchPreference(model = object : SwitchPreferenceModel {
        override val title = title
        override val summary = { summary.orEmpty() }
        override val checked = { isChecked }
        override val onCheckedChange: (Boolean) -> Unit = onCheckedChange
    })
}

@Composable
fun SidebarExpirationPreference(viewModel: SidebarSettingsViewModel) {
    val expiration by viewModel.expirationMinutesFlow.collectAsState()
    val titleStr = stringResource(R.string.smart_clipboard_expiration_label)
    val opt15 = stringResource(R.string.smart_clipboard_expiration_15_min)
    val opt1 = stringResource(R.string.smart_clipboard_expiration_1_hour)
    val opt24 = stringResource(R.string.smart_clipboard_expiration_1_day)
    val opt168 = stringResource(R.string.smart_clipboard_expiration_1_week)
    val opt0 = stringResource(R.string.smart_clipboard_expiration_forever)

    ListPreference(remember(titleStr, opt15, opt1, opt24, opt168, opt0, expiration) {
        object : ListPreferenceModel {
            override val title = titleStr
            override val options = listOf(
                ListPreferenceOption(id = 15, text = opt15),
                ListPreferenceOption(id = 60, text = opt1),
                ListPreferenceOption(id = 1440, text = opt24),
                ListPreferenceOption(id = 10080, text = opt168),
                ListPreferenceOption(id = 0, text = opt0)
            )
            override val selectedId = mutableIntStateOf(expiration)
            override val onIdSelected: (Int) -> Unit = {
                viewModel.setClipboardExpirationHours(it)
            }
        }
    })
}

@Composable
fun SidebarClearHistoryButton(viewModel: SidebarSettingsViewModel) {
    Button(
        onClick = { viewModel.clearClipboardHistory() },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(stringResource(R.string.smart_clipboard_clear_history))
    }
}
