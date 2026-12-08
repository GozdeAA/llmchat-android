package com.bbsh.llamachat

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bbsh.llamachat.ui.chat.ChatScreen
import com.bbsh.llamachat.ui.theme.LlamaChatTheme
import com.bbsh.llamachat.viewmodels.ChatViewModel

/** Hosts [ChatScreen]; holds no chat or model state itself. */
class MainActivity : ComponentActivity() {

    private val viewModel: ChatViewModel by viewModels()

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.loadModel(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // The app is always dark: light system-bar icons regardless of the system theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        setContent {
            LlamaChatTheme {
                // Memory is polled only while collected, i.e. while the screen is started.
                val state by viewModel.state.collectAsStateWithLifecycle()
                val memory by viewModel.memory.collectAsStateWithLifecycle()
                ChatScreen(
                    state = state,
                    memory = memory,
                    onLoadModel = { pickModel.launch(arrayOf("*/*")) },
                    onSend = viewModel::sendMessage,
                    onNewChat = viewModel::startNewChat,
                )
            }
        }
    }
}
