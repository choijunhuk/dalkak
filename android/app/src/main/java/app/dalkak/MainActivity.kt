package app.dalkak

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import app.dalkak.ui.DalkakApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { DalkakApp(state) }
    }

    private val state by lazy { ViewModelProvider(this)[DalkakState::class.java] }

    // The status check reads device settings, so look again when the user comes back from them. Coming to
    // the foreground is also the moment Android lets a stopped service start again.
    override fun onResume() {
        super.onResume()
        state.syncTriggers()
    }
}
