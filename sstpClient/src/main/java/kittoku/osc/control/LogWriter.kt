package kittoku.osc.control

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.BufferedOutputStream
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
        // use directly if it's cannot be race condition, like onCreate and onDestroy
        outputStream.write("[$currentTime] $message\n".toByteArray(Charsets.UTF_8))
    }

    internal suspend fun report(message: String) {
        mutex.withLock { write(message) }
    }

    @Synchronized
    internal fun close() {
        if (closed) return
        try {
            outputStream.flush()
        } finally {
            closed = true
            outputStream.close()
        }
    }
}
