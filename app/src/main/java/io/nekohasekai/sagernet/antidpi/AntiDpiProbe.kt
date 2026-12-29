package io.nekohasekai.sagernet.antidpi

import android.annotation.SuppressLint
import android.os.SystemClock
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.USER_AGENT
import io.nekohasekai.sagernet.outbound.common.Tls
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * Lightweight DPI probe engine: tests real TLS ClientHello handshakes (with each node's real SNI)
 * and minimal HEAD / Range:0-0 requests against subscription URLs.
 */
object AntiDpiProbe {

    private const val LOOPBACK = "127.0.0.1"

    sealed class Target(val label: String) {
        class TlsNode(val host: String, val port: Int, val sni: String, label: String) : Target(label)
        class SubUrl(val url: String, label: String) : Target(label)
    }

    data class AttemptResult(
        val ok: Boolean,
        val latencyMs: Long,
    )

    private val FALLBACK_TARGETS = listOf(
        Target.TlsNode("www.youtube.com", 443, "www.youtube.com", "youtube.com"),
        Target.TlsNode("cp.cloudflare.com", 443, "cp.cloudflare.com", "cloudflare.com"),
        Target.TlsNode("discord.com", 443, "discord.com", "discord.com"),
    )

    /** Permissive trust manager used ONLY to detect TLS ServerHello completion in DPI probes (never transfers data). */
    private val probeSslFactory by lazy {
        val tm = @SuppressLint("CustomX509TrustManager") object : X509TrustManager {
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            @SuppressLint("TrustAllX509TrustManager")
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(tm), SecureRandom())
        }.socketFactory
    }

    /** Extracts diverse real TLS nodes (with SNI) and subscription URLs from the user's database. */
    fun collectTargets(maxNodes: Int = 8, maxSubs: Int = 3): List<Target> {
        val result = ArrayList<Target>()
        val seenNodes = HashSet<String>()

        runCatching {
            val profiles = SagerDatabase.groupDao.allGroups()
                .flatMap { SagerDatabase.proxyDao.getByGroup(it.id) }
            val candidates = ArrayList<Target.TlsNode>()
            for (entity in profiles) {
                val outbound = runCatching { entity.outbound }.getOrNull() ?: continue
                val host = outbound.server.trim()
                val port = outbound.serverPort
                if (host.isEmpty() || port !in 1..65535 || isLoopback(host)) continue
                val tls = extractTls(outbound) ?: continue
                if (!tls.enabled) continue
                val sni = tls.server_name.trim().ifEmpty { host }
                val key = "${host.lowercase()}:$port:${sni.lowercase()}"
                if (seenNodes.add(key)) {
                    candidates.add(Target.TlsNode(host, port, sni, sni))
                }
            }
            // Prefer nodes with explicit non-IP SNI (e.g. Reality / TLS domains), evenly sampled.
            val prioritized = candidates.sortedByDescending { it.sni != it.host && !it.sni.all { ch -> ch.isDigit() || ch == '.' } }
            result.addAll(pickSpread(prioritized, maxNodes))
        }

        runCatching {
            val subs = SagerDatabase.groupDao.allGroups()
                .map { it.url.trim() }
                .filter { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
                .distinct()
                .take(maxSubs)
            for (url in subs) {
                result.add(Target.SubUrl(url, url.substringAfter("://").substringBefore('/')))
            }
        }

        return result.ifEmpty { FALLBACK_TARGETS }
    }

    /** Selects a subset for fast Stage-1 elimination, keeping mix of TLS nodes and subscription URLs. */
    fun stage1Targets(allTargets: List<Target>, limit: Int = 6): List<Target> {
        if (allTargets.size <= limit) return allTargets
        val subs = allTargets.filterIsInstance<Target.SubUrl>().take(2)
        val nodes = pickSpread(allTargets.filterIsInstance<Target.TlsNode>(), (limit - subs.size).coerceAtLeast(1))
        return nodes + subs
    }

    fun probeTarget(target: Target, socksPort: Int?, timeoutMs: Int, cancelled: AtomicBoolean): AttemptResult {
        if (cancelled.get()) return AttemptResult(false, Long.MAX_VALUE)
        return when (target) {
            is Target.TlsNode -> probeTlsNode(target, socksPort, timeoutMs)
            is Target.SubUrl -> probeSubUrl(target, socksPort, timeoutMs)
        }
    }

    private fun probeTlsNode(target: Target.TlsNode, socksPort: Int?, timeoutMs: Int): AttemptResult {
        val started = SystemClock.elapsedRealtime()
        val proxy = if (socksPort != null && socksPort in 1024..65535) {
            Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOOPBACK, socksPort))
        } else {
            Proxy.NO_PROXY
        }
        return try {
            Socket(proxy).use { raw ->
                raw.soTimeout = timeoutMs
                // Use unresolved address when proxying so DNS resolves cleanly through the SOCKS5/TAP path.
                val addr = if (socksPort != null) {
                    InetSocketAddress.createUnresolved(target.host, target.port)
                } else {
                    InetSocketAddress(target.host, target.port)
                }
                raw.connect(addr, timeoutMs)
                (probeSslFactory.createSocket(raw, target.sni, target.port, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = timeoutMs
                    val params = SSLParameters()
                    if (!isIpLiteral(target.sni)) {
                        runCatching { params.serverNames = listOf(SNIHostName(target.sni)) }
                    }
                    ssl.sslParameters = params
                    ssl.startHandshake()
                }
            }
            AttemptResult(true, (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
        } catch (_: Exception) {
            AttemptResult(false, Long.MAX_VALUE)
        }
    }

    private fun probeSubUrl(target: Target.SubUrl, socksPort: Int?, timeoutMs: Int): AttemptResult {
        val started = SystemClock.elapsedRealtime()
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
        if (socksPort != null && socksPort in 1024..65535) {
            builder.proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOOPBACK, socksPort)))
        }
        val client = builder.build()
        return try {
            val headReq = Request.Builder()
                .url(target.url)
                .header("User-Agent", USER_AGENT)
                .head()
                .build()
            val code = client.newCall(headReq).execute().use { it.code }
            val accepted = when (code) {
                in 200..399 -> true
                405, 501 -> {
                    val rangeReq = Request.Builder()
                        .url(target.url)
                        .header("User-Agent", USER_AGENT)
                        .header("Range", "bytes=0-0")
                        .get()
                        .build()
                    client.newCall(rangeReq).execute().use { it.code in 200..399 }
                }
                else -> false
            }
            if (accepted) {
                AttemptResult(true, (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
            } else {
                AttemptResult(false, Long.MAX_VALUE)
            }
        } catch (_: Exception) {
            AttemptResult(false, Long.MAX_VALUE)
        }
    }

    private fun extractTls(outbound: Any): Tls? = runCatching {
        outbound.javaClass.getField("tls").get(outbound) as? Tls
    }.getOrNull()

    private fun <T> pickSpread(items: List<T>, count: Int): List<T> {
        if (items.size <= count) return items
        if (count <= 0) return emptyList()
        val out = ArrayList<T>(count)
        val step = items.size.toDouble() / count
        for (i in 0 until count) {
            out.add(items[(i * step).toInt().coerceAtMost(items.lastIndex)])
        }
        return out
    }

    private fun isLoopback(host: String): Boolean {
        val h = host.lowercase()
        return h == "127.0.0.1" || h == "::1" || h == "localhost"
    }

    private fun isIpLiteral(host: String): Boolean =
        host.matches(Regex("""\d{1,3}(\.\d{1,3}){3}""")) || ':' in host
}
