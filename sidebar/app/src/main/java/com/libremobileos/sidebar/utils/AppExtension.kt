package com.libremobileos.sidebar.utils

import android.app.Application
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.os.UserHandle
import android.provider.Settings
import android.view.Display
import com.android.internal.policy.DesktopModeCompatPolicy
import com.android.internal.policy.WindowingExemptionsInfo
import com.android.wm.shell.shared.desktopmode.DesktopState

fun Application.getBadgedIcon(appInfo: ApplicationInfo, userHandle: UserHandle): Drawable =
    packageManager.getUserBadgedIcon(
        appInfo.loadIcon(packageManager),
        userHandle
    )

fun Application.getBadgedIcon(appInfo: ApplicationInfo, userId: Int): Drawable =
    getBadgedIcon(appInfo, UserHandle.of(userId))

fun Context.supportsFloatingWindows(): Boolean =
    DesktopState.getInstance(this).isFloatingWindowSupportedOnDisplay(Display.DEFAULT_DISPLAY)

fun Context.canLaunchInFloatingWindow(component: ComponentName, userId: Int): Boolean =
    runCatching {
        if (!supportsFloatingWindows()) return@runCatching false
        val userContext = createContextAsUser(UserHandle.of(userId), 0)
        val info = userContext.packageManager.getActivityInfo(component, 0)
        val nonResizablePolicy = userContext.resources.getInteger(
            com.android.internal.R.integer.config_supportsNonResizableMultiWindow
        )
        val supportsNonResizable = nonResizablePolicy == 1 ||
            (nonResizablePolicy == 0 &&
                userContext.resources.configuration.smallestScreenWidthDp >= 600)
        if (!userContext.isActivityResizeable(info) && !supportsNonResizable) {
            return@runCatching false
        }

        val resources = userContext.packageManager.getResourcesForApplication(info.applicationInfo)
        val theme = resources.newTheme().apply {
            val themeId = info.themeResource.takeIf { it != 0 }
                ?: if (info.applicationInfo.targetSdkVersion < android.os.Build.VERSION_CODES.HONEYCOMB) {
                    android.R.style.Theme
                } else {
                    android.R.style.Theme_Holo
                }
            applyStyle(themeId, true)
        }
        val attributes = theme.obtainStyledAttributes(com.android.internal.R.styleable.Window)
        val noDisplay: Boolean
        val transparent: Boolean
        try {
            noDisplay = attributes.getBoolean(
                com.android.internal.R.styleable.Window_windowNoDisplay, false
            )
            transparent = ActivityInfo.isTranslucentOrFloating(attributes) &&
                !attributes.getBoolean(
                    com.android.internal.R.styleable.Window_windowShowWallpaper, false
                )
        } finally {
            attributes.recycle()
        }
        val policyComponent = info.targetActivity?.let { ComponentName(info.packageName, it) }
            ?: component
        val policy = DesktopModeCompatPolicy(userContext)
        val exemptions = WindowingExemptionsInfo.Builder()
            .setBaseActivity(policyComponent)
            .setTopActivity(policyComponent)
            .setTopActivityNoDisplay(noDisplay)
            .setActivityStackTransparent(transparent)
            .setNumActivities(1)
            .setUserId(userId)
            .setTopActivityInfo(info)
            .setTopActivityType(WindowConfiguration.ACTIVITY_TYPE_STANDARD)
            .build()
        !noDisplay && !policy.isTopActivityExemptFromDesktopWindowing(exemptions) &&
            !policy.isPackageLaunchInFullscreen(info)
    }.getOrDefault(false)

private fun Context.isActivityResizeable(info: ActivityInfo): Boolean =
    Settings.Global.getInt(
        contentResolver, Settings.Global.DEVELOPMENT_FORCE_RESIZABLE_ACTIVITIES, 0
    ) != 0 || ActivityInfo.isResizeableMode(info.resizeMode) || info.supportsPictureInPicture()
