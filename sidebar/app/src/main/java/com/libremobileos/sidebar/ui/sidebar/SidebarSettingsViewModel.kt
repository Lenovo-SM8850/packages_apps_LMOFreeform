package com.libremobileos.sidebar.ui.sidebar

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_PROFILE_AVAILABLE
import android.content.Intent.ACTION_PROFILE_UNAVAILABLE
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.os.UserHandle
import android.os.UserManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.SidebarAppInfo
import com.libremobileos.sidebar.room.DatabaseRepository
import com.libremobileos.sidebar.service.ServiceViewModel.Companion.KEY_SMART_CLIPBOARD
import com.libremobileos.sidebar.service.ServiceViewModel.Companion.KEY_SHOW_PREDICTED_APPS
import com.libremobileos.sidebar.service.ServiceViewModel.Companion.KEY_CLIPBOARD_EXPIRATION_HOURS
import com.libremobileos.sidebar.service.SidebarService
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.getSidebarFilteredUsers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.Collator

/**
 * @author KindBrave
 * @since 2023/10/21
 */
class SidebarSettingsViewModel(private val application: Application) : AndroidViewModel(application) {
    private val logger = Logger("SidebarSettingsViewModel")
    private val repository = DatabaseRepository(application)
    private val profileRevision = MutableStateFlow(0)
    val appListFlow: StateFlow<List<SidebarAppInfo>>
        get() = _appList.asStateFlow()
    private val _appList = MutableStateFlow<List<SidebarAppInfo>>(emptyList())
    private val appComparator = AppComparator()

    val predictedAppsEnabledFlow: StateFlow<Boolean>
        get() = _predictedAppsEnabled.asStateFlow()
    private val _predictedAppsEnabled = MutableStateFlow(true)
    val smartClipboardEnabledFlow: StateFlow<Boolean>
        get() = _smartClipboardEnabled.asStateFlow()
    private val _smartClipboardEnabled = MutableStateFlow(false)
    val expirationMinutesFlow: StateFlow<Int>
        get() = _expirationMinutes.asStateFlow()
    private val _expirationMinutes = MutableStateFlow(0)

    val isEnabled = UserHandle.myUserId() == 0
    private val appContext = application.applicationContext
    private lateinit var launcherApps: LauncherApps
    private lateinit var userManager: UserManager
    private lateinit var sp: SharedPreferences

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            KEY_SHOW_PREDICTED_APPS -> _predictedAppsEnabled.value = getPredictedAppsEnabled()
            KEY_SMART_CLIPBOARD -> _smartClipboardEnabled.value = getSmartClipboardEnabled()
            KEY_CLIPBOARD_EXPIRATION_HOURS -> _expirationMinutes.value = getClipboardExpirationHours()
        }
    }

    private val userProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            logger.d("userProfileReceiver received ${intent.action}")
            profileRevision.update { it + 1 }
        }
    }

    init {
        if (isEnabled) {
            logger.d("init")
            launcherApps = application.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
            userManager = application.getSystemService(Context.USER_SERVICE) as UserManager
            sp = appContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
            _predictedAppsEnabled.value = getPredictedAppsEnabled()
            _smartClipboardEnabled.value = getSmartClipboardEnabled()
            _expirationMinutes.value = getClipboardExpirationHours()
            sp.registerOnSharedPreferenceChangeListener(prefsListener)

            initAllAppList()
            appContext.registerReceiverAsUser(
                userProfileReceiver,
                UserHandle.CURRENT,
                IntentFilter().apply {
                    addAction(ACTION_PROFILE_AVAILABLE)
                    addAction(ACTION_PROFILE_UNAVAILABLE)
                },
                null,
                null
            )
        }
    }

    override fun onCleared() {
        logger.d("onCleared")
        if (!isEnabled) return
        runCatching { sp.unregisterOnSharedPreferenceChangeListener(prefsListener) }
        appContext.unregisterReceiver(userProfileReceiver)
    }

    fun getSidebarEnabled(): Boolean =
        isEnabled && sp.getBoolean(SidebarService.SIDELINE, false)

    fun setSidebarEnabled(enabled: Boolean) =
        sp.edit()
            .putBoolean(SidebarService.SIDELINE, enabled)
            .apply()

    fun setSidebarAppPinned(appInfo: SidebarAppInfo, pinned: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                if (pinned) {
                    repository.insertSidebarApp(appInfo.packageName, appInfo.activityName, appInfo.userId)
                } else {
                    repository.deleteSidebarApp(appInfo.packageName, appInfo.activityName, appInfo.userId)
                }
            }.onFailure { logger.e("Could not update sidebar pins", it) }
        }
    }

    fun getPredictedAppsEnabled(): Boolean =
        sp.getBoolean(KEY_SHOW_PREDICTED_APPS, true)

    fun setPredictedAppsEnabled(enabled: Boolean) =
        sp.edit()
            .putBoolean(KEY_SHOW_PREDICTED_APPS, enabled)
            .apply()

    fun getSmartClipboardEnabled(): Boolean =
        sp.getBoolean(KEY_SMART_CLIPBOARD, false)

    fun setSmartClipboardEnabled(enabled: Boolean) {
        sp.edit()
            .putBoolean(KEY_SMART_CLIPBOARD, enabled)
            .apply()
    }

    fun getClipboardExpirationHours(): Int {
        return when (val v = sp.getInt(KEY_CLIPBOARD_EXPIRATION_HOURS, 0)) {
            1 -> 60
            24 -> 1440
            168 -> 10080
            else -> v
        }
    }

    fun setClipboardExpirationHours(minutes: Int) {
        sp.edit()
            .putInt(KEY_CLIPBOARD_EXPIRATION_HOURS, minutes)
            .apply()
    }

    fun clearClipboardHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.clearUnpinnedReturningPaths().forEach { path ->
                    runCatching { java.io.File(path).delete() }
                }
            }
        }
    }

    @Synchronized

    private fun initAllAppList() {
        viewModelScope.launch(Dispatchers.IO) {
            val launcherActivities = profileRevision.map {
                userManager.getSidebarFilteredUsers().flatMap { user ->
                    launcherApps.getActivityList(null, user.userHandle).map { activity ->
                        SidebarAppInfo(
                            "${activity.label}${user.suffix}",
                            activity.getBadgedIcon(0),
                            activity.componentName.packageName,
                            activity.componentName.className,
                            user.userId,
                        )
                    }
                }
            }
            launcherActivities.combine(repository.getAllSidebarAppsByFlow()) { apps, rows ->
                val pinKeys = rows.orEmpty().mapTo(mutableSetOf()) {
                    Triple(it.packageName, it.activityName, it.userId)
                }
                apps.map { app ->
                    app.copy(
                        isSidebarApp = Triple(app.packageName, app.activityName, app.userId) in pinKeys
                    )
                }.sortedWith(appComparator)
            }.collect { _appList.value = it }
        }
    }

    companion object {
        val Factory = viewModelFactory {
            initializer {
                SidebarSettingsViewModel(
                    this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY]!!
                )
            }
        }
    }

    private inner class AppComparator : Comparator<SidebarAppInfo> {
        override fun compare(p0: SidebarAppInfo, p1: SidebarAppInfo): Int {
            return when {
                // put checked items first
                p0.isSidebarApp && !p1.isSidebarApp -> -1
                p1.isSidebarApp && !p0.isSidebarApp -> 1
                else -> Collator.getInstance().compare(p0.label, p1.label)
            }
        }
    }
}
