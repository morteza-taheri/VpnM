package vn.unlimit.vpngate.data.remote

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import vn.unlimit.vpngate.data.model.CollectorLog
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.Socket
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * One HTTP exchange, including where it ACTUALLY ended up.
 *
 * Stage 2C-A: the previous fetcher returned a bare body, so a redirect
 * could move a canonical or mirror fetch to any host and the origin was
 * simply lost. The requested URL, the final URL, the status, the content
 * type and the followed/rejected redirect chain are now all part of the
 * result, so acceptance can be decided on evidence instead of a keyword.
 */
data class HttpResponse(
    val requestedUrl: String,
    val finalUrl: String,
    val status: Int,
    val contentType: String?,
    val body: String?,
    val redirectChain: List<String> = emptyList(),
    val redirectRejected: Boolean = false,
    val redirectRejectionReason: String? = null,
    /**
     * Stage G-5: the server answered `304 Not Modified` and [body] is the
     * previously downloaded body it is describing. The content is current by
     * the server's own assertion; only the transfer was skipped.
     */
    val servedFromValidatorCache: Boolean = false,
    /** Validators the server attached to this body, for the next request. */
    val etag: String? = null,
    val lastModified: String? = null,
)

/** Minimal fetch boundary so parsers stay unit-testable offline. */
interface HttpFetcher {
    /**
     * @param redirectPolicy when present, only hops this policy allows are
     *   followed; a hop outside it ends the chain and the response is
     *   reported as rejected instead of silently accepted.
     */
    suspend fun get(
        url: String,
        redirectPolicy: RedirectPolicy? = null,
    ): HttpResponse?
}

/**
 * Resilient DNS provider that prevents DNS poisoning/filtering of
 * vpngate.net domain (common in censored environments like Iran).
 * Falls back to known genuine server IP pool when DNS fails or returns
 * local/poisoned redirect IPs.
 */
class ResilientDns(
    private val resolve: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
) : Dns {
    companion object {
        private val VPNGATE_FALLBACK_IPS = listOf(
            "130.158.75.39",
            "130.158.75.35",
            "130.158.75.42",
            "130.158.75.44",
            "130.158.75.40",
            "130.158.75.38",
            "130.158.75.36",
            "130.158.75.48",
        )
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val lower = hostname.lowercase()
        return try {
            val systemAddresses = resolve(hostname)
            // Filter out poisoned / private redirect IP addresses (e.g. 10.x.x.x)
            val valid = systemAddresses.filterNot { it.isSiteLocalAddress || it.isLoopbackAddress || it.isAnyLocalAddress }
            if (valid.isNotEmpty()) {
                valid
            } else if (lower == "www.vpngate.net" || lower == "vpngate.net") {
                VPNGATE_FALLBACK_IPS.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
            } else {
                systemAddresses
            }
        } catch (e: Exception) {
            if (lower == "www.vpngate.net" || lower == "vpngate.net") {
                VPNGATE_FALLBACK_IPS.mapNotNull { ip ->
                    runCatching { InetAddress.getByName(ip) }.getOrNull()
                }
            } else {
                throw e
            }
        }
    }
}

/**
 * The one place every collector client gets its knobs.
 *
 * R4b added a *second* client that is bound to a specific [Network]. If the
 * open and the bound client drifted apart — a different timeout, a different
 * DNS provider, redirects followed on one and not the other — then "the same
 * request on the other path" would stop being the same request, and a
 * fallback to open would silently change what is fetched. Building both from
 * this one builder makes that drift impossible.
 */
internal fun collectorClientBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
    .dns(ResilientDns())
    // Cleartext is gated in code, not in XML: the VPN Gate mirror addresses
    // rotate, so a static `network_security_config` allowlist blocked every
    // newly discovered mirror. See CleartextMirrorPolicy.
    .addInterceptor(CleartextMirrorInterceptor())
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    // Redirects are followed by hand so every hop can be checked against
    // the source's own policy. OkHttp must not follow them blindly.
    .followRedirects(false)
    .followSslRedirects(false)

