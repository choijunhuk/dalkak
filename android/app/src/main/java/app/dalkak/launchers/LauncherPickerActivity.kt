package app.dalkak.launchers

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import app.dalkak.DalkakApplication
import app.dalkak.R
import app.dalkak.engine.model.MacroDoc
import app.dalkak.ui.theme.DalkakTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Where a macro is chosen for a widget (the home screen starts it with the widget's configuration intent) or for the
 * tile (long press). Exported, so anything can start it: only the two intents of [pickerRequestOf] are accepted, a
 * widget id must belong to this app's own widget, and the macro that is stored must be one of the macros offered now.
 * It stores a macro id and name, and nothing else.
 */
class LauncherPickerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A widget is not added if the user backs out.
        setResult(RESULT_CANCELED)
        val request = requestOf(intent)
        if (request == null) {
            finish()
            return
        }
        enableEdgeToEdge()
        val runtime = (application as DalkakApplication).runtime
        val source = if (request is PickerRequest.Widget) LauncherSource.WIDGET else LauncherSource.TILE
        setContent {
            DalkakTheme {
                val snapshot by runtime.snapshot.collectAsState()
                PickerScreen(
                    title = getString(if (request is PickerRequest.Widget) R.string.launcher_pick_widget_title else R.string.launcher_pick_tile_title),
                    loading = snapshot.loading,
                    offered = launchables(snapshot.macros.map { it.document }, emptySet(), source),
                    onPick = { macroId -> pick(request, macroId, source) },
                )
            }
        }
    }

    // Extras another app sent can be damaged: [pickerRequestOf] checks the action first and reads only that action's extras, and refuses when a read throws.
    @Suppress("DEPRECATION")
    private fun requestOf(intent: Intent): PickerRequest? {
        val request = pickerRequestOf(
            action = intent.action,
            widgetId = { intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0) },
            tileComponent = {
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
                else intent.getParcelableExtra<ComponentName>(Intent.EXTRA_COMPONENT_NAME))?.flattenToShortString()
            },
            ownTile = ComponentName(this, LauncherTileService::class.java).flattenToShortString(),
        )
        if (request is PickerRequest.Widget) {
            // The id must be one of this app's widgets (the home screen has bound it before it starts this).
            val provider = AppWidgetManager.getInstance(this).getAppWidgetInfo(request.widgetId)?.provider
            if (provider?.className != LauncherWidgetProvider::class.java.name || provider.packageName != packageName) return null
        }
        return request
    }

    private var picked = false

    private fun pick(request: PickerRequest, macroId: String, source: LauncherSource) {
        if (picked) return
        val runtime = (application as DalkakApplication).runtime
        val offered = launchables(runtime.snapshot.value.macros.map { it.document }, emptySet(), source)
        val id = pickedMacroId(macroId, offered) ?: return
        val name = offered.first { it.metadata.id == id }.metadata.name
        picked = true
        val app = applicationContext
        // The preferences are written (and first read) from disk: off the main thread. The result is set after the widget is drawn.
        runtime.scope.launch(Dispatchers.IO) {
            when (request) {
                is PickerRequest.Widget -> {
                    runtime.launcherBindings.bindWidget(request.widgetId, id, name)
                    // Drawn before the host is told it is done, so it never shows an empty widget.
                    LauncherSurfaces.drawWidget(app, request.widgetId)
                }
                PickerRequest.Tile -> {
                    runtime.launcherBindings.bindTile(id, name)
                    LauncherSurfaces.refresh(app)
                }
            }
            runOnUiThread {
                if (request is PickerRequest.Widget) setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, request.widgetId))
                finish()
            }
        }
    }
}

@Composable
private fun PickerScreen(title: String, loading: Boolean, offered: List<MacroDoc>, onPick: (String) -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
            Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.CenterStart) {
                Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
            }
            when {
                loading -> Text(androidx.compose.ui.res.stringResource(R.string.launcher_pick_loading), style = MaterialTheme.typography.bodyMedium)
                offered.isEmpty() -> Text(androidx.compose.ui.res.stringResource(R.string.launcher_pick_empty), style = MaterialTheme.typography.bodyMedium)
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(offered, key = { it.metadata.id }) { doc ->
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                .clickable(role = Role.Button) { onPick(doc.metadata.id) },
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.Center) {
                                Text(doc.metadata.name, style = MaterialTheme.typography.titleMedium)
                                doc.metadata.description?.takeIf { it.isNotBlank() }?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
