package kittoku.osc.terminal

/**
 * Parses an HTTP/1.x status line without accepting incidental occurrences of
 * a status code in the reason phrase or other header text.
 */
internal fun parseHttpStatusCode(statusLine: String): Int? {
    val parts = statusLine.trim().split(Regex("\\s+"), limit = 3)
    if (parts.size < 2 || (parts[0] != "HTTP/1.0" && parts[0] != "HTTP/1.1")) {
        return null
    }

    val code = parts[1]
    if (code.length != 3 || code.any { it !in '0'..'9' }) return null
    return code.toIntOrNull()
}
