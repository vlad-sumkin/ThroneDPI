package io.nekohasekai.sagernet.antidpi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.igareck.antidpi.AntiDpiEngine
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Coordinates the embedded Anti-DPI proxy, per-network strategies, 2-stage tournament, and failover. */
object AntiDpiManager {

    const val NET_WIFI = "wifi"
    const val NET_MOBILE = "mobile"
    const val NET_OTHER = "other"

    private const val LOOPBACK = "127.0.0.1"
    private const val BATCH_SIZE = 5
    private const val STAGE1_TIMEOUT_MS = 2600
    private const val STAGE2_TIMEOUT_MS = 3800
    private const val STAGE2_CANDIDATES = 6
    private const val STAGE2_ROUNDS = 2
    private const val TOP_SAVED = 5
    private const val START_WAIT_TIMEOUT_MS = 12000L
    private const val STOP_WAIT_TIMEOUT_MS = 4500L
    private const val POLL_INTERVAL_MS = 200L
    private const val SUB_STOP_GRACE_MS = 5000L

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
        val jitterMs: Long = 0L,
    ) {
        val passRate: Double get() = if (total <= 0) 0.0 else passed.toDouble() / total
    }

    data class Progress(
        val stage: Int,
        val batchIndex: Int,
        val totalBatches: Int,
        val testedCount: Int,
        val totalCount: Int,
        val currentBest: StrategyScore?,
    )

    data class TournamentResult(
        val baseline: StrategyScore,
        val ranked: List<StrategyScore>,
        val winner: StrategyScore,
        val networkKey: String,
        val targetCount: Int,
        val testedAtMs: Long,
    )

    data class QuickCheckResult(
        val baseline: StrategyScore,
        val strategy: StrategyScore,
        val networkKey: String,
    )

    fun effectivePort(): Int = DataStore.antiDpiPort.takeIf { it in 1024..65535 } ?: AntiDpiEngine.DEFAULT_PORT

    fun effectiveQuic(): String = DataStore.antiDpiQuicProfile.takeIf { it.matches(Regex("Q[1-5]")) } ?: "Q1"

    fun detectNetworkKey(context: Context): String {
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return NET_OTHER
            val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return NET_OTHER) ?: return NET_OTHER
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NET_WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NET_MOBILE
                else -> NET_OTHER
            }
        }.getOrDefault(NET_OTHER)
    }

    fun currentStrategy(context: Context): String {
        val net = detectNetworkKey(context)
        val perNet = when (net) {
            NET_WIFI -> DataStore.antiDpiStrategyWifi
            NET_MOBILE -> DataStore.antiDpiStrategyMobile
            else -> ""
        }
        return perNet.ifBlank { DataStore.antiDpiStrategy }.ifBlank { "T1" }
    }

    fun saveStrategyForCurrentNetwork(context: Context, strategyId: String) {
        val id = strategyId.ifBlank { "T1" }
        DataStore.antiDpiStrategy = id
        when (detectNetworkKey(context)) {
            NET_WIFI -> DataStore.antiDpiStrategyWifi = id
            NET_MOBILE -> DataStore.antiDpiStrategyMobile = id
        }
    }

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

    fun isActiveForRouting(): Boolean = DataStore.antiDpiEnabled && isPortListening()

    fun shouldProxySubscription(): Boolean = DataStore.antiDpiEnabled && isPortListening()

    fun start(context: Context, strategyId: String = currentStrategy(context)) {
        val port = effectivePort()
        val id = strategyId.ifBlank { "T1" }
        AntiDpiEngine.startProxy(context.applicationContext, id, port, DataStore.antiDpiUdp, effectiveQuic())
    }

    fun stop(context: Context) {
        cancelPendingStop()
        AntiDpiEngine.stopProxy(context.applicationContext)
    }

    fun ensureRunningBlocking(
        context: Context,
        strategyId: String = currentStrategy(context),
        timeoutMs: Long = START_WAIT_TIMEOUT_MS,
    ): Boolean {
        if (!DataStore.antiDpiEnabled) return false
        cancelPendingStop()
        val port = effectivePort()
        if (isPortListening(port)) return true
        val appContext = context.applicationContext
        runCatching { start(appContext, strategyId) }
            .onFailure { Logs.w("AntiDPI auto-start failed: ${it.message}") }
        return waitForPort(port, wantOpen = true, timeoutMs = timeoutMs)
    }

    fun stopIfIdle(context: Context) {
        if (!DataStore.antiDpiEnabled || subscriptionLeases.get() > 0 || DataStore.serviceState.connected) return
        stop(context.applicationContext)
    }

    /**
     * Runs a blocking subscription fetch with Anti-DPI started beforehand.
     * On network/TLS failure (never panel HTTP 401/403), retries up to 2 fallback strategies from the last Top-5.
     */
    fun <T> withSubscriptionLease(
        context: Context,
        isRetryableError: (T) -> Boolean = { false },
        block: () -> T,
    ): T {
        if (!DataStore.antiDpiEnabled) return block()
        val appContext = context.applicationContext
        subscriptionLeases.incrementAndGet()
        cancelPendingStop()
        val initial = currentStrategy(appContext)
        ensureRunningBlocking(appContext, initial)
        return try {
            var result = block()
            if (isRetryableError(result) && !DataStore.serviceState.connected) {
                val fallbacks = loadTopStrategies().map { it.id }.filter { it != initial }.take(2)
                for (candidate in fallbacks) {
                    Logs.i("AntiDPI failover: trying $candidate for subscription fetch")
                    stopAndWaitBlocking(appContext)
                    if (!ensureRunningBlocking(appContext, candidate)) continue
                    val retry = block()
                    result = retry
                    if (!isRetryableError(retry)) {
                        saveStrategyForCurrentNetwork(appContext, candidate)
                        Logs.i("AntiDPI failover succeeded with $candidate")
                        break
                    }
                }
            }
            result
        } finally {
            if (subscriptionLeases.decrementAndGet() <= 0 && !DataStore.serviceState.connected) {
                scheduleGraceStop(appContext)
            }
        }
    }

    fun cancelAutoPick() {
        autoPickCancelled.set(true)
    }

    fun loadTopStrategies(): List<StrategyScore> {
        val raw = DataStore.antiDpiTopStrategies
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                StrategyScore(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    passed = o.optInt("passed"),
                    total = o.optInt("total"),
                    medianLatencyMs = o.optLong("median", Long.MAX_VALUE),
                    jitterMs = o.optLong("jitter", 0L),
                ).takeIf { it.id.isNotBlank() }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveTopStrategies(list: List<StrategyScore>, networkKey: String, nowMs: Long) {
        val arr = JSONArray()
        for (s in list.take(TOP_SAVED)) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("passed", s.passed)
                    .put("total", s.total)
                    .put("median", s.medianLatencyMs)
                    .put("jitter", s.jitterMs)
            )
        }
        DataStore.antiDpiTopStrategies = arr.toString()
        DataStore.antiDpiLastProbeAt = nowMs
        DataStore.antiDpiLastProbeNetwork = networkKey
    }

    /** Quick ~2-4s check comparing the active strategy against direct baseline. */
    suspend fun checkCurrentStrategy(context: Context): Result<QuickCheckResult> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!AntiDpiEngine.hasActiveWorker()) {
            return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_need_activation)))
        }
        val activeId = currentStrategy(appContext)
        val targets = AntiDpiProbe.collectTargets(maxNodes = 6, maxSubs = 2)
        val cancelled = AtomicBoolean(false)
        val baseline = measureTargets("DIRECT", "Direct", null, targets, STAGE2_TIMEOUT_MS, 1, cancelled)
        val wasRunning = isPortListening()
        if (!wasRunning) {
            ensureRunningBlocking(appContext, activeId)
        }
        val port = effectivePort()
        val info = AntiDpiEngine.findStrategy(appContext, activeId)
        val strategyScore = measureTargets(
            activeId, info?.name ?: activeId, port, targets, STAGE2_TIMEOUT_MS, 1, cancelled
        )
        if (!wasRunning && !DataStore.serviceState.connected) {
            stop(appContext)
        }
        Result.success(QuickCheckResult(baseline, strategyScore, detectNetworkKey(appContext)))
    }

    /** Two-stage tournament over all 45 strategies (T1..T45). */
    suspend fun runTournament(
        context: Context,
        onProgress: (Progress) -> Unit = {},
    ): Result<TournamentResult> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!AntiDpiEngine.hasActiveWorker()) {
            return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_need_activation)))
        }
        val allStrategies = AntiDpiEngine.goldenStrategies(appContext)
        if (allStrategies.isEmpty()) {
            return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_empty_catalogue)))
        }

        autoPickCancelled.set(false)
        val networkKey = detectNetworkKey(appContext)
        val fullTargets = AntiDpiProbe.collectTargets(maxNodes = 8, maxSubs = 3)
        val stage1Targets = AntiDpiProbe.stage1Targets(fullTargets, limit = 6)
        val wasRunning = AntiDpiEngine.isRunning() || isPortListening()
        val previousId = currentStrategy(appContext)

        try {
            if (wasRunning) stopAndWaitBlocking(appContext)

            // Baseline without Anti-DPI for honest comparison.
            val baseline = measureTargets("DIRECT", "Direct", null, fullTargets, STAGE1_TIMEOUT_MS, 1, autoPickCancelled)

            // Stage 1: fast sweep of all 45 strategies in batches of 5.
            val stage1Scores = ArrayList<StrategyScore>(allStrategies.size)
            val stage1Batches = allStrategies.chunked(BATCH_SIZE)
            var bestSoFar: StrategyScore? = null
            var tested = 0
            for ((idx, batch) in stage1Batches.withIndex()) {
                if (autoPickCancelled.get()) {
                    return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_cancelled)))
                }
                val scores = runProbeBatch(batch, stage1Targets, STAGE1_TIMEOUT_MS, attempts = 1)
                stage1Scores.addAll(scores)
                for (s in scores) if (compareScores(s, bestSoFar) < 0) bestSoFar = s
                tested += batch.size
                onProgress(Progress(1, idx + 1, stage1Batches.size, tested, allStrategies.size, bestSoFar))
            }

            if (stage1Scores.isEmpty()) {
                return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_no_results)))
            }

            // Stage 2: re-test top 6 finalists (+ previous strategy) twice on full targets for stability.
            val sorted1 = stage1Scores.sortedWith { a, b -> compareScores(a, b) }
            val finalistIds = LinkedHashSet<String>()
            sorted1.take(STAGE2_CANDIDATES).forEach { finalistIds.add(it.id) }
            finalistIds.add(previousId)
            val finalists = allStrategies.filter { it.id in finalistIds }

            val stage2Scores = ArrayList<StrategyScore>(finalists.size)
            val stage2Batches = finalists.chunked(BATCH_SIZE)
            var bestFinal: StrategyScore? = null
            var tested2 = 0
            for ((idx, batch) in stage2Batches.withIndex()) {
                if (autoPickCancelled.get()) {
                    return@withContext Result.failure(IllegalStateException(appContext.getString(R.string.antidpi_err_cancelled)))
                }
                val scores = runProbeBatch(batch, fullTargets, STAGE2_TIMEOUT_MS, attempts = STAGE2_ROUNDS)
                stage2Scores.addAll(scores)
                for (s in scores) if (compareScores(s, bestFinal) < 0) bestFinal = s
                tested2 += batch.size
                onProgress(Progress(2, idx + 1, stage2Batches.size, tested2, finalists.size, bestFinal))
            }

            val ranked = stage2Scores.ifEmpty { sorted1 }.sortedWith { a, b -> compareScores(a, b) }
            val winner = ranked.first()
            val nowMs = System.currentTimeMillis()
            saveStrategyForCurrentNetwork(appContext, winner.id)
            saveTopStrategies(ranked, networkKey, nowMs)

            if (DataStore.antiDpiEnabled && (wasRunning || DataStore.serviceState.connected)) {
                start(appContext, winner.id)
            }
            Result.success(TournamentResult(baseline, ranked.take(TOP_SAVED), winner, networkKey, fullTargets.size, nowMs))
        } catch (e: Exception) {
            runCatching { AntiDpiEngine.stopProbeBatch() }
            if (wasRunning && DataStore.antiDpiEnabled) {
                runCatching { start(appContext, previousId) }
            }
            Result.failure(e)
        }
    }

    private suspend fun runProbeBatch(
        batch: List<AntiDpiEngine.StrategyInfo>,
        targets: List<AntiDpiProbe.Target>,
        timeoutMs: Int,
        attempts: Int,
    ): List<StrategyScore> {
        val ids = batch.map { it.number }.toIntArray()
        val info = try {
            AntiDpiEngine.startProbeBatch(ids)
        } catch (e: Exception) {
            Logs.w("AntiDPI probe batch failed: ${e.message}")
            return emptyList()
        }
        val portsJson = info.optJSONObject("youtube_ports")
        if (portsJson == null) {
            runCatching { AntiDpiEngine.stopProbeBatch() }
            return emptyList()
        }
        return try {
            coroutineScope {
                batch.map { strategy ->
                    async {
                        val probePort = portsJson.optInt(strategy.id, -1)
                        if (probePort !in 1024..65535) {
                            StrategyScore(strategy.id, strategy.name, 0, targets.size * attempts, Long.MAX_VALUE, Long.MAX_VALUE)
                        } else {
                            measureTargets(strategy.id, strategy.name, probePort, targets, timeoutMs, attempts, autoPickCancelled)
                        }
                    }
                }.awaitAll()
            }
        } finally {
            runCatching { AntiDpiEngine.stopProbeBatch() }
        }
    }

    private fun measureTargets(
        id: String,
        name: String,
        socksPort: Int?,
        targets: List<AntiDpiProbe.Target>,
        timeoutMs: Int,
        attempts: Int,
        cancelled: AtomicBoolean,
    ): StrategyScore {
        var passed = 0
        val total = targets.size * attempts
        val latencies = ArrayList<Long>(total)
        repeat(attempts) {
            for (target in targets) {
                if (cancelled.get()) break
                val r = AntiDpiProbe.probeTarget(target, socksPort, timeoutMs, cancelled)
                if (r.ok) {
                    passed++
                    latencies.add(r.latencyMs)
                }
            }
        }
        val median = if (latencies.isEmpty()) Long.MAX_VALUE else percentile(latencies.sorted(), 50)
        val jitter = if (latencies.size < 2) 0L else {
            val sorted = latencies.sorted()
            percentile(sorted, 90) - percentile(sorted, 10)
        }
        return StrategyScore(id, name, passed, total, median, jitter)
    }

    private fun percentile(sorted: List<Long>, p: Int): Long {
        if (sorted.isEmpty()) return Long.MAX_VALUE
        val idx = ((sorted.size - 1) * p / 100.0).toInt().coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    /** Negative if [a] is better than [b]. Prioritizes passRate, then p50 latency, then jitter. */
    private fun compareScores(a: StrategyScore, b: StrategyScore?): Int {
        if (b == null) return -1
        val rateCmp = b.passRate.compareTo(a.passRate)
        if (rateCmp != 0) return rateCmp
        val latCmp = a.medianLatencyMs.compareTo(b.medianLatencyMs)
        if (latCmp != 0) return latCmp
        return a.jitterMs.compareTo(b.jitterMs)
    }

    private fun stopAndWaitBlocking(appContext: Context) {
        val port = effectivePort()
        AntiDpiEngine.stopProxy(appContext)
        waitForPort(port, wantOpen = false, timeoutMs = STOP_WAIT_TIMEOUT_MS)
    }

    private fun waitForPort(port: Int, wantOpen: Boolean, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (isPortListening(port) == wantOpen) return true
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return isPortListening(port) == wantOpen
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
}
