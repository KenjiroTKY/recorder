package com.hqrecorder.app.storage

import kotlinx.serialization.Serializable

@Serializable
data class RecordingMetadata(
    val id: String,
    val displayName: String,
    val fileUri: String,
    val folderUri: String,
    val createdAtEpochMs: Long,
    val durationMs: Long,
    val fileSizeBytes: Long,
    val formatType: String,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val aacBitrateBps: Int,
    val certificateStatus: String,
    val certificateFileUri: String? = null,
    val certificateIssuedAtEpochMs: Long? = null,
    val certificateTsaUrl: String? = null,
    val clockReliability: String? = null,
    val clockOffsetMs: Long? = null,
    val startCertificateFileUri: String? = null,
    val startCertificateIssuedAtEpochMs: Long? = null,
    val signatureFileUri: String? = null,
    val publicKeyFileUri: String? = null,
    val readOnlyStatus: String? = null,
    /**
     * 削除保護(ロック)フラグ。true の録音は 3.7 の個別削除から保護される(SPEC.md 3.10)。
     * 3.6 の読み取り専用化(readOnlyStatus / 実ファイル属性)とは独立した論理フラグで、
     * 付与・解除で実ファイル属性やSAF権限は変更しない。新規録音・インポート録音はデフォルト未ロック。
     */
    val locked: Boolean = false,
    /**
     * 論理ラベル(カスタム表示名)。一覧で自動生成名の下にサブラベルとして併記する(SPEC.md 3.11)。
     * アプリ内インデックスにのみ保持し、実ファイル名・SAF権限は変更しない。全録音で利用可能で、
     * 電子証明書付き録音における唯一の名前付け手段となる。未設定は null。
     */
    val customLabel: String? = null,
    /**
     * メモ(アノテーション)。名前とは別の自由記述。実ファイルには書き込まず、
     * アプリ内インデックスにのみ保持する(SPEC.md 3.11)。未設定は null。
     */
    val note: String? = null
)
