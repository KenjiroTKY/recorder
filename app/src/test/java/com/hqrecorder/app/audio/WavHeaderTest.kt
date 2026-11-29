package com.hqrecorder.app.audio

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** TEST_SPEC.md 2.13.1〜2.13.3: WAVヘッダの組み立て・先行書き込み・強制終了後の修復。 */
class WavHeaderTest {

    @Test
    fun build_writesAllFields() {
        val header = WavHeader.build(WavHeader.Format(2, 48_000, 24), dataSize = 600L)

        assertEquals(44, header.size)
        assertEquals("RIFF", ascii(header, 0))
        assertEquals(36 + 600, intLE(header, 4))
        assertEquals("WAVE", ascii(header, 8))
        assertEquals("fmt ", ascii(header, 12))
        assertEquals(16, intLE(header, 16))
        assertEquals(1, shortLE(header, 20))
        assertEquals(2, shortLE(header, 22))
        assertEquals(48_000, intLE(header, 24))
        assertEquals(48_000 * 6, intLE(header, 28))
        assertEquals(6, shortLE(header, 32))
        assertEquals(24, shortLE(header, 34))
        assertEquals("data", ascii(header, 36))
        assertEquals(600, intLE(header, 40))
    }

    @Test
    fun parseFormat_roundTrips() {
        val format = WavHeader.Format(1, 44_100, 16)
        assertEquals(format, WavHeader.parseFormat(WavHeader.build(format, 0L)))
    }

    @Test
    fun parseFormat_returnsNullForZeroFilledHeader() {
        assertNull(WavHeader.parseFormat(ByteArray(44)))
    }

    @Test
    fun writerStart_leavesValidHeaderWithZeroSize() {
        val file = tempFile()
        val writer = WavFileWriter(bitDepth = 24)
        writer.start(file.absolutePath, sampleRateHz = 48_000, channelCount = 2)

        val header = file.readBytes().copyOf(44)
        assertEquals(WavHeader.Format(2, 48_000, 24), WavHeader.parseFormat(header))
        assertEquals(0, intLE(header, 40))
        writer.stop()
    }

    @Test
    fun repair_setsSizesFromFileLength_stereo16() {
        val file = writeUnfinalized(WavHeader.Format(2, 1_000, 16), dataBytes = 4_000)

        val result = WavHeader.repair(file)!!

        assertEquals(4_000L, result.dataSizeBytes)
        assertEquals(4_044L, result.fileSizeBytes)
        assertEquals(1_000L, result.durationMs) // 1000 frames/s * 4 bytes
        val header = file.readBytes().copyOf(44)
        assertEquals(36 + 4_000, intLE(header, 4))
        assertEquals(4_000, intLE(header, 40))
    }

    @Test
    fun repair_truncatesPartialFrame_stereo24() {
        // blockAlign = 6。6*10 + 4バイトの端数
        val file = writeUnfinalized(WavHeader.Format(2, 1_000, 24), dataBytes = 64)
        val dataBefore = file.readBytes().copyOfRange(44, 44 + 60)

        val result = WavHeader.repair(file)!!

        assertEquals(60L, result.dataSizeBytes)
        assertEquals(104L, file.length())
        assertArrayEquals(dataBefore, file.readBytes().copyOfRange(44, 104))
    }

    @Test
    fun repair_mono16_oddByte() {
        val file = writeUnfinalized(WavHeader.Format(1, 1_000, 16), dataBytes = 11)

        val result = WavHeader.repair(file)!!

        assertEquals(10L, result.dataSizeBytes)
        assertEquals(5L, result.durationMs)
    }

    @Test
    fun repair_returnsNullAndKeepsFileWhenHeaderInvalid() {
        val file = tempFile()
        file.writeBytes(ByteArray(100) { 1 })

        assertNull(WavHeader.repair(file))
        assertEquals(100L, file.length())
    }

    private fun writeUnfinalized(format: WavHeader.Format, dataBytes: Int): File {
        val file = tempFile()
        RandomAccessFile(file, "rw").use { raf ->
            raf.write(WavHeader.build(format, 0L))
            raf.write(ByteArray(dataBytes) { (it % 120).toByte() })
        }
        return file
    }

    private fun tempFile() = File.createTempFile("wav_header", ".wav").apply { deleteOnExit() }

    private fun ascii(b: ByteArray, o: Int) = String(b, o, 4, Charsets.US_ASCII)
    private fun intLE(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    private fun shortLE(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
}
