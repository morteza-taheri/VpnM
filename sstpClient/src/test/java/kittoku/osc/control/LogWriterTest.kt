package kittoku.osc.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class LogWriterTest {
    @Test
    fun closeIsIdempotentAndLateWritesAreIgnored() {
        val output = ByteArrayOutputStream()
        val writer = LogWriter(output)

        writer.write("before close")
        writer.close()
        writer.write("after close")
        writer.close()

        val saved = output.toString(Charsets.UTF_8.name())
        assertTrue(saved.contains("before close"))
        assertFalse(saved.contains("after close"))
    }
    @Test
    fun storageWriteFailureDoesNotEscapeIntoVpnService() {
        val brokenOutput = object : OutputStream() {
            override fun write(value: Int) {
                throw IOException("storage unavailable")
            }
        }
        val writer = LogWriter(brokenOutput)

        writer.write("best effort")
        writer.close()
        writer.write("late write")
    }

}
