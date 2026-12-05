package vn.unlimit.softether.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.Socket

class ProtectedNetworkSocketOpenerTest {
    @Test
    fun protectMustPrecedeBindingAndSocketRemainsUnconnected() {
        val events = mutableListOf<String>()
        lateinit var opened: Socket
        val opener = ProtectedNetworkSocketOpener(
            protectFromVpn = { socket ->
                opened = socket
                events += "protect"
                true
            },
            bindToNetwork = { network: String, socket ->
                assertEquals("physical-network", network)
                assertTrue(socket === opened)
                events += "bind"
            },
        )

        val socket = opener.open("physical-network")

        assertEquals(listOf("protect", "bind"), events)
        assertFalse(socket.isClosed)
        assertFalse(socket.isConnected)
        socket.close()
    }

    @Test
    fun protectRejectionClosesSocketAndNeverBinds() {
        val events = mutableListOf<String>()
        lateinit var created: Socket
        val opener = ProtectedNetworkSocketOpener(
            protectFromVpn = { socket ->
                created = socket
                events += "protect"
                false
            },
            bindToNetwork = { _: String, _ -> events += "bind" },
        )

        val failure = runCatching { opener.open("physical-network") }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals(listOf("protect"), events)
        assertTrue(created.isClosed)
    }

    @Test
    fun protectionExceptionClosesSocketAndNeverBinds() {
        val events = mutableListOf<String>()
        lateinit var created: Socket
        val opener = ProtectedNetworkSocketOpener(
            protectFromVpn = { socket ->
                created = socket
                events += "protect"
                throw SecurityException("protect denied")
            },
            bindToNetwork = { _: String, _ -> events += "bind" },
        )

        val failure = runCatching { opener.open("physical-network") }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertTrue(failure?.cause is SecurityException)
        assertEquals(listOf("protect"), events)
        assertTrue(created.isClosed)
    }

    @Test
    fun bindFailureClosesAlreadyProtectedSocketWithoutFallback() {
        val events = mutableListOf<String>()
        lateinit var created: Socket
        val opener = ProtectedNetworkSocketOpener(
            protectFromVpn = { socket ->
                created = socket
                events += "protect"
                true
            },
            bindToNetwork = { _: String, _ ->
                events += "bind"
                throw SecurityException("bind denied")
            },
        )

        val failure = runCatching { opener.open("physical-network") }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertTrue(failure?.cause is SecurityException)
        assertEquals(listOf("protect", "bind"), events)
        assertTrue(created.isClosed)
    }
}
