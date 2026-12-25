package com.kovence.powercontrol.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Handles background notification actions (e.g. Decline) without flashing an Activity.
 */
class AlertActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AlertDispatcher.ACTION_DECLINE_ALERT) {
            val alertId = intent.getStringExtra(AlertDispatcher.EXTRA_ALERT_ID)
            AlertDispatcher.dismissAlert(context.applicationContext, alertId)
        }
    }
}
