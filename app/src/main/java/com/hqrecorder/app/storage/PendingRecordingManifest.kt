package com.hqrecorder.app.storage

import kotlinx.serialization.Serializable

/**
 * 作業ディレクトリ(`filesDir/recording_work/<録音ID>/`)に置く録音情報 `session.json`(SPEC.md 3.4.1、DESIGN.md 4.15)。
 * 保存先への保存が完了するまで残り、保存に失敗した録音・強制終了で残った録音の回収に使う。
 */
@Serializable
data class PendingRecordingManifest(
    val recordingId: String,
    val baseName: String,
    val folderUri: String,
    val formatType: String,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val aacBitrateBps: Int,
    val createdAtEpochMs: Long,
    val startCertificateFileUri: String? = null,
    val startCertificateIssuedAtEpochMs: Long? = null,
    /** partファイル名 → 状態。録音中のpartは確定するまで載らないことがある(回収時はファイルの実在から判定する)。 */
    val parts: Map<String, PendingPart> = emptyMap()
) {
    fun withPart(fileName: String, update: (PendingPart) -> PendingPart): PendingRecordingManifest =
        copy(parts = parts + (fileName to update(parts[fileName] ?: PendingPart())))
}

@Serializable
data class PendingPart(
    /** 録音エンジンがpartを閉じた(ヘッダ確定済み)場合true。falseのWAVは回収時にヘッダを修復する。 */
    val finalized: Boolean = false,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    /** 区間ハッシュチェーンの作業ファイル名(確定済みpartのみ)。 */
    val chainFileName: String? = null,
    /** 保存先へのコピーが成功したドキュメントURI。 */
    val savedUri: String? = null,
    /** 保存先に作成済みでコピーが完了していないドキュメントURI(強制終了時は回収時に削除して保存し直す)。 */
    val copyingUri: String? = null
)
