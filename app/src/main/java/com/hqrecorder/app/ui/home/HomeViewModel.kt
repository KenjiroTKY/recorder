package com.hqrecorder.app.ui.home

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hqrecorder.app.HqRecorderApp
import com.hqrecorder.app.controller.RecordingController
import com.hqrecorder.app.service.RecordingUiState
import com.hqrecorder.app.settings.AppSettings
import com.hqrecorder.app.storage.SafStorageManager
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class HomeViewModel(application: Application) : AndroidViewModel(application) {

    private val app get() = getApplication<HqRecorderApp>()
    private val settingsRepository = app.container.settingsRepository
    private val controller = RecordingController(application)

    val recordingUiState: StateFlow<RecordingUiState> = controller.uiState

    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), AppSettings()
    )

    init {
        controller.bind()
    }

    fun onFolderPicked(uri: Uri) {
        SafStorageManager.persistPermission(getApplication(), uri)
        viewModelScope.launch { settingsRepository.updateSaveFolderUri(uri.toString()) }
    }

    fun startRecording() {
        val folder = settings.value.saveFolderUri?.let { Uri.parse(it) } ?: return
        controller.startRecording(settings.value.quality, folder, settings.value.certificateEnabled)
    }

    fun pauseRecording() = controller.pause()
    fun resumeRecording() = controller.resume()
    fun stopRecording() = controller.stop()

    /** 「今鳴った」マーカー（SPEC.md 3.13、issue #41）。 */
    fun addMarker() = controller.addMarker()

    /** 録音せずレベル確認だけを行うモニタリングを開始する（SPEC.md 3.12、issue #31）。保存先フォルダ未設定でも可能。 */
    fun startMonitoring() {
        controller.startMonitoring(settings.value.quality, settings.value.certificateEnabled)
    }

    /** モニタリング中にホーム画面が非表示になった場合等に呼ばれる（SPEC.md 3.12）。モニタリング中でなければ何もしない。 */
    fun stopMonitoring() = controller.stopMonitoring()

    /** モニタリング中にホーム画面へ直接表示するゲインスライダー用（SPEC.md 3.12）。設定画面のスライダーと値を共有する。 */
    fun setGainDb(db: Float) {
        controller.clearAutoGainReductionNotice()
        viewModelScope.launch { settingsRepository.updateGainDb(db) }
    }

    override fun onCleared() {
        super.onCleared()
        controller.unbind()
    }
}
