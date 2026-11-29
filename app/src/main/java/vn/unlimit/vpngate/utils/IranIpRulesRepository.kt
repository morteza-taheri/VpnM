package vn.unlimit.vpngate.utils

import android.content.Context
import android.util.AtomicFile
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import vn.unlimit.routing.CidrListParser
import vn.unlimit.vpngate.data.remote.HttpFetcher
import vn.unlimit.vpngate.data.remote.OkHttpFetcher
import java.io.File
import java.net.URI
import java.security.MessageDigest

/**
 * Last-known-good Iranian IP range cache.
 *
 * The prefixes come from ipverse/country-ip-blocks (CC0-1.0), aggregated from
 * Regional Internet Registry records. Registration-country data is not a
 * guarantee of geolocation or actual network routing.
 */
data class IranIpRulesSnapshot(
    val schemaVersion: Int = 1,
    val fetchedAtMillis: Long,
    val ipv4Cidrs: List<String>,
    val ipv6Cidrs: List<String>,
    val ipv4SourceUrl: String,
    val ipv6SourceUrl: String,
    val sha256: String,
) {
    val allCidrs: List<String>
        get() = ipv4Cidrs + ipv6Cidrs
}

class IranIpRulesRepository(
    context: Context,
    private val fetcher: HttpFetcher = OkHttpFetcher(),
) {
    private val gson = Gson()
    private val cacheFile = AtomicFile(
        File(context.filesDir, "split-routing/iran-ip-rules.json").apply {
            parentFile?.mkdirs()
        },
    )

    suspend fun refresh(): IranIpRulesSnapshot = withContext(Dispatchers.IO) {
        val (ipv4Body, ipv6Body) = coroutineScope {
            val ipv4 = async { fetchFirst(IPv4_URLS) }
            val ipv6 = async { fetchFirst(IPv6_URLS) }
            ipv4.await() to ipv6.await()
        }

        // Verify source identity as well as syntax. A valid but unrelated
        // country feed must not become an Iranian route snapshot.
        requireFeedIdentity(ipv4Body.first, "IPv4")
        requireFeedIdentity(ipv6Body.first, "IPv6")

        // Validate both families before replacing the cache. A partial refresh
        // must never overwrite the last-known-good snapshot.
        val ipv4 = CidrListParser.parse(
            ipv4Body.first,
            ipv4 = true,
            minEntries = MIN_IPV4_ENTRIES,
            maxEntries = MAX_ENTRIES,
        ).map { it.toString() }
        val ipv6 = CidrListParser.parse(
            ipv6Body.first,
            ipv4 = false,
            minEntries = MIN_IPV6_ENTRIES,
            maxEntries = MAX_ENTRIES,
        ).map { it.toString() }

        val snapshot = IranIpRulesSnapshot(
            fetchedAtMillis = System.currentTimeMillis(),
            ipv4Cidrs = ipv4,
            ipv6Cidrs = ipv6,
            ipv4SourceUrl = ipv4Body.second,
            ipv6SourceUrl = ipv6Body.second,
            sha256 = checksum(ipv4, ipv6),
        )
        writeAtomically(snapshot)
        snapshot
    }

    /** Returns only a fully parsed and checksum-verified cached snapshot. */
    fun loadCachedSnapshot(): IranIpRulesSnapshot? {
        return try {
            val snapshot = cacheFile.openRead().bufferedReader(Charsets.UTF_8).use {
                gson.fromJson(it, IranIpRulesSnapshot::class.java)
            } ?: return null
            if (snapshot.schemaVersion != SCHEMA_VERSION) return null

            val ipv4 = CidrListParser.parse(
                snapshot.ipv4Cidrs.joinToString("\n"),
                ipv4 = true,
                minEntries = MIN_IPV4_ENTRIES,
                maxEntries = MAX_ENTRIES,
            ).map { it.toString() }
            val ipv6 = CidrListParser.parse(
                snapshot.ipv6Cidrs.joinToString("\n"),
                ipv4 = false,
                minEntries = MIN_IPV6_ENTRIES,
                maxEntries = MAX_ENTRIES,
            ).map { it.toString() }
            if (checksum(ipv4, ipv6) != snapshot.sha256) return null
            snapshot.copy(ipv4Cidrs = ipv4, ipv6Cidrs = ipv6)
        } catch (_: Exception) {
            null
        }
    }

    private fun requireFeedIdentity(body: String, family: String) {
        val header = body.lineSequence().take(5).map { it.trim() }.toSet()
        require("# Country: Iran (IR)" in header && "# Address family: $family" in header) {
            "Unexpected Iranian IP feed identity for $family"
        }
    }

    private suspend fun fetchFirst(urls: List<String>): Pair<String, String> {
        var lastFailure: Throwable? = null
        for (url in urls) {
            try {
                val response = fetcher.get(url)
                    ?: throw IllegalStateException("No HTTP response")
                if (response.status !in 200..299) {
                    throw IllegalStateException("HTTP ${response.status}")
                }
                val body = response.body
                    ?: throw IllegalStateException("Empty response body")
                if (body.toByteArray(Charsets.UTF_8).size > MAX_RESPONSE_BYTES) {
                    throw IllegalStateException("Response exceeds size limit")
                }
                val finalUri = URI(response.finalUrl)
                val finalHost = finalUri.host?.lowercase()
                val expectedPath = URI(url).path.substringAfterLast('/')
                if (!finalUri.scheme.equals("https", ignoreCase = true) ||
                    finalHost !in ALLOWED_HOSTS ||
                    !finalUri.path.orEmpty().contains("/country/ir/") ||
                    !finalUri.path.orEmpty().endsWith(expectedPath)
                ) {
                    throw IllegalStateException("Untrusted rule-source redirect: ${response.finalUrl}")
                }
                return body to response.finalUrl
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastFailure = error
            }
        }
        throw IllegalStateException("All Iranian IP range sources failed", lastFailure)
    }

    private fun writeAtomically(snapshot: IranIpRulesSnapshot) {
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

    private fun checksum(ipv4: List<String>, ipv6: List<String>): String {
        val canonical = buildString {
            append("ipv4\n")
            ipv4.forEach { append(it).append('\n') }
            append("ipv6\n")
            ipv6.forEach { append(it).append('\n') }
        }
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        private const val SCHEMA_VERSION = 1
        private const val MAX_RESPONSE_BYTES = 512 * 1024
        private const val MAX_ENTRIES = 4096
        private const val MIN_IPV4_ENTRIES = 100
        private const val MIN_IPV6_ENTRIES = 10
        private val ALLOWED_HOSTS = setOf("raw.githubusercontent.com", "cdn.jsdelivr.net")

        private const val IPV4_RAW =
            "https://raw.githubusercontent.com/ipverse/country-ip-blocks/master/country/ir/ipv4-aggregated.txt"
        private const val IPV6_RAW =
            "https://raw.githubusercontent.com/ipverse/country-ip-blocks/master/country/ir/ipv6-aggregated.txt"
        private const val IPV4_CDN =
            "https://cdn.jsdelivr.net/gh/ipverse/country-ip-blocks@master/country/ir/ipv4-aggregated.txt"
        private const val IPV6_CDN =
            "https://cdn.jsdelivr.net/gh/ipverse/country-ip-blocks@master/country/ir/ipv6-aggregated.txt"
        private val IPv4_URLS = listOf(IPV4_RAW, IPV4_CDN)
        private val IPv6_URLS = listOf(IPV6_RAW, IPV6_CDN)
    }
}
