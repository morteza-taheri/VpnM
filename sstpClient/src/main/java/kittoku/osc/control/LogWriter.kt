package kittoku.osc.control

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


internal class LogWriter(logOutput: OutputStream) {
    private val mutex = Mutex()
    private val outputStream = BufferedOutputStream(logOutput)
    private var closed = false
    private val currentTime: String
        get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())

    @Synchronized
    internal fun write(message: String) {
        if (closed) return
        // Diagnostics are best-effort: a revoked document-provider grant or
        // full storage must never take down the VPN service.
        try {
            outputStream.write("[$currentTime] $message\n".toByteArray(Charsets.UTF_8))
        } catch (_: IOException) {
            close()
        }
    }

    internal suspend fun report(message: String) {
        mutex.withLock { write(message) }
    }

    @Synchronized
    internal fun close() {
        if (closed) return
        closed = true
        runCatching { outputStream.flush() }
        runCatching { outputStream.close() }
    }
}
