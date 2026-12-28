package com.libremobileos.sidebar.receiver

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.UserHandle
import com.libremobileos.sidebar.service.SidebarService
import com.libremobileos.sidebar.ui.sidebar.SidebarSettingsActivity
import com.libremobileos.sidebar.utils.Logger

/**
 * @author KindBrave
 * @since 2023/9/19
 */
class BootReceiver : BroadcastReceiver() {
    private val logger = Logger(TAG)
    companion object {
        private const val BOOT = "android.intent.action.BOOT_COMPLETED"
        private const val TAG = "BootReceiver"
    }
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == BOOT) {
            logger.d("Boot Completed")
            if (UserHandle.myUserId() != UserHandle.USER_SYSTEM) {
                // SidebarService only runs for the system user, so drop the Settings entry elsewhere.
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, SidebarSettingsActivity::class.java),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            runCatching {
                context.startService(Intent(context, SidebarService::class.java))
            }.onFailure { e ->
                logger.e("failed to start SidebarService on boot: ", e)
            }
        }
    }
}