/** The default (open-network) collector client. */
fun defaultCollectorClient(): OkHttpClient = collectorClientBuilder().build()

/**
 * R4b: a collector client whose sockets come from [socketFactory] instead of
 * from the system default.
 *
 * This is the whole of the binding mechanism, and it is deliberately narrow:
 * it changes *which interface the socket is opened on* and nothing else.
 * `Network.bindProcessToNetwork()` is NOT used anywhere — see
 * `SERVER_SOURCE_ARCHITECTURE.md` §7 Q2, which requires per-request binding
 * precisely so that a bound fetch can never capture the rest of the process.
 *
 * Split out from [boundToNetwork] so it can be unit-tested on a plain JVM:
 * `android.net.Network` cannot be constructed there, but a [SocketFactory]
 * can.
 */
fun boundToSocketFactory(
    socketFactory: SocketFactory,
    dns: Dns = ResilientDns(),
): OkHttpClient =
    collectorClientBuilder().socketFactory(socketFactory).dns(dns).build()

/**
 * R4b: same as [boundToSocketFactory], taking the [Network] the caller holds.
 *
 * @param network typically `GlobalVpnTracker.currentVpnNetwork()` — the
 *   system VPN network the tracker's watcher observed.
 */
/**
 * ROUTING-REACHABILITY-AND-EPERM-DIAGNOSTICS (M2, spec §1.6.36) — diagnostics-only
 * wrapper around the VPN-network binding.
 *
 * On the device (DEVICE_VERIFY_CLUSTER_v1.0.43_REPORT.md §8) a VPN-rung fetch failed
 * with `EPERM (Operation not permitted)` while binding a socket to the VPN network.
 * The binding itself is narrow (`Network.getSocketFactory()`, never
 * `bindProcessToNetwork()` — see SERVER_SOURCE_ARCHITECTURE.md §7 Q2), but the failure
 * was previously only visible as a generic "Request failed". These two log lines make
 * the bind attempt and its failure attribute to a network, so the next device run can
 * tell a *construction-time* failure (a stale/revoked `Network`, surfaced here) from a
 * *socket-open-time* EPERM (surfaced later in `OkHttpFetcher.execute`). Control flow
 * is unchanged: every exception is re-thrown.
 */
/**
 * Resolve through the selected VPN Network first. Some VpnService stacks expose
 * a usable VPN socket route but do not expose working per-Network DNS through
 * Network.getAllByName(). In that case Android's active-network resolver is a
 * safe DNS fallback while the actual TCP socket remains bound to the selected
 * VPN SocketFactory. This never changes the transport rung or binds a socket
 * to the process default network.
 */
internal fun networkBoundDns(
    networkLookup: (String) -> List<InetAddress>,
    fallbackLookup: (String) -> List<InetAddress> = { Dns.SYSTEM.lookup(it) },
): Dns = ResilientDns { hostname ->
    val networkAddresses = try {
        networkLookup(hostname).takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        CollectorLog.d(
            "[dns] VPN Network resolver failed host=$hostname " +
                "exception=${e.javaClass.simpleName}; trying Android active-network resolver",
        )
        null
    }
    networkAddresses ?: run {
        CollectorLog.d("[dns] using Android active-network resolver host=$hostname")
        fallbackLookup(hostname).takeIf { it.isNotEmpty() }
            ?: throw java.net.UnknownHostException("No DNS addresses for $hostname")
    }
}

fun boundToNetwork(network: Network): OkHttpClient =
    try {
        // Keep DNS and TCP on the VPN whenever its resolver is functional.
        // Certain OpenVPN/SSTP providers do not publish DNS on this Network;
        // networkBoundDns retries name resolution through Android's active
        // network resolver but the resulting TCP socket is still VPN-bound.
        val networkDns = networkBoundDns(networkLookup = { hostname ->
            network.getAllByName(hostname).toList()
        })
        val client = boundToSocketFactory(network.socketFactory, networkDns)
        CollectorLog.d("[bind] ok network=$network")
        client
    } catch (e: Throwable) {
        CollectorLog.d("[bind] FAILED network=$network errno=${e.message}")
        throw e
    }

