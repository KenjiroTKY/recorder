package com.hqrecorder.app.storage

/**
 * 作業ディレクトリに残った録音の各partを、どう保存するかを判定する純粋ロジック(SPEC.md 3.4.1、DESIGN.md 4.15)。
 */
object PendingRecoveryPlanner {

    enum class PartKind {
        /** 録音エンジンが閉じた(ヘッダ確定済み)part。そのまま保存する。 */
        FINALIZED,
        /** 録音中に強制終了したWAV。ヘッダを実サイズから修復してから保存する。 */
        NEEDS_WAV_REPAIR,
        /** 録音中に強制終了したAAC。m4aの確定ができないためそのまま保存する。 */
        UNFINISHED_AAC
    }

    data class PartPlan(
        val fileName: String,
        val partIndex: Int,
        val kind: PartKind,
        /** 前回の保存が途中で止まり、保存先に残っている作りかけのドキュメント。先に削除する。 */
        val staleCopyUri: String?
    )

    private val partSuffixRegex = Regex("_part(\\d+)$")

    /**
     * @param audioFileNames 作業ディレクトリ内に実在する音声ファイル(.wav/.m4a)の名前
     * @return 保存が必要なpartをpart番号順に返す。保存済み(savedUri有り)のpartは含めない
     */
    fun plan(manifest: PendingRecordingManifest, audioFileNames: Collection<String>): List<PartPlan> {
        val extension = if (manifest.formatType == "AAC") "m4a" else "wav"
        return audioFileNames
            .filter { it.substringAfterLast('.', "").lowercase() == extension }
            .mapNotNull { name ->
                val part = manifest.parts[name]
                if (part?.savedUri != null) return@mapNotNull null
                val kind = when {
                    part?.finalized == true -> PartKind.FINALIZED
                    extension == "wav" -> PartKind.NEEDS_WAV_REPAIR
                    else -> PartKind.UNFINISHED_AAC
                }
                PartPlan(name, partIndex(name), kind, part?.copyingUri)
            }
            .sortedWith(compareBy({ it.partIndex }, { it.fileName }))
    }

    /** `<base>.wav` は1、`<base>_partN.wav` はN。 */
    fun partIndex(fileName: String): Int {
        val nameWithoutExt = fileName.substringBeforeLast('.')
        return partSuffixRegex.find(nameWithoutExt)?.groupValues?.get(1)?.toIntOrNull() ?: 1
    }

    /** 全partの合計バイト数に対するコピー済みバイト数の割合(0〜100)。合計0Bのときは100。 */
    fun progressPercent(copiedBytes: Long, totalBytes: Long): Int {
        if (totalBytes <= 0L) return 100
        return ((copiedBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
    }
}
