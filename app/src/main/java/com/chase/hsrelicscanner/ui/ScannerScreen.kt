package com.chase.hsrelicscanner.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.viewmodel.compose.viewModel
import com.chase.hsrelicscanner.scanner.CaptureRecord
import com.chase.hsrelicscanner.scanner.CaptureStore
import com.chase.hsrelicscanner.scanner.ScanProgress
import com.chase.hsrelicscanner.scanner.ScanResult
import com.chase.hsrelicscanner.ui.theme.Coral
import com.chase.hsrelicscanner.ui.theme.Gold
import com.chase.hsrelicscanner.ui.theme.Ink
import com.chase.hsrelicscanner.ui.theme.Line
import com.chase.hsrelicscanner.ui.theme.Muted
import com.chase.hsrelicscanner.ui.theme.Night
import com.chase.hsrelicscanner.ui.theme.Panel
import com.chase.hsrelicscanner.ui.theme.PanelRaised
import com.chase.hsrelicscanner.ui.theme.Paper
import com.chase.hsrelicscanner.ui.theme.Teal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ScannerApp(viewModel: ScanViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            } catch (_: SecurityException) {
                // Some providers hand out a one-session grant; reading still works now.
            }
            viewModel.onVideoPicked(uri)
        }
    }

    var preview by remember { mutableStateOf<CaptureRecord?>(null) }
    LaunchedEffect(state.videoUri, state.phase) {
        if (state.phase !is ScanPhase.Complete) preview = null
    }
    DisposableEffect(state.phase) {
        view.keepScreenOn = state.phase is ScanPhase.Analyzing
        onDispose { view.keepScreenOn = false }
    }

    ScannerScreen(
        state = state,
        onChoose = { picker.launch(arrayOf("video/*")) },
        onAnalyze = viewModel::startScan,
        onCancel = viewModel::cancelScan,
        onViewFrame = { preview = it },
    )

    preview?.let { capture ->
        FullFrameDialog(capture = capture, onDismiss = { preview = null })
    }
}

@Composable
private fun ScannerScreen(
    state: ScannerUiState,
    onChoose: () -> Unit,
    onAnalyze: () -> Unit,
    onCancel: () -> Unit,
    onViewFrame: (CaptureRecord) -> Unit,
) {
    Scaffold(
        containerColor = Night,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { inner ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { Header() }
            item {
                ImportCard(
                    state = state,
                    onChoose = onChoose,
                    onAnalyze = onAnalyze,
                )
            }
            state.notice?.let { notice ->
                item { NoticeCard(notice) }
            }

            when (val phase = state.phase) {
                ScanPhase.Idle -> Unit
                ScanPhase.Analyzing -> item {
                    ProgressCard(progress = state.progress, onCancel = onCancel)
                }
                is ScanPhase.Error -> item {
                    MessageCard(
                        eyebrow = "SCAN STOPPED",
                        title = "Could not finish this recording",
                        body = phase.message,
                        accent = Coral,
                    )
                }
                ScanPhase.Complete -> {
                    val result = state.result
                    if (result != null) {
                        item { ResultSummary(result) }
                        if (result.captures.isEmpty()) {
                            item {
                                MessageCard(
                                    eyebrow = "NO STABLE PANELS",
                                    title = "Nothing was kept from this recording",
                                    body = "Make sure the recording is in landscape and shows the " +
                                        "HSR relic inventory. Tap a relic, hold still for about half " +
                                        "a second, then move to the next one. Scrolling and " +
                                        "transitions are skipped on purpose.",
                                    accent = Gold,
                                )
                            }
                        } else {
                            items(result.captures, key = { it.number }) { capture ->
                                CaptureCard(capture = capture, onViewFrame = { onViewFrame(capture) })
                            }
                        }
                    }
                }
            }

            item { StageFooter() }
        }
    }
}

@Composable
private fun Header() {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(14.dp)
                    .background(Gold, RoundedCornerShape(2.dp)),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "STAGE 1 OF 4  ·  FRAME SELECTION",
                style = MaterialTheme.typography.labelMedium,
                color = Gold,
            )
        }
        Text(
            text = "Relic Scanner",
            style = MaterialTheme.typography.displaySmall,
            color = Paper,
        )
        Text(
            text = "Turn a screen recording of your Honkai: Star Rail relic inventory " +
                "into one clean frame per relic. Everything is processed on this phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = Muted,
        )
    }
}

