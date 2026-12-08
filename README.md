# LlamaChat

LlamaChat is an Android chat app that runs large language models (LLMs) **entirely on-device, with no internet connection**. It uses [llama.cpp](https://github.com/ggml-org/llama.cpp) for inference. You pick any `.gguf` model file on your phone, the app loads it, and you can start chatting.

## Features

- Load any llama.cpp-compatible `.gguf` model through the system file picker
- Use the model's own chat template, with a fallback to ChatML when the model has no template or llama.cpp does not support it
- Remember the conversation: earlier turns stay in the KV cache, so only the new message is processed; the oldest messages are dropped when the context fills up
- Sample with temperature, top-k, top-p and a repetition penalty
- Run every native (C++) call in order on one dedicated thread, so the UI never freezes and the llama context is never used by two jobs at once
- Keep the loaded model across configuration changes such as screen rotation (it lives in a `ViewModel`)
- Keep llama.cpp out of the repository: CMake `FetchContent` downloads it at build time

## Requirements

| | |
|---|---|
| Android Studio | A version that supports AGP 9.5 |
| Android SDK | compileSdk / targetSdk 37, **minSdk 33** (Android 13) |
| NDK + CMake | CMake 3.22.1 (install it from the SDK Manager) |
| JDK | 17 |
| Internet | Only for the **first build** (to download llama.cpp from GitHub) |

## Project structure

```
llamachat/
├── app/                                   # Android application (Kotlin)
│   └── src/main/java/com/bbsh/llamachat/
│       ├── MainActivity.kt                # Hosts the Compose UI, file picker
│       ├── ui/
│       │   ├── theme/Theme.kt             # Dark Material 3 theme (always dark)
│       │   └── chat/                      # Jetpack Compose chat screen and components
│       ├── viewmodels/ChatViewModel.kt    # UI state, model loading and message flow
│       └── helpers/
│           ├── LlamaBridge.kt             # JNI declarations (external fun)
│           ├── LlamaChatEngine.kt         # Native resource lifecycle, generation loop
│           └── ModelFileHelper.kt         # Opens the picked model in place (fd, no copy)
└── llama/                                 # Android library module with native code only
    └── src/main/cpp/
        ├── CMakeLists.txt                 # Downloads llama.cpp and builds the JNI library
        └── llama-android.cpp              # JNI bridge (C++ ↔ Kotlin)
```

The `:app` module depends on `:llama` (`implementation(project(":llama"))`). `:llama` contains no Kotlin code. It only builds the `libllama-android.so` shared library, and Gradle packages that `.so` into the APK automatically.

## Architecture

```
MainActivity  ──(StateFlow<ChatUiState>)──  ChatViewModel
                                              │
                         ┌────────────────────┴───────────────┐
                         ▼                                    ▼
                 ModelFileHelper                       LlamaChatEngine
             (Dispatchers.IO: open fd)           ("llama-engine" thread)
                                                              │
                                                              ▼
                                                        LlamaBridge  (Kotlin, external fun)
                                                              │  JNI
                                                              ▼
                                                   libllama-android.so  (llama-android.cpp)
                                                              │
                                                              ▼
                                                  llama.cpp  (libllama + llama-common)
```

### Layers

**`MainActivity`** / **`ChatScreen`**: The UI is Jetpack Compose (Material 3, always dark). `MainActivity` holds no chat or model state of its own: it collects `ChatViewModel.state` and `memory` with `collectAsStateWithLifecycle` and passes them to the stateless `ChatScreen`, which draws the chat bubbles, the live token and RAM stats, and the message composer. The "Model" button opens the system file picker through `ActivityResultContracts.OpenDocument`.

**`ChatViewModel`**: Holds the app state (`messages`, `isModelLoaded`, `isBusy`, token stats) in a single `MutableStateFlow`.
- `loadModel(uri)`: Opens the model file in place and initializes the engine with its file descriptor. It adds a system message to the chat at each step, including how long loading took.
- `sendMessage(text)`: Adds the user message, waits for the engine's reply, and adds the reply as an assistant message (marked if it was cut off). Errors, such as a message too long for the context, become system notes.
- `startNewChat()`: Clears the messages and the engine's conversation; the model stays loaded.
- `isBusy` is `true` while any work is running. During that time the send and load buttons are disabled.
- `onCleared()` calls `engine.close()` to free native memory.

**`ModelFileHelper`**: The file picker returns a `content://` URI, not a file path. The URI is opened with `ContentResolver.openFileDescriptor`, and the native side loads the model from that descriptor (`llama_model_load_from_file_ptr`), still mmap-ing the weights. So a model in Downloads is used **in place, without copying it**. Only if the provider cannot give a seekable file (e.g. a cloud document streamed through a pipe) is it copied to `cacheDir`; that copy is unlinked immediately, so its space is freed when the model is. Copies made in `filesDir` by earlier versions are deleted.

**`LlamaChatEngine`**: The only class that talks to the native side.
- It creates a single thread named `llama-engine` with `Executors.newSingleThreadExecutor` and turns it into a coroutine dispatcher. Every `LlamaBridge` call runs on that thread inside `withContext(dispatcher)`. There are two reasons: the llama context is not thread-safe, and this guarantees that `close()` frees native memory only after any running load or generation has finished.
- It stores the native pointers for the model, context, batch and sampler as `Long`s.
- `close()` is safe to call from the main thread. It returns immediately, sets the `closed` flag (a running generation stops at the next token), and queues the cleanup on the engine thread.

**`LlamaBridge`**: A Kotlin `object` that loads the native library with `System.loadLibrary("llama-android")` and declares the `external fun`s.

## How llama.cpp is integrated

### 1. Fetching the source (CMake `FetchContent`)

llama.cpp is not copied into the repository. `llama/src/main/cpp/CMakeLists.txt` downloads it from a pinned release tag when CMake configures the project:

```cmake
include(FetchContent)
FetchContent_Declare(
        llama
        GIT_REPOSITORY https://github.com/ggml-org/llama.cpp
        GIT_TAG        b13030
        GIT_SHALLOW    TRUE
)
```

- **`GIT_TAG b13030`**: The version is pinned so builds are reproducible. The JNI code is written against llama.cpp's `llama_batch_ext` / `llama_process` API, so when you bump the tag, check that `llama-android.cpp` still builds.
- The downloaded source goes into the CMake build directory under `llama/.cxx/` and is not downloaded again after the first build.

Unneeded targets are turned off to cut build time and APK size:

```cmake
set(LLAMA_BUILD_COMMON   ON  ...)   # common.h / llama-common (needed for the tokenize helpers)
set(LLAMA_OPENSSL        OFF ...)
set(LLAMA_SUBPROCESS     OFF ...)
set(LLAMA_BUILD_APP      OFF ...)
set(LLAMA_BUILD_TESTS    OFF ...)
set(LLAMA_BUILD_EXAMPLES OFF ...)
set(LLAMA_BUILD_TOOLS    OFF ...)
set(LLAMA_BUILD_SERVER   OFF ...)
FetchContent_MakeAvailable(llama)
```

### 2. Building the JNI library

`llama-android.cpp` is compiled on its own into a shared library named `llama-android` and linked against the llama.cpp targets:

```cmake
add_library(${CMAKE_PROJECT_NAME} SHARED llama-android.cpp)   # -> libllama-android.so
target_link_libraries(${CMAKE_PROJECT_NAME} llama llama-common android log)
```

- `llama`: the core inference library (`llama.h`)
- `llama-common`: helpers such as `common_tokenize` and `common_token_to_piece` (`common.h`)
- `android`, `log`: Android NDK system libraries (for `__android_log_print`)

### 3. Gradle integration

`llama/build.gradle.kts` connects CMake to the Android build:

```kotlin
externalNativeBuild {
    cmake {
        path("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
}
```

These flags are passed through `defaultConfig.externalNativeBuild.cmake.arguments`:

| Flag | Purpose |
|---|---|
| `-DLLAMA_BUILD_COMMON=ON` | Builds the `common` library |
| `-DGGML_LLAMAFILE=OFF` | Turns off the llamafile SGEMM kernels |
| `-DCMAKE_BUILD_TYPE=Release` | Builds optimized native code even in a debug APK (otherwise inference is very slow) |
| `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` | 16 KB page size support, which Google Play requires for Android 15+ |

By default the library is built for every ABI. To speed up builds, uncomment `ndk { abiFilters += listOf("arm64-v8a") }`.

### 4. JNI naming

Each Kotlin `external fun` maps to a C++ function named by the JNI rules. Dots in the package name become `_`, and a `_` in the function name is encoded as `_1`:

```kotlin
// Kotlin: com.bbsh.llamachat.helpers.LlamaBridge
external fun load_model_fd(fd: Int): Long
```
```cpp
// C++
Java_com_bbsh_llamachat_helpers_LlamaBridge_load_1model(JNIEnv *env, jobject, jstring filename)
```

> **Note:** If you rename `LlamaBridge` or move it to another package, rename every function in `llama-android.cpp` to match. Otherwise you get an `UnsatisfiedLinkError` at runtime.

Native objects (`llama_model*`, `llama_context*`, `llama_batch_ext*`, `llama_sampler*`) are returned to Kotlin as `jlong` (via `reinterpret_cast`) and passed back in later calls. `LlamaChatEngine` is responsible for freeing them.

## JNI API

| Kotlin (`LlamaBridge`) | llama.cpp equivalent | Description |
|---|---|---|
| `backend_init()` / `backend_free()` | `llama_backend_init` / `llama_backend_free` | Starts / shuts down the backend once |
| `log_to_android()` | `llama_log_set` | Sends llama.cpp logs to Logcat |
| `load_model_fd(fd)` | `llama_model_load_from_file_ptr` | Loads a GGUF model from a file descriptor (dup'ed; closed in `free_model`); throws `IllegalStateException` on failure |
| `new_context(model, nCtx)` | `llama_init_from_model` | `n_ctx` as asked (capped at the model's training context), `n_batch = 512`, threads = `cores − 2` (clamped to 1–8) |
| `new_batch(ctx)` | `llama_batch_ext_init` | Batch whose capacity is the context's `n_batch` |
| `new_sampler(model, temperature, topK, topP, repeatPenalty, repeatLastN)` | `llama_sampler_chain_init` + `top_k` → `penalties` → `top_p` → `temp` → `dist` | Sampler chain; greedy if `temperature <= 0` |
| `reset_sampler(sampler)` | `llama_sampler_reset` | Clears the repetition penalty's token history before each reply |
| `format_chat(model, system, roles, contents)` | `llama_model_chat_template` + `llama_chat_apply_template` | Formats the whole conversation with the model's template; uses `chatml` if there is none or it is unsupported |
| `count_tokens(ctx, prompt)` | `common_tokenize` | Token count of a formatted prompt (used to fit the chat into the context) |
| `completion_init(ctx, batch, prompt, maxTokens)` | `common_tokenize` + `llama_memory_seq_rm` + `llama_process` | Keeps the part of the KV cache that matches the prompt, processes only the rest; returns the prompt token count, or `-1` on error |
| `n_reused(ctx)` | – | Prompt tokens the last `completion_init` took from the KV cache |
| `completion_loop(ctx, batch, sampler, endPos, counter)` | `llama_sampler_sample` + `llama_process` | Generates one token and returns its text; returns `null` when done |
| `kv_cache_clear(ctx)` | `llama_memory_clear` | Clears the KV cache (new chat) |
| `free_model` / `free_context` / `free_batch` / `free_sampler` | matching `*_free` | Frees native memory |

## Life of a message

1. **Loading a model** (`ChatViewModel.loadModel`)
   1. `ModelFileHelper.open(uri)` opens a read-only descriptor of the original file (no copy).
   2. `LlamaChatEngine.init(fd)` runs on the engine thread:
      `log_to_android` + `backend_init` (first time only) → free any previous model → `load_model_fd` → `new_context` → `new_batch` → `new_sampler`.
   3. The ViewModel closes its descriptor; the native side keeps its own duplicate until `free_model`.

2. **Sending a message** (`LlamaChatEngine.sendMessage`)
   1. **History:** The engine keeps the conversation (alternating user and assistant turns) and appends the new user message.
   2. **Fitting and formatting:** `format_chat` puts the system prompt (`"You are a helpful assistant."`) and the whole conversation into the model's chat template, ending with the start of the assistant turn. If `count_tokens` says it does not fit in `n_ctx − MAX_TOKENS`, the oldest user/assistant pairs are left out, down to three quarters of that budget so the next turns fit too. If the new message alone is too long, `PromptTooLongException` is thrown and nothing is sent.
   3. **Prompt processing:** `completion_init` tokenizes the prompt and parses special tokens (such as `<|eot_id|>`). It finds how much of the prompt is already in the KV cache (the earlier turns). If old messages were dropped, the kept ones are still in the cache further back: they are found (`find_shifted_match`), the dropped tokens are removed and the kept ones shifted back into place (`llama_memory_seq_rm` + `llama_memory_seq_add`), so they are not processed again. The rest of the cache is removed, and only the new part is processed with `llama_process` in chunks of `n_batch`. Logits are requested only for the last token.
   4. **Generation loop:** Kotlin resets the sampler, then calls `completion_loop` up to `MAX_TOKENS` (1024) times. On each call:
      - The sampler picks the next token.
      - If the token is end-of-generation (EOG), or the position has reached `endPos`, it returns `null` and the loop ends.
      - The token is turned into text. A multi-byte UTF-8 character (accented letters, emoji and so on) can be split across several tokens, so the pieces are collected in `cached_token_chars` and sent to Kotlin only once they form valid UTF-8.
      - The new token is added to the batch at the current position and processed with `llama_process`, so it is in the KV cache for the next turn.
      - The position counter lives in the Kotlin `intCounter` object. The C++ code reads it with `getValue()` and increments it with `inc()` over JNI.
   5. The pieces are joined, trimmed, added to the history, and returned to the ViewModel with whether the reply hit `MAX_TOKENS` (shown as cut off) and how many old messages were dropped.

3. **Shutting down** (`ChatViewModel.onCleared` → `LlamaChatEngine.close`)
   A running generation stops at the next token. Then the sampler, batch, context and model are freed in that order, `backend_free` is called, and the executor shuts down.

## Build and run

```bash
git clone <repo-url>
cd llamachat
./gradlew :app:assembleDebug
./gradlew :app:installDebug   # installs on a connected device / emulator
```

Or open the project in Android Studio and press **Run**.

> The first build can take several minutes, because it downloads llama.cpp and compiles it for every ABI.

### Usage

1. Download a `.gguf` model to your phone. Small, quantized models work best on mobile devices (for example 0.5B–3B parameters, `Q4_K_M`). You can find many GGUF models on Hugging Face.
2. In the app, tap **Load model** and pick the file.
3. When you see "Model loaded and ready!", type a message and tap send. The pencil icon in the top bar starts a new chat.

### Performance logs

Load times and generation speed are written to Logcat:

```bash
adb logcat -s LlamaChatEngine ModelFileHelper ChatViewModel llama-android.cpp
```

- `ModelFileHelper`: whether the model is used in place or copied (and how long the copy took)
- `LlamaChatEngine`: llama.cpp system info (CPU features such as `DOTPROD`, `FP16_VA`) at first load; model load and context creation times; per reply, prompt and generation tokens/s, time to first token and total time
- `llama-android.cpp`: llama.cpp's own logs (model metadata, buffer sizes)

## Tunable values

| Value | Location | Default |
|---|---|---|
| Context size (`n_ctx`) | `LlamaChatEngine.CONTEXT_SIZE` | 4096 |
| Batch size (`n_batch`) | `llama-android.cpp` → `new_context` | 512 |
| Thread count | `llama-android.cpp` → `new_context` | `cores − 2`, clamped to 1–8 |
| Sampling | `LlamaChatEngine.TEMPERATURE` / `TOP_K` / `TOP_P` / `REPEAT_PENALTY` / `REPEAT_LAST_N` | 0.6 / 40 / 0.9 / 1.1 / 64 |
| Max tokens per reply | `LlamaChatEngine.MAX_TOKENS` | 1024 |
| System prompt | `LlamaChatEngine.SYSTEM_PROMPT` | `"You are a helpful assistant."` |
| llama.cpp version | `CMakeLists.txt` → `GIT_TAG` | `b13030` |

> What these values mean, for someone new to them: [docs/llm-basics.md](docs/llm-basics.md).

## Known limitations

- **Context shift is an approximation:** When old messages are dropped, the kept messages are shifted in the KV cache rather than processed again; their cached keys and values still carry a trace of the dropped ones. Models whose memory cannot shift fall back to processing them again.
- **No streaming:** The reply is generated token by token, but the UI shows it all at once when generation finishes.
- **Fixed settings:** Sampling and context values are constants; there is no settings screen.
- **CPU only:** No GPU backend (Vulkan/OpenCL) is enabled.
