package com.hqrecorder.app.storage

/**
 * 録音の名前付け(論理ラベル)・メモ(アノテーション)、およびファイル名変更可否判定に関する
 * 純粋ロジック(SPEC.md 3.11)。Android Context に依存しないユニットテスト対象として、
 * RecordingRepository / RecordingListViewModel / SafStorageManager から分離する。
 *
 * 論理ラベル(customLabel)・メモ(note)はアプリ内インデックス上の値のみを扱い、
 * 実ファイル名・実ファイル属性・SAF権限は変更しない。
 */
object RecordingAnnotation {

    /**
     * 録音に電子証明書(3.5)や証拠性強化サイドカー(3.6: 開始時刻証明・端末鍵署名・区間ハッシュチェーン)が
     * 付与されているか。これらは音声ファイル名を基準に関連付けられるため、付与済みの録音では
     * ファイル名変更(SAFリネーム)を許可しない(SPEC.md 3.11)。判定はインデックス上のフィールドで行う。
     */
    fun hasCertificateArtifacts(recording: RecordingMetadata): Boolean {
        val status = runCatching { CertificateStatus.valueOf(recording.certificateStatus) }.getOrNull()
        if (status == CertificateStatus.ISSUED || status == CertificateStatus.PENDING) return true
        return recording.certificateFileUri != null ||
            recording.startCertificateFileUri != null ||
            recording.signatureFileUri != null ||
            recording.publicKeyFileUri != null
    }

    /**
     * ファイル名変更(SAFリネーム)が許可されるか。証明書付き録音は不可(論理ラベルのみ)。
     * 録音中(Foreground Service 実行中)の録音はインデックス未登録のため一覧に現れず、
     * 実質的にリネーム対象にならない(SPEC.md 3.11 の「録音中の制限」は構造的に満たされる)。
     */
    fun canRename(recording: RecordingMetadata): Boolean = !hasCertificateArtifacts(recording)

    /**
     * 自由記述フィールド(論理ラベル・メモ)の正規化。前後空白を除去し、空文字は null(未設定)に変換する。
     * 論理ラベル・メモは表示用テキストでありファイル名ではないため、文字種の制限は課さない。
     */
    fun normalizeText(input: String?): String? = input?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * 指定IDの録音の customLabel / note を更新した新しいリストを返す(SPEC.md 3.11)。
     * 対象が存在しない、または値が変わらない場合は内容の等しいリストを返す
     * (呼び出し側は元リストとの等価比較で永続化要否を判断できる)。
     */
    fun applyAnnotation(
        recordings: List<RecordingMetadata>,
        id: String,
        customLabel: String?,
        note: String?
    ): List<RecordingMetadata> =
        recordings.map { if (it.id == id) it.copy(customLabel = customLabel, note = note) else it }
}
