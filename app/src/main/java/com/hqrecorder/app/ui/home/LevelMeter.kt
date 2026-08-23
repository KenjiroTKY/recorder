package com.hqrecorder.app.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * L/Rレベルメーター。クリッピング検出時はバーを赤色化しクリッピング回数を表示する
 * （SPEC.md 3.8.1、issue #32）。赤色化・回数は呼び出し側（[AudioLevel]由来）が
 * 直近1秒の保持や録音単位の累積を管理し、このComposableは受け取った状態をそのまま描画する。
 */
@Composable
fun LevelMeterRow(
    left: Float,
    right: Float,
    isStereo: Boolean,
    leftClipped: Boolean = false,
    rightClipped: Boolean = false,
    leftClipCount: Int = 0,
    rightClipCount: Int = 0
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text("L" + if (leftClipCount > 0) "（クリッピング ${leftClipCount}回）" else "")
        LinearProgressIndicator(
            progress = { left.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(8.dp),
            color = if (leftClipped) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
        )
        if (isStereo) {
            Spacer(Modifier.height(8.dp))
            Text("R" + if (rightClipCount > 0) "（クリッピング ${rightClipCount}回）" else "")
            LinearProgressIndicator(
                progress = { right.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(8.dp),
                color = if (rightClipped) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
            )
        }
        if (leftClipped || rightClipped) {
            Spacer(Modifier.height(4.dp))
            Text("クリッピング発生（ゲインを下げてください）", color = MaterialTheme.colorScheme.error)
        }
    }
}
