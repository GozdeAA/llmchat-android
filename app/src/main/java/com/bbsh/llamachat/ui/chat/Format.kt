package com.bbsh.llamachat.ui.chat

import java.util.Locale

private const val MB = 1024L * 1024
private const val GB = 1024L * MB

internal fun formatCount(n: Int): String = String.format(Locale.US, "%,d", n)

internal fun formatSpeed(tokensPerSecond: Double): String =
    String.format(Locale.US, "%.1f tok/s", tokensPerSecond)

internal fun formatBytes(b: Long): String =
    if (b >= GB) String.format(Locale.US, "%.2f GB", b.toDouble() / GB)
    else String.format(Locale.US, "%d MB", b / MB)
