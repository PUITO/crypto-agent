package com.puito.cryptoagent.data

enum class Interval(val code: String, val timeUnit: Int) {
    M1("1m", 1), M3("3m", 3), M5("5m", 5), M10("10m", 10), M30("30m", 30), H1("1h", 60);
    companion object {
        fun from(code: String) = entries.find { it.code == code } ?: M10
    }
}

data class Candle(
    val openTime: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double,
)

enum class IndicatorType(val label: String) {
    RSI("RSI"),
    MACD("MACD柱"),
    KDJ_J("KDJ-J"),
    CLOSE("收盘价"),
    MA("MA均线值"),
    EMA("EMA均线值"),
    /** 收盘价在布林带中的位置 0=下轨 50=中轨 100=上轨（震荡市推荐） */
    BOLL_PCT("布林位置%"),
    /** 兼容旧策略：按布林中轨绝对值（不推荐） */
    BOLL("布林中轨"),
    /** (收盘/MA-1)*100，如 -1 表示低于MA约1% */
    MA_BIAS("MA偏离%"),
    /** (收盘/EMA-1)*100 */
    EMA_BIAS("EMA偏离%"),
}

enum class CompareOp(val label: String) {
    GT("大于"), GTE("大于等于"), LT("小于"), LTE("小于等于")
}

data class Rule(
    val indicator: IndicatorType = IndicatorType.RSI,
    val op: CompareOp = CompareOp.LT,
    val value: Double = 30.0,
    val period: Int = 14, // MA/EMA/RSI 周期，可手机编辑
)

enum class StrategyKind(val label: String) {
    /** 指标规则 OR 组合 */
    RULES("指标规则"),
    /** 内置/可参数化算法（可由 LLM 写参数与说明） */
    ALGO("算法配置"),
    /** 可训练小模型（逻辑回归等，本地训练/推理） */
    MODEL("模型"),
}

/**
 * 算法 ID（引擎内实现；LLM 只改 params / 说明，不直接跑任意代码）。
 * TREND_FOLLOW  单边/顺势
 * PEARSON_TRIPLE 皮尔逊三曲线共振
 * BREAKOUT      近端高低突破
 */
/**
 * 模型 ID（引擎内实现；可手动训练权重，LLM 可改阈值/说明）。
 * LOGREG_V1  逻辑回归：特征=RSI/MACD/BOLL/动量等，标签=下一根涨跌
 */
object ModelIds {
    /** 本地可训练逻辑回归（可改参） */
    const val LOGREG_V1 = "LOGREG_V1"
    /** 卡尔曼趋势：本地纯计算，自适应跟踪价格斜率 */
    const val KALMAN_V1 = "KALMAN_V1"
    /** 多因子共识：动量+回归+趋势质量同向才开仓（少而准） */
    const val ENSEMBLE_V1 = "ENSEMBLE_V1"
    /** 状态切换：趋势市跟动量、震荡市做回归 */
    const val REGIME_V1 = "REGIME_V1"
    /** 第三方远程 HTTP（可接自建 Kronos 推理服务） */
    const val REMOTE_HTTP = "REMOTE_HTTP"
    /** 在线 AI 智能体预测（DeepSeek/Grok 等，需 API） */
    const val ONLINE_AI = "ONLINE_AI"
    /** 内置可下载离线包 id 前缀 */
    const val OFF_PREFIX = "off_"
    /** 本地无需下载即可用的模型 */
    val localBuiltin = listOf(LOGREG_V1, KALMAN_V1, ENSEMBLE_V1, REGIME_V1)
    val core = listOf(LOGREG_V1, KALMAN_V1, ENSEMBLE_V1, REGIME_V1, ONLINE_AI, REMOTE_HTTP)
    fun isOfflinePack(id: String) = id.startsWith(OFF_PREFIX)
    fun isLocked(id: String) = isOfflinePack(id) || id == ONLINE_AI
    fun needsTrain(id: String) = id == LOGREG_V1
    fun label(id: String) = when {
        id == LOGREG_V1 -> "本地可训练 LR"
        id == KALMAN_V1 -> "卡尔曼趋势"
        id == ENSEMBLE_V1 -> "多因子共识"
        id == REGIME_V1 -> "状态切换"
        id == REMOTE_HTTP -> "远程HTTP/Kronos"
        id == ONLINE_AI -> "在线 AI 预测"
        id == "off_momentum_v1" -> "离线·动量融合"
        id == "off_meanrev_v1" -> "离线·回归融合"
        id == "off_breakout_v1" -> "离线·突破融合"
        id == "off_trend_v1" -> "离线·趋势融合"
        isOfflinePack(id) -> "离线·$id"
        else -> id
    }
}

