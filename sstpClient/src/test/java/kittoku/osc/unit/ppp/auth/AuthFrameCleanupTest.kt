package kittoku.osc.unit.ppp.auth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthFrameCleanupTest {
    @Test fun chapValueAndNamePayloadsAreZeroedAndDetached() {
        val frame = ChapChallenge()
        val value = byteArrayOf(1, 2, 3); val name = byteArrayOf(4, 5)
        frame.valueName.value = value; frame.valueName.name = name
        frame.clearSensitiveData()
        assertArrayEquals(byteArrayOf(0, 0, 0), value)
        assertArrayEquals(byteArrayOf(0, 0), name)
        assertEquals(0, frame.valueName.value.size); assertEquals(0, frame.valueName.name.size)
    }
    @Test fun chapMessagePayloadIsZeroedAndDetached() {
        val frame = ChapSuccess(); val message = byteArrayOf(7, 8, 9)
        frame.message.message = message; frame.clearSensitiveData()
        assertArrayEquals(byteArrayOf(0, 0, 0), message)
        assertEquals(0, frame.message.message.size)
    }
    @Test fun eapMethodPayloadIsZeroedAndDetached() {
        val frame = EAPResponse(); val payload = byteArrayOf(10, 11, 12)
        frame.typeData = payload; frame.clearSensitiveData()
        assertArrayEquals(byteArrayOf(0, 0, 0), payload)
        assertEquals(0, frame.typeData.size)
    }
}
