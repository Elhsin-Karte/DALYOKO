package com.example.dalyoko.harness

import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer

/**
 * Fetches a public HTTP(S) URL and returns bounded readable text.
 *
 * Redirects are followed manually and only when they stay on the same host and port
 * (an HTTP -> HTTPS upgrade on the default ports is allowed). Cross-host redirects,
 * port changes, HTTPS -> HTTP downgrades, embedded credentials and redirects to
 * non-HTTP(S) schemes are rejected. Loopback, private, link-local, carrier-grade NAT
 * and other non-public addresses are rejected both for hostnames and for IP-literal
 * URLs (OkHttp does not invoke [Dns] for IP literals, so every URL is also checked by
 * [ensurePublicAddress] before a request is made).
 *
 * [enforcePublicAddresses] defaults to true; only tests pointing at a local
 * MockWebServer pass false to exercise redirect handling.
 */
class WebFetchTool(
    private val client: OkHttpClient = defaultClient(),
    private val enforcePublicAddresses: Boolean = true,
) : Tool {
    override val spec = ToolSpec(
        name = "web_fetch",
        description = "Fetch an HTTP or HTTPS URL and return its readable text content. " +
            "Redirects are only followed within the same host and port.",
        parametersJson = """
            {
              "type": "object",
              "properties": {
                "url": {
                  "type": "string",
                  "description": "Absolute HTTP or HTTPS URL"
                }
              },
              "required": ["url"],
              "additionalProperties": false
            }
        """.trimIndent(),
        risk = ToolRisk.NETWORK,
    )

    private val redirectSafeClient: OkHttpClient by lazy {
        val builder = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
        if (enforcePublicAddresses) {
            builder.dns(safeWebFetchDns(client.dns))
        }
        builder.build()
    }

    override suspend fun execute(argumentsJson: String): String = withContext(Dispatchers.IO) {
        val originalUrl = parseUrl(argumentsJson)
        var currentUrl = originalUrl
        var redirectCount = 0
        var result: String? = null

        while (result == null) {
            if (enforcePublicAddresses) {
                // OkHttp skips Dns for IP-literal hosts such as 127.0.0.1; check every
                // URL (including redirect targets) before opening a connection.
                ensurePublicAddress(currentUrl)
            }
            val request = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            val response = redirectSafeClient.newCall(request).execute()
            try {
                val code = response.code
                if (isRedirectStatus(code)) {
                    val location = response.header("Location")
                    if (location.isNullOrBlank()) {
                        throw IOException("HTTP $code redirect without a Location header while fetching $currentUrl")
                    }
                    if (redirectCount >= MAX_REDIRECTS) {
                        throw IOException("Too many redirects (limit $MAX_REDIRECTS) while fetching $originalUrl")
                    }
                    currentUrl = allowedRedirectTarget(currentUrl, location)
                    redirectCount++
                } else {
                    if (!response.isSuccessful) {
                        throw IOException("HTTP $code while fetching $currentUrl")
                    }
                    val body = response.body ?: throw IOException("Empty response body")
                    val contentType = response.header("Content-Type").orEmpty()
                    val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    val (text, truncated) = readLimitedText(body.source(), charset)
                    val readable = if (contentType.contains("html", ignoreCase = true)) {
                        stripHtml(text)
                    } else {
                        text
                    }
                    result = buildString {
                        append("URL: ")
                        append(currentUrl)
                        append('\n')
                        if (currentUrl.toString() != originalUrl.toString()) {
                            append("Requested-URL: ")
                            append(originalUrl)
                            append('\n')
                            append("Redirects: ")
                            append(redirectCount)
                            append('\n')
                        }
                        append("Content-Type: ")
                        append(contentType.ifBlank { "unknown" })
                        append('\n')
                        append("Truncated: ")
                        append(truncated)
                        append("\n\n")
                        append(readable.take(MAX_TEXT_CHARS))
                    }
                }
            } finally {
                response.close()
            }
        }
        result ?: throw IOException("Fetch failed without a response")
    }

    /**
     * Resolve the target host and reject non-public addresses. This covers IP literals
     * (which OkHttp's Dns callback never sees) as well as hostnames; the default
     * client's Dns repeats the check for the address actually connected to.
     */
    private fun ensurePublicAddress(url: HttpUrl) {
        val host = url.host
        if (host.isBlank()) throw UnknownHostException("Empty host")
        val addresses = Dns.SYSTEM.lookup(host)
        if (addresses.isEmpty() || addresses.any { it.isBlockedAddress() }) {
            throw UnknownHostException("Blocked private or local address: $host")
        }
    }

    private fun parseUrl(argumentsJson: String): HttpUrl {
        val rawUrl = ToolArguments.parseObject(argumentsJson).string("url")?.trim().orEmpty()
        if (rawUrl.isBlank()) {
            throw IllegalArgumentException("web_fetch requires a non-empty url")
        }
        val url = rawUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid URL: $rawUrl")
        if (url.scheme != "http" && url.scheme != "https") {
            throw IllegalArgumentException("Only HTTP and HTTPS URLs are allowed")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IllegalArgumentException("URL 不能包含内嵌账号或密码（userinfo）")
        }
        return url
    }

    /**
     * Resolve a Location header and enforce the redirect policy. Returns the target URL
     * or throws before any request is made to it.
     */
    private fun allowedRedirectTarget(from: HttpUrl, location: String): HttpUrl {
        val target = from.resolve(location)
            ?: throw IOException("Invalid redirect location from $from: $location")
        if (target.scheme != "http" && target.scheme != "https") {
            throw IOException("Blocked redirect to non-HTTP(S) URL: $target")
        }
        if (target.username.isNotEmpty() || target.password.isNotEmpty()) {
            throw IOException("Blocked redirect with embedded credentials: $target")
        }
        if (!from.host.equals(target.host, ignoreCase = true)) {
            throw IOException("Blocked cross-host redirect: ${from.host} -> ${target.host}")
        }
        if (from.scheme == "https" && target.scheme == "http") {
            throw IOException("Blocked HTTPS-to-HTTP redirect: $from -> $target")
        }
        val samePort = from.port == target.port
        val allowedHttpsUpgrade = from.scheme == "http" &&
            target.scheme == "https" &&
            from.port == 80 &&
            target.port == 443
        if (!samePort && !allowedHttpsUpgrade) {
            throw IOException(
                "Blocked redirect to a different port: ${from.host}:${from.port} -> ${target.host}:${target.port}",
            )
        }
        return target
    }

    private fun isRedirectStatus(code: Int): Boolean = when (code) {
        301, 302, 303, 307, 308 -> true
        else -> false
    }

    private fun readLimitedText(source: okio.BufferedSource, charset: Charset): Pair<String, Boolean> {
        val buffer = Buffer()
        val cap = MAX_BYTES.toLong() + 1L
        while (buffer.size < cap) {
            val read = source.read(buffer, minOf(8 * 1024L, cap - buffer.size))
            if (read == -1L) break
        }
        val truncated = buffer.size > MAX_BYTES
        val all = buffer.readByteArray()
        val bytes = if (truncated) all.copyOf(MAX_BYTES) else all
        val decoded = if (charset.name().equals("UTF-8", ignoreCase = true)) {
            decodeUtf8PreviewSafe(bytes, truncated)
        } else {
            String(bytes, charset)
        }
        return decoded to truncated
    }

    private fun stripHtml(html: String): String {
        val withoutScripts = SCRIPT_STYLE_REGEX.replace(html, " ")
        val withoutTags = TAG_REGEX.replace(withoutScripts, " ")
        return HTML_ENTITY_REGEX.replace(withoutTags) { m ->
            when (val token = m.value) {
                "&nbsp;" -> " "
                "&amp;" -> "&"
                "&lt;" -> "<"
                "&gt;" -> ">"
                "&quot;" -> "\""
                "&#39;" -> "'"
                else -> {
                    val body = token.substring(2, token.length - 1)
                    val code = if (body.startsWith("x") || body.startsWith("X")) body.substring(1).toIntOrNull(16) else body.toIntOrNull()
                    if (code != null && code in 1..0x10FFFF && code !in 0xD800..0xDFFF) {
                        runCatching { String(Character.toChars(code)) }.getOrDefault(token)
                    } else token
                }
            }
        }.replace(WHITESPACE_REGEX, " ").trim()
    }

    companion object {
        const val USER_AGENT = "DALYOKO/8.6.2"
        val NUMERIC_ENTITY_REGEX = Regex("&#(x[0-9a-fA-F]+|X[0-9a-fA-F]+|[0-9]+);")
        private val HTML_ENTITY_REGEX = Regex("&(?:nbsp|amp|lt|gt|quot|#39|#[0-9]+|#x[0-9a-fA-F]+|#X[0-9a-fA-F]+);")
        const val MAX_BYTES = 512 * 1024
        const val MAX_TEXT_CHARS = 12_000
        const val MAX_REDIRECTS = 5

        val SCRIPT_STYLE_REGEX = Regex("(?is)<(script|style)[^>]*>.*?</\\1>")
        val TAG_REGEX = Regex("(?s)<[^>]+>")
        val WHITESPACE_REGEX = Regex("\\s+")

        fun safeWebFetchDns(delegate: Dns): Dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val addresses = delegate.lookup(hostname)
                if (addresses.isEmpty() || addresses.any { it.isBlockedAddress() }) {
                    throw UnknownHostException("Blocked private or local address: $hostname")
                }
                return addresses
            }
        }

        internal fun safeWebFetchDnsForTest(delegate: Dns): Dns = safeWebFetchDns(delegate)

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = Dns.SYSTEM.lookup(hostname)
                    if (addresses.isEmpty() || addresses.any { it.isBlockedAddress() }) {
                        throw UnknownHostException("Blocked private or local address: $hostname")
                    }
                    return addresses
                }
            })
            .build()
    }
}

