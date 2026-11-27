package app.dalkak.launchers

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Which macro each widget and the tile point at. The name is kept too, so a widget drawn before the macros are
 * read (a cold start from a press) still shows the right name. Only ids and names of macros: no run content.
 */
class LauncherBindings(private val prefs: SharedPreferences) {
    fun widgetMacro(widgetId: Int): String? = prefs.getString("widget.$widgetId.macro", null)

    fun widgetName(widgetId: Int): String? = prefs.getString("widget.$widgetId.name", null)

    fun bindWidget(widgetId: Int, macroId: String, name: String) = prefs.edit {
        putString("widget.$widgetId.macro", macroId)
        putString("widget.$widgetId.name", name)
    }

    fun forgetWidget(widgetId: Int) = prefs.edit {
        remove("widget.$widgetId.macro")
        remove("widget.$widgetId.name")
    }

    /**
     * The macro was deleted: every widget and the tile that pointed at it point at nothing from now on. A macro made
     * again under the same id is another macro, and no old widget may run it.
     */
    fun forgetMacro(macroId: String) = prefs.edit {
        prefs.all.forEach { (key, value) ->
            if (value != macroId) return@forEach
            if (key == "tile.macro") {
                remove("tile.macro")
                remove("tile.name")
            } else if (key.startsWith("widget.") && key.endsWith(".macro")) {
                remove(key)
                remove(key.removeSuffix(".macro") + ".name")
            }
        }
    }

    fun tileMacro(): String? = prefs.getString("tile.macro", null)

    fun tileName(): String? = prefs.getString("tile.name", null)

    fun bindTile(macroId: String, name: String) = prefs.edit {
        putString("tile.macro", macroId)
        putString("tile.name", name)
    }
}
