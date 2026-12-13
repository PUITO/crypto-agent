package com.puito.cryptoagent.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.puito.cryptoagent.domain.EventSim
import com.puito.cryptoagent.domain.ModelEngine
import com.puito.cryptoagent.domain.StrategyEngine
import com.puito.cryptoagent.domain.Indicators
import com.puito.cryptoagent.domain.OfflineModelManager
import com.puito.cryptoagent.net.BinanceClient
import com.puito.cryptoagent.net.HibtClient
import com.puito.cryptoagent.net.HibtWebSession
import com.puito.cryptoagent.notify.Notify
import com.puito.cryptoagent.net.LlmClient
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/** 实时模拟挂单：信号确认后按 1m 基准尽快开仓，持有一个合约周期后平仓 */
data class PendingLiveSim(
    val key: String,
    val symbol: String,
    val interval: String,
    val side: String,
    val signalTime: Long,
    val entryTime: Long,
    val entryPrice: Double,
    /** 1m_confirm | ht_native；旧数据可能缺字段 */
    val source: String? = "",
)

class Repository(ctx: Context) {
    val offlineModels = OfflineModelManager(ctx)

    private val appCtx = ctx.applicationContext
    private val sp = ctx.getSharedPreferences("agent_local", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val binance = BinanceClient()
    private val llm = LlmClient()
    /** 已实盘提交过的信号键，防止同一信号重复下单 */
    private val placedOrderKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val placeLock = Any()

    private val hibt = HibtClient()

    var candles: List<Candle> = emptyList(); private set
    /** 1s/ticker 最新价，驱动图表最后一根 K 实时刷新 */
    var livePrice: Double = 0.0; private set
    var livePriceAtMs: Long = 0L; private set
    var signals: List<SignalMark> = emptyList(); private set
    var trades: List<SimTrade> = emptyList(); private set
    var stats: Stats = Stats(); private set
    /** 策略面板展示的实时模拟（过 AI 阈值 / AI 关则全信号） */
    var liveSimTrades: List<SimTrade> = emptyList(); private set
    var liveSimStats: Stats = Stats(); private set
    /** 历史回测仓（策略信号在整段K线上的回测），与实时仓合并为统一模拟 */
    var historySimTrades: List<SimTrade> = emptyList(); private set
    private val liveSimKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** 已开仓未平仓的模拟单：key = symbol|interval|entryTime|side */
    private val pendingLiveSims = java.util.concurrent.ConcurrentHashMap<String, PendingLiveSim>()
    private val _liveSimTick = MutableStateFlow(0)
    /** UI 收集此 tick 以刷新持仓/平仓列表 */
    val liveSimTick: StateFlow<Int> = _liveSimTick.asStateFlow()
    @Volatile private var retuneInProgress = false
    @Volatile private var lastAutoRetuneAt = 0L

    init {
        loadLiveSimFromDisk()
    }
    var overlays: List<ChartOverlay> = emptyList(); private set
    private val notified = linkedSetOf<String>() // 保序，便于裁剪
    /** symbol|interval|side -> 上次通知时间戳 */
    private val lastNotifyAt = mutableMapOf<String, Long>()
    private val maxNotifiedKeys = 800


    fun settings(): AppSettings {
        val j = sp.getString("settings", null) ?: return AppSettings()
        return try {
            val raw = gson.fromJson(j, AppSettings::class.java) ?: return AppSettings()
            val def = AppSettings()
            // Gson 可能把新增字段写成 0，或旧 JSON 缺字段；统一兜底避免启动崩溃
            AppSettings(
                binanceBaseUrl = raw.binanceBaseUrl.ifBlank { def.binanceBaseUrl },
                symbol = raw.symbol.ifBlank { def.symbol },
                interval = raw.interval.ifBlank { def.interval },
                klineLimit = if (raw.klineLimit in 200..1000) raw.klineLimit else def.klineLimit,
                strategyRunning = raw.strategyRunning,
                signalMode1mConfirm = raw.signalMode1mConfirm,
                signalModeHtNative = raw.signalModeHtNative,
                backgroundEnabled = raw.backgroundEnabled,
                notifyVibrate = raw.notifyVibrate,
                llmBaseUrl = raw.llmBaseUrl.ifBlank { def.llmBaseUrl },
                llmApiKey = raw.llmApiKey,
                llmModel = raw.llmModel.ifBlank { def.llmModel },
                llmTimeoutSec = if (raw.llmTimeoutSec in 10..300) raw.llmTimeoutSec else def.llmTimeoutSec,
                llmMaxTokens = if (raw.llmMaxTokens in 32..4096) raw.llmMaxTokens else def.llmMaxTokens,
                llmTemperature = raw.llmTemperature,
                llmThinkingEnabled = raw.llmThinkingEnabled,
                llmEvalMaxBars = if (raw.llmEvalMaxBars in 6..48) raw.llmEvalMaxBars else def.llmEvalMaxBars,
                llmOptimizeRounds = if (raw.llmOptimizeRounds in 1..8) raw.llmOptimizeRounds else def.llmOptimizeRounds,
                llmTrainKlineLimit = if (raw.llmTrainKlineLimit in 300..1500) raw.llmTrainKlineLimit else def.llmTrainKlineLimit,
                onboardingDone = raw.onboardingDone,
                chartIndicators = try { if (raw.chartIndicators.isEmpty()) def.chartIndicators else raw.chartIndicators } catch (_: Exception) { def.chartIndicators },
                showStrategyBaselines = try { raw.showStrategyBaselines } catch (_: Exception) { true },
                liveSimEnabled = raw.liveSimEnabled,
                signalMinPredictPct = try { raw.signalMinPredictPct } catch (_: Exception) { 0.0 },
                signalReverseEnabled = try { raw.signalReverseEnabled } catch (_: Exception) { true },
                signalReverseBelowPct = try {
                    raw.signalReverseBelowPct.takeIf { it in 20.0..70.0 } ?: 48.0
                } catch (_: Exception) { 48.0 },
                liveSimMinWinRatePct = raw.liveSimMinWinRatePct,
                liveSimMaxConsecutiveLosses = raw.liveSimMaxConsecutiveLosses,
                liveSimMinTradesBeforeRetune = raw.liveSimMinTradesBeforeRetune,
                liveSimAutoRetune = raw.liveSimAutoRetune,
                hibt = try {
                    val hh = raw.hibt
                    // Gson 缺字段会把 Double 置 0；编辑框清空也可能写出 0
                    hh.copy(
                        defaultAmount = if (hh.defaultAmount >= 2.0) hh.defaultAmount else 3.0,
                        aiMinWinRate = if (hh.aiMinWinRate > 0) hh.aiMinWinRate else 55.0,
                        placeTimeoutSec = if (hh.placeTimeoutSec >= 10) hh.placeTimeoutSec else 45,
                    )
                } catch (_: Exception) { def.hibt },
            )
        } catch (_: Exception) {
            AppSettings()
        }
    }

    private fun loadLiveSimFromDisk() {
        runCatching {
            val j = sp.getString("live_sim_trades", null)
            if (j != null) {
                val type = object : TypeToken<List<SimTrade>>() {}.type
                val parsed = gson.fromJson<List<SimTrade>>(j, type).orEmpty()
                val list = parsed.mapNotNull { t ->
                    try {
                        if (t.id.isBlank()) return@mapNotNull null
                        SimTrade(
                            id = t.id,
                            symbol = t.symbol.ifBlank { "BTCUSDT" },
                            interval = t.interval.ifBlank { "10m" },
                            side = t.side.ifBlank { "B" },
                            entryTime = t.entryTime,
                            entryPrice = t.entryPrice,
                            exitTime = t.exitTime,
                            exitPrice = t.exitPrice,
                            pnlPct = t.pnlPct,
                            win = t.win,
                            source = t.source ?: "",
                        )
                    } catch (_: Exception) {
                        null
                    }
                }
                liveSimTrades = list.takeLast(200)
                liveSimStats = statsOf(liveSimTrades)
                liveSimKeys.clear()
                liveSimTrades.forEach {
                    liveSimKeys.add("${it.symbol}|${it.interval}|${it.entryTime}|${it.side}|${it.source ?: ""}")
                }
            }
        }.onFailure {
            liveSimTrades = emptyList()
            liveSimStats = Stats()
            liveSimKeys.clear()
        }
        loadPendingFromDisk()
        // 历史回测在 refresh/poll 时重建；启动时先用实时仓算综合
        publishUnifiedTrades()
    }

    private fun saveLiveSimToDisk() {
        sp.edit().putString("live_sim_trades", gson.toJson(liveSimTrades.takeLast(200))).apply()
    }

    private fun statsOf(list: List<SimTrade>): Stats {
        if (list.isEmpty()) return Stats()
        val wins = list.count { it.win }
        return Stats(
            trades = list.size,
            wins = wins,
            losses = list.size - wins,
            winRate = wins.toDouble() / list.size,
            totalReturnPct = list.sumOf { it.pnlPct },
        )
    }

    /** LLM/模型训练用历史宽度（与行情展示 klineLimit 独立） */
    private fun trainBarLimit(s: AppSettings = settings()): Int =
        s.llmTrainKlineLimit.coerceIn(300, 1500)

    fun consecutiveLosses(
        list: List<SimTrade> = allClosedSimTrades(settings().interval),
    ): Int {
        var n = 0
        for (t in list.asReversed()) {
            if (!t.win) n++ else break
        }
        return n
    }

    private fun intervalMatch(a: String?, b: String?): Boolean {
        val x = a?.trim()?.lowercase().orEmpty()
        val y = b?.trim()?.lowercase().orEmpty()
        if (x.isEmpty() || y.isEmpty()) return true
        return x == y
    }

    /**
     * 历史回测 + 实时已平仓。
     * @param interval 非空时只保留该周期（如 10m），避免 5m/30m 污染 10m 策略统计。
     */
    fun allClosedSimTrades(interval: String? = null): List<SimTrade> {
        val all = (historySimTrades + liveSimTrades).sortedBy { it.entryTime }
        if (interval.isNullOrBlank()) return all
        return all.filter { intervalMatch(it.interval, interval) }
    }

    /** 按周期过滤的综合统计（行情页 / 自动调优默认用当前设置周期） */
    fun unifiedStats(interval: String? = settings().interval): Stats =
        statsOf(allClosedSimTrades(interval))

    /** 历史回测仓统计（启动策略时回测写入，不含实时信号） */
    fun historyClosedSimTrades(interval: String? = settings().interval): List<SimTrade> {
        val all = historySimTrades
        if (interval.isNullOrBlank()) return all
        return all.filter { intervalMatch(it.interval, interval) }
    }

    fun historyStats(interval: String? = settings().interval): Stats =
        statsOf(historyClosedSimTrades(interval))

    /** 本轮实时模拟（调参后新生信号），可单独清零，不影响历史回测胜率 */
    fun sessionClosedSimTrades(interval: String? = settings().interval): List<SimTrade> {
        val all = liveSimTrades
        if (interval.isNullOrBlank()) return all
        return all.filter { intervalMatch(it.interval, interval) }
    }

    fun sessionStats(interval: String? = settings().interval): Stats =
        statsOf(sessionClosedSimTrades(interval))

    fun sessionConsecutiveLosses(interval: String? = settings().interval): Int {
        var n = 0
        for (t in sessionClosedSimTrades(interval).asReversed()) {
            if (!t.win) n++ else break
        }
        return n
    }


    /** 持仓按周期过滤 */
    fun pendingLivePositions(interval: String? = null): List<PendingLiveSim> {
        val all = pendingLiveSims.values.sortedByDescending { it.entryTime }
        if (interval.isNullOrBlank()) return all
        return all.filter { intervalMatch(it.interval, interval) }
    }

    private fun publishUnifiedTrades() {
        val iv = settings().interval
        val scoped = allClosedSimTrades(iv)
        trades = scoped
        stats = statsOf(scoped)
        liveSimStats = stats
        bumpLiveSim()
    }

    private suspend fun setHistoryBacktest(
        symbol: String,
        ht: List<SimTrade>,
        m1: List<SimTrade> = emptyList(),
    ) {
        val merged = (ht + m1).sortedBy { it.entryTime }
        // 用 1m（必要时 1s/成交）重定价，保证开平仓价与真实时刻一致
        historySimTrades = repriceSimTrades(symbol, merged)
        publishUnifiedTrades()
    }

    /**
     * 历史回测结构时间来自 K 线，价格改为数据服务按时刻取价：
     * 批量 1m 打底；最近若干笔再尝试 1s/aggTrades 提高精度。
     */
    private suspend fun repriceSimTrades(symbol: String, trades: List<SimTrade>): List<SimTrade> {
        if (trades.isEmpty()) return trades
        return try {
            // 全量优先 1s/aggTrades，失败再 1m，提高开平仓准确率
            val entryMap = binance.pricesAtPrecise(symbol, trades.map { it.entryTime }, preferClose = false)
            val exitMap = binance.pricesAtPrecise(symbol, trades.map { it.exitTime }, preferClose = true)
            trades.map { t ->
                val ep = entryMap[t.entryTime] ?: t.entryPrice
                val xp = exitMap[t.exitTime] ?: t.exitPrice
                if (ep <= 0 || xp <= 0) return@map t
                val long = t.side == "B"
                val pnl = if (long) (xp - ep) / ep * 100 else (ep - xp) / ep * 100
                t.copy(entryPrice = ep, exitPrice = xp, pnlPct = pnl, win = pnl > 0)
            }
        } catch (_: Exception) {
            trades
        }
    }


    /** 仅清零本轮实时模拟（持仓+已平实时单），保留历史回测综合胜率 */
    fun clearSessionSim() {
        liveSimTrades = emptyList()
        liveSimStats = Stats()
        liveSimKeys.clear()
        pendingLiveSims.clear()
        sp.edit().remove("live_sim_trades").apply()
        sp.edit().remove("live_sim_pending").apply()
        publishUnifiedTrades()
        HibtWebSession.appendLog("已清零本轮实时模拟（历史回测保留）")
    }

    /** 清空全部：历史回测 + 本轮实时 */
    fun clearLiveSim() {
        liveSimTrades = emptyList()
        liveSimStats = Stats()
        liveSimKeys.clear()
        pendingLiveSims.clear()
        historySimTrades = emptyList()
        trades = emptyList()
        stats = Stats()
        sp.edit().remove("live_sim_trades").apply()
        sp.edit().remove("live_sim_pending").apply()
        bumpLiveSim()
        HibtWebSession.appendLog("已清空全部模拟仓（历史+本轮）")
    }


    private fun bumpLiveSim() {
        _liveSimTick.value = _liveSimTick.value + 1
    }

    private fun savePendingToDisk() {
        sp.edit().putString(
            "live_sim_pending",
            gson.toJson(pendingLiveSims.values.toList()),
        ).apply()
    }

    private fun loadPendingFromDisk() {
        runCatching {
            val j = sp.getString("live_sim_pending", null) ?: return
            val type = object : TypeToken<List<PendingLiveSim>>() {}.type
            val list = gson.fromJson<List<PendingLiveSim>>(j, type).orEmpty()
            pendingLiveSims.clear()
            list.forEach { p ->
                try {
                    val key = p.key ?: return@forEach
                    if (key.isBlank()) return@forEach
                    pendingLiveSims[key] = PendingLiveSim(
                        key = key,
                        symbol = p.symbol.ifBlank { "BTCUSDT" },
                        interval = p.interval.ifBlank { "10m" },
                        side = p.side.ifBlank { "B" },
                        signalTime = p.signalTime,
                        entryTime = p.entryTime,
                        entryPrice = p.entryPrice,
                        source = p.source ?: "",
                    )
                } catch (_: Exception) {
                    // skip bad row
                }
            }
        }.onFailure { pendingLiveSims.clear() }
    }

    fun saveSettings(s: AppSettings) {
        sp.edit().putString("settings", gson.toJson(s)).apply()
        binance.updateBase(s.binanceBaseUrl)
    }

    /**
     * 清除普通运行数据缓存，**不删配置**：
     * 保留 settings / strategies / overlays。
     * 清除：模拟成交与统计、内存行情/信号、通知去重、已下单键、应用 cacheDir。
     * @return 人类可读结果
     */
    fun clearDataCache(): String {
        val ed = sp.edit()
        var removedKeys = 0
        for (k in sp.all.keys) {
            if (k.startsWith("trades_") || k.startsWith("stats_")) {
                ed.remove(k)
                removedKeys++
            }
        }
        ed.apply()
        candles = emptyList()
        signals = emptyList()
        trades = emptyList()
        stats = Stats()
        notified.clear()
        lastNotifyAt.clear()
        placedOrderKeys.clear()
        liveSimKeys.clear()
        liveSimTrades = emptyList()
        liveSimStats = Stats()
        pendingLiveSims.clear()
        sp.edit().remove("live_sim_trades").apply()
        val bytes = deleteDirContents(appCtx.cacheDir) +
            deleteDirContents(appCtx.codeCacheDir)
        val mb = bytes / (1024.0 * 1024.0)
        return "已清普通缓存：临时键 ${removedKeys} 个，文件约 %.2f MB（配置/策略已保留）".format(mb)
    }

    private fun deleteDirContents(dir: java.io.File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        dir.listFiles()?.forEach { f ->
            total += sizeOf(f)
            runCatching { if (f.isDirectory) f.deleteRecursively() else f.delete() }
        }
        return total
    }

    private fun sizeOf(f: java.io.File): Long {
        if (!f.exists()) return 0L
        if (f.isFile) return f.length()
        return f.listFiles()?.sumOf { sizeOf(it) } ?: 0L
    }

    fun strategies(): List<StrategyConfig> {
        val j = sp.getString("strategies", null)
        if (j == null) {
            val d = defaultStrategies()
            saveStrategies(d)
            return d
        }
        // 旧版 JSON 无 kind 字段时 Gson 会把 kind 置 null，访问 ordinal 即崩溃；手工兜底
        val list = runCatching { parseStrategiesJson(j) }.getOrElse {
            runCatching {
                val type = object : TypeToken<List<StrategyConfig>>() {}.type
                gson.fromJson<List<StrategyConfig>>(j, type)?.map { normalizeStrategy(it) } ?: emptyList()
            }.getOrDefault(emptyList())
        }.map { normalizeStrategy(it) }
        var out = list.ifEmpty { defaultStrategies() }
        // 旧安装没有 ER_TREND：自动补一条，避免「看不到新算法」
        if (out.none { it.kind == StrategyKind.ALGO && it.algoId == AlgoIds.ER_TREND }) {
            out = out + StrategyConfig(
                id = java.util.UUID.randomUUID().toString(),
                title = "效率比稀疏顺势",
                enabled = false,
                kind = StrategyKind.ALGO,
                algoId = AlgoIds.ER_TREND,
                algoParams = StrategyParamDefaults.algo(AlgoIds.ER_TREND),
                algoNote = "短周期优先10m/5m/3m；ER过滤震荡，少开仓",
                tradeIntervals = listOf("10m", "5m", "3m"),
            )
            saveStrategies(out)
        }
        return out
    }

    private fun defaultStrategies(): List<StrategyConfig> = listOf(
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "默认 RSI",
            enabled = true,
            kind = StrategyKind.RULES,
            buyRules = listOf(Rule(IndicatorType.RSI, CompareOp.LT, 30.0, 14)),
            sellRules = listOf(Rule(IndicatorType.RSI, CompareOp.GT, 70.0, 14)),
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "顺势单边",
            enabled = false,
            kind = StrategyKind.ALGO,
            algoId = AlgoIds.TREND_FOLLOW,
            algoParams = StrategyParamDefaults.algo(AlgoIds.TREND_FOLLOW),
            algoNote = "EMA快慢线顺势，连续确认后开单",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "皮尔逊三曲线",
            enabled = false,
            kind = StrategyKind.ALGO,
            algoId = AlgoIds.PEARSON_TRIPLE,
            algoParams = StrategyParamDefaults.algo(AlgoIds.PEARSON_TRIPLE),
            algoNote = "皮尔逊共振+中长定势+回调入场(防追涨杀跌)",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "量能单边顺势",
            enabled = false,
            kind = StrategyKind.ALGO,
            algoId = AlgoIds.VOLUME_TREND,
            algoParams = StrategyParamDefaults.algo(AlgoIds.VOLUME_TREND),
            algoNote = "量能放大确认+EMA单边锁定，可同向追单；参数全可控",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "效率比稀疏顺势",
            enabled = false,
            kind = StrategyKind.ALGO,
            algoId = AlgoIds.ER_TREND,
            algoParams = StrategyParamDefaults.algo(AlgoIds.ER_TREND),
            algoNote = "短周期优先10m>5m>3m（30m可选）；ER+EMA+量能，少开仓",
            tradeIntervals = listOf("10m", "5m", "3m"),
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "逻辑回归模型",
            enabled = false,
            kind = StrategyKind.MODEL,
            modelId = ModelIds.LOGREG_V1,
            modelParams = mapOf(
                "threshold" to 0.64, "cooldown" to 12.0, "minEdge" to 0.04,
                "confirmBars" to 1.0, "lookback" to 5.0,
            ),
            modelNote = "少而准：训练后自动校准阈值/冷却；勿追求每根K信号",
            modelTrainReport = "未训练",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "卡尔曼趋势",
            enabled = false,
            kind = StrategyKind.MODEL,
            modelId = ModelIds.KALMAN_V1,
            modelParams = mapOf(
                "q" to 1e-5, "r" to 1e-3, "velTh" to 0.00015,
                "cooldown" to 10.0, "sameSideGap" to 16.0,
                "posBuyMax" to 0.78, "posSellMin" to 0.22,
            ),
            modelNote = "本地卡尔曼跟踪斜率，边沿触发，手机可直接跑",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "多因子共识",
            enabled = false,
            kind = StrategyKind.MODEL,
            modelId = ModelIds.ENSEMBLE_V1,
            modelParams = mapOf(
                "cooldown" to 12.0, "sameSideGap" to 18.0,
                "minEdge" to 0.08, "votes" to 2.0,
            ),
            modelNote = "动量+回归+趋势质量≥2票同向才开仓",
        ),
        StrategyConfig(
            id = UUID.randomUUID().toString(),
            title = "状态切换",
            enabled = false,
            kind = StrategyKind.MODEL,
            modelId = ModelIds.REGIME_V1,
            modelParams = mapOf(
                "cooldown" to 10.0, "sameSideGap" to 16.0,
                "erLen" to 20.0, "erTrend" to 0.42, "minEdge" to 0.07,
            ),
            modelNote = "趋势跟动量、震荡做回归，减少追涨杀跌",
        ),
    )

