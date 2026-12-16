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

    @Test
    fun preservesDescriptorBatchesAcrossWritesAndFragmentedManagementLines() {
        val socketName = "vpnm-fd-batches-${UUID.randomUUID()}"
        val server = LocalServerSocket(socketName)
        val client = LocalSocket()
        var accepted: LocalSocket? = null
        val firstPipe = ParcelFileDescriptor.createPipe()
        val secondPipe = ParcelFileDescriptor.createPipe()
        val receivedBatches = mutableListOf<Array<java.io.FileDescriptor>>()

        try {
            client.connect(
                LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT)
            )
            val peer = server.accept()
            accepted = peer

            // The first descriptor accompanies a deliberately fragmented command.
            client.setFileDescriptorsForSend(arrayOf(firstPipe[0].fileDescriptor))
            client.outputStream.write("PROT".toByteArray(Charsets.UTF_8))
            client.outputStream.flush()

            // Complete the first command without ancillary data, then send a
            // second complete command with a distinct descriptor batch.
            client.outputStream.write("ECTFD\n".toByteArray(Charsets.UTF_8))
            client.outputStream.flush()
            client.setFileDescriptorsForSend(arrayOf(secondPipe[0].fileDescriptor))
            client.outputStream.write("PROTECTFD\n".toByteArray(Charsets.UTF_8))
            client.outputStream.flush()

            val expected = "PROTECTFD\nPROTECTFD\n"
            val actual = StringBuilder()
            repeat(expected.length) {
                val next = peer.inputStream.read()
                assertTrue("peer must receive every command byte", next >= 0)
                actual.append(next.toChar())

                val batch = peer.ancillaryFileDescriptors
                if (batch != null)
                    receivedBatches.add(batch)
            }

            assertEquals("fragmented and coalesced command bytes must remain ordered",
                expected, actual.toString())
            assertEquals("each descriptor-bearing write must remain a distinct batch",
                2, receivedBatches.size)
            assertEquals(1, receivedBatches[0].size)
            assertEquals(1, receivedBatches[1].size)
            assertTrue(receivedBatches[0][0].valid())
            assertTrue(receivedBatches[1][0].valid())
            assertTrue("sending must not consume the sender's first descriptor",
                firstPipe[0].fileDescriptor.valid())
            assertTrue("sending must not consume the sender's second descriptor",
                secondPipe[0].fileDescriptor.valid())
        } finally {
            receivedBatches.forEach { batch ->
                batch.forEach { fd ->
                    if (fd.valid())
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


    @Test
    fun preservesDescriptorBatchesWhenProductionSizedReadCoalescesStreamData() {
        val socketName = "vpnm-fd-bulk-${UUID.randomUUID()}"
        val server = LocalServerSocket(socketName)
        val client = LocalSocket()
        var accepted: LocalSocket? = null
        val firstPipe = ParcelFileDescriptor.createPipe()
        val secondPipe = ParcelFileDescriptor.createPipe()
        val receivedBatches = mutableListOf<Array<java.io.FileDescriptor>>()

        try {
            client.connect(
                LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT)
            )
            val peer = server.accept()
            accepted = peer

            // Queue two separate descriptor-bearing management writes before reading.
            client.setFileDescriptorsForSend(arrayOf(firstPipe[0].fileDescriptor))
            client.outputStream.write("PROTECTFD\\n".toByteArray(Charsets.UTF_8))
            client.outputStream.flush()
            client.setFileDescriptorsForSend(arrayOf(secondPipe[0].fileDescriptor))
            client.outputStream.write("PROTECTFD\\n".toByteArray(Charsets.UTF_8))
            client.outputStream.flush()

            val expected = "PROTECTFD\\nPROTECTFD\\n"
            val actual = StringBuilder()
            val buffer = ByteArray(2048)
            while (actual.length < expected.length) {
                val count = peer.inputStream.read(buffer)
                assertTrue("peer must receive stream bytes", count > 0)
                actual.append(String(buffer, 0, count, Charsets.UTF_8))

                // Match production: read a large chunk, then drain ancillary data.
                val batch = peer.ancillaryFileDescriptors
                if (batch != null)
                    receivedBatches.add(batch)
            }

            assertEquals("management byte stream must remain ordered", expected, actual.toString())
            assertEquals("both descriptor-bearing writes must be observable", 2,
                receivedBatches.sumOf { it.size })
            assertTrue(receivedBatches.all { batch -> batch.all { it.valid() } })
            assertTrue(firstPipe[0].fileDescriptor.valid())
            assertTrue(secondPipe[0].fileDescriptor.valid())
        } finally {
            receivedBatches.forEach { batch ->
                batch.forEach { fd ->
                    if (fd.valid())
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
