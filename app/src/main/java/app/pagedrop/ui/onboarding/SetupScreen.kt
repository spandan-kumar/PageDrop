package app.pagedrop.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import app.pagedrop.transfer.discovery.DiscoveredDevice
import app.pagedrop.ui.components.posterBackground
import app.pagedrop.ui.connection.ConnectionFields
import app.pagedrop.ui.shell.HairlineCard
import app.pagedrop.ui.shell.InkButton
import app.pagedrop.ui.shell.OutlineButton
import app.pagedrop.ui.shell.ResultBanner
import kotlinx.coroutines.launch

/** What "Nothing found" after a scan says: the usual reasons a Kindle on the same Wi-Fi doesn't show up. */
internal const val NOTHING_FOUND_HELP =
    "Nothing found. Check that KOReader is open with its SSH server on (Tools cog > Network > SSH server) and the " +
        "Kindle's screen is on: its Wi-Fi sleeps when the screen is off. Guest Wi-Fi, or a router setting called " +
        "\"client isolation\", also keeps devices from seeing each other. You can type the address below instead."

/**
 * "Connect your Kindle". Shown on first run (with "Set up later") and reused from the
 * Library's "Kindle not connected" banner (with a back arrow, [canGoBack] = true).
 */
@Composable
fun SetupScreen(
    modifier: Modifier = Modifier,
    canGoBack: Boolean = false,
    onBack: () -> Unit = {},
    onDone: () -> Unit,
    onSkip: () -> Unit,
    onOpenKindleReady: () -> Unit = {},
    viewModel: SetupViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsState()
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    val stepOneY = remember { intArrayOf(0) }

    LaunchedEffect(state.saved) { if (state.saved) onDone() }

    // Same poster background as the other screens: follows light/dark mode and keeps text readable.
    Box(modifier.fillMaxSize().posterBackground()) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(scroll)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (canGoBack) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = MaterialTheme.colorScheme.onBackground)
                }
            } else {
                Spacer(Modifier.height(24.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("PageDrop", style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.onBackground)
                Text(
                    "Connect your Kindle",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            HairlineCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Before you start", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "PageDrop sends books over Wi-Fi to a jailbroken Kindle with KOReader. On the Kindle:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ChecklistItem(1, "KOReader is open, and the Kindle is on the same Wi-Fi as this phone.")
                    ChecklistItem(2, "In KOReader, Tools (cog icon) → Network → SSH server is switched on.")
                    ChecklistItem(3, "\"Login without password\" is ticked in that same menu, or you know the password.")
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlineButton("Not jailbroken yet", onOpenKindleReady, Modifier.weight(1f))
                        InkButton(
                            "KOReader is ready",
                            {
                                viewModel.findMyKindle()
                                scope.launch { scroll.animateScrollTo(stepOneY[0]) }
                            },
                            Modifier.weight(1f)
                        )
                    }
                }
            }

            HairlineCard(Modifier.fillMaxWidth().onGloballyPositioned { stepOneY[0] = it.positionInParent().y.toInt() }) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Step 1 · Find your Kindle", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "PageDrop checks your Wi-Fi network for a Kindle running KOReader.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.isScanning) {
                        OutlineButton("Stop scanning", viewModel::stopScan, Modifier.fillMaxWidth())
                        LinearProgressIndicator(
                            progress = { state.scanProgress },
                            modifier = Modifier.fillMaxWidth(),
                            trackColor = MaterialTheme.colorScheme.outlineVariant
                        )
                    } else {
                        InkButton("Find my Kindle", viewModel::findMyKindle, Modifier.fillMaxWidth())
                    }
                    state.scanError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    state.devices.forEach { device ->
                        DeviceRow(device, selected = device.host == state.host && device.port.toString() == state.port) {
                            viewModel.pick(device)
                        }
                    }
                    if (state.scanFinished && state.devices.isEmpty()) {
                        Text(
                            NOTHING_FOUND_HELP,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            HairlineCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Step 2 · Check the details", style = MaterialTheme.typography.titleMedium)
                    ConnectionFields(
                        host = state.host,
                        port = state.port,
                        username = state.username,
                        password = state.password,
                        onHostChange = viewModel::updateHost,
                        onPortChange = viewModel::updatePort,
                        onUsernameChange = viewModel::updateUsername,
                        onPasswordChange = viewModel::updatePassword
                    )
                    OutlineButton(
                        if (state.isTesting) "Testing..." else "Test connection",
                        viewModel::testConnection,
                        Modifier.fillMaxWidth(),
                        enabled = !state.isTesting && !state.isSaving && state.canSave
                    )
                    when (state.testSuccess) {
                        true -> ResultBanner(true, "Connected", "PageDrop can reach your Kindle. Tap Save to continue.")
                        false -> ResultBanner(false, state.testHint?.title ?: "Couldn't connect", state.testHint?.fix)
                        null -> {}
                    }
                }
            }

            InkButton(
                if (state.isSaving) "Checking the connection..." else "Save",
                onClick = viewModel::saveChecked,
                modifier = Modifier.fillMaxWidth(),
                enabled = state.canSave && !state.isSaving && !state.isTesting
            )
            if (!canGoBack) {
                TextButton(
                    onClick = { viewModel.skip(); onSkip() },
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) { Text("Set up later", color = MaterialTheme.colorScheme.onBackground) }
            }
        }
    }

    state.saveProblem?.let { hint ->
        AlertDialog(
            onDismissRequest = viewModel::fixIt,
            shape = MaterialTheme.shapes.small,
            title = { Text(hint.title) },
            text = {
                Text(
                    "${hint.fix}\n\nYou can also save now and connect later, for example when the Kindle is awake."
                )
            },
            confirmButton = { TextButton(onClick = viewModel::fixIt) { Text("Fix it") } },
            dismissButton = { TextButton(onClick = viewModel::saveAnyway) { Text("Save anyway") } },
        )
    }
}

@Composable
private fun ChecklistItem(number: Int, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$number.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(20.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DeviceRow(device: DiscoveredDevice, selected: Boolean, onClick: () -> Unit) {
    HairlineCard(
        Modifier.fillMaxWidth(),
        onClick = onClick,
        containerColor = if (selected) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("${device.host}:${device.port}", style = MaterialTheme.typography.titleSmall)
                Text(
                    if (device.looksLikeKindle) "Looks like a Kindle" else device.banner.ifBlank { "SSH server" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(if (selected) "Selected" else "Use this", style = MaterialTheme.typography.labelMedium)
        }
    }
}
