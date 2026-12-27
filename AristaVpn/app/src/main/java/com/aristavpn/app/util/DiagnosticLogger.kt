package com.aristavpn.app.util

import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** App-owned journal, independent of LogUtil's configured level and Android's circular logcat buffer. */
object DiagnosticLogger {
    private const val FILE_NAME = "aristavpn-diagnostics.log"
    private const val TAG = "AristaVpn-Diagnostics"
    private const val MAX_BYTES = 4L * 1024L * 1024L
    private const val RETAIN_BYTES = 2L * 1024L * 1024L
    private val lock = Any()
    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        record("APP", "DIAGNOSTICS_INITIALIZED process=${Process.myPid()} package=${context.packageName}")
    }

    fun record(component: String, message: String) = write(Log.INFO, component, message, null)
    fun warning(component: String, message: String) = write(Log.WARN, component, message, null)
    fun failure(component: String, message: String, error: Throwable? = null) =
        write(Log.ERROR, component, message, error)

    private fun write(priority: Int, component: String, message: String, error: Throwable?) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val detail = buildString {
            append(timestamp).append(" pid=").append(Process.myPid())
            append(" thread=").append(Thread.currentThread().name)
            append(" ").append(component).append(" | ").append(redact(message))
            if (error != null) {
                append(" | exception=").append(error.javaClass.name).append(": ").append(redact(error.message.orEmpty()))
                error.stackTrace.take(24).forEach { append("\n    at ").append(it.toString()) }
                error.cause?.let { append("\n    caused by ").append(it.javaClass.name).append(": ").append(redact(it.message.orEmpty())) }
            }
        }
        Log.println(priority, TAG, detail)
        val context = appContext ?: return
        try {
            synchronized(lock) {
                RandomAccessFile(File(context.filesDir, FILE_NAME), "rw").use { output ->
                    val channel = output.channel
                    val fileLock = channel.lock()
                    try {
                        val bytes = (detail + "\n").toByteArray(StandardCharsets.UTF_8)
                        if (channel.size() + bytes.size > MAX_BYTES) {
                            val keep = minOf(channel.size(), RETAIN_BYTES).toInt()
                            val tail = ByteBuffer.allocate(keep)
                            channel.position(channel.size() - keep)
                            while (tail.hasRemaining() && channel.read(tail) > 0) Unit
                            tail.flip()
                            channel.truncate(0)
                            channel.position(0)
                            while (tail.hasRemaining()) channel.write(tail)
                        }
                        channel.position(channel.size())
                        val buffer = ByteBuffer.wrap(bytes)
                        while (buffer.hasRemaining()) channel.write(buffer)
                    } finally {
                        fileLock.release()
                    }
                }
            }
        } catch (writeError: Exception) {
            Log.e(TAG, "Could not persist diagnostic entry", writeError)
        }
    }

    fun readLogs(context: Context): List<String> = try {
        File(context.applicationContext.filesDir, FILE_NAME).takeIf { it.isFile }
            ?.readLines(StandardCharsets.UTF_8)?.takeLast(12000).orEmpty()
    } catch (error: Exception) {
        Log.e(TAG, "Could not read diagnostic journal", error)
        emptyList()
    }

    fun clear(context: Context) {
        try {
            synchronized(lock) {
                RandomAccessFile(File(context.applicationContext.filesDir, FILE_NAME), "rw").use { output ->
                    val channel = output.channel
                    val fileLock = channel.lock()
                    try {
                        channel.truncate(0)
                    } finally {
                        fileLock.release()
                    }
                }
            }
            record("LOGCAT", "Diagnostic journal cleared by user")
        } catch (error: Exception) {
            failure("LOGCAT", "Could not clear diagnostic journal", error)
        }
    }

    private fun redact(value: String): String =
        value.replace(Regex("""(?i)https?://[^\s)]+"""), "[URL_REDACTED]")
}
