package com.hqrecorder.app

import android.app.Application
import com.hqrecorder.app.core.AppContainer
import kotlinx.coroutines.launch

class HqRecorderApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        // 前回の保存失敗・強制終了で作業領域に残った録音を保存先へ保存し直す(SPEC.md 3.4.1)
        container.applicationScope.launch { container.pendingRecordingRecovery.recover() }
    }
}
