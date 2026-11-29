package com.hqrecorder.app.storage

/**
 * このプロセスで録音中・保存中の録音IDの集合(DESIGN.md 4.15)。
 * 未保存の録音の回収([PendingRecordingRecovery])が、進行中の録音の作業ディレクトリに触れないようにする。
 * プロセスが終了すると空になるため、強制終了で残った録音は次回起動時に回収対象になる。
 */
object ActiveRecordingSessions {
    private val ids = mutableSetOf<String>()

    @Synchronized fun add(id: String) { ids += id }

    @Synchronized fun remove(id: String) { ids -= id }

    @Synchronized fun contains(id: String): Boolean = id in ids
}
