package de.blinkt.openvpn.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LocalSocketAncillaryDescriptorTest {

    @Test
    fun receivesEveryDescriptorAttachedToOneWrite() {
        val socketName = "vpnm-fd-${UUID.randomUUID()}"
        val server = LocalServerSocket(socketName)
        val client = LocalSocket()
        var accepted: LocalSocket? = null
        val firstPipe = ParcelFileDescriptor.createPipe()
        val secondPipe = ParcelFileDescriptor.createPipe()
        var received: Array<java.io.FileDescriptor>? = null

        try {
            client.connect(
                LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT)
            )
            val peer = server.accept()
            accepted = peer

            client.setFileDescriptorsForSend(
                arrayOf(firstPipe[0].fileDescriptor, secondPipe[0].fileDescriptor)
            )
            client.outputStream.write(byteArrayOf(0x5a))
            client.outputStream.flush()

            val payload = ByteArray(1)
            assertEquals(1, peer.inputStream.read(payload))
            assertEquals(0x5a, payload[0].toInt() and 0xff)

            received = peer.ancillaryFileDescriptors
            assertEquals("both SCM_RIGHTS descriptors must be delivered", 2, received?.size)
            assertTrue("first received descriptor must be valid", received!![0].valid())
            assertTrue("second received descriptor must be valid", received!![1].valid())
            assertTrue("SCM_RIGHTS must not consume the sender's first descriptor",
                firstPipe[0].fileDescriptor.valid())
            assertTrue("SCM_RIGHTS must not consume the sender's second descriptor",
                secondPipe[0].fileDescriptor.valid())
        } finally {
            received?.forEach { fd ->
                if (fd.valid()) {
                    runCatching { Os.close(fd) }
                }
            }
            accepted?.close()
            client.close()
            server.close()
            firstPipe.forEach { it.close() }
            secondPipe.forEach { it.close() }
        }
    }
}
