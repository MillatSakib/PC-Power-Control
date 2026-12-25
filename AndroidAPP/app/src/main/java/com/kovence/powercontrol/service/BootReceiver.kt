package com.kovence.powercontrol.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kovence.powercontrol.data.PreferencesStore
import com.kovence.powercontrol.data.SessionStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != PowerMonitorService.ACTION_WATCHDOG
        ) {
            return
        }

        val session = SessionStore(context.applicationContext).load()
        val prefs = PreferencesStore(context.applicationContext).load()
        if (session != null && prefs.upsAlertsEnabled) {
            PowerMonitorService.start(
                context.applicationContext,
                action = if (action == PowerMonitorService.ACTION_WATCHDOG) {
                    PowerMonitorService.ACTION_WATCHDOG
                } else {
                    null
                }
            )
        }
    }
}
