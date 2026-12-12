package kittoku.osc.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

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
}