object AlgoIds {
    const val TREND_FOLLOW = "TREND_FOLLOW"
    const val PEARSON_TRIPLE = "PEARSON_TRIPLE"
    const val BREAKOUT = "BREAKOUT"
    /** 量能单边顺势：量能放大 + EMA/MACD 定方向，只做当前单边，可同向追单 */
    const val VOLUME_TREND = "VOLUME_TREND"
    /** 效率比稀疏顺势：高胜率少开仓，适合大金额 */
    const val ER_TREND = "ER_TREND"
    val all = listOf(ER_TREND, VOLUME_TREND, PEARSON_TRIPLE, TREND_FOLLOW, BREAKOUT)
    fun label(id: String) = when (id) {
        TREND_FOLLOW -> "顺势/单边"
        PEARSON_TRIPLE -> "皮尔逊三曲线"
        BREAKOUT -> "突破"
        VOLUME_TREND -> "量能单边顺势"
        ER_TREND -> "效率比稀疏顺势"
        else -> id
    }
}


/**
 * 算法/模型默认参数：新建、切换类型、LLM 空参、归一化时统一从此取，
 * 避免界面与回测出现空 algoParams（如缺 p3）。
 */
object StrategyParamDefaults {
    fun algo(algoId: String): Map<String, Double> = when (algoId) {
        AlgoIds.PEARSON_TRIPLE -> mapOf(
            "p1" to 6.0, "p2" to 14.0, "p3" to 28.0,
            "window" to 36.0, "minCorr" to 0.62, "cooldown" to 8.0,
            "sameSideGap" to 16.0, "entryMode" to 1.0, "pullback" to 1.0,
            "rsiBuyMax" to 58.0, "rsiSellMin" to 42.0,
            "posBuyMax" to 0.72, "posSellMin" to 0.28,
            "minSlopePct" to 0.00003,
        )
        AlgoIds.VOLUME_TREND -> mapOf(
            "fast" to 8.0, "slow" to 21.0,
            "volPeriod" to 20.0, "volMult" to 1.5,
            "macdConfirm" to 1.0, "consecutive" to 2.0,
            "biasFlipBars" to 4.0, "minBodyPct" to 0.04,
            "cooldown" to 6.0, "chaseCooldown" to 3.0, "allowChase" to 1.0,
        )
        AlgoIds.ER_TREND -> mapOf(
            // 短周期优先（10m>5m>3m），erLen/cooldown 按 10m 回测调优
            "fast" to 8.0, "slow" to 34.0,
            "erLen" to 12.0, "minER" to 0.22,
            "volPeriod" to 20.0, "volMult" to 1.3,
            "cooldown" to 10.0, "minBodyPct" to 0.025,
            "rsiBuyMax" to 64.0, "rsiSellMin" to 36.0,
            "posMax" to 0.85, "posMin" to 0.15,
        )
        AlgoIds.BREAKOUT -> mapOf(
            "lookback" to 20.0, "cooldown" to 5.0,
        )
        else -> mapOf( // TREND_FOLLOW
            "fast" to 12.0, "slow" to 26.0, "consecutive" to 3.0, "cooldown" to 3.0,
        )
    }

    fun model(modelId: String): Map<String, Double> = when (modelId) {
        ModelIds.KALMAN_V1 -> mapOf(
            "q" to 1e-5, "r" to 1e-3, "velTh" to 0.00015,
            "cooldown" to 10.0, "sameSideGap" to 16.0,
            "posBuyMax" to 0.78, "posSellMin" to 0.22,
        )
        ModelIds.ENSEMBLE_V1 -> mapOf(
            "cooldown" to 12.0, "sameSideGap" to 18.0,
            "minEdge" to 0.08, "votes" to 2.0,
        )
        ModelIds.REGIME_V1 -> mapOf(
            "cooldown" to 10.0, "sameSideGap" to 16.0,
            "erLen" to 20.0, "erTrend" to 0.42, "minEdge" to 0.07,
        )
        else -> mapOf(
            "threshold" to 0.64, "cooldown" to 12.0, "minEdge" to 0.04,
            "confirmBars" to 1.0, "lookback" to 5.0,
        )
    }

