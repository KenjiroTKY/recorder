package com.hqrecorder.app.audio

import java.io.File
import java.io.RandomAccessFile

/**
 * PCM WAV(44バイトの標準ヘッダ)の組み立て・読み取り・修復を行う純粋ロジック(SPEC.md 3.4.1、DESIGN.md 4.15)。
 *
 * [WavFileWriter]は録音開始時にサイズ0のヘッダを先に書き、停止時に確定値へ書き戻す。
 * 録音中にアプリが強制終了した場合は、[repair]でファイルの実サイズからサイズフィールドを書き直す。
 */
object WavHeader {

    const val SIZE = 44

    /** RIFFサイズフィールド(32bit)に収まる音声データ長の上限。 */
    private const val MAX_DATA_SIZE = 0xFFFF_FFFFL - 36L

    data class Format(val channelCount: Int, val sampleRateHz: Int, val bitDepth: Int) {
        val blockAlign: Int get() = channelCount * (bitDepth / 8)
        val byteRate: Int get() = sampleRateHz * blockAlign

        fun durationMs(dataSize: Long): Long =
            if (byteRate > 0) dataSize * 1000L / byteRate else 0L
    }

    data class RepairResult(val dataSizeBytes: Long, val fileSizeBytes: Long, val durationMs: Long)

    fun build(format: Format, dataSize: Long): ByteArray {
        val size = dataSize.coerceIn(0L, MAX_DATA_SIZE)
        val out = ByteArray(SIZE)
        var p = 0
        fun ascii(s: String) { s.toByteArray(Charsets.US_ASCII).forEach { out[p++] = it } }
        fun int32(v: Long) { for (i in 0 until 4) out[p++] = ((v shr (8 * i)) and 0xFF).toByte() }
        fun int16(v: Int) { for (i in 0 until 2) out[p++] = ((v shr (8 * i)) and 0xFF).toByte() }

        ascii("RIFF")
        int32(36L + size)
        ascii("WAVE")
        ascii("fmt ")
        int32(16L)
        int16(1) // PCM
        int16(format.channelCount)
        int32(format.sampleRateHz.toLong())
        int32(format.byteRate.toLong())
        int16(format.blockAlign)
        int16(format.bitDepth)
        ascii("data")
        int32(size)
        return out
    }

    /** [build]で書かれた44バイトヘッダからPCM形式を読み取る。形式が不正な場合はnull。 */
    fun parseFormat(header: ByteArray): Format? {
        if (header.size < SIZE) return null
        if (ascii(header, 0) != "RIFF" || ascii(header, 8) != "WAVE" ||
            ascii(header, 12) != "fmt " || ascii(header, 36) != "data"
        ) return null
        if (readShortLE(header, 20) != 1) return null
        val channels = readShortLE(header, 22)
        val sampleRate = readIntLE(header, 24)
        val bitDepth = readShortLE(header, 34)
        if (channels <= 0 || sampleRate <= 0 || bitDepth <= 0 || bitDepth % 8 != 0) return null
        return Format(channels, sampleRate, bitDepth)
    }

    /**
     * サイズフィールドが未確定のWAVを、ファイルの実サイズから修復する。
     * 音声データ長はフレーム長(blockAlign)の倍数へ切り捨て、端数はファイルごと切り詰める。
     * ヘッダが読めない(先頭44バイトに有効なfmtが無い)場合はnullを返し、ファイルには触れない。
     */
    fun repair(file: File): RepairResult? {
        RandomAccessFile(file, "rw").use { raf ->
            if (raf.length() < SIZE) return null
            val header = ByteArray(SIZE)
            raf.seek(0)
            raf.readFully(header)
            val format = parseFormat(header) ?: return null
            val rawData = (raf.length() - SIZE).coerceAtMost(MAX_DATA_SIZE)
            val dataSize = rawData - rawData % format.blockAlign
            raf.setLength(SIZE + dataSize)
            raf.seek(0)
            raf.write(build(format, dataSize))
            return RepairResult(dataSize, SIZE + dataSize, format.durationMs(dataSize))
        }
    }

    private fun ascii(b: ByteArray, offset: Int) = String(b, offset, 4, Charsets.US_ASCII)

    private fun readIntLE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun readShortLE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
}
