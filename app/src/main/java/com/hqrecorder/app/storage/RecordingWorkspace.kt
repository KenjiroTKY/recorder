package com.hqrecorder.app.storage

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 録音ごとの作業ディレクトリ(`<root>/<録音ID>/`)と、その中の `session.json` を管理する(DESIGN.md 4.15)。
 * [root]は本番では `filesDir/recording_work`。OSに自動削除されるキャッシュ領域は使わない(SPEC.md 3.4.1)。
 */
class RecordingWorkspace(val root: File) {

    private val json = Json { ignoreUnknownKeys = true }

    fun sessionDir(recordingId: String): File = File(root, recordingId)

    fun create(manifest: PendingRecordingManifest): File {
        val dir = sessionDir(manifest.recordingId).apply { mkdirs() }
        write(manifest)
        return dir
    }

    fun read(recordingId: String): PendingRecordingManifest? {
        val file = File(sessionDir(recordingId), MANIFEST_FILE_NAME)
        if (!file.exists()) return null
        return runCatching { json.decodeFromString<PendingRecordingManifest>(file.readText()) }.getOrNull()
    }

    /** 一時ファイルへ書いてから置き換える(書き込み途中で強制終了しても壊れたsession.jsonを残さない)。 */
    @Synchronized
    fun write(manifest: PendingRecordingManifest) {
        val dir = sessionDir(manifest.recordingId).apply { mkdirs() }
        val tmp = File(dir, "$MANIFEST_FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(manifest))
        val target = File(dir, MANIFEST_FILE_NAME)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) throw IllegalStateException("session.jsonを更新できません: $target")
        }
    }

    /** 読み込み→変更→書き込みを直列に行う。session.jsonが無い場合は何もしない。 */
    @Synchronized
    fun update(recordingId: String, change: (PendingRecordingManifest) -> PendingRecordingManifest): PendingRecordingManifest? {
        val current = read(recordingId) ?: return null
        val updated = change(current)
        write(updated)
        return updated
    }

    /** session.jsonを持つ作業ディレクトリの録音IDを列挙する。session.jsonの無いディレクトリは対象外。 */
    fun listRecordingIds(): List<String> =
        root.listFiles().orEmpty()
            .filter { it.isDirectory && File(it, MANIFEST_FILE_NAME).exists() }
            .map { it.name }
            .sorted()

    fun delete(recordingId: String) {
        sessionDir(recordingId).deleteRecursively()
    }

    companion object {
        const val MANIFEST_FILE_NAME = "session.json"
    }
}
