package com.hqrecorder.app.ui.list

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hqrecorder.app.audio.RecordingFileNaming
import com.hqrecorder.app.certificate.VerificationResult
import com.hqrecorder.app.storage.CertificateStatus
import com.hqrecorder.app.storage.ReadOnlyStatus
import com.hqrecorder.app.storage.RecordingAnnotation
import com.hqrecorder.app.storage.RecordingMetadata
import com.hqrecorder.app.time.ClockReliability

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingListScreen(onBack: () -> Unit, viewModel: RecordingListViewModel = viewModel()) {
    val recordings by viewModel.recordings.collectAsState()
    val verificationResult by viewModel.verificationResult.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val deletingId by viewModel.deletingId.collectAsState()
    val deleteError by viewModel.deleteError.collectAsState()
    val missingIds by viewModel.missingIds.collectAsState()
    val isSyncing by viewModel.isSyncing.collectAsState()
    val annotationMessage by viewModel.annotationMessage.collectAsState()
    val pendingRecordingCount by viewModel.pendingRecordingCount.collectAsState()
    val recoveryMessage by viewModel.recoveryMessage.collectAsState()
    var pendingDelete by remember { mutableStateOf<RecordingMetadata?>(null) }
    var pendingUnlock by remember { mutableStateOf<RecordingMetadata?>(null) }
    var lockedDeleteBlocked by remember { mutableStateOf<RecordingMetadata?>(null) }
    var editing by remember { mutableStateOf<RecordingMetadata?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("録音一覧") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "戻る")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.syncWithFolders() }, enabled = !isSyncing) {
                        if (isSyncing) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp))
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "保存先フォルダと同期")
                        }
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            if (pendingRecordingCount > 0) {
                item(key = "pending_recordings") {
                    Text(
                        "未保存の録音があります（${pendingRecordingCount}件）。保存先フォルダにアクセスできるようになると、" +
                            "一覧を開いたとき・更新したときに保存されます。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
            items(recordings, key = { it.id }) { recording ->
                RecordingRow(
                    recording = recording,
                    playbackState = playbackState,
                    isDeleting = deletingId == recording.id,
                    isMissing = recording.id in missingIds,
                    onRetryCertificate = { viewModel.retryCertificate(recording) },
                    onVerify = { viewModel.verify(recording) },
                    onPlayPauseToggle = {
                        if (playbackState.playingId == recording.id && playbackState.isPlaying) {
                            viewModel.pause()
                        } else {
                            viewModel.playOrResume(recording)
                        }
                    },
                    onSeek = { viewModel.seekTo(it) },
                    onEditAnnotation = { editing = recording },
                    onToggleLock = {
                        // ロック付与は即時・確認なし。アンロックは確認ダイアログを挟む(SPEC.md 3.10)。
                        if (recording.locked) {
                            pendingUnlock = recording
                        } else {
                            viewModel.setLocked(recording, true)
                        }
                    },
                    onDelete = {
                        // ロック中は削除確認ダイアログの前段でブロックし、アンロックへ誘導する(SPEC.md 3.10)。
                        if (recording.locked) {
                            lockedDeleteBlocked = recording
                        } else {
                            pendingDelete = recording
                        }
                    }
                )
                Divider()
            }
        }
    }

    verificationResult?.let { result ->
        AlertDialog(
            onDismissRequest = { viewModel.clearVerificationResult() },
            confirmButton = {
                TextButton(onClick = { viewModel.clearVerificationResult() }) { Text("閉じる") }
            },
            title = { Text("検証結果") },
            text = {
                when (result) {
                    is VerificationResult.Valid -> {
                        val chainLine = if (result.chainVerified) "信頼ルートCAへのチェーン検証: OK" else "信頼ルートCAへのチェーン検証: 未確認"
                        val warningLine = result.chainWarning?.let { "\n$it" } ?: ""
                        Text("有効な証明書です。\n発行時刻: ${result.timestamp}\nTSA: ${result.tsaName ?: "不明"}\n$chainLine$warningLine")
                    }
                    is VerificationResult.Invalid ->
                        Text("検証に失敗しました: ${result.reason}")
                }
            }
        )
    }

    pendingDelete?.let { recording ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRecording(recording)
                    pendingDelete = null
                }) { Text("削除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("キャンセル") }
            },
            title = { Text("録音を削除しますか？") },
            text = {
                val message = if (recording.id in missingIds) {
                    "「${recording.displayName}」を一覧から削除します。ファイル本体は保存先フォルダ上で見つかりませんでした。"
                } else {
                    "「${recording.displayName}」と関連する証明書ファイルを削除します。この操作は取り消せません。"
                }
                Text(message)
            }
        )
    }

    deleteError?.let { displayName ->
        AlertDialog(
            onDismissRequest = { viewModel.clearDeleteError() },
            confirmButton = {
                TextButton(onClick = { viewModel.clearDeleteError() }) { Text("閉じる") }
            },
            title = { Text("削除に失敗しました") },
            text = { Text("「$displayName」の削除中にエラーが発生しました。時間をおいて再試行してください。") }
        )
    }

    pendingUnlock?.let { recording ->
        AlertDialog(
            onDismissRequest = { pendingUnlock = null },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.setLocked(recording, false)
                    pendingUnlock = null
                }) { Text("ロックを解除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingUnlock = null }) { Text("キャンセル") }
            },
            title = { Text("ロックを解除しますか？") },
            text = { Text("「${recording.displayName}」の削除保護を解除します。解除後はこの録音を削除できるようになります。") }
        )
    }

    lockedDeleteBlocked?.let { recording ->
        AlertDialog(
            onDismissRequest = { lockedDeleteBlocked = null },
            confirmButton = {
                TextButton(onClick = { lockedDeleteBlocked = null }) { Text("閉じる") }
            },
            title = { Text("削除できません") },
            text = { Text("「${recording.displayName}」はロック中のため削除できません。先にカギアイコンからロックを解除してください。") }
        )
    }

    editing?.let { recording ->
        AnnotationEditDialog(
            recording = recording,
            onDismiss = { editing = null },
            onSave = { name, note, useFileRename ->
                viewModel.saveAnnotation(recording, name, note, useFileRename)
                editing = null
            }
        )
    }

    recoveryMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { viewModel.clearRecoveryMessage() },
            confirmButton = {
                TextButton(onClick = { viewModel.clearRecoveryMessage() }) { Text("閉じる") }
            },
            title = { Text("未保存の録音") },
            text = { Text(message) }
        )
    }

    annotationMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { viewModel.clearAnnotationMessage() },
            confirmButton = {
                TextButton(onClick = { viewModel.clearAnnotationMessage() }) { Text("閉じる") }
            },
            title = { Text("名前の変更") },
            text = { Text(message) }
        )
    }
}

