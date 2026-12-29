/*
 * SPDX-FileCopyrightText: 2026 ASCP OS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.app

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.app.WindowConfiguration.WINDOWING_MODE_PINNED
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import android.widget.Toast
import com.android.wm.shell.shared.sidebar.SidebarLaunchPolicy
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.ui.all_app.AllAppActivity
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.canLaunchInFloatingWindow
import com.libremobileos.sidebar.utils.supportsFloatingWindows

internal object SidebarAppLauncher {
    private val logger = Logger("SidebarAppLauncher")

    /**
     * Opens a tapped app the way Shell's state asks for: fullscreen over Home, handled by Shell for
     * a pending split selection, floating otherwise. [onResult] gets false when nothing was opened.
     */
    fun open(
        context: Context,
        app: AppInfo,
        displayId: Int,
        isAbandoned: () -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val component = ComponentName(app.packageName, app.activityName)
        // The app drawer is a fullscreen sheet of its own, not a floating window.
        if (component == ComponentName(context, AllAppActivity::class.java)) {
            onResult(launch(context, app, fullscreenRequested = true))
            return
        }
        // Shell also knows overview visibility, which a HOME activity type alone cannot distinguish.
        val query = Intent(SidebarLaunchPolicy.ACTION_QUERY_HOME).setPackage("com.android.systemui")
            .putExtra(SidebarLaunchPolicy.EXTRA_DISPLAY_ID, displayId)
            .putExtra(Intent.EXTRA_INTENT, Intent.makeMainActivity(component))
            .putExtra(Intent.EXTRA_USER, UserHandle.of(app.userId))
        context.sendOrderedBroadcastAsUser(query, UserHandle.SYSTEM,
            android.Manifest.permission.INTERNAL_SYSTEM_WINDOW,
            object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) {
                    if (isAbandoned()) return
                    onResult(resultCode == Activity.RESULT_FIRST_USER ||
                            launch(context, app, resultCode == Activity.RESULT_OK))
                }
            }, null, Activity.RESULT_CANCELED, null, null)
    }

    /**
     * Opens the app a content drag rests on. One already on screen only comes forward, and one that
     * cannot float is left alone without a message, so [onResult] is not called for it.
     */
    fun openForDrag(
        context: Context,
        app: AppInfo,
        displayId: Int,
        isAbandoned: () -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val visible = ActivityTaskManager.getInstance().getTasks(100, false).firstOrNull {
            it.displayId == displayId && it.isVisible && it.userId == app.userId &&
                it.windowingMode != WINDOWING_MODE_PINNED &&
                it.baseActivity?.packageName == app.packageName
        }
        if (visible != null) {
            // Only a freeform window can be behind others; a visible pane is already in front.
            if (visible.windowingMode == WINDOWING_MODE_FREEFORM) {
                context.getSystemService(ActivityManager::class.java)!!
                    .moveTaskToFront(visible.taskId, 0)
            }
            onResult(true)
        } else if (context.canLaunchInFloatingWindow(
                ComponentName(app.packageName, app.activityName), app.userId)) {
            open(context, app, displayId, isAbandoned, onResult)
        }
    }

    private fun launch(context: Context, app: AppInfo, fullscreenRequested: Boolean): Boolean {
        // Without window support the sidebar still opens apps, in fullscreen.
        val fullscreen = fullscreenRequested || !context.supportsFloatingWindows()
        val componentName = ComponentName(app.packageName, app.activityName)
        if (!fullscreen && !context.canLaunchInFloatingWindow(componentName, app.userId)) {
            Toast.makeText(context, R.string.floating_window_unavailable, Toast.LENGTH_SHORT).show()
            return false
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = componentName
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val options = ActivityOptions.makeBasic().apply {
            setLaunchFloatingWindow(!fullscreen)
            if (fullscreen) setLaunchWindowingMode(WINDOWING_MODE_FULLSCREEN)
        }
        return runCatching {
            context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(app.userId))
        }.onFailure {
            logger.e("startApp failed", it)
        }.isSuccess
    }
}
