package com.bbsh.llamachat.viewmodels

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.bbsh.llamachat.helpers.GenerationStats
import com.bbsh.llamachat.helpers.LlamaChatEngine
import com.bbsh.llamachat.helpers.MemoryMonitor
import com.bbsh.llamachat.helpers.MemoryStats
import com.bbsh.llamachat.helpers.ModelFileHelper
import com.bbsh.llamachat.helpers.PromptTooLongException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class ChatMessage(
    val sender: Sender,
    val text: String,
    /** A system note about something that went wrong. */
    val isError: Boolean = false,
    /** An assistant reply that hit the token limit before it ended. */
    val isTruncated: Boolean = false,
) {
    enum class Sender(val label: String) { USER("You"), ASSISTANT("LLaMA"), SYSTEM("System") }
}

data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isModelLoaded: Boolean = false,
    // File name of the loaded (or loading) model, if the provider gives one.
    val modelName: String? = null,
    // A load or generation is running; the engine does one thing at a time.
    val isBusy: Boolean = false,
    val isGenerating: Boolean = false,
    // The reply in progress, or the last one; null while its prompt is being decoded.
    val generation: GenerationStats? = null,
    // Tokens processed for finished replies (new prompt + generated) since the model was loaded.
    val sessionTokens: Int = 0,
) {
    val canSend: Boolean get() = isModelLoaded && !isBusy
    val canLoadModel: Boolean get() = !isBusy
    val canStartNewChat: Boolean get() = isModelLoaded && !isBusy && messages.isNotEmpty()

    /** Includes the reply in progress. */
    val sessionTokensLive: Int
        get() = sessionTokens + if (isGenerating) generation?.processedTokens ?: 0 else 0
}

/**
 * Owns the engine so the loaded model survives configuration changes (e.g. rotation).
 * Native memory is freed only when the ViewModel is cleared.
 */
class ChatViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = LlamaChatEngine()
    private val modelFiles = ModelFileHelper(application)

    private val memoryMonitor = MemoryMonitor(application)

    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()

    /** Polled only while the UI collects it (stops 5 s after the screen goes away). */
    val memory: StateFlow<MemoryStats?> = flow {
        while (true) {
            emit(memoryMonitor.read())
            delay(MEMORY_POLL_MS)
        }
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun loadModel(uri: Uri) {
        if (!_state.value.canLoadModel) return
        _state.update { it.copy(isBusy = true, isModelLoaded = false, modelName = null, generation = null, sessionTokens = 0) }

        viewModelScope.launch {
            try {
                val name = modelFiles.displayName(uri)
                _state.update { it.copy(modelName = name) }
                addMessage(ChatMessage.Sender.SYSTEM, "Loading ${name ?: "model"}…")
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
                _state.update { it.copy(modelName = null) }
                addMessage(ChatMessage.Sender.SYSTEM, "Model load failed: ${e.message}", isError = true)
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    fun sendMessage(text: String) {
        val input = text.trim()
        if (input.isEmpty() || !_state.value.canSend) return
        _state.update { it.copy(isBusy = true, isGenerating = true, generation = null) }
        addMessage(ChatMessage.Sender.USER, input)

        viewModelScope.launch {
            try {
                val reply = engine.sendMessage(input) { stats ->  // engine thread
                    _state.update { it.copy(generation = stats) }
                }
                if (reply.droppedMessages > 0) {
                    addMessage(
                        ChatMessage.Sender.SYSTEM,
                        "Context full: the model forgot the ${reply.droppedMessages} oldest messages",
                    )
                }
                if (reply.text.isEmpty()) {
                    addMessage(ChatMessage.Sender.SYSTEM, "The model returned an empty reply", isError = true)
                } else {
                    addMessage(ChatMessage.Sender.ASSISTANT, reply.text, isTruncated = reply.truncated)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PromptTooLongException) {
                addMessage(
                    ChatMessage.Sender.SYSTEM,
                    "Message too long: ${fmt(e.tokens)} tokens with the system prompt, the limit is ${fmt(e.limit)}. " +
                        "It was not sent.",
                    isError = true,
                )
            } catch (e: Exception) {
                Log.e(TAG, "Generation failed", e)
                addMessage(ChatMessage.Sender.SYSTEM, "Generation failed: ${e.message}", isError = true)
            } finally {
                // One update, so the reply is never counted twice in sessionTokensLive.
                _state.update {
                    it.copy(
                        isBusy = false,
                        isGenerating = false,
                        sessionTokens = it.sessionTokens + (it.generation?.processedTokens ?: 0),
                    )
                }
            }
        }
    }

    /** Clears the chat and the model's memory of it; the model stays loaded. */
    fun startNewChat() {
        if (!_state.value.canStartNewChat) return
        _state.update { it.copy(isBusy = true) }
        viewModelScope.launch {
            try {
                engine.clearConversation()
                _state.update { it.copy(messages = emptyList(), generation = null) }
            } finally {
                _state.update { it.copy(isBusy = false) }
            }
        }
    }

    private fun addMessage(
        sender: ChatMessage.Sender,
        text: String,
        isError: Boolean = false,
        isTruncated: Boolean = false,
    ) {
        _state.update { it.copy(messages = it.messages + ChatMessage(sender, text, isError, isTruncated)) }
    }

    private fun fmt(n: Int) = String.format(Locale.US, "%,d", n)

    override fun onCleared() {
        // Non-blocking: frees native memory on the engine thread after any running work.
        engine.close()
    }

    private companion object {
        const val TAG = "ChatViewModel"
        const val MEMORY_POLL_MS = 1_000L
    }
}
