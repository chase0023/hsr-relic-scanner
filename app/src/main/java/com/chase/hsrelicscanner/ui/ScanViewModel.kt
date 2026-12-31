package com.chase.hsrelicscanner.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chase.hsrelicscanner.scanner.ScanEngine
import com.chase.hsrelicscanner.scanner.ScanProgress
import com.chase.hsrelicscanner.scanner.ScanResult
import com.chase.hsrelicscanner.video.VideoFrameDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ScanPhase {
    data object Idle : ScanPhase
    data object Analyzing : ScanPhase
    data object Complete : ScanPhase
    data class Error(val message: String) : ScanPhase
}

data class ScannerUiState(
    val videoUri: Uri? = null,
    val videoName: String? = null,
    val videoSizeBytes: Long? = null,
    val videoDurationUs: Long = 0L,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val phase: ScanPhase = ScanPhase.Idle,
    val progress: ScanProgress = ScanProgress(),
    val result: ScanResult? = null,
    val notice: String? = null,
) {
    val isPortrait: Boolean
        get() = videoWidth > 0 && videoHeight > 0 && videoWidth <= videoHeight
}

class ScanViewModel(application: Application) : AndroidViewModel(application) {
    private val engine = ScanEngine(application)
    private val decoder = VideoFrameDecoder(application)

    private val _state = MutableStateFlow(ScannerUiState())
    val state: StateFlow<ScannerUiState> = _state.asStateFlow()

    private var scanJob: Job? = null
    private var infoJob: Job? = null

    fun onVideoPicked(uri: Uri) {
        scanJob?.cancel()
        scanJob = null
        infoJob?.cancel()
        _state.value = ScannerUiState(
            videoUri = uri,
            videoName = "Reading video…",
            notice = null,
        )
        infoJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { decoder.readInfo(uri) }
            }
            if (_state.value.videoUri != uri) return@launch
            result.onSuccess { info ->
                _state.update {
                    it.copy(
                        videoName = info.displayName,
                        videoSizeBytes = info.sizeBytes,
                        videoDurationUs = info.durationUs,
                        videoWidth = info.displayWidth,
                        videoHeight = info.displayHeight,
                        notice = if (info.displayWidth <= info.displayHeight) {
                            "Portrait recording detected. Re-record the HSR inventory in landscape."
                        } else {
                            null
                        },
                    )
                }
            }.onFailure { error ->
                _state.update {
                    it.copy(
                        videoName = "Unreadable file",
                        notice = error.message ?: "Could not read that file. Pick a video recording.",
                    )
                }
            }
        }
    }

    fun startScan() {
        val current = _state.value
        val uri = current.videoUri ?: return
        if (current.phase is ScanPhase.Analyzing) return
        if (current.isPortrait) return
        scanJob?.cancel()
        _state.update {
            it.copy(
                phase = ScanPhase.Analyzing,
                progress = ScanProgress(durationUs = it.videoDurationUs),
                result = null,
                notice = null,
            )
        }
        scanJob = viewModelScope.launch {
            try {
                val result = engine.scan(
                    uri = uri,
                    onProgress = { progress ->
                        _state.update { latest ->
                            if (latest.videoUri == uri && latest.phase is ScanPhase.Analyzing) {
                                latest.copy(progress = progress)
                            } else {
                                latest
                            }
                        }
                    },
                )
                if (_state.value.videoUri == uri) {
                    _state.update {
                        it.copy(
                            phase = ScanPhase.Complete,
                            result = result,
                            progress = ScanProgress(
                                decodedFrames = result.decodedFrames,
                                sampledFrames = result.sampledFrames,
                                kept = result.kept,
                                retapsSkipped = result.retapsSkipped,
                                scrollRunsSkipped = result.scrollRunsSkipped,
                                ptsUs = result.durationUs,
                                durationUs = result.durationUs,
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_state.value.videoUri == uri) {
                    _state.update {
                        it.copy(
                            phase = ScanPhase.Error(
                                e.message ?: "The scan failed for an unknown reason.",
                            ),
                        )
                    }
                }
            }
        }
    }

    fun cancelScan() {
        val job = scanJob ?: return
        job.cancel()
        scanJob = null
        _state.update {
            it.copy(
                phase = ScanPhase.Idle,
                result = null,
                notice = "Scan cancelled. Nothing was kept.",
            )
        }
    }

    override fun onCleared() {
        scanJob?.cancel()
        infoJob?.cancel()
        super.onCleared()
    }
}
