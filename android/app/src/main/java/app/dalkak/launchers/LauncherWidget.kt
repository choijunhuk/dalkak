package app.dalkak.launchers

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import app.dalkak.DalkakApplication
import app.dalkak.MainActivity
import app.dalkak.R
import app.dalkak.engine.run.RunStatus
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The home screen widget: one macro, its name and its last result. Not exported: the system's widget broadcasts come
 * from the system process, which a component that is not exported accepts (the Views widget sample of the
 * Android documentation declares it so). The pick is made in [LauncherPickerActivity].
 */
class LauncherWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        LauncherSurfaces.refresh(context)
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        val bindings = (context.applicationContext as DalkakApplication).runtime.launcherBindings
        appWidgetIds.forEach(bindings::forgetWidget)
    }
}

/**
 * A press on the widget. Not exported: only the pending intent this app puts on the widget reaches it, and it is
 * immutable. The macro is read from the widget's own binding, never from the intent. The broadcast is held
 * ([goAsync]) until the firing is accepted in the ledger, and the ledger is written off the main thread.
 */
class LauncherTapReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LauncherSurfaces.ACTION_TAP) return
        val widgetId = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0).takeIf { it > 0 } ?: return
        val runtime = (context.applicationContext as DalkakApplication).runtime
        // At once, before anything is read from disk: the user sees the press.
        LauncherSurfaces.drawWidget(context.applicationContext, widgetId, forceRunning = true)
        val pending = goAsync()
        val finished = AtomicBoolean()
        val finish = { if (finished.compareAndSet(false, true)) pending.finish() }
        // A broadcast held for long is an "application not responding".
        Handler(Looper.getMainLooper()).postDelayed(finish, HOLD_MILLIS)
        runtime.scope.launch(Dispatchers.IO) {
            try {
                val macroId = runtime.launcherBindings.widgetMacro(widgetId)
                if (macroId != null) withTimeoutOrNull(HOLD_MILLIS) { runtime.tapLauncher(macroId, LauncherSource.WIDGET) }
            } finally {
                LauncherSurfaces.refresh(context.applicationContext)
                finish()
            }
        }
    }

    private companion object {
        const val HOLD_MILLIS = 9_000L
    }
}

/** Draws the widgets and the tile from what the runtime knows. */
object LauncherSurfaces {
    const val ACTION_TAP = "app.dalkak.action.LAUNCHER_TAP"

    /** Draws every widget and asks the tile to draw itself. Safe from any thread. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        manager.getAppWidgetIds(ComponentName(app, LauncherWidgetProvider::class.java)).forEach { drawWidget(app, it) }
        LauncherTileService.refresh(app)
    }

    fun drawWidget(app: Context, widgetId: Int, forceRunning: Boolean = false) {
        val runtime = (app.applicationContext as DalkakApplication).runtime
        val bindings = runtime.launcherBindings
        val macroId = bindings.widgetMacro(widgetId)
        val state = runtime.launcherStateOf(macroId, LauncherSource.WIDGET)
        // The macros are not read yet (a press started the process): the remembered name stands in.
        val shown = state ?: if (macroId == null) LauncherState.Unset else LauncherState.Ready(bindings.widgetName(widgetId).orEmpty(), false, null)
        if (shown is LauncherState.Ready && state != null && shown.name != bindings.widgetName(widgetId)) {
            bindings.bindWidget(widgetId, macroId!!, shown.name)
        }
        AppWidgetManager.getInstance(app).updateAppWidget(widgetId, views(app, widgetId, shown, forceRunning))
    }

    private fun views(context: Context, widgetId: Int, state: LauncherState, forceRunning: Boolean): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.launcher_widget)
        when (state) {
            is LauncherState.Ready -> {
                val status = statusText(context, state.last, state.running || forceRunning)
                views.setTextViewText(R.id.widget_name, state.name)
                views.setTextViewText(R.id.widget_status, status)
                views.setContentDescription(R.id.widget_root, context.getString(R.string.widget_cd_ready, state.name, status))
                views.setOnClickPendingIntent(R.id.widget_root, tapIntent(context, widgetId))
            }
            LauncherState.Missing, LauncherState.Unset -> {
                views.setTextViewText(R.id.widget_name, context.getString(R.string.widget_missing))
                views.setTextViewText(R.id.widget_status, context.getString(R.string.widget_missing_hint))
                views.setContentDescription(R.id.widget_root, context.getString(R.string.widget_cd_missing))
                views.setOnClickPendingIntent(R.id.widget_root, openAppIntent(context))
            }
        }
        return views
    }

    internal fun statusText(context: Context, last: LastRun?, running: Boolean): String = when {
        running -> context.getString(R.string.widget_running)
        last == null -> context.getString(R.string.widget_never_run)
        else -> {
            val word = when {
                last.kind == app.dalkak.store.RunKind.DROPPED -> context.getString(R.string.run_kind_dropped)
                last.kind == app.dalkak.store.RunKind.INTERRUPTED -> context.getString(R.string.run_kind_interrupted)
                last.kind == app.dalkak.store.RunKind.NOT_STARTED -> context.getString(R.string.run_kind_not_started)
                last.kind == app.dalkak.store.RunKind.MISSED -> context.getString(R.string.run_kind_missed)
                else -> context.getString(
                    when (last.status) {
                        RunStatus.SUCCESS -> R.string.run_status_success
                        RunStatus.FAILED -> R.string.run_status_failed
                        RunStatus.SKIPPED -> R.string.run_status_skipped
                        RunStatus.CANCELLED -> R.string.run_status_cancelled
                    },
                )
            }
            context.getString(if (last.succeeded) R.string.widget_last_ok else R.string.widget_last_bad, word, ago(context, last.endedAt))
        }
    }

    private fun ago(context: Context, endedAt: Instant): String {
        val minutes = Duration.between(endedAt, Instant.now()).toMinutes().coerceAtLeast(0)
        return when {
            minutes < 1 -> context.getString(R.string.run_relative_now)
            minutes < 60 -> context.getString(R.string.run_relative_minutes, minutes)
            minutes < 1_440 -> context.getString(R.string.run_relative_hours, minutes / 60)
            else -> context.getString(R.string.run_relative_days, minutes / 1_440)
        }
    }

    /** Explicit, immutable, and different for each widget (the data differs; the extras do not make two intents differ). */
    private fun tapIntent(context: Context, widgetId: Int): PendingIntent {
        val intent = Intent(context, LauncherTapReceiver::class.java)
            .setAction(ACTION_TAP)
            .setData(Uri.parse("dalkak-launcher://widget/$widgetId"))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        return PendingIntent.getBroadcast(context, widgetId, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    internal fun openAppIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
}