    /** 默认在前，raw 覆盖；保证键完整 */
    fun mergeAlgo(algoId: String, raw: Map<String, Double>?): Map<String, Double> {
        val base = algo(algoId)
        if (raw.isNullOrEmpty()) return base
        return base + raw
    }

    fun mergeModel(modelId: String, raw: Map<String, Double>?): Map<String, Double> {
        val base = model(modelId)
        if (raw.isNullOrEmpty()) return base
        return base + raw
    }

    fun formatAlgoLines(algoId: String, raw: Map<String, Double>? = null): String =
        mergeAlgo(algoId, raw).entries.joinToString("\n") { "${it.key}=${it.value}" }

    fun formatModelLines(modelId: String, raw: Map<String, Double>? = null): String =
        mergeModel(modelId, raw).entries.joinToString("\n") { "${it.key}=${it.value}" }
}

data class StrategyConfig(
    val id: String,
    val title: String,
    val enabled: Boolean = false,
    val kind: StrategyKind = StrategyKind.RULES,
    val buyRules: List<Rule> = listOf(Rule(IndicatorType.RSI, CompareOp.LT, 30.0, 14)),
    val sellRules: List<Rule> = listOf(Rule(IndicatorType.RSI, CompareOp.GT, 70.0, 14)),
    /** 算法 ID，见 AlgoIds */
    val algoId: String = AlgoIds.TREND_FOLLOW,
    /**
     * 算法参数（LLM 可写）。常用键：
     * TREND_FOLLOW: fast=12 slow=26 consecutive=3 cooldown=3
     * PEARSON_TRIPLE: p1=5 p2=10 p3=20 window=30 minCorr=0.6 cooldown=2
     * BREAKOUT: lookback=20 cooldown=5
     * VOLUME_TREND: fast/slow/volPeriod/volMult/macdConfirm/cooldown/chaseCooldown/allowChase
     * ER_TREND: fast/slow/erLen/minER/volMult/cooldown/rsiBuyMax/rsiSellMin（高胜率少开仓）
     */
    val algoParams: Map<String, Double> = emptyMap(),
    /** 给人看/给 LLM 的算法意图说明（可中文） */
    val algoNote: String = "",
    /** 模型 ID，见 ModelIds */
    val modelId: String = ModelIds.LOGREG_V1,
    /**
     * 模型推理参数（非权重）：
     * threshold=0.55  score≥阈值出多，≤1-阈值出空
     * cooldown=3  信号冷却根数
     * lookback=5  动量回看
     */
    val modelParams: Map<String, Double> = mapOf(
        "threshold" to 0.64,
        "cooldown" to 12.0,
        "minEdge" to 0.04,
        "confirmBars" to 1.0,
        "lookback" to 5.0,
    ),
    /**
     * 训练得到的权重：键 bias / f0..fn，与 ModelEngine 特征顺序一致。
     * 空 = 未训练，使用内置默认权重。
     */
    val modelWeights: Map<String, Double> = emptyMap(),
    val modelNote: String = "",
    /** 最近一次训练摘要（样本数、准确率等） */
    val modelTrainReport: String = "",
    /**
     * 本策略生效的交易周期（3m/5m/10m/30m/1h）。
     * 空列表 = 仅跟随行情页当前选中周期，避免在其它周期产生噪音信号。
     */
    val tradeIntervals: List<String> = emptyList(),
    /**
     * 第三方模型 HTTP 端点（modelId=REMOTE_HTTP 时必填）。
     * POST JSON: {symbol, interval, features:{...}, close, openTime}
     * 响应 JSON: {"score":0.0~1.0} 或 {"side":"B"|"S","score":0.7}
     */
    val modelEndpoint: String = "",
    /** 离线金融因子模型 ID（FinancialFactorEngine） */
    val financeId: String = "",
    val financeParams: Map<String, Double> = emptyMap(),
    /** 融合权重：分类器 / 金融因子 / 在线AI */
    val wClassifier: Double = 1.0,
    val wFinance: Double = 0.0,
    val wOnline: Double = 0.0,
    /**
     * 持久化回测胜率（点「评估胜率」写入，显示在策略标题旁；不依赖启用）。
     * lastWinRatePct < 0 表示尚未评估。
     */
    val lastWinRatePct: Double = -1.0,
    val lastEvalTrades: Int = 0,
    val lastEvalReturnPct: Double = 0.0,
    val lastEvalDetail: String = "",
    val lastEvalAtMs: Long = 0L,
)

