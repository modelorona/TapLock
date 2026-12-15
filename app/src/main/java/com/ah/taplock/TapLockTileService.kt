package com.ah.taplock

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.edit

class TapLockTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        persistTileAdded(true)
        updateTileState()
    }

    override fun onTileRemoved() {
        persistTileAdded(false)
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()
        persistTileAdded(true)
        updateTileState()
    }

    override fun onClick() {
        super.onClick()

        val prefs = getSharedPreferences(getString(R.string.shared_pref_name), MODE_PRIVATE)
        val service = TapLockAccessibilityService.instance
        val isExcluded = service?.isForegroundAppExcludedNow()
            ?: TapLockAppRules.isCurrentAppExcluded(this)
        if (isExcluded) {
            TapLockFeedback.showAppExcluded(this)
            return
        }

        val vibrateOnLock = prefs.getBoolean(getString(R.string.vibrate_on_lock), true)
        val lockDelay = prefs.getInt(getString(R.string.lock_delay_ms), 0).toLong()
        if (vibrateOnLock) {
            VibrationHelper.vibrate(this, VibrationHelper.fromPrefs(this))
        }

        if (service != null) {
            val totalDelay = (if (vibrateOnLock) 100L else 0L) + lockDelay
            if (totalDelay > 0) {
                Handler(Looper.getMainLooper()).postDelayed({ TapLockAccessibilityService.requestLock(this) }, totalDelay)
            } else {
                TapLockAccessibilityService.requestLock(this)
            }
        } else {
            TapLockFeedback.showAccessibilityRequired(this)
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
    }
    
    private fun updateTileState() {
        qsTile?.let { tile ->
            val isEnabled = TapLockAccessibilityService.instance != null || isAccessibilityConfigured(this)

            // STATE_INACTIVE is the correct state for a button that performs an action but doesn't have an on/off state.
            // It will appear white/grey (depending on theme) but not "highlighted/accented" like an active toggle.
            tile.state = if (isEnabled) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE

            tile.label = getString(R.string.tile_label)
            tile.icon = Icon.createWithResource(this, R.drawable.ic_lock_tile)

            tile.updateTile()
        }
    }

    private fun persistTileAdded(isAdded: Boolean) {
        getSharedPreferences(getString(R.string.shared_pref_name), MODE_PRIVATE)
            .edit { putBoolean(getString(R.string.quick_settings_tile_added), isAdded) }
    }
}
