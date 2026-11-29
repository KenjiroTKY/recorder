package com.hqrecorder.app.audio

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 「今鳴った」マーカー（SPEC.md 3.13、issue #41）のAudacityラベル形式テキストを組み立てる純粋関数群。
 * 1行1マーカー: `位置秒<TAB>位置秒<TAB>marker<連番> HH:mm:ss` + CRLF（UTF-8、BOMなし）。
 */
object MarkerLabelFormat {

    const val FILE_SUFFIX = "_markers.txt"
    const val MIME_TYPE = "text/plain"

    /** 録音ファイルのベース名（拡張子なし、`_partN`込み）からマーカーファイル名を求める。 */
    fun markerFileName(audioBaseNameWithoutExt: String): String = "$audioBaseNameWithoutExt$FILE_SUFFIX"

    /** 録音ファイル名（拡張子付き）からマーカーファイル名を求める。拡張子が無い場合は名前全体をベース名とみなす。 */
    fun markerFileNameForAudioFile(audioFileName: String): String {
        val dot = audioFileName.lastIndexOf('.')
        val base = if (dot > 0) audioFileName.substring(0, dot) else audioFileName
        return markerFileName(base)
    }

    /** そのpartへ書き込んだフレーム数から、partの先頭からの位置（秒）を求める。 */
    fun positionSec(partFramesWritten: Long, sampleRateHz: Int): Double =
        if (sampleRateHz <= 0) 0.0 else partFramesWritten.toDouble() / sampleRateHz

    /** マーカー1件分の行（CRLF付き）を作る。[index] は録音単位（全part通し）の連番で1から。 */
    fun line(
        positionSec: Double,
        index: Int,
        wallClock: Date,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val sec = String.format(Locale.US, "%.6f", positionSec)
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).apply { this.timeZone = timeZone }.format(wallClock)
        return "$sec\t$sec\tmarker$index $time\r\n"
    }
}