data class StrategyOptimizeResult(
    val strategy: StrategyConfig,
    val report: String,
    val winRate: Double,
    val trades: Int,
    val created: Boolean,
)

data class SignalMark(val openTime: Long, val side: String, val price: Double, val tag: String = "")

/** AI 对单条信号的评估（可与真实下单解耦） */
data class AiEvalResult(
    val winRatePct: Double? = null,
    val summary: String = "",
    val passThreshold: Boolean? = null,
    val thresholdPct: Double = 55.0,
    val error: String? = null,
)

data class SignalNotifyPayload(
    val mark: SignalMark,
    val interval: String,
    val intervalWinRatePct: Double,
    val intervalTrades: Int = 0,
    val ai: AiEvalResult? = null,
    /** 1m_confirm | ht_native */
    val source: String = "1m_confirm",
)

data class SimTrade(
    val id: String,
    val symbol: String,
    val interval: String,
    val side: String,
    val entryTime: Long,
    val entryPrice: Double,
    val exitTime: Long,
    val exitPrice: Double,
    val pnlPct: Double,
    val win: Boolean,
    /** 1m_confirm | ht_native | model | 空=回测；Gson 旧数据可能为 null */
    val source: String? = "",
)

data class Stats(
    val trades: Int = 0,
    val wins: Int = 0,
    val losses: Int = 0,
    val winRate: Double = 0.0,
    val totalReturnPct: Double = 0.0,
)

/** 行情页当前方向预测 */
data class DirectionPreview(
    /** B / S / NEUTRAL */
    val side: String,
    /** 看多 / 看空 / 观望 */
    val label: String,
    /** 0～100 粗略置信 */
    val confidencePct: Double,
    val detail: String,
)

/** 图表叠加指标（可运行时开关，无需重新打包） */
data class ChartIndicatorPref(
    val id: String,
    val name: String,
    val enabled: Boolean = false,
    val period: Int = 20,
    val colorArgb: Long = 0xFF42A5F5,
)

