package com.ljyh.mei.utils.log

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class FileLoggingTree(context: Context) : Timber.Tree() {

    private val context = context.applicationContext

    // Format timestamps on the caller thread (guarded: SimpleDateFormat is not thread-safe) and
    // write sequentially on one thread. The previous Dispatchers.IO fan-out ran each log line in a
    // separate coroutine with its own FileWriter, which reordered timestamps/lines under load and
    // queued thousands of file-open operations right around transitions.
    private val dateLock = Any()
    private val logDateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val dayDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "file-log-writer")
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    @Volatile private var openWriter: BufferedWriter? = null
    @Volatile private var openWriterDay: String? = null

    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        if (priority == Log.VERBOSE) return

        val now = Date()
        val time = synchronized(dateLock) { logDateFormat.format(now) }
        val day = synchronized(dateLock) { dayDateFormat.format(now) }
        val level = when (priority) {
            Log.DEBUG -> "D"
            Log.INFO -> "I"
            Log.WARN -> "W"
            Log.ERROR -> "E"
            else -> "V"
        }
        val entry = StringBuilder()
            .append("$time $level/$tag: $message\n")
            .apply {
                if (t != null) append(Log.getStackTraceString(t))
            }
            .toString()

        scope.launch {
            writeEntry(day, entry)
        }
    }

    private fun writeEntry(day: String, entry: String) {
        try {
            val logDir = File(context.filesDir, "app_logs")
            if (!logDir.exists()) logDir.mkdirs()

            val writer = if (openWriter != null && openWriterDay == day) {
                openWriter!!
            } else {
                closeWriter()
                val created = BufferedWriter(FileWriter(File(logDir, "log-$day.txt"), true), 32 * 1024)
                openWriter = created
                openWriterDay = day
                created
            }
            writer.append(entry)
            writer.flush()
        } catch (e: Exception) {
            closeWriter()
            Log.e("FileLoggingTree", "Error writing log to file", e)
        }
    }

    private fun closeWriter() {
        try {
            openWriter?.close()
        } catch (_: Exception) {
        }
        openWriter = null
        openWriterDay = null
    }
}
