package app.dalkak

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.os.Bundle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import app.dalkak.actions.HttpRequestHandler
import app.dalkak.engine.validate.MacroValidator
import app.dalkak.engine.validate.Severity
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class M2bInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = runCatching {
            verifyRegexes()
            verifySaveOutlivesEditor()
            verifyPermissionDeferralDoesNotSetAsked()
            verifyPatchIsSentOnAndroid()
        }
        val status = Bundle().apply {
            putString("stream", result.fold(
                onSuccess = { "\nPASS: Android regexes, cancelled editor save, notification permission deferral, HTTP PATCH\n" },
                onFailure = { "\n${it.stackTraceToString()}\n" },
            ))
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, status)
    }

    private fun verifyRegexes() {
        Class.forName("app.dalkak.ui.screens.RunScreensKt", true, targetContext.classLoader)
        val yaml = """
            dalkak: 1
            id: regex-check
            name: Android regex check
            version: 1.0.0
            vars: { level: { type: integer, default: 10 } }
            when: [{ manual: {} }]
            if: [{ battery.above: { percent: '{{ vars.level }}' } }]
            do: [{ log: { message: ok } }]
        """.trimIndent()
        check(MacroValidator.validate(yaml).none { it.severity == Severity.ERROR })
    }

    private fun verifySaveOutlivesEditor() = runBlocking {
        val application = targetContext.applicationContext as Application
        val viewModels = ViewModelStore()
        val state = withContext(Dispatchers.Main) {
            ViewModelProvider(viewModels, ViewModelProvider.AndroidViewModelFactory.getInstance(application))[DalkakState::class.java]
        }
        val id = "rotation-${UUID.randomUUID()}"
        try {
            withTimeout(5_000) { state.snapshot.first { !it.loading } }
            val yaml = """
                dalkak: 1
                id: $id
                name: Rotation save check
                version: 1.0.0
                when: [{ manual: {} }]
                do: [{ log: { message: saved } }]
            """.trimIndent()
            withContext(Dispatchers.Main) {
                val caller = launch(start = CoroutineStart.UNDISPATCHED) {
                    state.save("test-editor", yaml, previousId = null)
                }
                caller.cancel()
            }
            val snapshot = withTimeout(5_000) { state.snapshot.first { it.savedEditorIds["test-editor"] == id } }
            check(snapshot.macros.single { it.document.metadata.id == id }.yaml == yaml)
            check(application.filesDir.resolve("macros/$id.yaml").readText() == yaml)
        } finally {
            withContext(Dispatchers.Main) { viewModels.clear() }
            application.filesDir.resolve("macros/$id.yaml").delete()
        }
    }

    private fun verifyPermissionDeferralDoesNotSetAsked() = runBlocking {
        val app = targetContext.applicationContext as Application
        val preferences = app.getSharedPreferences("run_ui", Application.MODE_PRIVATE)
        val key = "asked_notifications"
        val previous = preferences.getBoolean(key, false).takeIf { preferences.contains(key) }
        val viewModels = ViewModelStore()
        try {
            preferences.edit().remove(key).apply()
            withContext(Dispatchers.Main) {
                val state = ViewModelProvider(viewModels, ViewModelProvider.AndroidViewModelFactory.getInstance(app))[DalkakState::class.java]
                state.deferNotificationPermission()
                check(!preferences.contains(key))
                state.notificationPermissionResult()
                check(preferences.getBoolean(key, false))
            }
        } finally {
            withContext(Dispatchers.Main) { viewModels.clear() }
            preferences.edit().apply {
                if (previous == null) remove(key) else putBoolean(key, previous)
            }.apply()
        }
    }

    private fun verifyPatchIsSentOnAndroid() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 3_000
            val received = async(Dispatchers.IO) {
                server.accept().use { client ->
                    client.soTimeout = 3_000
                    val request = client.getInputStream().bufferedReader()
                    val requestLine = request.readLine()
                    while (!request.readLine().isNullOrEmpty()) Unit
                    client.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    requestLine
                }
            }
            val result = HttpRequestHandler("invalid URL", "request failed", "invalid method body").execute(
                "http.request",
                mapOf("url" to "http://127.0.0.1:${server.localPort}/patch", "method" to "PATCH", "timeout" to 3_000L),
            )
            check(received.await()?.startsWith("PATCH /patch HTTP/") == true)
            check(result["status"] == 204)
        }
    }
}
