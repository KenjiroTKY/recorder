package com.hqrecorder.app.service

import android.app.Service
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import com.hqrecorder.app.HqRecorderApp
import com.hqrecorder.app.audio.AudioFileWriterResult
import com.hqrecorder.app.audio.MarkerLabelFormat
import com.hqrecorder.app.audio.AudioFocusAction
import com.hqrecorder.app.audio.AudioFocusChangeType
import com.hqrecorder.app.audio.AudioFocusDecision
import com.hqrecorder.app.audio.AudioFormatType
import com.hqrecorder.app.audio.AudioLevel
import com.hqrecorder.app.audio.AudioQuality
import com.hqrecorder.app.audio.RecorderListener
import com.hqrecorder.app.audio.RecordingFileNaming
import com.hqrecorder.app.audio.RecordingState
import com.hqrecorder.app.audio.StereoAudioRecorder
import com.hqrecorder.app.audio.totalDurationMs
import com.hqrecorder.app.audio.totalSizeBytes
import com.hqrecorder.app.certificate.Sha256
import com.hqrecorder.app.certificate.TimestampClient
import com.hqrecorder.app.certificate.custody.CustodyAction
import com.hqrecorder.app.settings.AudioFocusPolicy
import com.hqrecorder.app.storage.CertificateStatus
import com.hqrecorder.app.storage.ReadOnlyStatus
import com.hqrecorder.app.storage.RecordingMetadata
import com.hqrecorder.app.storage.SafStorageManager
import com.hqrecorder.app.time.ClockReliabilityChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.security.SecureRandom
import java.util.Date
import java.util.UUID

private data class StartCertificateResult(val fileUri: String, val issuedAtEpochMs: Long)

data class RecordingUiState(
    val state: RecordingState = RecordingState.IDLE,
    val elapsedMs: Long = 0L,
    val level: AudioLevel = AudioLevel(0f, 0f),
    val isStereo: Boolean = true,
    val currentFileName: String = "",
    val errorMessage: String? = null,
    /**
     * クリッピング時自動ゲイン低減が実際に作動した場合の直近の適用後ゲイン値（SPEC.md 3.8.1、issue #32）。
     * ユーザーが手動でゲインを操作するまで（[RecordingService.clearAutoGainReductionNotice]）保持し続ける。
     */
    val autoGainReductionDb: Float? = null,
    /** その録音の「今鳴った」マーカー件数（全part通し、SPEC.md 3.13、issue #41）。 */
    val markerCount: Int = 0
)

class RecordingService : Service(), RecorderListener {

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var recorder: StereoAudioRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var startElapsedRealtime = 0L
    private var accumulatedPauseMs = 0L
    private var pauseStartedAt = 0L

    private var currentQuality: AudioQuality = AudioQuality.STANDARD_WAV
    private var currentFolderUri: Uri? = null
    private var currentBaseName: String = ""
    private var currentRecordingId: String = ""
    private val partResults = mutableListOf<AudioFileWriterResult>()
    private var startCertificateJob: Deferred<StartCertificateResult?>? = null

    private var clockReliabilityJob: Deferred<ClockReliabilityChecker.CheckResult>? = null

