package today.siteblock.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import today.siteblock.android.sync.SyncRunner
import today.siteblock.android.sync.SyncStatus
import today.siteblock.core.sync.SyncConfig

/** "nell sync": project id, Web API key, the device password (typed once, never stored), and status. */
@Composable
fun SyncScreen(status: SyncStatus, runner: SyncRunner, onBack: () -> Unit) {
    var projectId by remember { mutableStateOf(status.config.projectId) }
    var apiKey by remember { mutableStateOf(status.config.apiKey) }
    // Plain remember (not rememberSaveable): the password never goes into saved instance state.
    var password by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("nell sync", style = MaterialTheme.typography.headlineSmall)
        Text(
            "While signed in, sends only app and website totals per hour. Nothing is counted before you sign in, and " +
                "signing out deletes what wasn't sent. nell can add blocks, turn blocking on and run focus windows you " +
                "approved. It can never remove anything: that still takes the wait and your PIN.",
        )
        OutlinedTextField(projectId, { projectId = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Firebase project id") }, singleLine = true)
        OutlinedTextField(apiKey, { apiKey = it.trim() }, Modifier.fillMaxWidth(), label = { Text("Web API key") }, singleLine = true)
        if (!status.signedIn) {
            OutlinedTextField(
                password, { password = it }, Modifier.fillMaxWidth(),
                label = { Text("Device password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                // A password keyboard doesn't learn or suggest what is typed.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Button(
                enabled = !status.busy && password.isNotEmpty(),
                onClick = {
                    val typed = password
                    password = ""
                    scope.launch { runner.signIn(projectId, apiKey, typed) }
                },
            ) { Text("Sign in") }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !status.busy, onClick = { scope.launch { runner.syncNow(forceUsage = true) } }) { Text("Sync now") }
                OutlinedButton(onClick = { runner.signOut() }) { Text("Sign out") }
            }
        }
        Text(statusText(status), color = if (status.lastError != null) MaterialTheme.colorScheme.error else Color.Unspecified)
        TextButton(onClick = onBack) { Text("Back") }
    }
}

private fun statusText(status: SyncStatus): String = when {
    status.lastError != null -> status.lastError
    !status.signedIn -> "Not signed in. Login: ${SyncConfig.EMAIL}"
    status.lastSyncAt == null -> "Signed in. Waiting for the first sync."
    else -> "Last synced ${Format.clock(status.lastSyncAt)}."
}
