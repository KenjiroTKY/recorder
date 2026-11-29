package com.hqrecorder.app.storage

import android.content.Context
import android.net.Uri
import com.hqrecorder.app.audio.MarkerLabelFormat
import com.hqrecorder.app.audio.WavHeader
import com.hqrecorder.app.certificate.custody.CustodyAction
import com.hqrecorder.app.certificate.custody.CustodyLogManager
import java.io.File

/**
 * 作業ディレクトリの録音を保存先フォルダへ保存する(SPEC.md 3.4.1、DESIGN.md 4.15)。
 *
 * - 保存先に作成したドキュメントは、コピーに失敗したら削除する(0B・途中までのファイルを残さない)
 * - 作業ファイルは、そのpartの保存が成功したときにだけ削除する(失敗したpartは次回の回収で再保存する)
 * - 1partでも保存できたら録音一覧へ登録する(既に登録済みなら合計値を更新する)
 *
 * ブロッキングI/Oを伴うため、呼び出し側はIOディスパッチャ上で実行すること。
 */
class RecordingSaver(
    private val context: Context,
    private val workspace: RecordingWorkspace,
    private val repository: RecordingRepository,
    private val custodyLogManager: CustodyLogManager
) {

    data class SaveOutcome(
        val recordingId: String,
        /** 今回保存できたpart数 */
        val savedParts: Int,
        /** 今回保存できなかったpart数(作業領域に残っている) */
        val failedParts: Int,
        /** 登録・更新した録音。1partも保存できていない場合はnull */
        val metadata: RecordingMetadata?,
        /** 今回新しく録音一覧へ登録した場合true(署名・TSA等の後処理の対象) */
        val isNewRecording: Boolean,
        val errorMessage: String?,
        /** 「今鳴った」マーカー(SPEC.md 3.13)の保存に失敗した場合のエラーメッセージ。音声の保存成否には影響しない */
        val markerErrorMessage: String? = null
    ) {
        val isComplete: Boolean get() = failedParts == 0
    }

    fun save(recordingId: String, onProgressPercent: (Int) -> Unit = {}): SaveOutcome {
        val manifest = workspace.read(recordingId)
            ?: return SaveOutcome(recordingId, 0, 0, null, false, "録音情報が見つかりません")
        val dir = workspace.sessionDir(recordingId)
        val folderUri = Uri.parse(manifest.folderUri)
        val mime = if (manifest.formatType == "AAC") "audio/mp4" else "audio/wav"

        val audioNames = dir.listFiles().orEmpty().filter { it.isFile }.map { it.name }
        val plans = PendingRecoveryPlanner.plan(manifest, audioNames)

        // 前回の保存が途中で止まって保存先に残った作りかけのファイルを消し、強制終了したpartを確定させる。
        val toCopy = mutableListOf<PendingRecoveryPlanner.PartPlan>()
        for (plan in plans) {
            plan.staleCopyUri?.let { stale ->
                SafStorageManager.deleteDocument(context, Uri.parse(stale))
                workspace.update(recordingId) { m -> m.withPart(plan.fileName) { it.copy(copyingUri = null) } }
            }
            val file = File(dir, plan.fileName)
            when (plan.kind) {
                PendingRecoveryPlanner.PartKind.FINALIZED -> toCopy += plan
                PendingRecoveryPlanner.PartKind.NEEDS_WAV_REPAIR -> {
                    if (file.length() <= WavHeader.SIZE) {
                        file.delete() // 音声データが1バイトも無いpart
                        continue
                    }
                    val repaired = runCatching { WavHeader.repair(file) }.getOrNull()
                    workspace.update(recordingId) { m ->
                        m.withPart(plan.fileName) {
                            it.copy(
                                finalized = repaired != null,
                                durationMs = repaired?.durationMs ?: 0L,
                                sizeBytes = file.length()
                            )
                        }
                    }
                    toCopy += plan
                }
                PendingRecoveryPlanner.PartKind.UNFINISHED_AAC -> {
                    if (file.length() == 0L) {
                        file.delete()
                        continue
                    }
                    workspace.update(recordingId) { m ->
                        m.withPart(plan.fileName) { it.copy(sizeBytes = file.length()) }
                    }
                    toCopy += plan
                }
            }
        }

        val totalBytes = toCopy.sumOf { File(dir, it.fileName).length() }
        var copiedBytes = 0L
        var lastPercent = -1
        fun report(delta: Long) {
            copiedBytes += delta
            val percent = PendingRecoveryPlanner.progressPercent(copiedBytes, totalBytes)
            if (percent != lastPercent) {
                lastPercent = percent
                onProgressPercent(percent)
            }
        }
        report(0L)

        var saved = 0
        var failed = 0
        var lastError: String? = null
        var markerError: String? = null
        val readOnlyStatuses = mutableListOf<ReadOnlyStatus>()

        for (plan in toCopy) {
            val file = File(dir, plan.fileName)
            var destUri: Uri? = null
            val copiedBefore = copiedBytes
            val result = runCatching {
                destUri = SafStorageManager.createFileInFolder(context, folderUri, plan.fileName, mime)
                    ?: throw IllegalStateException("保存先にファイルを作成できません")
                workspace.update(recordingId) { m ->
                    m.withPart(plan.fileName) { it.copy(copyingUri = destUri.toString()) }
                }
                SafStorageManager.copyLocalFileIntoUri(context, file, destUri!!) { report(it) }
            }
            val dest = destUri
            if (result.isSuccess && dest != null) {
                readOnlyStatuses += SafStorageManager.tryMakeReadOnly(dest)
                val chainName = workspace.read(recordingId)?.parts?.get(plan.fileName)?.chainFileName
                chainName?.let { saveChainSidecar(folderUri, File(dir, it)) }
                saveMarkerSidecar(folderUri, File(dir, MarkerLabelFormat.markerFileNameForAudioFile(plan.fileName)))
                    ?.let { markerError = it }
                workspace.update(recordingId) { m ->
                    m.withPart(plan.fileName) { it.copy(savedUri = dest.toString(), copyingUri = null) }
                }
                file.delete()
                saved++
            } else {
                dest?.let { SafStorageManager.deleteDocument(context, it) }
                workspace.update(recordingId) { m -> m.withPart(plan.fileName) { it.copy(copyingUri = null) } }
                // 失敗したpartの分も進捗を進め、表示が止まらないようにする
                report(file.length() - (copiedBytes - copiedBefore))
                lastError = result.exceptionOrNull()?.message
                failed++
            }
        }

        val latest = workspace.read(recordingId) ?: manifest
        val (metadata, isNew) = registerMetadata(latest, readOnlyStatuses)

        if (failed == 0) workspace.delete(recordingId)

        return SaveOutcome(recordingId, saved, failed, metadata, isNew, lastError, markerError)
    }

    /**
     * partの「今鳴った」マーカー(`<partのベース名>_markers.txt`、SPEC.md 3.13)を保存先フォルダへコピーする。
     * 押すたびに作業ファイルへ追記・flushしているため、強制終了後の回収でもファイルの実在から判定して保存できる。
     * 音声本体の保存に付随するものとして、失敗しても音声の保存は成功扱いとし、作業ファイルは削除する(区間ハッシュチェーンと同じ)。
     * @return 失敗した場合のエラーメッセージ。マーカーが無い・保存できた場合はnull
     */
    private fun saveMarkerSidecar(folderUri: Uri, markerFile: File): String? {
        if (!markerFile.exists()) return null
        val result = runCatching {
            val dest = SafStorageManager.createFileInFolder(context, folderUri, markerFile.name, MarkerLabelFormat.MIME_TYPE)
                ?: throw IllegalStateException("マーカーファイルを作成できません")
            runCatching { SafStorageManager.copyLocalFileIntoUri(context, markerFile, dest) }
                .onFailure { SafStorageManager.deleteDocument(context, dest) }
                .getOrThrow()
        }
        markerFile.delete()
        return result.exceptionOrNull()?.let { "マーカーの保存に失敗しました: ${it.message}" }
    }

    private fun saveChainSidecar(folderUri: Uri, chainFile: File) {
        if (!chainFile.exists()) return
        runCatching {
            val dest = SafStorageManager.createFileInFolder(context, folderUri, chainFile.name, "application/json")
                ?: throw IllegalStateException("区間ハッシュチェーンファイルを作成できません")
            runCatching { SafStorageManager.copyLocalFileIntoUri(context, chainFile, dest) }
                .onFailure { SafStorageManager.deleteDocument(context, dest) }
                .getOrThrow()
        }
        // 区間ハッシュチェーンは音声本体の保存に付随するもののため、失敗しても音声の保存は成功扱いとする(従来どおり)
        chainFile.delete()
    }

    private fun registerMetadata(
        manifest: PendingRecordingManifest,
        readOnlyStatuses: List<ReadOnlyStatus>
    ): Pair<RecordingMetadata?, Boolean> {
        val savedParts = manifest.parts.entries
            .filter { it.value.savedUri != null }
            .sortedBy { PendingRecoveryPlanner.partIndex(it.key) }
        if (savedParts.isEmpty()) return null to false

        val existing = repository.findById(manifest.recordingId)
        val durationMs = savedParts.sumOf { it.value.durationMs }
        val sizeBytes = savedParts.sumOf { it.value.sizeBytes }

        if (existing != null) {
            val updated = existing.copy(durationMs = durationMs, fileSizeBytes = sizeBytes)
            repository.updateRecording(updated)
            return updated to false
        }

        val readOnlyStatus = when {
            readOnlyStatuses.isEmpty() -> null
            readOnlyStatuses.all { it == ReadOnlyStatus.APPLIED } -> ReadOnlyStatus.APPLIED
            readOnlyStatuses.any { it == ReadOnlyStatus.FAILED } -> ReadOnlyStatus.FAILED
            else -> ReadOnlyStatus.UNSUPPORTED
        }
        val metadata = RecordingMetadata(
            id = manifest.recordingId,
            displayName = manifest.baseName,
            fileUri = savedParts.first().value.savedUri!!,
            folderUri = manifest.folderUri,
            createdAtEpochMs = System.currentTimeMillis(),
            durationMs = durationMs,
            fileSizeBytes = sizeBytes,
            formatType = manifest.formatType,
            sampleRateHz = manifest.sampleRateHz,
            bitDepth = manifest.bitDepth,
            aacBitrateBps = manifest.aacBitrateBps,
            certificateStatus = CertificateStatus.NONE.name,
            startCertificateFileUri = manifest.startCertificateFileUri,
            startCertificateIssuedAtEpochMs = manifest.startCertificateIssuedAtEpochMs,
            readOnlyStatus = readOnlyStatus?.name
        )
        repository.addRecording(metadata)
        custodyLogManager.append(CustodyAction.CREATED, metadata.id, metadata.createdAtEpochMs)
        return metadata to true
    }
}
