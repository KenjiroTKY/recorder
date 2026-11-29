package com.hqrecorder.app.core

import android.content.Context
import com.hqrecorder.app.certificate.CertificateManager
import com.hqrecorder.app.certificate.custody.CustodyLogManager
import com.hqrecorder.app.certificate.signing.DeviceSigningManager
import com.hqrecorder.app.settings.SettingsRepository
import com.hqrecorder.app.storage.PendingRecordingRecovery
import com.hqrecorder.app.storage.RecordingPostProcessor
import com.hqrecorder.app.storage.RecordingRepository
import com.hqrecorder.app.storage.RecordingSaver
import com.hqrecorder.app.storage.RecordingWorkspace
import com.hqrecorder.app.time.ClockReliabilityChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/**
 * Hilt等を使わない手動DIコンテナ。Applicationが1つ保持し、各層はここから依存を取得する。
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsRepository = SettingsRepository(appContext)
    val recordingRepository = RecordingRepository(appContext)
    val certificateManager = CertificateManager(appContext, recordingRepository)
    val custodyLogManager = CustodyLogManager(appContext)
    val clockReliabilityChecker = ClockReliabilityChecker()
    val deviceSigningManager = DeviceSigningManager(appContext)

    /** 画面やサービスの寿命に依存しないバックグラウンド処理用のスコープ(未保存の録音の回収・後処理)。 */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 録音中の作業領域。OSに自動削除されるcacheDirではなくfilesDirに置く(SPEC.md 3.4.1)。 */
    val recordingWorkspace = RecordingWorkspace(File(appContext.filesDir, "recording_work"))
    val recordingSaver = RecordingSaver(appContext, recordingWorkspace, recordingRepository, custodyLogManager)
    val recordingPostProcessor = RecordingPostProcessor(this)
    val pendingRecordingRecovery = PendingRecordingRecovery(
        recordingWorkspace, recordingSaver, recordingPostProcessor, applicationScope
    )
}
