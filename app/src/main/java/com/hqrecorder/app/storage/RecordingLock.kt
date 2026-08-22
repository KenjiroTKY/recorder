package com.hqrecorder.app.storage

/**
 * 録音の削除保護(ロック)に関する純粋ロジック(SPEC.md 3.10)。
 * Android Context に依存しないユニットテスト対象として、
 * RecordingRepository / RecordingListViewModel から分離する。
 *
 * ロックはアプリ内インデックス上の論理フラグ(RecordingMetadata.locked)のみを扱い、
 * 実ファイル属性やSAF権限(3.6の読み取り専用化)は変更しない。
 */
object RecordingLock {

    /** ロック中の録音は 3.7 の個別削除ができない。 */
    fun canDelete(recording: RecordingMetadata): Boolean = !recording.locked

    /**
     * 指定IDの録音のロックフラグを更新した新しいリストを返す。
     * 対象が存在しない、または値が変わらない場合は、内容の等しいリストを返す
     * (呼び出し側は元リストとの等価比較で永続化要否を判断できる)。
     */
    fun apply(
        recordings: List<RecordingMetadata>,
        id: String,
        locked: Boolean
    ): List<RecordingMetadata> =
        recordings.map { if (it.id == id) it.copy(locked = locked) else it }
}