/** Chat 临时绘图：斐波那契等 */
data class ChartOverlay(
    val id: String,
    val type: String, // fib | hline | note
    val values: List<Double> = emptyList(),
    val label: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

data class HibtSettings(
    val apiBase: String = "https://api.hibt0.com",
    val authToken: String = "",
    val xAuthToken: String = "",
    val vParam: String = "",
    /** 自动 v：下单/持仓=Base64(毫秒时间戳)；余额=明文毫秒时间戳 */
    val vAutoTimestamp: Boolean = true,
    val bgetKey: String = "HotsCoinLimboA@1",
    val bgetId: String = "",
    val langCode: String = "zh_CN",
    val clientType: String = "web", // web | h5
    /** 下单 Origin/Referer，与官网一致可降低 405/风控 */
    val origin: String = "https://m.hibt.com",
    val referer: String = "https://m.hibt.com/",
    /** WebView 起始/线路地址，用于控制访问线路 */
    val webHomeUrl: String = "https://m.hibt.com/",
    /** WebView Cookie 串，原生下单与手动一致 */
    val cookieHeader: String = "",
    val autoTrade: Boolean = false,
    val aiEvaluate: Boolean = false,
    val aiMinWinRate: Double = 55.0, // 百分比
    val defaultAmount: Double = 3.0,
    val dryRun: Boolean = true, // 默认模拟，避免误真实下单
    /** WebView 注入下单等待脚本回调超时（秒），默认 45，建议 20–120 */
    val placeTimeoutSec: Int = 45,
    /**
     * 自动下单多选周期（与行情页全局 interval 解耦）。
     * 合法：5m / 10m / 30m / 1h
     */
    val autoIntervals: List<String> = listOf("3m", "5m", "10m", "30m", "1h"),
    /**
     * UI 下单失败后是否降级走固化API/原生猜参。
     * 默认关闭：避免错误 API 误下单；需先 UI 成功固化模板后再按需开启。
     */
    val apiFallbackEnabled: Boolean = false,
    /** 大单边行情防追单：同向连续强势 K 线时跳过同向自动下单 */
    val antiChaseEnabled: Boolean = true,
    /** 检测窗口 K 线根数（1m 主源） */
    val antiChaseBars: Int = 6,
)

data class AppSettings(
    val binanceBaseUrl: String = "https://data-api.binance.vision",
    val symbol: String = "BTCUSDT",
    val interval: String = "10m",
    val klineLimit: Int = 1000, // 足够历史，指标/回测更稳
    val strategyRunning: Boolean = true,
    /**
     * 信号模式一：1m 策略触发 + 高周期软确认（低延迟，过滤噪声）。
     * 与 signalModeHtNative 可同时开，信号更多。
     */
    val signalMode1mConfirm: Boolean = true,
    /**
     * 信号模式二：在 3m/5m/10m/30m/1h 上直接跑策略（周期原生，信号更多）。
     */
    val signalModeHtNative: Boolean = true,
    val backgroundEnabled: Boolean = true,
    val notifyVibrate: Boolean = true, // 信号通知默认震动
    val llmBaseUrl: String = "https://api.openai.com/v1",
    val llmApiKey: String = "",
    val llmModel: String = "gpt-4o-mini",
    /** AI 评估 / 对话 HTTP 超时（秒）。原 poll 内硬编码 8s 易超时，默认 60 */
    val llmTimeoutSec: Int = 60,
    /** 评估/短答最大输出 token，越小越省（信号评估建议 32～128） */
    val llmMaxTokens: Int = 512,
    val llmTemperature: Float = 0.3f,
    /** DeepSeek 等：关闭 thinking 可大幅减少输出 token */
    val llmThinkingEnabled: Boolean = false,
    /** AI 评估只取最近 N 根 K 线摘要 */
    val llmEvalMaxBars: Int = 40,
    /**
     * LLM 策略调优默认迭代轮次（chat/策略页未写「轮次N」时使用）。
     * 过少（如固定2）易导致样本反馈不足、结果失真；建议 3～6。
     */
    val llmOptimizeRounds: Int = 4,
    /**
     * LLM 策略优化 / 模型训练 / 校准时拉取的历史 K 线宽度。
     * 越大回测样本越多、调优更稳，但更慢更耗流量；建议 500～1500。
     */
    val llmTrainKlineLimit: Int = 800,
    val onboardingDone: Boolean = false,
    val chartIndicators: List<ChartIndicatorPref> = listOf(
        ChartIndicatorPref("ma7", "MA7", false, 7, 0xFF42A5F5),
        ChartIndicatorPref("ma25", "MA25", false, 25, 0xFFFFA726),
        ChartIndicatorPref("ma99", "MA99", false, 99, 0xFFAB47BC),
        ChartIndicatorPref("ema12", "EMA12", false, 12, 0xFF26C6DA),
        ChartIndicatorPref("boll20", "BOLL20", false, 20, 0xFF78909C),
        ChartIndicatorPref("rsi14", "RSI14", false, 14, 0xFFEC407A),
    ),
    /** 行情图绘制当前启用策略的基准线（均线/布林/算法快慢线等） */
    val showStrategyBaselines: Boolean = true,
    /** 活跃策略：过阈值信号做本地模拟 */
    val liveSimEnabled: Boolean = true,
    /**
     * 信号预测最低阈值(%)：
     * - 开启「评估逆转」时：原方向估胜率低于此值 → 逆转做反手（通知/模拟/下单用新方向）
     * - 关闭「评估逆转」时：低于此值不模拟、不通知
     * AI开用AI胜率；AI关用本地算法分（逆转开）或周期回测胜率（逆转关）。
     * 0 = 不限制（不逆转、不过滤）。
     */
    val signalMinPredictPct: Double = 0.0,
    /**
     * 是否启用信号评估逆转。开：低于 signalMinPredictPct 做反手；关：低于阈值则丢弃。
     */
    val signalReverseEnabled: Boolean = true,
    /** @deprecated 已合并到 signalMinPredictPct，保留字段仅兼容旧配置 */
    val signalReverseBelowPct: Double = 48.0,
    /** 模拟综合胜率低于该值(%) 触发 LLM 自动调优 */
    val liveSimMinWinRatePct: Double = 48.0,
    /** 连续亏损笔数达到后触发调优 */
    val liveSimMaxConsecutiveLosses: Int = 3,
    /** 至少累计模拟笔数后才允许自动调优 */
    val liveSimMinTradesBeforeRetune: Int = 5,
    val liveSimAutoRetune: Boolean = true,
    val hibt: HibtSettings = HibtSettings(),
)
