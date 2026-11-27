package app.dalkak

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import app.dalkak.outbox.AndroidAlertPoster
import app.dalkak.outbox.openRequestOf
import app.dalkak.ui.DalkakApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        readOpenRequest(intent)
        setContent { DalkakApp(state) }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readOpenRequest(intent)
    }

    /** A failure notification names the run to open. */
    private fun readOpenRequest(intent: android.content.Intent?) {
        val macro = intent?.getStringExtra(AndroidAlertPoster.EXTRA_MACRO) ?: return
        val run = intent.getStringExtra(AndroidAlertPoster.EXTRA_RUN) ?: return
        intent.removeExtra(AndroidAlertPoster.EXTRA_MACRO)
        intent.removeExtra(AndroidAlertPoster.EXTRA_RUN)
        // Another app can send this activity anything: an id of a wrong shape is dropped here, before it is a path.
        state.openRunRequest.value = openRequestOf(macro, run) ?: return
    }

    private val state by lazy { ViewModelProvider(this)[DalkakState::class.java] }

    // The status check reads device settings, so look again when the user comes back from them. Coming to
    // the foreground is also the moment Android lets a stopped service start again.
    override fun onResume() {
        super.onResume()
        state.syncTriggers()
    }
}