/**
 * True for loopback, private, link-local, carrier-grade NAT, documentation,
 * multicast, reserved and IPv6 unique-local/mapped-IPv4 addresses.
 */
private fun InetAddress.isBlockedAddress(): Boolean {
    if (isAnyLocalAddress ||
        isLoopbackAddress ||
        isLinkLocalAddress ||
        isSiteLocalAddress ||
        isMulticastAddress
    ) {
        return true
    }
    val bytes = address
    return when (bytes.size) {
        4 -> isBlockedIpv4(bytes, 0)
        16 -> {
            val first = bytes[0].toInt() and 0xFF
            when {
                // IPv6 unique local addresses (fc00::/7).
                (first and 0xFE) == 0xFC -> true
                // IPv4-mapped IPv6 addresses (::ffff:a.b.c.d).
                isIpv4Mapped(bytes) -> isBlockedIpv4(bytes, 12)
                else -> false
            }
        }
        else -> false
    }
}

private fun isIpv4Mapped(bytes: ByteArray): Boolean {
    if (bytes.size != 16) return false
    for (index in 0 until 10) {
        if (bytes[index] != 0.toByte()) return false
    }
    return (bytes[10].toInt() and 0xFF) == 0xFF &&
        (bytes[11].toInt() and 0xFF) == 0xFF
}

private fun isBlockedIpv4(bytes: ByteArray, offset: Int): Boolean {
    val first = bytes[offset].toInt() and 0xFF
    val second = bytes[offset + 1].toInt() and 0xFF
    val third = bytes[offset + 2].toInt() and 0xFF
    return first == 0 ||
        first == 10 ||
        first == 127 ||
        (first == 100 && second in 64..127) ||
        (first == 169 && second == 254) ||
        (first == 172 && second in 16..31) ||
        (first == 192 && second == 0 && (third == 0 || third == 2)) ||
        (first == 192 && second == 168) ||
        (first == 198 && second in 18..19) ||
        (first == 198 && second == 51 && third == 100) ||
        (first == 203 && second == 0 && third == 113) ||
        first >= 240
}
