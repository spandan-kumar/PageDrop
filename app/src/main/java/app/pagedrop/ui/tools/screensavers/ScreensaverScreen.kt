package app.pagedrop.ui.tools.screensavers

import androidx.compose.ui.graphics.Color
import app.pagedrop.ui.components.posterBackground
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import app.pagedrop.tools.screensavers.KindleModelRegistry
import app.pagedrop.ui.shell.HairlineCard
import app.pagedrop.ui.tools.ExtrasErrors
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalUriHandler

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreensaverScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
    viewModel: ScreensaverViewModel = hiltViewModel()
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    var modelDropdownExpanded by remember { mutableStateOf(false) }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { viewModel.pickImage(context, it) }
    }

    Scaffold(
        modifier = modifier.posterBackground(),
        topBar = {
            TopAppBar(
                title = { Text("Screensavers") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        },
        containerColor = Color.Transparent
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Pick a picture and your Kindle model. PageDrop crops it, resizes it and makes it grayscale, " +
                    "then puts it in the screensaver folder on your Kindle.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HackStatusCard(
                status = state.hackStatus,
                onCheckAgain = viewModel::checkKindle,
                onOpenGuide = { uriHandler.openUri(SCREENSAVER_GUIDE_URL) }
            )

            OutlinedButton(
                onClick = { imagePicker.launch("image/*") },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Image, null)
                Spacer(Modifier.width(8.dp))
                Text("Choose Image")
            }

            state.sourceUri?.let {
                AsyncImage(
                    model = it,
                    contentDescription = "Selected image",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp),
                    contentScale = ContentScale.Fit
                )
            }

            // Model selector
            Box {
                OutlinedButton(
                    onClick = { modelDropdownExpanded = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(state.selectedModel?.name ?: "Choose your Kindle model")
                }
                DropdownMenu(
                    expanded = modelDropdownExpanded,
                    onDismissRequest = { modelDropdownExpanded = false }
                ) {
                    KindleModelRegistry.models.forEach { model ->
                        DropdownMenuItem(
                            text = { Text("${model.name} (${model.width}×${model.height})") },
                            onClick = {
                                viewModel.selectModel(model)
                                modelDropdownExpanded = false
                            }
                        )
                    }
                }
            }

            if (state.imageBytes != null && state.selectedModel == null) {
                Text(
                    text = "Choose your Kindle model so the picture fits its screen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            state.processedImage?.let { processed ->
                Text(
                    text = "Ready: ${processed.originalWidth}×${processed.originalHeight} → ${processed.width}×${processed.height} grayscale",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Button(
                onClick = { viewModel.uploadScreensaver() },
                enabled = state.canUpload,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                if (state.isUploading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Uploading...")
                } else {
                    Text("Upload to Kindle")
                }
            }

            state.error?.let { error ->
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            state.uploadSuccess?.let {
                Text(
                    text = "✓ Uploaded $it",
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

private const val SCREENSAVER_GUIDE_URL = "https://kindlemodding.org/"

/** Result of looking for the screensaver hack's folder; upload stays off unless it's [HackStatus.Installed]. */
@Composable
private fun HackStatusCard(
    status: ScreensaverViewModel.HackStatus,
    onCheckAgain: () -> Unit,
    onOpenGuide: () -> Unit
) {
    when (status) {
        ScreensaverViewModel.HackStatus.Installed -> return
        ScreensaverViewModel.HackStatus.Checking -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("Checking your Kindle…", style = MaterialTheme.typography.bodySmall)
        }
        else -> HairlineCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (status) {
                    ScreensaverViewModel.HackStatus.Missing -> {
                        Text(
                            "Custom screensavers need the screensaver hack (LinkSS) installed on your Kindle.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "PageDrop didn't find its folder on your Kindle. Install the hack first, then check again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = onOpenGuide) { Text("How to install it") }
                            TextButton(onClick = onCheckAgain) { Text("Check again") }
                        }
                    }
                    ScreensaverViewModel.HackStatus.NoKindle -> Text(
                        ExtrasErrors.NO_KINDLE,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    is ScreensaverViewModel.HackStatus.Unreachable -> {
                        Text(status.message, style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = onCheckAgain) { Text("Check again") }
                    }
                    else -> Unit
                }
            }
        }
    }
}
