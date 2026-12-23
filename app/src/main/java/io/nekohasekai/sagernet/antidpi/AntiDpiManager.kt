package io.nekohasekai.sagernet.antidpi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.igareck.antidpi.AntiDpiEngine
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates the embedded Igareck Anti-DPI proxy with ThroneDPI subscriptions,
 * VPN/Proxy routing, and automatic Golden strategy selection.
 */
object AntiDpiManager {

    private const val LOOPBACK = "127.0.0.1"
    private const val BATCH_SIZE = 5
    private const val PROBE_TIMEOUT_MS = 4500L
    private const val START_WAIT_TIMEOUT_MS = 12000L
    private const val START_POLL_INTERVAL_MS = 200L
    private const val SUB_STOP_GRACE_MS = 5000L

    private val FALLBACK_TARGETS = listOf(
        "https://www.youtube.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )

    private val autoPickCancelled = AtomicBoolean(false)
    private val subscriptionLeases = AtomicInteger(0)
    private val graceHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var pendingStopRunnable: Runnable? = null

    data class StrategyScore(
        val id: String,
        val name: String,
        val passed: Int,
        val total: Int,
        val medianLatencyMs: Long,
    )

    data class AutoPickProgress(
        val batchIndex: Int,
        val totalBatches: Int,
        val testedCount: Int,
        val totalCount: Int,
        val currentBest: StrategyScore?,
    )

    fun effectivePort(): Int = DataStore.antiDpiPort.takeIf { it in 1024..65535 } ?: AntiDpiEngine.DEFAULT_PORT

    /**
     * Multi-process safe check used by both main and :bg processes: true when Anti-DPI is enabled
     * and its local SOCKS5 listener is reachable on 127.0.0.1:<port>.
     */
    fun isPortListening(port: Int = effectivePort(), timeoutMs: Int = 180): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(LOOPBACK, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /** True when Throne's generated sing-box/xray configs should detour through Anti-DPI. */
    fun isActiveForRouting(): Boolean = DataStore.antiDpiEnabled && isPortListening()

    /** True when subscription HTTP requests should route through Anti-DPI SOCKS5 directly. */
    fun shouldProxySubscription(): Boolean = DataStore.antiDpiEnabled && isPortListening()

    fun start(context: Context, strategyId: String = DataStore.antiDpiStrategy) {
        val port = effectivePort()
        val id = strategyId.ifBlank { "T1" }
        AntiDpiEngine.startProxy(context.applicationContext, id, port, DataStore.antiDpiUdp)
    }

    fun stop(context: Context) {
        cancelPendingStop()
        AntiDpiEngine.stopProxy(context.applicationContext)
    }

    /**
     * Ensures the Anti-DPI local SOCKS5 proxy is running and accepting connections before
     * Throne connects to a server or refreshes subscriptions. Safe to call from both main and :bg.
     */
    fun ensureRunningBlocking(context: Context, timeoutMs: Long = START_WAIT_TIMEOUT_MS): Boolean {
        if (!DataStore.antiDpiEnabled) return false
        cancelPendingStop()
        val port = effectivePort()
        if (isPortListening(port)) return true

        val appContext = context.applicationContext
        runCatching { start(appContext, DataStore.antiDpiStrategy) }
            .onFailure { Logs.w("AntiDPI auto-start failed: ${it.message}") }

        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isPortListening(port)) {
                Logs.i("AntiDPI ready on $LOOPBACK:$port (${DataStore.antiDpiStrategy})")
                return true
            }
            try {
                Thread.sleep(START_POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        Logs.w("AntiDPI did not become ready on $LOOPBACK:$port within ${timeoutMs}ms")
        return isPortListening(port)
    }

    /** Stops Anti-DPI after a VPN/proxy disconnect unless a subscription refresh is active. */
    fun stopIfIdle(context: Context) {
        if (!DataStore.antiDpiEnabled) return
        if (subscriptionLeases.get() > 0) return
        if (DataStore.serviceState.connected) return
        stop(context.applicationContext)
    }

    /**
     * Runs a blocking subscription fetch with Anti-DPI automatically started beforehand
     * and gracefully stopped afterwards if no server connection is active.
     */
    fun <T> withSubscriptionLease(context: Context, block: () -> T): T {
        if (!DataStore.antiDpiEnabled) return block()
        val appContext = context.applicationContext
        val leases = subscriptionLeases.incrementAndGet()
        cancelPendingStop()
        if (leases >= 1) {
            ensureRunningBlocking(appContext)
        }
        return try {
            block()
        } finally {
            if (subscriptionLeases.decrementAndGet() <= 0 && !DataStore.serviceState.connected) {
                scheduleGraceStop(appContext)
            }
        }
    }

    private fun cancelPendingStop() {
        pendingStopRunnable?.let {
            graceHandler.removeCallbacks(it)
            pendingStopRunnable = null
        }
    }

    private fun scheduleGraceStop(appContext: Context) {
        cancelPendingStop()
        val task = Runnable {
            pendingStopRunnable = null
            if (subscriptionLeases.get() <= 0 && !DataStore.serviceState.connected && DataStore.antiDpiEnabled) {
                Logs.i("AntiDPI auto-stopping after subscription refresh")
                AntiDpiEngine.stopProxy(appContext)
            }
        }
        pendingStopRunnable = task
        graceHandler.postDelayed(task, SUB_STOP_GRACE_MS)
    }

    fun cancelAutoPick() {
        autoPickCancelled.set(true)
    }

    /** Collect subscription URLs from user groups, falling back to reliable HTTPS probes when empty. */
    private fun probeTargets(): List<String> {
        val subUrls = runCatching {
            SagerDatabase.groupDao.allGroups()
                .map { it.url.trim() }
                .filter { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
                .distinct()
                .take(4)
        }.getOrDefault(emptyList())
        return subUrls.ifEmpty { FALLBACK_TARGETS }
    }

    /**
     * Scans all 45 Golden strategies (T1..T45) in parallel batches of 5 inside nfqws2/TAP,
     * scores them against the user's real subscription URLs (or fallback targets), saves the winner,
     * and restarts the Anti-DPI proxy on that strategy.
     */
    suspend fun autoPickBestGolden(
        context: Context,
        onProgress: (AutoPickProgress) -> Unit = {},
    ): Result<StrategyScore> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!AntiDpiEngine.isModulePermitted()) {
            return@withContext Result.failure(IllegalStateException("Сначала активируйте модуль Anti-DPI (Wi-Fi или USB ADB)"))
        }
        val golden = AntiDpiEngine.goldenStrategies(appContext)
        if (golden.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Каталог стратегий пуст"))
        }

        autoPickCancelled.set(false)
        val targets = probeTargets()
        val batches = golden.chunked(BATCH_SIZE)
        val wasRunning = AntiDpiEngine.isRunning()
        var best: StrategyScore? = null
        var tested = 0

        try {
            if (wasRunning) {
                AntiDpiEngine.stopProxy(appContext)
                // Give the foreground service a brief moment to release the single TAP session.
                kotlinx.coroutines.delay(900)
            }

            for ((index, batch) in batches.withIndex()) {
                if (autoPickCancelled.get()) {
                    return@withContext Result.failure(IllegalStateException("Автоподбор отменён"))
                }
                val ids = batch.map { it.number }.toIntArray()
                val info = try {
                    AntiDpiEngine.startProbeBatch(ids)
                } catch (e: Exception) {
                    Logs.w("AntiDPI probe batch ${index + 1} failed: ${e.message}")
                    continue
                }
                val portsJson = info.optJSONObject("youtube_ports")
                if (portsJson == null) {
                    runCatching { AntiDpiEngine.stopProbeBatch() }
                    continue
                }

                val scores = coroutineScope {
                    batch.map { strategy ->
                        async {
                            val probePort = portsJson.optInt(strategy.id, -1)
                            if (probePort !in 1024..65535) {
                                StrategyScore(strategy.id, strategy.name, 0, targets.size, Long.MAX_VALUE)
                            } else {
                                measureStrategy(strategy.id, strategy.name, probePort, targets)
                            }
                        }
                    }.awaitAll()
                }
                runCatching { AntiDpiEngine.stopProbeBatch() }

                for (score in scores) {
                    if (isBetter(score, best)) best = score
                }
                tested += batch.size
                onProgress(AutoPickProgress(index + 1, batches.size, tested, golden.size, best))
            }

            val winner = best ?: return@withContext Result.failure(IllegalStateException("Не удалось проверить ни одной стратегии"))
            DataStore.antiDpiStrategy = winner.id
            if (DataStore.antiDpiEnabled && winner.passed > 0) {
                start(appContext, winner.id)
            } else if (wasRunning) {
                start(appContext, DataStore.antiDpiStrategy)
            }
            Result.success(winner)
        } catch (e: Exception) {
            runCatching { AntiDpiEngine.stopProbeBatch() }
            if (wasRunning && DataStore.antiDpiEnabled) {
                runCatching { start(appContext, DataStore.antiDpiStrategy) }
            }
            Result.failure(e)
        }
    }

    private fun measureStrategy(id: String, name: String, port: Int, targets: List<String>): StrategyScore {
        val client = OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(LOOPBACK, port)))
            .connectTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()

        var passed = 0
        val latencies = ArrayList<Long>(targets.size)
        for (url in targets) {
            if (autoPickCancelled.get()) break
            val started = SystemClock.elapsedRealtime()
            val ok = runCatching {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "ThroneDPI-Probe/1.0")
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    // Any HTTP response code means TLS handshake + DPI bypass succeeded.
                    response.code in 100..599
                }
            }.getOrDefault(false)
            if (ok) {
                passed++
                latencies.add((SystemClock.elapsedRealtime() - started).coerceAtLeast(1L))
            }
        }
        val median = if (latencies.isEmpty()) {
            Long.MAX_VALUE
        } else {
            latencies.sorted()[latencies.size / 2]
        }
        return StrategyScore(id, name, passed, targets.size, median)
    }

    private fun isBetter(candidate: StrategyScore, current: StrategyScore?): Boolean {
        if (current == null) return true
        if (candidate.passed != current.passed) return candidate.passed > current.passed
        return candidate.medianLatencyMs < current.medianLatencyMs
    }
}
