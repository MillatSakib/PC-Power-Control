package com.kovence.powercontrol.data

import android.content.Context

/**
 * Local fast-boot cache for user UI preferences (authoritative copy lives in Backend data/preferences.json).
 */
class PreferencesStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): UserPreferences {
        return UserPreferences(
            pulseDurationMs = prefs.getInt(KEY_PULSE_MS, 600).coerceIn(500, 700),
            restartDurationMs = prefs.getInt(KEY_RESTART_MS, 600).coerceIn(500, 700),
            forceShutdownDurationMs = prefs.getInt(KEY_FORCE_SHUTDOWN_MS, 6000).coerceIn(4000, 8000),
            safetyConfirmEnabled = prefs.getBoolean(KEY_SAFETY_CONFIRM, false),
            upsAlertsEnabled = prefs.getBoolean(KEY_UPS_ALERTS, false),
            alertPowerOutageEnabled = prefs.getBoolean(KEY_ALERT_OUTAGE, true),
            alertBatteryLowEnabled = prefs.getBoolean(KEY_ALERT_LOW_BATT, true),
            alertPcOffEnabled = prefs.getBoolean(KEY_ALERT_PC_OFF, true),
            autoShutdownOnLowBattery = prefs.getBoolean(KEY_AUTO_SHUTDOWN_LOW_BATT, true),
            updatedAt = prefs.getLong(KEY_UPDATED_AT, 0L)
        )
    }

    fun save(preferences: UserPreferences) {
        prefs.edit()
            .putInt(KEY_PULSE_MS, preferences.pulseDurationMs.coerceIn(500, 700))
            .putInt(KEY_RESTART_MS, preferences.restartDurationMs.coerceIn(500, 700))
            .putInt(KEY_FORCE_SHUTDOWN_MS, preferences.forceShutdownDurationMs.coerceIn(4000, 8000))
            .putBoolean(KEY_SAFETY_CONFIRM, preferences.safetyConfirmEnabled)
            .putBoolean(KEY_UPS_ALERTS, preferences.upsAlertsEnabled)
            .putBoolean(KEY_ALERT_OUTAGE, preferences.alertPowerOutageEnabled)
            .putBoolean(KEY_ALERT_LOW_BATT, preferences.alertBatteryLowEnabled)
            .putBoolean(KEY_ALERT_PC_OFF, preferences.alertPcOffEnabled)
            .putBoolean(KEY_AUTO_SHUTDOWN_LOW_BATT, preferences.autoShutdownOnLowBattery)
            .putLong(KEY_UPDATED_AT, preferences.updatedAt)
            .commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    companion object {
        private const val PREFS_NAME = "pc_power_user_preferences"
        private const val KEY_PULSE_MS = "pulse_duration_ms"
        private const val KEY_RESTART_MS = "restart_duration_ms"
        private const val KEY_FORCE_SHUTDOWN_MS = "force_shutdown_duration_ms"
        private const val KEY_SAFETY_CONFIRM = "safety_confirm_enabled"
        private const val KEY_UPS_ALERTS = "ups_alerts_enabled"
        private const val KEY_ALERT_OUTAGE = "alert_power_outage_enabled"
        private const val KEY_ALERT_LOW_BATT = "alert_battery_low_enabled"
        private const val KEY_ALERT_PC_OFF = "alert_pc_off_enabled"
        private const val KEY_AUTO_SHUTDOWN_LOW_BATT = "auto_shutdown_low_batt_enabled"
        private const val KEY_UPDATED_AT = "updated_at"
    }
}
