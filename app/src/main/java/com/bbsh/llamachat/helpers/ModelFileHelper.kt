package com.bbsh.llamachat.helpers

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class ModelFileHelper(
    private val context: Context,
    private val onModelPicked: (uri: Uri) -> Unit
) {
    lateinit var launcher: ActivityResultLauncher<Array<String>>

    fun registerPicker(activity: AppCompatActivity) {
        launcher = activity.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) onModelPicked(uri)
        }
    }

    fun launchPicker() {
        launcher.launch(arrayOf("*/*")) // You can narrow this down if needed
    }

    /** Copies the picked model into app storage on the IO dispatcher; returns its path. */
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
