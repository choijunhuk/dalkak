package app.dalkak.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.dalkak.R
import kotlinx.coroutines.launch

private enum class Step { EMAIL, CODE }

/**
 * 설정 → 계정. 익명 계정에 이메일을 붙이고(메일로 온 6자리 코드), 연결된 이메일을 그대로 보여 주고, 계정을 지운다.
 * 계정 삭제는 결과를 설명하는 확인 두 번을 거친다.
 */
@Composable
fun AccountScreen(
    configured: Boolean,
    readEmail: () -> String?,
    requestCode: suspend (String) -> Unit,
    confirmCode: suspend (String, String) -> Unit,
    deleteAccount: suspend () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var linked by remember { mutableStateOf(readEmail()) }
    var step by remember { mutableStateOf(Step.EMAIL) }
    var email by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var confirm by remember { mutableStateOf(0) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.editor_back)) }
        Text(stringResource(R.string.account_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        if (!configured) {
            Text(stringResource(R.string.account_not_connected))
            return@Column
        }
        val current = linked
        if (current != null) {
            Text(stringResource(R.string.account_linked_title), style = MaterialTheme.typography.titleSmall)
            // The user's own screen: the address is shown whole.
            Text(current, style = MaterialTheme.typography.bodyLarge)
            notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
            OutlinedButton(
                onClick = { confirm = 1 },
                enabled = !busy,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(stringResource(R.string.account_delete)) }
        } else {
            Text(stringResource(R.string.account_anonymous), style = MaterialTheme.typography.bodyMedium)
            notice?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.primary) }
            if (step == Step.EMAIL) {
                OutlinedTextField(
                    value = email, onValueChange = { email = it }, singleLine = true, enabled = !busy,
                    label = { Text(stringResource(R.string.account_email_label)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            error = marketFailure { requestCode(email) }
                            if (error == null) {
                                step = Step.CODE
                                notice = null
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && email.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.account_send_code)) }
            } else {
                Text(stringResource(R.string.account_code_sent, email.trim()))
                OutlinedTextField(
                    value = code, onValueChange = { code = it.filter(Char::isDigit).take(6) }, singleLine = true, enabled = !busy,
                    label = { Text(stringResource(R.string.account_code_label)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            error = marketFailure { confirmCode(email, code) }
                            if (error == null) {
                                linked = readEmail()
                                notice = R.string.account_linked_done
                                code = ""
                                step = Step.EMAIL
                            }
                            busy = false
                        }
                    },
                    enabled = !busy && code.length == 6,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.account_confirm)) }
                TextButton(onClick = { step = Step.EMAIL; code = ""; error = null }, enabled = !busy) {
                    Text(stringResource(R.string.account_other_email))
                }
            }
        }
        error?.let { Text(stringResource(marketErrorText(it)), color = MaterialTheme.colorScheme.error) }
    }

    if (confirm == 1) {
        AlertDialog(
            onDismissRequest = { confirm = 0 },
            title = { Text(stringResource(R.string.account_delete_title)) },
            text = { Text(stringResource(R.string.account_delete_body)) },
            confirmButton = { TextButton(onClick = { confirm = 2 }) { Text(stringResource(R.string.account_delete_continue)) } },
            dismissButton = { TextButton(onClick = { confirm = 0 }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
    if (confirm == 2) {
        AlertDialog(
            onDismissRequest = { confirm = 0 },
            title = { Text(stringResource(R.string.account_delete_final_title)) },
            text = { Text(stringResource(R.string.account_delete_final_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = 0
                    busy = true
                    error = null
                    scope.launch {
                        error = marketFailure { deleteAccount() }
                        if (error == null) {
                            linked = readEmail()
                            notice = R.string.account_deleted
                            step = Step.EMAIL
                        }
                        busy = false
                    }
                }) { Text(stringResource(R.string.account_delete_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = 0 }) { Text(stringResource(R.string.editor_cancel)) } },
        )
    }
}
