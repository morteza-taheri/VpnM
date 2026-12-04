package vn.unlimit.vpngate.utils

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import vn.unlimit.routing.DomainListParser
import vn.unlimit.vpngate.data.remote.HttpFetcher
import vn.unlimit.vpngate.data.remote.OkHttpFetcher
import vn.unlimit.vpngate.data.remote.RedirectPolicy
import java.io.File
import java.net.URI
import java.security.MessageDigest

/**
 * Last-known-good cache for the public Iranian hosted-domain list.
 *
 * The feed is plain newline-delimited text. We intentionally do not download
 * or parse Chocolate4U's binary geosite.dat here; that format needs a
 * compatible geosite decoder and must never be treated as UTF-8 text.
 */
data class IranDomainRulesSnapshot(
    val schemaVersion: Int = 1,
    val fetchedAtMillis: Long,
    val domains: List<String>,
    val sourceUrl: String,
    val sha256: String,
) {
    val domainCount: Int get() = domains.size
}

class IranDomainRulesRepository(
    context: Context,
    private val fetcher: HttpFetcher = OkHttpFetcher(),
) {
    private val gson = Gson()
    private val cacheFile = AtomicFile(
        File(context.filesDir, "split-routing/iran-domain-rules.json").apply {
            parentFile?.mkdirs()
        },
    )

    suspend fun refresh(): IranDomainRulesSnapshot = withContext(Dispatchers.IO) {
        var lastFailure: Throwable? = null
        for ((feedUrl, checksumUrl) in SOURCES) {
            try {
                val feed = fetch(feedUrl, isChecksum = false)
                val checksum = fetch(checksumUrl, isChecksum = true)
                    .first
                    .trim()
                    .split(Regex("\\s+"))
                    .first()
                    .lowercase()
                require(checksum.matches(Regex("[a-f0-9]{64}"))) {
                    "Invalid domain feed checksum"
                }
                val parsed = DomainListParser.parse(feed.first)
                val actual = sha256(feed.first)
                require(actual == checksum) { "Iranian domain feed checksum mismatch" }

                val snapshot = IranDomainRulesSnapshot(
                    fetchedAtMillis = System.currentTimeMillis(),
                    domains = parsed.domains,
                    sourceUrl = feed.second,
                    sha256 = sha256(parsed.domains.joinToString("\n") + "\n"),
                )
                writeAtomically(snapshot)
                return@withContext snapshot
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastFailure = error
            }
        }
        throw IllegalStateException("All Iranian domain-list sources failed", lastFailure)
    }

    /** Returns only a fully parsed and checksum-verified cached snapshot. */
    fun loadCachedSnapshot(): IranDomainRulesSnapshot? {
        return try {
        val snapshot = cacheFile.openRead().bufferedReader(Charsets.UTF_8).use {
            gson.fromJson(it, IranDomainRulesSnapshot::class.java)
        } ?: return null
        if (snapshot.schemaVersion != SCHEMA_VERSION) return null
        val canonical = DomainListParser.parse(
            snapshot.domains.joinToString("\n"),
        ).domains
        if (canonical != snapshot.domains || sha256(canonical.joinToString("\n") + "\n") != snapshot.sha256) {
            return null
        }
        snapshot
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetch(url: String, isChecksum: Boolean): Pair<String, String> {
        val response = fetcher.get(url, REDIRECT_POLICY)
            ?: throw IllegalStateException("No HTTP response")
        require(response.status in 200..299 && !response.redirectRejected) {
            "Domain source HTTP failure: ${response.status}"
        }
        val body = response.body ?: throw IllegalStateException("Empty domain source")
        require(body.toByteArray(Charsets.UTF_8).size <= if (isChecksum) 256 else MAX_RESPONSE_BYTES) {
            "Domain source exceeds size limit"
        }
        val requested = URI(url)
        val final = URI(response.finalUrl)
        require(final.scheme.equals("https", ignoreCase = true) &&
            final.host?.lowercase() in ALLOWED_HOSTS &&
            final.path == requested.path
        ) { "Untrusted Iranian domain-source redirect" }
        return body to response.finalUrl
    }

    private fun writeAtomically(snapshot: IranDomainRulesSnapshot) {
        val stream = cacheFile.startWrite()
        try {
            stream.write(gson.toJson(snapshot).toByteArray(Charsets.UTF_8))
            stream.fd.sync()
            cacheFile.finishWrite(stream)
        } catch (error: Exception) {
            cacheFile.failWrite(stream)
            throw error
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    companion object {
        private const val SCHEMA_VERSION = 1
        private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
        private val ALLOWED_HOSTS = setOf("raw.githubusercontent.com", "cdn.jsdelivr.net")
        private val REDIRECT_POLICY = RedirectPolicy(
            allowedAuthorities = ALLOWED_HOSTS,
            allowedSchemes = setOf("https"),
            allowSecureUpgrade = true,
        )
        private val SOURCES = listOf(
            "https://raw.githubusercontent.com/bootmortis/iran-hosted-domains/release/domains.txt" to
                "https://raw.githubusercontent.com/bootmortis/iran-hosted-domains/release/domains.txt.sha256",
            "https://cdn.jsdelivr.net/gh/bootmortis/iran-hosted-domains@release/domains.txt" to
                "https://cdn.jsdelivr.net/gh/bootmortis/iran-hosted-domains@release/domains.txt.sha256",
        )
    }
}