/**
 * v1.0.45 (§1.6.38) — an explicit non-VPN client.
 *
 * The old `path=open` was *unbound*: it followed whatever network the OS had as
 * default, which is the app's own tunnel whenever that tunnel is up and the app
 * is not self-excluded. So "open" was never "outside the tunnel". This helper
 * binds to a NOT_VPN + INTERNET network (see
 * [GlobalVpnTracker.currentPhysicalNetwork]) so the request really leaves over
 * Wi-Fi or cellular. The log lines mirror [boundToNetwork] so a device run can
 * tell a construction-time failure from a socket-open-time EPERM.
 */
fun boundToPhysicalNetwork(network: Network): OkHttpClient =
    try {
        val networkDns = ResilientDns { hostname ->
            network.getAllByName(hostname).toList()
        }
        val client = boundToSocketFactory(network.socketFactory, networkDns)
        CollectorLog.d("[bind-physical] ok network=$network")
        client
    } catch (e: Throwable) {
        CollectorLog.d("[bind-physical] FAILED network=$network errno=${e.message}")
        throw e
    }

class OkHttpFetcher(
    private val client: OkHttpClient = defaultCollectorClient(),
    private val requestDelayMs: Long = 0,
    /**
     * Stage G-5: send `If-None-Match` / `If-Modified-Since` when a previous
     * body for the URL is remembered, and answer a `304` from that body.
     *
     * On by default. A caller that must see the raw wire result (a diagnostic
     * dump, or a test asserting header behaviour) can turn it off.
     */
    private val conditional: Boolean = true,
    /**
     * Whether a discovered public HTTP mirror may be fetched over a raw socket.
     *
     * Android's cleartext policy is static and the official VPN Gate mirror
     * directory rotates IP:port endpoints, so a fixed allowlist goes stale and
     * those mirrors would otherwise be unreachable. The raw path is narrowly
     * scoped (see [executeCleartextMirror]) but it deliberately bypasses the
     * OkHttp client — including any interceptor a caller installed. A test that
     * needs every request to travel through its own client (a blocking
     * interceptor proving the refresh deadline, for example) must turn it off,
     * or the mirror can answer around the client it is trying to observe.
     */
    private val allowCleartextMirrors: Boolean = true,
) : HttpFetcher {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/145.0 Safari/537.36"

        /**
         * BLOCK v1.0.77: the largest response body this client will buffer.
         *
         * The real feeds are well under 1 MB (the emergency CSV is ~0.9 MB, the
         * HTML page ~0.5 MB), so 8 MB leaves ample head-room while keeping a
         * hostile or misconfigured source from exhausting the heap.
         */
        const val MAX_RESPONSE_BYTES: Long = 8L * 1024L * 1024L
    }

    override suspend fun get(
        url: String,
        redirectPolicy: RedirectPolicy?,
    ): HttpResponse? = withContext(Dispatchers.IO) {
        execute(url, redirectPolicy)
    }

    /**
     * One request per hop. Every hop is checked against the source's own
     * policy; a hop outside it ends the chain with the response marked as
     * rejected, so no foreign body can ever be returned.
     */
    private suspend fun execute(url: String, redirectPolicy: RedirectPolicy?): HttpResponse? {
        // Android's cleartext policy is static and the official VPN Gate mirror
        // directory intentionally rotates IP:port endpoints. A fixed XML
        // allowlist therefore becomes stale. Use a narrowly scoped raw-socket
        // HTTP/1.1 path only for SourceUrl-validated public mirrors; canonical
        // feeds and all HTTPS traffic remain on OkHttp with normal TLS checks.
        if (allowCleartextMirrors &&
            url.startsWith("http://", ignoreCase = true) &&
            SourceUrl.forMirror(url, SourceKind.DISCOVERED_MIRROR) != null
        ) {
            return executeCleartextMirror(url, redirectPolicy)
        }
        CollectorLog.d("GET $url")
        val chain = mutableListOf<String>()
        var current = url
        var hops = 0
        val maxHops = redirectPolicy?.maxHops ?: RedirectPolicy.DEFAULT_MAX_HOPS

        while (true) {
            var followTo: String? = null

            val response: HttpResponse = try {
                // Stage G-5: offer the validators this URL last gave us. A null
                // entry simply means "no conditional request", i.e. exactly the
                // previous behaviour.
                val cached = if (conditional) HttpCache.get(current) else null

                val builder = Request.Builder()
                    .url(current)
                    .header("User-Agent", USER_AGENT)
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    )
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Connection", "keep-alive")
                cached?.etag?.let { builder.header("If-None-Match", it) }
                cached?.lastModified?.let { builder.header("If-Modified-Since", it) }
                val request = builder.build()

                callWithCancel(request).use { raw ->
                    val status = raw.code
                    val location = raw.header("Location")
                    val isRedirect = status in 300..399

                    // Stage G-5: 304 is inside 300..399 but is NOT a redirect.
                    // It asserts that the body we already hold is current, so
                    // the remembered body is returned as a normal success and
                    // the megabyte is not transferred again. With no remembered
                    // body there is nothing to assert about, so this falls
                    // through to the ordinary handling below and ends as a
                    // failure, exactly as before.
                    if (status == 304 && cached != null) {
                        CollectorLog.d("HTTP 304 for $current — body unchanged, reusing ${cached.body.length} chars")
                        HttpResponse(
                            requestedUrl = url,
                            finalUrl = current,
                            status = 200,
                            contentType = cached.contentType,
                            body = cached.body,
                            redirectChain = chain.toList(),
                            servedFromValidatorCache = true,
                            etag = raw.header("ETag") ?: cached.etag,
                            lastModified = raw.header("Last-Modified") ?: cached.lastModified,
                        )
                    } else if (isRedirect && location.isNullOrBlank()) {
                        HttpResponse(url, current, status, null, null, chain.toList())
                    } else if (isRedirect) {
                        val next = raw.request.url.resolve(location.orEmpty())?.toString()
                        if (next == null) {
                            HttpResponse(
                                url, current, status, null, null, chain.toList(),
                                redirectRejected = true,
                                redirectRejectionReason = "unresolvable redirect target",
                            )
                        } else {
                            val rejection = redirectPolicy?.rejectionReason(current, next)
                            if (rejection != null) {
                                CollectorLog.d("Redirect rejected for $current -> $next: $rejection")
                                HttpResponse(
                                    requestedUrl = url,
                                    finalUrl = current,
                                    status = status,
                                    contentType = null,
                                    body = null,
                                    redirectChain = chain.toList(),
                                    redirectRejected = true,
                                    redirectRejectionReason = rejection,
                                )
                            } else {
                                hops++
                                if (hops > maxHops) {
                                    HttpResponse(
                                        requestedUrl = url,
                                        finalUrl = current,
                                        status = status,
                                        contentType = null,
                                        body = null,
                                        redirectChain = chain.toList(),
                                        redirectRejected = true,
                                        redirectRejectionReason = "too many redirects",
                                    )
                                } else {
                                    CollectorLog.d("Redirect $current -> $next")
                                    chain.add(next)
                                    followTo = next
                                    HttpResponse(
                                        requestedUrl = url,
                                        finalUrl = current,
                                        status = status,
                                        contentType = null,
                                        body = null,
                                        redirectChain = chain.toList(),
                                    )
                                }
                            }
                        }
                    } else {
                        // BLOCK v1.0.77 (deep-review fix): the body was read with
                        // `raw.body?.string()`, i.e. fully buffered with no cap. A
                        // hostile or broken source could then allocate unbounded
                        // memory inside the app before any parser saw a byte. The
                        // declared length is checked first, and an undeclared body
                        // is peeked at MAX_RESPONSE_BYTES + 1 so an oversize body
                        // is REFUSED rather than silently truncated.
                        val bodyText = if (raw.isSuccessful) {
                            val declared = raw.body?.contentLength() ?: -1L
                            when {
                                declared > MAX_RESPONSE_BYTES -> {
                                    CollectorLog.d(
                                        "Refusing an oversized response: $declared bytes " +
                                            "(cap $MAX_RESPONSE_BYTES) for $current",
                                    )
                                    null
                                }
                                else -> {
                                    val peeked = raw.peekBody(MAX_RESPONSE_BYTES + 1)
                                    if (peeked.contentLength() > MAX_RESPONSE_BYTES) {
                                        CollectorLog.d(
                                            "Refusing an oversized response " +
                                                "(cap $MAX_RESPONSE_BYTES) for $current",
                                        )
                                        null
                                    } else {
                                        peeked.string()
                                    }
                                }
                            }
                        } else {
                            null
                        }
                        if (!raw.isSuccessful) {
                            CollectorLog.d("HTTP ${raw.code} for $current")
                        } else if (bodyText != null) {
                            // Stage G-5: remember the body and the validators the
                            // server gave for it, so the next run can ask "has this
                            // changed?" for the price of two headers. Bodies with no
                            // validators are not retained — there would be nothing
                            // to revalidate with.
                            HttpCache.put(
                                url = current,
                                body = bodyText,
                                etag = raw.header("ETag"),
                                lastModified = raw.header("Last-Modified"),
                                contentType = raw.body?.contentType()?.toString(),
                            )
                        }
                        HttpResponse(
                            requestedUrl = url,
                            finalUrl = current,
                            status = status,
                            contentType = raw.body?.contentType()?.toString(),
                            body = bodyText,
                            redirectChain = chain.toList(),
                            etag = raw.header("ETag"),
                            lastModified = raw.header("Last-Modified"),
                        )
                    }
                }
            } catch (e: IOException) {
                // v1.0.44 (diagnostic placement fix): the EPERM observed on device
                // (DEVICE_VERIFY_CLUSTER_v1.0.43_REPORT.md §8) was produced HERE, at
                // socket-open time — not at boundToNetwork construction. Production
                // never calls boundToNetwork (VpnServerRepository.kt:163 uses
                // boundToSocketFactory directly), so the [bind] diagnostic there never
                // fires on device. The network handle is already carried in e.message
                // ("Binding socket to network N failed: EPERM"); we add only the
                // exception class for attribution. The return below is unchanged.
                val causeClass = e.javaClass.simpleName
                val failedHost = runCatching { URI(current).host }.getOrNull() ?: "unknown"
                CollectorLog.d(
                    "Request failed: [exception=$causeClass] host=$failedHost ${e.message}",
                )
                return null
            }

            val next = followTo
            if (next != null) {
                current = next
                continue
            }

            if (requestDelayMs > 0) delay(requestDelayMs)
            return response
        }
    }

    /**
     * Fetch a dynamically discovered public HTTP mirror without weakening the
     * app-wide Android cleartext policy. The source identity has already been
     * restricted to an official mirror authority; redirects are checked on
     * every hop and only same-source redirects are followed.
     */
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun executeCleartextMirror(
        initialUrl: String,
        redirectPolicy: RedirectPolicy?,
    ): HttpResponse? = withContext(Dispatchers.IO) {
        val chain = mutableListOf<String>()
        var current = initialUrl
        val maxHops = redirectPolicy?.maxHops ?: RedirectPolicy.DEFAULT_MAX_HOPS
        var hops = 0
        while (true) {
            val uri = runCatching { URI(current) }.getOrNull() ?: return@withContext null
            val identity = SourceUrl.forMirror(current, SourceKind.DISCOVERED_MIRROR)
                ?: return@withContext null
            if (uri.scheme != "http" || uri.userInfo != null || uri.host.isNullOrBlank()) {
                return@withContext null
            }
            val port = if (uri.port > 0) uri.port else 80
            val socketRef = java.util.concurrent.atomic.AtomicReference<Socket?>()
            val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            // Resolve on the same Network as the socket. InetSocketAddress(host,
            // port) would invoke the process-wide resolver before the bound
            // socket connects, splitting DNS and TCP across different routes.
            val cancellation = job?.invokeOnCompletion(
                onCancelling = true,
                invokeImmediately = true,
            ) { cause ->
                if (cause is kotlinx.coroutines.CancellationException) {
                    runCatching { socketRef.get()?.close() }
                }
            }
            try {
                val addresses = client.dns.lookup(uri.host)
                var lastConnectError: IOException? = null
                for (address in addresses) {
                    val candidate = client.socketFactory.createSocket()
                    // Publish the in-flight socket before connect(): the
                    // cancellation handler must be able to close a blocking
                    // connect attempt as well as a connected socket.
                    socketRef.set(candidate)
                    try {
                        candidate.connect(InetSocketAddress(address, port), 10_000)
                        break
                    } catch (e: IOException) {
                        lastConnectError = e
                        socketRef.compareAndSet(candidate, null)
                        runCatching { candidate.close() }
                    }
                }
                val activeSocket = socketRef.get() ?: throw (lastConnectError
                    ?: IOException("DNS returned no connectable address for ${uri.host}"))
                activeSocket.soTimeout = 15_000
                activeSocket.tcpNoDelay = true
                val output = activeSocket.getOutputStream()
                val pathAndQuery = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") +
                    (uri.rawQuery?.let { "?$it" } ?: "")
                val hostHeader = if (port == 80) uri.host else "${uri.host}:$port"
                val request = buildString {
                    append("GET $pathAndQuery HTTP/1.1\r\n")
                    append("Host: $hostHeader\r\n")
                    append("User-Agent: Mozilla/5.0 (Android) VPNGateCollector\r\n")
                    append("Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8\r\n")
                    append("Accept-Encoding: gzip\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(request.toByteArray(StandardCharsets.US_ASCII))
                output.flush()

                val input = BufferedInputStream(activeSocket.getInputStream())
                val statusLine = readHttpLine(input) ?: return@withContext null
                val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
                    ?: return@withContext null
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readHttpLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase()
                        val value = line.substring(colon + 1).trim()
                        headers[key] = if (headers.containsKey(key)) "${headers[key]}, $value" else value
                    }
                }

                if (status in 300..399) {
                    val location = headers["location"]
                    if (location.isNullOrBlank() || hops >= maxHops) {
                        return@withContext HttpResponse(
                            initialUrl, current, status, headers["content-type"], null,
                            chain.toList(), redirectRejected = true,
                            redirectRejectionReason = if (location.isNullOrBlank()) "redirect without Location" else "too many redirects",
                        )
                    }
                    val next = runCatching { uri.resolve(location).toString() }.getOrNull()
                        ?: return@withContext null
                    val rejection = redirectPolicy?.rejectionReason(current, next)
                    if (rejection != null) {
                        return@withContext HttpResponse(
                            initialUrl, current, status, headers["content-type"], null,
                            chain.toList(), redirectRejected = true,
                            redirectRejectionReason = rejection,
                        )
                    }
                    val nextUri = runCatching { URI(next) }.getOrNull()
                        ?: return@withContext null
                    if (nextUri.scheme != "http" || nextUri.host != uri.host ||
                        (if (nextUri.port > 0) nextUri.port else 80) != port
                    ) {
                        return@withContext HttpResponse(
                            initialUrl, current, status, headers["content-type"], null,
                            chain.toList(), redirectRejected = true,
                            redirectRejectionReason = "cleartext mirror redirect changed authority or scheme",
                        )
                    }
                    chain.add(next)
                    current = next
                    hops++
                    continue
                }

                if (status !in 200..299) {
                    return@withContext HttpResponse(
                        initialUrl, current, status, headers["content-type"], null, chain.toList(),
                    )
                }
                val contentLength = headers["content-length"]?.toLongOrNull()
                val encodedBody = when {
                    headers["transfer-encoding"]?.contains("chunked", true) == true ->
                        readChunkedBody(input, MAX_RESPONSE_BYTES) ?: return@withContext null
                    contentLength != null && (contentLength < 0L || contentLength > MAX_RESPONSE_BYTES) ->
                        return@withContext null
                    contentLength != null ->
                        readFixedBody(
                            input,
                            contentLength,
                            MAX_RESPONSE_BYTES,
                        ) ?: return@withContext null
                    else -> readUntilEof(input, MAX_RESPONSE_BYTES) ?: return@withContext null
                }
                val bodyBytes = if (headers["content-encoding"]?.contains("gzip", true) == true) {
                    runCatching {
                        GZIPInputStream(encodedBody.inputStream()).use { it.readBounded(MAX_RESPONSE_BYTES) }
                    }.getOrNull() ?: return@withContext null
                } else encodedBody
                val body = bodyBytes.toString(StandardCharsets.UTF_8)
                return@withContext HttpResponse(
                    initialUrl, current, status, headers["content-type"], body, chain.toList(),
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                CollectorLog.d("Cleartext mirror request failed: ${e.javaClass.simpleName}: ${e.message}")
                return@withContext null
            } finally {
                cancellation?.dispose()
                runCatching { socketRef.getAndSet(null)?.close() }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun readHttpLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var previous = -1
        while (bytes.size() <= 16_384) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (previous == 13 && value == 10) {
                val raw = bytes.toByteArray()
                return String(raw, 0, (raw.size - 1).coerceAtLeast(0), StandardCharsets.UTF_8)
            }
            bytes.write(value)
            previous = value
        }
        throw IOException("HTTP header line exceeded limit")
    }

    private fun readFixedBody(input: InputStream, length: Long, cap: Long): ByteArray? {
        if (length < 0 || length > cap) return null
        val output = ByteArrayOutputStream(length.toInt())
        val buffer = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read < 0) return null
            output.write(buffer, 0, read)
            remaining -= read
        }
        return output.toByteArray()
    }

    private fun readUntilEof(input: InputStream, cap: Long): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (output.size().toLong() + read > cap) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun readChunkedBody(input: InputStream, cap: Long): ByteArray? {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHttpLine(input) ?: return null
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: return null
            if (size == 0L) {
                while (!readHttpLine(input).isNullOrEmpty()) { /* trailers */ }
                return output.toByteArray()
            }
            if (size < 0 || output.size().toLong() + size > cap) return null
            val chunk = readFixedBody(input, size, cap) ?: return null
            output.write(chunk)
            // Each chunk is followed by CRLF.
            if (input.read() != 13 || input.read() != 10) return null
        }
    }

    private fun InputStream.readBounded(cap: Long): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            if (output.size().toLong() + read > cap) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    /**
     * v1.0.69 (overnight consolidation) — B-1 fix: make a blocking OkHttp
     * exchange cancellation-cooperative.
     *
     * Previously [get] called [OkHttpClient.newCall].execute() directly inside
     * [withContext]; a blocking call on the IO dispatcher is not cooperatively
     * cancellable. When the surrounding coroutine was cancelled — e.g. the
     * 45 s [MAIN_TIMEOUT_MS] deadline in VpnServerRepository fires — the socket
     * kept reading until OkHttp's own connect(10 s) + read(15 s) budget elapsed
     * (once per redirect hop), which is why device runs were observed hanging
     * for 128 s / 139 s instead of the nominal 45 s.
     *
     * The fix registers a completion handler that cancels the underlying [Call]
     * the moment the coroutine is cancelled, so the blocked read is interrupted
     * immediately and the socket is released. Success-path behaviour, timeouts,
     * DNS and redirect handling are unchanged.
     */
    private suspend fun callWithCancel(request: Request): Response {
        val call = client.newCall(request)
        return suspendCancellableCoroutine { cont ->
            // Use OkHttp's asynchronous API: execute() blocks the coroutine
            // thread inside the continuation builder, which can starve the
            // dispatcher responsible for delivering the outer refresh timeout.
            // Cancellation always cancels the underlying call, including while
            // DNS, connect, interceptor execution, or response reading is pending.
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(response))
                    } else {
                        response.close()
                    }
                }
            })
        }
    }
}