    private var audioManager: AudioManager? = null
    private var audioFocusPolicy: AudioFocusPolicy = AudioFocusPolicy.PAUSE
    private var pausedByFocusLoss: Boolean = false
    private var audioFocusPolicyCollectorJob: Job? = null
    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        handleAudioFocusChange(focusChange)
    }

    private val _uiState = MutableStateFlow(RecordingUiState())
    val uiState: StateFlow<RecordingUiState> = _uiState.asStateFlow()

    private lateinit var notificationHelper: NotificationHelper

    inner class LocalBinder : Binder() {
        fun getService(): RecordingService = this@RecordingService
    }

    override fun onCreate() {
        super.onCreate()
        notificationHelper = NotificationHelper(this)
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_STOP -> stopRecording()
            ACTION_MARKER -> addMarker()
        }
        return START_NOT_STICKY
    }

    /**
     * 録音せずレベルメーターとゲイン調整だけを行うモニタリングを開始する（SPEC.md 3.12、issue #31）。
     * Foreground Service化・WakeLock取得は行わず、ホーム画面表示中のみの軽量な動作とする。
     */
    fun startMonitoring(quality: AudioQuality, preferUnprocessed: Boolean) {
        if (_uiState.value.state != RecordingState.IDLE) return

        requestAudioFocus()

        val newRecorder = StereoAudioRecorder(listener = this)
        recorder = newRecorder
        audioFocusPolicyCollectorJob = serviceScope.launch {
            val app = application as HqRecorderApp
            app.container.settingsRepository.settingsFlow.collect {
                audioFocusPolicy = it.audioFocusPolicy
                newRecorder.setGainDb(it.gainDb)
                newRecorder.setAutoGainReductionEnabled(it.autoGainReductionEnabled)
            }
        }
        newRecorder.start(quality, workDir = null, preferUnprocessed = preferUnprocessed)

        _uiState.value = RecordingUiState(state = RecordingState.MONITORING, isStereo = newRecorder.isStereo)
    }

    /** モニタリングを録音開始せずに終了する（SPEC.md 3.12）。ファイルは生成されないため確認不要。 */
    fun stopMonitoring() {
        if (_uiState.value.state != RecordingState.MONITORING) return
        recorder?.stop()
        recorder = null
        abandonAudioFocus()
        audioFocusPolicyCollectorJob?.cancel()
        _uiState.value = RecordingUiState(state = RecordingState.IDLE)
    }

    fun startRecording(quality: AudioQuality, folderUri: Uri, preferUnprocessed: Boolean) {
        if (_uiState.value.state == RecordingState.MONITORING) {
            beginRecordingFromMonitoring(folderUri)
            return
        }
        if (_uiState.value.state != RecordingState.IDLE) return

        currentQuality = quality
        currentFolderUri = folderUri
        currentRecordingId = UUID.randomUUID().toString()
        currentBaseName = RecordingFileNaming.baseName(Date(), quality)
        partResults.clear()
        accumulatedPauseMs = 0L
        pausedByFocusLoss = false

        startForeground(NOTIFICATION_ID, notificationHelper.buildNotification(RecordingState.RECORDING, 0L))
        acquireWakeLock()
        requestAudioFocus()

        val newRecorder = StereoAudioRecorder(listener = this)
        recorder = newRecorder
        audioFocusPolicyCollectorJob = serviceScope.launch {
            val app = application as HqRecorderApp
            app.container.settingsRepository.settingsFlow.collect {
                audioFocusPolicy = it.audioFocusPolicy
                newRecorder.setGainDb(it.gainDb)
                newRecorder.setAutoGainReductionEnabled(it.autoGainReductionEnabled)
            }
        }
        newRecorder.start(quality, workDir = cacheWorkDir(), baseFileName = currentBaseName, preferUnprocessed = preferUnprocessed)
        startElapsedRealtime = SystemClock.elapsedRealtime()
        startCertificateJob = serviceScope.async(Dispatchers.IO) {
            issueStartCertificate(folderUri, currentBaseName)
        }

        clockReliabilityJob = serviceScope.async(Dispatchers.IO) {
            (application as HqRecorderApp).container.clockReliabilityChecker.check()
        }

        _uiState.value = RecordingUiState(
            state = RecordingState.RECORDING,
            isStereo = recorder?.isStereo ?: true,
            currentFileName = "$currentBaseName.${quality.fileExtension}"
        )
        startTicker()
    }

    /**
     * モニタリング中のAudioRecordセッションをそのまま実録音へシームレスに切り替える（SPEC.md 3.12、issue #31）。
     * AudioRecordや読み取りスレッドの再起動は行わず、ゲイン値・クリッピング累積カウントも引き継ぐ。
     */
    private fun beginRecordingFromMonitoring(folderUri: Uri) {
        val activeRecorder = recorder ?: return
        val activeQuality = activeRecorder.activeQuality

        currentQuality = activeQuality
        currentFolderUri = folderUri
        currentRecordingId = UUID.randomUUID().toString()
        currentBaseName = RecordingFileNaming.baseName(Date(), activeQuality)
        partResults.clear()
        accumulatedPauseMs = 0L
        pausedByFocusLoss = false

        startForeground(NOTIFICATION_ID, notificationHelper.buildNotification(RecordingState.RECORDING, 0L))
        acquireWakeLock()

        activeRecorder.beginRecordingFromMonitoring(workDir = cacheWorkDir(), baseFileName = currentBaseName)
        startElapsedRealtime = SystemClock.elapsedRealtime()
        startCertificateJob = serviceScope.async(Dispatchers.IO) {
            issueStartCertificate(folderUri, currentBaseName)
        }

        clockReliabilityJob = serviceScope.async(Dispatchers.IO) {
            (application as HqRecorderApp).container.clockReliabilityChecker.check()
        }

        _uiState.value = _uiState.value.copy(
            state = RecordingState.RECORDING,
            elapsedMs = 0L,
            currentFileName = "$currentBaseName.${activeQuality.fileExtension}",
            errorMessage = null
        )
        startTicker()
    }

    private fun startTicker() {
        serviceScope.launch {
            while (_uiState.value.state == RecordingState.RECORDING || _uiState.value.state == RecordingState.PAUSED) {
                if (_uiState.value.state == RecordingState.RECORDING) {
                    val elapsed = SystemClock.elapsedRealtime() - startElapsedRealtime - accumulatedPauseMs
                    _uiState.value = _uiState.value.copy(elapsedMs = elapsed)
                    notificationHelper.notify(
                        NOTIFICATION_ID,
                        notificationHelper.buildNotification(RecordingState.RECORDING, elapsed, _uiState.value.markerCount)
                    )
                }
                delay(500)
            }
        }
    }

    /** ユーザー操作（通知/UI）による手動一時停止。フォーカス再獲得時の自動再開対象にはしない。 */
    fun pauseRecording() {
        pausedByFocusLoss = false
        pauseRecordingInternal()
    }

    /** ユーザー操作（通知/UI）による手動再開。 */
    fun resumeRecording() {
        pausedByFocusLoss = false
        resumeRecordingInternal()
    }

    private fun pauseRecordingInternal() {
        if (_uiState.value.state != RecordingState.RECORDING) return
        recorder?.pause()
        pauseStartedAt = SystemClock.elapsedRealtime()
        _uiState.value = _uiState.value.copy(state = RecordingState.PAUSED)
        notificationHelper.notify(
            NOTIFICATION_ID,
            notificationHelper.buildNotification(RecordingState.PAUSED, _uiState.value.elapsedMs, _uiState.value.markerCount)
        )
    }

    /**
     * 「今鳴った」マーカーを記録する（SPEC.md 3.13、issue #41）。RECORDING中のみ有効。
     * part切り替え中はファイル処理の完了を待つため、メインスレッドを塞がないようIOスレッドで実行する。
     */
    fun addMarker() {
        if (_uiState.value.state != RecordingState.RECORDING) return
        val activeRecorder = recorder ?: return
        serviceScope.launch(Dispatchers.IO) {
            val count = activeRecorder.addMarker() ?: return@launch
            if (recorder !== activeRecorder) return@launch
            _uiState.update { it.copy(markerCount = count) }
            vibrateShort()
            val state = _uiState.value
            if (state.state == RecordingState.RECORDING || state.state == RecordingState.PAUSED) {
                notificationHelper.notify(
                    NOTIFICATION_ID,
                    notificationHelper.buildNotification(state.state, state.elapsedMs, count)
                )
            }
        }
    }

    private fun vibrateShort() {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        runCatching { vibrator.vibrate(VibrationEffect.createOneShot(MARKER_VIBRATION_MS, VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    private fun resumeRecordingInternal() {
        if (_uiState.value.state != RecordingState.PAUSED) return
        accumulatedPauseMs += SystemClock.elapsedRealtime() - pauseStartedAt
        recorder?.resume()
        _uiState.value = _uiState.value.copy(state = RecordingState.RECORDING)
    }

    private fun handleAudioFocusChange(focusChange: Int) {
        val changeType = when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> AudioFocusChangeType.LOST_PERMANENTLY
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> AudioFocusChangeType.LOST_TRANSIENT
            AudioManager.AUDIOFOCUS_GAIN -> AudioFocusChangeType.GAINED
            else -> return
        }
        when (AudioFocusDecision.decide(changeType, audioFocusPolicy, pausedByFocusLoss)) {
            AudioFocusAction.PAUSE -> {
                pausedByFocusLoss = true
                pauseRecordingInternal()
            }
            AudioFocusAction.RESUME -> {
                pausedByFocusLoss = false
                resumeRecordingInternal()
            }
            AudioFocusAction.NONE -> Unit
        }
    }

    private fun requestAudioFocus() {
        @Suppress("DEPRECATION")
        audioManager?.requestAudioFocus(
            audioFocusChangeListener,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN
        )
    }

    private fun abandonAudioFocus() {
        @Suppress("DEPRECATION")
        audioManager?.abandonAudioFocus(audioFocusChangeListener)
    }

    fun stopRecording() {
        if (_uiState.value.state == RecordingState.IDLE) return
        _uiState.value = _uiState.value.copy(state = RecordingState.STOPPING)
        recorder?.stop()
        recorder = null
        releaseWakeLock()
        abandonAudioFocus()
        audioFocusPolicyCollectorJob?.cancel()
        finalizeRecording()
        _uiState.value = RecordingUiState(state = RecordingState.IDLE)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun finalizeRecording() {
        val folderUri = currentFolderUri ?: return
        val app = application as HqRecorderApp
        val repo = app.container.recordingRepository

        val destUris = mutableListOf<Uri>()
        val copiedParts = mutableListOf<AudioFileWriterResult>()
        val readOnlyStatuses = mutableListOf<ReadOnlyStatus>()

        for (part in partResults) {
            val localFile = File(part.filePath)
            val mime = if (currentQuality.formatType == AudioFormatType.WAV) "audio/wav" else "audio/mp4"
            runCatching {
                val destUri = SafStorageManager.createFileInFolder(this, folderUri, localFile.name, mime)
                    ?: throw IllegalStateException("保存先にファイルを作成できません")
                SafStorageManager.copyLocalFileIntoUri(this, localFile, destUri)
                destUris.add(destUri)
                copiedParts.add(part)
                readOnlyStatuses.add(SafStorageManager.tryMakeReadOnly(destUri))
            }.onFailure {
                _uiState.value = _uiState.value.copy(errorMessage = "保存に失敗しました: ${it.message}")
            }
            localFile.delete()

            part.chainSidecarPath?.let { chainSidecarPath ->
                val chainFile = File(chainSidecarPath)
                runCatching {
                    if (chainFile.exists()) {
                        val chainDestUri = SafStorageManager.createFileInFolder(this, folderUri, chainFile.name, "application/json")
                            ?: throw IllegalStateException("区間ハッシュチェーンファイルを作成できません")
                        SafStorageManager.copyLocalFileIntoUri(this, chainFile, chainDestUri)
                    }
                }
                chainFile.delete()
            }

            // 「今鳴った」マーカー（SPEC.md 3.13）も各partと同じ保存先フォルダへコピーする。
            part.markerSidecarPath?.let { markerSidecarPath ->
                val markerFile = File(markerSidecarPath)
                runCatching {
                    if (markerFile.exists()) {
                        val markerDestUri = SafStorageManager.createFileInFolder(
                            this, folderUri, markerFile.name, MarkerLabelFormat.MIME_TYPE
                        ) ?: throw IllegalStateException("マーカーファイルを作成できません")
                        SafStorageManager.copyLocalFileIntoUri(this, markerFile, markerDestUri)
                    }
                }.onFailure {
                    _uiState.value = _uiState.value.copy(errorMessage = "マーカーの保存に失敗しました: ${it.message}")
                }
                markerFile.delete()
            }
        }

        if (destUris.isEmpty()) return

        val readOnlyStatus = when {
            readOnlyStatuses.isEmpty() -> null
            readOnlyStatuses.all { it == ReadOnlyStatus.APPLIED } -> ReadOnlyStatus.APPLIED
            readOnlyStatuses.any { it == ReadOnlyStatus.FAILED } -> ReadOnlyStatus.FAILED
            else -> ReadOnlyStatus.UNSUPPORTED
        }

        val metadata = RecordingMetadata(
            id = currentRecordingId,
            displayName = currentBaseName,
            fileUri = destUris.first().toString(),
            folderUri = folderUri.toString(),
            createdAtEpochMs = System.currentTimeMillis(),
            durationMs = copiedParts.totalDurationMs(),
            fileSizeBytes = copiedParts.totalSizeBytes(),
            formatType = currentQuality.formatType.name,
            sampleRateHz = currentQuality.sampleRateHz,
            bitDepth = currentQuality.bitDepth,
            aacBitrateBps = currentQuality.aacBitrateBps,
            certificateStatus = CertificateStatus.NONE.name,
            readOnlyStatus = readOnlyStatus?.name
        )
        repo.addRecording(metadata)
        app.container.custodyLogManager.append(CustodyAction.CREATED, metadata.id, metadata.createdAtEpochMs)

        val pendingStartCertificateJob = startCertificateJob
        serviceScope.launch {
            var current = metadata
            val clockResult = clockReliabilityJob?.await()
            val startCert = pendingStartCertificateJob?.await()
            if (clockResult != null || startCert != null) {
                current = current.copy(
                    clockReliability = clockResult?.reliability?.name,
                    clockOffsetMs = clockResult?.offsetMs,
                    startCertificateFileUri = startCert?.fileUri,
                    startCertificateIssuedAtEpochMs = startCert?.issuedAtEpochMs
                )
                repo.updateRecording(current)
            }

            val settings = app.container.settingsRepository.settingsFlow.first()

            if (settings.certificateEnabled) {
                val signResult = runCatching { app.container.deviceSigningManager.sign(current) }.getOrNull()
                if (signResult != null) {
                    current = current.copy(
                        signatureFileUri = signResult.signatureFileUri,
                        publicKeyFileUri = signResult.publicKeyFileUri
                    )
                    repo.updateRecording(current)
                }
            }

            if (settings.certificateEnabled && settings.tsaUrl.isNotBlank()) {
                val pending = current.copy(certificateStatus = CertificateStatus.PENDING.name)
                repo.updateRecording(pending)
                app.container.certificateManager.issueCertificate(
                    recording = pending,
                    tsaUrl = settings.tsaUrl,
                    authHeader = settings.tsaAuthHeader
                )
            }
        }
    }

    /**
     * 録音開始直後にnonceを生成しTSAへ送信、開始時刻証明(9.1)のTSRを終了時刻証明とペアで保存する。
     * 証明書機能が無効な場合はnullを返し、終了時刻証明のみで運用する。
     */
    private suspend fun issueStartCertificate(folderUri: Uri, baseName: String): StartCertificateResult? {
        val app = application as HqRecorderApp
        val settings = app.container.settingsRepository.settingsFlow.first()
        if (!settings.certificateEnabled || settings.tsaUrl.isBlank()) return null

        return runCatching {
            val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val nonceHash = Sha256.hash(nonce)
            val tokenBytes = TimestampClient(settings.tsaUrl, settings.tsaAuthHeader)
                .requestTimestamp(nonceHash)
            val sidecarUri = SafStorageManager.writeSidecarNextToFile(
                context = this,
                folderUri = folderUri,
                sidecarName = "$baseName.start.tsr",
                bytes = tokenBytes,
                mimeType = "application/timestamp-reply"
            )
            StartCertificateResult(sidecarUri.toString(), System.currentTimeMillis())
        }.getOrNull()
    }

    private fun cacheWorkDir(): File = File(cacheDir, "recording_tmp").apply { mkdirs() }

    private fun acquireWakeLock() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HqRecorder:RecordingWakeLock").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onLevel(level: AudioLevel) {
        _uiState.value = _uiState.value.copy(level = level)
    }

    override fun onPartFinished(result: AudioFileWriterResult) {
        partResults.add(result)
    }

    override fun onError(error: Throwable) {
        _uiState.value = _uiState.value.copy(errorMessage = error.message)
    }

    override fun onGainAutoReduced(newGainDb: Float) {
        _uiState.value = _uiState.value.copy(autoGainReductionDb = newGainDb)
        val app = application as HqRecorderApp
        serviceScope.launch { app.container.settingsRepository.updateGainDb(newGainDb) }
    }

    /** ユーザーが手動でゲインスライダーを操作した際に、自動調整表示ラベルを消去する（SPEC.md 3.8.1、issue #32）。 */
    fun clearAutoGainReductionNotice() {
        _uiState.value = _uiState.value.copy(autoGainReductionDb = null)
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        abandonAudioFocus()
        audioFocusPolicyCollectorJob?.cancel()
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_PAUSE = "com.hqrecorder.app.action.PAUSE"
        const val ACTION_RESUME = "com.hqrecorder.app.action.RESUME"
        const val ACTION_STOP = "com.hqrecorder.app.action.STOP"
        const val ACTION_MARKER = "com.hqrecorder.app.action.MARKER"
        private const val MARKER_VIBRATION_MS = 50L
    }
}
