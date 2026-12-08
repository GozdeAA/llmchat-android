package com.bbsh.llamachat.helpers

import android.app.ActivityManager
import android.content.Context
import java.io.File

data class MemoryStats(
    /** Resident memory of this app, or -1 if unknown. */
    val appBytes: Long,
    val deviceAvailableBytes: Long,
    val deviceTotalBytes: Long,
)

/** Cheap enough to poll every second. */
class MemoryMonitor(context: Context) {

    private val activityManager = context.applicationContext.getSystemService(ActivityManager::class.java)

    fun read(): MemoryStats {
        val info = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        return MemoryStats(readAppRss(), info.availMem, info.totalMem)
    }

    /**
     * VmRSS from /proc/self/status. Unlike the Java or native heap figures it includes
     * the model weights: they are mmap'ed from the file, and resident pages count here.
     * (ActivityManager.getProcessMemoryInfo is rate-limited and would show stale values.)
     */
    private fun readAppRss(): Long = try {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }
                ?.split(WHITESPACE)?.getOrNull(1)?.toLongOrNull()
                ?.times(1024)
        } ?: -1
    } catch (e: Exception) {
        -1
    }

    private companion object {
        val WHITESPACE = Regex("\\s+")
    }
}
