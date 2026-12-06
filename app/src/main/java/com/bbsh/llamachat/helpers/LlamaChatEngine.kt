package com.bbsh.llamachat.helpers

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * All native calls run on one dedicated thread, in order. The llama context is not
 * thread-safe, and this also guarantees [close] frees native memory only after any
 * running load or generation has finished.
 */
class LlamaChatEngine {

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "llama-engine") }
    private val dispatcher = executor.asCoroutineDispatcher()

    // Set from the main thread by close(); checked between tokens.
    @Volatile private var closed = false

    private var backendInitialized = false
    private var modelPtr: Long = 0
    private var ctxPtr: Long = 0
    private var batchPtr: Long = 0
    private var samplerPtr: Long = 0
    private var intCounter = object {
        var i = 0
        fun getValue(): Int = i
        fun inc() { i++ }
    }

    /** Loads a model, replacing (and freeing) any previously loaded one. */
    suspend fun init(modelPath: String) = withContext(dispatcher) {
        if (!backendInitialized) {
            LlamaBridge.backend_init()
            backendInitialized = true
        }
        releaseNative()
        modelPtr = LlamaBridge.load_model(modelPath)
        ctxPtr = LlamaBridge.new_context(modelPtr)
        batchPtr = LlamaBridge.new_batch(ctxPtr)
        samplerPtr = LlamaBridge.new_sampler()
    }

    suspend fun sendMessage(message: String): String = withContext(dispatcher) {
        // Wrap the message in the model's chat template; parse special tokens like <|im_start|>.
        val prompt = LlamaBridge.format_chat(modelPtr, SYSTEM_PROMPT, message)
            ?: return@withContext ""

        // Start fresh each message, and continue positions after the prompt tokens.
        LlamaBridge.kv_cache_clear(ctxPtr)
        val promptTokens = LlamaBridge.completion_init(ctxPtr, batchPtr, prompt, true, MAX_TOKENS)
        if (promptTokens < 0) return@withContext ""
        intCounter.i = promptTokens
        // completion_loop stops when n_cur reaches this absolute position.
        val endPos = promptTokens + MAX_TOKENS

        val sb = StringBuilder()
        for (i in 0 until MAX_TOKENS) {
            if (closed) break
            val token = LlamaBridge.completion_loop(ctxPtr, batchPtr, samplerPtr, endPos, intCounter)
                ?: break
            sb.append(token)
        }

        sb.toString().trim()
    }

    /**
     * Safe to call from the main thread: returns immediately. A running generation stops
     * at the next token, then native memory is freed on the engine thread.
     */
    fun close() {
        if (closed) return
        closed = true
        executor.execute {
            releaseNative()
            if (backendInitialized) LlamaBridge.backend_free()
        }
        executor.shutdown()
    }

    // Engine thread only.
    private fun releaseNative() {
        if (samplerPtr != 0L) LlamaBridge.free_sampler(samplerPtr)
        if (batchPtr != 0L) LlamaBridge.free_batch(batchPtr)
        if (ctxPtr != 0L) LlamaBridge.free_context(ctxPtr)
        if (modelPtr != 0L) LlamaBridge.free_model(modelPtr)
        samplerPtr = 0; batchPtr = 0; ctxPtr = 0; modelPtr = 0
    }

    companion object {
        // Max tokens generated per reply. Prompt + MAX_TOKENS must fit in n_ctx (2048).
        const val MAX_TOKENS = 512
        const val SYSTEM_PROMPT = "You are a helpful assistant."
    }
}
