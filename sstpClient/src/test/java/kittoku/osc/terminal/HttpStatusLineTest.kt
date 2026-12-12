package kittoku.osc.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpStatusLineTest {
    @Test
    fun acceptsOnlyExplicitHttp10Or11StatusCodes() {
        assertEquals(200, parseHttpStatusCode("HTTP/1.1 200 OK"))
        assertEquals(200, parseHttpStatusCode("HTTP/1.0 200"))
        assertEquals(407, parseHttpStatusCode("HTTP/1.1 407 Proxy Authentication Required"))
        assertEquals(403, parseHttpStatusCode("HTTP/1.1 403 Forbidden"))
    }

    @Test
    fun rejectsStatusCodeMentionedOutsideTheStatusToken() {
        // The status is 500; the "200" in the reason phrase must not override it.
        assertEquals(500, parseHttpStatusCode("HTTP/1.1 500 Error mentioning 200"))
        assertNull(parseHttpStatusCode("HTTP/1.1 2000 OK"))
        assertNull(parseHttpStatusCode("not-http 200 OK"))
        assertNull(parseHttpStatusCode("HTTP/2 200 OK"))
        assertNull(parseHttpStatusCode(""))
    }
}
