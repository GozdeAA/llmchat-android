package com.bbsh.llamachat.helpers

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

/** Token usage of the reply being generated (or the last one). */
data class GenerationStats(
    val promptTokens: Int,
    val generatedTokens: Int,
    val contextSize: Int,
    /** Generation speed so far; 0 until the first token. */
    val tokensPerSecond: Double,
) {
    val totalTokens: Int get() = promptTokens + generatedTokens
}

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
    private var contextSize = 0
    private var intCounter = object {
        var i = 0
        fun getValue(): Int = i
        fun inc() { i++ }
    }

    /**
     * Loads a model from an open file descriptor, replacing (and freeing) any previously
     * loaded one. Native code keeps its own duplicate of [fd]; the caller may close it after.
     */
    suspend fun init(fd: Int) = withContext(dispatcher) {
        if (!backendInitialized) {
            LlamaBridge.log_to_android()   // route llama.cpp logs to Logcat
            LlamaBridge.backend_init()
            backendInitialized = true
            Log.i(TAG, "System info: ${LlamaBridge.system_info()}")
        }
        releaseNative()

        val t0 = SystemClock.elapsedRealtime()
        modelPtr = LlamaBridge.load_model_fd(fd)
        val t1 = SystemClock.elapsedRealtime()
        ctxPtr = LlamaBridge.new_context(modelPtr)
        contextSize = LlamaBridge.n_ctx(ctxPtr)
        batchPtr = LlamaBridge.new_batch(ctxPtr)
        samplerPtr = LlamaBridge.new_sampler()
        val t2 = SystemClock.elapsedRealtime()
        Log.i(TAG, "Model loaded in ${t1 - t0} ms, context created in ${t2 - t1} ms")
    }

    /**
     * [onProgress] runs on the engine thread: once the prompt is decoded, then after every
     * generated token. Keep it cheap; it delays the next token.
     */
    suspend fun sendMessage(
        message: String,
        onProgress: (GenerationStats) -> Unit = {},
    ): String = withContext(dispatcher) {
        // Wrap the message in the model's chat template; parse special tokens like <|im_start|>.
        val prompt = LlamaBridge.format_chat(modelPtr, SYSTEM_PROMPT, message)
            ?: return@withContext ""

        // Start fresh each message, and continue positions after the prompt tokens.
        LlamaBridge.kv_cache_clear(ctxPtr)
        val tStart = SystemClock.elapsedRealtime()
        val promptTokens = LlamaBridge.completion_init(ctxPtr, batchPtr, prompt, true, MAX_TOKENS)
        if (promptTokens < 0) return@withContext ""
        val tPrompt = SystemClock.elapsedRealtime()
        intCounter.i = promptTokens
        // completion_loop stops when n_cur reaches this absolute position.
        val endPos = promptTokens + MAX_TOKENS

        fun reportProgress() {
            // Counted by position, so tokens held back as partial UTF-8 are included.
            val generated = intCounter.i - promptTokens
            val ms = SystemClock.elapsedRealtime() - tPrompt
            val speed = if (ms > 0) generated * 1000.0 / ms else 0.0
            onProgress(GenerationStats(promptTokens, generated, contextSize, speed))
        }
        reportProgress()

        val sb = StringBuilder()
        var tFirstToken = 0L
        for (i in 0 until MAX_TOKENS) {
            if (closed) break
            val token = LlamaBridge.completion_loop(ctxPtr, batchPtr, samplerPtr, endPos, intCounter)
                ?: break
            if (tFirstToken == 0L) tFirstToken = SystemClock.elapsedRealtime()
            sb.append(token)
            reportProgress()
        }
        val tEnd = SystemClock.elapsedRealtime()

        logStats(promptTokens, tStart, tPrompt, tFirstToken, tEnd, intCounter.i - promptTokens)
        sb.toString().trim()
    }

    private fun logStats(
        promptTokens: Int, tStart: Long, tPrompt: Long, tFirstToken: Long, tEnd: Long, genTokens: Int,
    ) {
        val promptMs = tPrompt - tStart
        val genMs = tEnd - tPrompt
        Log.i(
            TAG,
            "Prompt: $promptTokens tok in $promptMs ms (${rate(promptTokens, promptMs)} tok/s) | " +
                "Generation: $genTokens tok in $genMs ms (${rate(genTokens, genMs)} tok/s) | " +
                "First token after ${if (tFirstToken > 0) tFirstToken - tStart else -1} ms | " +
                "Total ${tEnd - tStart} ms"
        )
    }

    private fun rate(tokens: Int, ms: Long): String =
        if (ms <= 0) "-" else String.format(Locale.US, "%.1f", tokens * 1000.0 / ms)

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
        contextSize = 0
    }

    companion object {
        private const val TAG = "LlamaChatEngine"

        // Max tokens generated per reply. Prompt + MAX_TOKENS must fit in n_ctx (2048).
        const val MAX_TOKENS = 512
        const val SYSTEM_PROMPT = "You are a helpful assistant."
    }
}
