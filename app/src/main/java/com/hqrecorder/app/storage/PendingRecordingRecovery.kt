package com.hqrecorder.app.storage

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 作業領域に残った「未保存の録音」(保存失敗・強制終了で残ったもの)を保存先へ保存し直す(SPEC.md 3.4.1、DESIGN.md 4.15)。
 * アプリ起動時と録音一覧の表示時に呼ばれる。録音中・保存中の録音([ActiveRecordingSessions])は対象外。
 */
class PendingRecordingRecovery(
    private val workspace: RecordingWorkspace,
    private val saver: RecordingSaver,
    private val postProcessor: RecordingPostProcessor,
    /** 署名・TSA等のネットワークを伴う後処理を、回収処理の完了を待たせずに実行するスコープ */
    private val backgroundScope: CoroutineScope
) {

    data class Result(
        /** 今回保存できた録音の数(一部のpartだけ保存できたものを含む) */
        val recoveredRecordings: Int,
        /** 今回保存できなかったpartが残った録音の数 */
        val failedRecordings: Int,
        /** 回収後も作業領域に残っている未保存の録音の数 */
        val remainingRecordings: Int
    ) {
        val hasAnything: Boolean get() = recoveredRecordings > 0 || failedRecordings > 0
    }

    private val mutex = Mutex()

    suspend fun recover(): Result = mutex.withLock {
        withContext(Dispatchers.IO) {
            var recovered = 0
            var failed = 0
            for (id in pendingIds()) {
                val outcome = runCatching { saver.save(id) }.getOrNull()
                if (outcome == null) {
                    failed++
                    continue
                }
                if (outcome.savedParts > 0) recovered++
                if (!outcome.isComplete) failed++
                val metadata = outcome.metadata
                if (outcome.isNewRecording && metadata != null) {
                    backgroundScope.launch { runCatching { postProcessor.process(metadata) } }
                }
            }
            Result(recovered, failed, pendingIds().size)
        }
    }

    fun pendingCount(): Int = pendingIds().size

    private fun pendingIds(): List<String> =
        workspace.listRecordingIds().filterNot { ActiveRecordingSessions.contains(it) }
}
