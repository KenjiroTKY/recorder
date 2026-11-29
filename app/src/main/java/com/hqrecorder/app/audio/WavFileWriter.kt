package com.hqrecorder.app.audio

import java.io.RandomAccessFile

/**
 * PCM WAVをRandomAccessFileへ書き込む。ヘッダのサイズフィールドは
 * stop()時に確定値へ書き戻すため、出力先はシーク可能なローカルファイルである必要がある。
 * start()時点でサイズ0の正しいヘッダを書いておき、強制終了しても[WavHeader.repair]で
 * 形式情報からサイズを修復できるようにする(SPEC.md 3.4.1)。
 */
class WavFileWriter(private val bitDepth: Int) : AudioFileWriter {

    private lateinit var raf: RandomAccessFile
    private var filePath: String = ""
    private var sampleRateHz = 44_100
    private var channelCount = 2
    private var dataBytesWritten = 0L

    override fun start(filePath: String, sampleRateHz: Int, channelCount: Int) {
        this.filePath = filePath
        this.sampleRateHz = sampleRateHz
        this.channelCount = channelCount
        this.dataBytesWritten = 0L
        raf = RandomAccessFile(filePath, "rw")
        raf.setLength(0)
        raf.write(WavHeader.build(format(), dataSize = 0L))
    }

    override fun writeShortFrame(pcm: ShortArray, frameCount: Int) {
        val sampleCount = frameCount * channelCount
        val bytes = ByteArray(sampleCount * 2)
        var bi = 0
        for (i in 0 until sampleCount) {
            val v = pcm[i].toInt()
            bytes[bi++] = (v and 0xFF).toByte()
            bytes[bi++] = ((v shr 8) and 0xFF).toByte()
        }
        raf.write(bytes)
        dataBytesWritten += bytes.size
    }

    override fun writeFloatFrame(pcm: FloatArray, frameCount: Int) {
        val sampleCount = frameCount * channelCount
        val bytesPerSample = if (bitDepth == 24) 3 else 2
        val bytes = ByteArray(sampleCount * bytesPerSample)
        var bi = 0
        for (i in 0 until sampleCount) {
            val clamped = pcm[i].coerceIn(-1f, 1f)
            if (bitDepth == 24) {
                val v = (clamped * 8_388_607f).toInt()
                bytes[bi++] = (v and 0xFF).toByte()
                bytes[bi++] = ((v shr 8) and 0xFF).toByte()
                bytes[bi++] = ((v shr 16) and 0xFF).toByte()
            } else {
                val v = (clamped * 32_767f).toInt()
                bytes[bi++] = (v and 0xFF).toByte()
                bytes[bi++] = ((v shr 8) and 0xFF).toByte()
            }
        }
        raf.write(bytes)
        dataBytesWritten += bytes.size
    }

    override fun bytesWritten(): Long = dataBytesWritten + WavHeader.SIZE

    override fun stop(): AudioFileWriterResult {
        val format = format()
        raf.seek(0)
        raf.write(WavHeader.build(format, dataBytesWritten))
        val durationMs = format.durationMs(dataBytesWritten)
        val size = raf.length()
        raf.close()
        return AudioFileWriterResult(filePath, durationMs, size)
    }

    private fun format() = WavHeader.Format(
        channelCount = channelCount,
        sampleRateHz = sampleRateHz,
        bitDepth = if (bitDepth == 24) 24 else 16
    )
}
