package com.hqrecorder.app.ui.home

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hqrecorder.app.audio.GainProcessor
import com.hqrecorder.app.audio.RecordingState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenSettings: () -> Unit,
    onOpenRecordings: () -> Unit,
    viewModel: HomeViewModel = viewModel()
) {
    val uiState by viewModel.recordingUiState.collectAsState()
    val settings by viewModel.settings.collectAsState()

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { viewModel.onFolderPicked(it) } }

    // ホーム画面が非表示になった場合（他画面への遷移・アプリのバックグラウンド化・画面消灯）は
    // モニタリングを自動停止する（MONITORING中でなければ何もしない、SPEC.md 3.12、issue #31）。
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.stopMonitoring()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopMonitoring()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("高音質レコーダー") },
                actions = {
                    IconButton(onClick = onOpenRecordings) {
                        Icon(Icons.Filled.List, contentDescription = "録音一覧")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "設定")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(text = settings.quality.label, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(8.dp))

            if (settings.saveFolderUri == null) {
                Text("保存先フォルダが未設定です", color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(8.dp))
                Button(onClick = { folderPicker.launch(null) }) { Text("保存先フォルダを選択") }
            } else {
                Text("保存先: 設定済み")
            }

            Spacer(Modifier.height(32.dp))
            Text(text = formatElapsed(uiState.elapsedMs), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))

            LevelMeterRow(
                left = uiState.level.leftPeak,
                right = uiState.level.rightPeak,
                isStereo = uiState.isStereo,
                leftClipped = uiState.level.leftClipped,
                rightClipped = uiState.level.rightClipped,
                leftClipCount = uiState.level.leftClipCount,
                rightClipCount = uiState.level.rightClipCount
            )

            Spacer(Modifier.height(24.dp))

            // モニタリング中はゲインスライダーをホーム画面に直接表示する（SPEC.md 3.12、issue #31）。
            if (uiState.state == RecordingState.MONITORING) {
                GainSliderSection(
                    gainDb = settings.gainDb,
                    preferUnprocessed = settings.certificateEnabled,
                    autoGainReductionDb = uiState.autoGainReductionDb,
                    onGainChange = { viewModel.setGainDb(it) }
                )
                Spacer(Modifier.height(24.dp))
            } else {
                Spacer(Modifier.height(8.dp))
            }

            when (uiState.state) {
                RecordingState.IDLE -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    OutlinedButton(onClick = { viewModel.startMonitoring() }) { Text("音量確認") }
                    Button(
                        onClick = { viewModel.startRecording() },
                        enabled = settings.saveFolderUri != null
                    ) { Text("録音開始") }
                }

                RecordingState.MONITORING -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    OutlinedButton(onClick = { viewModel.stopMonitoring() }) { Text("終了") }
                    Button(
                        onClick = { viewModel.startRecording() },
                        enabled = settings.saveFolderUri != null
                    ) { Text("録音開始") }
                }

                RecordingState.RECORDING -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // 「今鳴った」マーカー（SPEC.md 3.13、issue #41）。RECORDING中のみ表示する。
                    FilledTonalButton(
                        onClick = { viewModel.addMarker() },
                        modifier = Modifier.fillMaxWidth().height(64.dp)
                    ) { Text("マーカー", style = MaterialTheme.typography.titleMedium) }
                    Spacer(Modifier.height(8.dp))
                    MarkerCountText(uiState.markerCount)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedButton(onClick = { viewModel.pauseRecording() }) { Text("一時停止") }
                        Button(onClick = { viewModel.stopRecording() }) { Text("停止") }
                    }
                }

                RecordingState.PAUSED -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    MarkerCountText(uiState.markerCount)
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        OutlinedButton(onClick = { viewModel.resumeRecording() }) { Text("再開") }
                        Button(onClick = { viewModel.stopRecording() }) { Text("停止") }
                    }
                }

                RecordingState.STOPPING -> Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val percent = uiState.saveProgressPercent ?: 0
                    Text("保存中… $percent%", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { percent / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "録音データを保存先へ書き込んでいます。完了までアプリを終了しないでください。",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            uiState.errorMessage?.let {
                Spacer(Modifier.height(16.dp))
                Text(it, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * モニタリング中にレベルメーターの直下へ表示するゲインスライダー（SPEC.md 3.12、issue #31）。
 * 設定画面のスライダー（SettingsScreen）と同じ [AppSettings.gainDb] を操作するため、値は常に共有される。
 */
@Composable
private fun GainSliderSection(
    gainDb: Float,
    preferUnprocessed: Boolean,
    autoGainReductionDb: Float?,
    onGainChange: (Float) -> Unit
) {
    val maxGainDb = GainProcessor.maxGainDb(preferUnprocessed)
    val displayedGainDb = gainDb.coerceIn(GainProcessor.MIN_GAIN_DB, maxGainDb)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("%+.0f dB".format(displayedGainDb), style = MaterialTheme.typography.bodyLarge)
            TextButton(onClick = { onGainChange(GainProcessor.DEFAULT_GAIN_DB) }) { Text("0dBにリセット") }
        }
        Slider(
            value = displayedGainDb,
            onValueChange = onGainChange,
            valueRange = GainProcessor.MIN_GAIN_DB..maxGainDb,
            steps = (maxGainDb - GainProcessor.MIN_GAIN_DB).roundToInt() - 1
        )
        autoGainReductionDb?.let { reducedToDb ->
            Text(
                "クリッピングにより自動調整されました（現在 ${"%+.0f".format(reducedToDb)} dB）",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun MarkerCountText(count: Int) {
    Text("マーカー ${count}件", style = MaterialTheme.typography.bodyMedium)
}

private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return "%02d:%02d:%02d".format(h, m, s)
}