    /** 反射读取可能被 Gson 置空的枚举，避免 NPE */
    private fun normalizeStrategy(c: StrategyConfig): StrategyConfig {
        val kind = safeKind(c)
        val algoId = try {
            c.algoId.ifBlank { AlgoIds.TREND_FOLLOW }
        } catch (_: Exception) {
            AlgoIds.TREND_FOLLOW
        }
        val algoParams = try {
            c.algoParams ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val algoNote = try {
            c.algoNote ?: ""
        } catch (_: Exception) {
            ""
        }
        val buy = try {
            c.buyRules ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val sell = try {
            c.sellRules ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        val modelId = try {
            c.modelId.ifBlank { ModelIds.LOGREG_V1 }
        } catch (_: Exception) {
            ModelIds.LOGREG_V1
        }
        val modelParams = try {
            c.modelParams ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val modelWeights = try {
            c.modelWeights ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val modelNote = try {
            c.modelNote ?: ""
        } catch (_: Exception) {
            ""
        }
        val modelTrainReport = try {
            c.modelTrainReport ?: ""
        } catch (_: Exception) {
            ""
        }
        val tradeIntervals = try {
            (c.tradeIntervals ?: emptyList()).map { it.trim().lowercase() }
                .filter { it in listOf("3m", "5m", "10m", "30m", "1h") }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
        val modelEndpoint = try {
            c.modelEndpoint ?: ""
        } catch (_: Exception) {
            ""
        }
        return StrategyConfig(
            id = c.id,
            title = c.title,
            enabled = c.enabled,
            kind = kind,
            buyRules = buy.ifEmpty { listOf(Rule(IndicatorType.RSI, CompareOp.LT, 30.0, 14)) },
            sellRules = sell.ifEmpty { listOf(Rule(IndicatorType.RSI, CompareOp.GT, 70.0, 14)) },
            algoId = algoId,
            algoParams = normalizeAlgoParams(algoId, algoParams),
            algoNote = algoNote,
            modelId = modelId,
            modelParams = StrategyParamDefaults.mergeModel(modelId, modelParams),
            modelWeights = modelWeights,

            modelNote = modelNote,
            modelTrainReport = modelTrainReport,
            tradeIntervals = tradeIntervals,
            modelEndpoint = modelEndpoint,
            financeId = try { c.financeId ?: "" } catch (_: Exception) { "" },
            financeParams = try { c.financeParams ?: emptyMap() } catch (_: Exception) { emptyMap() },
            wClassifier = try { c.wClassifier } catch (_: Exception) { 1.0 },
            wFinance = try { c.wFinance } catch (_: Exception) { 0.0 },
            wOnline = try { c.wOnline } catch (_: Exception) { 0.0 },
            lastWinRatePct = try { c.lastWinRatePct } catch (_: Exception) { -1.0 },
            lastEvalTrades = try { c.lastEvalTrades } catch (_: Exception) { 0 },
            lastEvalReturnPct = try { c.lastEvalReturnPct } catch (_: Exception) { 0.0 },
            lastEvalDetail = try { c.lastEvalDetail ?: "" } catch (_: Exception) { "" },
            lastEvalAtMs = try { c.lastEvalAtMs } catch (_: Exception) { 0L },
        )
    }

    private fun safeKind(c: StrategyConfig): StrategyKind {
        return try {
            val f = StrategyConfig::class.java.getDeclaredField("kind")
            f.isAccessible = true
            (f.get(c) as? StrategyKind) ?: StrategyKind.RULES
        } catch (_: Exception) {
            StrategyKind.RULES
        }
    }

    private fun parseStrategiesJson(j: String): List<StrategyConfig> {
        val root = JsonParser.parseString(j)
        if (!root.isJsonArray) return emptyList()
        return root.asJsonArray.mapNotNull { el ->
            if (!el.isJsonObject) return@mapNotNull null
            val o = el.asJsonObject
            val id = o.get("id")?.asString ?: UUID.randomUUID().toString()
            val title = o.get("title")?.asString ?: "策略"
            val enabled = o.get("enabled")?.asBoolean ?: false
            val kindRaw = o.get("kind")?.asString?.uppercase()
            val kind = when {
                kindRaw == null || kindRaw.isBlank() -> StrategyKind.RULES
                kindRaw.contains("MODEL") || kindRaw.contains("模型") -> StrategyKind.MODEL
                kindRaw.contains("ALGO") || kindRaw.contains("算法") -> StrategyKind.ALGO
                else -> StrategyKind.RULES
            }
            val algoIdRaw = o.get("algoId")?.asString?.uppercase()?.replace("-", "_") ?: AlgoIds.TREND_FOLLOW
            val algoId = when {
                algoIdRaw.contains("PEARSON") -> AlgoIds.PEARSON_TRIPLE
                algoIdRaw.contains("VOLUME") || algoIdRaw.contains("量能") -> AlgoIds.VOLUME_TREND
                algoIdRaw.contains("ER_TREND") || algoIdRaw.contains("效率") || algoIdRaw.contains("稀疏") -> AlgoIds.ER_TREND
                algoIdRaw.contains("BREAK") -> AlgoIds.BREAKOUT
                algoIdRaw in AlgoIds.all -> algoIdRaw
                else -> AlgoIds.TREND_FOLLOW
            }
            val algoParams = linkedMapOf<String, Double>()
            o.getAsJsonObject("algoParams")?.entrySet()?.forEach { e ->
                runCatching { e.value.asDouble }.getOrNull()?.let { algoParams[e.key] = it }
            }
            val algoNote = o.get("algoNote")?.asString ?: ""
            val modelId = o.get("modelId")?.asString?.ifBlank { ModelIds.LOGREG_V1 } ?: ModelIds.LOGREG_V1
            val modelParams = linkedMapOf<String, Double>()
            o.getAsJsonObject("modelParams")?.entrySet()?.forEach { e ->
                runCatching { e.value.asDouble }.getOrNull()?.let { modelParams[e.key] = it }
            }
            val modelWeights = linkedMapOf<String, Double>()
            o.getAsJsonObject("modelWeights")?.entrySet()?.forEach { e ->
                runCatching { e.value.asDouble }.getOrNull()?.let { modelWeights[e.key] = it }
            }
            val modelNote = o.get("modelNote")?.asString ?: ""
            val modelTrainReport = o.get("modelTrainReport")?.asString ?: ""
            fun rules(key: String): List<Rule> {
                val arr = o.getAsJsonArray(key) ?: return emptyList()
                return arr.mapNotNull { item ->
                    val r = item.asJsonObject
                    val indName = r.get("indicator")?.asString?.uppercase()?.replace("-", "_") ?: return@mapNotNull null
                    val indicator = IndicatorType.entries.find { it.name == indName } ?: when {
                        indName.contains("RSI") -> IndicatorType.RSI
                        indName.contains("MACD") -> IndicatorType.MACD
                        indName.contains("KDJ") -> IndicatorType.KDJ_J
                        indName.contains("BOLL_PCT") || indName.contains("BOLL") -> IndicatorType.BOLL_PCT
                        indName.contains("MA_BIAS") -> IndicatorType.MA_BIAS
                        indName.contains("EMA_BIAS") -> IndicatorType.EMA_BIAS
                        indName.contains("EMA") -> IndicatorType.EMA
                        indName.contains("MA") -> IndicatorType.MA
                        else -> IndicatorType.RSI
                    }
                    val opName = r.get("op")?.asString?.uppercase() ?: "LT"
                    val op = CompareOp.entries.find { it.name == opName } ?: CompareOp.LT
                    val value = r.get("value")?.asDouble ?: return@mapNotNull null
                    val period = r.get("period")?.asInt?.coerceIn(2, 200) ?: 14
                    Rule(indicator, op, value, period)
                }
            }
            StrategyConfig(
                id = id,
                title = title,
                enabled = enabled,
                kind = kind,
                buyRules = rules("buyRules").ifEmpty {
                    listOf(Rule(IndicatorType.RSI, CompareOp.LT, 30.0, 14))
                },
                sellRules = rules("sellRules").ifEmpty {
                    listOf(Rule(IndicatorType.RSI, CompareOp.GT, 70.0, 14))
                },
                algoId = algoId,
                algoParams = algoParams,
                algoNote = algoNote,
                modelId = modelId,
                modelParams = modelParams,
                modelWeights = modelWeights,
                modelNote = modelNote,
                modelTrainReport = modelTrainReport,
            )
        }
    }

    fun saveStrategies(list: List<StrategyConfig>) {
        sp.edit().putString("strategies", gson.toJson(list)).apply()
    }

    /**
     * 手动训练模型策略：拉取当前标的/周期历史 K 线，SGD 逻辑回归，写回权重。
     */
    suspend fun trainModelStrategy(
        strategyId: String,
        epochs: Int = 40,
    ): Result<String> = withContext(Dispatchers.IO) {
        val list = strategies().toMutableList()
        val idx = list.indexOfFirst { it.id == strategyId }
        if (idx < 0) return@withContext Result.failure(IllegalStateException("策略不存在"))
        var cfg = list[idx]
        if (cfg.kind != StrategyKind.MODEL) {
            cfg = cfg.copy(kind = StrategyKind.MODEL)
        }
        val s = settings()
        binance.updateBase(s.binanceBaseUrl)
        val bars = try {
            binance.fetch(
                s.symbol,
                Interval.from(s.interval),
                trainBarLimit(s),
            )
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        val result = ModelEngine.train(bars, cfg.modelParams, epochs = epochs)
        if (result.weights.isEmpty()) {
            return@withContext Result.failure(IllegalStateException(result.report))
        }
        var updated = cfg.copy(
            kind = StrategyKind.MODEL,
            modelId = cfg.modelId.ifBlank { ModelIds.LOGREG_V1 },
            modelWeights = result.weights,
            modelTrainReport = result.report + " · ${s.symbol} ${s.interval}",
        )
        // 训练后自动校准 threshold/cooldown/minEdge，抑制「每根K都信号」
        val cal = ModelEngine.calibrate(
            bars, updated,
            minTrades = 6,
            maxTradesRatio = 0.10,
            targetWinRate = 0.55,
        )
        updated = updated.copy(
            modelParams = cal.params,
            modelTrainReport = result.report + "\n" + cal.report + " · ${s.symbol} ${s.interval}",
        )
        list[idx] = updated
        saveStrategies(list)
        Result.success(updated.modelTrainReport)
    }

    /**
     * 仅校准参数（不重训权重）：适合已有权重但信号过密/过稀时手动调用。
     */
    suspend fun calibrateModelStrategy(strategyId: String): Result<String> = withContext(Dispatchers.IO) {
        val list = strategies().toMutableList()
        val idx = list.indexOfFirst { it.id == strategyId }
        if (idx < 0) return@withContext Result.failure(IllegalStateException("策略不存在"))
        val cfg = list[idx]
        if (cfg.kind != StrategyKind.MODEL) {
            return@withContext Result.failure(IllegalStateException("非模型策略"))
        }
        if (cfg.modelWeights.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("请先训练权重"))
        }
        val s = settings()
        binance.updateBase(s.binanceBaseUrl)
        val bars = try {
            binance.fetch(s.symbol, Interval.from(s.interval), trainBarLimit(s))
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        val cal = ModelEngine.calibrate(bars, cfg, minTrades = 6, maxTradesRatio = 0.10, targetWinRate = 0.55)
        list[idx] = cfg.copy(modelParams = cal.params, modelTrainReport = cal.report + " · ${s.symbol} ${s.interval}")
        saveStrategies(list)
        Result.success(cal.report)
    }

    /** 清除模型权重（回退默认弱权重） */
    fun clearModelWeights(strategyId: String): Boolean {
        val list = strategies().toMutableList()
        val idx = list.indexOfFirst { it.id == strategyId }
        if (idx < 0) return false
        list[idx] = list[idx].copy(modelWeights = emptyMap(), modelTrainReport = "权重已清除")
        saveStrategies(list)
        return true
    }

    fun enabledStrategy(): StrategyConfig? = strategies().find { it.enabled }

    /** 策略面板缓存的回测胜率（不依赖启用；由「评估胜率」按钮一次性刷新） */
    @Volatile
    var strategyEvalCache: Map<String, StrategyEvalSnapshot> = emptyMap()
        private set

    data class StrategyEvalSnapshot(
        val trades: Int,
        val wins: Int,
        val winRate: Double,
        val totalReturnPct: Double,
        val intervalLabel: String,
        val detail: String,
        val atMs: Long = System.currentTimeMillis(),
    )

    /**
     * 一次性评估当前列表中全部策略的历史回测胜率（无需启用）。
     * 按各策略 tradeIntervals（空则用行情当前周期）拉 K 线并回测，避免后台常驻计算。
     */
    suspend fun evaluateStrategiesWinRates(
        list: List<StrategyConfig> = strategies(),
        onProgress: ((String) -> Unit)? = null,
    ): Map<String, StrategyEvalSnapshot> = withContext(Dispatchers.IO) {
        val s = settings()
        val out = linkedMapOf<String, StrategyEvalSnapshot>()
        val limit = trainBarLimit(s).coerceAtLeast(500).coerceAtMost(1000)
        for ((idx, cfg) in list.withIndex()) {
            onProgress?.invoke("评估 ${idx + 1}/${list.size}「${cfg.title}」…")
            val ivs = effectiveTradeIntervals(cfg, s.interval).ifEmpty { listOf(s.interval.ifBlank { "10m" }) }
            val parts = mutableListOf<String>()
            var allTrades = 0
            var allWins = 0
            var sumRet = 0.0
            for (iv in ivs) {
                try {
                    val bars = binance.fetch(s.symbol, Interval.from(iv), limit)
                    if (bars.size < 40) {
                        parts.add("$iv:K仅${bars.size}")
                        continue
                    }
                    var resolved = resolveModelConfig(cfg)
                    if (cfg.kind == StrategyKind.MODEL && ModelIds.isOfflinePack(cfg.modelId) && resolved.modelWeights.isEmpty()) {
                        parts.add("$iv:未下载模型包")
                        continue
                    }
                    if (cfg.kind == StrategyKind.MODEL && cfg.modelId == ModelIds.ONLINE_AI) {
                        parts.add("$iv:在线AI无本地回测")
                        continue
                    }
                    if (cfg.kind == StrategyKind.MODEL && cfg.modelId == ModelIds.REMOTE_HTTP) {
                        prefetchRemoteModelScores(cfg, bars, s.symbol, iv)
                    }
                    if (cfg.kind == StrategyKind.MODEL && resolved.modelWeights.isNotEmpty()) {
                        val p = resolved.modelParams.toMutableMap()
                        val th = p["threshold"] ?: 0.64
                        if (th > 0.62) p["threshold"] = (th - 0.04).coerceAtLeast(0.58)
                        val cd = p["cooldown"] ?: 12.0
                        if (cd > 8) p["cooldown"] = (cd * 0.75).coerceAtLeast(6.0)
                        resolved = resolved.copy(modelParams = p)
                    }
                    val marks = StrategyEngine.signals(bars, resolved)
                    if (marks.isEmpty()) {
                        parts.add("$iv:0信号/K${bars.size}")
                        continue
                    }
                    val (_, st) = EventSim.backtest(bars, marks, s.symbol, iv)
                    allTrades += st.trades
                    allWins += st.wins
                    sumRet += st.totalReturnPct
                    if (st.trades == 0) {
                        parts.add("$iv:信号${marks.size}但0成交")
                    } else {
                        parts.add("$iv:${st.trades}笔/${"%.0f".format(st.winRate * 100)}%")
                    }
                } catch (e: Exception) {
                    parts.add("$iv:失败 ${e.message?.take(28) ?: ""}")
                }
            }
            val wr = if (allTrades > 0) allWins.toDouble() / allTrades else 0.0
            out[cfg.id] = StrategyEvalSnapshot(
                trades = allTrades,
                wins = allWins,
                winRate = wr,
                totalReturnPct = sumRet,
                intervalLabel = ivs.joinToString(","),
                detail = parts.joinToString(" · ").ifBlank { "无周期可评估" },
            )
        }
        strategyEvalCache = out
        val byId = strategies().associateBy { it.id }.toMutableMap()
        for (cfg in list) {
            val e = out[cfg.id] ?: continue
            val base = byId[cfg.id] ?: cfg
            byId[cfg.id] = base.copy(
                lastWinRatePct = if (e.trades > 0) e.winRate * 100.0 else -1.0,
                lastEvalTrades = e.trades,
                lastEvalReturnPct = e.totalReturnPct,
                lastEvalDetail = e.detail,
                lastEvalAtMs = e.atMs,
            )
        }
        // 保持原顺序：以 strategies() 为主，补上仅在 list 中的项
        val ordered = strategies().map { byId[it.id] ?: it }.toMutableList()
        for (cfg in list) {
            if (ordered.none { it.id == cfg.id }) ordered.add(byId[cfg.id] ?: cfg)
        }
        saveStrategies(ordered)
        out
    }

    /**
     * 策略绑定的交易周期：已配置则只用这些；未配置则仅当前行情周期（不跑全量 5m~1h）。
     */
    /**
     * 离线包：注入已下载权重与锁定参数；未下载则原样返回（信号为空直至安装）。
     * 在线 AI：不注入权重，由 runStrategy 单独路径处理。
     */
    fun resolveModelConfig(cfg: StrategyConfig): StrategyConfig {
        if (cfg.kind != StrategyKind.MODEL) return cfg
        if (!ModelIds.isOfflinePack(cfg.modelId)) return cfg
        val pack = offlineModels.loadPack(cfg.modelId) ?: return cfg.copy(
            modelWeights = emptyMap(),
            modelNote = "未下载离线模型 ${cfg.modelId}，请到模型管理安装",
        )
        return cfg.copy(
            modelWeights = pack.weights,
            modelParams = if (pack.params.isNotEmpty()) pack.params else cfg.modelParams,
            modelNote = pack.desc.ifBlank { pack.name },
            modelTrainReport = "离线包 ${pack.id} v${pack.version} engine=${pack.engine}（锁定）",
            financeId = pack.financeId.ifBlank { cfg.financeId },
            financeParams = if (pack.financeParams.isNotEmpty()) pack.financeParams else cfg.financeParams,
            wClassifier = if (pack.engine == "FUSION_V1") pack.wClassifier else cfg.wClassifier,
            wFinance = if (pack.engine == "FUSION_V1") pack.wFinance else cfg.wFinance,
            wOnline = if (pack.engine == "FUSION_V1") pack.wOnline else cfg.wOnline,
        )
    }

    fun effectiveTradeIntervals(cfg: StrategyConfig, globalInterval: String = settings().interval): List<String> {
        val allowed = listOf("3m", "5m", "10m", "30m", "1h")
        val sel = cfg.tradeIntervals.map { it.trim().lowercase() }.filter { it in allowed }.distinct()
        if (sel.isNotEmpty()) return sel
        val g = globalInterval.trim().lowercase()
        return if (g in allowed) listOf(g) else listOf("10m")
    }

    /**
     * 调用第三方模型 HTTP 接口，对最近 K 线打分。
     * 请求体含 features（与本地 LOGREG 同一套特征），便于对接 XGBoost/Torch 等真实模型服务。
     */
    private fun prefetchRemoteModelScores(
        cfg: StrategyConfig,
        bars: List<Candle>,
        symbol: String,
        interval: String,
    ) {
        val url = cfg.modelEndpoint.trim()
        if (url.isEmpty()) {
            HibtWebSession.appendLog("第三方模型未配置 modelEndpoint，跳过")
            return
        }
        val lookback = (cfg.modelParams["lookback"] ?: 5.0).toInt().coerceIn(2, 20)
        val tail = bars.takeLast(8)
        for (i in tail.indices) {
            val sub = bars.dropLast(tail.size - 1 - i)
            if (sub.size < 40) continue
            val feats = ModelEngine.lastFeatures(sub, lookback) ?: continue
            val body = org.json.JSONObject()
            body.put("symbol", symbol)
            body.put("interval", interval)
            body.put("openTime", sub.last().openTime)
            body.put("close", sub.last().close)
            val fj = org.json.JSONObject()
            feats.forEach { (k, v) -> fj.put(k, v) }
            body.put("features", fj)
            try {
                val score = postRemoteModelScore(url, body.toString())
                if (score != null) {
                    ModelEngine.putRemoteScore(cfg.id, sub.last().openTime, score)
                }
            } catch (e: Exception) {
                HibtWebSession.appendLog("第三方模型请求失败: ${e.message}")
            }
        }
    }

    private fun postRemoteModelScore(url: String, jsonBody: String): Double? {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val media = "application/json; charset=utf-8".toMediaType()
        val req = okhttp3.Request.Builder()
            .url(url)
            .post(jsonBody.toRequestBody(media))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val text = resp.body?.string().orEmpty()
            val o = org.json.JSONObject(text)
            when {
                o.has("score") -> return o.getDouble("score").coerceIn(0.0, 1.0)
                o.has("prob") -> return o.getDouble("prob").coerceIn(0.0, 1.0)
                o.has("side") -> {
                    val side = o.getString("side").uppercase()
                    val sc = if (o.has("confidence")) o.getDouble("confidence") else 0.7
                    return when {
                        side.startsWith("B") || side == "LONG" || side == "BUY" -> 0.5 + sc.coerceIn(0.0, 0.5)
                        side.startsWith("S") || side == "SHORT" || side == "SELL" -> 0.5 - sc.coerceIn(0.0, 0.5)
                        else -> null
                    }
                }
                else -> return null
            }
        }
    }

    /**
     * 当前方向预测（行情页）：基于启用策略在最新 K 上的信号 / 模型分 / 近端信号多数。
     * 仅反映「现在偏多还是偏空」，不构成下单建议。
     */
    fun currentDirectionPreview(): DirectionPreview {
        val bars = candles
        if (bars.size < 30) {
            return DirectionPreview("NEUTRAL", "观望", 0.0, "K线不足，无法判断")
        }
        val cfg = enabledStrategy()
        val marks = signals.sortedBy { it.openTime }
        val lastBar = bars.last()
        // 1) 最新图上信号（含 1m 映射与周期）且落在近 3 根内
        val recentCutoff = lastBar.openTime - intervalMs(settings().interval) * 3
        val recent = marks.filter { it.openTime >= recentCutoff }
        if (recent.isNotEmpty()) {
            val last = recent.last()
            val b = recent.count { it.side == "B" }
            val sCnt = recent.count { it.side == "S" }
            val side = when {
                b > sCnt -> "B"
                sCnt > b -> "S"
                else -> last.side
            }
            val conf = (55.0 + kotlin.math.min(b, sCnt).let { kotlin.math.abs(b - sCnt) * 12.0 }).coerceIn(50.0, 92.0)
            val tag = when (last.tag) {
                "1m" -> "1m确认"
                "ht" -> "周期策略"
                else -> last.tag.ifBlank { "策略信号" }
            }
            return DirectionPreview(
                side = side,
                label = if (side == "B") "看多" else "看空",
                confidencePct = conf,
                detail = "近端${recent.size}信号 $tag 最新${last.side} @${"%.2f".format(last.price)}",
            )
        }
        // 2) 模型策略：用最后一根 score
        if (cfg != null && cfg.kind == StrategyKind.MODEL && cfg.modelWeights.isNotEmpty()) {
            val score = ModelEngine.scoreAt(bars, cfg, bars.lastIndex)
            if (score != null) {
                val th = (cfg.modelParams["threshold"] ?: 0.64)
                val edge = (cfg.modelParams["minEdge"] ?: 0.04)
                val hi = (th + edge).coerceAtMost(0.92)
                val lo = 1.0 - hi
                return when {
                    score >= hi -> DirectionPreview(
                        "B", "看多", (score * 100).coerceIn(50.0, 95.0),
                        "模型分 ${"%.1f".format(score * 100)}% ≥ 阈值",
                    )
                    score <= lo -> DirectionPreview(
                        "S", "看空", ((1 - score) * 100).coerceIn(50.0, 95.0),
                        "模型分 ${"%.1f".format(score * 100)}% ≤ 空头阈值",
                    )
                    else -> DirectionPreview(
                        "NEUTRAL", "观望", (50.0 + kotlin.math.abs(score - 0.5) * 40).coerceIn(40.0, 60.0),
                        "模型分 ${"%.1f".format(score * 100)}% 中性区",
                    )
                }
            }
        }
        // 3) 无近端信号：用策略在完整历史上的最后一次信号方向（若存在）
        if (marks.isNotEmpty()) {
            val last = marks.last()
            return DirectionPreview(
                side = last.side,
                label = if (last.side == "B") "看多" else "看空",
                confidencePct = 48.0,
                detail = "暂无近端新信号，沿用上一次 ${last.side}（偏弱参考）",
            )
        }
        // 4) 兜底 RSI
        val closes = bars.map { it.close }
        val rsi = com.puito.cryptoagent.domain.Indicators.rsi(closes, 14).lastOrNull()
        if (rsi != null) {
            return when {
                rsi >= 58 -> DirectionPreview("B", "看多", (rsi).coerceIn(50.0, 85.0), "无策略信号 · RSI${"%.0f".format(rsi)} 偏多")
                rsi <= 42 -> DirectionPreview("S", "看空", (100 - rsi).coerceIn(50.0, 85.0), "无策略信号 · RSI${"%.0f".format(rsi)} 偏空")
                else -> DirectionPreview("NEUTRAL", "观望", 45.0, "无策略信号 · RSI${"%.0f".format(rsi)} 中性")
            }
        }
        return DirectionPreview("NEUTRAL", "观望", 0.0, "暂无可用信号")
    }

    fun setOverlays(list: List<ChartOverlay>) {
        overlays = list
        sp.edit().putString("overlays", gson.toJson(list)).apply()
    }

    fun loadOverlays() {
        val j = sp.getString("overlays", null) ?: return
        val type = object : TypeToken<List<ChartOverlay>>() {}.type
        overlays = runCatching { gson.fromJson<List<ChartOverlay>>(j, type) }.getOrDefault(emptyList())
    }

    fun addFibOverlay(fromPrice: Double, toPrice: Double) {
        val hi = maxOf(fromPrice, toPrice)
        val lo = minOf(fromPrice, toPrice)
        val levels = listOf(0.0, 0.236, 0.382, 0.5, 0.618, 0.786, 1.0).map { r ->
            hi - (hi - lo) * r
        }
        val o = ChartOverlay(
            UUID.randomUUID().toString(), "fib", levels,
            "Fib ${"%.1f".format(lo)}-${"%.1f".format(hi)}",
        )
        setOverlays(overlays + o)
    }

    fun clearOverlays() = setOverlays(emptyList())


    /** 拉取 ticker/1s 最新价，并写回当前周期最后一根 K 的 close/high/low（图表实时） */
    suspend fun refreshLivePrice() {
        val s = settings()
        val px = try {
            binance.lastPrice(s.symbol)
        } catch (_: Exception) {
            null
        } ?: return
        if (px <= 0) return
        livePrice = px
        livePriceAtMs = System.currentTimeMillis()
        val list = candles
        if (list.isEmpty()) return
        val last = list.last()
        val updated = last.copy(
            high = maxOf(last.high, px),
            low = minOf(last.low, px),
            close = px,
        )
        if (updated != last) {
            candles = list.dropLast(1) + updated
            bumpLiveSim() // 复用 tick 触发 UI 重组
        }
    }

    suspend fun refreshMarket(): Result<Unit> {
        val s = settings()
        binance.updateBase(s.binanceBaseUrl)
        return try {
            val bars = binance.fetch(
                s.symbol,
                Interval.from(s.interval),
                s.klineLimit.coerceIn(200, 1000),
            )
            loadOverlays()
            if (s.strategyRunning) {
                val cfg = enabledStrategy()
                val ivOk = cfg == null || s.interval.lowercase() in effectiveTradeIntervals(cfg, s.interval)
                if (cfg != null && ivOk && bars.size >= minBarsForSignal(s.interval)) {
                    runStrategy(
                        s.symbol, s.interval, cfg, bars,
                        notifyNew = false, updateUiState = false,
                    )
                    val htMarks = StrategyEngine.signals(bars, resolveModelConfig(cfg)).map { it.copy(tag = "ht") }
                    var chartMarks = htMarks
                    // 1m 信号映射到当前行情周期，画在同一张图上
                    val want1m = s.signalMode1mConfirm || (!s.signalMode1mConfirm && !s.signalModeHtNative)
                    if (want1m) {
                        try {
                            val bars1m = binance.fetch(s.symbol, Interval.M1, s.klineLimit.coerceIn(200, 500))
                            if (bars1m.size >= minBarsForSignal("1m")) {
                                val m1 = StrategyEngine.signals(bars1m, resolveModelConfig(cfg))
                                val mapped = map1mMarksToInterval(
                                    m1, bars, s.interval, onlyHtConfirmed = true,
                                )
                                chartMarks = mergeChartSignals(mapped, htMarks)
                            }
                        } catch (_: Exception) {
                        }
                    }
                    candles = bars
                    signals = chartMarks
                    val marks1mOnly = chartMarks.filter { it.tag == "1m" }
                    val histHt = EventSim.backtest(bars, htMarks, s.symbol, s.interval).first
                        .map { it.copy(source = "history_ht") }
                    val hist1m = if (marks1mOnly.isNotEmpty()) {
                        EventSim.backtest(bars, marks1mOnly, s.symbol, s.interval).first
                            .map { it.copy(source = "history_1m") }
                    } else emptyList()
                    setHistoryBacktest(s.symbol, histHt, hist1m)
                } else {
                    candles = bars
                    if (cfg != null && bars.size < minBarsForSignal(s.interval)) {
                        signals = emptyList()
                        historySimTrades = emptyList()
                        trades = emptyList()
                        stats = Stats()
                    }
                }
            } else {
                candles = bars
            }
            runCatching { refreshLivePrice() }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 对指定 K 线与周期跑策略。
     * @param updateUiState 是否写入当前界面用的 candles/signals/stats（仅选中周期为 true）
     */
    fun runStrategy(
        symbol: String,
        interval: String,
        cfg: StrategyConfig,
        barData: List<Candle>,
        notifyNew: Boolean,
        updateUiState: Boolean = false,
    ): Pair<List<SignalMark>, Stats> {
        // 第三方 HTTP 模型：对最近若干根拉分写入缓存后再推理
        if (cfg.kind == StrategyKind.MODEL && cfg.modelId == ModelIds.REMOTE_HTTP) {
            prefetchRemoteModelScores(cfg, barData, symbol, interval)
        }
        val rawMarks = StrategyEngine.signals(barData, resolveModelConfig(cfg))
        val marks = rawMarks.map { m ->
            m.copy(tag = if (interval == "1m") "1m" else "ht")
        }
        val (tlist, st) = EventSim.backtest(barData, marks, symbol, interval)
        sp.edit()
            .putString("trades_$interval", gson.toJson(tlist))
            .putString("stats_$interval", gson.toJson(st))
            .apply()
        if (updateUiState) {
            candles = barData
            signals = marks
            trades = tlist
            stats = st
        }
        return marks to st
    }


    /** 用 1m K 聚合成目标周期（含未收盘的当前桶），使高周期信号可每分钟刷新，降低延误 */
    private fun aggregate1mToInterval(bars1m: List<Candle>, intervalCode: String): List<Candle> {
        if (bars1m.isEmpty()) return emptyList()
        val ivMs = intervalMs(intervalCode)
        if (ivMs <= 60_000L) return bars1m
        val out = ArrayList<Candle>()
        var bucketStart = bars1m.first().openTime / ivMs * ivMs
        var o = bars1m.first().open
        var h = bars1m.first().high
        var l = bars1m.first().low
        var c = bars1m.first().close
        var v = bars1m.first().volume
        for (i in 1 until bars1m.size) {
            val b = bars1m[i]
            val start = b.openTime / ivMs * ivMs
            if (start != bucketStart) {
                out.add(Candle(bucketStart, o, h, l, c, v))
                bucketStart = start
                o = b.open; h = b.high; l = b.low; c = b.close; v = b.volume
            } else {
                if (b.high > h) h = b.high
                if (b.low < l) l = b.low
                c = b.close
                v += b.volume
            }
        }
        out.add(Candle(bucketStart, o, h, l, c, v)) // 含当前未完成桶
        return out
    }

    private fun intervalMs(code: String): Long = when (code) {
        "1m" -> 60_000L
        "3m" -> 3 * 60_000L
        "5m" -> 5 * 60_000L
        "10m" -> 10 * 60_000L
        "30m" -> 30 * 60_000L
        "1h" -> 60 * 60_000L
        else -> 10 * 60_000L
    }

    private fun trimNotified() {
        while (notified.size > maxNotifiedKeys) {
            val first = notified.firstOrNull() ?: break
            notified.remove(first)
        }
    }

    /** 仅盯最近已收盘 1～2 根，避免「半小时前的信号」被当成新信号推送 */
    private fun notifyWatchBars(interval: String): Int = when (interval) {
        "1m" -> 2
        else -> 2
    }

    /** 收盘后允许的最大延迟；1m 主源更严，避免过期推送 */
    private fun maxLateMs(interval: String): Long = when (interval) {
        // 收盘后仍可通知/开仓的最大迟到窗口（与轮询频率匹配）
        "1m" -> 90_000L
        "3m" -> 120_000L
        "5m" -> 150_000L
        "10m" -> 180_000L
        "30m" -> 240_000L
        "1h" -> 300_000L
        else -> 120_000L
    }

    private fun isSignalExpired(interval: String, openTime: Long, now: Long = System.currentTimeMillis()): Boolean {
        val closedAt = openTime + intervalMs(interval)
        return now - closedAt > maxLateMs(interval)
    }

    /** 策略/指标最少需要的历史根数 */
    private fun minBarsForSignal(interval: String): Int = when (interval) {
        "1m" -> 120
        "3m", "5m", "10m" -> 120
        "30m", "1h" -> 100
        else -> 100
    }

    /**
     * 高周期确认：1m 出信号后，用目标交易周期的近端结构做同向过滤，减少噪声。
     * 计算仍用完整 HT 历史；此处只做方向偏置，不替代 1m 触发。
     */
    private fun higherTfAgrees(barsHt: List<Candle>, side: String): Boolean {
        if (barsHt.size < 25) return true
        val closed = if (barsHt.size >= 2) barsHt.dropLast(1) else barsHt
        val window = closed.takeLast(20)
        val ma = window.map { it.close }.average()
        val last = window.last().close
        // 软确认：不与近端均线强烈逆向即可
        return when (side) {
            "B" -> last >= ma * 0.992
            "S" -> last <= ma * 1.008
            else -> true
        }
    }

    /** 将 1m 信号对齐到目标周期 K 线 openTime，供回测/图表展示 */
    /** 图表用：1m 映射信号 + 周期原生信号合并，便于在对应周期图上观测 */
    private fun mergeChartSignals(primary: List<SignalMark>, extra: List<SignalMark>): List<SignalMark> {
        val out = LinkedHashMap<String, SignalMark>()
        for (m in primary + extra) {
            val k = "${m.openTime}|${m.side}|${m.tag.ifBlank { "x" }}"
            out[k] = m
        }
        return out.values.sortedBy { it.openTime }
    }

    /**
     * 将 1m 策略信号叠加到目标周期 K 线：
     * openTime → 该 1m 时刻所落在的目标周期棒的 openTime
     * price → 该棒收盘价（便于画在图上）
     * tag=1m 与周期原生 ht 区分
     * @param onlyHtConfirmed 为 true 时仅保留高周期软确认通过的信号（与通知逻辑一致）
     */
    private fun map1mMarksToInterval(
        marks1m: List<SignalMark>,
        barsHt: List<Candle>,
        interval: String,
        onlyHtConfirmed: Boolean = false,
    ): List<SignalMark> {
        if (marks1m.isEmpty() || barsHt.isEmpty()) return emptyList()
        val ivMs = intervalMs(interval)
        val out = LinkedHashMap<String, SignalMark>()
        for (m in marks1m) {
            if (onlyHtConfirmed && !higherTfAgrees(barsHt, m.side)) continue
            val bar = barsHt.lastOrNull {
                it.openTime <= m.openTime && m.openTime < it.openTime + ivMs
            } ?: barsHt.minByOrNull { kotlin.math.abs(it.openTime - m.openTime) }
            if (bar == null) continue
            val mark = SignalMark(
                openTime = bar.openTime,
                side = m.side,
                price = bar.close,
                tag = "1m",
            )
            // 同一根目标 K 同向只保留一根（后出现的覆盖）
            out["${mark.openTime}|${mark.side}"] = mark
        }
        return out.values.sortedBy { it.openTime }
    }

    /**
     * 多周期新信号过滤：
     * 1) 全量历史只用于计算/回测；通知只针对「启动后新出现」的信号
     * 2) 首次接触某周期：把当前全部历史信号记为已见，不发任何通知（避免一打开狂推）
     * 3) 去重 + 同周期同方向冷却
     * 4) 仅最近已收盘窗口内、且启动后新出现的信号才通知
     */
    private fun freshMarks(
        symbol: String,
        interval: String,
        marks: List<SignalMark>,
        barData: List<Candle>,
        notifyNew: Boolean,
    ): List<SignalMark> {
        if (barData.isEmpty()) return emptyList()
        val endExclusive = if (barData.size >= 2) barData.size - 1 else barData.size
        val watchCount = notifyWatchBars(interval).coerceAtMost(endExclusive.coerceAtLeast(1))
        val from = (endExclusive - watchCount).coerceAtLeast(0)
        val watchTimes = if (endExclusive > from) {
            barData.subList(from, endExclusive).map { it.openTime }.toSet()
        } else emptySet()

        val prefix = "$symbol|$interval|"
        val hadSeed = notified.any { it.startsWith(prefix) }
        // 首次（或策略刚启动后清空过）：种子全部历史，绝不通知旧信号
        if (!hadSeed) {
            marks.forEach { m -> notified.add(key(symbol, interval, m)) }
            trimNotified()
            return emptyList()
        }
        if (!notifyNew) {
            marks.forEach { mark -> notified.add(key(symbol, interval, mark)) }
            trimNotified()
            return emptyList()
        }

        val now = System.currentTimeMillis()
        val cooldown = intervalMs(interval) / 2
        val sideCooldownKey = { side: String -> "$symbol|$interval|$side" }

        return marks
            .filter { it.openTime in watchTimes }
            .filter { !isSignalExpired(interval, it.openTime, now) }
            .filter { key(symbol, interval, it) !in notified }
            .filter {
                val last = lastNotifyAt[sideCooldownKey(it.side)] ?: 0L
                // 冷却缩短为周期的 1/4，避免漏掉相邻新信号
                now - last >= (cooldown / 2).coerceAtLeast(15_000L)
            }
            .sortedByDescending { it.openTime } // 最新优先
            .onEach {
                notified.add(key(symbol, interval, it))
                lastNotifyAt[sideCooldownKey(it.side)] = now
            }
            .also { trimNotified() }
    }

    /** 策略启动时调用：清空通知状态并重新种子，避免历史回测信号弹通知 */
    fun resetNotificationState() {
        notified.clear()
        lastNotifyAt.clear()
    }

    /**
     * 同一轮 poll 内跨周期过滤：
     * - 全周期信号都保留通知（不漏周期）
     * - 若同方向、时间接近（≤5m），按该周期总胜率降序，胜率明显更低的标记在 payload 中仍发送但去抖：
     *   同向且 openTime 相差在 5 分钟内，只保留胜率最高的一条 + 与最高相差不超过 15% 的其它周期（共振）
     */
    private fun filterCrossInterval(batch: List<SignalNotifyPayload>): List<SignalNotifyPayload> {
        if (batch.size <= 1) return batch
        val result = mutableListOf<SignalNotifyPayload>()
        val bySide = batch.groupBy { it.mark.side }
        for ((_, list) in bySide) {
            val sorted = list.sortedWith(
                compareByDescending<SignalNotifyPayload> { it.intervalWinRatePct }
                    .thenBy { intervalMs(it.interval) }, // 同胜率优先更短周期（更及时）
            )
            val best = sorted.first()
            result.add(best)
            for (p in sorted.drop(1)) {
                val closeInTime = kotlin.math.abs(p.mark.openTime - best.mark.openTime) <= 5 * 60_000L
                if (!closeInTime) {
                    result.add(p)
                    continue
                }
                // 时间接近：保留胜率不低于最佳 15 个百分点的共振周期
                if (p.intervalWinRatePct >= best.intervalWinRatePct - 15.0) {
                    result.add(p)
                }
                // 否则视为噪声，丢弃通知（仍已写入 notified，避免反复尝试）
            }
        }
        return result.sortedWith(
            compareByDescending<SignalNotifyPayload> { it.intervalWinRatePct }
                .thenBy { it.mark.openTime },
        )
    }

    /**
     * 后台轮询（低延迟）：
     * - 以 1m K 线为信号触发主源（约每分钟可出新信号，不再等 5m 收盘）
     * - 对每个事件合约周期 3m/5m/10m/30m/1h：用该周期完整历史做回测统计 + 同向软确认
     * - 通知打在对应交易周期上，便于 HiBT 时间单位与胜率展示
     */
    suspend fun poll(): List<SignalNotifyPayload> = withContext(Dispatchers.IO) {
        val s = settings()
        if (!s.strategyRunning) return@withContext emptyList()
        binance.updateBase(s.binanceBaseUrl)
        runCatching { refreshLivePrice() }
        val cfg = enabledStrategy() ?: return@withContext emptyList()
        val tradeIntervals = effectiveTradeIntervals(cfg, s.interval)
        val limit1m = s.klineLimit.coerceIn(200, 500)
        val limitHt = s.klineLimit.coerceIn(200, 500)
        val mode1m = s.signalMode1mConfirm
        val modeHt = s.signalModeHtNative
        // 至少一个模式开启；都关则退回双开
        val use1m = mode1m || (!mode1m && !modeHt)
        val useHt = modeHt || (!mode1m && !modeHt)

        val batch = mutableListOf<SignalNotifyPayload>()
        var bars1m: List<Candle> = emptyList()

        // —— 模式一：1m 触发 + 高周期软确认 ——
        if (use1m) {
            bars1m = try {
                binance.fetch(s.symbol, Interval.M1, limit1m)
            } catch (_: Exception) {
                emptyList()
            }
            if (bars1m.size >= minBarsForSignal("1m")) {
                val (marks1m, _) = runStrategy(
                    s.symbol, "1m", cfg, bars1m,
                    notifyNew = true,
                    updateUiState = false,
                )
                val fresh1m = freshMarks(s.symbol, "1m", marks1m, bars1m, notifyNew = true)
                if (fresh1m.isNotEmpty()) {
                    val from1m = coroutineScope {
                        tradeIntervals.map { iv ->
                            async {
                                try {
                                    val barsHt = binance.fetch(s.symbol, Interval.from(iv), limitHt)
                                    if (barsHt.size < minBarsForSignal(iv)) return@async emptyList()
                                    val mapped = map1mMarksToInterval(marks1m, barsHt, iv)
                                    val (tlist, st) = EventSim.backtest(barsHt, mapped, s.symbol, iv)
                                    sp.edit()
                                        .putString("trades_$iv", gson.toJson(tlist))
                                        .putString("stats_$iv", gson.toJson(st))
                                        .apply()
                                    // 图表信号统一在 poll 末尾 merge，避免此处覆盖丢 1m 叠加
                                    if (iv == s.interval) {
                                        trades = tlist
                                        stats = st
                                    }
                                    fresh1m.mapNotNull { m ->
                                        if (!higherTfAgrees(barsHt, m.side)) return@mapNotNull null
                                        if (isSignalExpired("1m", m.openTime)) return@mapNotNull null
                                        val ai0 = if (s.hibt.aiEvaluate) {
                                            val toMs = s.llmTimeoutSec.coerceIn(10, 300) * 1000L
                                            withTimeoutOrNull(toMs) {
                                                evaluateSignal(s, m, iv, barsHt, st.winRate * 100, st.trades)
                                            }
                                        } else null
                                        val (mEval, aiEval) = applySignalDirectionEval(s, m, barsHt, ai0)
                                        SignalNotifyPayload(
                                            mark = mEval,
                                            interval = iv,
                                            intervalWinRatePct = st.winRate * 100,
                                            intervalTrades = st.trades,
                                            ai = aiEval,
                                            source = "1m_confirm",
                                        )
                                    }
                                } catch (_: Exception) {
                                    emptyList()
                                }
                            }
                        }.awaitAll().flatten()
                    }
                    batch += from1m
                }
            }
        }

        // —— 模式二：各交易周期原生策略信号（优先 1m 聚合成周期，含未收盘桶，降低信号延误）——
        if (useHt) {
            if (bars1m.isEmpty()) {
                bars1m = try {
                    binance.fetch(s.symbol, Interval.M1, limit1m)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val fromHt = coroutineScope {
                tradeIntervals.map { iv ->
                    async {
                        try {
                            val barsHtNative = try {
                                binance.fetch(s.symbol, Interval.from(iv), limitHt)
                            } catch (_: Exception) {
                                emptyList()
                            }
                            // 1m 聚合含当前桶 → 信号可按分钟更新；不足则回退原生周期 K
                            val barsHt = if (bars1m.size >= minBarsForSignal("1m")) {
                                val agg = aggregate1mToInterval(bars1m, iv)
                                if (agg.size >= minBarsForSignal(iv)) agg else barsHtNative
                            } else barsHtNative
                            if (barsHt.size < minBarsForSignal(iv)) return@async emptyList()
                            val (marksHt, st) = runStrategy(
                                s.symbol, iv, cfg, barsHt,
                                notifyNew = true,
                                updateUiState = (iv == s.interval && !use1m),
                            )
                            val fresh = freshMarks(s.symbol, iv, marksHt, barsHt, notifyNew = true)
                            fresh.mapNotNull { m ->
                                // 未完成桶信号：过期判定按 1m 宽限，避免刚出现就被判过期
                                val expIv = if (barsHt.lastOrNull()?.openTime == m.openTime) "1m" else iv
                                if (isSignalExpired(expIv, m.openTime)) return@mapNotNull null
                                val ai0 = if (s.hibt.aiEvaluate) {
                                    val toMs = s.llmTimeoutSec.coerceIn(10, 300) * 1000L
                                    withTimeoutOrNull(toMs) {
                                        evaluateSignal(s, m, iv, barsHt, st.winRate * 100, st.trades)
                                    }
                                } else null
                                val (mEval, aiEval) = applySignalDirectionEval(s, m, barsHt, ai0)
                                SignalNotifyPayload(
                                    mark = mEval,
                                    interval = iv,
                                    intervalWinRatePct = st.winRate * 100,
                                    intervalTrades = st.trades,
                                    ai = aiEval,
                                    source = "ht_native",
                                )
                            }
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
            batch += fromHt
        }


        // —— 行情图：当前选中周期合并 1m 映射信号 + 周期原生信号 ——
        run {
            try {
                val barsChart = binance.fetch(
                    s.symbol,
                    Interval.from(s.interval),
                    limitHt,
                )
                if (barsChart.size >= minBarsForSignal(s.interval)) {
                    val htMarks = if (useHt) {
                        StrategyEngine.signals(barsChart, resolveModelConfig(cfg)).map { it.copy(tag = "ht") }
                    } else emptyList()
                    val mapped1m = if (use1m && bars1m.size >= minBarsForSignal("1m")) {
                        val m1 = StrategyEngine.signals(bars1m, resolveModelConfig(cfg))
                        // 叠加到当前行情周期图：1m 信号 + 高周期确认
                        map1mMarksToInterval(m1, barsChart, s.interval, onlyHtConfirmed = true)
                    } else emptyList()
                    candles = barsChart
                    signals = mergeChartSignals(mapped1m, htMarks)
                    val histHt = EventSim.backtest(barsChart, htMarks, s.symbol, s.interval).first
                        .map { it.copy(source = "history_ht") }
                    val hist1m = EventSim.backtest(barsChart, mapped1m, s.symbol, s.interval).first
                        .map { it.copy(source = "history_1m") }
                    setHistoryBacktest(s.symbol, histHt, hist1m)
                }
            } catch (_: Exception) {
            }
        }

        val timely = batch.filter {
            val baseIv = if (it.source == "1m_confirm") "1m" else it.interval
            !isSignalExpired(baseIv, it.mark.openTime)
        }
        // 去重：同方向 + 同周期 + 同 openTime 只留一条（优先 1m_confirm）
        val dedup = linkedMapOf<String, SignalNotifyPayload>()
        for (p in timely.sortedWith(
            compareByDescending<SignalNotifyPayload> { it.source == "1m_confirm" }
                .thenByDescending { it.interval == s.interval }
                .thenByDescending { it.intervalWinRatePct },
        )) {
            val k = "${p.mark.openTime}|${p.mark.side}|${p.interval}"
            if (k !in dedup) dedup[k] = p
        }
        val out = filterCrossInterval(dedup.values.toList())

        // 自动下单：遍历本轮所有及时信号（含 AI 结果），按配置过滤
        run {
            val h = s.hibt
            val selected = h.autoIntervals
                .map { it.trim().lowercase() }
                .filter { it in setOf("3m", "5m", "10m", "30m", "1h") }
                .ifEmpty { listOf("3m", "5m", "10m", "30m", "1h") }
            val passedAi = timely.filter { it.ai?.passThreshold == true }
            if (!h.autoTrade) {
                if (passedAi.isNotEmpty()) {
                    HibtWebSession.appendLog(
                        "有${passedAi.size}条AI达阈值但【自动化下单未开启】，仅通知不落单",
                    )
                }
                return@run
            }
            val barsForChase = bars1m.ifEmpty {
                try {
                    binance.fetch(s.symbol, Interval.M1, 80)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val orderList = timely.filter { it.interval.lowercase() in selected }
            if (orderList.isEmpty() && timely.isNotEmpty()) {
                HibtWebSession.appendLog(
                    "自动下单：本轮信号周期${timely.map { it.interval }.distinct()} 不在勾选周期$selected 内，跳过",
                )
            }
            if (h.dryRun && passedAi.any { it.interval.lowercase() in selected }) {
                HibtWebSession.appendLog(
                    "注意：Dry-Run 仍开启 → 达阈值也只会模拟，不会真实下单。请在下单页关闭 Dry-Run",
                )
            }
            for (p in orderList) {
                if (h.antiChaseEnabled && barsForChase.isNotEmpty() &&
                    isOneSidedChase(barsForChase, p.mark.side, h.antiChaseBars)
                ) {
                    HibtWebSession.appendLog(
                        "防追单跳过 ${p.mark.side} ${p.interval} ai=${p.ai?.winRatePct}",
                    )
                    continue
                }
                maybeAutoOrder(s, p.mark, p.ai, p.interval)
            }
        }

        // —— 实时模拟（策略面板）——
        // 规则：只用信号标注的周期 K 线；1m 扇出时只模拟当前选中周期，避免一次信号开满全周期
        if (s.liveSimEnabled) {
            // 通知过的及时信号都尝试模拟；不再按界面周期丢弃（避免有通知无持仓）
            val simTargets = timely
            if (timely.isNotEmpty()) {
                HibtWebSession.appendLog(
                    "实时模拟队列 ${timely.size}条: " +
                        timely.joinToString { "${it.mark.side}/${it.interval}/${it.source}" },
                )
            }
            val barsCache = mutableMapOf<String, List<Candle>>()
            suspend fun barsOf(iv: String): List<Candle> {
                barsCache[iv]?.let { return it }
                val b = try {
                    binance.fetch(s.symbol, Interval.from(iv), s.klineLimit.coerceIn(100, 500))
                } catch (_: Exception) {
                    emptyList()
                }
                barsCache[iv] = b
                return b
            }
            for (p in simTargets) {
                val bars = barsOf(p.interval)
                maybeLiveSim(
                        s, p.mark, p.ai, p.interval, bars,
                        source = p.source,
                        intervalWinRatePct = p.intervalWinRatePct,
                        intervalTrades = p.intervalTrades,
                    )
            }
            // 对有挂单的周期统一尝试平仓（即使本轮无新信号）
            val pendingIvs = pendingLiveSims.values.map { it.interval }.distinct()
            for (iv in pendingIvs) {
                settlePendingLiveSims(s, iv)
            }
            try {
                maybeAutoRetune(s)
            } catch (e: Exception) {
                HibtWebSession.appendLog("自动调优异常: ${e.message}")
            }
        }
        out
    }


    /**
     * 本地算法评估「本条信号方向」瞬时质量（0～100），**不含**历史回测胜率。
     * 综合 RSI / 短动量 / 区间位置 / K线形态 / 波动与 MACD 柱方向。
     */
    private fun localSignalScorePct(bars: List<Candle>, side: String): Double {
        if (bars.size < 20) return 50.0
        val closes = bars.map { it.close }
        val last = closes.last()
        if (last <= 0) return 50.0
        val rsi = Indicators.rsi(closes, 14).lastOrNull() ?: 50.0
        val n = minOf(5, closes.size / 2)
        val recent = closes.takeLast(n).average()
        val prev = closes.dropLast(n).takeLast(n).average()
        val momPct = ((recent - prev) / last) * 100.0
        val win = bars.takeLast(24)
        val hi = win.maxOf { it.high }
        val lo = win.minOf { it.low }
        val pos = if (hi > lo) ((last - lo) / (hi - lo)).coerceIn(0.0, 1.0) else 0.5
        val last5 = bars.takeLast(5)
        val bullishBars = last5.count { it.close >= it.open }
        // MACD 柱近似：快慢 EMA 差的变化
        val ema12 = Indicators.ema(closes, 12)
        val ema26 = Indicators.ema(closes, 26)
        val macdNow = (ema12.lastOrNull() ?: last) - (ema26.lastOrNull() ?: last)
        val macdPrev = if (ema12.size >= 2 && ema26.size >= 2)
            (ema12[ema12.lastIndex - 1] ?: last) - (ema26[ema26.lastIndex - 1] ?: last)
        else macdNow
        val macdDelta = macdNow - macdPrev
        // 波动：近段振幅相对价格
        val atrPct = if (last > 0) ((hi - lo) / last * 100.0).coerceIn(0.0, 8.0) else 1.0

        var score = 50.0
        if (side == "B") {
            score += (rsi - 50.0) * 0.35
            score += momPct.coerceIn(-4.0, 4.0) * 3.5
            score += macdDelta.coerceIn(-last * 0.002, last * 0.002) / (last * 0.002) * 6.0
            if (rsi >= 72) score -= 20.0 else if (rsi >= 65) score -= 10.0
            if (rsi <= 28) score += 14.0 else if (rsi <= 40) score += 7.0
            if (pos >= 0.88) score -= 12.0 else if (pos >= 0.75) score -= 5.0
            if (pos <= 0.18) score += 10.0
            score += (bullishBars - 2.5) * 3.0
            if (macdNow > 0 && macdDelta > 0) score += 6.0
            if (macdNow < 0 && macdDelta < 0) score -= 8.0
            // 过高波动追多降分
            if (atrPct >= 4.0 && momPct > 1.5) score -= 6.0
        } else {
            score += (50.0 - rsi) * 0.35
            score -= momPct.coerceIn(-4.0, 4.0) * 3.5
            score -= macdDelta.coerceIn(-last * 0.002, last * 0.002) / (last * 0.002) * 6.0
            if (rsi <= 28) score -= 20.0 else if (rsi <= 35) score -= 10.0
            if (rsi >= 72) score += 14.0 else if (rsi >= 60) score += 7.0
            if (pos <= 0.12) score -= 12.0 else if (pos <= 0.25) score -= 5.0
            if (pos >= 0.82) score += 10.0
            score += (2.5 - bullishBars) * 3.0
            if (macdNow < 0 && macdDelta < 0) score += 6.0
            if (macdNow > 0 && macdDelta > 0) score -= 8.0
            if (atrPct >= 4.0 && momPct < -1.5) score -= 6.0
        }
        return score.coerceIn(8.0, 92.0)
    }

    /**
     * 信号方向评估 + 可选逆转（非历史回测）。
     * AI 开且有 winRate → 用 AI 胜率；否则用本地算法分。
     * 低于阈值则反向开单，并重写 AI 结果中的胜率/是否过阈。
     */
    private fun applySignalDirectionEval(
        s: AppSettings,
        mark: SignalMark,
        bars: List<Candle>,
        ai: AiEvalResult?,
    ): Pair<SignalMark, AiEvalResult?> {
        if (!s.signalReverseEnabled) return mark to ai
        // 阈值：优先 signalMinPredictPct；为 0 时用默认 50（开启逆转就必须有评判线）
        val thr = when {
            s.signalMinPredictPct > 0 -> s.signalMinPredictPct
            else -> s.signalReverseBelowPct.coerceIn(35.0, 70.0).let { if (it <= 0) 50.0 else it }
        }
        val algoScore = localSignalScorePct(bars, mark.side)
        val aiWr = ai?.winRatePct
        val useAi = s.hibt.aiEvaluate && aiWr != null
        // AI 可用：AI 为主、算法为辅（融合），更稳；AI 不可用：纯算法
        val decisionScore = when {
            useAi -> (aiWr!! * 0.72 + algoScore * 0.28).coerceIn(5.0, 95.0)
            else -> algoScore
        }
        val srcLabel = if (useAi) "AI+算法" else "算法"
        if (decisionScore + 1e-9 >= thr) {
            val summary = if (useAi) {
                "评估通过 ${mark.side} ${"%.0f".format(decisionScore)}%≥${"%.0f".format(thr)}% " +
                    "(AI${"%.0f".format(aiWr!!)} 算法${"%.0f".format(algoScore)})"
            } else {
                "算法评估 ${mark.side} 约${"%.0f".format(algoScore)}%（≥阈值${"%.0f".format(thr)}% 未逆转）"
            }
            val merged = listOfNotNull(summary, ai?.summary?.takeIf { it.isNotBlank() }).joinToString(" | ")
            return mark to AiEvalResult(
                winRatePct = decisionScore,
                summary = merged.take(220),
                passThreshold = decisionScore + 1e-9 >= (if (s.hibt.aiEvaluate) s.hibt.aiMinWinRate else thr),
                thresholdPct = thr,
                error = ai?.error,
            )
        }
        // 低胜率 → 逆转方向，做反手
        val revSide = if (mark.side == "B") "S" else "B"
        val revScore = (100.0 - decisionScore).coerceIn(8.0, 92.0)
        val orderThr = if (s.hibt.aiEvaluate) s.hibt.aiMinWinRate else thr
        val baseSummary =
            "逆转[$srcLabel]: 原${mark.side}${("%.0f".format(decisionScore))}%<${"%.0f".format(thr)}% → " +
                "${revSide} ${"%.0f".format(revScore)}%"
        val mergedSummary = listOfNotNull(
            baseSummary,
            ai?.summary?.takeIf { it.isNotBlank() }?.let { "原评:$it" },
        ).joinToString(" | ")
        val newAi = AiEvalResult(
            winRatePct = revScore,
            summary = mergedSummary.take(240),
            passThreshold = revScore + 1e-9 >= orderThr,
            thresholdPct = orderThr,
            error = ai?.error,
        )
        val newMark = mark.copy(
            side = revSide,
            tag = listOf(mark.tag, "rev").filter { it.isNotBlank() }.joinToString("|"),
        )
        HibtWebSession.appendLog(
            "信号评估逆转 ${mark.side}→$revSide ${"%.0f".format(decisionScore)}%→${"%.0f".format(revScore)}% thr=$thr ($srcLabel)",
        )
        return newMark to newAi
    }

    /**
     * AI 评估：根据该周期行情 K 线估计「本信号方向在对应交易时间段」的胜率。
     * 与本地回测总胜率解耦；无 Key / 调用失败时不把总胜率当作 AI 结果。
     */
    suspend fun evaluateSignal(
        s: AppSettings,
        m: SignalMark,
        interval: String,
        barData: List<Candle>,
        hist: Double = stats.winRate * 100,
        tradeCount: Int = stats.trades,
    ): AiEvalResult {
        val h = s.hibt
        val dir = if (m.side == "B") "买入/看涨" else "卖出/看跌"
        val threshold = h.aiMinWinRate
        if (s.llmApiKey.isBlank()) {
            return AiEvalResult(
                winRatePct = null,
                summary = "未配置 LLM Key，无法做行情 AI 评估（不会用回测总胜率冒充）",
                passThreshold = false,
                thresholdPct = threshold,
                error = "no_llm_key",
            )
        }
        if (barData.size < 10) {
            return AiEvalResult(
                winRatePct = null,
                summary = "该周期 K 线不足，无法评估",
                passThreshold = false,
                thresholdPct = threshold,
                error = "insufficient_bars",
            )
        }
        return try {
            val maxBars = s.llmEvalMaxBars.coerceIn(6, 48)
            val market = buildSignalMarketBrief(s.symbol, interval, barData, m, maxBars = maxBars)
            val sys = (
                "你是加密事件合约信号评估助手。" +
                    "仅根据提供的行情K线与信号，估计该信号方向在本交易周期内获胜的概率(0-100)。" +
                    "必须基于K线结构（趋势、动量、区间位置、最近收阳/收阴）独立判断，" +
                    "禁止把本地回测总胜率直接当答案，禁止总是输出接近50或固定数字。" +
                    "第一行严格输出 WINRATE:数字 ，随后1-3句中文理由。"
            )
            val user = (
                market +
                    "\n【信号】方向: " + dir + " (" + m.side + ") 信号价: " + m.price +
                    "\n【交易周期】" + interval +
                    "\n【参考-本地回测总胜率】" + "%.1f".format(hist) + "% / " + tradeCount + "笔（勿直接照抄）" +
                    "\n【程序阈值】" + "%.1f".format(threshold) + "%（你只需输出WINRATE，是否达阈值由程序判断）"
            )
            val ans = llm.chat(
                s.llmBaseUrl, s.llmApiKey, s.llmModel, sys, user, s.llmTimeoutSec,
                maxTokens = s.llmMaxTokens.coerceIn(64, 2048),
                temperature = s.llmTemperature.toDouble().coerceIn(0.0, 2.0),
                thinkingEnabled = s.llmThinkingEnabled,
            )
            val winEst = parseWinRate(ans, avoidEcho = hist)
            if (winEst == null) {
                return@evaluateSignal AiEvalResult(
                    winRatePct = null,
                    summary = "AI 未返回可解析的 WINRATE: " + ans.take(100),
                    passThreshold = false,
                    thresholdPct = threshold,
                    error = "parse_fail",
                )
            }
            val reason = ans.lines()
                .filter { !it.uppercase().contains("WINRATE") }
                .joinToString(" ")
                .trim()
                .ifBlank { ans.take(120) }
            val pass = winEst >= threshold
            // 融合第三腿：AI 胜率映射为「看多概率」缓存
            runCatching {
                val sc = (winEst / 100.0).coerceIn(0.05, 0.95)
                val onlineProb = if (m.side == "B") sc else (1.0 - sc)
                ModelEngine.putOnlineScore(onlineProb)
            }
            AiEvalResult(
                winRatePct = winEst,
                summary = reason.take(180),
                passThreshold = pass,
                thresholdPct = threshold,
            )
        } catch (e: Exception) {
            AiEvalResult(
                winRatePct = null,
                summary = "AI 调用失败: " + (e.message ?: "unknown"),
                passThreshold = false,
                thresholdPct = threshold,
                error = e.message,
            )
        }
    }

    private fun buildSignalMarketBrief(
        symbol: String,
        interval: String,
        barData: List<Candle>,
        m: SignalMark,
        maxBars: Int = 40,
    ): String {
        val n = minOf(maxBars.coerceIn(6, 48), barData.size)
        val bars = barData.takeLast(n)
        val last = bars.last()
        val hi = bars.maxOf { it.high }
        val lo = bars.minOf { it.low }
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("【行情】" + symbol + " 周期=" + interval + " 近" + bars.size + "根")
        sb.appendLine(
            "最新: " + fmt.format(java.util.Date(last.openTime)) +
                " O=" + "%.4f".format(last.open) +
                " H=" + "%.4f".format(last.high) +
                " L=" + "%.4f".format(last.low) +
                " C=" + "%.4f".format(last.close),
        )
        sb.appendLine("近端区间高=" + "%.4f".format(hi) + " 低=" + "%.4f".format(lo))
        sb.appendLine("信号时间: " + fmt.format(java.util.Date(m.openTime)))
        sb.appendLine("【K线 time,O,H,L,C】")
        val step = if (bars.size <= 24) 1 else (bars.size + 23) / 24
        var i = 0
        while (i < bars.size) {
            val c = bars[i]
            sb.appendLine(
                fmt.format(java.util.Date(c.openTime)) + "," +
                    "%.4f".format(c.open) + "," + "%.4f".format(c.high) + "," +
                    "%.4f".format(c.low) + "," + "%.4f".format(c.close),
            )
            i += step
        }
        return sb.toString()
    }

    private fun parseWinRate(text: String, avoidEcho: Double? = null): Double? {
        val primary = Regex("WINRATE\\s*[:=：]\\s*(\\d{1,3}(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
        primary.find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { v ->
            if (v in 0.0..100.0) return v
        }
        val pct = Regex("(\\d{1,3}(?:\\.\\d+)?)\\s*%")
        val candidates = pct.findAll(text).mapNotNull { it.groupValues[1].toDoubleOrNull() }
            .filter { it in 0.0..100.0 }
            .toList()
        if (candidates.isEmpty()) return null
        if (avoidEcho != null) {
            val filtered = candidates.filter { kotlin.math.abs(it - avoidEcho) > 0.15 }
            if (filtered.isNotEmpty()) return filtered.first()
        }
        return candidates.firstOrNull()
    }

    /**
     * 行情页选中周期 → 事件合约 timeUnit（分钟）。
     * 支持 3m/5m/10m/30m/1h；下单 timeUnit 与周期分钟数对齐（平台若不支持 3 会在下单结果中体现）。
     */
    private fun eventTimeUnitMinutes(intervalCode: String): Int {
        return when (intervalCode.trim().lowercase()) {
            "3m" -> 3
            "5m" -> 5
            "10m" -> 10
            "15m" -> 15
            "30m" -> 30
            "1h", "60m" -> 60
            "1m" -> 5 // 信号用 1m K 线时，合约仍按下单页/默认 5m，避免误开 1 分钟不存在的档
            else -> Interval.from(intervalCode).timeUnit.let { u ->
                if (u in setOf(3, 5, 10, 15, 30, 60)) u else 5
            }
        }
    }

    /**
     * 大单边行情防追单：近 N 根 1m K 几乎同向且涨跌占窗口波幅主导时，
     * 禁止继续同向自动下单（避免死硬追涨杀跌）。
     */
    private fun isOneSidedChase(bars: List<Candle>, side: String, barCount: Int): Boolean {
        val n = barCount.coerceIn(4, 20)
        if (bars.size < n) return false
        val win = bars.takeLast(n)
        val ups = win.count { it.close > it.open }
        val downs = win.count { it.close < it.open }
        val first = win.first().open
        val last = win.last().close
        val move = last - first
        val range = (win.maxOf { it.high } - win.minOf { it.low }).coerceAtLeast(1e-12)
        val dominance = kotlin.math.abs(move) / range
        // 至少约 80% K 线同向，且净位移占窗口高低波幅 >= 55%
        val strongUp = ups >= (n * 4 / 5) && move > 0 && dominance >= 0.55
        val strongDown = downs >= (n * 4 / 5) && move < 0 && dominance >= 0.55
        return when (side) {
            "B" -> strongUp   // 已大涨还买涨 = 追多
            "S" -> strongDown // 已大跌还买跌 = 追空
            else -> false
        }
    }




    /**
     * 实时模拟开仓：
     * - 周期对齐仅用于确定 entryTime / expiryTime
     * - 开仓价、平仓价一律走数据服务 priceAt(时刻)
     */
    /**
     * 信号预测分(%)：优先 AI 胜率；否则该周期回测胜率；再否则策略持久化评估胜率。
     */
    fun signalPredictPct(
        ai: AiEvalResult?,
        intervalWinRatePct: Double,
        intervalTrades: Int,
        strategyLastWinRatePct: Double = -1.0,
    ): Double? {
        ai?.winRatePct?.let { return it }
        if (intervalTrades > 0) return intervalWinRatePct
        if (strategyLastWinRatePct >= 0) return strategyLastWinRatePct
        return null
    }

    /**
     * 是否达到「信号预测最低阈值」；min<=0 表示不限制。
     * 已评估逆转（tag 含 rev）的信号直接放行：低胜率已改做反手，不再二次过滤。
     */
    fun passesSignalMinPredict(
        s: AppSettings,
        ai: AiEvalResult?,
        intervalWinRatePct: Double = 0.0,
        intervalTrades: Int = 0,
        mark: SignalMark? = null,
    ): Boolean {
        val min = s.signalMinPredictPct
        if (min <= 0) return true
        if (s.signalReverseEnabled && mark?.tag?.contains("rev") == true) return true
        val pred = signalPredictPct(
            ai, intervalWinRatePct, intervalTrades,
            enabledStrategy()?.lastWinRatePct ?: -1.0,
        ) ?: return true // 无可用预测时不拦死
        return pred + 1e-9 >= min
    }

    private suspend fun maybeLiveSim(
        s: AppSettings,
        m: SignalMark,
        ai: AiEvalResult?,
        intervalCode: String,
        barData: List<Candle>,
        source: String = "",
        intervalWinRatePct: Double = 0.0,
        intervalTrades: Int = 0,
    ) {
        if (!s.liveSimEnabled) {
            HibtWebSession.appendLog("模拟跳过: 实时模拟未开启 ${m.side} $intervalCode")
            return
        }
        // 与通知同一套预测阈值（不再额外要求 AI passThreshold，避免「有通知无持仓」）
        // AI 开且 signalMinPredictPct=0 时：改用 aiMinWinRate 作为模拟门槛，与下单阈值对齐可选
        val minPred = when {
            s.signalMinPredictPct > 0 -> s.signalMinPredictPct
            s.hibt.aiEvaluate -> 0.0 // 0=不额外拦；若要跟 AI 阈值一致可改为 s.hibt.aiMinWinRate
            else -> 0.0
        }
        // 逆转信号已按阈值做反手，不再因原方向低分被拦截
        if (minPred > 0 && "rev" !in m.tag) {
            val pred = signalPredictPct(
                ai, intervalWinRatePct, intervalTrades,
                enabledStrategy()?.lastWinRatePct ?: -1.0,
            )
            if (pred != null && pred + 1e-9 < minPred) {
                HibtWebSession.appendLog(
                    "模拟跳过: ${m.side} $intervalCode 预测${"%.1f".format(pred)}% < 阈值${minPred}%",
                )
                return
            }
        }
        if (barData.isEmpty()) {
            HibtWebSession.appendLog("模拟跳过: ${m.side} $intervalCode K线为空")
            return
        }

        val ivMs = intervalMs(intervalCode)
        val signalIdx = barData.indexOfLast { it.openTime <= m.openTime }
        if (signalIdx < 0) {
            HibtWebSession.appendLog(
                "模拟跳过: ${m.side} $intervalCode 信号时点未落在${intervalCode}K线内 t=${m.openTime}",
            )
            return
        }
        // 实时盘：成交时刻 = 当前时刻；价格 = 当前 ticker/1s/成交价（禁止用信号K收盘冒充）
        val now = System.currentTimeMillis()
        val entryTime = now
        val expiryTime = entryTime + ivMs
        val srcTag = source.ifBlank { "sig" }
        val posKey = "${s.symbol}|$intervalCode|$entryTime|${m.side}|$srcTag"
        if (posKey in liveSimKeys || pendingLiveSims.containsKey(posKey)) return

        // 开仓价 = 当前时刻市价（ticker/book/1s/成交），禁止信号K收盘、禁止 m.price
        val entryPrice = try {
            binance.priceNow(s.symbol)
        } catch (e: Exception) {
            HibtWebSession.appendLog("模拟开仓取价失败(Binance实时): ${e.message}")
            null
        }
        if (entryPrice == null || entryPrice <= 0) {
            HibtWebSession.appendLog(
                "模拟开仓失败 ${m.side} $intervalCode: 无当前市价，已拒绝用K线价冒充 t=$entryTime",
            )
            return
        }

        pendingLiveSims[posKey] = PendingLiveSim(
            key = posKey,
            symbol = s.symbol,
            interval = intervalCode,
            side = m.side,
            signalTime = m.openTime,
            entryTime = entryTime,
            entryPrice = entryPrice,
            source = srcTag,
        )
        savePendingToDisk()
        bumpLiveSim()
        HibtWebSession.appendLog(
            "模拟开仓 [${srcTag}] ${m.side} $intervalCode @${"%.4f".format(entryPrice)}(实时) " +
                "t=$entryTime 到期=$expiryTime · 持仓${pendingLiveSims.size}",
        )
        settlePendingLiveSims(s, intervalCode)
    }

    /**
     * 平仓：仅当 now >= 到期时间，用数据服务取「到期时刻」价格结算。
     */
    private suspend fun settlePendingLiveSims(
        s: AppSettings,
        intervalCode: String,
    ) {
        val ivMs = intervalMs(intervalCode)
        val now = System.currentTimeMillis()
        val toClose = pendingLiveSims.values.filter {
            it.interval == intervalCode && it.symbol == s.symbol
        }
        for (p in toClose) {
            val expiry = p.entryTime + ivMs
            if (now < expiry) continue // 未到期

            // 平仓价 = 到期时刻的秒级成交价；取不到则暂缓，绝不写当前价/K线收盘冒充
            val exitPrice = try {
                binance.priceAtLive(s.symbol, expiry)
            } catch (e: Exception) {
                HibtWebSession.appendLog("模拟平仓取价失败(Binance实时): ${e.message}")
                null
            }
            if (exitPrice == null || exitPrice <= 0) {
                HibtWebSession.appendLog(
                    "模拟平仓暂缓 ${p.side} ${p.interval}: 等待到期秒级价 t=$expiry now=$now",
                )
                continue
            }
            val long = p.side == "B"
            val pnl = if (long) (exitPrice - p.entryPrice) / p.entryPrice * 100
            else (p.entryPrice - exitPrice) / p.entryPrice * 100
            val win = pnl > 1e-9
            val trade = SimTrade(
                id = java.util.UUID.randomUUID().toString(),
                symbol = p.symbol,
                interval = p.interval,
                side = p.side,
                entryTime = p.entryTime,
                entryPrice = p.entryPrice,
                exitTime = expiry,
                exitPrice = exitPrice,
                pnlPct = pnl,
                win = win,
                source = p.source,
            )
            liveSimKeys.add(p.key)
            pendingLiveSims.remove(p.key)
            liveSimTrades = (liveSimTrades + trade).takeLast(200)
            liveSimStats = statsOf(liveSimTrades)
            saveLiveSimToDisk()
            savePendingToDisk()
            bumpLiveSim()
            HibtWebSession.appendLog(
                "模拟平仓 [${p.source}] ${p.side} ${p.interval} " +
                    "entry=${"%.4f".format(p.entryPrice)} exit=${"%.4f".format(exitPrice)} @t=$expiry " +
                    "pnl=${"%.3f".format(pnl)}% ${if (win) "盈" else "亏"} · " +
                    "持仓${pendingLiveSims.size} 累计${liveSimStats.trades}笔 胜率${"%.1f".format(liveSimStats.winRate * 100)}%",
            )
        }
    }

    /** 胜率过低或连亏 → 自动 LLM 调优当前启用策略 */
    private suspend fun maybeAutoRetune(s: AppSettings) {
        if (!s.liveSimAutoRetune || !s.liveSimEnabled) return
        if (retuneInProgress) return
        if (System.currentTimeMillis() - lastAutoRetuneAt < 15 * 60_000L) return
        // 自动调优优先看「本轮实时」胜率（调参后新生信号）；样本不足再用综合
        val sessionSt = sessionStats(s.interval)
        val st = if (sessionSt.trades >= s.liveSimMinTradesBeforeRetune) sessionSt else unifiedStats(s.interval)
        if (st.trades < s.liveSimMinTradesBeforeRetune.coerceAtLeast(3)) return
        val consec = consecutiveLosses(allClosedSimTrades(s.interval))
        val wrPct = st.winRate * 100
        val lowWr = wrPct < s.liveSimMinWinRatePct
        val tooManyLoss = consec >= s.liveSimMaxConsecutiveLosses.coerceIn(2, 10)
        if (!lowWr && !tooManyLoss) return
        val en = enabledStrategy() ?: return
        retuneInProgress = true
        lastAutoRetuneAt = System.currentTimeMillis()
        val reason = buildString {
            if (lowWr) append("${s.interval}综合胜率${"%.1f".format(wrPct)}%<${s.liveSimMinWinRatePct}% ")
            if (tooManyLoss) append("${s.interval}连亏${consec}笔 ")
        }
        HibtWebSession.appendLog(">>> 自动调优触发: $reason · 策略「${en.title}」 kind=${en.kind}")
        try {
            if (en.kind == StrategyKind.MODEL) {
                // 模型：本地重训权重 + 校准参数（不依赖 LLM）
                Notify.orderResult(
                    appCtx, ok = true, dryRun = true,
                    message = "模型自动重训+校准中：$reason",
                    sideLabel = "模型调优", amount = null, timeUnit = null,
                )
                trainModelStrategy(en.id, epochs = 45).fold(
                    onSuccess = {
                        HibtWebSession.appendLog("<<< 模型自动调优完成: ${it.take(160)}")
                        Notify.orderResult(
                            appCtx, ok = true, dryRun = true,
                            message = "模型调优完成 ${it.take(80)}",
                            sideLabel = "模型调优", amount = null, timeUnit = null,
                        )
                    },
                    onFailure = {
                        HibtWebSession.appendLog("<<< 模型自动调优失败: ${it.message}")
                    },
                )
            } else {
                if (s.llmApiKey.isBlank()) {
                    HibtWebSession.appendLog("<<< 自动调优跳过: 非MODEL策略需要 LLM Key")
                    return
                }
                Notify.orderResult(
                    appCtx, ok = true, dryRun = true,
                    message = "策略自动调优中：$reason",
                    sideLabel = "LLM调优", amount = null, timeUnit = null,
                )
                val goal = buildString {
                    append("根据行情页综合模拟仓表现自动调优（历史回测+1m确认实时+周期原生实时）。")
                    append("当前模拟${st.trades}笔 胜率${"%.1f".format(wrPct)}% 连亏$consec。")
                    append("目标：提高胜率、减少噪声信号，轮次4，目标胜率${"%.0f".format(s.liveSimMinWinRatePct.coerceAtLeast(50.0))}%，最少12笔。")
                    when (en.kind) {
                        StrategyKind.ALGO ->
                            append("当前算法 ${en.algoId} 参数 ${en.algoParams}。请直接改 algoParams。")
                        StrategyKind.MODEL ->
                            append("当前为 MODEL，请提高 threshold/cooldown/minEdge，禁止降低阈值导致信号过密。")
                        else ->
                            append("当前为指标规则，可改为 ALGO 或收紧买卖阈值。")
                    }
                }
                optimizeStrategyWithLlm(
                    baseId = en.id,
                    rounds = 4,
                    userGoal = goal,
                    minWinRatePct = s.liveSimMinWinRatePct.coerceAtLeast(50.0),
                    minTrades = 12,
                ).fold(
                    onSuccess = {
                        HibtWebSession.appendLog(
                            "<<< 自动调优完成 胜率${"%.1f".format(it.winRate * 100)}% ${it.trades}笔",
                        )
                        Notify.orderResult(
                            appCtx, ok = true, dryRun = true,
                            message = "调优完成 回测胜率${"%.1f".format(it.winRate * 100)}% ${it.trades}笔",
                            sideLabel = "LLM调优", amount = null, timeUnit = null,
                        )
                    },
                    onFailure = {
                        HibtWebSession.appendLog("<<< 自动调优失败: ${it.message}")
                    },
                )
            }
        } finally {
            retuneInProgress = false
        }
    }


    /** 下单金额：配置无效(≤0/<2)时回退 3，避免日志/实盘出现 amount=0 */
    private fun resolveOrderAmount(h: HibtSettings): Double {
        val a = h.defaultAmount
        return when {
            a >= 2.0 -> a
            a > 0 -> a.coerceAtLeast(2.0)
            else -> 3.0
        }
    }

    private suspend fun maybeAutoOrder(
        s: AppSettings,
        m: SignalMark,
        ai: AiEvalResult?,
        intervalCode: String,
    ) {
        val h = s.hibt
        // 真实自动下单：autoTrade + aiEvaluate + passThreshold + !dryRun + WebView
        if (!h.autoTrade) return
        if (!h.aiEvaluate) {
            HibtWebSession.appendLog(
                "跳过下单: AI评估未开 ${s.symbol} ${m.side} $intervalCode",
            )
            return
        }
        if (ai == null) {
            HibtWebSession.appendLog(
                "跳过下单: 无AI结果(超时/失败) ${s.symbol} ${m.side} $intervalCode",
            )
            return
        }
        if (ai.winRatePct == null || ai.passThreshold != true) {
            HibtWebSession.appendLog(
                "跳过下单: 未达阈值 ai=${ai.winRatePct} 阈=${ai.thresholdPct} " +
                    "pass=${ai.passThreshold} ${m.side} $intervalCode",
            )
            return
        }
        val unit = eventTimeUnitMinutes(intervalCode)
        val key = "${s.symbol}|${m.side}|${m.openTime}|${unit}"
        synchronized(placeLock) {
            if (!placedOrderKeys.add(key)) {
                HibtWebSession.appendLog("跳过下单: 同信号已处理过 $key")
                return
            }
        }
        val orderAmt = resolveOrderAmount(h)
        if (h.defaultAmount < 2.0) {
            HibtWebSession.appendLog("配置金额无效(${h.defaultAmount})，已改用 $orderAmt 并写回设置")
            saveSettings(s.copy(hibt = h.copy(defaultAmount = orderAmt)))
        }
        val mode = if (h.dryRun) "DRY-RUN模拟" else "真实下单"
        val triggerMsg =
            ">>> 触发自动下单[$mode] ${s.symbol} ${m.side} tu=${unit}m iv=$intervalCode " +
                "ai=${ai.winRatePct}%≥${ai.thresholdPct}% amt=$orderAmt"
        HibtWebSession.appendLog(triggerMsg)
        // 触发即通知，避免 WebView 卡住时用户完全无感知
        Notify.orderResult(
            appCtx,
            ok = true,
            dryRun = h.dryRun,
            message = if (h.dryRun) {
                "AI达阈值，Dry-Run 模拟中（不会真实成交）"
            } else {
                "AI达阈值，正在提交下单… 请保持 WebView 已登录并锁定合约页"
            },
            sideLabel = if (m.side == "B") "买涨 B" else "买跌 S",
            amount = orderAmt,
            timeUnit = unit,
        )
        val result = try {
            placePreferWeb(
                directionUp = m.side == "B",
                amount = orderAmt,
                symbol = s.symbol,
                timeUnit = unit,
                cfg = h,
            )
        } catch (e: Exception) {
            HibtWebSession.appendLog("自动下单异常: ${e.message}")
            HibtClient.OrderResult(false, "异常: ${e.message}", dryRun = h.dryRun, raw = e.message)
        }
        HibtWebSession.appendLog(
            "<<< 自动下单结果 ok=${result.ok} dry=${result.dryRun} ${result.message.take(200)}",
        )
        // 结果再通知一次（覆盖“正在提交”）
        Notify.orderResult(
            appCtx,
            ok = result.ok,
            dryRun = result.dryRun,
            message = result.message,
            sideLabel = if (m.side == "B") "买涨 B" else "买跌 S",
            amount = orderAmt,
            timeUnit = unit,
        )
        if (result.dryRun || !result.ok) {
            placedOrderKeys.remove(key)
        }
    }

    /**
     * 统一只走 WebView 下单，禁止原生时间戳 v / 直连接口下单（避免登录失效与错误 v）。
     */
    private suspend fun placePreferWeb(
        directionUp: Boolean,
        amount: Double,
        symbol: String,
        timeUnit: Int,
        cfg: HibtSettings,
    ): HibtClient.OrderResult {
        val safeAmount = if (amount >= 2.0) amount else resolveOrderAmount(cfg)
        if (safeAmount != amount) {
            HibtWebSession.appendLog("placePreferWeb 金额修正 $amount → $safeAmount")
        }
        // 勿把「无 WebView」误标成 dryRun=true（用户设置可能是实盘）
        if (HibtWebSession.peek() == null) {
            HibtWebSession.appendLog("placePreferWeb: WebView=null，尝试 ensureAlive 重建")
            HibtWebSession.ensureAlive(appCtx)
        }
        if (HibtWebSession.peek() == null) {
            val msg =
                "【WebView 未启动】请先在下单页打开 WebView 登录，进入事件合约并「锁定下单页」，" +
                    "再点「隐藏(保活)」。不要点「停止 WebView」。当前 dryRun=${cfg.dryRun}"
            Notify.orderResult(
                appCtx, ok = false, dryRun = cfg.dryRun, message = msg,
                sideLabel = if (directionUp) "买涨" else "买跌",
                amount = safeAmount, timeUnit = timeUnit,
            )
            return HibtClient.OrderResult(false, msg, dryRun = cfg.dryRun, raw = msg)
        }
        // 自动场景超时过长易“只见触发不见结果”；上限 35s，仍可用设置项但不超过 45
        val to = cfg.placeTimeoutSec.coerceIn(12, 45).coerceAtMost(35)
        HibtWebSession.appendLog("placePreferWeb 开始 dry=${cfg.dryRun} tu=$timeUnit to=${to}s peek=${HibtWebSession.peek()!=null}")
        val outcome = try {
            HibtWebSession.placeOrder(
                directionUp = directionUp,
                amount = safeAmount,
                symbol = symbol,
                timeUnit = timeUnit,
                dryRun = cfg.dryRun,
                timeoutSec = to,
                apiFallback = cfg.apiFallbackEnabled,
            )
        } catch (e: Exception) {
            HibtWebSession.appendLog("placeOrder异常: ${e.message}")
            null
        } ?: HibtWebSession.PlaceOutcome(
            false,
            "WebView 无响应/超时，请打开 WebView 登录并「锁定当前为下单页」后重试",
            cfg.dryRun,
        )
        val result = HibtClient.OrderResult(
            ok = outcome.ok,
            message = "[WebView] ${outcome.message}",
            dryRun = outcome.dryRun,
            raw = outcome.message,
        )
        HibtWebSession.appendLog(
            "placePreferWeb ok=${result.ok} dry=${result.dryRun} ${result.message.take(160)}"
        )
        // 真实下单或失败都通知；Dry-Run 也通知一条便于确认走的是 WebView
        Notify.orderResult(
            appCtx,
            ok = result.ok,
            dryRun = result.dryRun,
            message = result.message,
            sideLabel = if (directionUp) "买涨 B" else "买跌 S",
            amount = safeAmount,
            timeUnit = timeUnit,
        )
        return result
    }

    suspend fun hibtTest() = hibt.testConnectivity(settings().hibt)

    suspend fun hibtPlace(up: Boolean, amount: Double? = null, intervalCode: String? = null): HibtClient.OrderResult {
        val s = settings()
        val iv = intervalCode
            ?: s.hibt.autoIntervals.firstOrNull()
            ?: s.interval
        val unit = eventTimeUnitMinutes(iv)
        val amt = resolveOrderAmount(s.hibt.copy(defaultAmount = amount ?: s.hibt.defaultAmount))
        if ((amount ?: s.hibt.defaultAmount) < 2.0) {
            HibtWebSession.appendLog(
                "下单金额修正: 配置=${amount ?: s.hibt.defaultAmount} → 使用 $amt",
            )
        }
        return placePreferWeb(up, amt, s.symbol, unit, s.hibt)
    }

    /** Chat 指令：策略/指标/斐波那契 */
    suspend fun handleChatCommand(user: String): String? {
        val t = user.trim()
        when {
            t.startsWith("/fib") || t.contains("斐波那契") -> {
                if (candles.size < 20) return "K 线不足，无法绘制斐波那契"
                val win = candles.takeLast(50)
                val hi = win.maxOf { it.high }
                val lo = win.minOf { it.low }
                addFibOverlay(lo, hi)
                return "已添加临时斐波那契（${"%.1f".format(lo)} ~ ${"%.1f".format(hi)}），见行情图。发送「清除绘图」可删除。"
            }
            t.contains("清除绘图") || t == "/clear_overlay" -> {
                clearOverlays()
                return "已清除临时绘图"
            }
            t.startsWith("/ma") || t.matches(Regex("""打开\s*MA\s*\d+""", RegexOption.IGNORE_CASE)) -> {
                val p = Regex("""\d+""").find(t)?.value?.toIntOrNull() ?: 20
                toggleChartIndicator("MA$p", p, true)
                return "已开启图表指标 MA$p（设置里可改周期）"
            }
            t.contains("列出策略") || t == "/strategies" -> {
                return strategies().joinToString("\n") { "${if (it.enabled) "●" else "○"} ${it.title} (${it.id.take(6)})" }
                    .ifBlank { "暂无策略" }
            }
            t.startsWith("启用策略") || t.startsWith("/enable ") -> {
                val name = t.removePrefix("启用策略").removePrefix("/enable").trim()
                val list = strategies().map { it.copy(enabled = it.title.contains(name) || it.id.startsWith(name)) }
                if (list.none { it.enabled }) return "未找到策略: $name"
                saveStrategies(list)
                return "已启用匹配「$name」的策略"
            }
            t.startsWith("添加策略") || t.startsWith("/add_strategy") -> {
                val title = t.substringAfter("：").substringAfter(":").ifBlank { "Chat策略${strategies().size + 1}" }
                val cfg = StrategyConfig(UUID.randomUUID().toString(), title.trim(), false)
                saveStrategies(strategies() + cfg)
                return "已添加策略「${cfg.title}」，请到策略页启用并编辑条件。"
            }
        }
        return null
    }

    private fun toggleChartIndicator(name: String, period: Int, enabled: Boolean) {
        val s = settings()
        val id = name.lowercase()
        val exists = s.chartIndicators.any { it.id == id || it.name.equals(name, true) }
        val list = if (exists) {
            s.chartIndicators.map {
                if (it.id == id || it.name.equals(name, true)) it.copy(enabled = enabled, period = period)
                else it
            }
        } else {
            s.chartIndicators + ChartIndicatorPref(id, name, enabled, period)
        }
        saveSettings(s.copy(chartIndicators = list))
    }

    /**
     * 将最近 [n] 根 K 线整理成文本，供 LLM 分析（控制长度避免超上下文）。
     */
    fun buildMarketContext(n: Int = 30): String {
        val s = settings()
        val count = n.coerceIn(5, 120)
        if (candles.isEmpty()) {
            return "当前无K线数据，请先在行情页刷新。"
        }
        val bars = candles.takeLast(count)
        val first = bars.first()
        val last = bars.last()
        val hi = bars.maxOf { it.high }
        val lo = bars.minOf { it.low }
        val chg = last.close - first.open
        val chgPct = if (first.open != 0.0) chg / first.open * 100 else 0.0
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        val sb = StringBuilder()
        sb.appendLine("【行情摘要】")
        sb.appendLine("品种: ${s.symbol}  周期: ${s.interval}")
        sb.appendLine("样本: 最近 ${bars.size} 根K线（共缓存 ${candles.size}）")
        sb.appendLine("区间: ${fmt.format(java.util.Date(first.openTime))} ~ ${fmt.format(java.util.Date(last.openTime))}")
        sb.appendLine("开:${"%.4f".format(first.open)} 最新收:${"%.4f".format(last.close)}")
        sb.appendLine("区间高:${"%.4f".format(hi)} 区间低:${"%.4f".format(lo)}")
        sb.appendLine("区间涨跌: ${"%.4f".format(chg)} (${"%+.2f".format(chgPct)}%)")
        if (stats.trades > 0) {
            sb.appendLine("本地模拟: ${stats.trades}笔 胜率 ${"%.1f".format(stats.winRate * 100)}%")
        }
        sb.appendLine("【K线明细 time,O,H,L,C】")
        // 过长时抽样：头尾多、中间抽稀
        val lines = if (bars.size <= 40) {
            bars
        } else {
            val head = bars.take(12)
            val tail = bars.takeLast(12)
            val mid = bars.drop(12).dropLast(12)
            val step = (mid.size / 16).coerceAtLeast(1)
            head + mid.filterIndexed { i, _ -> i % step == 0 }.take(16) + tail
        }
        for (c in lines) {
            sb.appendLine(
                "${fmt.format(java.util.Date(c.openTime))}," +
                    "${"%.4f".format(c.open)},${"%.4f".format(c.high)}," +
                    "${"%.4f".format(c.low)},${"%.4f".format(c.close)}",
            )
        }
        if (lines.size < bars.size) {
            sb.appendLine("（中间已抽样，共输出 ${lines.size}/${bars.size} 根）")
        }
        return sb.toString()
    }

    /**
     * @param attachMarketBars 若 >0，将最近 N 根行情附到 user 消息供分析
     */
    suspend fun chat(user: String, attachMarketBars: Int = 0): String {
        handleChatCommand(user)?.let { return it }
        val s = settings()
        val market = if (attachMarketBars > 0) buildMarketContext(attachMarketBars) else ""
        val sys = """
            你是手机端 Crypto Agent 助手，擅长加密行情与事件合约思路分析。
            当前: ${s.symbol} ${s.interval}, 本地K线缓存 ${candles.size} 根, 模拟 ${stats.trades} 笔, 胜率 ${"%.1f".format(stats.winRate * 100)}%.
            若用户消息附带【行情摘要】与K线明细，请据此分析趋势、支撑阻力、波动与风险，用简洁中文；不要编造未给出的数据。
            本地命令仍可用: 斐波那契, 清除绘图, 打开MA20, 列出策略, 添加策略：名称
        """.trimIndent()
        val userPayload = if (market.isNotBlank()) {
            market + "\n\n" + "【用户问题】" + "\n" + user
        } else {
            user
        }
        return llm.chat(
            s.llmBaseUrl, s.llmApiKey, s.llmModel, sys, userPayload, s.llmTimeoutSec,
            maxTokens = maxOf(s.llmMaxTokens, 256).coerceIn(64, 2048),
            temperature = s.llmTemperature.toDouble().coerceIn(0.0, 1.5),
            thinkingEnabled = s.llmThinkingEnabled,
        )
    }



    /**
     * LLM + 本地历史回测闭环优化策略。
     * @param baseId 非空则基于该策略优化并更新；空则生成新策略
     * @param rounds 与 LLM 迭代轮数（每轮：出策略 → 回测 → 反馈）
     */
    suspend fun optimizeStrategyWithLlm(
        baseId: String? = null,
        rounds: Int? = null,
        userGoal: String? = null,
        minWinRatePct: Double? = null,
        minTrades: Int? = null,
        onProgress: ((String) -> Unit)? = null,
    ): Result<StrategyOptimizeResult> = withContext(Dispatchers.IO) {
        val s = settings()
        val maxR = 8
        val effectiveRounds = (rounds ?: s.llmOptimizeRounds.coerceIn(1, maxR)).coerceIn(1, maxR)
        if (s.llmApiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("请先在设置中配置 LLM API Key"))
        }
        binance.updateBase(s.binanceBaseUrl)
        val barLimit = trainBarLimit(s)
        val bars = try {
            binance.fetch(
                s.symbol,
                Interval.from(s.interval),
                barLimit,
            )
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        if (bars.size < 100) {
            return@withContext Result.failure(
                IllegalStateException("历史K线不足(${bars.size})，样本外评估至少需要约100根，请在设置提高「训练/优化数据宽度」"),
            )
        }
        // 防过拟合：70% 训练搜参 / 30% 样本外验收
        val split = (bars.size * 0.70).toInt().coerceIn(60, bars.size - 30)
        val trainBars = bars.subList(0, split)
        val testBars = bars.subList(split, bars.size)
        fun measureOn(cfg: StrategyConfig, data: List<Candle>): Stats {
            val marks = StrategyEngine.signals(data, cfg)
            return EventSim.backtest(data, marks, s.symbol, s.interval).second
        }
        fun signalBS(cfg: StrategyConfig, data: List<Candle>): Pair<Int, Int> {
            val marks = StrategyEngine.signals(data, cfg)
            val b = marks.count { it.side == "B" }
            val sCnt = marks.count { it.side == "S" }
            return b to sCnt
        }
        fun fmtSig(cfg: StrategyConfig, data: List<Candle>): String {
            val (b, sCnt) = signalBS(cfg, data)
            return "信号买涨${b}/买跌${sCnt}"
        }
        val existing = strategies()
        val base = baseId?.let { id -> existing.find { it.id == id } }
        val createNew = base == null
        var bestCfg: StrategyConfig = base ?: StrategyConfig(
            id = java.util.UUID.randomUUID().toString(),
            title = "LLM策略-${s.interval}",
            enabled = false,
        )
        var bestWr = -1.0
        var bestTrades = 0
        var bestTrainWr = -1.0
        var bestTrainTrades = 0
        val log = StringBuilder()
        log.appendLine(
            "标的 ${s.symbol} 周期 ${s.interval} 总K=${bars.size} 训练=${trainBars.size} 样本外=${testBars.size} · 迭代 $effectiveRounds 轮",
        )
        log.appendLine("说明: 搜参看训练集，落盘胜率只看样本外；目标可设50~80；优先稀疏高质量信号，禁止同向扎堆")
        if (base != null) {
            val stTrain = measureOn(base, trainBars)
            val stTest = measureOn(base, testBars)
            bestWr = stTest.winRate
            bestTrades = stTest.trades
            bestTrainWr = stTrain.winRate
            bestTrainTrades = stTrain.trades
            log.appendLine(
                "基准「${base.title}」训练: ${stTrain.trades}笔/${"%.1f".format(stTrain.winRate * 100)}% · " +
                    "样本外: ${stTest.trades}笔/${"%.1f".format(stTest.winRate * 100)}%",
            )
            onProgress?.invoke("基准 样本外${"%.1f".format(stTest.winRate * 100)}%(${stTest.trades}笔)")
        }

        val goal = userGoal?.trim().orEmpty()
        val userTargetWr = minWinRatePct?.coerceIn(50.0, 80.0)
        // 用户可设 50~80；>72 仅警告不过拟合风险，不再强行压低目标
        val targetWr = userTargetWr
        if (minWinRatePct != null && minWinRatePct !in 50.0..80.0) {
            log.appendLine("目标胜率已限制在 50%~80%（输入 ${"%.0f".format(minWinRatePct)}%）")
        }
        if (userTargetWr != null && userTargetWr > 72.0) {
            log.appendLine(
                "提示: 目标 ${"%.0f".format(userTargetWr)}% 偏高，请以样本外为准；信号过密会被降权",
            )
        }
        // 样本外最少笔数：用户指定或按测试集长度推算（约每 15 根至少 1 笔）
        val targetTrades = (minTrades ?: (testBars.size / 15).coerceIn(8, 40)).let { n ->
            n.coerceAtLeast(8)
        }
        if (goal.isNotBlank()) {
            log.appendLine("用户需求: $goal")
            onProgress?.invoke("需求: ${goal.take(40)}")
        }
        if (userTargetWr != null) log.appendLine("用户目标胜率 ≥ ${"%.1f".format(userTargetWr)}%（范围50~80，看样本外）")
        if (targetWr != null) log.appendLine("内部目标胜率 ≥ ${"%.1f".format(targetWr)}%（样本外）")
        log.appendLine("样本外最少成交 ≥ $targetTrades 笔")
        onProgress?.invoke(
            buildString {
                append("训练 $effectiveRounds 轮")
                targetWr?.let { append(" · 胜率≥${"%.0f".format(it)}%") }
                append(" · ≥${targetTrades}笔")
            },
        )
        val lockKind = base?.kind
        var lastFeedback = buildString {
            if (goal.isNotBlank()) {
                appendLine("【用户明确需求——必须优先满足】")
                appendLine(goal)
            }
            if (lockKind == StrategyKind.RULES) {
                appendLine("【类型锁定】当前为 kind=RULES 指标规则策略，禁止改成 ALGO/MODEL。")
                appendLine("只能调整 buyRules/sellRules 的 indicator/op/value/period，保持 kind=\"RULES\"。")
                appendLine("JSON 必须含 buyRules 与 sellRules 非空数组。")
            } else if (lockKind == StrategyKind.MODEL) {
                appendLine("【类型锁定】当前为 kind=MODEL，禁止改成 RULES/ALGO；只改 modelParams。")
            } else if (lockKind == StrategyKind.ALGO) {
                appendLine("【类型锁定】当前为 kind=ALGO，禁止改成 RULES/MODEL；只改 algoId/algoParams。")
            } else if (goal.isNotBlank()) {
                appendLine("可优先 kind=ALGO（TREND_FOLLOW/PEARSON_TRIPLE/BREAKOUT/VOLUME_TREND/ER_TREND）。")
                appendLine("必须在 JSON 里给出可执行的 algoParams 或 buyRules/sellRules，禁止空参数；algoParams/modelParams 必须带齐默认键（如 PEARSON 必含 p1,p2,p3,window,minCorr）。")
            }
            if (targetWr != null || targetTrades != null) {
                appendLine("【训练约束——回测必须尽量达到】")
                targetWr?.let { appendLine("- 胜率 ≥ ${"%.1f".format(it)}%") }
                targetTrades?.let { appendLine("- 成交笔数 ≥ $it") }
                if (lockKind == StrategyKind.RULES) {
                    appendLine("未达标时请收紧或放宽指标阈值/周期，禁止更换策略类型。")
                } else {
                    appendLine("未达标时请调整 algoParams 或规则。")
                }
            }
            // 自动/手动调优都以统一模拟仓为实盘参考目标
            val us = unifiedStats(s.interval)
            if (us.trades > 0) {
                appendLine(
                    "【${s.interval}综合模拟仓】历史+实时共${us.trades}笔 胜率${"%.1f".format(us.winRate * 100)}% " +
                        "连亏${consecutiveLosses(allClosedSimTrades(s.interval))} —— 只优化该周期，勿混入其它周期。",
                )
            }
            if (base != null) {
                appendLine("当前策略JSON:")
                appendLine(strategyToJson(base))
                appendLine("历史回测样本: ${bestTrades}笔 胜率${"%.1f".format(bestWr * 100)}%。在锁定类型下提升表现。")
            } else if (goal.isBlank()) {
                appendLine("请从零设计事件合约策略；优先 ALGO 顺势/皮尔逊，高胜率且交易不宜过少。")
            } else {
                appendLine("请严格按用户需求从零设计策略 JSON。")
            }
        }

        val schema = """
三种策略 kind（优先 ALGO；也可 MODEL 小模型）:

0) kind=MODEL  可训练逻辑回归（少而准，禁止每根K都出信号）
modelId 固定 LOGREG_V1。
modelParams 必须偏严格：
- threshold: 0.62~0.72（越高信号越少越准，默认0.64）
- 本地模型可选 modelId: LOGREG_V1 | KALMAN_V1 | ENSEMBLE_V1 | REGIME_V1
- Kronos 等大模型请用 REMOTE_HTTP 接自建推理（手机无法直接跑 PyTorch Kronos）
- cooldown: 8~24（两次信号最少间隔K线数）
- minEdge: 0.03~0.08（额外边距，越大越稀）
- confirmBars: 1~2
- lookback: 3~8
禁止把 threshold 降到 0.55 以下或 cooldown 小于 6（会导致信号过密、胜率差）。
权重由 App 本地训练+校准，JSON 不要编造 modelWeights。
例: {"title":"LR高胜率","kind":"MODEL","modelId":"LOGREG_V1","modelParams":{"threshold":0.66,"cooldown":14,"minEdge":0.05,"confirmBars":1,"lookback":5},"modelNote":"少而准","buyRules":[],"sellRules":[]}

1) kind=ALGO  算法配置（推荐）
algoId 只能是:
- TREND_FOLLOW 顺势/单边: params fast,slow,consecutive,cooldown
- ER_TREND 效率比稀疏顺势(高胜率少开仓): fast,slow,erLen,minER,volMult,cooldown,rsiBuyMax,rsiSellMin,posMax,posMin
- VOLUME_TREND 量能单边顺势: fast,slow,volPeriod,volMult,macdConfirm,consecutive,biasFlipBars,minBodyPct,cooldown,chaseCooldown,allowChase
  只做EMA锁定的单边；量能≥均线×volMult才开；allowChase=1允许同向追单
- PEARSON_TRIPLE 皮尔逊三曲线(可靠版): p1,p2,p3,window,minCorr,cooldown,entryMode,pullback,rsiBuyMax,rsiSellMin,posBuyMax,posSellMin
  entryMode:1=中长定势+回调入场(推荐) 0=旧齐斜率追势 2=极端反转
  必须避免高位追多、低位追空；优先提高样本外可靠度而非训练虚高
- BREAKOUT 突破: params lookback,cooldown
algoNote 用中文写意图；algoParams 全是数字。
例:
{"title":"顺势","kind":"ALGO","algoId":"TREND_FOLLOW","algoParams":{"fast":12,"slow":26,"consecutive":3,"cooldown":3},"algoNote":"单边顺势","buyRules":[],"sellRules":[]}
{"title":"量能顺势","kind":"ALGO","algoId":"VOLUME_TREND","algoParams":{"fast":8,"slow":21,"volPeriod":20,"volMult":1.4,"macdConfirm":1,"consecutive":2,"biasFlipBars":3,"minBodyPct":0.03,"cooldown":5,"chaseCooldown":2,"allowChase":1},"algoNote":"量能单边","buyRules":[],"sellRules":[]}
{"title":"三曲线可靠","kind":"ALGO","algoId":"PEARSON_TRIPLE","algoParams":{"p1":6,"p2":14,"p3":28,"window":36,"minCorr":0.62,"cooldown":4,"entryMode":1,"pullback":1,"rsiBuyMax":58,"rsiSellMin":42,"posBuyMax":0.72,"posSellMin":0.28},"algoNote":"回调入场防追","buyRules":[],"sellRules":[]}
【PEARSON 硬性要求】
- 必须输出完整 algoParams（含 entryMode/pullback/rsi/pos 防追字段）
- entryMode 默认 1；禁止为刷胜率改回纯追势且去掉过滤
- 必须满足 p1 < p2 < p3，且间距≥3（禁止 6/14/26 原样照抄若上轮已是该组）
- minCorr 建议在 0.50~0.90 之间探索，不要只在 0.90+ 微调
- window 建议 24~54；cooldown 2~12
- 禁止只改 algoNote 文案而不改任何数字；若回测未达标，至少改 2 个参数

2) kind=RULES  指标规则（优化已有 RULES 时必须保持此类型）
只输出 buyRules/sellRules；indicator 支持 RSI,MACD,KDJ_J,MA,EMA,BOLL,BOLL_PCT,MA_BIAS,EMA_BIAS,CLOSE
op: GT,GTE,LT,LTE；value 与 period 为数字。
indicator: RSI,MACD,KDJ_J,BOLL_PCT,MA_BIAS,EMA_BIAS （禁止绝对币价）
op: GT,GTE,LT,LTE  period:2-200  同侧OR
例:
{"title":"布林","kind":"RULES","buyRules":[{"indicator":"BOLL_PCT","op":"LT","value":15,"period":20}],"sellRules":[{"indicator":"BOLL_PCT","op":"GT","value":85,"period":20}]}

只输出一个 JSON，不要 markdown。用户要顺势/单边/皮尔逊时必须 kind=ALGO。
""".trimIndent()

        val marketBrief = buildSignalMarketBrief(
            s.symbol, s.interval, bars,
            SignalMark(bars.last().openTime, "B", bars.last().close),
            maxBars = minOf(32, bars.size),
        )

        val maxRounds = effectiveRounds
        var metTarget = false
        for (round in 1..maxRounds) {
            onProgress?.invoke("第${round}/${maxRounds}轮：请求 LLM…")
            val sys = """
你是量化策略工程师。目标：提高事件合约【可泛化】胜率，避免过拟合。
注意：样本内 70%+ 胜率在实盘常掉到 45-55%；优先稳定样本外表现与足够成交笔数。
必须通过改当前算法的 algoParams 数值；禁止更换 algoId/kind；禁止只改标题/说明。
皮尔逊：用 entryMode=1 + pullback + rsi/pos 过滤实现「趋势中的回调入场」，禁止高点追多低点追空。
勿把 minCorr>0.90 或 cooldown 过大刷虚高；p1<p2<p3；优化目标是样本外稳定≥55%且笔数充足。
$schema
禁止编造未给出的数据；不要解释，只输出JSON。
""".trimIndent()
            val user = """
$marketBrief

【任务】第${round}轮优化（事件合约视角，周期=${s.interval}）
${if (goal.isNotBlank()) "用户需求: $goal\n" else ""}$lastFeedback

请输出改进后的完整策略JSON。
""".trimIndent()
            val ans = try {
                llm.chat(
                    s.llmBaseUrl, s.llmApiKey, s.llmModel, sys, user, s.llmTimeoutSec,
                    maxTokens = maxOf(s.llmMaxTokens, 400).coerceIn(128, 2048),
                    temperature = (s.llmTemperature.toDouble() + 0.1).coerceIn(0.1, 1.2),
                    thinkingEnabled = s.llmThinkingEnabled,
                )
            } catch (e: Exception) {
                log.appendLine("第${round}轮 LLM失败: ${e.message}")
                onProgress?.invoke("第${round}轮失败: ${e.message?.take(40)}")
                continue
            }
            var parsed = parseStrategyFromLlm(
                ans, bestCfg.id, keepEnabled = base?.enabled == true, lockKind = lockKind, base = bestCfg,
            )
            if (parsed == null) {
                log.appendLine("第${round}轮解析失败: ${ans.take(120)}")
                onProgress?.invoke("第${round}轮JSON解析失败")
                lastFeedback = "上轮输出无法解析，请严格只输出JSON。样例见schema。上轮片段:\n${ans.take(200)}"
                continue
            }
            var cand: StrategyConfig = parsed
            // 搜参用训练集；落盘/选优只看样本外实测
            run {
                val tr = measureOn(cand, trainBars)
                val te = measureOn(cand, testBars)
                log.appendLine(
                    "第${round}轮 LLM输出 训练:${tr.trades}笔/${"%.1f".format(tr.winRate * 100)}% " +
                        "样本外:${te.trades}笔/${"%.1f".format(te.winRate * 100)}% 参数${cand.algoParams}",
                )
            }
            if (cand.kind == StrategyKind.ALGO &&
                algoParamsEqual(cand.algoParams, bestCfg.algoParams)
            ) {
                log.appendLine("第${round}轮参数与最优相同 → 训练集本地搜参…")
                onProgress?.invoke("第${round}轮同参，训练搜参…")
                var (localCfg, localSt) = localTuneAlgoParams(
                    trainBars, cand, s.symbol, s.interval,
                    trials = 40, targetWr = targetWr, targetTrades = targetTrades,
                    allowAlgoSwitch = false,
                )
                val same = algoParamsEqual(localCfg.algoParams, cand.algoParams)
                val underTrain = targetWr != null && localSt.winRate * 100 < targetWr - 1e-6
                if (same && underTrain) {
                    log.appendLine("训练同参未达标，强制加搜 48…")
                    val (deep, deepSt) = localTuneAlgoParams(
                        trainBars, cand, s.symbol, s.interval,
                        trials = 48, targetWr = targetWr, targetTrades = targetTrades,
                        allowAlgoSwitch = false,
                    )
                    localCfg = deep
                    localSt = deepSt
                }
                cand = localCfg
                val te = measureOn(cand, testBars)
                log.appendLine(
                    "本地搜参 训练:${localSt.trades}笔/${"%.1f".format(localSt.winRate * 100)}% " +
                        "样本外:${te.trades}笔/${"%.1f".format(te.winRate * 100)}% 参数${cand.algoParams}",
                )
            } else if (cand.kind == StrategyKind.ALGO) {
                val llmTrain = measureOn(cand, trainBars)
                val (localCfg, localSt) = localTuneAlgoParams(
                    trainBars, cand, s.symbol, s.interval,
                    trials = 24, targetWr = targetWr, targetTrades = targetTrades,
                    allowAlgoSwitch = false,
                )
                // 择优看样本外，而非训练虚高
                val llmOos = measureOn(cand, testBars)
                val locOos = measureOn(localCfg, testBars)
                fun oosScore(st: Stats): Double {
                    var sc = st.winRate * 1000.0
                    if (st.trades < targetTrades) sc -= (targetTrades - st.trades) * 25.0
                    else sc += minOf(st.trades - targetTrades, 20) * 0.5
                    if (st.trades < 5) sc -= 500.0
                    return sc
                }
                if (oosScore(locOos) > oosScore(llmOos) + 1.0) {
                    log.appendLine(
                        "本地精修样本外更优: ${locOos.trades}笔/${"%.1f".format(locOos.winRate * 100)}% vs " +
                            "LLM ${llmOos.trades}笔/${"%.1f".format(llmOos.winRate * 100)}% (训练LLM ${llmTrain.trades}笔)",
                    )
                    cand = localCfg
                } else {
                    log.appendLine(
                        "保留LLM（样本外）: ${llmOos.trades}笔/${"%.1f".format(llmOos.winRate * 100)}% " +
                            "(训练 ${llmTrain.trades}笔/${"%.1f".format(llmTrain.winRate * 100)}%)",
                    )
                }
            }
            val stTrain = measureOn(cand, trainBars)
            val st = measureOn(cand, testBars) // 本轮主指标=样本外
            val sigTrain = fmtSig(cand, trainBars)
            val sigTest = fmtSig(cand, testBars)
            log.appendLine(
                "第${round}轮「${cand.title}」训练:${stTrain.trades}笔/${"%.1f".format(stTrain.winRate * 100)}%($sigTrain) " +
                    "样本外:${st.trades}笔/${"%.1f".format(st.winRate * 100)}%($sigTest) " +
                    when (cand.kind) {
                        StrategyKind.ALGO -> "算法${cand.algoId}${cand.algoParams}"
                        StrategyKind.MODEL -> "模型${cand.modelId}"
                        else -> "规则条数买${cand.buyRules.size}/卖${cand.sellRules.size}(≠成交笔数)"
                    },
            )
            onProgress?.invoke(
                "第${round}轮 回测 ${st.trades}笔 胜率${"%.1f".format(st.winRate * 100)}%",
            )
            // 未指定目标时禁止「提前结束」，必须跑满轮次；有目标才可提前达标退出
            // 达标与评分一律基于样本外 st（本轮已 measureOn testBars）
            fun meets(stWr: Double, stTrades: Int): Boolean {
                val okWr = targetWr == null || stWr * 100 >= targetWr - 1e-6
                val okTr = stTrades >= targetTrades
                return okWr && okTr
            }
            // 样本外胜率主导，但笔数不足重罚（防止 5 笔里 4 胜 = 80% 假象）
            fun scoreOf(stWr: Double, stTrades: Int): Double {
                var sc = stWr * 1000.0
                val minT = targetTrades
                if (stTrades < 5) sc -= 800.0
                else if (stTrades < minT) sc -= (minT - stTrades) * 35.0
                else sc += minOf(stTrades - minT, 30) * 1.0
                // 过高训练/样本外落差不在此处；选优已只用样本外
                if (meets(stWr, stTrades)) sc += 3000.0
                return sc
            }
            if (scoreOf(st.winRate, st.trades) >= scoreOf(bestWr, bestTrades) &&
                (st.trades >= 5 || bestTrades < 5)
            ) {
                bestCfg = cand
                bestWr = st.winRate
                bestTrades = st.trades
                bestTrainWr = stTrain.winRate
                bestTrainTrades = stTrain.trades
            }
            if (meets(st.winRate, st.trades)) {
                metTarget = true
                log.appendLine("第${round}轮已达训练目标，提前结束")
                onProgress?.invoke("已达目标，提前结束")
            }
            lastFeedback = buildString {
                appendLine("上轮策略:")
                appendLine(strategyToJson(cand))
                appendLine("样本外: ${st.trades}笔 胜率${"%.1f".format(st.winRate * 100)}% · 训练: ${stTrain.trades}笔/${"%.1f".format(stTrain.winRate * 100)}%")
                appendLine("当前最优(样本外): ${bestTrades}笔 胜率${"%.1f".format(bestWr * 100)}% (训练 ${bestTrainTrades}笔/${"%.1f".format(bestTrainWr * 100)}%)")
                if (targetWr != null || targetTrades != null) {
                    appendLine("目标: " + listOfNotNull(
                        targetWr?.let { "胜率≥${"%.0f".format(it)}%" },
                        targetTrades?.let { "笔数≥$it" },
                    ).joinToString("，"))
                    if (!meets(st.winRate, st.trades)) {
                        appendLine("【唯一目标】提高回测胜率。必须改当前算法的 algoParams 至少2个数字，禁止只改文案。")
                        appendLine("禁止更换 algoId / kind（保持当前算法类型不变）。")
                        appendLine("PEARSON：保持 entryMode=1；调 rsiBuyMax/posBuyMax 防追多，rsiSellMin/posSellMin 防追空；p1<p2<p3。")
                        appendLine("禁止与上轮完全相同的 algoParams。未达标则取最接近目标胜率的版本即可。")
                    }
                } else {
                    appendLine("请继续提高胜率，避免交易过少；优先 kind=ALGO。")
                }
            }.trimIndent()
            if (metTarget) break
        }

        // 收尾：胜率优先高强度本地搜参（ALGO 可尝试切换算法）
        if (bestCfg.kind == StrategyKind.ALGO) {
            onProgress?.invoke("最终本地深搜（主攻胜率）…")
            log.appendLine("—— 最终本地深搜（同算法只调参，胜率优先；未达标保留最接近版本）——")
            val (deepCfg, deepTrainSt) = localTuneAlgoParams(
                trainBars, bestCfg, s.symbol, s.interval,
                trials = 64, targetWr = targetWr, targetTrades = targetTrades,
                allowAlgoSwitch = false,
            )
            val deepSt = measureOn(deepCfg, testBars)
            val bestMeasured = measureOn(bestCfg, testBars)
            bestWr = bestMeasured.winRate
            bestTrades = bestMeasured.trades
            log.appendLine(
                "深搜前最优样本外: ${bestTrades}笔 胜率${"%.1f".format(bestWr * 100)}% · 深搜训练:${deepTrainSt.trades}笔 样本外:${deepSt.trades}笔/${"%.1f".format(deepSt.winRate * 100)}%",
            )
            val betterWr = deepSt.winRate > bestWr + 1e-9
            val meetDeep = targetWr != null && deepSt.winRate * 100 >= targetWr - 1e-6 &&
                (targetTrades == null || deepSt.trades >= targetTrades) && deepSt.trades >= 3
            val meetBest = targetWr != null && bestWr * 100 >= targetWr - 1e-6 &&
                (targetTrades == null || bestTrades >= targetTrades) && bestTrades >= 3
            val take = when {
                meetDeep && !meetBest -> true
                meetDeep && meetBest && deepSt.winRate >= bestWr - 1e-9 -> true
                !meetBest && betterWr && deepSt.trades >= 3 -> true
                betterWr && deepSt.trades >= maxOf(3, (targetTrades ?: 5) / 2) -> true
                else -> false
            }
            if (take) {
                log.appendLine(
                    "深搜采用: ${deepCfg.algoId} ${deepCfg.algoParams} → " +
                        "${deepSt.trades}笔 胜率${"%.1f".format(deepSt.winRate * 100)}% " +
                        "(原 ${bestTrades}笔/${"%.1f".format(bestWr * 100)}%)",
                )
                bestCfg = deepCfg
                bestWr = deepSt.winRate
                bestTrades = deepSt.trades
            } else {
                log.appendLine(
                    "深搜未超越（${deepSt.trades}笔/${"%.1f".format(deepSt.winRate * 100)}%）",
                )
            }
        }

        if (bestTrades < 1 && createNew) {
            log.appendLine("警告: 有效成交不足，仍保存当前最优结构供手工调整")
        }

        // —— 收尾：样本外胜率落盘；全样本仅作参考 ——
        onProgress?.invoke("最终样本外评估…")
        val finalOos = measureOn(bestCfg, testBars)
        val finalTrain = measureOn(bestCfg, trainBars)
        val finalFull = measureOn(bestCfg, bars)
        bestWr = finalOos.winRate
        bestTrades = finalOos.trades
        bestTrainWr = finalTrain.winRate
        bestTrainTrades = finalTrain.trades
        val (sigB, sigS) = signalBS(bestCfg, testBars)
        log.appendLine(
            "最终样本外: ${bestTrades}笔 胜率${"%.1f".format(bestWr * 100)}% · ${fmtSig(bestCfg, testBars)} · " +
                "训练: ${bestTrainTrades}笔/${"%.1f".format(bestTrainWr * 100)}% · " +
                "全样本参考: ${finalFull.trades}笔/${"%.1f".format(finalFull.winRate * 100)}%",
        )
        log.appendLine("说明: 「笔」=模拟成交笔数；「信号买涨/买跌」=策略发出的方向信号数；规则条数≠成交笔数")
        if (finalTrain.winRate - finalOos.winRate > 0.12 && finalTrain.trades >= 8) {
            log.appendLine(
                "警告: 训练胜率高于样本外 ${"%.1f".format((finalTrain.winRate - finalOos.winRate) * 100)} 个百分点，疑似过拟合",
            )
        }
        if (targetWr != null && bestWr * 100 < targetWr - 1e-6) {
            log.appendLine(
                "样本外未达内部目标 ${"%.1f".format(targetWr)}%（已按样本外结果落盘，不以训练虚高为准）",
            )
        }
        bestCfg = bestCfg.copy(
            // 算法/模型策略不展示规则条数，避免「买1/卖1」误解
            buyRules = if (bestCfg.kind == StrategyKind.RULES) bestCfg.buyRules else emptyList(),
            sellRules = if (bestCfg.kind == StrategyKind.RULES) bestCfg.sellRules else emptyList(),
            lastWinRatePct = if (bestTrades > 0) bestWr * 100.0 else -1.0,
            lastEvalTrades = bestTrades,
            lastEvalReturnPct = finalOos.totalReturnPct,
            lastEvalDetail = "样本外 ${s.interval} ${bestTrades}笔/${"%.1f".format(bestWr * 100)}% 信号买涨${sigB}/买跌${sigS} | 训练 ${bestTrainTrades}笔/${"%.1f".format(bestTrainWr * 100)}%",
            lastEvalAtMs = System.currentTimeMillis(),
        )

        val list = strategies().toMutableList()
        if (createNew) {
            list.add(bestCfg.copy(enabled = false))
        } else {
            val i = list.indexOfFirst { it.id == bestCfg.id }
            if (i >= 0) list[i] = bestCfg else list.add(bestCfg)
        }
        saveStrategies(list)
        val report = buildString {
            append(log.toString())
            append("\n")
            append("最终实测: ")
            append(bestCfg.title)
            append(" ")
            append(bestTrades)
            append("笔 胜率")
            append("%.1f".format(bestWr * 100))
            append("% ")
            append(if (createNew) "【已新建】" else "【已更新】")
        }
        onProgress?.invoke("完成实测 胜率${"%.1f".format(bestWr * 100)}%")
        Result.success(
            StrategyOptimizeResult(
                strategy = bestCfg,
                report = report,
                winRate = bestWr,
                trades = bestTrades,
                created = createNew,
            ),
        )
    }


    private fun strategyToJson(cfg: StrategyConfig): String {
        fun rules(rs: List<Rule>) = rs.joinToString(",") { r ->
            """{"indicator":"${r.indicator.name}","op":"${r.op.name}","value":${r.value},"period":${r.period}}"""
        }
        val params = cfg.algoParams.entries.joinToString(",") { (k, v) -> "\"$k\":$v" }
        val note = cfg.algoNote.replace("\"", "").replace("\n", " ")
        return """{"title":"${cfg.title.replace("\"", "")}","kind":"${cfg.kind.name}","algoId":"${cfg.algoId}","algoParams":{$params},"algoNote":"$note","buyRules":[${rules(cfg.buyRules)}],"sellRules":[${rules(cfg.sellRules)}]}"""
    }


    /** 规范算法参数：保证 p1<p2<p3、数值在引擎可接受范围，避免 LLM 乱参无效 */
    private fun normalizeAlgoParams(algoId: String, raw: Map<String, Double>): Map<String, Double> {
        // 先铺默认（含 p1/p2/p3 等），再叠用户/LLM 值，避免空参
        val p = StrategyParamDefaults.mergeAlgo(algoId, raw).toMutableMap()
        when (algoId) {
            AlgoIds.PEARSON_TRIPLE -> {
                var p1 = (p["p1"] ?: 6.0).toInt().coerceIn(2, 40)
                var p2 = (p["p2"] ?: 14.0).toInt().coerceIn(p1 + 1, 60)
                var p3 = (p["p3"] ?: 28.0).toInt().coerceIn(p2 + 1, 100)
                if (p2 <= p1) p2 = (p1 + 4).coerceAtMost(60)
                if (p3 <= p2) p3 = (p2 + 8).coerceAtMost(100)
                p["p1"] = p1.toDouble()
                p["p2"] = p2.toDouble()
                p["p3"] = p3.toDouble()
                p["window"] = (p["window"] ?: 36.0).coerceIn(12.0, 80.0)
                p["minCorr"] = (p["minCorr"] ?: 0.62).coerceIn(0.40, 0.92)
                p["cooldown"] = (p["cooldown"] ?: 6.0).coerceIn(2.0, 30.0)
                p["sameSideGap"] = (p["sameSideGap"] ?: (p["cooldown"]!! * 2.5)).coerceIn(6.0, 48.0)
                p["minSlopePct"] = (p["minSlopePct"] ?: 0.00003).coerceIn(0.000005, 0.001)
                p["rsiBuyMax"] = (p["rsiBuyMax"] ?: 58.0).coerceIn(45.0, 75.0)
                p["rsiSellMin"] = (p["rsiSellMin"] ?: 42.0).coerceIn(25.0, 55.0)
                p["posBuyMax"] = (p["posBuyMax"] ?: 0.72).coerceIn(0.45, 0.90)
                p["posSellMin"] = (p["posSellMin"] ?: 0.28).coerceIn(0.10, 0.55)
                p["pullback"] = (p["pullback"] ?: 1.0).coerceIn(0.0, 1.0)
                p["entryMode"] = (p["entryMode"] ?: 1.0).coerceIn(0.0, 2.0)
            }
            AlgoIds.TREND_FOLLOW -> {
                var fast = (p["fast"] ?: 12.0).toInt().coerceIn(3, 40)
                var slow = (p["slow"] ?: 26.0).toInt().coerceIn(fast + 1, 80)
                if (slow <= fast) slow = fast + 5
                p["fast"] = fast.toDouble()
                p["slow"] = slow.toDouble()
                p["consecutive"] = (p["consecutive"] ?: 3.0).coerceIn(1.0, 8.0)
                p["cooldown"] = (p["cooldown"] ?: 3.0).coerceIn(0.0, 20.0)
            }
            AlgoIds.BREAKOUT -> {
                p["lookback"] = (p["lookback"] ?: 20.0).coerceIn(5.0, 80.0)
                p["cooldown"] = (p["cooldown"] ?: 5.0).coerceIn(0.0, 20.0)
            }
            AlgoIds.VOLUME_TREND -> {
                var fast = (p["fast"] ?: 8.0).toInt().coerceIn(3, 40)
                var slow = (p["slow"] ?: 21.0).toInt().coerceIn(fast + 1, 80)
                if (slow <= fast) slow = fast + 5
                p["fast"] = fast.toDouble()
                p["slow"] = slow.toDouble()
                p["volPeriod"] = (p["volPeriod"] ?: 20.0).coerceIn(5.0, 80.0)
                p["volMult"] = (p["volMult"] ?: 1.4).coerceIn(1.05, 4.0)
                p["macdConfirm"] = if ((p["macdConfirm"] ?: 1.0) >= 0.5) 1.0 else 0.0
                p["consecutive"] = (p["consecutive"] ?: 2.0).coerceIn(1.0, 8.0)
                p["biasFlipBars"] = (p["biasFlipBars"] ?: 3.0).coerceIn(1.0, 12.0)
                p["minBodyPct"] = (p["minBodyPct"] ?: 0.03).coerceIn(0.0, 0.5)
                p["cooldown"] = (p["cooldown"] ?: 5.0).coerceIn(0.0, 30.0)
                p["chaseCooldown"] = (p["chaseCooldown"] ?: 2.0).coerceIn(0.0, 20.0)
                p["allowChase"] = if ((p["allowChase"] ?: 1.0) >= 0.5) 1.0 else 0.0
            }
            AlgoIds.ER_TREND -> {
                var fast = (p["fast"] ?: 8.0).toInt().coerceIn(3, 40)
                var slow = (p["slow"] ?: 34.0).toInt().coerceIn(fast + 1, 120)
                if (slow <= fast) slow = fast + 8
                p["fast"] = fast.toDouble()
                p["slow"] = slow.toDouble()
                p["erLen"] = (p["erLen"] ?: 12.0).coerceIn(8.0, 60.0)
                p["minER"] = (p["minER"] ?: 0.22).coerceIn(0.12, 0.75)
                p["volPeriod"] = (p["volPeriod"] ?: 20.0).coerceIn(5.0, 80.0)
                p["volMult"] = (p["volMult"] ?: 1.3).coerceIn(1.05, 4.0)
                p["cooldown"] = (p["cooldown"] ?: 10.0).coerceIn(3.0, 60.0)
                p["minBodyPct"] = (p["minBodyPct"] ?: 0.025).coerceIn(0.0, 0.5)
                p["rsiBuyMax"] = (p["rsiBuyMax"] ?: 64.0).coerceIn(50.0, 85.0)
                p["rsiSellMin"] = (p["rsiSellMin"] ?: 36.0).coerceIn(15.0, 50.0)
                p["posMax"] = (p["posMax"] ?: 0.85).coerceIn(0.5, 1.0)
                p["posMin"] = (p["posMin"] ?: 0.15).coerceIn(0.0, 0.5)
            }
        }
        return p
    }

    private fun algoParamsEqual(a: Map<String, Double>, b: Map<String, Double>, eps: Double = 1e-6): Boolean {
        if (a.size != b.size) {
            val keys = a.keys + b.keys
            return keys.all { k ->
                val x = a[k] ?: return false
                val y = b[k] ?: return false
                kotlin.math.abs(x - y) <= eps
            }
        }
        return a.keys.all { k ->
            val y = b[k] ?: return false
            kotlin.math.abs(a.getValue(k) - y) <= eps
        }
    }

    /**
     * 本地网格/随机搜索算法参数（LLM 不改参或效果差时兜底）。
     * 围绕当前参数扰动，按回测胜率+笔数选优。
     */
    private fun localTuneAlgoParams(
        bars: List<Candle>,
        cfg: StrategyConfig,
        symbol: String,
        interval: String,
        trials: Int = 24,
        targetWr: Double? = null,
        targetTrades: Int? = null,
        allowAlgoSwitch: Boolean = false,
    ): Pair<StrategyConfig, Stats> {
        // 胜率优先，但惩罚信号过密/同向扎堆（虚高常见来源）
        fun score(st: Stats, marks: List<SignalMark> = emptyList()): Double {
            var sc = st.winRate * 1000.0
            val minT = targetTrades ?: 8
            if (st.trades < 5) sc -= 800.0
            else if (st.trades < minT) sc -= (minT - st.trades) * 35.0
            else sc += minOf(st.trades - minT, 20) * 0.8
            // 密度：信号数/K线 过高降权
            if (bars.isNotEmpty() && marks.isNotEmpty()) {
                val dens = marks.size.toDouble() / bars.size
                if (dens > 0.12) sc -= (dens - 0.12) * 2500.0
                if (dens > 0.20) sc -= 400.0
                // 同向连续：相邻同侧计一次扎堆
                var streakPen = 0
                for (i in 1 until marks.size) {
                    if (marks[i].side == marks[i - 1].side) streakPen++
                }
                sc -= streakPen * 25.0
            }
            val okWr = targetWr == null || st.winRate * 100 >= targetWr - 1e-6
            val okTr = st.trades >= minT
            if (okWr && okTr) sc += 3000.0
            return sc
        }
        var bestCfg = cfg
        var bestSt = run {
            val marks = StrategyEngine.signals(bars, cfg)
            EventSim.backtest(bars, marks, symbol, interval).second
        }
        var bestScore = score(bestSt, StrategyEngine.signals(bars, cfg))
        val rnd = kotlin.random.Random(System.currentTimeMillis())
        // 永远不切换算法类型：即使用户误开 allowAlgoSwitch，优化已有策略时也只锁当前 algoId
        val algoChoices = listOf(cfg.algoId.ifBlank { AlgoIds.PEARSON_TRIPLE })

        repeat(trials) { trial ->
            val algoId = algoChoices[trial % algoChoices.size]
            val p = linkedMapOf<String, Double>()
            when (algoId) {
                AlgoIds.PEARSON_TRIPLE -> {
                    when (trial % 8) {
                        0 -> { p["p1"] = 5.0; p["p2"] = 12.0; p["p3"] = 26.0 }
                        1 -> { p["p1"] = 6.0; p["p2"] = 14.0; p["p3"] = 28.0 }
                        2 -> { p["p1"] = 7.0; p["p2"] = 16.0; p["p3"] = 32.0 }
                        3 -> { p["p1"] = 8.0; p["p2"] = 18.0; p["p3"] = 36.0 }
                        4 -> { p["p1"] = 4.0; p["p2"] = 11.0; p["p3"] = 24.0 }
                        5 -> { p["p1"] = 6.0; p["p2"] = 15.0; p["p3"] = 34.0 }
                        6 -> { p["p1"] = 5.0; p["p2"] = 13.0; p["p3"] = 30.0 }
                        else -> {
                            p["p1"] = (4 + rnd.nextInt(6)).toDouble()
                            p["p2"] = p["p1"]!! + 5 + rnd.nextInt(10)
                            p["p3"] = p["p2"]!! + 8 + rnd.nextInt(14)
                        }
                    }
                    p["window"] = listOf(28.0, 32.0, 36.0, 40.0, 44.0, 48.0, 54.0).random(rnd)
                    p["minCorr"] = listOf(0.52, 0.58, 0.62, 0.66, 0.70, 0.74, 0.78).random(rnd)
                    p["cooldown"] = listOf(4.0, 6.0, 8.0, 10.0, 12.0, 14.0).random(rnd)
                    p["sameSideGap"] = listOf(8.0, 10.0, 12.0, 16.0, 20.0, 24.0).random(rnd)
                    // 防追参数：优先 entryMode=1 回调入场
                    p["entryMode"] = listOf(1.0, 1.0, 1.0, 0.0, 2.0).random(rnd)
                    p["pullback"] = listOf(1.0, 1.0, 1.0, 0.0).random(rnd)
                    p["rsiBuyMax"] = listOf(52.0, 55.0, 58.0, 60.0, 62.0, 65.0).random(rnd)
                    p["rsiSellMin"] = listOf(35.0, 38.0, 40.0, 42.0, 45.0, 48.0).random(rnd)
                    p["posBuyMax"] = listOf(0.55, 0.62, 0.68, 0.72, 0.78).random(rnd)
                    p["posSellMin"] = listOf(0.22, 0.28, 0.32, 0.38, 0.45).random(rnd)
                    p["minSlopePct"] = listOf(0.00002, 0.00003, 0.00005, 0.00008).random(rnd)
                }
                AlgoIds.TREND_FOLLOW -> {
                    p["fast"] = listOf(6.0, 8.0, 10.0, 12.0, 14.0, 16.0, 18.0).random(rnd)
                    p["slow"] = listOf(18.0, 21.0, 24.0, 26.0, 30.0, 34.0, 40.0, 48.0).random(rnd)
                    p["consecutive"] = listOf(1.0, 2.0, 3.0, 4.0, 5.0).random(rnd)
                    p["cooldown"] = listOf(1.0, 2.0, 3.0, 5.0, 7.0, 10.0).random(rnd)
                }
                AlgoIds.BREAKOUT -> {
                    p["lookback"] = listOf(8.0, 12.0, 16.0, 20.0, 24.0, 30.0, 40.0, 50.0).random(rnd)
                    p["cooldown"] = listOf(2.0, 3.0, 5.0, 7.0, 10.0, 12.0).random(rnd)
                }
                AlgoIds.VOLUME_TREND -> {
                    p["fast"] = listOf(5.0, 6.0, 8.0, 10.0, 12.0).random(rnd)
                    p["slow"] = listOf(15.0, 18.0, 21.0, 26.0, 30.0, 34.0).random(rnd)
                    p["volPeriod"] = listOf(12.0, 16.0, 20.0, 24.0, 30.0).random(rnd)
                    p["volMult"] = listOf(1.15, 1.25, 1.35, 1.45, 1.6, 1.8, 2.0).random(rnd)
                    p["macdConfirm"] = listOf(1.0, 1.0, 0.0).random(rnd)
                    p["consecutive"] = listOf(1.0, 2.0, 2.0, 3.0).random(rnd)
                    p["biasFlipBars"] = listOf(2.0, 3.0, 4.0, 5.0).random(rnd)
                    p["minBodyPct"] = listOf(0.01, 0.02, 0.03, 0.05, 0.08).random(rnd)
                    p["cooldown"] = listOf(3.0, 4.0, 5.0, 6.0, 8.0).random(rnd)
                    p["chaseCooldown"] = listOf(1.0, 2.0, 2.0, 3.0, 4.0).random(rnd)
                    p["allowChase"] = listOf(1.0, 1.0, 1.0, 0.0).random(rnd)
                }
                                AlgoIds.ER_TREND -> {
                    p["fast"] = listOf(6.0, 8.0, 10.0, 12.0).random(rnd)
                    p["slow"] = listOf(26.0, 30.0, 34.0, 48.0).random(rnd)
                    p["erLen"] = listOf(15.0, 20.0, 24.0, 30.0).random(rnd)
                    p["minER"] = listOf(0.25, 0.28, 0.32, 0.38, 0.45).random(rnd)
                    p["volPeriod"] = listOf(16.0, 20.0, 24.0).random(rnd)
                    p["volMult"] = listOf(1.3, 1.5, 1.8, 2.0).random(rnd)
                    p["cooldown"] = listOf(12.0, 16.0, 20.0, 24.0).random(rnd)
                    p["minBodyPct"] = listOf(0.02, 0.03, 0.04).random(rnd)
                    p["rsiBuyMax"] = listOf(60.0, 62.0, 64.0, 68.0).random(rnd)
                    p["rsiSellMin"] = listOf(32.0, 36.0, 38.0, 40.0).random(rnd)
                    p["posMax"] = listOf(0.78, 0.82, 0.85, 0.90).random(rnd)
                    p["posMin"] = listOf(0.10, 0.15, 0.18, 0.22).random(rnd)
                }
                else -> return@repeat
            }
            val norm = normalizeAlgoParams(algoId, p)
            if (algoId == cfg.algoId && algoParamsEqual(norm, cfg.algoParams)) return@repeat
            val cand = cfg.copy(
                kind = StrategyKind.ALGO,
                algoId = algoId,
                algoParams = norm,
                algoNote = "胜率优先本地搜 ${algoId} t$trial".take(120),
            )
            val marks = StrategyEngine.signals(bars, cand)
            val st = EventSim.backtest(bars, marks, symbol, interval).second
            val sc = score(st, marks)
            if (sc > bestScore && (st.trades >= 1 || bestSt.trades < 1)) {
                bestScore = sc
                bestCfg = cand
                bestSt = st
            }
        }
        return bestCfg to bestSt
    }


    private fun parseStrategyFromLlm(
        text: String,
        id: String,
        keepEnabled: Boolean,
        lockKind: StrategyKind? = null,
        base: StrategyConfig? = null,
    ): StrategyConfig? {
        val jsonStr = extractJsonObject(text) ?: return null
        return try {
            val o = JsonParser.parseString(jsonStr).asJsonObject
            val title = o.get("title")?.asString?.take(40) ?: "LLM策略"
            val kindRaw = o.get("kind")?.asString?.uppercase() ?: "RULES"
            val kind = when {
                kindRaw.contains("MODEL") || kindRaw.contains("模型") -> StrategyKind.MODEL
                kindRaw.contains("ALGO") || kindRaw.contains("算法") -> StrategyKind.ALGO
                else -> StrategyKind.RULES
            }
            val algoIdRaw = o.get("algoId")?.asString?.uppercase()?.replace("-", "_") ?: AlgoIds.TREND_FOLLOW
            val algoIdParsed = when {
                algoIdRaw.contains("PEARSON") || algoIdRaw.contains("皮尔逊") || algoIdRaw.contains("三曲线") ->
                    AlgoIds.PEARSON_TRIPLE
                algoIdRaw.contains("VOLUME") || algoIdRaw.contains("量能") || algoIdRaw.contains("VOL_TREND") ->
                    AlgoIds.VOLUME_TREND
                algoIdRaw.contains("BREAK") || algoIdRaw.contains("突破") -> AlgoIds.BREAKOUT
                algoIdRaw.contains("TREND") || algoIdRaw.contains("顺势") || algoIdRaw.contains("单边") ->
                    AlgoIds.TREND_FOLLOW
                algoIdRaw in AlgoIds.all -> algoIdRaw
                else -> AlgoIds.TREND_FOLLOW
            }
            // 锁定 ALGO 时不允许 LLM 偷偷换算法类型
            val algoId = if (lockKind == StrategyKind.ALGO && base != null) {
                base.algoId.ifBlank { algoIdParsed }
            } else algoIdParsed
            val algoParamsRaw = linkedMapOf<String, Double>()
            o.getAsJsonObject("algoParams")?.entrySet()?.forEach { e ->
                val v = runCatching { e.value.asDouble }.getOrNull()
                    ?: runCatching { e.value.asString.trim().toDouble() }.getOrNull()
                if (v != null) algoParamsRaw[e.key] = v
            }
            // 合并 base：防 LLM 漏字段/空对象把已有 p1/p2/p3 冲掉变成引擎默认 5/10/20
            val algoParams = when {
                base != null && (lockKind == StrategyKind.ALGO || base.kind == StrategyKind.ALGO) ->
                    normalizeAlgoParams(algoId, base.algoParams + algoParamsRaw)
                algoParamsRaw.isNotEmpty() -> normalizeAlgoParams(algoId, algoParamsRaw)
                else -> normalizeAlgoParams(algoId, emptyMap())
            }
            val algoNote = o.get("algoNote")?.asString?.take(200)
                ?: base?.algoNote?.take(200)
                ?: ""
            fun parseRules(key: String): List<Rule> {
                val arr = o.getAsJsonArray(key) ?: return emptyList()
                return arr.mapNotNull { el ->
                    val r = el.asJsonObject
                    val ind = r.get("indicator")?.asString?.uppercase()?.replace("-", "_") ?: return@mapNotNull null
                    val indicator = IndicatorType.entries.find {
                        it.name == ind || it.name == ind.replace("KDJJ", "KDJ_J") ||
                            it.label == r.get("indicator")?.asString
                    } ?: when {
                        ind.contains("BOLL_PCT") || ind.contains("BOLLPTC") ||
                            ind.contains("布林位置") || (ind.contains("PERCENT") && ind.contains("BOLL")) ->
                            IndicatorType.BOLL_PCT
                        ind.contains("MA_BIAS") || ind.contains("MABIAS") || ind.contains("MA偏离") ->
                            IndicatorType.MA_BIAS
                        ind.contains("EMA_BIAS") || ind.contains("EMABIAS") || ind.contains("EMA偏离") ->
                            IndicatorType.EMA_BIAS
                        ind.contains("RSI") -> IndicatorType.RSI
                        ind.contains("MACD") -> IndicatorType.MACD
                        ind.contains("KDJ") -> IndicatorType.KDJ_J
                        ind.contains("EMA") -> IndicatorType.EMA
                        ind.contains("MA") -> IndicatorType.MA
                        ind.contains("BOLL") -> IndicatorType.BOLL_PCT
                        ind.contains("CLOSE") || ind.contains("收盘") -> IndicatorType.CLOSE
                        else -> return@mapNotNull null
                    }
                    val opRaw = r.get("op")?.asString?.uppercase() ?: "LT"
                    val op = CompareOp.entries.find { it.name == opRaw }
                        ?: when {
                            opRaw.contains("GTE") || opRaw == ">=" -> CompareOp.GTE
                            opRaw.contains("GT") || opRaw == ">" -> CompareOp.GT
                            opRaw.contains("LTE") || opRaw == "<=" -> CompareOp.LTE
                            else -> CompareOp.LT
                        }
                    val value = r.get("value")?.asDouble ?: return@mapNotNull null
                    val period = r.get("period")?.asInt?.coerceIn(2, 200) ?: 14
                    Rule(indicator, op, value, period)
                }
            }
            val buy = parseRules("buyRules")
            val sell = parseRules("sellRules")
            val modelParams = linkedMapOf<String, Double>()
            o.getAsJsonObject("modelParams")?.entrySet()?.forEach { e ->
                runCatching { e.value.asDouble }.getOrNull()?.let { modelParams[e.key] = it }
            }
            val modelNote = o.get("modelNote")?.asString?.take(200) ?: ""
            val modelIdRaw = o.get("modelId")?.asString?.uppercase() ?: ModelIds.LOGREG_V1
            val modelId = when {
                modelIdRaw.contains("REMOTE") || modelIdRaw.contains("HTTP") || modelIdRaw.contains("KRONOS") -> ModelIds.REMOTE_HTTP
                modelIdRaw.contains("KALMAN") || modelIdRaw.contains("卡尔曼") -> ModelIds.KALMAN_V1
                modelIdRaw.contains("ENSEMBLE") || modelIdRaw.contains("共识") || modelIdRaw.contains("多因子") -> ModelIds.ENSEMBLE_V1
                modelIdRaw.contains("REGIME") || modelIdRaw.contains("状态") -> ModelIds.REGIME_V1
                modelIdRaw.contains("LOGREG") || modelIdRaw.isBlank() -> ModelIds.LOGREG_V1
                else -> modelIdRaw
            }
            val modelEndpoint = o.get("modelEndpoint")?.asString?.trim().orEmpty()
            val tradeIntervalsParsed = mutableListOf<String>()
            o.getAsJsonArray("tradeIntervals")?.forEach { el ->
                runCatching { el.asString.trim().lowercase() }.getOrNull()
                    ?.takeIf { it in listOf("3m", "5m", "10m", "30m", "1h") }
                    ?.let { tradeIntervalsParsed.add(it) }
            }
            var finalKind = when {
                kind == StrategyKind.MODEL -> StrategyKind.MODEL
                kind == StrategyKind.ALGO -> StrategyKind.ALGO
                buy.isEmpty() && sell.isEmpty() && algoParams.isNotEmpty() -> StrategyKind.ALGO
                else -> kind
            }
            // 优化已有策略时锁定类型，禁止 RSI 规则被改成 ALGO/MODEL
            if (lockKind != null) finalKind = lockKind
            StrategyConfig(
                id = id,
                title = title,
                enabled = keepEnabled,
                kind = finalKind,
                // ALGO/MODEL 不依赖规则条数；清空避免界面误显示「买1/卖1」
                buyRules = when {
                    finalKind != StrategyKind.RULES -> emptyList()
                    buy.isEmpty() -> listOf(Rule(IndicatorType.RSI, CompareOp.LT, 30.0, 14))
                    else -> buy
                },
                sellRules = when {
                    finalKind != StrategyKind.RULES -> emptyList()
                    sell.isEmpty() -> listOf(Rule(IndicatorType.RSI, CompareOp.GT, 70.0, 14))
                    else -> sell
                },
                algoId = algoId,
                algoParams = algoParams,
                algoNote = algoNote,
                modelId = modelId,
                modelParams = modelParams.ifEmpty {
                    mapOf(
                        "threshold" to 0.64, "cooldown" to 12.0, "minEdge" to 0.04,
                        "confirmBars" to 1.0, "lookback" to 5.0,
                    )
                },
                modelNote = modelNote.ifBlank { base?.modelNote.orEmpty() },
                tradeIntervals = tradeIntervalsParsed.distinct().ifEmpty { base?.tradeIntervals.orEmpty() },
                modelEndpoint = modelEndpoint.ifBlank { base?.modelEndpoint.orEmpty() },
                // 保留评估胜率等字段，避免 LLM 优化后清零
                lastWinRatePct = base?.lastWinRatePct ?: -1.0,
                lastEvalTrades = base?.lastEvalTrades ?: 0,
                lastEvalReturnPct = base?.lastEvalReturnPct ?: 0.0,
                lastEvalDetail = base?.lastEvalDetail.orEmpty(),
                lastEvalAtMs = base?.lastEvalAtMs ?: 0L,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun extractJsonObject(text: String): String? {
        val t = text.trim()
        val fence = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE).find(t)
        val body = fence?.groupValues?.getOrNull(1)?.trim() ?: t
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return body.substring(start, end + 1)
    }


    private fun key(symbol: String, interval: String, m: SignalMark) =
        "$symbol|$interval|${m.openTime}|${m.side}"
}
