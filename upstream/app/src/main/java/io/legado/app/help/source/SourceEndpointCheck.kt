package io.legado.app.help.source

import android.net.Network
import io.legado.app.data.entities.BookSource
import io.legado.app.model.aggregation.ExploreLiteralRules
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal enum class EndpointResult { REACHABLE, MISSING, UNKNOWN }

/** Resolve only plain same-site public GETs. No JavaScript, user text, POST or login rules. */
internal data class SourceCheckPlan(val urls: List<HttpUrl>, val canDisable: Boolean) {
    companion object {
        private val privateSuffixes = setOf("local", "localhost", "lan", "internal", "invalid", "home", "onion", "test")
        private val parameters = setOf("q", "s", "wd", "w", "key", "kw", "keyword", "keywords",
            "searchkey", "searchword", "search", "word", "page", "p", "pageindex", "type", "cat", "id", "class")
        private val sensitive = Regex("login|logout|password|token|cookie|oauth|sign[-_]?in|account|delete|remove|subscribe|payment|充值|登录|登入|注销|退订", RegexOption.IGNORE_CASE)

        // Check every usable link or withhold the verdict. A missing first category is
        // insufficient. Large menus must not turn one source into a background crawl.
        private fun menuLinks(menu: String): List<String> {
            if (menu.length > 16_384 || ExploreLiteralRules.dynamic(menu)) return emptyList()
            return try {
                ExploreLiteralRules.parse(menu).asSequence()
                    .mapNotNull { item -> item.url?.trim()?.takeIf { it.isNotEmpty() } }
                    .distinct().take(4).toList().takeIf { it.size <= 3 }.orEmpty()
            } catch (_: Exception) { emptyList() }
        }

        fun from(source: BookSource): SourceCheckPlan? {
            val entry = source.bookSourceUrl.toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build() ?: return null
            if (entry.username.isNotEmpty() || entry.password.isNotEmpty() || entry.query != null ||
                entry.port != (if (entry.isHttps) 443 else 80) || entry.toString().length > 2048 ||
                entry.host.trimEnd('.').substringAfterLast('.') in privateSuffixes ||
                '.' !in entry.host || entry.host.last().isDigit() ||
                entry.pathSegments.any(sensitive::containsMatchIn) || !source.ruleContent?.payAction.isNullOrBlank()) return null
            fun publicLink(rule: String?): HttpUrl? {
                if (rule.isNullOrBlank() || rule.length > 2048) return null
                val text = rule.trim().replace("{{key}}", "book").replace("{{page}}", "1")
                if (text.any { it in "{},<>\\\n\r" } || text.contains("@js:", true)) return null
                val url = entry.resolve(text)?.newBuilder()?.fragment(null)?.build() ?: return null
                return url.takeIf {
                    it.host == entry.host && it.scheme == entry.scheme && it.port == entry.port &&
                        it.username.isEmpty() && it.password.isEmpty() &&
                        it.pathSegments.none(sensitive::containsMatchIn) &&
                        it.queryParameterNames.all { key -> key.lowercase() in parameters } &&
                        !sensitive.containsMatchIn(it.query.orEmpty())
                }
            }
            val endpoints = linkedSetOf<HttpUrl>()
            var complete = true
            fun include(url: HttpUrl?) {
                if (url == null) complete = false else endpoints.add(url)
            }
            if (!source.searchUrl.isNullOrBlank()) include(publicLink(source.searchUrl))
            if (source.enabledExplore && !source.exploreUrl.isNullOrBlank()) {
                val links = menuLinks(source.exploreUrl.orEmpty())
                if (links.isEmpty()) complete = false
                for (link in links) include(publicLink(link))
            }
            // A synthetic ID or a missing site root alone never proves that a rule is dead.
            endpoints.add(entry)
            val independent = endpoints.any { it.encodedPath != entry.encodedPath }
            return if (complete && independent) SourceCheckPlan(endpoints.toList(), true)
                else SourceCheckPlan(listOf(entry), false)
        }
    }
}

internal fun interface EndpointCheck {
    suspend fun check(url: HttpUrl): EndpointResult
}

/** A separate transport, with no reader credentials, cookies, response cache or redirect handling. */
internal class SourceEndpointCheck internal constructor(private val client: OkHttpClient) : EndpointCheck, Closeable {
    companion object {
        fun onNetwork(network: Network): SourceEndpointCheck {
            val dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = network.getAllByName(hostname).toList()
                    if (addresses.isEmpty() || !addresses.all(::publicAddress)) throw UnknownHostException()
                    return addresses
                }
            }
            return SourceEndpointCheck(builder().socketFactory(network.socketFactory).dns(dns).build())
        }

        internal fun builder() = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(6, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS)

        internal fun publicAddress(ip: InetAddress): Boolean {
            if (ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress ||
                ip.isSiteLocalAddress || ip.isMulticastAddress) return false
            val bytes = ip.address
            val a = bytes[0].toInt() and 255
            val b = bytes[1].toInt() and 255
            // IPv6 global unicast only. Reject carrier NAT, reserved and local IPv4 ranges.
            if (bytes.size == 16) return a in 0x20..0x3f
            return a in 1..223 && !(a == 100 && b in 64..127) &&
                !(a == 198 && b in 18..19) && !(a == 192 && b == 0)
        }
    }

    override suspend fun check(url: HttpUrl): EndpointResult = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(Request.Builder().url(url).header("Accept-Encoding", "identity").get().build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resume(EndpointResult.UNKNOWN)
            override fun onResponse(call: Call, response: Response) {
                val result = try {
                    response.use {
                        when {
                            it.isSuccessful -> EndpointResult.REACHABLE
                            !BookSourceAutoRemoval.originalMissing(it, url) -> EndpointResult.UNKNOWN
                            !it.header("Content-Encoding").orEmpty().let { value -> value.isBlank() || value == "identity" } ->
                                EndpointResult.UNKNOWN
                            BookSourceAutoRemoval.accessRestricted(it.peekBody(4096).string()) -> EndpointResult.UNKNOWN
                            else -> EndpointResult.MISSING
                        }
                    }
                } catch (_: Exception) { EndpointResult.UNKNOWN }
                continuation.resume(result)
            }
        })
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}