// ─────────────────────────────────────────────────────────────────────
// R4b — collector transport routing.
//
// SERVER_SOURCE_ARCHITECTURE.md §7 Q2 requires per-request binding via
// `Network.getSocketFactory()`, never `bindProcessToNetwork()`. §7 Q3's
// "open → VPN fallback → emergency → manual" ordering is implemented only
// in its first two rungs here: open stays the default, the VPN rung is
// auto-selected when a usable tunnel exists (see
// `VpnServerRepository.productionRouting`) and falls back to open, and
// emergency/manual sources are out of scope for this phase.
//
// The decision is a pure value so it can be unit-tested without Android, a
// Looper or a live tunnel: the caller gathers the inputs into
// [CollectorRoutingInput] and `VpnServerRepository.routeLadder` orders the
// rungs from them. v1.0.52 (§1.6.44) removed the standalone routing helper
// that used to live here together with its third input, the user's manual
// preference: the ladder is now derived from measured signals only, so there
// is no preference left to fold in at this layer.
// ─────────────────────────────────────────────────────────────────────

/**
 * Which transport a collector request should be sent on.
 *
 * PHYSICAL is bound to NOT_VPN Wi-Fi/cellular; TUNNEL is the verified tunnel
 * established by this app; FOREIGN_VPN is a validated VPN owned by a different
 * application. EMERGENCY is the bundled servers.csv source and carries no
 * network.
 */
