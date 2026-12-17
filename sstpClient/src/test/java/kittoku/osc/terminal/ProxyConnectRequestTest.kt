package kittoku.osc.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyConnectRequestTest {
    @Test
    fun buildsConnectRequestWithoutAuthorizationWhenCredentialsAreAbsent() {
        val request = buildProxyConnectRequest("proxy.example", 8080, null)
        try {
            assertEquals(
                "CONNECT proxy.example:8080 HTTP/1.1\\r\\n" +
                    "Host: proxy.example:8080\\r\\n" +
                    "SSTPVERSION: 1.0\\r\\n\\r\\n",
                request.toString(Charsets.US_ASCII)
            )
        } finally {
            request.fill(0)
        }
    }

    @Test
    fun copiesBasicAuthorizationBytesIntoRequestWithoutChangingWireFormat() {
        val encodedCredentials = "dXNlcjpwYXNz".toByteArray(Charsets.US_ASCII)
        val request = buildProxyConnectRequest("proxy.example", 443, encodedCredentials)
        try {
            encodedCredentials.fill(0)
            assertEquals(
                "CONNECT proxy.example:443 HTTP/1.1\\r\\n" +
                    "Host: proxy.example:443\\r\\n" +
                    "SSTPVERSION: 1.0\\r\\n" +
                    "Proxy-Authorization: Basic dXNlcjpwYXNz\\r\\n\\r\\n",
                request.toString(Charsets.US_ASCII)
            )
        } finally {
            request.fill(0)
            encodedCredentials.fill(0)
        }
    }

    @Test
    fun treatsAnEmptyEncodedCredentialAsNoAuthorizationHeader() {
        val request = buildProxyConnectRequest("proxy.example", 443, ByteArray(0))
        try {
            assertEquals(
                "CONNECT proxy.example:443 HTTP/1.1\\r\\n" +
                    "Host: proxy.example:443\\r\\n" +
                    "SSTPVERSION: 1.0\\r\\n\\r\\n",
                request.toString(Charsets.US_ASCII)
            )
        } finally {
            request.fill(0)
        }
    }
}
