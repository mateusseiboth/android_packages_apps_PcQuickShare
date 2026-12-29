// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pcquickshare.ui

import android.content.Context
import android.os.Bundle
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.lineageos.pcquickshare.QuickShare
import org.lineageos.pcquickshare.R
import org.lineageos.pcquickshare.core.Availability
import org.lineageos.pcquickshare.core.Visibility
import org.lineageos.pcquickshare.service.QuickShareService

/** Quick Share's window: who can see this computer, and "Send files". */
class MainActivity : ComponentActivity() {
    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) startActivity(SendActivity.buildIntent(this, uris))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val isAllowed = Availability.isAllowed(this)
        setContent {
            QuickShareTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (isAllowed) MainScreen(onSendFiles = { pickFiles.launch(arrayOf("*/*")) }) else GoogleQuickShareNote()
                }
            }
        }
    }
}

@Composable
private fun MainScreen(onSendFiles: () -> Unit) {
    val context = LocalContext.current
    val visibleUntil = rememberVisibleUntil(context)
    val isVisible = visibleUntil > System.currentTimeMillis()
    Column(modifier = Modifier.padding(24.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.device_name, QuickShare.endpoint.name), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.visibility_title), style = MaterialTheme.typography.titleMedium)
        VisibilityOption(stringResource(R.string.visibility_off), isSelected = !isVisible) { setVisible(context, false) }
        VisibilityOption(stringResource(R.string.visibility_everyone), isSelected = isVisible) { setVisible(context, true) }
        if (isVisible) {
            val time = DateFormat.getTimeFormat(context).format(visibleUntil)
            Text(stringResource(R.string.visible_until, time), style = MaterialTheme.typography.bodyMedium)
        }
        Button(onClick = onSendFiles) { Text(stringResource(R.string.send_files)) }
    }
}

@Composable
private fun VisibilityOption(label: String, isSelected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = isSelected, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isSelected, onClick = onSelect)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun GoogleQuickShareNote() {
    Column(modifier = Modifier.padding(24.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.use_google_quick_share), style = MaterialTheme.typography.bodyLarge)
    }
}

/** The visibility end, kept current by the secure setting and a tick that notices it ran out. */
@Composable
private fun rememberVisibleUntil(context: Context): Long {
    var visibleUntil by remember { mutableLongStateOf(Visibility.visibleUntil(context.contentResolver)) }
    DisposableEffect(Unit) {
        val stop = Visibility.observe(context.contentResolver) { visibleUntil = Visibility.visibleUntil(context.contentResolver) }
        onDispose { stop() }
    }
    LaunchedEffect(visibleUntil) {
        val left = visibleUntil - System.currentTimeMillis()
        if (left <= 0) return@LaunchedEffect
        delay(left)
        visibleUntil = Visibility.visibleUntil(context.contentResolver).takeIf { it > System.currentTimeMillis() } ?: 0L
    }
    return visibleUntil
}

private fun setVisible(context: Context, isVisible: Boolean) {
    val resolver = context.contentResolver
    if (isVisible) Visibility.showForTenMinutes(resolver) else Visibility.hide(resolver)
    QuickShareService.refresh(context)
}

