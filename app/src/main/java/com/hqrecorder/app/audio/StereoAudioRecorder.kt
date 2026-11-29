package com.hqrecorder.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.annotation.RequiresPermission
import com.hqrecorder.app.certificate.chain.ChainEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

interface RecorderListener {
    fun onLevel(level: AudioLevel) {}
    fun onPartFinished(result: AudioFileWriterResult) {}
    fun onError(error: Throwable) {}
    /** クリッピング検出時の自動ゲイン低減オプションが実際にゲインを引き下げた際に呼ばれる（SPEC.md 3.8参照）。 */
    fun onGainAutoReduced(newGainDb: Float) {}
}

/**
 * AudioRecordでステレオPCMを取得し、AudioFileWriterへ流し込む録音エンジン本体。
 * 対応端末が乏しい場合はモノラル/16bitへ自動フォールバックする。
 */
class StereoAudioRecorder(
    private val listener: RecorderListener,
    private val maxPartBytes: Long = 1_800_000_000L, // WAVヘッダの32bitサイズ上限(4GB)対策
    private val chainIntervalMs: Long = 30_000L // 区間ハッシュチェーンのチェックポイント間隔(SPEC.md 3.6/DESIGN.md 9.3)
) {
    private var audioRecord: AudioRecord? = null
    private var readThread: Thread? = null
    private var chainThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)

    // ファイル書き込み開始(beginFileOutput)は録音スレッド(readThread)とは別スレッドから
    // 呼ばれ得るため(モニタリングからのシームレス移行、SPEC.md 3.12)、readLoop/chainCheckpointLoopから
    // 参照するwriter/chainRecorderはvolatileにしてスレッド間の可視性を保証する。
    @Volatile private var writer: AudioFileWriter? = null
    private var effectiveChannelCount = 2
    private var effectiveEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var quality: AudioQuality = AudioQuality.STANDARD_WAV
    private var workDir: File? = null
    private var partIndex = 1
    private var baseFileName = "recording"

    // trueの間はwriter/chainThreadを持たず、ファイルを一切書き込まない（SPEC.md 3.12、issue #31）。
    @Volatile private var monitorOnly = false

    @Volatile private var chainRecorder: IntervalHashChainRecorder? = null
    @Volatile private var currentPartFilePath: String = ""
    @Volatile private var gainDb: Float = GainProcessor.DEFAULT_GAIN_DB
    @Volatile private var maxGainDb: Float = GainProcessor.MAX_GAIN_DB
    @Volatile private var autoGainReductionEnabled: Boolean = false
    @Volatile private var lastAutoReduceAtMs: Long = 0L

    // レベルメーターの赤色化・クリッピング回数表示用（SPEC.md 3.8.1、issue #32）。録音開始ごとにreset()する。
    private val leftClipTracker = ClippingTracker()
    private val rightClipTracker = ClippingTracker()

    // 「今鳴った」マーカー（SPEC.md 3.13、issue #41）。addMarker()は録音スレッド以外から呼ばれるため、
    // フレーム加算・part切り替え・part終了とmarkerLockで排他し、必ず書き込み中のpartへ記録する。
    private val markerLock = Any()
    private var partFramesWritten = 0L
    private var markerCount = 0
    private var currentPartMarkerFile: File? = null

    val isStereo: Boolean get() = effectiveChannelCount == 2

    /** モニタリング中の録音品質。実録音へのシームレス移行(SPEC.md 3.12)でファイル名の品質タグ整合に使う。 */
    val activeQuality: AudioQuality get() = quality

    /** 録音感度（ゲイン）を設定する。録音中でも次の読み取りバッファから即座に反映される(SPEC.md 3.8)。 */
    fun setGainDb(db: Float) {
        gainDb = GainProcessor.clampGainDb(db, maxGainDb)
    }

    /** クリッピング検出時の自動ゲイン低減オプションの有効/無効を設定する(SPEC.md 3.8)。 */
    fun setAutoGainReductionEnabled(enabled: Boolean) {
        autoGainReductionEnabled = enabled
    }

    /**
     * @param workDir nullの場合はファイルを一切書き込まないモニタリング専用モード（[monitorOnly]、SPEC.md 3.12）で
     * 起動する。マイク入力・ゲイン適用・クリッピング検出・レベルメーターは通常の録音と同一のロジックで動作する。
     * @param preferUnprocessed trueの場合、証拠性を優先しAGC非適用のUNPROCESSEDソースを優先取得する
     * （電子証明書付与時。SPEC.md 3.1/3.8）。falseの場合は動画撮影と同様のCAMCORDERソースを優先し、
     * 実用的な録音音量を確保する。いずれも端末非対応時は他ソースへ自動フォールバックする。
     */
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start(quality: AudioQuality, workDir: File?, baseFileName: String = "", preferUnprocessed: Boolean) {
        this.quality = quality
        this.workDir = workDir
        this.baseFileName = baseFileName
        this.partIndex = 1
        this.monitorOnly = workDir == null
        this.maxGainDb = GainProcessor.maxGainDb(preferUnprocessed)
        this.gainDb = GainProcessor.clampGainDb(gainDb, maxGainDb)
        leftClipTracker.reset()
        rightClipTracker.reset()

        val sampleRate = quality.sampleRateHz
        val wantFloat = quality.formatType == AudioFormatType.WAV && quality.bitDepth >= 24

        val (record, channelCount, encoding) = createAudioRecord(sampleRate, wantFloat, preferUnprocessed)
        audioRecord = record
        effectiveChannelCount = channelCount
        effectiveEncoding = encoding

        if (!monitorOnly) {
            beginFileOutput()
        }

        record.startRecording()
        running.set(true)
        paused.set(false)

        readThread = Thread(::readLoop, "StereoAudioRecorder-Read").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /**
     * モニタリング中([monitorOnly])のAudioRecordセッションをそのまま実録音へシームレスに切り替える
     * （SPEC.md 3.12、issue #31）。AudioRecord・読み取りスレッドは再起動せず、調整済みのゲイン値と
     * 3.8.1のクリッピング累積カウント・赤色化状態も引き継ぐ（リセットしない）。
     */
    fun beginRecordingFromMonitoring(workDir: File, baseFileName: String) {
        this.workDir = workDir
        this.baseFileName = baseFileName
        this.partIndex = 1
        beginFileOutput()
    }

    private fun beginFileOutput() {
        synchronized(markerLock) {
            markerCount = 0
            writer = createWriter(quality, effectiveEncoding)
            openNewPart()
            monitorOnly = false
        }
        chainThread = Thread(::chainCheckpointLoop, "StereoAudioRecorder-Chain").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
            start()
        }
    }

    fun pause() { paused.set(true) }

    fun resume() { paused.set(false) }

    /**
     * 録音を停止し、書き込み中のpartを確定する。読み取りスレッドが書き込みを終えてからpartを閉じる
     * (書き込み途中のファイルを閉じない、DESIGN.md 4.15)。ブロッキング読み取りで2秒以内に終わらない場合は
     * AudioRecord.stop()で読み取りを解除してから終了を待つ。数秒かかり得るためメインスレッドから呼ばないこと。
     */
    fun stop() {
        running.set(false)
        val record = audioRecord
        readThread?.let { thread ->
            thread.join(2_000)
            if (thread.isAlive) {
                record?.let { runCatching { it.stop() } }
                thread.join()
            }
        }
        readThread = null
        chainThread?.interrupt()
        chainThread?.join(2_000)
        chainThread = null
        record?.let {
            runCatching { it.stop() }
            it.release()
        }
        audioRecord = null
        synchronized(markerLock) {
            closeCurrentPart()
            writer = null
        }
    }

    /**
     * 「今鳴った」マーカーを、書き込み中のpartの先頭からの録音時間で記録する（SPEC.md 3.13、issue #41）。
     * 作業ディレクトリ上の `<partのベース名>_markers.txt` へ1行追記して閉じる（押すたびにflush）。
     * 一時停止中・モニタリング中・ファイル未出力時は記録しない。
     * part切り替え中は終わるまで待つため、呼び出し側はメインスレッド以外から呼ぶこと。
     * @return 記録後のその録音のマーカー件数（全part通し）。記録しなかった・書き込みに失敗した場合はnull。
     */
    fun addMarker(wallClock: Date = Date()): Int? = synchronized(markerLock) {
        val path = currentPartFilePath
        if (monitorOnly || paused.get() || writer == null || path.isEmpty()) return null
        val audioFile = File(path)
        val markerFile = File(audioFile.parentFile, MarkerLabelFormat.markerFileNameForAudioFile(audioFile.name))
        val index = markerCount + 1
        val line = MarkerLabelFormat.line(
            MarkerLabelFormat.positionSec(partFramesWritten, quality.sampleRateHz), index, wallClock
        )
        val written = runCatching {
            FileOutputStream(markerFile, true).use { it.write(line.toByteArray(Charsets.UTF_8)) }
        }.isSuccess
        if (!written) return null
        markerCount = index
        currentPartMarkerFile = markerFile
        index
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(sampleRate: Int, wantFloat: Boolean, preferUnprocessed: Boolean): Triple<AudioRecord, Int, Int> {
        val sources = if (preferUnprocessed) {
            intArrayOf(
                MediaRecorder.AudioSource.UNPROCESSED,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.UNPROCESSED
            )
        }
        val channelConfigs = intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)
        val encodings = if (wantFloat) {
            intArrayOf(AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        } else {
            intArrayOf(AudioFormat.ENCODING_PCM_16BIT)
        }

        for (source in sources) {
            for (channelConfig in channelConfigs) {
                for (encoding in encodings) {
                    val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
                    if (minBuf <= 0) continue
                    val bufferSize = minBuf * 4
                    val record = try {
                        AudioRecord(source, sampleRate, channelConfig, encoding, bufferSize)
                    } catch (e: Exception) {
                        null
                    }
                    if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
                        val channelCount = if (channelConfig == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
                        return Triple(record, channelCount, encoding)
                    }
                    record?.release()
                }
            }
        }
        throw IllegalStateException("録音デバイスを初期化できませんでした")
    }

    private fun createWriter(quality: AudioQuality, encoding: Int): AudioFileWriter {
        return when (quality.formatType) {
            AudioFormatType.WAV -> WavFileWriter(
                bitDepth = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) quality.bitDepth else 16
            )
            AudioFormatType.AAC -> AacFileWriter(bitrateBps = quality.aacBitrateBps)
        }
    }

    private fun openNewPart() {
        val dir = workDir ?: return
        val fileName = RecordingFileNaming.partFileName(baseFileName, quality.fileExtension, partIndex)
        val file = File(dir, fileName)
        writer?.start(file.absolutePath, quality.sampleRateHz, effectiveChannelCount)
        // WAVヘッダ等、stop()時に書き戻される領域をチェーン対象から除外するため、
        // start()直後(まだ音声データが書き込まれる前)のオフセットを起点にする。
        val headerOffset = writer?.bytesWritten() ?: 0L
        chainRecorder = IntervalHashChainRecorder(chainIntervalMs, initialOffsetBytes = headerOffset)
        partFramesWritten = 0L
        currentPartMarkerFile = null
        currentPartFilePath = file.absolutePath
    }

    /** 呼び出し側でmarkerLockを保持すること。 */
    private fun closeCurrentPart() {
        writer?.let { w ->
            val result = w.stop()
            val entries = chainRecorder?.finalizeChain(result.filePath, result.fileSizeBytes).orEmpty()
            val sidecarPath = writeChainSidecar(result.filePath, entries)
            val markerPath = currentPartMarkerFile?.takeIf { it.exists() }?.absolutePath
            currentPartFilePath = ""
            currentPartMarkerFile = null
            listener.onPartFinished(result.copy(chainSidecarPath = sidecarPath, markerSidecarPath = markerPath))
        }
    }

    private fun writeChainSidecar(filePath: String, entries: List<ChainEntry>): String? {
        if (entries.isEmpty()) return null
        return runCatching {
            val sidecarFile = File("$filePath.chain.json")
            sidecarFile.writeText(Json.encodeToString(entries))
            sidecarFile.absolutePath
        }.getOrNull()
    }

    private fun chainCheckpointLoop() {
        while (running.get()) {
            val path = currentPartFilePath
            if (path.isNotEmpty()) {
                runCatching {
                    chainRecorder?.checkpointIfDue(path, writer?.bytesWritten() ?: 0L, System.currentTimeMillis())
                }
            }
            try {
                Thread.sleep(1_000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun readLoop() {
        val record = audioRecord ?: return
        val frameCapacity = 2048
        var lastLevelEmit = 0L

        try {
            if (effectiveEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val buffer = FloatArray(frameCapacity * effectiveChannelCount)
                while (running.get()) {
                    if (paused.get()) { Thread.sleep(20); continue }
                    val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        val frames = read / effectiveChannelCount
                        val clipResult = GainProcessor.applyGainFloat(buffer, read, effectiveChannelCount, gainDb)
                        if (clipResult.anyClipped) maybeAutoReduceGain()
                        recordClip(clipResult)
                        synchronized(markerLock) {
                            writer?.let { it.writeFloatFrame(buffer, frames); partFramesWritten += frames }
                            maybeRotate()
                        }
                        lastLevelEmit = maybeEmitLevel(lastLevelEmit) { computeLevelFloat(buffer, read).withClipState() }
                    }
                }
            } else {
                val buffer = ShortArray(frameCapacity * effectiveChannelCount)
                while (running.get()) {
                    if (paused.get()) { Thread.sleep(20); continue }
                    val read = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (read > 0) {
                        val frames = read / effectiveChannelCount
                        val clipResult = GainProcessor.applyGainShort(buffer, read, effectiveChannelCount, gainDb)
                        if (clipResult.anyClipped) maybeAutoReduceGain()
                        recordClip(clipResult)
                        synchronized(markerLock) {
                            writer?.let { it.writeShortFrame(buffer, frames); partFramesWritten += frames }
                            maybeRotate()
                        }
                        lastLevelEmit = maybeEmitLevel(lastLevelEmit) { computeLevelShort(buffer, read).withClipState() }
                    }
                }
            }
        } catch (e: Exception) {
            listener.onError(e)
        }
    }

    private inline fun maybeEmitLevel(lastEmit: Long, compute: () -> AudioLevel): Long {
        val now = System.currentTimeMillis()
        if (now - lastEmit > 100) {
            listener.onLevel(compute())
            return now
        }
        return lastEmit
    }

    /** クリップ発生チャンネルのトラッカーへ記録する（SPEC.md 3.8.1、issue #32）。 */
    private fun recordClip(clipResult: GainProcessor.ChannelClipResult) {
        if (!clipResult.anyClipped) return
        val now = System.currentTimeMillis()
        if (clipResult.leftClipped) leftClipTracker.onClip(now)
        if (clipResult.rightClipped) rightClipTracker.onClip(now)
    }

    /** レベルメーターの赤色化状態と累積クリッピング回数を付与する（SPEC.md 3.8.1、issue #32）。 */
    private fun AudioLevel.withClipState(): AudioLevel {
        val now = System.currentTimeMillis()
        return copy(
            leftClipped = leftClipTracker.isActive(now),
            rightClipped = rightClipTracker.isActive(now),
            leftClipCount = leftClipTracker.count,
            rightClipCount = rightClipTracker.count
        )
    }

    private fun maybeAutoReduceGain() {
        if (!autoGainReductionEnabled) return
        val now = System.currentTimeMillis()
        if (now - lastAutoReduceAtMs < GainProcessor.AUTO_REDUCTION_COOLDOWN_MS) return
        val reduced = GainProcessor.autoReduceGainDb(gainDb, clipped = true)
        if (reduced == gainDb) return
        gainDb = reduced
        lastAutoReduceAtMs = now
        listener.onGainAutoReduced(reduced)
    }

    /** 呼び出し側でmarkerLockを保持すること。 */
    private fun maybeRotate() {
        val w = writer ?: return
        if (w.bytesWritten() >= maxPartBytes) {
            closeCurrentPart()
            partIndex += 1
            openNewPart()
        }
    }

    private fun computeLevelShort(buffer: ShortArray, length: Int): AudioLevel {
        var left = 0
        var right = 0
        var i = 0
        while (i < length) {
            left = max(left, abs(buffer[i].toInt()))
            if (effectiveChannelCount == 2 && i + 1 < length) {
                right = max(right, abs(buffer[i + 1].toInt()))
            }
            i += effectiveChannelCount
        }
        val maxAmp = 32767f
        return AudioLevel(left / maxAmp, (if (effectiveChannelCount == 2) right else left) / maxAmp)
    }

    private fun computeLevelFloat(buffer: FloatArray, length: Int): AudioLevel {
        var left = 0f
        var right = 0f
        var i = 0
        while (i < length) {
            left = max(left, abs(buffer[i]))
            if (effectiveChannelCount == 2 && i + 1 < length) {
                right = max(right, abs(buffer[i + 1]))
            }
            i += effectiveChannelCount
        }
        return AudioLevel(left, if (effectiveChannelCount == 2) right else left)
    }
}
