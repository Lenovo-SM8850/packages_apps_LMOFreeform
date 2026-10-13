/*
 * SPDX-FileCopyrightText: 2026 ASCP OS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.app

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserHandle
import android.widget.Toast
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.canLaunchInFloatingWindow

internal object SidebarAppLauncher {
    private val logger = Logger("SidebarAppLauncher")

    /** Returns false when the app cannot open in a floating window. */
    fun open(context: Context, app: AppInfo): Boolean {
        val componentName = ComponentName(app.packageName, app.activityName)
        if (!context.canLaunchInFloatingWindow(componentName, app.userId)) {
            Toast.makeText(context, R.string.floating_window_unavailable, Toast.LENGTH_SHORT).show()
            return false
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = componentName
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val options = ActivityOptions.makeBasic().apply {
            setLaunchFloatingWindow(true)
        }
        runCatching {
            context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(app.userId))
        }.onFailure {
            logger.e("startApp failed", it)
        }
        return true
    }
}
