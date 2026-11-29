package com.hqrecorder.app.audio

import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** TEST_SPEC.md 2.3.3 / 2.4.3: ファイル命名規則とパート分割ファイル名の検証。 */
class RecordingFileNamingTest {

    @Test
    fun baseName_matchesNamingConventionAndEmbedsQualityTag() {
        val name = RecordingFileNaming.baseName(Date(), AudioQuality.HIGH_WAV)
        assertTrue(
            "expected yyyyMMdd_HHmmss_<qualityTag> but was $name",
            Regex("""^\d{8}_\d{6}_WAV48-24$""").matches(name)
        )
    }

    @Test
    fun partFileName_firstPartHasNoSuffix() {
        val name = RecordingFileNaming.partFileName("20260802_120000_WAV44-16", "wav", partIndex = 1)
        assertEquals("20260802_120000_WAV44-16.wav", name)
    }

    @Test
    fun partFileName_subsequentPartsAreNumbered() {
        val part2 = RecordingFileNaming.partFileName("20260802_120000_WAV44-16", "wav", partIndex = 2)
        val part3 = RecordingFileNaming.partFileName("20260802_120000_WAV44-16", "wav", partIndex = 3)
        assertEquals("20260802_120000_WAV44-16_part2.wav", part2)
        assertEquals("20260802_120000_WAV44-16_part3.wav", part3)
    }

    /** SPEC.md 3.9: フォルダ走査でインポートしたファイル名からの品質推測(WAV)。 */
    @Test
    fun parseQualityFromFileName_recognizesWavTag() {
        val quality = RecordingFileNaming.parseQualityFromFileName("20260802_120000_WAV48-24")
        assertEquals(ParsedFileQuality(AudioFormatType.WAV, 48_000, 24, 0), quality)
    }

    /** SPEC.md 3.9: AACタグの推測、およびパート分割サフィックスが付いていても解決できること。 */
    @Test
    fun parseQualityFromFileName_recognizesAacTagWithPartSuffix() {
        val quality = RecordingFileNaming.parseQualityFromFileName("20260802_120000_AAC128_part2")
        assertEquals(ParsedFileQuality(AudioFormatType.AAC, 0, 0, 128_000), quality)
    }

    /** SPEC.md 3.9: 命名規則に一致しないファイル名は「不明」(null)として扱う。 */
    @Test
    fun parseQualityFromFileName_returnsNullForUnrecognizedName() {
        val quality = RecordingFileNaming.parseQualityFromFileName("voice_memo_001")
        assertEquals(null, quality)
    }

    /** SPEC.md 3.11: 命名規則の安定部分(タイムスタンプ＋品質タグ)の抽出。 */
    @Test
    fun stablePrefix_extractsTimestampAndQualityTag() {
        assertEquals("20260729_143210_WAV48-24", RecordingFileNaming.stablePrefix("20260729_143210_WAV48-24"))
        assertEquals("20260729_143210_WAV48-24", RecordingFileNaming.stablePrefix("20260729_143210_WAV48-24_会議メモ"))
        assertEquals("20260729_143210_AAC256", RecordingFileNaming.stablePrefix("20260729_143210_AAC256_面談"))
        assertEquals(null, RecordingFileNaming.stablePrefix("voice_memo_001"))
    }

    /** SPEC.md 3.11: ファイル名として不正な文字のサニタイズ。 */
    @Test
    fun sanitizeLabelForFileName_removesInvalidCharsAndCollapsesWhitespace() {
        assertEquals("会議_メモ", RecordingFileNaming.sanitizeLabelForFileName("  会議  メモ  "))
        assertEquals("abc", RecordingFileNaming.sanitizeLabelForFileName("a/b\\c"))
        assertEquals("name", RecordingFileNaming.sanitizeLabelForFileName("na*me?"))
        assertEquals("", RecordingFileNaming.sanitizeLabelForFileName("///"))
    }

