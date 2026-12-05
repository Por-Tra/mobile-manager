package com.lucas.mobilemanager.ui.settings

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.lucas.mobilemanager.R
import com.lucas.mobilemanager.admin.MobileManagerAdminReceiver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun UninstallPreference(enabled: Boolean, viewModel: SettingsViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.uninstall_title), style = MaterialTheme.typography.titleMedium)
        if (!enabled) Text(stringResource(R.string.uninstall_locked), style = MaterialTheme.typography.bodySmall)
        if (failed) Text(stringResource(R.string.uninstall_failed), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled = enabled && !busy, onClick = { confirming = true }) {
            Text(stringResource(if (busy) R.string.uninstall_preparing else R.string.uninstall_action))
        }
    }
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(stringResource(R.string.uninstall_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.uninstall_message), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.uninstall_body))
            }
        },
        confirmButton = {
            Button(enabled = enabled && !busy, onClick = {
                confirming = false
                busy = true
                failed = false
                scope.launch {
                    try {
                        if (!viewModel.canUninstall() || !removeOwnAdmin(context)) {
                            failed = true
                            return@launch
                        }
                        val intent = Intent(Intent.ACTION_DELETE, "package:${context.packageName}".toUri())
                        failed = !viewModel.openUninstaller(intent, context::startActivity)
                    } catch (_: ActivityNotFoundException) {
                        failed = true
                    } catch (_: SecurityException) {
                        failed = true
                    } finally {
                        busy = false
                    }
                }
            }) { Text(stringResource(R.string.uninstall_continue)) }
        },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

private suspend fun removeOwnAdmin(context: Context): Boolean {
    val manager = context.getSystemService(DevicePolicyManager::class.java)
    val component = MobileManagerAdminReceiver.component(context)
    if (!manager.isAdminActive(component)) return true
    manager.removeActiveAdmin(component)
    repeat(20) {
        if (!manager.isAdminActive(component)) return true
        delay(100)
    }
    return !manager.isAdminActive(component)
}
