package app.dalkak.launchers

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.dalkak.DalkakApplication
import app.dalkak.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * The quick settings tile: one macro, pressed to run. Exported with the permission only the system holds
 * (`BIND_QUICK_SETTINGS_TILE`), as the documentation says. Which macro is chosen in [LauncherPickerActivity]
 * (long press, or the press while none is chosen).
 */
class LauncherTileService : TileService() {
    private val runtime get() = (applicationContext as DalkakApplication).runtime
    private val main = Handler(Looper.getMainLooper())

    override fun onTileAdded() = draw()

    override fun onStartListening() {
        active = this
        draw()
    }

    override fun onStopListening() {
        if (active === this) active = null
    }

    override fun onClick() {
        // The binding is read from disk: off the main thread, then back for what must run on it.
        runtime.scope.launch(Dispatchers.IO) {
            val macroId = runtime.launcherBindings.tileMacro()
            val state = runtime.launcherStateOf(macroId, LauncherSource.TILE)
            main.post {
                // Nothing chosen, or the macro is gone: the press asks for a choice instead.
                val action: () -> Unit = if (macroId == null || state == LauncherState.Missing) {
                    { openPicker() }
                } else {
                    { tap(macroId) }
                }
                // A run may do things a locked phone should not allow: ask to unlock first.
                if (isLocked) unlockAndRun(action) else action()
            }
        }
    }

    private fun tap(macroId: String) {
        qsTile?.apply { this.state = Tile.STATE_ACTIVE; updateTile() }
        val app = applicationContext
        runtime.scope.launch(Dispatchers.IO) {
            try {
                runtime.tapLauncher(macroId, LauncherSource.TILE)
            } finally {
                LauncherSurfaces.refresh(app)
            }
        }
    }

    // The Intent form is only used below API 34, where the PendingIntent form does not exist.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openPicker() {
        val intent = Intent(ACTION_TILE_PREFERENCES).setClass(this, LauncherPickerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    /** The binding is read from disk off the main thread; the tile is drawn on it from the value read. */
    private fun draw() {
        runtime.scope.launch(Dispatchers.IO) {
            val bindings = runtime.launcherBindings
            val macroId = bindings.tileMacro()
            // Null: the macros are not read yet; the remembered name stands in.
            val state = runtime.launcherStateOf(macroId, LauncherSource.TILE)
                ?: if (macroId == null) LauncherState.Unset else LauncherState.Ready(bindings.tileName().orEmpty(), false, null)
            main.post { render(state) }
        }
    }

    private fun render(state: LauncherState) {
        val tile = qsTile ?: return
        when (state) {
            LauncherState.Unset -> show(tile, getString(R.string.tile_pick), Tile.STATE_INACTIVE, null)
            LauncherState.Missing -> show(tile, getString(R.string.tile_missing), Tile.STATE_INACTIVE, getString(R.string.tile_pick))
            is LauncherState.Ready -> show(
                tile, state.name.ifEmpty { getString(R.string.tile_label) },
                if (state.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE,
                if (state.running) getString(R.string.tile_running) else LauncherSurfaces.statusText(this, state.last, false, state.refused),
            )
        }
    }

    private fun show(tile: Tile, label: String, state: Int, subtitle: String?) {
        tile.label = label
        tile.state = state
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = subtitle
        tile.updateTile()
    }

    companion object {
        @Volatile private var active: LauncherTileService? = null

        /** Draws the tile again: at once when it is listening, else when the system next binds it. */
        fun refresh(context: Context) {
            val listening = active
            if (listening != null) {
                listening.draw()
            } else {
                requestListeningState(context, ComponentName(context, LauncherTileService::class.java))
            }
        }
    }
}
