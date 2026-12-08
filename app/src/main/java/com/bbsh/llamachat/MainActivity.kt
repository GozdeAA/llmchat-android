package com.bbsh.llamachat

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.bbsh.llamachat.helpers.MemoryStats
import com.bbsh.llamachat.viewmodels.ChatUiState
import com.bbsh.llamachat.viewmodels.ChatViewModel
import kotlinx.coroutines.launch
import java.util.Locale

/** Renders [ChatViewModel] state; holds no chat or model state itself. */
class MainActivity : AppCompatActivity() {

    private val viewModel: ChatViewModel by viewModels()

    private lateinit var chatTextView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: Button
    private lateinit var loadModelButton: Button
    private lateinit var tokenStatsTextView: TextView
    private lateinit var memoryTextView: TextView

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.loadModel(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        chatTextView = findViewById(R.id.chatTextView)
        scrollView = findViewById(R.id.chatScrollView)
        messageInput = findViewById(R.id.messageInput)
        sendButton = findViewById(R.id.sendButton)
        loadModelButton = findViewById(R.id.loadModelButton)
        tokenStatsTextView = findViewById(R.id.tokenStatsTextView)
        memoryTextView = findViewById(R.id.memoryTextView)

        loadModelButton.setOnClickListener {
            pickModel.launch(arrayOf("*/*"))
        }

        sendButton.setOnClickListener {
            val input = messageInput.text.toString()
            if (input.isNotBlank()) {
                viewModel.sendMessage(input)
                messageInput.text.clear()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect(::render) }
                launch { viewModel.memory.collect(::renderMemory) }
            }
        }
    }

    private fun renderTokenStats(state: ChatUiState) {
        val gen = state.generation
        val reply = when {
            state.isGenerating && gen == null -> "processing prompt…"
            gen == null -> "–"
            else -> "${fmt(gen.promptTokens)} in + ${fmt(gen.generatedTokens)} out · " +
                String.format(Locale.US, "%.1f tok/s", gen.tokensPerSecond)
        }
        val context = gen?.let { "${fmt(it.totalTokens)} / ${fmt(it.contextSize)}" } ?: "–"
        val replyLabel = if (state.isGenerating || gen == null) "Reply:" else "Last reply:"
        tokenStatsTextView.text = listOf(
            row(replyLabel, reply),
            row("Context:", context),
            row("Session:", "${fmt(state.sessionTokensLive)} tokens"),
        ).joinToString("\n")
    }

    private fun renderMemory(memory: MemoryStats?) {
        val value = when {
            memory == null -> "–"
            memory.appBytes < 0 -> "${bytes(memory.deviceAvailableBytes)} free"
            else -> "${bytes(memory.appBytes)} app · ${bytes(memory.deviceAvailableBytes)} free"
        }
        memoryTextView.text = row("RAM:", value)
    }

    private fun row(label: String, value: String) = label.padEnd(LABEL_WIDTH) + value

    private fun fmt(n: Int) = String.format(Locale.US, "%,d", n)

    private fun bytes(b: Long): String =
        if (b >= GB) String.format(Locale.US, "%.2f GB", b.toDouble() / GB)
        else String.format(Locale.US, "%d MB", b / MB)

    private fun render(state: ChatUiState) {
        sendButton.isEnabled = state.canSend
        loadModelButton.isEnabled = state.canLoadModel
        renderTokenStats(state)

        val transcript = state.messages.joinToString(separator = "") { "\n${it.sender.label}: ${it.text}" }
        val newText = WELCOME + transcript
        if (chatTextView.text.toString() != newText) {
            chatTextView.text = newText
            scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private companion object {
        const val WELCOME = "Welcome to LLaMA chat!\n"
        const val LABEL_WIDTH = 12
        const val MB = 1024L * 1024
        const val GB = 1024L * MB
    }
}
