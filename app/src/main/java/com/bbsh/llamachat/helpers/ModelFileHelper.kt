package com.bbsh.llamachat.helpers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** Copies a picked model file into app storage so native code can open it by path. */
class ModelFileHelper(context: Context) {

    // Application context: this is held by a ViewModel, which outlives activities.
    private val context = context.applicationContext

    /** Copies the model on the IO dispatcher; returns its absolute path. */
    suspend fun copyToInternal(uri: Uri): String = withContext(Dispatchers.IO) {
        val fileName = getFileName(uri) ?: "model.gguf"
        val destFile = File(context.filesDir, fileName)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open $uri")
        input.use {
            FileOutputStream(destFile).use { output -> it.copyTo(output) }
        }
        destFile.absolutePath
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
}
