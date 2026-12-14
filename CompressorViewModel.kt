package com.example.smartcompressor.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.smartcompressor.engine.CompressionEngine
import com.example.smartcompressor.engine.CompressionResult
import com.example.smartcompressor.engine.TargetSize
import com.example.smartcompressor.repository.RemoteCompressorRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CompressorUiState(
    val selectedUri: Uri? = null,
    val selectedFileName: String = "",
    val selectedFileSize: Long = 0L,
    val selectedMimeType: String = "",
    val selectedTarget: TargetSize = TargetSize.KB_50,
    val isCompressing: Boolean = false,
    val result: CompressionResult? = null,
    val errorMessage: String? = null,
    val savedMessage: String? = null
)

class CompressorViewModel(application: Application) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(CompressorUiState())
    val uiState: StateFlow<CompressorUiState> = _uiState.asStateFlow()

    fun onFileSelected(uri: Uri) {
        val context = getApplication<Application>()
        val name = CompressionEngine.getFileName(context, uri)
        val size = CompressionEngine.getFileSize(context, uri)
        val mime = context.contentResolver.getType(uri) ?: ""

        _uiState.update {
            it.copy(
                selectedUri = uri,
                selectedFileName = name,
                selectedFileSize = size,
                selectedMimeType = mime,
                result = null,
                errorMessage = null,
                savedMessage = null
            )
        }
    }

    fun onTargetSelected(target: TargetSize) {
        _uiState.update {
            it.copy(
                selectedTarget = target,
                result = null,
                savedMessage = null
            )
        }
    }

    fun compress() {
        val currentUri = _uiState.value.selectedUri ?: return
        val target = _uiState.value.selectedTarget
        val targetKb = when (target) {
            TargetSize.KB_10 -> 10
            TargetSize.KB_50 -> 50
            TargetSize.KB_100 -> 100
            TargetSize.KB_200 -> 200
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isCompressing = true, errorMessage = null, savedMessage = null) }

            val outcome = RemoteCompressorRepository.compressViaServer(
                context = getApplication(),
                fileUri = currentUri,
                targetKb = targetKb
            )

            outcome.fold(
                onSuccess = { compressedFile ->
                    val res = CompressionResult(
                        outputFile = compressedFile,
                        fileName = compressedFile.name,
                        mimeType = _uiState.value.selectedMimeType,
                        originalSizeBytes = _uiState.value.selectedFileSize,
                        compressedSizeBytes = compressedFile.length()
                    )
                    _uiState.update { it.copy(isCompressing = false, result = res) }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isCompressing = false,
                            errorMessage = err.localizedMessage ?: "Server connection failed"
                        )
                    }
                }
            )
        }
    }

    fun saveResultToDownloads() {
        val currentResult = _uiState.value.result ?: return
        viewModelScope.launch {
            val savedUri = CompressionEngine.saveToDownloads(getApplication(), currentResult)
            if (savedUri != null) {
                _uiState.update { it.copy(savedMessage = "Saved to Downloads/SizeSnap/${currentResult.fileName}") }
            } else {
                _uiState.update { it.copy(errorMessage = "Failed to save file") }
            }
        }
    }

    fun reset() {
        _uiState.value = CompressorUiState()
    }
}