enum class CollectorPath {
    /** An explicit non-VPN network (Wi-Fi/cellular), bound per request. */
    PHYSICAL,

    /** The app's own VPN network, bound per request. */
    TUNNEL,

    /**
     * A VPN established by **another application**, bound per request.
     *
     * v1.0.87. Before this rung existed, a foreign VPN was actively bypassed:
     * [CollectorPath.PHYSICAL] is bound to a NOT_VPN network on purpose, so
     * with a third-party VPN up the collector left through the underlying
     * Wi-Fi/cellular — the very path the user had turned the other VPN on to
     * escape. The list then failed to update exactly when the user had already
     * solved the problem for us.
     *
     * It is a separate value rather than a wider PHYSICAL so the log and the
     * path memory never claim "physical" for a request that rode a tunnel.
     *
     * Merge note: the `fix/vpngate-resilient-collector-autoreconnect` branch
     * modelled the same rung as `SYSTEM_VPN`. The two were unified on this
     * value because the detection that feeds it (`currentForeignVpnNetwork`,
     * which validates the network and reads the owning UID) already existed
     * here, and because "foreign" states the actual property — the tunnel is
     * not ours — rather than merely that Android reported one.
     */
    FOREIGN_VPN,

    /** Bundled/emergency servers.csv source; no network binding. */
    EMERGENCY,
}

