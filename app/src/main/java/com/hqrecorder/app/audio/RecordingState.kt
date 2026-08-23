package com.hqrecorder.app.audio

/** MONITORINGは録音せずレベル確認のみ行う状態（SPEC.md 3.12、issue #31）。 */
enum class RecordingState { IDLE, MONITORING, RECORDING, PAUSED, STOPPING }
