package com.bbsh.llamachat.helpers

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Opens a picked model file for native code without copying it.
 *
 * Files on the device (e.g. Downloads) are opened in place: native code gets the file
 * descriptor and mmaps the weights straight from the original file. Only providers that
 * cannot give a seekable file (e.g. cloud documents streamed through a pipe) fall back to
 * a temporary copy, which is unlinked right away so its space is freed when the model is.
 */
class ModelFileHelper(context: Context) {

    // Application context: this is held by a ViewModel, which outlives activities.
    private val context = context.applicationContext

    /**
     * Returns a read-only descriptor of the model file. The caller closes it once the
     * model is loaded (native code keeps its own duplicate).
     */
    suspend fun open(uri: Uri): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        deleteLegacyCopies()

        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Cannot open $uri")
        if (isRegularFile(pfd)) {
            Log.i(TAG, "Using model in place (fd ${pfd.fd}, ${pfd.statSize / MB} MB)")
            return@withContext pfd
        }

        pfd.close()
        Log.w(TAG, "Provider gave no seekable file for $uri, copying to cache")
        copyToCacheAndOpen(uri)
    }

    private fun isRegularFile(pfd: ParcelFileDescriptor): Boolean = try {
        OsConstants.S_ISREG(Os.fstat(pfd.fileDescriptor).st_mode)
    } catch (e: Exception) {
        Log.w(TAG, "fstat failed", e)
        false
    }

    private fun copyToCacheAndOpen(uri: Uri): ParcelFileDescriptor {
        val start = SystemClock.elapsedRealtime()
        val dest = File(context.cacheDir, getFileName(uri) ?: "model.gguf")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Cannot open $uri")
            input.use { FileOutputStream(dest).use { output -> it.copyTo(output, COPY_BUFFER) } }
            Log.i(TAG, "Copied ${dest.length() / MB} MB in ${SystemClock.elapsedRealtime() - start} ms")
            return ParcelFileDescriptor.open(dest, ParcelFileDescriptor.MODE_READ_ONLY)
        } finally {
            // Unlinked now; the data lives until the last descriptor (native's) is closed.
            dest.delete()
        }
    }

    /** Earlier versions copied every picked model into filesDir; free that space. */
    private fun deleteLegacyCopies() {
        context.filesDir.listFiles { f -> f.isFile && f.name.endsWith(".gguf", ignoreCase = true) }
            ?.forEach { f ->
                val size = f.length() / MB
                if (f.delete()) Log.i(TAG, "Deleted old model copy ${f.name} ($size MB)")
            }
    }

    /** The file name the provider shows for [uri], e.g. "qwen2.5-0.5b-q4_k_m.gguf". */
    suspend fun displayName(uri: Uri): String? = withContext(Dispatchers.IO) {
        try {
            getFileName(uri)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read name of $uri", e)
            null
        }
    }

    private fun getFileName(uri: Uri): String? {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                return cursor.getString(nameIndex)
            }
        }
        return null
    }

    private companion object {
        const val TAG = "ModelFileHelper"
        const val MB = 1024 * 1024
        const val COPY_BUFFER = 1024 * 1024
    }
}