    /** SPEC.md 3.11: リネーム後ベース名は安定部分を維持しユーザー名を付加する。既存のユーザー名は置き換える。 */
    @Test
    fun renamedBaseName_keepsStablePrefixAndAppendsSanitizedLabel() {
        assertEquals(
            "20260729_143210_WAV48-24_会議メモ",
            RecordingFileNaming.renamedBaseName("20260729_143210_WAV48-24", "会議メモ")
        )
        // 既存のユーザー名は保持せず、安定部分から付け直す。
        assertEquals(
            "20260729_143210_WAV48-24_面談",
            RecordingFileNaming.renamedBaseName("20260729_143210_WAV48-24_会議メモ", "面談")
        )
    }

    /** SPEC.md 3.11: ユーザー名が空になる場合は自動生成名(安定部分のみ)へ戻す。 */
    @Test
    fun renamedBaseName_emptyLabelRevertsToStablePrefix() {
        assertEquals(
            "20260729_143210_WAV48-24",
            RecordingFileNaming.renamedBaseName("20260729_143210_WAV48-24_会議メモ", "   ")
        )
    }

    /** SPEC.md 3.11: 命名規則に一致しないベース名はリネーム不可(null)。 */
    @Test
    fun renamedBaseName_returnsNullWhenNamingConventionAbsent() {
        assertEquals(null, RecordingFileNaming.renamedBaseName("voice_memo_001", "会議"))
    }

    /** SPEC.md 3.11: 編集UI初期値用のユーザー付加名の抽出。 */
    @Test
    fun userLabelFromBaseName_extractsAppendedLabel() {
        assertEquals("会議メモ", RecordingFileNaming.userLabelFromBaseName("20260729_143210_WAV48-24_会議メモ"))
        assertEquals("", RecordingFileNaming.userLabelFromBaseName("20260729_143210_WAV48-24"))
        assertEquals("", RecordingFileNaming.userLabelFromBaseName("voice_memo_001"))
    }

    private val oldBase = "20260729_143210_WAV48-24"
    private val newBase = "20260729_143210_WAV48-24_会議"

    /** SPEC.md 3.11: 改名対象の各partの音声は `_partN` を維持して改名する。 */
    @Test
    fun renamedRelatedFileName_renamesAudioParts() {
        assertEquals("$newBase.wav", RecordingFileNaming.renamedRelatedFileName("$oldBase.wav", oldBase, newBase, "wav"))
        assertEquals(
            "${newBase}_part2.wav",
            RecordingFileNaming.renamedRelatedFileName("${oldBase}_part2.wav", oldBase, newBase, "wav")
        )
    }

    /** SPEC.md 3.13 / TEST_SPEC.md 2.12.9: 各partのマーカーファイルも同じベース名へ改名する。 */
    @Test
    fun renamedRelatedFileName_renamesMarkerFilesPerPart() {
        assertEquals(
            "${newBase}_markers.txt",
            RecordingFileNaming.renamedRelatedFileName("${oldBase}_markers.txt", oldBase, newBase, "wav")
        )
        assertEquals(
            "${newBase}_part3_markers.txt",
            RecordingFileNaming.renamedRelatedFileName("${oldBase}_part3_markers.txt", oldBase, newBase, "wav")
        )
    }

    /** 別の録音・別拡張子・他のサイドカーは改名対象にしない。 */
    @Test
    fun renamedRelatedFileName_ignoresUnrelatedFiles() {
        assertEquals(null, RecordingFileNaming.renamedRelatedFileName("${oldBase}_面談.wav", oldBase, newBase, "wav"))
        assertEquals(null, RecordingFileNaming.renamedRelatedFileName("$oldBase.m4a", oldBase, newBase, "wav"))
        assertEquals(null, RecordingFileNaming.renamedRelatedFileName("$oldBase.wav.chain.json", oldBase, newBase, "wav"))
        assertEquals(null, RecordingFileNaming.renamedRelatedFileName("${oldBase}_面談_markers.txt", oldBase, newBase, "wav"))
    }
}