/**
 * 名前付け(ファイル名変更／論理ラベル)・メモ編集のダイアログ(SPEC.md 3.11)。
 * 証明書付き録音ではファイル名変更を禁止し、論理ラベル・メモのみ許可する。
 */
@Composable
private fun AnnotationEditDialog(
    recording: RecordingMetadata,
    onDismiss: () -> Unit,
    onSave: (name: String, note: String, useFileRename: Boolean) -> Unit
) {
    val canRename = RecordingAnnotation.canRename(recording)
    // 初期の名前は、論理ラベルがあればそれを、無ければファイル名のユーザー付加部分を表示する。
    val initialName = recording.customLabel
        ?: RecordingFileNaming.userLabelFromBaseName(recording.displayName)
    var name by remember(recording.id) { mutableStateOf(initialName) }
    var note by remember(recording.id) { mutableStateOf(recording.note ?: "") }
    // 証明書付きは常に論理ラベル。それ以外は既定でファイル名変更(実ファイルに反映され持ち回れるため)。
    var useFileRename by remember(recording.id) { mutableStateOf(canRename) }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onSave(name, note, useFileRename) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("キャンセル") }
        },
        title = { Text("名前とメモ") },
        text = {
            Column {
                Text("ファイル名: ${recording.displayName}", style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名前") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("メモ") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                if (canRename) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = useFileRename, onCheckedChange = { useFileRename = it })
                        Text(
                            "  実ファイル名を変更する（別端末・再インポートでも保持されます）",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.clickable { useFileRename = !useFileRename }
                        )
                    }
                    if (!useFileRename) {
                        Text(
                            "アプリ内の表示名として保存します（再インストール・別端末では引き継がれません）。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        "証明書付きの録音はファイル名を変更できません。アプリ内の表示名・メモとして保存します。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    )
}

@Composable
private fun RecordingRow(
    recording: RecordingMetadata,
    playbackState: PlaybackUiState,
    isDeleting: Boolean,
    isMissing: Boolean,
    onRetryCertificate: () -> Unit,
    onVerify: () -> Unit,
    onPlayPauseToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onEditAnnotation: () -> Unit,
    onToggleLock: () -> Unit,
    onDelete: () -> Unit
) {
    val isCurrent = playbackState.playingId == recording.id
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(recording.displayName, style = MaterialTheme.typography.bodyLarge)
                // 自動生成名の下にカスタム名／メモをサブラベルとして併記する(SPEC.md 3.11)。
                recording.customLabel?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                recording.note?.let {
                    Text(
                        "メモ: $it",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val formatLabel = if (recording.formatType == "UNKNOWN") {
                    "形式不明"
                } else {
                    "${recording.formatType} ${recording.sampleRateHz}Hz"
                }
                Text(
                    "$formatLabel  ${formatDuration(recording.durationMs)}  ${formatSize(recording.fileSizeBytes)}",
                    style = MaterialTheme.typography.labelSmall
                )
                if (isMissing) {
                    Text(
                        "ファイルが見つかりません（保存先フォルダ上で確認できません）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(certificateStatusLabel(recording.certificateStatus), style = MaterialTheme.typography.labelSmall)
                clockReliabilityLabel(recording.clockReliability)?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall)
                }
                readOnlyStatusLabel(recording.readOnlyStatus)?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall)
                }
                if (recording.locked) {
                    Text(
                        "削除保護: ロック中",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            IconButton(onClick = onPlayPauseToggle, enabled = !isMissing) {
                Icon(
                    if (isCurrent && playbackState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (isCurrent && playbackState.isPlaying) "一時停止" else "再生"
                )
            }
            when (CertificateStatus.valueOf(recording.certificateStatus)) {
                CertificateStatus.ISSUED -> TextButton(onClick = onVerify) { Text("検証") }
                CertificateStatus.FAILED, CertificateStatus.PENDING -> TextButton(onClick = onRetryCertificate) { Text("再試行") }
                CertificateStatus.NONE -> Unit
            }
            IconButton(onClick = onEditAnnotation, enabled = !isDeleting) {
                Icon(Icons.Filled.Edit, contentDescription = "名前・メモを編集")
            }
            IconButton(onClick = onToggleLock, enabled = !isDeleting) {
                Icon(
                    if (recording.locked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                    contentDescription = if (recording.locked) "ロック解除（削除保護中）" else "ロック（削除から保護）",
                    tint = if (recording.locked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onDelete, enabled = !isDeleting) {
                Icon(Icons.Filled.Delete, contentDescription = "削除")
            }
        }
        if (isCurrent) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(formatDuration(playbackState.positionMs), style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = playbackState.positionMs.toFloat(),
                    valueRange = 0f..playbackState.durationMs.coerceAtLeast(1L).toFloat(),
                    onValueChange = { onSeek(it.toLong()) },
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                )
                Text(formatDuration(playbackState.durationMs), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

private fun certificateStatusLabel(status: String) = when (CertificateStatus.valueOf(status)) {
    CertificateStatus.NONE -> "証明書なし"
    CertificateStatus.PENDING -> "証明書: 発行待ち"
    CertificateStatus.ISSUED -> "証明書: 発行済み"
    CertificateStatus.FAILED -> "証明書: 発行失敗"
}

private fun readOnlyStatusLabel(status: String?): String? = when (status?.let { runCatching { ReadOnlyStatus.valueOf(it) }.getOrNull() }) {
    ReadOnlyStatus.APPLIED -> "読み取り専用化: 済み"
    ReadOnlyStatus.FAILED -> "読み取り専用化: 失敗"
    ReadOnlyStatus.UNSUPPORTED -> "読み取り専用化: 非対応"
    null -> null
}

private fun clockReliabilityLabel(status: String?): String? = when (status?.let { runCatching { ClockReliability.valueOf(it) }.getOrNull() }) {
    ClockReliability.RELIABLE -> "時刻源: 信頼できる(NTP同期確認済み)"
    ClockReliability.UNVERIFIED -> "時刻源: 未確認(NTPとの差分が大きい)"
    ClockReliability.UNKNOWN -> "時刻源: 未確認(NTP通信不可)"
    null -> null
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val m = totalSec / 60
    val s = totalSec % 60
    return "%d:%02d".format(m, s)
}

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return "%.1fMB".format(mb)
}