@Composable
private fun ImportCard(
    state: ScannerUiState,
    onChoose: () -> Unit,
    onAnalyze: () -> Unit,
) {
    val analyzing = state.phase is ScanPhase.Analyzing
    val hasVideo = state.videoUri != null
    val canAnalyze = hasVideo && !analyzing && !state.isPortrait

    Surface(
        color = Panel,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, Line),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .width(3.dp)
                        .height(13.dp)
                        .background(if (hasVideo) Teal else Gold, RoundedCornerShape(2.dp)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "RECORDING",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (hasVideo) Teal else Gold,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "ON-DEVICE",
                    style = MaterialTheme.typography.labelMedium,
                    color = Muted,
                )
            }

            if (!hasVideo) {
                Text(
                    text = "No recording selected",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Paper,
                )
                Text(
                    text = "Record in landscape. Tap each relic, let the detail panel settle, " +
                        "then move to the next one.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Muted,
                )
                GoldButton(
                    text = "Choose recording",
                    onClick = onChoose,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    text = state.videoName ?: "Selected recording",
                    style = MaterialTheme.typography.headlineSmall,
                    color = Paper,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = buildList {
                    if (state.videoWidth > 0 && state.videoHeight > 0) {
                        add("${state.videoWidth}×${state.videoHeight}")
                    }
                    if (state.videoDurationUs > 0L) add(formatDuration(state.videoDurationUs))
                    formatBytes(state.videoSizeBytes)?.let(::add)
                }.joinToString("  ·  ")
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = Muted,
                    )
                }
                if (state.isPortrait) {
                    Text(
                        text = "This recording is portrait. HSR's relic inventory is landscape, " +
                            "so it cannot be scanned as-is.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Coral,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GoldButton(
                        text = when {
                            analyzing -> "Analyzing…"
                            state.phase is ScanPhase.Complete -> "Scan again"
                            else -> "Analyze recording"
                        },
                        onClick = onAnalyze,
                        enabled = canAnalyze,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = onChoose,
                        enabled = !analyzing,
                        modifier = Modifier.height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Line),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = Paper,
                            disabledContentColor = Muted,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) {
                        Text("Change", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

@Composable
private fun GoldButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(52.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Gold,
            contentColor = Ink,
            disabledContainerColor = PanelRaised,
            disabledContentColor = Muted,
        ),
        contentPadding = PaddingValues(horizontal = 18.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun NoticeCard(text: String) {
    Surface(
        color = PanelRaised,
        shape = RoundedCornerShape(14.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = Paper,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun ProgressCard(progress: ScanProgress, onCancel: () -> Unit) {
    Surface(
        color = Panel,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, Line),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "ANALYZING",
                    style = MaterialTheme.typography.labelMedium,
                    color = Gold,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = if (progress.durationUs > 0L) {
                        "${formatTimestamp(progress.ptsUs)} / ${formatDuration(progress.durationUs)}"
                    } else {
                        "Decoding video"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = "${(progress.fraction * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.displaySmall,
                    color = Paper,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${progress.kept} kept",
                    style = MaterialTheme.typography.titleMedium,
                    color = Gold,
                )
            }
            if (progress.durationUs > 0L) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = Gold,
                    trackColor = PanelRaised,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = Gold,
                    trackColor = PanelRaised,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MiniStat("DECODED", progress.decodedFrames.toString(), Modifier.weight(1f))
                MiniStat("SAMPLED", progress.sampledFrames.toString(), Modifier.weight(1f))
                MiniStat("RETAPS", progress.retapsSkipped.toString(), Modifier.weight(1f))
                MiniStat("SCROLL", progress.scrollRunsSkipped.toString(), Modifier.weight(1f))
            }
            OutlinedButton(
                onClick = onCancel,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, Coral.copy(alpha = 0.65f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Coral),
            ) {
                Text("Cancel scan", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = Muted,
            fontSize = 9.5.sp,
            letterSpacing = 0.8.sp,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = Paper,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ResultSummary(result: ScanResult) {
    Surface(
        color = Panel,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, Line),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .width(3.dp)
                        .height(13.dp)
                        .background(Teal, RoundedCornerShape(2.dp)),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "SCAN COMPLETE",
                    style = MaterialTheme.typography.labelMedium,
                    color = Teal,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "${result.displayWidth}×${result.displayHeight}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = result.kept.toString(),
                    style = MaterialTheme.typography.displaySmall,
                    color = Gold,
                    fontSize = 46.sp,
                    lineHeight = 48.sp,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = if (result.kept == 1) "relic frame kept" else "relic frames kept",
                    style = MaterialTheme.typography.titleMedium,
                    color = Paper,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MiniStat("RETAPS SKIPPED", result.retapsSkipped.toString(), Modifier.weight(1f))
                MiniStat("SCROLL RUNS", result.scrollRunsSkipped.toString(), Modifier.weight(1f))
                MiniStat("SAMPLED", result.sampledFrames.toString(), Modifier.weight(1f))
                MiniStat("TIME", formatElapsed(result.elapsedMs), Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun CaptureCard(capture: CaptureRecord, onViewFrame: () -> Unit) {
    val bitmap = rememberFileBitmap(capture.panelImagePath)
    Surface(
        color = Panel,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Line),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(106.dp)
                    .height(182.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF080B12))
                    .border(1.dp, Line, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Relic detail panel crop ${capture.number}",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    CircularProgressIndicator(
                        color = Gold,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .height(182.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "#${capture.number.toString().padStart(2, '0')}",
                        style = MaterialTheme.typography.titleMedium,
                        color = Gold,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = formatTimestamp(capture.timestampUs),
                        style = MaterialTheme.typography.labelLarge,
                        color = Paper,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "SHARPNESS",
                    style = MaterialTheme.typography.labelMedium,
                    color = Muted,
                    fontSize = 9.5.sp,
                )
                Text(
                    text = formatSharpness(capture.sharpness),
                    style = MaterialTheme.typography.headlineSmall,
                    color = Paper,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Stable run: ${capture.framesInRun} samples",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
                Text(
                    text = "Panel crop + full frame saved",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = onViewFrame,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Line),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Paper),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("View full frame", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun MessageCard(
    eyebrow: String,
    title: String,
    body: String,
    accent: Color,
) {
    Surface(
        color = Panel,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(eyebrow, style = MaterialTheme.typography.labelMedium, color = accent)
            Text(title, style = MaterialTheme.typography.headlineSmall, color = Paper)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = Muted)
        }
    }
}

@Composable
private fun StageFooter() {
    Text(
        text = "Stage 1 of 4  ·  Frame selection only. OCR, parsing, review and JSON export " +
            "arrive in the next stages. The app requests no internet permission.",
        style = MaterialTheme.typography.bodySmall,
        color = Muted,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun FullFrameDialog(capture: CaptureRecord, onDismiss: () -> Unit) {
    val bitmap = rememberFileBitmap(capture.fullImagePath)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Panel,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Line),
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "FULL FRAME  ·  #${capture.number.toString().padStart(2, '0')}",
                            style = MaterialTheme.typography.labelMedium,
                            color = Gold,
                        )
                        Text(
                            text = "Chosen at ${formatTimestamp(capture.timestampUs)}",
                            style = MaterialTheme.typography.titleMedium,
                            color = Paper,
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = Gold, style = MaterialTheme.typography.labelLarge)
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(capture.frameWidth.toFloat() / capture.frameHeight.toFloat())
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Full chosen video frame ${capture.number}",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        CircularProgressIndicator(color = Gold, strokeWidth = 2.dp)
                    }
                }
                Text(
                    text = "Sharpness ${formatSharpness(capture.sharpness)}  ·  " +
                        "${capture.framesInRun} samples in this stable run  ·  " +
                        "${capture.frameWidth}×${capture.frameHeight}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
        }
    }
}

@Composable
private fun rememberFileBitmap(path: String): Bitmap? {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = path) {
        value = withContext(Dispatchers.IO) { CaptureStore.decodeFile(path) }
    }
    return bitmap
}

private fun formatTimestamp(us: Long): String {
    val safe = us.coerceAtLeast(0L)
    val minutes = safe / 60_000_000L
    val seconds = (safe / 1_000_000L) % 60L
    val tenths = (safe / 100_000L) % 10L
    return String.format(Locale.US, "%d:%02d.%d", minutes, seconds, tenths)
}

private fun formatDuration(us: Long): String {
    val totalSeconds = (us.coerceAtLeast(0L) / 1_000_000L)
    return String.format(Locale.US, "%d:%02d", totalSeconds / 60L, totalSeconds % 60L)
}

private fun formatElapsed(ms: Long): String {
    return String.format(Locale.US, "%.1fs", ms.coerceAtLeast(0L) / 1000.0)
}

private fun formatBytes(bytes: Long?): String? {
    if (bytes == null || bytes <= 0L) return null
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.1f MB", mb)
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}

private fun formatSharpness(value: Double): String {
    if (!value.isFinite()) return "—"
    return NumberFormat.getIntegerInstance(Locale.US).format(value.roundToInt())
}
