package com.hqrecorder.app.audio

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SPEC.md 3.3の命名規則（`yyyyMMdd_HHmmss_<品質タグ>.拡張子`）と、
 * 長時間録音時のパート分割ファイル名（`_part2`, `_part3`...）を決定する純粋関数群。
 */
object RecordingFileNaming {

    private fun timestampFormat() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun baseName(date: Date, quality: AudioQuality): String {
        val timeTag = timestampFormat().format(date)
        return "${timeTag}_${quality.qualityTag}"
    }

    fun partFileName(baseFileName: String, extension: String, partIndex: Int): String {
        val suffix = if (partIndex <= 1) "" else "_part$partIndex"
        return "$baseFileName$suffix.$extension"
    }

    private val wavTagRegex = Regex("WAV(\\d+)-(\\d+)")
    private val aacTagRegex = Regex("AAC(\\d+)")

    /** 命名規則の安定部分(タイムスタンプ＋品質タグ、例: `20260729_143210_WAV48-24`)を先頭に持つ場合のみ一致する。 */
    private val stablePrefixRegex = Regex("^(\\d{8}_\\d{6}_(?:WAV\\d+-\\d+|AAC\\d+))")

    /** ファイル名として使用できない文字(パス区切り・予約文字・制御文字)。 */
    private val invalidFileNameCharsRegex = Regex("[/\\\\:*?\"<>|\\x00-\\x1F]")
    private val whitespaceRunRegex = Regex("\\s+")

    /**
     * ベース名(拡張子・`_partN`なし)から、命名規則の安定部分(タイムスタンプ＋品質タグ)を抽出する
     * (SPEC.md 3.11)。命名規則に一致しない場合はnull(SAFリネームで命名規則を維持できないため不可)。
     */
    fun stablePrefix(baseNameWithoutExt: String): String? =
        stablePrefixRegex.find(baseNameWithoutExt)?.groupValues?.get(1)

    /**
     * ユーザー入力の名前をファイル名の一部として安全な形へサニタイズする(SPEC.md 3.11)。
     * 使用不可文字を除去し、連続する空白を`_`へ、前後の`_`と`.`を除去する。空になり得る。
     */
    fun sanitizeLabelForFileName(input: String): String =
        input.trim()
            .replace(invalidFileNameCharsRegex, "")
            .replace(whitespaceRunRegex, "_")
            .trim('_', '.')

    /**
     * SAFリネーム後のベース名(拡張子・`_partN`なし)を求める(SPEC.md 3.11)。
     * タイムスタンプ＋品質タグは維持し、サニタイズ済みのユーザー名を`_`区切りで付加する。
     * ユーザー名が空(全文字が無効等)の場合は自動生成名(安定部分のみ)へ戻す。
     * 命名規則の安定部分を抽出できない場合はnull(SAFリネーム不可)。
     */
    fun renamedBaseName(currentBaseNameWithoutExt: String, userLabel: String): String? {
        val prefix = stablePrefix(currentBaseNameWithoutExt) ?: return null
        val sanitized = sanitizeLabelForFileName(userLabel)
        return if (sanitized.isEmpty()) prefix else "${prefix}_$sanitized"
    }

    /**
     * ファイル名変更(SPEC.md 3.11)で一緒に改名するファイルの改名後の名前を求める。
     * 対象は各partの音声(`oldBase(_partN)?.ext`)と、各partのマーカーファイル
     * (`oldBase(_partN)?_markers.txt`、SPEC.md 3.13)。`_partN`は維持する。対象外ならnull。
     */
    fun renamedRelatedFileName(fileName: String, oldBase: String, newBase: String, audioExt: String): String? {
        val base = Regex.escape(oldBase)
        Regex("^$base(_part\\d+)?\\.${Regex.escape(audioExt)}$").matchEntire(fileName)?.let {
            return "$newBase${it.groupValues[1]}.$audioExt"
        }
        val markerSuffix = MarkerLabelFormat.FILE_SUFFIX
        Regex("^$base(_part\\d+)?${Regex.escape(markerSuffix)}$").matchEntire(fileName)?.let {
            return "$newBase${it.groupValues[1]}$markerSuffix"
        }
        return null
    }

    /**
     * 命名規則の安定部分より後ろにあるユーザー付加名を取り出す(SPEC.md 3.11、編集UIの初期値用)。
     * `_partN`は事前に取り除いた前提。付加名が無い/命名規則に一致しない場合は空文字。
     */
    fun userLabelFromBaseName(baseNameWithoutExt: String): String {
        val prefix = stablePrefix(baseNameWithoutExt) ?: return ""
        return baseNameWithoutExt.removePrefix(prefix).removePrefix("_")
    }

    /**
     * baseName()の逆変換。保存先フォルダ走査でインデックス外のファイルを取り込む際(SPEC.md 3.9)、
     * ファイル名に含まれる品質タグをベストエフォートで推測する。命名規則に一致しない場合はnull(不明)。
     */
    fun parseQualityFromFileName(fileNameWithoutExtension: String): ParsedFileQuality? {
        wavTagRegex.find(fileNameWithoutExtension)?.let { match ->
            val sampleRateKHz = match.groupValues[1].toIntOrNull() ?: return null
            val bitDepth = match.groupValues[2].toIntOrNull() ?: return null
            return ParsedFileQuality(AudioFormatType.WAV, sampleRateKHz * 1000, bitDepth, 0)
        }
        aacTagRegex.find(fileNameWithoutExtension)?.let { match ->
            val kbps = match.groupValues[1].toIntOrNull() ?: return null
            return ParsedFileQuality(AudioFormatType.AAC, 0, 0, kbps * 1000)
        }
        return null
    }
}

data class ParsedFileQuality(
    val formatType: AudioFormatType,
    val sampleRateHz: Int,
    val bitDepth: Int,
    val aacBitrateBps: Int
)
