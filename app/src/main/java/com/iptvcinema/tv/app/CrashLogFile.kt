package com.iptvcinema.tv.app

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the last fatal crash in a small file, so it can be read later with
 * `adb shell run-as com.iptvcinema.tv cat files/last_crash.txt` even when nobody was watching
 * logcat. There is no crash reporting service, so this is the only record.
 */
internal object CrashLogFile {
    private const val TAG = "CrashLogFile"
    private const val FILE_NAME = "last_crash.txt"
    private const val MB = 1024 * 1024

    fun write(context: Context, thread: Thread, throwable: Throwable) {
        runCatching {
            File(context.filesDir, FILE_NAME).writeText(format(thread, throwable))
        }.onFailure { Log.w(TAG, "Could not save crash log", it) }
    }

    internal fun format(thread: Thread, throwable: Throwable, nowMs: Long = System.currentTimeMillis()): String {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / MB
        val stack = StringWriter().also { throwable.printStackTrace(PrintWriter(it)) }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
        return buildString {
            appendLine("time: $time")
            appendLine("thread: ${thread.name}")
            appendLine("heap: $usedMb MB used of ${runtime.maxMemory() / MB} MB")
            append(stack)
        }
    }
}
