package com.bbsh.llamachat.viewmodels

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bbsh.llamachat.helpers.LlamaChatEngine
import com.bbsh.llamachat.helpers.ModelFileHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class ChatMessage(val sender: Sender, val text: String) {
    enum class Sender(val label: String) { USER("You"), ASSISTANT("LLaMA"), SYSTEM("System") }
}

data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isModelLoaded: Boolean = false,
    // A load or generation is running; the engine does one thing at a time.
    val isBusy: Boolean = false,
) {
    val canSend: Boolean get() = isModelLoaded && !isBusy
    val canLoadModel: Boolean get() = !isBusy
}

/**
 * Owns the engine so the loaded model survives configuration changes (e.g. rotation).
 * Native memory is freed only when the ViewModel is cleared.
 */
class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = LlamaChatEngine()
    private val modelFiles = ModelFileHelper(application)

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    fun loadModel(uri: Uri) {
        if (!_state.value.canLoadModel) return
        _state.update { it.copy(isBusy = true, isModelLoaded = false) }

        viewModelScope.launch {
            try {
                addMessage(ChatMessage.Sender.SYSTEM, "Loading model...")
                val start = SystemClock.elapsedRealtime()
                // Opened in place (no copy); native code keeps its own duplicate of the fd.
                modelFiles.open(uri).use { pfd ->                // IO dispatcher
                    engine.init(pfd.fd)                          // engine thread
                }
                val seconds = (SystemClock.elapsedRealtime() - start) / 1000.0
                Log.i(TAG, "Model ready in ${"%.1f".format(Locale.US, seconds)} s")
                _state.update { it.copy(isModelLoaded = true) }
                addMessage(ChatMessage.Sender.SYSTEM, "Model loaded and ready! (${"%.1f".format(Locale.US, seconds)} s)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Model load failed", e)
                addMessage(ChatMessage.Sender.SYSTEM, "Model load failed: ${e.message}")
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun sendMessage(text: String) {
        val input = text.trim()
        if (input.isEmpty() || !_state.value.canSend) return
        _state.update { it.copy(isBusy = true) }
        addMessage(ChatMessage.Sender.USER, input)

        viewModelScope.launch {
            try {
                val reply = engine.sendMessage(input)            // engine thread
                addMessage(ChatMessage.Sender.ASSISTANT, reply)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Generation failed", e)
                addMessage(ChatMessage.Sender.SYSTEM, "Generation failed: ${e.message}")
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    private fun addMessage(sender: ChatMessage.Sender, text: String) {
        _state.update { it.copy(messages = it.messages + ChatMessage(sender, text)) }
    }

    override fun onCleared() {
        // Non-blocking: frees native memory on the engine thread after any running work.
        engine.close()
    }

    private companion object {
        const val TAG = "ChatViewModel"
    }
}