/**
 * The inputs the routing decision needs.
 *
 * v1.0.52 (§1.6.44): the user-facing "try the tunnel first" opt-in is **gone**.
 * Routing is fully automatic — the ladder is derived from measured signals:
 * whether this app's tunnel is usable and whether Android exposes any system
 * VPN Network to bind with. A stale stored
 * `vpn_always_prefer_vpn` value is simply never read again.
 *
 * [tunnelUsable] and [hasBoundNetwork] must both hold for the `TUNNEL` rung to
 * be *offered*:
 *
 *  1. [tunnelUsable] — `GlobalVpnTracker.isTunnelUsableForRouting()`, i.e. a
 *     tunnel that is CONNECTED *and* forwarding, not a half-up one.
 *  2. [hasBoundNetwork] — a system VPN Network is actually at hand.
 *
 * [foreignVpnAvailable] is independent: a validated VPN network that this app
 * does not own (see `GlobalVpnTracker.currentForeignVpnNetwork`). It is only
 * consulted when the app's own tunnel is not usable.
 *
 * Anything missing keeps the request on `CollectorPath.PHYSICAL` — an explicit
 * non-VPN network, never the unbound OS default.
 */
data class CollectorRoutingInput(
    val tunnelUsable: Boolean,
    val hasBoundNetwork: Boolean,
    /** v1.0.87: a validated VPN owned by another app is the default route. */
    val foreignVpnAvailable: Boolean = false,
)

