package dev.fit3.koreader

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Quick Settings Tile to toggle the Fit3 KOReader BLE bridge on/off in one tap.
 * Keeps battery usage at 0% whenever the user is not reading.
 */
class KoReaderTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val ui = BridgeState.state.value
        if (ui.serviceRunning) {
            KoReaderBridgeService.stop(this)
            updateTile(active = false, subtitle = "Đã tắt")
            return
        }

        val cfg = AppPrefs.load(this)
        val hasBtPerm = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

        if (cfg.deviceAddress.isBlank() || !hasBtPerm) {
            openMainActivity()
            return
        }

        KoReaderBridgeService.start(this, cfg.deviceAddress)
        updateTile(active = true, subtitle = "Đang kết nối...")
    }

    private fun syncTile() {
        val ui = BridgeState.state.value
        val subtitle = when {
            !ui.serviceRunning -> "Đã tắt"
            ui.bleConnected -> "Đang nghe Fit3"
            else -> "Đang kết nối..."
        }
        updateTile(active = ui.serviceRunning, subtitle = subtitle)
    }

    private fun updateTile(active: Boolean, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Fit3 KOReader"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_koreader)
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun requestRefresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, KoReaderTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
