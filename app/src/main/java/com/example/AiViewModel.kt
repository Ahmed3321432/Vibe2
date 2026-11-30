package com.example

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val TAG = "AiViewModel"

sealed interface AiUiState {
  data object Idle : AiUiState
  data object Loading : AiUiState
  data class Streaming(val text: String) : AiUiState
  data class Success(val text: String) : AiUiState
  data class Error(val message: String) : AiUiState
}

class AiViewModel : ViewModel() {
  private val model by lazy {
    Firebase.ai.generativeModel("gemini-3.8-flash")
  }

  private val _uiState = MutableStateFlow<AiUiState>(AiUiState.Idle)
  val uiState: StateFlow<AiUiState> = _uiState.asStateFlow()

  private var activeJob: Job? = null

  fun generateStream(prompt: String) {
    activeJob?.cancel()
    activeJob = viewModelScope.launch {
      _uiState.value = AiUiState.Loading
      val accumulatedText = StringBuilder()
      try {
        withTimeout(60_000L) {
          model.generateContentStream(prompt).collect { chunk ->
            val chunkText = chunk.text.orEmpty()
            accumulatedText.append(chunkText)
            if (accumulatedText.isNotEmpty()) {
              _uiState.value = AiUiState.Streaming(accumulatedText.toString())
            }
          }
        }
        if (accumulatedText.isNotBlank()) {
          _uiState.value = AiUiState.Success(accumulatedText.toString())
        } else {
          _uiState.value = AiUiState.Error("Gemini returned an empty response.")
        }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "Streaming timed out", e)
        _uiState.value = AiUiState.Error("Request timed out after 60 seconds. Please try again.")
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Firebase AI generation failed", e)
        _uiState.value = AiUiState.Error(e.localizedMessage ?: "Gemini generation failed.")
      }
    }
  }

  fun resetState() {
    activeJob?.cancel()
    _uiState.value = AiUiState.Idle
  }
}
