package com.hqrecorder.app.audio

import java.util.Date
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

/** TEST_SPEC.md 2.12.1 / 2.12.2: マーカーのAudacityラベル形式とファイル名の検証（SPEC.md 3.13）。 */
class MarkerLabelFormatTest {

    private val utc = TimeZone.getTimeZone("UTC")

    @Test
    fun line_isPointLabelWithSixDecimalsTabsAndCrlf() {
        // 2026-07-29 14:32:10 UTC
        val wallClock = Date(1785335530_000L)
        val line = MarkerLabelFormat.line(positionSec = 83.5, index = 3, wallClock = wallClock, timeZone = utc)
        assertEquals("83.500000\t83.500000\tmarker3 14:32:10\r\n", line)
    }

    @Test
    fun line_usesDotAsDecimalSeparatorRegardlessOfLocale() {
        val line = MarkerLabelFormat.line(0.0000015, 1, Date(0L), utc)
        assertEquals("0.000002\t0.000002\tmarker1 00:00:00\r\n", line)
    }

    @Test
    fun positionSec_isFramesDividedBySampleRate() {
        assertEquals(1.5, MarkerLabelFormat.positionSec(72_000L, 48_000), 1e-9)
        assertEquals(0.0, MarkerLabelFormat.positionSec(0L, 44_100), 1e-9)
    }

    @Test
    fun positionSec_invalidSampleRateIsZero() {
        assertEquals(0.0, MarkerLabelFormat.positionSec(1_000L, 0), 1e-9)
    }

    @Test
    fun markerFileName_appendsSuffixToBaseName() {
        assertEquals(
            "20260729_143210_WAV48-24_part2_markers.txt",
            MarkerLabelFormat.markerFileName("20260729_143210_WAV48-24_part2")
        )
    }

    @Test
    fun markerFileNameForAudioFile_stripsExtension() {
        assertEquals(
            "20260729_143210_WAV48-24_markers.txt",
            MarkerLabelFormat.markerFileNameForAudioFile("20260729_143210_WAV48-24.wav")
        )
        assertEquals(
            "20260729_143210_AAC256_part3_markers.txt",
            MarkerLabelFormat.markerFileNameForAudioFile("20260729_143210_AAC256_part3.m4a")
        )
    }
}
