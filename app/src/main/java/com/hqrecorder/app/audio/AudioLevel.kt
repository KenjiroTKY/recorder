package com.hqrecorder.app.audio

/**
 * leftClipped/rightClippedは直近1秒以内にクリッピングが発生していたかどうか
 * （レベルメーターの赤色化用、[ClippingTracker.isActive]）。
 * leftClipCount/rightClipCountは録音開始からの累積クリッピング発生回数（SPEC.md 3.8.1、issue #32）。
 */
data class AudioLevel(
    val leftPeak: Float,
    val rightPeak: Float,
    val leftClipped: Boolean = false,
    val rightClipped: Boolean = false,
    val leftClipCount: Int = 0,
    val rightClipCount: Int = 0
)
