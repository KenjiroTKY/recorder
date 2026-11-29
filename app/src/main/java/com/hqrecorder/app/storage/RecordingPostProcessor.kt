package com.hqrecorder.app.storage

import com.hqrecorder.app.core.AppContainer
import com.hqrecorder.app.time.ClockReliabilityChecker
import kotlinx.coroutines.flow.first

/**
 * 録音一覧へ新規登録した録音に対する後処理(時刻源の信頼性・開始時刻証明の記録、端末署名、TSAによる電子証明書)。
 * 録音停止時の保存と、未保存の録音の回収(SPEC.md 3.4.1)で共通に使う。
 */
class RecordingPostProcessor(private val container: AppContainer) {

    suspend fun process(
        metadata: RecordingMetadata,
        clockResult: ClockReliabilityChecker.CheckResult? = null,
        startCertificateFileUri: String? = null,
        startCertificateIssuedAtEpochMs: Long? = null
    ) {
        val repo = container.recordingRepository
        var current = metadata
        if (clockResult != null || startCertificateFileUri != null) {
            current = current.copy(
                clockReliability = clockResult?.reliability?.name ?: current.clockReliability,
                clockOffsetMs = clockResult?.offsetMs ?: current.clockOffsetMs,
                startCertificateFileUri = startCertificateFileUri ?: current.startCertificateFileUri,
                startCertificateIssuedAtEpochMs = startCertificateIssuedAtEpochMs ?: current.startCertificateIssuedAtEpochMs
            )
            repo.updateRecording(current)
        }

        val settings = container.settingsRepository.settingsFlow.first()

        if (settings.certificateEnabled) {
            val signResult = runCatching { container.deviceSigningManager.sign(current) }.getOrNull()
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
            container.certificateManager.issueCertificate(
                recording = pending,
                tsaUrl = settings.tsaUrl,
                authHeader = settings.tsaAuthHeader
            )
        }
    }
}
