package com.hqrecorder.app.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.hqrecorder.app.audio.MarkerLabelFormat
import com.hqrecorder.app.audio.RecordingFileNaming
import java.io.File

/**
 * Storage Access Framework経由でユーザーが選択した保存先フォルダへの
 * 永続権限付与・ファイル作成・書き込みをまとめるユーティリティ。
 */
object SafStorageManager {

    fun persistPermission(context: Context, treeUri: Uri) {
        context.contentResolver.takePersistableUriPermission(
            treeUri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }

    /**
     * 現在の保存先設定を、設定画面での表示用ステータスへ解決する(SPEC.md 3.3.1)。
     * フォルダ削除・SDカード取り外し等でアクセス不能になっている場合はINACCESSIBLEを返す。
     */
    fun resolveFolderStatus(context: Context, folderUriString: String?): SaveFolderStatus {
        if (folderUriString == null) return SaveFolderStatus.NotSet
        val doc = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(folderUriString)) }.getOrNull()
        return if (doc != null && doc.exists() && doc.canWrite()) {
            SaveFolderStatus.Accessible(doc.name ?: folderUriString)
        } else {
            SaveFolderStatus.Inaccessible
        }
    }

    fun createFileInFolder(context: Context, folderUri: Uri, displayName: String, mimeType: String): Uri? {
        val dir = DocumentFile.fromTreeUri(context, folderUri) ?: return null
        return dir.createFile(mimeType, displayName)?.uri
    }

    /**
     * ローカルファイルを保存先ドキュメントへコピーする。[onBytesCopied]にはコピーした増分バイト数を渡す
     * (保存中の進捗表示用、SPEC.md 3.4.1)。
     */
    fun copyLocalFileIntoUri(
        context: Context,
        localFile: File,
        destUri: Uri,
        onBytesCopied: (Long) -> Unit = {}
    ) {
        val out = context.contentResolver.openOutputStream(destUri, "w")
            ?: throw IllegalStateException("保存先に書き込めません: $destUri")
        out.use { output ->
            localFile.inputStream().use { input ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    onBytesCopied(read.toLong())
                }
            }
        }
    }

    /** 保存先のドキュメントを削除する(保存失敗時に0B・途中までのファイルを残さないため、SPEC.md 3.4.1)。 */
    fun deleteDocument(context: Context, uri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)

    private const val COPY_BUFFER_SIZE = 1 shl 20

    fun writeSidecarNextToFile(
        context: Context,
        folderUri: Uri,
        sidecarName: String,
        bytes: ByteArray,
        mimeType: String = "application/octet-stream"
    ): Uri {
        val dest = createFileInFolder(context, folderUri, sidecarName, mimeType)
            ?: throw IllegalStateException("証明書ファイルを作成できませんでした")
        val out = context.contentResolver.openOutputStream(dest)
            ?: throw IllegalStateException("証明書ファイルに書き込めませんでした")
        out.use { it.write(bytes) }
        return dest
    }

    /**
     * 保存後の読み取り専用化(9.6)。ExternalStorageProvider経由のドキュメントに限り
     * 実ファイルパスを解決し書き込み属性を落とす。それ以外のプロバイダは非対応として扱う。
     */
    fun tryMakeReadOnly(fileUri: Uri): ReadOnlyStatus {
        val authority = fileUri.authority ?: return ReadOnlyStatus.UNSUPPORTED
        val documentId = runCatching { DocumentsContract.getDocumentId(fileUri) }.getOrNull()
            ?: return ReadOnlyStatus.UNSUPPORTED
        val localPath = ReadOnlyLocker.resolveLocalPath(authority, documentId)
            ?: return ReadOnlyStatus.UNSUPPORTED
        return try {
            val file = File(localPath)
            if (file.exists() && file.setWritable(false, false)) {
                ReadOnlyStatus.APPLIED
            } else {
                ReadOnlyStatus.FAILED
            }
        } catch (e: Exception) {
            ReadOnlyStatus.FAILED
        }
    }

    /**
     * 録音の音声本体と関連サイドカーファイル（電子証明書 `.tsr`、区間ハッシュチェーン `.chain.json`）を
     * まとめて削除する(SPEC.md 3.7 / DESIGN.md 4.8)。存在しないファイルはスキップする。
     * 1件でも削除に失敗した場合はfalseを返し、呼び出し側はメタデータを消さずに再試行可能とする。
     */
    fun deleteRecordingFiles(context: Context, recording: RecordingMetadata): Boolean {
        val targets = mutableListOf(Uri.parse(recording.fileUri))
        recording.certificateFileUri?.let { targets.add(Uri.parse(it)) }

        val audioFileName = DocumentFile.fromSingleUri(context, Uri.parse(recording.fileUri))?.name
        val folder = DocumentFile.fromTreeUri(context, Uri.parse(recording.folderUri))
        val chainDoc = audioFileName?.let { folder?.findFile("$it.chain.json") }
        // 「今鳴った」マーカー(SPEC.md 3.13)は削除する音声ファイルに対応する分のみ削除する。
        val markerDoc = audioFileName?.let { folder?.findFile(MarkerLabelFormat.markerFileNameForAudioFile(it)) }

        var allSucceeded = true
        for (uri in targets) {
            val doc = DocumentFile.fromSingleUri(context, uri)
            if (doc != null && doc.exists() && !doc.delete()) {
                allSucceeded = false
            }
        }
        for (sidecar in listOf(chainDoc, markerDoc)) {
            if (sidecar != null && sidecar.exists() && !sidecar.delete()) {
                allSucceeded = false
            }
        }
        return allSucceeded
    }

    /**
     * 録音のファイル名変更(SAFリネーム、SPEC.md 3.11)。命名規則(タイムスタンプ＋品質タグ＋拡張子)は維持し、
     * ユーザー指定名を付加する。分割パート(`_partN`)は同一ベース名へ一括改名して連番を保つ。
     * 同名衝突は拒否し、プロバイダ非対応/失敗時はファイル名を変えずに呼び出し側が論理ラベルへフォールバックする。
     * ブロッキングI/Oを伴うため、呼び出し側はIOディスパッチャ上で実行すること。
     * 呼び出し側は事前に [RecordingAnnotation.canRename] で証明書付き録音を除外すること。
     */
    fun renameRecordingFiles(context: Context, recording: RecordingMetadata, userLabel: String): RenameResult {
        val folder = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(recording.folderUri)) }.getOrNull()
            ?: return RenameResult.Unsupported

        val files = runCatching { folder.listFiles() }.getOrDefault(emptyArray()).filterNotNull()
        val part1 = files.firstOrNull { it.uri.toString() == recording.fileUri }
            ?: return RenameResult.Failed
        val currentName = part1.name ?: return RenameResult.Failed
        val ext = currentName.substringAfterLast('.', "")
        if (ext.isEmpty()) return RenameResult.Unsupported

        val oldBase = recording.displayName
        val newBase = RecordingFileNaming.renamedBaseName(oldBase, userLabel)
            ?: return RenameResult.InvalidName
        if (newBase == oldBase) return RenameResult.NoChange

        // 対象パート(`oldBase.ext` と `oldBase_partN.ext`)と、各partのマーカーファイル
        // (`oldBase(_partN)?_markers.txt`、SPEC.md 3.13)を収集し、改名後の名前を決める。
        val plan = files.filter { it.isFile }.mapNotNull { doc ->
            val name = doc.name ?: return@mapNotNull null
            RecordingFileNaming.renamedRelatedFileName(name, oldBase, newBase, ext)?.let { doc to it }
        }
        if (plan.none { (_, target) -> target.endsWith(".$ext") }) return RenameResult.Failed
        val sourceNames = plan.mapNotNull { (doc, _) -> doc.name }.toSet()

        // 既存ファイルとの同名衝突(改名対象自身を除く)を拒否する。
        val existingNames = files.mapNotNull { it.name }.toSet()
        if (plan.any { (_, target) -> target !in sourceNames && target in existingNames }) {
            return RenameResult.Collision
        }

        // part1(サフィックス無し)を先に改名し、新URIを取得する。以降のパートが失敗した場合は
        // 一部のみ改名された不整合状態となり得るため Failed を返す(呼び出し側は再同期で回復可能)。
        val ordered = plan.sortedBy { (_, target) -> if (target == "$newBase.$ext") 0 else 1 }
        var newPart1Uri: String? = null
        var anyRenamed = false
        for ((doc, target) in ordered) {
            val ok = runCatching { doc.renameTo(target) }.getOrDefault(false)
            if (!ok) return if (anyRenamed) RenameResult.Failed else RenameResult.Unsupported
            anyRenamed = true
            if (target == "$newBase.$ext") newPart1Uri = doc.uri.toString()
        }
        return RenameResult.Success(newBase, newPart1Uri ?: recording.fileUri)
    }
}

/** SAFリネーム(SPEC.md 3.11)の結果。 */
sealed class RenameResult {
    /** 改名成功。[newBaseName] は拡張子・`_partN`を除いた新ベース名、[newFileUri] は改名後のpart1のURI。 */
    data class Success(val newBaseName: String, val newFileUri: String) : RenameResult()
    /** 改名不要(結果の名前が現在と同一)。 */
    object NoChange : RenameResult()
    /** 命名規則の安定部分を抽出できず改名不可(論理ラベルのみ)。 */
    object InvalidName : RenameResult()
    /** 同名ファイルが既に存在するため拒否。 */
    object Collision : RenameResult()
    /** プロバイダが `renameTo()` に非対応(論理ラベルへフォールバック)。 */
    object Unsupported : RenameResult()
    /** 改名途中で失敗(一部改名済みの可能性、要再同期)。 */
    object Failed : RenameResult()
}
