package com.hqrecorder.app.audio

/**
 * クリッピング発生時刻と累積回数を保持する純粋ロジック（SPEC.md 3.8.1、issue #32）。
 * レベルメーターの赤色化（直近[holdMs]以内にクリッピングがあったか）と、
 * 録音単位でのクリッピング発生回数表示に用いる。Android非依存でユニットテスト対象。
 */
class ClippingTracker(private val holdMs: Long = HOLD_MS) {
    private var lastClipAtMs: Long? = null

    var count: Int = 0
        private set

    /** クリッピング発生を記録する。 */
    fun onClip(nowMs: Long) {
        lastClipAtMs = nowMs
        count += 1
    }

    /** 直近[holdMs]以内にクリッピングが発生していればtrue（レベルメーターの赤色化に使用）。 */
    fun isActive(nowMs: Long): Boolean {
        val lastClip = lastClipAtMs ?: return false
        return nowMs - lastClip < holdMs
    }

    /** 新規録音開始時に呼び出し、累積回数と赤色化状態をリセットする。 */
    fun reset() {
        lastClipAtMs = null
        count = 0
    }

    companion object {
        const val HOLD_MS = 1_000L
    }
}
