package za.co.volatilitiesindicator.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor

class DerivConnectionService : Service() {

    inner class LocalBinder : Binder() {
    fun getService(): DerivConnectionService = this@DerivConnectionService
    }

    private val binder = LocalBinder()

    @Volatile
    private var activityCallback: DerivApiClient.Callback? = null

    @Volatile
    private var activePlatformUserId: String = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val availableInternetNetworks = Collections.newSetFromMap(ConcurrentHashMap<Network, Boolean>())
    @Volatile private var internetWasLost = false
    private val subscribedContracts = Collections.newSetFromMap(ConcurrentHashMap(mapOf(0L to true)).apply { clear() })
        private val serviceHandler = Handler(Looper.getMainLooper())
    private var candleRefreshTickCount = 0
    @Volatile private var enginePublishInFlight = false
    // Same fallback DNS as MainActivity: system DNS first, then
    // DNS-over-HTTPS, so background publish/poll survives carrier
    // DNS failures instead of silently dying.
    private val fallbackDns = object : okhttp3.Dns {
        private val dohClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .build()

        override fun lookup(hostname: String): List<java.net.InetAddress> {
            try {
                val sys = okhttp3.Dns.SYSTEM.lookup(hostname)
                if (sys.isNotEmpty()) return sys
            } catch (_: Exception) { }

            val endpoints = listOf(
                "https://" + listOf("dns", "google").joinToString(".") + "/resolve",
                "https://" + listOf("cloudflare-dns", "com").joinToString(".") + "/dns-query"
            )

            for (ep in endpoints) {
                try {
                    val queryUrl = "$ep?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A"
                    val req = Request.Builder()
                        .url(queryUrl)
                        .header("Accept", "application/dns-json")
                        .build()
                    val body = dohClient.newCall(req).execute().use { resp ->
                        resp.body?.string().orEmpty()
                    }
                    val answers = JSONObject(body).optJSONArray("Answer") ?: continue
                    val addrs = ArrayList<java.net.InetAddress>()
                    for (i in 0 until answers.length()) {
                        val ans = answers.optJSONObject(i) ?: continue
                        if (ans.optInt("type") == 1) {
                            val ip = ans.optString("data").trim()
                            if (ip.isNotEmpty()) addrs.add(java.net.InetAddress.getByName(ip))
                        }
                    }
                    if (addrs.isNotEmpty()) return addrs
                } catch (_: Exception) { }
            }
            throw java.net.UnknownHostException("Unable to resolve host $hostname")
        }
    }
    private val engineHttpClient = OkHttpClient.Builder()
        .dns(fallbackDns)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    @Volatile private var engineCommandInFlight = false
    private val candleRefreshTask = object : Runnable {
        override fun run() {
            if (candleRefreshTickCount % 4 == 0) {
                client.refreshHistoricalCandles()
            }
            candleRefreshTickCount++
            if (!accountConnected && !client.isConnected() && !client.isConnecting() && !client.isManuallyDisconnected()) {
                reconnectStoredSessionIfAllowed()
            } else if (accountConnected) {
                val nowEpoch = System.currentTimeMillis() / 1000L
                positions.values
                    .filter { it.status == "CLOSING" && it.lastSellAttemptEpoch > 0L && nowEpoch - it.lastSellAttemptEpoch > 30L }
                    .forEach { pos ->
                        pos.status = "OPEN"
                        pos.trailingClosePending = false
                        pos.trailingCloseRejected = true
                        pos.lastSellError = "Sell response timeout; retrying at market"
                        savePositions()
                        pollPositionSnapshot(pos.contractId)
                    }
                positions.values
                    .filter { (it.status == "OPEN" || it.status == "CLOSING") && it.contractId > 0L }
                    .forEach { pos ->
                        if (pos.contractId !in subscribedContracts) {
                            subscribePosition(pos.contractId)
                        } else {
                            pollPositionSnapshot(pos.contractId)
                        }
                    }
            }
            publishEngineStatus()
            pollEngineCommand()
            serviceHandler.postDelayed(this, 15_000L)
        }
    }
   // --- THREAD-SAFE SHARED ENGINE STATE ---
        val indexes = listOf(
        "R_10", "R_25", "R_50", "R_75", "R_100",
        "1HZ10V", "1HZ15V", "1HZ25V", "1HZ30V", "1HZ50V", "1HZ75V", "1HZ90V", "1HZ100V"
    )
    val latestPrices = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val latestTickEpochs = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val candlesByIndex = ConcurrentHashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    val m15CandlesByIndex = ConcurrentHashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    val dailyLevels = ConcurrentHashMap(mapOf("R_10" to (0.0 to 0.0))).apply { clear() }
    val positions = ConcurrentHashMap(mapOf("init" to Position("init", "R_10", "RISE", "ORIGINAL", 0.0))).apply { clear() }
    val pendingRequests = ConcurrentHashMap(mapOf(0 to "")).apply { clear() }
    val orderBlocks = ConcurrentHashMap(mapOf("init" to OrderBlockState("RISE", 0.0, 0.0, 0L))).apply { clear() }
    val activeOrderBlocksByIndex = ConcurrentHashMap<String, MutableList<OrderBlockState>>()
    val activeLiquiditySweepsByIndex = ConcurrentHashMap<String, MutableList<LiquiditySweepState>>()
    val orderBlockPool get() = activeOrderBlocksByIndex
    private val activeSetupWindowSec = 30L * 24L * 3600L
    private val h1ObWindowSec = 8L * 3600L
    private val m15ObWindowSec = 6L * 3600L
    private val executionDurationSec = 3L * 3600L
    // The 6H window is for the 15M CHoCH to confirm after the 15M OB is
    // identified. Execution then has only a 15-minute recovery grace,
    // capped by the 6H deadline. After that the setup is missed, cleared,
    // and released so it cannot enter stale or block fresher setups.
    private val m15ExecutionGraceSec = 15L * 60L
    val h1MarketStructure = ConcurrentHashMap(mapOf("R_10" to "")).apply { clear() }
    val h1SweepLevel = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val h1SweepTime = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val h1ChochLevel = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val h1ChochTime = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val h1BosLevel = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val h1BosTime = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val h1SwingHighPrice = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val h1SwingHighEpoch = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val h1SwingLowPrice = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val h1SwingLowEpoch = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val h1StructureEpoch = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val obStatus = ConcurrentHashMap(mapOf("R_10" to "")).apply { clear() }
    val freshChochDirection = ConcurrentHashMap(mapOf("R_10" to "")).apply { clear() }
    val freshChochEpoch = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val freshChochPrice = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val touchedOrderBlockEpochs = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val invalidatedSweepEpochs = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    // --- INDEPENDENT BULLISH & BEARISH PIPELINE STATE ---
    val bullishSweepLevel = ConcurrentHashMap<String, Double>()
    val bullishSweepTime = ConcurrentHashMap<String, Long>()
    val bullishChochLevel = ConcurrentHashMap<String, Double>()
    val bullishChochTime = ConcurrentHashMap<String, Long>()
    val bullishStructure = ConcurrentHashMap<String, String>()
    val bullishOrderBlocks = ConcurrentHashMap<String, OrderBlockState>()
    val bearishSweepLevel = ConcurrentHashMap<String, Double>()
    val bearishSweepTime = ConcurrentHashMap<String, Long>()
    val bearishChochLevel = ConcurrentHashMap<String, Double>()
    val bearishChochTime = ConcurrentHashMap<String, Long>()
    val bearishStructure = ConcurrentHashMap<String, String>()
    val bearishOrderBlocks = ConcurrentHashMap<String, OrderBlockState>()
    // Step 1 is CURRENT structure, from the latest closed H1 candles.
    // A setup identified when structure agreed in the past must not stay
    // alive after H4/H1 stop agreeing with its direction.
    val currentH4Structure = ConcurrentHashMap<String, String>()
    val currentH1Structure = ConcurrentHashMap<String, String>()
    @Volatile var marketFeedConnected = false
    @Volatile var accountConnected = false
    @Volatile var activeAccountId = ""
    @Volatile var executionMode = "DEMO"
    @Volatile var availableBalance = 0.0
    @Volatile var dailyCapital = 0.0
    @Volatile var accountCurrency = "USD"
    @Volatile var tradingDayKey = ""
    @Volatile var autoTradingEnabled = false
    @Volatile var platformUserRole = "user"
    @Volatile var investorPlanCode = ""
    @Volatile var investorPlanStatus = ""
    @Volatile var planStartCapital = 0.0
    @Volatile var availableDerivAccounts: List<DerivApiClient.DerivAccountInfo> = emptyList()

    private var requestCounter = 7000
    private val pendingContractsForRequests = ConcurrentHashMap<Int, String>()
    private val contractDurationCache = ConcurrentHashMap<String, String>()
    private val lastH1EvalEpoch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastM15EvalEpoch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val entryCandleRefreshAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Required sequence. Every step stands alone:
    // 1) Market structure agrees bullish or bearish.
    // 2) Fair Value Gap identified.
    // 3) 1H Order Block identified.
    // 4) 1H Order Block mitigated.
    // 5) First 15M CHoCH confirmed.
    // 6) Execution 1: TOUCH, 3% of daily capital, 6 hours.
    // 7) Retest to stop losses.
    // 8) Second 15M CHoCH confirmed.
    // 9) Execution 2: TOUCH + RISE/FALL, 3% each, remaining time of
    //    Execution 1, with the same profit protection as Execution 1.
    @Volatile private var lastPositionsSaveAt = 0L
    private val positionsSaveLock = Any()
    val consumedEngineSignals = Collections.newSetFromMap(ConcurrentHashMap(mapOf("init" to true)).apply { clear() })
    val originalTriggered = Collections.newSetFromMap(ConcurrentHashMap(mapOf("init" to true)).apply { clear() })

    private val settingsPrefs by lazy { getSharedPreferences("vi_settings", MODE_PRIVATE) }
    private val oauthPrefs by lazy { SecureTokenStore.oauthPrefs(this) }
    private val platformPrefs by lazy { SecureTokenStore.platformPrefs(this) }
    private val obPrefs by lazy { getSharedPreferences("vi_persistent_order_blocks", MODE_PRIVATE) }
    private val tradePrefs get() = getSharedPreferences(
        "vi_trade_engine_${activePlatformUserId.ifBlank { "default" }}_${executionMode.lowercase(Locale.US)}_${activeAccountId.ifBlank { "default" }}",
        MODE_PRIVATE
    )
        data class OrderBlockState(
        val direction: String,
        val low: Double,
        val high: Double,
        val identifiedEpoch: Long,
        val originEpoch: Long = identifiedEpoch,
        val setupMode: String = "REVERSAL",
        var obKind: String = "",
        var marketStructure: String = "",
        var h1SweepPrice: Double = 0.0,
        var h1SweepEpoch: Long = 0L,
        var h1ChochPrice: Double = 0.0,
        var h1ChochEpoch: Long = 0L,
        var h1BosPrice: Double = 0.0,
        var h1BosEpoch: Long = 0L,
        var touched: Boolean = false,
        var touchedEpoch: Long = 0L,
        var touchedCandleHigh: Double = 0.0,
        var touchedCandleLow: Double = 0.0,
        var m15SwingPrice: Double = 0.0,
        var m15SwingEpoch: Long = 0L,
        var entryObLow: Double = 0.0,
        var entryObHigh: Double = 0.0,
        var entryObEpoch: Long = 0L,
        var entryObIdentifiedEpoch: Long = 0L,
        var m15ObTouched: Boolean = false,
        var m15ObTouchEpoch: Long = 0L,
        var m15ObTouchPrice: Double = 0.0,
        var m15ObRearmRequired: Boolean = false,
        var h1ObRearmRequired: Boolean = false,
        var m15ConfirmationEpoch: Long = 0L,
        var m15ConfirmationClose: Double = 0.0,
        var pinkRevisitConfirmationEpoch: Long = 0L,
        var execution1BlockReason: String = "",
        var execution1BlockEpoch: Long = 0L,
        var execution1BlockClose: Double = 0.0,
        var execution1BlockPinkIdentifiedEpoch: Long = 0L,
        var m15ExpiredIdentifiedEpoch: Long = 0L,
        var chochEpoch: Long = 0L,
        var chochPrice: Double = 0.0,
        var chochClosePrice: Double = 0.0,
        var entryPrice: Double = 0.0,
        var entryEpoch: Long = 0L,
        var consumed: Boolean = false,
        var invalidated: Boolean = false,
        var h4Structure: String = "",
        var h1Structure: String = "",
        var fvgLow: Double = 0.0,
        var fvgHigh: Double = 0.0,
        var fvgEpoch: Long = 0L,
        var fvgMitigatedEpoch: Long = 0L,
        var h1ValidCloseEpoch: Long = 0L,
        var h1ValidClosePrice: Double = 0.0,
        var firstExecutionEpoch: Long = 0L,
        var firstEntryPrice: Double = 0.0,
        var firstOriginalId: String = "",
        var firstStake: Double = 0.0,
        var firstDurationSeconds: Long = 0L,
        var firstExpiryEpoch: Long = 0L,
        var retestSweepEpoch: Long = 0L,
        var retestSweepPrice: Double = 0.0,
        var retestConfirmationEpoch: Long = 0L,
        var retestConfirmationClose: Double = 0.0,
        var secondExecutionEpoch: Long = 0L,
        var secondEntryPrice: Double = 0.0,
        var secondTouchStake: Double = 0.0,
        var secondRiseFallStake: Double = 0.0,
        var secondDurationSeconds: Long = 0L,
        var secondExpiryEpoch: Long = 0L
    )

    data class LiquiditySweepState(
        val direction: String,
        val level: Double,
        val sweepEpoch: Long,
        var extremePrice: Double = 0.0,
        var chochPrice: Double = 0.0,
        var chochEpoch: Long = 0L,
        var status: String = "WAITING H1 CHoCH",
        var mode: String = "REVERSAL"
    )

    data class Position(
        val localId: String,
        val symbol: String,
        var direction: String,
        var role: String,
        var stake: Double,
        var originalId: String = "",
        var engineType: String = "",
        var contractId: Long = 0L,
        var profit: Double = 0.0,
        var status: String = "PROPOSAL",
        var canSell: Boolean = false,
        var closedAt: Long = 0L,
        var expiryEpoch: Long = 0L,
        var openedAtEpoch: Long = 0L,
        var originalSignalDirection: String = "",
        var entryMssDirection: String = "",
        var entryMssCloseEpoch: Long = 0L,
        var entryChochDirection: String = "",
        var entryChochCloseEpoch: Long = 0L,
        var entryMssPrice: Double = 0.0,
        var entryChochPrice: Double = 0.0,
        var entryLastCandleClosePrice: Double = 0.0,
        var entryLastCandleCloseEpoch: Long = 0L,
        var executionEpoch: Long = 0L,
        var trailingActivated: Boolean = false,
        var trailingPeakPercent: Double = 0.0,
        var peakProfitRecorded: Boolean = false,
        var trailingStopPercent: Double = 0.0,
        var trailingFloorMissed: Boolean = false,
        var trailingClosePending: Boolean = false,
        var trailingCloseRejected: Boolean = false,
        var trailingCloseFloorPrice: Double = 0.0,
        var trailingCloseAttempts: Int = 0,
        var lastSellAttemptEpoch: Long = 0L,
        var lastSellError: String = "",
        var basketClosePending: Boolean = false,
        var basketCloseAtMarket: Boolean = false,
        var basketNetPercent: Double = 0.0,
        var basketPeakPercent: Double = 0.0,
        var basketStopPercent: Double = 0.0,
        var basketTrailingActivated: Boolean = false,
        var basketFloorMissed: Boolean = false,
        var scale20Triggered: Boolean = false,
        var scale30Triggered: Boolean = false,
        var scale40Triggered: Boolean = false,
        var scale50Triggered: Boolean = false,
        var scale60Triggered: Boolean = false,
        var scale80Triggered: Boolean = false,
        var initialStake: Double = stake,
        var exitPrice: Double = 0.0,
        var auditStage1Text: String = "",
        var auditStage2Text: String = "",
        var auditStage3Text: String = "",
        var auditStage4Text: String = "",
        var auditStage5Text: String = "",
        var auditStage6Text: String = "",
        var auditStage7Text: String = "",
        var auditStage8Text: String = "",
        var auditStage9Text: String = "",
        var setupKey: String = "",
        var contractType: String = "",
        var durationSeconds: Long = 0L
    )
    fun getPlatformUserId(): String = activePlatformUserId

    private fun prefDouble(key: String, default: Double = 0.0): Double =
        try {
            tradePrefs.getString(key, null)?.toDoubleOrNull()
                ?: tradePrefs.getFloat(key, default.toFloat()).toDouble()
        } catch (_: ClassCastException) {
            tradePrefs.getFloat(key, default.toFloat()).toDouble()
        }

    fun setPlatformUser(userId: String) {
        val normalized = userId.trim()
        if (normalized == activePlatformUserId) return
        if (activeAccountId.isNotBlank()) savePositions()
        if (activePlatformUserId.isNotBlank() || client.isConnected() || client.isConnecting()) {
            client.disconnectAccount()
        }
        activePlatformUserId = normalized
        accountConnected = false
        activeAccountId = ""
        availableBalance = 0.0
        dailyCapital = 0.0
        tradingDayKey = ""
        planStartCapital = 0.0
        platformUserRole = "user"
        investorPlanCode = ""
        investorPlanStatus = ""
        availableDerivAccounts = emptyList()
        pendingRequests.clear()
        pendingContractsForRequests.clear()
        subscribedContracts.clear()
        positions.clear()
        originalTriggered.clear()
        loadPositions()
        tradingDayKey = tradePrefs.getString("day_key", "").orEmpty()
        dailyCapital = prefDouble("daily_capital")
    }
    fun updatePlatformPolicy(role: String, planCode: String, planStatus: String) {
        platformUserRole = role.trim().lowercase(Locale.US).ifBlank { "user" }
        investorPlanCode = planCode.trim().uppercase(Locale.US)
        investorPlanStatus = planStatus.trim().lowercase(Locale.US)
        settingsPrefs.edit()
            .putString("platform_user_role", platformUserRole)
            .putString("investor_plan_code", investorPlanCode)
            .putString("investor_plan_status", investorPlanStatus)
            .apply()
        if (availableBalance > 0.0) {
            ensurePlanBaselineCapital(availableBalance)
        }
    }
    private fun ensurePlanBaselineCapital(currentBalance: Double) {
        if (currentBalance <= 0.0) return
        val isCappedRole = platformUserRole == "user" || platformUserRole == "investor"
        if (!isCappedRole) return
        val key = "plan_start_cap_${investorPlanCode.ifBlank { "DEFAULT" }}"
        val saved = prefDouble(key)
        if (saved <= 0.0) {
            planStartCapital = currentBalance
            tradePrefs.edit().putString(key, currentBalance.toString()).apply()
        } else {
            planStartCapital = saved
        }
    }
    fun canOpenNewTradeByPolicy(): Boolean {
        if (activePlatformUserId.isBlank()) return false
        if (platformUserRole == "admin" || platformUserRole == "trader") return true
        if (platformUserRole == "investor" &&
            investorPlanStatus != "approved" && investorPlanStatus != "active") return false
        if (platformUserRole != "user" && platformUserRole != "investor") return false

        val today = utcDayKey(System.currentTimeMillis() / 1000L)
        val openBal = prefDouble("cycle_open_$today", dailyCapital).takeIf { it > 0.0 } ?: dailyCapital
        if (openBal > 0.0) {
            val todayClosedPl = positions.values
                .filter { it.status == "CLOSED" && it.closedAt > 0L && utcDayKey(it.closedAt) == today }
                .sumOf { it.profit }
            val todayOpenPl = positions.values
                .filter { it.status != "CLOSED" && !it.status.startsWith("ERROR") }
                .sumOf { it.profit }
            val dailyProfitPct = ((todayClosedPl + todayOpenPl) / openBal) * 100.0
            if (dailyProfitPct >= 3.0) return false
        }

        if (investorPlanCode == "U") return true
        val baseline = planStartCapital.takeIf { it > 0.0 } ?: availableBalance
        if (baseline > 0.0) {
            val targetMultiplier = when (investorPlanCode) {
                "B" -> 2.00
                "A" -> 1.50
                else -> 1.50
            }
            if (availableBalance >= baseline * targetMultiplier) return false
        }
        return true
    }
    fun setAutoTrading(enabled: Boolean) {
        autoTradingEnabled = enabled
        settingsPrefs.edit().putBoolean("auto_trading_enabled", enabled).apply()
        if (enabled && accountConnected) {
            indexes.forEach { sym ->
                m15CandlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
                latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
            }
        }
    }
    fun onManualRefreshM15(symbol: String) {
        m15CandlesByIndex[symbol]?.let { evaluateOrderBlockTouchState(symbol, it) }
        latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
    }
    fun switchExecutionMode(mode: String, forceReload: Boolean = false, targetAccountId: String? = null) {
        val normalized = if (mode.equals("REAL", true)) "REAL" else "DEMO"
        if (!forceReload && executionMode == normalized && tradingDayKey.isNotBlank()) return
        if (activeAccountId.isNotBlank()) savePositions()
        executionMode = normalized
        if (targetAccountId != null) activeAccountId = targetAccountId
        planStartCapital = 0.0
        pendingRequests.clear()
        pendingContractsForRequests.clear()
        subscribedContracts.clear()
        oauthPrefs.edit().putString("oauth_mode", executionMode).apply()
        positions.clear()
        originalTriggered.clear()
        consumedEngineSignals.clear()
        consumedEngineSignals.addAll(tradePrefs.getStringSet("consumed_engine_signals", emptySet()) ?: emptySet())
        tradingDayKey = tradePrefs.getString("day_key", "").orEmpty()
        dailyCapital = prefDouble("daily_capital")
        if (activePlatformUserId.isNotBlank()) {
            platformUserRole = settingsPrefs.getString("platform_user_role", "user").orEmpty().ifBlank { "user" }
            investorPlanCode = settingsPrefs.getString("investor_plan_code", "").orEmpty()
            investorPlanStatus = settingsPrefs.getString("investor_plan_status", "").orEmpty()
        } else {
            platformUserRole = "user"
            investorPlanCode = ""
            investorPlanStatus = ""
        }
        loadPositions()
        if (tradingDayKey.isNotBlank()) {
            originalTriggered.addAll(tradePrefs.getStringSet("triggered_$tradingDayKey", emptySet()) ?: emptySet())
        }
        loadOrderBlockStates()
    }
        val client: DerivApiClient by lazy {
        DerivApiClient(object : DerivApiClient.Callback {

        override fun onConnecting(message: String) {
                accountConnected = false
                subscribedContracts.clear()
                updateNotificationText("Reconnecting to Deriv...")
                activityCallback?.onConnecting(message)
            }

            override fun onAccountsLoaded(accounts: List<DerivApiClient.DerivAccountInfo>) {
                availableDerivAccounts = accounts
                activityCallback?.onAccountsLoaded(accounts)
            }

            override fun onConnected(accountId: String, accountType: String) {
                val connectedMode = if (accountType.equals("REAL", true)) "REAL" else "DEMO"
                val wasAlreadyConnected = accountConnected && activeAccountId == accountId && executionMode == connectedMode
                if (connectedMode != executionMode || activeAccountId != accountId) {
                    switchExecutionMode(connectedMode, forceReload = true, targetAccountId = accountId)
                }
                oauthPrefs.edit()
                    .putString("selected_deriv_account_id", accountId)
                    .putBoolean("deriv_manual_disconnect", false)
                    .apply()
                accountConnected = true
                updateNotificationText("Connected $accountId ($executionMode) · Engine Active 24/7")
                client.requestBalance()
                client.requestOpenTrades()
                m15CandlesByIndex.forEach { (symbol, candles) -> evaluateOrderBlockTouchState(symbol, candles) }
                if (autoTradingEnabled) {
                    indexes.forEach { sym -> latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) } }
                }
                val connectedNotifyKey = "$accountId|$connectedMode"
                if (oauthPrefs.getString("last_connected_notification_key", "") != connectedNotifyKey &&
                    existingConnectedNotificationShown(accountId, connectedMode)
                ) {
                    oauthPrefs.edit()
                        .putString("last_connected_notification_key", connectedNotifyKey)
                        .apply()
                }
                if (!wasAlreadyConnected &&
                    oauthPrefs.getString("last_connected_notification_key", "") != connectedNotifyKey
                ) {
                    oauthPrefs.edit()
                        .putString("last_connected_notification_key", connectedNotifyKey)
                        .apply()
                    postSystemNotification(
                        page = "Accounts",
                        title = "Deriv account connected",
                        body = "$accountId ($connectedMode) is connected.",
                        notifId = 7501,
                        vibrate = false
                    )
                }
                activityCallback?.onConnected(accountId, accountType)
            }

            override fun onBalance(balance: Double, currency: String) {
                if (!balance.isFinite() || balance < 0.0) return
                availableBalance = balance
                if (currency.isNotBlank()) accountCurrency = currency.trim().uppercase(Locale.US)
                ensurePlanBaselineCapital(balance)
                val today = utcDayKey(System.currentTimeMillis() / 1000L)
                if (tradingDayKey != today) {
                    tradingDayKey = today
                    dailyCapital = balance
                    originalTriggered.clear()
                    val editor = tradePrefs.edit()
                        .putString("day_key", today)
                        .putString("daily_capital", balance.toString())
                    if (!tradePrefs.contains("cycle_open_$today")) {
                        editor.putString("cycle_open_$today", balance.toString())
                    }
                    editor.apply()
                } else if (dailyCapital <= 0.0) {
                    dailyCapital = prefDouble("daily_capital", balance)
                }
                activityCallback?.onBalance(balance, accountCurrency)
            }

            override fun onTick(symbol: String, quote: Double, epoch: Long) {
                if (symbol !in indexes || !quote.isFinite()) return
                synchronized(latestTickEpochs) {
                    val prev = latestTickEpochs[symbol] ?: Long.MIN_VALUE
                    if (epoch > 0L && epoch < prev) return
                    if (epoch > 0L) latestTickEpochs[symbol] = epoch
                    latestPrices[symbol] = quote
                }
                marketFeedConnected = true
                checkIntraHourOrderBlockTouch(symbol, quote, epoch)
                if (accountConnected && autoTradingEnabled) {
                    evaluateOriginalEntries(symbol, quote)
                }
                activityCallback?.onTick(symbol, quote, epoch)
            }

            override fun onCandles(symbol: String, candles: List<DerivApiClient.Candle>) {
                if (symbol !in indexes || candles.isEmpty()) return
                marketFeedConnected = true
                val sorted = candles.sortedBy { it.epoch }
                candlesByIndex[symbol] = sorted
                calculatePreviousDailyLevels(symbol, sorted)
                if (lastH1EvalEpoch[symbol] != sorted.last().epoch) {
                    lastH1EvalEpoch[symbol] = sorted.last().epoch
                    evaluateH1OrderBlock(symbol, sorted)
                    reconcileRestoredOriginalPairs(symbol)
                    m15CandlesByIndex[symbol]?.let { evaluateOrderBlockTouchState(symbol, it) }
                    if (accountConnected && autoTradingEnabled) {
                        latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
                    }
                }
                if (!latestPrices.containsKey(symbol)) latestPrices[symbol] = sorted.last().close
                activityCallback?.onCandles(symbol, candles)
            }

            override fun onM15Candles(symbol: String, candles: List<DerivApiClient.Candle>) {
                if (symbol !in indexes || candles.isEmpty()) return
                val sorted = candles.sortedBy { it.epoch }
                m15CandlesByIndex[symbol] = sorted
                if (lastM15EvalEpoch[symbol] != sorted.last().epoch) {
                    lastM15EvalEpoch[symbol] = sorted.last().epoch
                    evaluateOrderBlockTouchState(symbol, sorted)
                    latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
                }
                activityCallback?.onM15Candles(symbol, candles)
            }

            override fun onMarketDataError(symbol: String, message: String) {
                activityCallback?.onMarketDataError(symbol, message)
            }

            override fun onError(message: String) {
                activityCallback?.onError(message)
            }

            override fun onTradeData(json: JSONObject) {
                handleServiceTradeData(json)
                activityCallback?.onTradeData(json)
            }

            override fun onDisconnected() {
                accountConnected = false
                subscribedContracts.clear()
                // Suppressed: no pop-up message when the app cannot
                // connect, for example when there is no data or network.
                // Auto-reconnect continues silently.
                updateNotificationText("Disconnected · Auto-reconnect active")
                activityCallback?.onDisconnected()
            }
        })
        }
            fun attachActivity(callback: DerivApiClient.Callback) {
        activityCallback = callback
    }

    fun detachActivity(callback: DerivApiClient.Callback) {
        if (activityCallback === callback) {
            activityCallback = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        acquireWakeLock()
        registerNetworkCallback()
        createNotificationChannel()
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", false)
        val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        switchExecutionMode(savedMode)
        val notification = buildNotification("Maintaining Deriv connection & 24/7 SMC engine")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Throwable) {
            try { startForeground(NOTIFICATION_ID, notification) } catch (_: Throwable) { }
        }
        client.requestHistoricalCandles()
        serviceHandler.removeCallbacks(candleRefreshTask)
        serviceHandler.postDelayed(candleRefreshTask, 15_000L)
        scheduleWakeupHeartbeat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, buildNotification(if (accountConnected) "Deriv connected ($executionMode)" else "Background service active"))
        } catch (_: Throwable) { }
        acquireWakeLock()
        if (intent?.action == ACTION_HEARTBEAT) {
            val nowSec = System.currentTimeMillis() / 1000L
            val newestTick = latestTickEpochs.values.maxOrNull() ?: 0L
            val ticksStale = newestTick > 0L && (nowSec - newestTick) > 120L
                        if (!accountConnected || !client.isConnected()) {
                if (!client.isConnecting() && !client.isManuallyDisconnected()) {
                    reconnectStoredSessionIfAllowed()
                }
            } else if (ticksStale && !client.isConnecting()) {
                client.requestHistoricalCandles()
                indexes.forEach { sym ->
                    m15CandlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
                    latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
                }
            } else {
                client.refreshHistoricalCandles()
                positions.values
                    .filter { (it.status == "OPEN" || it.status == "CLOSING") && it.contractId > 0L }
                    .forEach { pollPositionSnapshot(it.contractId) }
                indexes.forEach { sym ->
                    m15CandlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
                    latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
                }
            }
            scheduleWakeupHeartbeat()
            return START_STICKY
        }

        if (intent == null || intent.action == ACTION_BOOT_RECONNECT) {
            reconnectStoredSessionIfAllowed()
        } else {
            val requestedOwner = intent.getStringExtra(EXTRA_PLATFORM_USER_ID).orEmpty()
            if (requestedOwner.isNotBlank()) setPlatformUser(requestedOwner)
        }
        scheduleWakeupHeartbeat()
        return START_STICKY
    }

    private fun scheduleWakeupHeartbeat() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager ?: return
            val i = Intent(this, DerivConnectionService::class.java).apply { action = ACTION_HEARTBEAT }
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    this, 7402, i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            } else {
                PendingIntent.getService(
                    this, 7402, i,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val triggerAt = android.os.SystemClock.elapsedRealtime() + 60_000L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (_: Throwable) { }
    }

    private fun pipelineSideJson(symbol: String, direction: String): JSONObject {
        val currentPair = currentStructurePair(symbol)
        val currentH4 = currentPair?.first ?: ""
        val currentH1 = currentPair?.second ?: ""
        val dirWord = if (direction == "RISE") "BULLISH" else "BEARISH"
        val structureAgrees = currentH4 == dirWord && currentH1 == dirWord
        val ob = (if (direction == "RISE") bullishOrderBlocks[symbol] else bearishOrderBlocks[symbol])
            ?.takeIf { !it.invalidated && !it.consumed }
        val runningPos = positions.values.firstOrNull {
            it.symbol == symbol && it.direction == direction &&
                it.status != "CLOSED" && !it.status.startsWith("ERROR")
        }
        val running = runningPos != null
        // The pipeline must describe one setup only: the selected OB and
        // that OB's own sweep/CHoCH. Do not mix in a different sweep.
        val sweepLevel = ob?.h1SweepPrice?.takeIf { it > 0.0 }
            ?: (if (direction == "RISE") bullishSweepLevel[symbol] else bearishSweepLevel[symbol])
            ?: 0.0
        val sweepEpoch = ob?.h1SweepEpoch?.takeIf { it > 0L }
            ?: (if (direction == "RISE") bullishSweepTime[symbol] else bearishSweepTime[symbol])
            ?: 0L
        val chochLevel = ob?.h1ChochPrice?.takeIf { it > 0.0 }
            ?: (if (direction == "RISE") bullishChochLevel[symbol] else bearishChochLevel[symbol])
            ?: 0.0
        val chochEpoch = ob?.h1ChochEpoch?.takeIf { it > 0L }
            ?: (if (direction == "RISE") bullishChochTime[symbol] else bearishChochTime[symbol])
            ?: 0L
        val nowSec = System.currentTimeMillis() / 1000L
        val execution1BlockReason = ob?.let { execution1LiveBlockReason(symbol, it, nowSec) } ?: ""
        val obKind = ob?.let { normalizedObKind(it) } ?: ""
        val pinkIdentified = ob != null && pinkIdentifiedByExtremeOrRegular(ob)
        val visibleExecution1BlockReason =
            if (pinkIdentified || !execution1BlockReason.contains("PINK")) {
                execution1BlockReason
            } else ""
        // Other-side building may build up and appear before Step 1
        // agrees. Execution 1 requires H4 + H1 agreement, unless price
        // revisits pink while still around the pink zone and closes
        // beyond pink again: that fresh revisit close is the trigger,
        // so price does not travel to the far opposite OB empty handed.
        val pinkRevisitReady = ob != null && pinkIdentified &&
            ob.pinkRevisitConfirmationEpoch > 0L &&
            ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
        val firstExecutionReady = ob != null && (structureAgrees || pinkRevisitReady) &&
            m15ExecutionReady(ob, nowSec) && execution1BlockReason.isBlank()
        val secondExecutionReady = ob != null && retestExecutionReady(ob, nowSec)
        val executionReady = firstExecutionReady || secondExecutionReady
        val executionWindowEndsEpoch = when {
            ob != null && secondExecutionReady -> retestExecutionDeadlineEpoch(ob)
            ob != null && hasValidM15OrderBlock(ob) -> m15ExecutionDeadlineEpoch(ob)
            else -> 0L
        }
        return JSONObject()
            .put("direction", direction)
            .put("setup_mode", ob?.setupMode ?: "")
            .put("ob_kind", obKind)
            .put("running", running)
            .put("stage1", structureAgrees)
            .put("stage2", ob != null && ob.fvgLow > 0.0 && ob.fvgHigh > ob.fvgLow)
            .put("stage3", ob != null)
            .put("stage4", ob != null && ob.touched)
            .put("stage5", pinkIdentified && ob != null && ob.m15ConfirmationEpoch > 0L)
            .put("stage6", ob != null && ob.firstExecutionEpoch > 0L)
            .put("stage7", ob != null && ob.retestSweepEpoch > 0L)
            .put("stage8", ob != null && ob.retestConfirmationEpoch > 0L)
            .put("stage9", ob != null && ob.secondExecutionEpoch > 0L)
            .put("h4_structure", currentH4)
            .put("h1_structure", currentH1)
            .put("fvg_low", ob?.fvgLow ?: 0.0)
            .put("fvg_high", ob?.fvgHigh ?: 0.0)
            .put("fvg_epoch", ob?.fvgEpoch ?: 0L)
            .put("fvg_mitigated_epoch", ob?.fvgMitigatedEpoch ?: 0L)
            .put("h1_valid_close_epoch", ob?.h1ValidCloseEpoch ?: 0L)
            .put("h1_valid_close_price", ob?.h1ValidClosePrice ?: 0.0)
            .put("first_execution_epoch", ob?.firstExecutionEpoch ?: 0L)
            .put("first_entry_price", ob?.firstEntryPrice ?: 0.0)
            .put("first_stake", ob?.firstStake ?: 0.0)
            .put("first_duration_seconds", ob?.firstDurationSeconds ?: 0L)
            .put("first_expiry_epoch", ob?.firstExpiryEpoch ?: 0L)
            .put("retest_sweep_epoch", ob?.retestSweepEpoch ?: 0L)
            .put("retest_sweep_price", ob?.retestSweepPrice ?: 0.0)
            .put("retest_confirmation_epoch", ob?.retestConfirmationEpoch ?: 0L)
            .put("retest_confirmation_close", ob?.retestConfirmationClose ?: 0.0)
            .put("second_execution_epoch", ob?.secondExecutionEpoch ?: 0L)
            .put("second_entry_price", ob?.secondEntryPrice ?: 0.0)
            .put("second_touch_stake", ob?.secondTouchStake ?: 0.0)
            .put("second_rise_fall_stake", ob?.secondRiseFallStake ?: 0.0)
            .put("second_duration_seconds", ob?.secondDurationSeconds ?: 0L)
            .put("second_expiry_epoch", ob?.secondExpiryEpoch ?: 0L)
            .put("sweep_level", sweepLevel)
            .put("sweep_epoch", sweepEpoch)
            .put("choch_level", chochLevel)
            .put("choch_epoch", chochEpoch)
            .put("ob_low", ob?.low ?: 0.0)
            .put("ob_high", ob?.high ?: 0.0)
            .put("origin_epoch", ob?.originEpoch ?: 0L)
            .put("identified_epoch", ob?.identifiedEpoch ?: 0L)
            .put("touched", ob?.touched ?: false)
            .put("touched_epoch", ob?.touchedEpoch ?: 0L)
            .put("touched_candle_high", ob?.touchedCandleHigh ?: 0.0)
            .put("touched_candle_low", ob?.touchedCandleLow ?: 0.0)
            .put("m15_ob_low", if (pinkIdentified) ob?.entryObLow ?: 0.0 else 0.0)
            .put("m15_ob_high", if (pinkIdentified) ob?.entryObHigh ?: 0.0 else 0.0)
            .put("m15_ob_epoch", if (pinkIdentified) ob?.entryObEpoch ?: 0L else 0L)
            .put("m15_ob_identified_epoch", if (pinkIdentified) ob?.entryObIdentifiedEpoch ?: 0L else 0L)
            .put("m15_ob_touched", pinkIdentified && (ob?.m15ObTouched ?: false))
            .put("m15_ob_touch_epoch", if (pinkIdentified) ob?.m15ObTouchEpoch ?: 0L else 0L)
            .put("h1_touch_candle_end_epoch", ob?.let { h1TouchCandleEndEpoch(it) } ?: 0L)
            .put("h1_ob_rearm_required", ob?.h1ObRearmRequired ?: false)
            .put("m15_confirmation_epoch", if (pinkIdentified) ob?.m15ConfirmationEpoch ?: 0L else 0L)
            .put("m15_confirmation_close", if (pinkIdentified) ob?.m15ConfirmationClose ?: 0.0 else 0.0)
            .put("pink_revisit_confirmation_epoch", if (pinkIdentified) ob?.pinkRevisitConfirmationEpoch ?: 0L else 0L)
            .put("execution1_block_reason", visibleExecution1BlockReason)
            .put("execution1_block_epoch", if (pinkIdentified) ob?.execution1BlockEpoch ?: 0L else 0L)
            .put("execution1_block_close", if (pinkIdentified) ob?.execution1BlockClose ?: 0.0 else 0.0)
            .put("execution_ready", executionReady)
            .put("execution_window_ends_epoch", executionWindowEndsEpoch)
            .put(
                "execution_text",
                when {
                    ob != null && ob.secondExecutionEpoch > 0L ->
                        "9. EXECUTION 2: $dirWord EXECUTED · TOUCH + ${if (direction == "RISE") "RISE" else "FALL"}"
                    secondExecutionReady && !autoTradingEnabled -> "9. EXECUTION 2: WAITING · SECOND 15M CHoCH CONFIRMED · READY · AUTO OFF"
                    secondExecutionReady -> "9. EXECUTION 2: WAITING · SECOND 15M CHoCH CONFIRMED · READY"
                    ob != null && ob.retestConfirmationEpoch > 0L ->
                        "8. SECOND 15M CHoCH: CONFIRMED"
                    ob != null && ob.firstExecutionEpoch > 0L && ob.retestSweepEpoch > 0L ->
                        "8. SECOND 15M CHoCH: NOT CONFIRMED"
                    ob != null && ob.firstExecutionEpoch > 0L ->
                        "7. RETEST TO STOP LOSSES: WAITING"
                    firstExecutionReady && !autoTradingEnabled -> "6. EXECUTION 1: WAITING · FIRST 15M CHoCH CONFIRMED · READY · AUTO OFF"
                    firstExecutionReady -> "6. EXECUTION 1: WAITING · FIRST 15M CHoCH CONFIRMED · READY"
                    ob != null && m15ExecutionMissed(ob, nowSec) -> "5. FIRST 15M CHoCH: CONFIRMED · EXECUTION 1 MISSED · RELEASED"
                    ob != null && pinkIdentified && ob.m15ConfirmationEpoch <= 0L &&
                        ob.execution1BlockReason.contains("FILTER 1") &&
                        ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow ->
                        "6. EXECUTION 1: WAITING PINK REVISIT · CLOSE BEYOND PINK ${ob.entryObLow}-${ob.entryObHigh}"
                    ob != null && visibleExecution1BlockReason.isNotBlank() -> "6. EXECUTION 1: BLOCKED · $visibleExecution1BlockReason"
                    ob != null && hasValidM15OrderBlock(ob) -> "5. FIRST 15M CHoCH: NOT CONFIRMED"
                    ob != null && obKind.isNotBlank() && ob.touched && ob.fvgMitigatedEpoch > 0L &&
                        ob.h1ValidCloseEpoch > 0L -> "5. FIRST 15M CHoCH: WAITING PINK TO FORM"
                    ob != null && ob.touched && ob.fvgMitigatedEpoch > 0L ->
                        "5. FIRST 15M CHoCH: WAITING H1 VALID CLOSE"
                    ob != null && ob.touched -> "5. FIRST 15M CHoCH: WAITING FVG BALANCE"
                    ob != null -> "4. 1H ORDER BLOCK MITIGATION: WAITING"
                    running -> "RUNNING (${runningPos?.stake ?: 0.0} $accountCurrency)"
                    structureAgrees -> "1. MARKET STRUCTURE: AGREE $dirWord · WAITING FVG"
                    else -> "1. MARKET STRUCTURE: WAITING · H4 ${currentH4.ifBlank { "--" }} + H1 ${currentH1.ifBlank { "--" }} · NO $dirWord AGREEMENT"
                }
            )
    }

    private fun activeOrderBlocksJson(symbol: String): JSONArray {
        val out = JSONArray()
        activeOrderBlocksByIndex[symbol].orEmpty()
            .filter {
                isValidH1OrderBlock(it, System.currentTimeMillis() / 1000L)
            }
            .sortedByDescending { it.identifiedEpoch }
            .forEach { ob ->
                val pinkIdentified = pinkIdentifiedByExtremeOrRegular(ob)
                out.put(
                    JSONObject()
                        .put("direction", ob.direction)
                        .put("setup_mode", ob.setupMode)
                        .put("ob_kind", normalizedObKind(ob))
                        .put("low", ob.low)
                        .put("high", ob.high)
                        .put("origin_epoch", ob.originEpoch)
                        .put("identified_epoch", ob.identifiedEpoch)
                        .put("sweep_level", ob.h1SweepPrice)
                        .put("sweep_epoch", ob.h1SweepEpoch)
                        .put("choch_level", ob.h1ChochPrice)
                        .put("choch_epoch", ob.h1ChochEpoch)
                        .put("touched", ob.touched)
                        .put("touched_epoch", ob.touchedEpoch)
                        .put("m15_ob_low", if (pinkIdentified) ob.entryObLow else 0.0)
                        .put("m15_ob_high", if (pinkIdentified) ob.entryObHigh else 0.0)
                        .put("m15_ob_epoch", if (pinkIdentified) ob.entryObEpoch else 0L)
                        .put("m15_ob_identified_epoch", if (pinkIdentified) ob.entryObIdentifiedEpoch else 0L)
                        .put("m15_ob_touched", pinkIdentified && ob.m15ObTouched)
                        .put("m15_ob_touch_epoch", if (pinkIdentified) ob.m15ObTouchEpoch else 0L)
                        .put("h1_touch_candle_end_epoch", h1TouchCandleEndEpoch(ob))
                        .put("h1_ob_rearm_required", ob.h1ObRearmRequired)
                        .put("m15_confirmation_epoch", if (pinkIdentified) ob.m15ConfirmationEpoch else 0L)
                        .put("m15_confirmation_close", if (pinkIdentified) ob.m15ConfirmationClose else 0.0)
                        .put("execution1_block_reason", execution1LiveBlockReason(symbol, ob, System.currentTimeMillis() / 1000L).let { if (pinkIdentified || !it.contains("PINK")) it else "" })
                        .put("execution1_block_epoch", if (pinkIdentified) ob.execution1BlockEpoch else 0L)
                        .put("execution1_block_close", if (pinkIdentified) ob.execution1BlockClose else 0.0)
                        .put("h4_structure", currentStructurePair(symbol)?.first ?: ob.h4Structure)
                        .put("h1_structure", currentStructurePair(symbol)?.second ?: ob.h1Structure)
                        .put("fvg_low", ob.fvgLow)
                        .put("fvg_high", ob.fvgHigh)
                        .put("fvg_mitigated_epoch", ob.fvgMitigatedEpoch)
                        .put("h1_valid_close_epoch", ob.h1ValidCloseEpoch)
                        .put("fvg_epoch", ob.fvgEpoch)
                        .put("touched_candle_high", ob.touchedCandleHigh)
                        .put("touched_candle_low", ob.touchedCandleLow)
                        .put("first_execution_epoch", ob.firstExecutionEpoch)
                        .put("first_entry_price", ob.firstEntryPrice)
                        .put("first_stake", ob.firstStake)
                        .put("first_duration_seconds", ob.firstDurationSeconds)
                        .put("first_expiry_epoch", ob.firstExpiryEpoch)
                        .put("retest_sweep_epoch", ob.retestSweepEpoch)
                        .put("retest_sweep_price", ob.retestSweepPrice)
                        .put("retest_confirmation_epoch", ob.retestConfirmationEpoch)
                        .put("retest_confirmation_close", ob.retestConfirmationClose)
                        .put("second_execution_epoch", ob.secondExecutionEpoch)
                        .put("second_entry_price", ob.secondEntryPrice)
                        .put("second_touch_stake", ob.secondTouchStake)
                        .put("second_rise_fall_stake", ob.secondRiseFallStake)
                        .put("second_duration_seconds", ob.secondDurationSeconds)
                        .put("second_expiry_epoch", ob.secondExpiryEpoch)
                        .put("status", orderBlockStageText(symbol, ob, System.currentTimeMillis() / 1000L))
                )
            }
        return out
    }

    private fun activeLiquiditySweepsJson(symbol: String): JSONArray {
        val out = JSONArray()
        activeLiquiditySweepsByIndex[symbol].orEmpty()
            .sortedByDescending { it.sweepEpoch }
            .forEach { sweep ->
                out.put(
                    JSONObject()
                        .put("direction", sweep.direction)
                        .put("mode", sweep.mode)
                        .put("level", sweep.level)
                        .put("sweep_epoch", sweep.sweepEpoch)
                        .put("extreme_price", sweep.extremePrice)
                        .put("choch_level", sweep.chochPrice)
                        .put("choch_epoch", sweep.chochEpoch)
                        .put("status", sweep.status)
                )
            }
        return out
    }

    private fun pipelinesJson(): JSONArray {
        val out = JSONArray()
        synchronized(engineLock) {
            indexes.forEach { symbol ->
                val levels = dailyLevels[symbol]
                out.put(
                    JSONObject()
                        .put("symbol", symbol)
                        .put("price", latestPrices[symbol] ?: 0.0)
                        .put("quote_epoch", latestTickEpochs[symbol] ?: 0L)
                        .put("prev_high", levels?.first ?: 0.0)
                        .put("prev_low", levels?.second ?: 0.0)
                        .put("status", obStatus[symbol] ?: "")
                        .put("bullish", pipelineSideJson(symbol, "RISE"))
                        .put("bearish", pipelineSideJson(symbol, "FALL"))
                        .put("active_order_blocks", activeOrderBlocksJson(symbol))
                        .put("active_liquidity_sweeps", activeLiquiditySweepsJson(symbol))
                )
            }
        }
        return out
    }


    private fun currentDeviceId(): String {
        var id = settingsPrefs.getString("vi_device_id", "").orEmpty()
        if (id.isBlank()) {
            id = UUID.randomUUID().toString()
            settingsPrefs.edit().putString("vi_device_id", id).apply()
        }
        return id
    }

    private fun currentDeviceName(): String {
        val configured = try {
            android.provider.Settings.Global.getString(
                contentResolver,
                android.provider.Settings.Global.DEVICE_NAME
            ).orEmpty().trim()
        } catch (_: Throwable) { "" }
        if (configured.isNotBlank()) return configured
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return when {
            manufacturer.isBlank() -> model.ifBlank { "Android device" }
            model.startsWith(manufacturer, true) -> model
            model.isBlank() -> manufacturer
            else -> "$manufacturer $model"
        }.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
    }

    private fun publishEngineStatus() {
        if (enginePublishInFlight) return
        val token = platformPrefs.getString("token", "").orEmpty()
        if (token.isBlank()) return
        enginePublishInFlight = true
        Thread {
            try {
                val open = JSONArray()
                val closed = JSONArray()
                var openPl = 0.0
                var closedPl = 0.0
                positions.values
                    .sortedByDescending { maxOf(it.executionEpoch, it.closedAt) }
                    .forEach { p ->
                        val obj = JSONObject()
                            .put("local_id", p.localId)
                            .put("symbol", p.symbol)
                            .put("direction", p.direction)
                            .put("role", p.role)
                            .put("stake", p.stake)
                            .put("profit", p.profit)
                            .put("status", p.status)
                            .put("contract_id", p.contractId)
                            .put("opened_at", p.openedAtEpoch)
                            .put("execution_epoch", p.executionEpoch)
                            .put("closed_at", p.closedAt)
                            .put("expiry_epoch", p.expiryEpoch)
                            .put("original_id", p.originalId)
                            .put("original_signal_direction", p.originalSignalDirection)
                            .put("engine_type", p.engineType)
                            .put("initial_stake", p.initialStake)
                            .put("exit_price", p.exitPrice)
                            .put("can_sell", p.canSell)
                            .put("contract_type", p.contractType)
                            .put("duration_seconds", p.durationSeconds)
                            .put("trailing_activated", p.trailingActivated)
                            .put("trailing_peak_percent", p.trailingPeakPercent)
                            .put("trailing_stop_percent", p.trailingStopPercent)
                            .put("trailing_floor_missed", p.trailingFloorMissed)
                            .put("basket_close_pending", p.basketClosePending)
                            .put("basket_close_at_market", p.basketCloseAtMarket)
                            .put("basket_net_percent", p.basketNetPercent)
                            .put("basket_peak_percent", p.basketPeakPercent)
                            .put("basket_stop_percent", p.basketStopPercent)
                            .put("basket_trailing_activated", p.basketTrailingActivated)
                            .put("basket_floor_missed", p.basketFloorMissed)
                            .put("trailing_close_attempts", p.trailingCloseAttempts)
                            .put("last_sell_error", p.lastSellError)
                            .put("audit_stage1", p.auditStage1Text)
                            .put("audit_stage2", p.auditStage2Text)
                            .put("audit_stage3", p.auditStage3Text)
                            .put("audit_stage4", p.auditStage4Text)
                            .put("audit_stage5", p.auditStage5Text)
                            .put("audit_stage6", p.auditStage6Text)
                            .put("audit_stage7", p.auditStage7Text)
                            .put("audit_stage8", p.auditStage8Text)
                            .put("audit_stage9", p.auditStage9Text)
                        when {
                            p.status == "CLOSED" -> {
                                closedPl += p.profit
                                if (closed.length() < 50) closed.put(obj)
                            }
                            p.status == "OPEN" || p.status == "CLOSING" -> {
                                openPl += p.profit
                                open.put(obj)
                            }
                            !p.status.startsWith("ERROR") -> open.put(obj)
                        }
                    }
                val notifications = JSONArray()
                var unreadNotifications = 0
                try {
                    val saved = JSONArray(
                        getSharedPreferences("vi_notifications", MODE_PRIVATE)
                            .getString("items", "[]") ?: "[]"
                    )
                    for (i in 0 until minOf(saved.length(), 50)) {
                        val item = saved.optJSONObject(i) ?: continue
                        if (!item.optBoolean("read", false)) unreadNotifications++
                        notifications.put(
                            JSONObject()
                                .put("page", item.optString("page", "Trade"))
                                .put("title", item.optString("title", ""))
                                .put("message", item.optString("message", ""))
                                .put("time", item.optLong("time", 0L))
                                .put("read", item.optBoolean("read", false))
                        )
                    }
                } catch (_: Throwable) { }
                val accounts = JSONArray()
                availableDerivAccounts.forEach { a ->
                    accounts.put(
                        JSONObject()
                            .put("account_id", a.accountId)
                            .put("account_type", a.accountType)
                            .put("currency", a.currency)
                    )
                }
                val status = JSONObject()
                    .put("executor", "ANDROID")
                    .put("device_id", currentDeviceId())
                    .put("device_name", currentDeviceName())
                    .put("device_type", "Android app")
                    .put("platform", "Android ${Build.VERSION.RELEASE.orEmpty()}".trim())
                    .put("timezone", TimeZone.getDefault().id)
                    .put("locale", Locale.getDefault().toLanguageTag())
                    .put("mode", executionMode)
                    .put("account_id", activeAccountId)
                    .put("account_connected", accountConnected)
                    .put("market_feed_connected", marketFeedConnected)
                    .put("auto_enabled", autoTradingEnabled)
                    .put("balance", availableBalance)
                    .put("currency", accountCurrency)
                    .put("open_pl", openPl)
                    .put("closed_pl", closedPl)
                    .put("total_pl", openPl + closedPl)
                    .put("open_positions", open)
                    .put("closed_positions", closed)
                    .put("accounts", accounts)
                    .put("daily_capital", dailyCapital)
                    .put("can_open_new_trade", canOpenNewTradeByPolicy())
                    .put("platform_role", platformUserRole)
                    .put("investor_plan_code", investorPlanCode)
                    .put("investor_plan_status", investorPlanStatus)
                    .put("notifications", notifications)
                    .put("unread_notifications", unreadNotifications)
                    .put("pipelines", pipelinesJson())
                    .put("published_at", System.currentTimeMillis() / 1000L)
                val body = "action=publish&status_json=" +
                    URLEncoder.encode(status.toString(), "UTF-8")
                val request = Request.Builder()
                    .url("https://volatilitiesindicator.org.za/engine-api.php")
                    .header("Authorization", "Bearer $token")
                    .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                    .build()
                val (responseCode, responseText) = engineHttpClient.newCall(request).execute().use { resp ->
                    resp.code to resp.body?.string().orEmpty()
                }
                if (responseCode == 409 && responseText.contains("executor_conflict")) {
                    // Another executor owns the cutover lock. Stop phone execution
                    // immediately so Android and server can never trade together.
                    if (autoTradingEnabled) {
                        setAutoTrading(false)
                        postSystemNotification(
                            page = "Trade",
                            title = "EXECUTOR LOCK CONFLICT",
                            body = "Another executor owns the trading lock. Android auto trading has been switched OFF.",
                            notifId = 9901,
                            vibrate = true
                        )
                    }
                }
            } catch (_: Throwable) {
            } finally {
                enginePublishInFlight = false
            }
        }.start()
    }

    private fun engineApiPost(action: String, fields: Map<String, String>): Pair<Int, String> {
        val token = platformPrefs.getString("token", "").orEmpty()
        if (token.isBlank()) return 401 to ""
        val body = buildString {
            append("action=").append(URLEncoder.encode(action, "UTF-8"))
            fields.forEach { (k, v) ->
                append("&").append(URLEncoder.encode(k, "UTF-8"))
                    .append("=").append(URLEncoder.encode(v, "UTF-8"))
            }
        }
        val request = Request.Builder()
            .url("https://volatilitiesindicator.org.za/engine-api.php")
            .header("Authorization", "Bearer $token")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        return engineHttpClient.newCall(request).execute().use { resp ->
            resp.code to resp.body?.string().orEmpty()
        }
    }

    private fun pollEngineCommand() {
        if (engineCommandInFlight) return
        val token = platformPrefs.getString("token", "").orEmpty()
        if (token.isBlank()) return
        engineCommandInFlight = true
        Thread {
            try {
                val (code, text) = engineApiPost("get_command", emptyMap())
                if (code !in 200..299 || text.isBlank()) return@Thread
                val command = JSONObject(text).optJSONObject("command") ?: return@Thread
                val id = command.optString("id", "")
                if (id.isBlank()) return@Thread
                if (settingsPrefs.getString("last_engine_command_id", "") == id) {
                    engineApiPost(
                        "ack_command",
                        mapOf("id" to id, "success" to "1", "message" to "Command already applied on Android.")
                    )
                    return@Thread
                }
                val type = command.optString("command", "").uppercase(Locale.US)
                var success = false
                var message = "Unknown command."
                when (type) {
                    "SET_AUTO" -> {
                        val enabled = command.optBoolean("enabled", false)
                        serviceHandler.post { setAutoTrading(enabled) }
                        success = true
                        message = if (enabled) "Android auto trading switched ON from website."
                        else "Android auto trading switched OFF from website."
                    }
                    "SET_MODE" -> {
                        val target = if (command.optString("mode", "").equals("REAL", true)) "REAL" else "DEMO"
                        val hasOpen = positions.values.any {
                            it.status == "OPEN" || it.status == "CLOSING" ||
                                it.status == "BUYING" || it.status == "REQUESTING PROPOSAL"
                        }
                        val derivToken = oauthPrefs.getString(
                            if (target == "REAL") "real_token" else "demo_token", ""
                        ).orEmpty()
                        when {
                            target == executionMode -> {
                                success = true
                                message = "Android is already on $target."
                            }
                            hasOpen -> {
                                success = false
                                message = "Mode switch blocked: open or pending trades exist in $executionMode. Wait for them to close first."
                            }
                            derivToken.isBlank() -> {
                                success = false
                                message = "Mode switch failed: no saved Deriv $target token on Android. Connect $target in the app first."
                            }
                            else -> {
                                serviceHandler.post {
                                    setAutoTrading(false)
                                    oauthPrefs.edit()
                                        .putString("oauth_mode", target)
                                        .remove("selected_deriv_account_id")
                                        .putBoolean("deriv_manual_disconnect", false)
                                        .apply()
                                    accountConnected = false
                                    switchExecutionMode(target, forceReload = true)
                                    client.connectWithAccessToken(derivToken, target, null)
                                }
                                success = true
                                message = "Android switching to $target from website. Auto trading switched OFF for safety."
                            }
                        }
                    }
                    "CLOSE_POSITION" -> {
                        val localId = command.optString("local_id", "")
                        val pos = positions[localId]
                        when {
                            pos == null -> {
                                success = false
                                message = "Close failed: position not found on Android."
                            }
                            pos.status != "OPEN" || pos.contractId <= 0L || !pos.canSell -> {
                                success = false
                                message = "Close failed: position is not sellable right now (status ${pos.status})."
                            }
                            else -> {
                                serviceHandler.post { closeRunningPosition(localId) }
                                success = true
                                message = "Close command sent to Android for ${pos.symbol} ${pos.direction}."
                            }
                        }
                    }
                    "SELECT_ACCOUNT" -> {
                        val targetAccount = command.optString("account_id", "").trim()
                        val known = availableDerivAccounts.firstOrNull {
                            it.accountId.equals(targetAccount, ignoreCase = true)
                        }
                        val hasOpen = positions.values.any {
                            it.status == "OPEN" || it.status == "CLOSING" ||
                                it.status == "BUYING" || it.status == "REQUESTING PROPOSAL"
                        }
                        val derivToken = oauthPrefs.getString(
                            if (executionMode == "REAL") "real_token" else "demo_token", ""
                        ).orEmpty()
                        when {
                            targetAccount.isBlank() || known == null -> {
                                success = false
                                message = "Account switch failed: account not in Android Deriv account list."
                            }
                            known.accountType.isNotBlank() &&
                                !known.accountType.equals(executionMode, ignoreCase = true) -> {
                                success = false
                                message = "Account switch failed: $targetAccount is ${known.accountType}, Android is in $executionMode. Switch mode first."
                            }
                            targetAccount.equals(activeAccountId, ignoreCase = true) -> {
                                success = true
                                message = "Android is already on account $targetAccount."
                            }
                            hasOpen -> {
                                success = false
                                message = "Account switch blocked: open or pending trades exist. Wait for them to close first."
                            }
                            derivToken.isBlank() -> {
                                success = false
                                message = "Account switch failed: no saved Deriv $executionMode token on Android."
                            }
                            else -> {
                                val modeNow = executionMode
                                serviceHandler.post {
                                    setAutoTrading(false)
                                    oauthPrefs.edit()
                                        .putString("selected_deriv_account_id", targetAccount)
                                        .putBoolean("deriv_manual_disconnect", false)
                                        .apply()
                                    accountConnected = false
                                    switchExecutionMode(modeNow, forceReload = true, targetAccountId = targetAccount)
                                    client.connectWithAccessToken(derivToken, modeNow, targetAccount)
                                }
                                success = true
                                message = "Android switching to Deriv account $targetAccount. Auto trading switched OFF for safety."
                            }
                        }
                    }
                }
                if (success) {
                    settingsPrefs.edit().putString("last_engine_command_id", id).apply()
                }
                engineApiPost(
                    "ack_command",
                    mapOf(
                        "id" to id,
                        "success" to if (success) "1" else "0",
                        "message" to message
                    )
                )
                postSystemNotification(
                    page = "Trade",
                    title = if (success) "Website command applied" else "Website command failed",
                    body = message,
                    notifId = 9902,
                    vibrate = false
                )
                serviceHandler.postDelayed({ publishEngineStatus() }, 1500L)
            } catch (_: Throwable) {
            } finally {
                engineCommandInFlight = false
            }
        }.start()
    }

    private fun reconnectStoredSessionIfAllowed(forceReconnect: Boolean = false) {
        if (oauthPrefs.getBoolean("deriv_manual_disconnect", false)) return
        val platformToken = platformPrefs.getString("token", "").orEmpty()
        val mode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        val tokenKey = if (mode == "REAL") "real_token" else "demo_token"
        val derivToken = oauthPrefs.getString(tokenKey, "").orEmpty()
        val selectedAcctId = oauthPrefs.getString("selected_deriv_account_id", null)
        if (platformToken.isNotBlank() && derivToken.isNotBlank()) {
            if (activePlatformUserId.isBlank()) {
                val owner = oauthPrefs.getString("deriv_owner_user_id", "").orEmpty()
                if (owner.isBlank()) return
                setPlatformUser(owner)
                updatePlatformPolicy(
                    role = settingsPrefs.getString("platform_user_role", "user").orEmpty(),
                    planCode = settingsPrefs.getString("investor_plan_code", "").orEmpty(),
                    planStatus = settingsPrefs.getString("investor_plan_status", "").orEmpty()
                )
            }
            switchExecutionMode(mode)
            if (forceReconnect) {
                client.reconnectAfterNetworkChange(derivToken, mode, selectedAcctId)
            } else {
                client.ensureConnectedOnResume(derivToken, mode, selectedAcctId)
            }
        }
    }
        // =========================================================================
    // TRADE DATA & PROGRESSIVE PROFIT PROTECTION (ROOM SHRINKS AS PROFIT GROWS)
    // =========================================================================
    private fun deriveContractDirection(contract: JSONObject): String? {
        val contractType = contract.optString("contract_type", "").uppercase(Locale.US)
        val shortcode = contract.optString("shortcode", "").uppercase(Locale.US)
        return when {
            contractType == "CALL" || contractType == "HIGHER" -> "RISE"
            contractType == "PUT" || contractType == "LOWER" -> "FALL"
            contractType.startsWith("EXPIRYMISS") -> "ENDS OUTSIDE"
            contractType == "ONETOUCH" -> {
                val barrierRaw = contract.optString("barrier", "").trim()
                val barrier = barrierRaw.toDoubleOrNull()
                val entrySpot = contract.optString("entry_spot", "").toDoubleOrNull()
                    ?: contract.optString("entry_tick", "").toDoubleOrNull()
                when {
                    barrierRaw.startsWith("+") -> "RISE"
                    barrierRaw.startsWith("-") -> "FALL"
                    barrier != null && entrySpot != null && barrier > entrySpot -> "RISE"
                    barrier != null && entrySpot != null && barrier < entrySpot -> "FALL"
                    else -> Regex("""_S(-?[0-9]+(?:\.[0-9]+)?)P(?:_|$)""")
                        .find(shortcode)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?.let { offset ->
                            when {
                                offset.startsWith("-") -> "FALL"
                                (offset.toDoubleOrNull() ?: 0.0) > 0.0 -> "RISE"
                                else -> null
                            }
                        }
                }
            }
            else -> null
        }
    }

    private fun lockedSetupDirection(position: Position): String? =
        listOf(position.originalSignalDirection, position.entryChochDirection, position.direction)
            .firstOrNull { it == "RISE" || it == "FALL" }

    private fun handleServiceTradeData(json: JSONObject) {
        val reqId = json.optInt("req_id", -1)
        val echoSellContractId = json.optJSONObject("echo_req")?.optLong("sell", 0L) ?: 0L
        val localId = pendingRequests[reqId] ?: pendingContractsForRequests[reqId]
            ?: positions.values.firstOrNull { echoSellContractId > 0L && it.contractId == echoSellContractId }?.localId
        val error = json.optJSONObject("error")
        if (error != null) {
            if (localId != null) {
                pendingRequests.remove(reqId)
                pendingContractsForRequests.remove(reqId)
                val failedPosition = positions[localId]
                if (failedPosition != null) {
                    val wasTrailingClose = failedPosition.trailingClosePending || failedPosition.status == "CLOSING"
                    failedPosition.lastSellError = error.optString("message", "Deriv request failed")
                    if (failedPosition.contractId > 0L) {
                        failedPosition.status = "OPEN"
                    } else {
                        failedPosition.status = "ERROR: ${error.optString("message", "Deriv request failed")}"
                        failedPosition.closedAt = System.currentTimeMillis() / 1000L
                        failedPosition.canSell = false
                    }
                    failedPosition.trailingClosePending = false
                    if (failedPosition.contractId <= 0L) {
                        failedPosition.basketClosePending = false
                        failedPosition.basketCloseAtMarket = false
                    }
                    if (wasTrailingClose) {
                        failedPosition.trailingCloseRejected = true
                    }
                    closePairedExecution2LegIfOtherFailed(failedPosition)
                }
                savePositions()
            }
            return
        }

        when (json.optString("msg_type")) {
            "proposal" -> {
                if (localId == null) return
                pendingRequests.remove(reqId)
                val proposalObj = json.optJSONObject("proposal")
                val proposalId = proposalObj?.optString("id", "").orEmpty()
                val position = positions[localId] ?: return
                if (position.basketClosePending && position.contractId <= 0L) {
                    position.status = "CLOSED"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
                    position.trailingClosePending = false
                    position.basketClosePending = false
                    position.basketCloseAtMarket = false
                    position.profit = 0.0
                    if (!position.auditStage1Text.contains("BASKET EXIT BEFORE BUY")) {
                        position.auditStage1Text =
                            (position.auditStage1Text + " · BASKET EXIT BEFORE BUY").trim(' ', '·')
                    }
                    savePositions()
                    return
                }
                if (proposalId.isBlank() || proposalObj == null) {
                    position.status = "ERROR: Proposal failed"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
                    closePairedExecution2LegIfOtherFailed(position)
                    savePositions()
                    return
                }
                val isEndsOutside = position.role == "ENDS_OUTSIDE" || position.direction == "ENDS OUTSIDE"
                val isTouchContract = position.contractType == "ONETOUCH"
                val isRiseFallContract = position.contractType == "CALL" || position.contractType == "PUT"
                if (isRiseFallContract) {
                    position.trailingCloseAttempts = 0
                    position.trailingCloseFloorPrice = 0.0
                    val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
                    if (position.role.startsWith("RETEST")) {
                        if (!position.auditStage9Text.contains("RISE/FALL CONTRACT")) {
                            position.auditStage9Text =
                                (position.auditStage9Text + " · $sideLbl RISE/FALL CONTRACT (${position.contractType})").trim(' ', '·')
                        }
                    } else if (!position.auditStage6Text.contains("RISE/FALL CONTRACT")) {
                        position.auditStage6Text =
                            (position.auditStage6Text + " · $sideLbl RISE/FALL CONTRACT (${position.contractType})").trim(' ', '·')
                    }
                }
                if (isEndsOutside || isTouchContract) {
                    val targetCapPct = if (isEndsOutside) 60.0 else 100.0
                    val payout = proposalObj.optDouble("payout", 0.0)
                    val profitPct = if (position.stake > 0.0) ((payout - position.stake) / position.stake) * 100.0 else 0.0
                    val attempt = position.trailingCloseAttempts
                    val currentOffset = position.trailingCloseFloorPrice
                    if (attempt < 6 && currentOffset > 0.0 && kotlin.math.abs(profitPct - targetCapPct) > 4.0) {
                        val ratio = (targetCapPct / profitPct.coerceAtLeast(5.0)).coerceIn(0.45, 2.2)
                        val nextOffset = (currentOffset * ratio).coerceAtLeast(0.0001)
                        position.trailingCloseAttempts = attempt + 1
                        position.trailingCloseFloorPrice = nextOffset
                        val dec = when (position.symbol) { "R_10", "R_25" -> 3; "R_50" -> 4; else -> 2 }
                        val bHigh = String.format(Locale.US, "+%.${dec}f", nextOffset)
                        val bLow = String.format(Locale.US, "-%.${dec}f", nextOffset)
                        val retryReq = ++requestCounter
                        pendingRequests[retryReq] = localId
                        val retryDuration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: executionDurationSec)
                        val retryProposal = JSONObject()
                            .put("proposal", 1)
                            .put("amount", roundStake(position.stake))
                            .put("basis", "stake")
                            .put("currency", accountCurrency)
                            .put("duration", retryDuration.first)
                            .put("duration_unit", retryDuration.second)
                            .put("underlying_symbol", position.symbol)
                            .put("req_id", retryReq)
                        if (isEndsOutside) {
                            if (position.role.startsWith("RETEST")) {
                                if (!position.auditStage9Text.contains("ENDS OUTSIDE BARRIERS")) {
                                    position.auditStage9Text =
                                        (position.auditStage9Text + " · ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)").trim(' ', '·')
                                }
                            } else if (!position.auditStage6Text.contains("ENDS OUTSIDE BARRIERS")) {
                                position.auditStage6Text =
                                    (position.auditStage6Text + " · ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)").trim(' ', '·')
                            }
                            retryProposal.put("contract_type", "EXPIRYMISS")
                                .put("barrier", bHigh)
                                .put("barrier2", bLow)
                        } else {
                            val touchBarrier = if (position.direction == "RISE") bHigh else bLow
                            val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
                            if (position.role.startsWith("RETEST")) {
                                if (!position.auditStage9Text.contains("TOUCH BARRIER")) {
                                    position.auditStage9Text =
                                        (position.auditStage9Text + " · $sideLbl TOUCH BARRIER $touchBarrier (TARGET +100% PROFIT)").trim(' ', '·')
                                }
                            } else if (!position.auditStage6Text.contains("TOUCH BARRIER")) {
                                position.auditStage6Text =
                                    (position.auditStage6Text + " · $sideLbl TOUCH BARRIER $touchBarrier (TARGET +100% PROFIT)").trim(' ', '·')
                            }
                            retryProposal.put("contract_type", "ONETOUCH")
                                .put("barrier", touchBarrier)
                        }
                        if (client.send(retryProposal)) return else pendingRequests.remove(retryReq)
                    }
                    position.trailingCloseAttempts = 0
                    position.trailingCloseFloorPrice = 0.0
                }
                position.status = "BUYING"
                val buyReq = ++requestCounter
                pendingRequests[buyReq] = localId
                val buy = JSONObject()
                    .put("buy", proposalId)
                    .put("price", roundStake(position.stake))
                    .put("req_id", buyReq)
                if (!client.send(buy)) {
                    pendingRequests.remove(buyReq)
                    position.status = "ERROR: Buy request could not be sent"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
                    closePairedExecution2LegIfOtherFailed(position)
                    savePositions()
                }
            }
            "buy" -> {
                if (localId == null) return
                pendingRequests.remove(reqId)
                val buy = json.optJSONObject("buy") ?: return
                val position = positions[localId] ?: return
                position.contractId = buy.optLong("contract_id", 0L)
                if (position.contractId <= 0L) {
                    position.status = "ERROR: Buy failed"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
                    closePairedExecution2LegIfOtherFailed(position)
                    savePositions()
                    return
                }
                val confirmedBuyPrice = buy.optDouble("buy_price", position.stake)
                if (confirmedBuyPrice.isFinite() && confirmedBuyPrice > 0.0) {
                    if (position.initialStake <= 0.0) position.initialStake = confirmedBuyPrice
                    position.stake = confirmedBuyPrice
                }
                position.status = "OPEN"
                position.openedAtEpoch = buy.optLong("purchase_time", System.currentTimeMillis() / 1000L)
                position.executionEpoch = position.openedAtEpoch
                savePositions()
                subscribePosition(position.contractId)
                notifyTradeExecuted(position)
            }
            "sell" -> {
                if (localId == null) return
                pendingRequests.remove(reqId)
                val closingPosition = positions[localId] ?: return
                val receipt = json.optJSONObject("sell") ?: return
                val soldContractId = receipt.optLong("contract_id", 0L)
                if (soldContractId != closingPosition.contractId || soldContractId <= 0L) {
                    closingPosition.status = "OPEN"
                    closingPosition.trailingClosePending = false
                    closingPosition.trailingCloseRejected = true
                } else if (closingPosition.status != "CLOSED") {
                    val soldFor = receipt.optDouble("sold_for", Double.NaN)
                    if (soldFor.isFinite()) closingPosition.profit = soldFor - closingPosition.stake
                    val exitSpot = latestPrices[closingPosition.symbol] ?: 0.0
                    if (exitSpot.isFinite() && exitSpot > 0.0) closingPosition.exitPrice = exitSpot
                    subscribedContracts.remove(soldContractId)
                    closingPosition.status = "CLOSED"
                    closingPosition.canSell = false
                    closingPosition.trailingClosePending = false
                    closingPosition.trailingCloseRejected = false
                    closingPosition.lastSellError = ""
                    closingPosition.basketClosePending = false
                    closingPosition.basketCloseAtMarket = false
                    closingPosition.closedAt = System.currentTimeMillis() / 1000L
                    notifyTradeClosed(closingPosition)
                }
                savePositions()
                m15CandlesByIndex[closingPosition.symbol]?.let { evaluateOrderBlockTouchState(closingPosition.symbol, it) }
                latestPrices[closingPosition.symbol]?.let { evaluateOriginalEntries(closingPosition.symbol, it) }
            }
            "contracts_for" -> {
                val contractsLocalId = pendingContractsForRequests.remove(reqId)
                if (contractsLocalId != null) handleContractsFor(json, contractsLocalId)
            }
            "proposal_open_contract" -> handleOpenContract(json.optJSONObject("proposal_open_contract") ?: return)
            "portfolio" -> {
                if (!accountConnected || client.getAccountType()?.equals(executionMode, true) != true) return
                val list = json.optJSONObject("portfolio")?.optJSONArray("contracts") ?: return
                for (i in 0 until list.length()) {
                    val c = list.optJSONObject(i) ?: continue
                    val id = c.optLong("contract_id", 0L)
                    if (id <= 0L) continue
                    val symbol = c.optString("underlying_symbol", c.optString("symbol", ""))
                    if (symbol !in indexes) continue
                    val ctUpper = c.optString("contract_type", "").uppercase(Locale.US)
                    if (ctUpper !in setOf("CALL", "HIGHER", "PUT", "LOWER", "ONETOUCH") &&
                        !ctUpper.startsWith("EXPIRYMISS")) continue
                    val direction = deriveContractDirection(c)
                    val stake = c.optDouble("buy_price", c.optDouble("purchase_price", 0.0))
                    val portfolioExpiry = c.optLong("date_expiry", 0L)
                    val portfolioPurchase = c.optLong("purchase_time", 0L)
                    val existing = positions.values.firstOrNull { it.contractId == id }
                        ?: positions.values.filter { cand ->
                            cand.contractId <= 0L && cand.symbol == symbol &&
                                cand.status in setOf("RECONCILING", "REQUESTING PROPOSAL", "BUYING") &&
                                kotlin.math.abs(cand.stake - stake) < 0.01 &&
                                (portfolioPurchase <= 0L || cand.executionEpoch <= 0L ||
                                    kotlin.math.abs(portfolioPurchase - cand.executionEpoch) <= 900L)
                        }.minByOrNull { cand ->
                            val timeDiff = if (portfolioPurchase > 0L && cand.executionEpoch > 0L)
                                kotlin.math.abs(portfolioPurchase - cand.executionEpoch) else 0L
                            timeDiff + if (direction != null && cand.direction != direction) 100000L else 0L
                        }?.also { it.contractId = id }
                    if (existing != null) {
                        if (ctUpper.isNotBlank()) existing.contractType = ctUpper
                        if (direction != null) existing.direction = direction
                        if (existing.originalSignalDirection.isBlank()) {
                            existing.originalSignalDirection =
                                existing.entryChochDirection.takeIf { it == "RISE" || it == "FALL" }
                                    ?: direction?.takeIf { existing.role == "ORIGINAL" && (it == "RISE" || it == "FALL") }
                                    ?: ""
                        }
                        existing.expiryEpoch = portfolioExpiry.takeIf { it > 0L } ?: existing.expiryEpoch
                        if (portfolioPurchase > 0L) {
                            existing.openedAtEpoch = portfolioPurchase
                            if (existing.executionEpoch <= 0L) existing.executionEpoch = portfolioPurchase
                        }
                        if (existing.status != "CLOSING") existing.status = "OPEN"
                    } else {
                        val restored = Position("DERIV-$id", symbol, direction ?: "UNKNOWN", "EXISTING", stake).apply {
                            contractType = ctUpper
                            originalSignalDirection = direction?.takeIf { it == "RISE" || it == "FALL" } ?: ""
                            contractId = id
                            initialStake = stake
                            expiryEpoch = portfolioExpiry
                            openedAtEpoch = portfolioPurchase
                            executionEpoch = portfolioPurchase
                            status = "OPEN"
                        }
                        positions[restored.localId] = restored
                    }
                    subscribePosition(id)
                }
                val nowSec2 = System.currentTimeMillis() / 1000L
                positions.values.filter {
                    it.status == "RECONCILING" && it.contractId <= 0L &&
                        it.executionEpoch > 0L && (nowSec2 - it.executionEpoch) > 180L
                }.forEach { failedPosition ->
                    failedPosition.status = "ERROR: Buy never confirmed by Deriv"
                    failedPosition.closedAt = nowSec2
                    failedPosition.canSell = false
                    closePairedExecution2LegIfOtherFailed(failedPosition)
                }
                reconcileRestoredOriginalPairs(null)
                savePositions()
            }
        }
    }
        private fun subscribePosition(contractId: Long) {
        if (contractId <= 0L || contractId in subscribedContracts) return
        subscribedContracts.add(contractId)
        val req = JSONObject()
            .put("proposal_open_contract", 1)
            .put("contract_id", contractId)
            .put("subscribe", 1)
        if (!client.send(req)) {
            subscribedContracts.remove(contractId)
        }
    }

    private fun pollPositionSnapshot(contractId: Long) {
        if (contractId <= 0L) return
        val req = JSONObject()
            .put("proposal_open_contract", 1)
            .put("contract_id", contractId)
        client.send(req)
    }

    private fun handleOpenContract(contract: JSONObject) {
        val contractId = contract.optLong("contract_id", 0L)
        if (contractId <= 0L) return
        val isVirtualFlag = contract.optInt("is_virtual", -1)
        if (isVirtualFlag == 1 && !executionMode.equals("DEMO", true)) return
        if (isVirtualFlag == 0 && !executionMode.equals("REAL", true)) return
        var position = positions.values.firstOrNull { it.contractId == contractId }
        if (position == null) {
            val symbol = contract.optString("underlying_symbol", contract.optString("symbol", ""))
            if (symbol !in indexes) return
            val ctUpper = contract.optString("contract_type", "").uppercase(Locale.US)
            if (ctUpper !in setOf("CALL", "HIGHER", "PUT", "LOWER", "ONETOUCH") &&
                !ctUpper.startsWith("EXPIRYMISS")) return
            val direction = deriveContractDirection(contract) ?: "UNKNOWN"
            val actualPurchaseTime = contract.optLong("purchase_time", 0L).takeIf { it > 0L }
                ?: contract.optLong("date_start", 0L).takeIf { it > 0L } ?: 0L
            val buyPrice = contract.optDouble("buy_price", 0.0)
            position = Position("DERIV-$contractId", symbol, direction, "EXISTING", buyPrice).apply {
                contractType = ctUpper
                this.contractId = contractId
                initialStake = buyPrice
                expiryEpoch = contract.optLong("date_expiry", 0L)
                openedAtEpoch = actualPurchaseTime
                executionEpoch = actualPurchaseTime
                status = "OPEN"
            }
            positions[position.localId] = position
        }
        val derivedDirection = deriveContractDirection(contract)
        val openContractType = contract.optString("contract_type", "").uppercase(Locale.US)
        if (openContractType.isNotBlank()) position.contractType = openContractType
        if (derivedDirection != null) position.direction = derivedDirection
        if (position.originalSignalDirection.isBlank()) {
            position.originalSignalDirection =
                position.entryChochDirection.takeIf { it == "RISE" || it == "FALL" }
                    ?: derivedDirection?.takeIf {
                        position.role == "ORIGINAL" && (it == "RISE" || it == "FALL")
                    }
                    ?: ""
        }
        if (position.status == "CLOSED") return
        position.expiryEpoch = contract.optLong("date_expiry", position.expiryEpoch)
        val actualPurchaseTime = contract.optLong("purchase_time", 0L).takeIf { it > 0L }
            ?: contract.optLong("date_start", 0L).takeIf { it > 0L } ?: 0L
        if (actualPurchaseTime > 0L) {
            if (position.openedAtEpoch <= 0L) position.openedAtEpoch = actualPurchaseTime
            if (position.executionEpoch <= 0L) position.executionEpoch = actualPurchaseTime
        }
        val confirmedStake = contract.optDouble("buy_price", position.stake)
        if (confirmedStake.isFinite() && confirmedStake > 0.0) {
            if (position.initialStake <= 0.0) position.initialStake = confirmedStake
            position.stake = confirmedStake
        }
        position.profit = contract.optDouble("profit", position.profit)
        val entryTick = contract.optDouble("entry_spot", contract.optDouble("entry_tick", 0.0))
        if (entryTick.isFinite() && entryTick > 0.0 && position.entryLastCandleClosePrice <= 0.0) {
            position.entryLastCandleClosePrice = entryTick
        }
        val validToSell = contract.opt("is_valid_to_sell")
        position.canSell = when (validToSell) {
            is Boolean -> validToSell
            is Number -> validToSell.toInt() == 1
            is String -> validToSell.equals("true", true) || validToSell == "1"
            else -> false
        }
        val isSold = listOf(contract.opt("is_sold"), contract.opt("is_expired")).any { v ->
            when (v) {
                is Boolean -> v
                is Number -> v.toInt() == 1
                is String -> v.equals("true", true) || v == "1"
                else -> false
            }
        }
        if (isSold) {
            subscribedContracts.remove(contractId)
            position.status = "CLOSED"
            position.canSell = false
            position.trailingClosePending = false
            position.trailingCloseRejected = false
            position.basketClosePending = false
            position.basketCloseAtMarket = false
            val exitSpot = contract.optDouble("exit_tick", contract.optDouble("current_spot", 0.0))
            if (exitSpot.isFinite() && exitSpot > 0.0) position.exitPrice = exitSpot
            position.closedAt = contract.optLong("sell_time", 0L).takeIf { it > 0L }
                ?: contract.optLong("date_expiry", 0L).takeIf { it > 0L }
                ?: (System.currentTimeMillis() / 1000L)
            notifyTradeClosed(position)
            savePositions()
            m15CandlesByIndex[position.symbol]?.let { evaluateOrderBlockTouchState(position.symbol, it) }
            latestPrices[position.symbol]?.let { evaluateOriginalEntries(position.symbol, it) }
            return
        } else if (position.status != "CLOSING") {
            position.status = "OPEN"
        }
        if (position.status == "OPEN" && !isSold) {
            evaluateContractTrailingStop(position)
        }
        savePositionsThrottled()
    }
        private fun isEndsOutsidePosition(position: Position): Boolean =
        position.role == "ENDS_OUTSIDE" || position.direction == "ENDS OUTSIDE"
    
    // Profit protection:
    // ORIGINAL keeps its own rule: peak +30% -> floor +15%, peak +37% ->
    // floor +22%, peak +50% -> floor +35%, peak +60% -> floor +45%,
    // peak +75% -> floor +65%, peak +85% -> floor +75%, peak +90% -> close.
    // Execution 2 leg 2 Touch + leg 3 Rise/Fall are ONE basket measured
    // against ONE stake: basket +30% activates, floor starts +15%, and the
    // floor grows 15 points below basket peak. Option B: do NOT close at
    // basket +85%. Basket peak +100% makes floor +85%; both legs close
    // together only when the basket reverses to that floor. Original +15%
    // banked plus basket +85% banked equals +100% of one stake.
    // Pyramid entries are currently OFF: evaluateProfitPyramiding is not
    // called. Legacy pyramid and Ends Outside code below is retained only
    // for old positions; it does not change the Execution 2 basket rule.
    private fun isExecutionRole(role: String): Boolean =
        role == "ORIGINAL" || role.startsWith("RETEST")

    private fun setupKeyAlreadyExecuted(setupKey: String): Boolean =
        setupKey.isNotBlank() && setupKey in consumedEngineSignals &&
            positions.values.any {
                it.setupKey == setupKey &&
                    (it.contractId > 0L ||
                        (it.status != "CLOSED" && !it.status.startsWith("ERROR")))
            }

    private fun closePairedExecution2LegIfOtherFailed(failedPosition: Position) {
        val pairedRole = when (failedPosition.role) {
            "RETEST_TOUCH" -> "RETEST_RISEFALL"
            "RETEST_RISEFALL" -> "RETEST_TOUCH"
            else -> return
        }
        if (failedPosition.contractId > 0L || failedPosition.originalId.isBlank()) return

        // Execution 2 is one paired execution: TOUCH + RISE/FALL.
        // If either leg is rejected before Deriv gives it a contract,
        // the other leg must not remain running alone.
        activeOrderBlocksByIndex[failedPosition.symbol].orEmpty()
            .firstOrNull { it.firstOriginalId == failedPosition.originalId }
            ?.apply {
                secondExecutionEpoch = 0L
                secondDurationSeconds = 0L
                secondExpiryEpoch = 0L
            }
        syncPrimaryOrderBlock(failedPosition.symbol)
        saveOrderBlockState(failedPosition.symbol)

        val pairedLeg = positions.values.firstOrNull {
            it.localId != failedPosition.localId &&
                it.role == pairedRole &&
                it.originalId == failedPosition.originalId &&
                it.symbol == failedPosition.symbol &&
                it.status != "CLOSED" &&
                !it.status.startsWith("ERROR")
        } ?: return

        if (!pairedLeg.auditStage9Text.contains("PAIRED LEG CLOSED")) {
            pairedLeg.auditStage9Text =
                (pairedLeg.auditStage9Text +
                    " · OTHER EXECUTION 2 LEG REJECTED BEFORE CONTRACT · PAIRED LEG CLOSED")
                    .trim(' ', '·')
        }
        requestBasketLegClose(pairedLeg)
    }

    private fun trailingActivationPercent(role: String, isEndsOutside: Boolean = false): Double = 30.0
    private fun trailingProtectionPercent(peakPercent: Double, role: String = "ORIGINAL", isEndsOutside: Boolean = false): Double {
        if (!peakPercent.isFinite()) return 0.0
        if (isEndsOutside) {
            if (peakPercent < 30.0) return 0.0
            val completedSteps = floor((peakPercent - 30.0) / 10.0).toInt().coerceAtLeast(0)
            return 20.0 + (completedSteps * 10.0)
        }
        return when {
            peakPercent >= 90.0 -> 90.0
            peakPercent >= 75.0 -> floor(peakPercent - 10.0)
            isExecutionRole(role) && peakPercent >= 30.0 -> floor(peakPercent - 15.0)
            !isExecutionRole(role) && peakPercent >= 30.0 -> floor(peakPercent - 15.0)
            else -> 0.0
        }
    }

    private fun requestPositionClose(position: Position, minimumPayout: Double): Boolean {
        if (position.status == "CLOSED" || position.status.startsWith("ERROR")) return false
        if (position.contractId <= 0L || !position.canSell || position.trailingClosePending) return false

        position.trailingCloseAttempts += 1
        position.trailingClosePending = true
        position.lastSellAttemptEpoch = System.currentTimeMillis() / 1000L
        position.lastSellError = ""
        position.trailingCloseFloorPrice = minimumPayout
        position.status = "CLOSING"
        savePositions()

        val req = ++requestCounter
        pendingRequests[req] = position.localId
        val sent = client.send(
            JSONObject()
                .put("sell", position.contractId)
                .put("price", minimumPayout)
                .put("req_id", req)
        )
        if (!sent) {
            pendingRequests.remove(req)
            position.trailingClosePending = false
            position.trailingCloseRejected = true
            position.status = "OPEN"
            savePositions()
            return false
        }
        return true
    }

    private fun requestBasketLegClose(position: Position) {
        if (position.status == "CLOSED" || position.status.startsWith("ERROR")) return

        // Latch the basket decision. If the pyramid has not been bought yet,
        // the proposal/contracts handlers stop it before buy. If the buy is
        // already in flight or the contract is not sellable yet, the next
        // open-contract update completes the exit.
        position.basketClosePending = true
        position.basketCloseAtMarket = true

        if (position.contractId > 0L && position.canSell && !position.trailingClosePending) {
            requestPositionClose(position, 0.0)
        } else {
            savePositions()
        }
    }

    private fun closePyramidBasket(original: Position) {
        val parentOriginalId = original.originalId.ifBlank { original.localId }
        positions.values
            .filter { sibling ->
                sibling.localId != original.localId &&
                    sibling.originalId == parentOriginalId &&
                    sibling.role.startsWith("SCALE_") &&
                    sibling.status != "CLOSED" &&
                    !sibling.status.startsWith("ERROR")
            }
            .sortedBy { it.role }
            .forEach { requestBasketLegClose(it) }
    }

    // Basket-net protection: after a pyramid leg is bought, protect the
    // combined profit, not only the original. Net percent is combined
    // profit divided by one execution stake (the original stake), so
    // +15% means +15% of one 3% execution. The floor starts at +15%
    // and rises to basket peak minus 15 points.
    private fun evaluateBasketNetProtection(original: Position): Boolean {
        if (original.role != "ORIGINAL" || original.status != "OPEN" ||
            original.basketClosePending || isEndsOutsidePosition(original)
        ) return original.basketClosePending

        val parentOriginalId = original.originalId.ifBlank { original.localId }
        val legs = positions.values.filter { sibling ->
            sibling.localId != original.localId &&
                sibling.originalId == parentOriginalId &&
                sibling.role.startsWith("SCALE_") &&
                !sibling.status.startsWith("ERROR") &&
                (sibling.contractId > 0L || sibling.status == "CLOSED")
        }
        if (legs.isEmpty()) return false

        val baseStake = original.initialStake.takeIf { it > 0.0 && it.isFinite() }
            ?: original.stake.takeIf { it > 0.0 && it.isFinite() }
            ?: return false
        val basketProfit = original.profit + legs.sumOf { it.profit }
        val basketNetPercent = (basketProfit / baseStake) * 100.0
        if (!basketNetPercent.isFinite()) return false

        val oldPeakPercent = original.basketPeakPercent
        val oldStopPercent = original.basketStopPercent
        original.basketNetPercent = basketNetPercent
        if (basketNetPercent > original.basketPeakPercent) {
            original.basketPeakPercent = basketNetPercent
        }
        original.basketStopPercent = maxOf(15.0, original.basketPeakPercent - 15.0)

        if (basketNetPercent > original.basketStopPercent) {
            if (original.basketPeakPercent != oldPeakPercent ||
                original.basketStopPercent != oldStopPercent
            ) {
                savePositions()
            }
            return false
        }

        // Latch the basket exit. Original and legs close at market so a
        // minimum-payout rejection on one leg cannot surrender the net
        // floor while the other leg keeps moving.
        original.basketClosePending = true
        original.basketCloseAtMarket = true
        closePyramidBasket(original)
        if (original.canSell && !original.trailingClosePending) {
            requestPositionClose(original, 0.0)
        }
        savePositions()
        return true
    }

    // Execution 2 basket protection (option B): leg 2 Touch and leg 3
    // Rise/Fall are one basket. Combined profit is measured against ONE
    // stake. Basket activates at +30%, protects +15%, and the floor grows
    // 15 points below basket peak. It does NOT close at basket +85%.
    // Basket peak +100% makes floor +85%; both legs close together only
    // when basket reverses to that floor. If basket gaps below the floor
    // while still positive, both legs sell at market to bank the remaining
    // profit. If basket has already fallen to breakeven or loss, do not
    // force a loss close; wait for recovery to half the floor (minimum
    // +15%) and bank that recovered profit.
    private fun evaluateExecution2BasketProtection(position: Position) {
        if (position.role != "RETEST_TOUCH" && position.role != "RETEST_RISEFALL") return
        if (position.originalId.isBlank()) return

        val legs = positions.values.filter { sibling ->
            sibling.originalId == position.originalId &&
                sibling.symbol == position.symbol &&
                (sibling.role == "RETEST_TOUCH" || sibling.role == "RETEST_RISEFALL") &&
                !sibling.status.startsWith("ERROR") &&
                (sibling.contractId > 0L || sibling.status == "CLOSED")
        }
        if (legs.map { it.role }.distinct().size < 2) return

        val original = positions.values.firstOrNull { candidate ->
            candidate.role == "ORIGINAL" &&
                candidate.originalId.ifBlank { candidate.localId } == position.originalId
        }
        val baseStake = original?.initialStake?.takeIf { it > 0.0 && it.isFinite() }
            ?: original?.stake?.takeIf { it > 0.0 && it.isFinite() }
            ?: legs.map { it.initialStake.takeIf { stake -> stake > 0.0 && stake.isFinite() } ?: it.stake }
                .filter { it > 0.0 && it.isFinite() }
                .maxOrNull()
            ?: return

        val basketPercent = (legs.sumOf { it.profit } / baseStake) * 100.0
        if (!basketPercent.isFinite()) return

        val oldPeakPercent = legs.maxOf { it.basketPeakPercent }
        val oldStopPercent = legs.maxOf { it.basketStopPercent }
        val wasActivated = legs.any { it.basketTrailingActivated }
        val wasFloorMissed = legs.any { it.basketFloorMissed }
        val exitAlreadyLatched = legs.any { it.basketClosePending && it.basketCloseAtMarket }
        val peakPercent = maxOf(oldPeakPercent, basketPercent)
        val activated = wasActivated || peakPercent >= 30.0
        val stopPercent = if (activated) {
            maxOf(oldStopPercent, 15.0, floor(peakPercent - 15.0))
        } else {
            0.0
        }

        var floorMissed = wasFloorMissed
        if (activated && stopPercent > 0.0) {
            val recoveryBankPercent = maxOf(15.0, stopPercent * 0.5)
            if (!wasActivated && basketPercent <= 0.0 && basketPercent <= stopPercent) {
                floorMissed = true
            } else if (floorMissed && basketPercent >= recoveryBankPercent) {
                floorMissed = false
            }
        }

        val floorExit = activated &&
            !floorMissed &&
            stopPercent > 0.0 &&
            basketPercent <= stopPercent &&
            basketPercent < peakPercent

        // If the basket exit was latched but price gapped through the floor
        // to breakeven or loss before either sell filled, do not force a
        // loss close. Mark the floor missed and wait for recovery.
        if ((exitAlreadyLatched || floorExit) && basketPercent <= 0.0) {
            legs.forEach { leg ->
                leg.basketNetPercent = basketPercent
                leg.basketPeakPercent = peakPercent
                leg.basketStopPercent = stopPercent
                leg.basketTrailingActivated = activated
                leg.basketFloorMissed = true
                leg.basketClosePending = false
                leg.basketCloseAtMarket = false
                leg.trailingCloseRejected = false
                leg.trailingCloseAttempts = 0
                leg.lastSellError = ""
            }
            savePositions()
            return
        }

        legs.forEach { leg ->
            leg.basketNetPercent = basketPercent
            leg.basketPeakPercent = peakPercent
            leg.basketStopPercent = stopPercent
            leg.basketTrailingActivated = activated
            leg.basketFloorMissed = floorMissed
        }

        if ((exitAlreadyLatched || floorExit) && basketPercent > 0.0) {
            // Latch both legs and sell at market. A minimum-payout sell on
            // one leg cannot protect the combined basket floor, and a
            // rejected or not-valid-to-sell leg must keep retrying while
            // the basket is still positive instead of cancelling the exit.
            legs.filter { it.status != "CLOSED" }
                .sortedBy { it.role }
                .forEach { requestBasketLegClose(it) }
            savePositions()
            return
        }

        if (floor(peakPercent) != floor(oldPeakPercent) ||
            stopPercent != oldStopPercent ||
            activated != wasActivated ||
            floorMissed != wasFloorMissed
        ) {
            savePositions()
        }
    }

    private fun evaluateProfitPyramiding(position: Position, currentPercent: Double, nowEpoch: Long) {
        if (position.role != "ORIGINAL" || position.status != "OPEN" || !autoTradingEnabled || !accountConnected) return
        if (!position.canSell && position.openedAtEpoch > 0L && nowEpoch - position.openedAtEpoch > 120L) return
        val pyramidDurationSeconds = if (position.expiryEpoch > nowEpoch) position.expiryEpoch - nowEpoch else 0L
        if (position.expiryEpoch > 0L && pyramidDurationSeconds < 900L) return
        if (!currentPercent.isFinite() || currentPercent >= 90.0 || position.basketClosePending) return
        if (!canOpenNewTradeByPolicy()) return
        val baseStake = roundStake((dailyCapital * 0.03).takeIf { it > 0.0 } ?: position.initialStake)
        if (baseStake <= 0.0 || availableBalance + 0.000001 < baseStake + reservedStake()) return
        val lockedDirection = lockedSetupDirection(position) ?: return
        if (position.direction != lockedDirection) return
        if (position.originalSignalDirection.isBlank()) {
            position.originalSignalDirection = lockedDirection
        }
        val parentOriginalId = position.originalId.ifBlank { position.localId }
        val hasOppositeSibling = positions.values.any { sibling ->
            sibling.originalId == parentOriginalId &&
                sibling.localId != position.localId &&
                sibling.status != "CLOSED" &&
                !sibling.status.startsWith("ERROR") &&
                (sibling.direction == "RISE" || sibling.direction == "FALL") &&
                sibling.direction != lockedDirection
        }
        if (hasOppositeSibling) return

        // Hard cap: maximum two pyramid legs per setup, including any legs
        // already opened under the previous +40%/+50% ladder.
        val existingPyramidRoles = positions.values
            .filter { sibling ->
                sibling.originalId == parentOriginalId &&
                    sibling.role.startsWith("SCALE_") &&
                    !sibling.status.startsWith("ERROR")
            }
            .map { it.role }
            .toSet()
        var pyramidCount = existingPyramidRoles.size
        if (pyramidCount >= 2) return

        // Two pyramid legs, each 3%: first at ORIGINAL +30%, second at
        // ORIGINAL +60%. Together with the 3% original, maximum planned
        // exposure is 9%. If profit jumps straight through +60% before the
        // first leg exists, open only the +60% leg at that price; do not add
        // both pyramids in the same update.
        val jumpStraightToScale60 = currentPercent >= 60.0 &&
            existingPyramidRoles.isEmpty() &&
            !position.scale30Triggered &&
            !position.scale60Triggered
        val legs = if (jumpStraightToScale60) {
            listOf(Triple(60.0, "SCALE_60", false))
        } else {
            listOf(
                Triple(30.0, "SCALE_30", position.scale30Triggered),
                Triple(60.0, "SCALE_60", position.scale60Triggered)
            )
        }
        for ((triggerPct, role, alreadyTriggered) in legs) {
            if (currentPercent < triggerPct) continue
            val existingLeg = role in existingPyramidRoles
            if (alreadyTriggered || existingLeg) {
                when (role) {
                    "SCALE_30" -> position.scale30Triggered = true
                    "SCALE_60" -> position.scale60Triggered = true
                }
                continue
            }
            if (pyramidCount >= 2) continue
            // If one legacy leg already exists and it is not SCALE_30, reserve
            // the remaining slot for the +60% leg instead of adding SCALE_30 late.
            if (role == "SCALE_30" && existingPyramidRoles.isNotEmpty()) continue
            if (availableBalance + 0.000001 < baseStake + reservedStake()) return
            val submitted = openPosition(
                symbol = position.symbol, direction = lockedDirection, role = role,
                stake = baseStake, originalId = parentOriginalId,
                entryMssDirection = position.entryMssDirection,
                entryMssCloseEpoch = position.entryMssCloseEpoch,
                entryChochDirection = position.entryChochDirection,
                entryChochCloseEpoch = position.entryChochCloseEpoch,
                entryMssPrice = position.entryMssPrice, entryChochPrice = position.entryChochPrice,
                entryLastCandleClosePrice = latestPrices[position.symbol] ?: position.entryLastCandleClosePrice,
                entryLastCandleCloseEpoch = nowEpoch,
                engineType = "SCALE_IN_+${triggerPct.toInt()}%",
                setupKey = (position.setupKey.ifBlank { parentOriginalId }) + "|" + role,
                durationSecondsOverride = pyramidDurationSeconds
            )
            if (submitted) {
                pyramidCount += 1
                when (role) {
                    "SCALE_30" -> position.scale30Triggered = true
                    "SCALE_60" -> {
                        position.scale60Triggered = true
                        if (jumpStraightToScale60) position.scale30Triggered = true
                    }
                }
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == role }?.apply {
                    direction = lockedDirection
                    originalSignalDirection = lockedDirection
                    auditStage1Text = "PYRAMID SCALE-IN (+${triggerPct.toInt()}% PROFIT TRIGGERED ON ORIGINAL · EXPIRES WITH ORIGINAL)"
                    auditStage2Text = position.auditStage1Text
                    auditStage3Text = position.auditStage3Text
                    auditStage4Text = position.auditStage4Text
                    auditStage5Text = position.auditStage5Text
                    auditStage6Text = position.auditStage6Text
                    auditStage7Text = position.auditStage7Text
                    auditStage8Text = position.auditStage8Text
                    auditStage9Text = position.auditStage9Text
                }
                savePositions()
            }
        }
    }
        private fun evaluateContractTrailingStop(position: Position) {
        if (position.status != "OPEN" || position.contractId <= 0L ||
            position.stake <= 0.0 || !position.stake.isFinite() ||
            position.trailingClosePending) return

        val nowEpoch = System.currentTimeMillis() / 1000L
        val currentPercent = (position.profit / position.stake) * 100.0
        if (!currentPercent.isFinite()) return

        val isEndsOutside = isEndsOutsidePosition(position)
        val hardTpTriggerPct = if (isEndsOutside) 57.0 else 90.0
        val hardTpFloorPct = if (isEndsOutside) 54.0 else 90.0
        val wasActivated = position.trailingActivated
        val wasFloorMissed = position.trailingFloorMissed
        val oldPeakPercent = position.trailingPeakPercent
        val oldStopPercent = position.trailingStopPercent
position.peakProfitRecorded = true
if (currentPercent > position.trailingPeakPercent) {
    position.trailingPeakPercent = currentPercent
}
        val peakPercent = position.trailingPeakPercent

        // Execution 2 legs do not trail separately. Their individual peak
        // above is history only; profit protection is the combined basket.
        if (position.role == "RETEST_TOUCH" || position.role == "RETEST_RISEFALL") {
            evaluateExecution2BasketProtection(position)
            return
        }

        // Record peak and floor even when the contract is not sellable yet.
        // Otherwise a move to +30%/+60% and reversal before sell becomes
        // available would lose the protection that was already earned.
        if (peakPercent >= trailingActivationPercent(position.role, isEndsOutside)) {
            position.trailingActivated = true
            if (currentPercent > position.trailingPeakPercent) {
                position.trailingPeakPercent = currentPercent
                if (!position.basketClosePending) {
                    position.trailingCloseRejected = false
                    position.trailingCloseAttempts = 0
                }
            } else if (position.trailingPeakPercent < peakPercent) {
                position.trailingPeakPercent = peakPercent
            }
            val calculatedStopPercent = trailingProtectionPercent(
                position.trailingPeakPercent,
                position.role,
                isEndsOutside
            )
            // A rule update must never loosen a floor already earned by a
            // running trade. The stored peak is also preserved above, so a
            // trade that reached +37% or +56% before this update keeps the
            // corresponding +22% or +41% floor. But if the new rule is
            // activated only after current profit has already fallen to a
            // loss, the floor was missed before protection became live.
            // Do not retroactively force a market close at a loss. If the
            // trade later recovers to at least half the floor (minimum
            // +15%), clear the missed state so that recovered profit can
            // be banked instead of waiting for the full floor and risking
            // expiry. Recovery above the full floor also clears it and
            // makes protection live again.
            position.trailingStopPercent = maxOf(oldStopPercent, calculatedStopPercent)
            if (position.trailingStopPercent > 0.0) {
                val recoveryBankPercent = maxOf(15.0, position.trailingStopPercent * 0.5)
                if (!wasActivated && currentPercent <= 0.0 &&
                    currentPercent <= position.trailingStopPercent
                ) {
                    position.trailingFloorMissed = true
                } else if (position.trailingFloorMissed &&
                    currentPercent >= recoveryBankPercent
                ) {
                    position.trailingFloorMissed = false
                }
            }
        }

        val hardExit = peakPercent >= hardTpTriggerPct &&
            !position.trailingFloorMissed &&
            (!isEndsOutside || position.profit > 0.0)
        if (hardExit) {
            position.trailingActivated = true
            position.trailingPeakPercent = peakPercent
            position.trailingStopPercent = hardTpFloorPct
        }
        val floorExit = position.trailingActivated &&
            !position.trailingFloorMissed &&
            (peakPercent >= trailingActivationPercent(position.role, isEndsOutside) ||
                oldStopPercent > 0.0) &&
            position.trailingStopPercent > 0.0 &&
            currentPercent <= position.trailingStopPercent &&
            currentPercent < peakPercent

        // Basket-net protection is evaluated on both original and pyramid
        // contract updates, because either leg's profit can move the
        // combined net through its floor.
        if (!isEndsOutside && !position.basketClosePending) {
            if (position.role == "ORIGINAL") {
                evaluateBasketNetProtection(position)
            } else if (position.role.startsWith("SCALE_")) {
                val original = positions.values.firstOrNull { candidate ->
                    candidate.role == "ORIGINAL" &&
                        candidate.originalId.ifBlank { candidate.localId } == position.originalId
                }
                if (original != null) evaluateBasketNetProtection(original)
            }
        }

        // Latch the exit once the floor or hard target is reached. A later
        // recovery does not cancel a stop that has already triggered.
        if ((hardExit || floorExit) && !position.basketClosePending) {
            position.basketClosePending = true
            position.basketCloseAtMarket = false
            if (position.role == "ORIGINAL" && !isEndsOutside) {
                closePyramidBasket(position)
            }
        }

        // Pyramids are new contracts, so do not block them merely because the
        // original is not yet valid to sell or is inside the 5-second
        // trailing-close age guard. They are blocked once an exit has latched
        // or the original has reached the +90% hard close.
        if (!position.basketClosePending &&
            position.profit > 0.0 &&
            position.role == "ORIGINAL"
        ) {
         // Pyramid entries disabled: evaluateProfitPyramiding(position, currentPercent, nowEpoch)
        }

        if (!position.basketClosePending) {
            if (position.trailingActivated != wasActivated ||
                position.trailingFloorMissed != wasFloorMissed ||
                floor(position.trailingPeakPercent) != floor(oldPeakPercent) ||
                position.trailingStopPercent != oldStopPercent
            ) {
                savePositions()
            }
            return
        }

        // A basket leg closes at market because the original has already made
        // the exit decision. Its own floor no longer applies.
        if (position.basketCloseAtMarket) {
            if (position.canSell) {
                requestPositionClose(position, 0.0)
            } else {
                savePositions()
            }
            return
        }

        // The close triggers at the protected floor. Allow only 0.5 point of
        // sell-price tolerance for movement while the request is in flight;
        // the old 2-point tolerance surrendered too much of the floor.
        val protectedFloorPercent = if (hardExit && !isEndsOutside) {
            hardTpFloorPct
        } else {
            (position.trailingStopPercent - 0.5).coerceAtLeast(0.0)
        }

        // Critical safety guard: never force a market close at a loss just
        // because a profit floor was missed. That fallback previously
        // turned a missed +22% floor into a forced market close at about
        // -62%. But if current profit is still positive below the floor,
        // bank that profit at market instead of cancelling the exit and
        // waiting for recovery above the floor. The previous guard was
        // too rigid: a Rise leg with peak +82.6% and floor +72% fell
        // below +71.5% before the sell filled, the exit was cancelled,
        // recovery above +72% never came, and the contract expired at
        // -100%.
        val floorAlreadyMissed = currentPercent < protectedFloorPercent &&
            currentPercent <= 0.0
        if (floorAlreadyMissed) {
            position.trailingFloorMissed = true
            position.basketClosePending = false
            position.basketCloseAtMarket = false
            position.trailingCloseRejected = false
            position.trailingCloseAttempts = 0
            position.lastSellError = ""
            savePositions()
            return
        }

        if (!position.canSell) {
            savePositions()
            return
        }
        if (position.openedAtEpoch > 0L && (nowEpoch - position.openedAtEpoch) < 5L) {
            savePositions()
            return
        }

        val useMarketFallback = position.trailingCloseRejected ||
            position.trailingCloseAttempts + 1 >= 3 ||
            position.trailingStopPercent <= 0.0 ||
            currentPercent < protectedFloorPercent
        val minimumPayout = if (useMarketFallback) {
            0.0
        } else {
            roundStake(position.stake * (1.0 + (protectedFloorPercent / 100.0)))
        }
        requestPositionClose(position, minimumPayout)
    }

    fun closeRunningPosition(localId: String): Boolean {
        val position = positions[localId] ?: return false
        if (!accountConnected || position.contractId <= 0L || !position.canSell || position.status != "OPEN") {
            return false
        }
        position.status = "CLOSING"
        position.trailingClosePending = true
        position.trailingCloseAttempts += 1
        position.lastSellAttemptEpoch = System.currentTimeMillis() / 1000L
        position.lastSellError = ""
        savePositions()
        val req = ++requestCounter
        pendingRequests[req] = position.localId
        val sent = client.send(JSONObject().put("sell", position.contractId).put("price", 0).put("req_id", req))
        if (!sent) {
            pendingRequests.remove(req)
            position.status = "OPEN"
            position.trailingClosePending = false
            position.trailingCloseRejected = true
            position.lastSellError = "Sell request could not be sent"
            savePositions()
        }
        return sent
    }
        private val engineLock = Any()

    private fun utcDayKey(epochSec: Long): String {
        val safeSec = if (epochSec > 0L) epochSec else (System.currentTimeMillis() / 1000L)
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(safeSec * 1000L))
    }

    private fun roundStake(value: Double): Double {
        if (!value.isFinite() || value <= 0.0) return 0.0
        val scale = if (accountCurrency.equals("BTC", true)) 8 else 2
        return BigDecimal.valueOf(value).setScale(scale, RoundingMode.HALF_UP).toDouble()
    }

    private fun reservedStake(): Double = positions.values
        .filter { it.status == "CHECKING DURATION" || it.status == "REQUESTING PROPOSAL" || it.status == "BUYING" || it.status == "PROPOSAL" }
        .sumOf { it.stake }

    private fun moneyScale(): Int = if (accountCurrency.equals("BTC", true)) 8 else 2

    private fun calculatePreviousDailyLevels(symbol: String, sorted: List<DerivApiClient.Candle>) {
        if (sorted.isEmpty()) return
        val latestDay = utcDayKey(sorted.last().epoch)
        val prevDayCandles = sorted.filter { utcDayKey(it.epoch) < latestDay }
        if (prevDayCandles.isEmpty()) return
        val prevDayKey = utcDayKey(prevDayCandles.last().epoch)
        val targetCandles = prevDayCandles.filter { utcDayKey(it.epoch) == prevDayKey }
        if (targetCandles.isNotEmpty()) {
            val prevHigh = targetCandles.maxOf { it.high }
            val prevLow = targetCandles.minOf { it.low }
            dailyLevels[symbol] = prevHigh to prevLow
        }
    }

    // Structure levels are exact: mitigation/touch means price actually
    // reached the zone, not a buffer outside the zone.
    private fun candleTouchesZone(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean {
        if (low <= 0.0 || high <= low) return false
        return candle.high >= low && candle.low <= high
    }

    // FVG BALANCE means the gap is fully filled to its far side:
    // bullish FVG low must be reached, bearish FVG high must be reached.
    // Entering the near side of the FVG is not balance.
    private fun candleBalancesFvg(ob: OrderBlockState, candle: DerivApiClient.Candle): Boolean {
        if (ob.fvgLow <= 0.0 || ob.fvgHigh <= ob.fvgLow) return false
        return if (ob.direction == "RISE") {
            candle.low <= ob.fvgLow
        } else {
            candle.high >= ob.fvgHigh
        }
    }

    private fun quoteBalancesFvg(ob: OrderBlockState, quote: Double): Boolean {
        if (quote <= 0.0 || ob.fvgLow <= 0.0 || ob.fvgHigh <= ob.fvgLow) return false
        return if (ob.direction == "RISE") quote <= ob.fvgLow else quote >= ob.fvgHigh
    }

    // PROHIBITED MISTAKE CLASS: a proved step (OB mitigation, FVG
    // full balance, H1 valid close, pink, CHoCH) must never be
    // cleared because its candle is still forming or missing from
    // a closed-candle list. Missing proof is not disproof. A proved
    // step is cleared only when a closed candle proves it false,
    // it predates the mitigation start, or the setup itself is
    // invalidated / reset after a trade.
    private fun clearFvgBalanceEpisode(ob: OrderBlockState) {
        ob.fvgMitigatedEpoch = 0L
        ob.h1ValidCloseEpoch = 0L
        ob.h1ValidClosePrice = 0.0
        clearExecution1Block(ob)
        clearM15OrderBlock(ob)
    }

    private fun clearObMitigationEpisode(ob: OrderBlockState) {
        ob.touched = false
        ob.touchedEpoch = 0L
        ob.touchedCandleHigh = 0.0
        ob.touchedCandleLow = 0.0
        ob.h1ObRearmRequired = false
        ob.m15ExpiredIdentifiedEpoch = 0L
        clearFvgBalanceEpisode(ob)
    }

    // The FVG must come from the same displacement candles as the OB.
    // fvgEpoch is the middle FVG candle; it must be the OB candle itself
    // or within two H1 candles of the OB origin candle.
    private fun fvgMatchesObCandles(ob: OrderBlockState): Boolean {
        if (ob.originEpoch <= 0L || ob.fvgEpoch <= 0L) return false
        val diff = if (ob.fvgEpoch >= ob.originEpoch) {
            ob.fvgEpoch - ob.originEpoch
        } else {
            ob.originEpoch - ob.fvgEpoch
        }
        return diff <= 2L * 3600L
    }

    // An OB qualifies only with a real FVG: width at least 10% of the
    // OB height, overlapping the OB, formed beside the OB candle.
    private fun hasQualifiedFvg(ob: OrderBlockState): Boolean {
        val obHeight = ob.high - ob.low
        val fvgHeight = ob.fvgHigh - ob.fvgLow
        return obHeight > 0.0 && ob.fvgLow > 0.0 && fvgHeight > 0.0 &&
            fvgHeight + 0.000000001 >= obHeight * 0.10 &&
            ob.fvgLow <= ob.high && ob.fvgHigh >= ob.low &&
            fvgMatchesObCandles(ob)
    }

    // Displacement proof from the H1 candles themselves, not from stored
    // fields alone: the stored FVG must be the exact three-candle gap,
    // its middle candle must close in the setup direction, and that
    // displacement leg (middle, next, or the CHoCH/BOS candle) must
    // close beyond the governing break level. No proof, no OB. A setup
    // that already executed stays alive for Execution 2.
    private fun hasFvgDisplacementProof(
        ob: OrderBlockState,
        closedCandles: List<DerivApiClient.Candle>
    ): Boolean {
        if (ob.firstExecutionEpoch > 0L) return true
        if (!hasQualifiedFvg(ob)) return false
        val byEpoch = closedCandles.associateBy { it.epoch }
        val prev = byEpoch[ob.fvgEpoch - 3600L] ?: return false
        val mid = byEpoch[ob.fvgEpoch] ?: return false
        val next = byEpoch[ob.fvgEpoch + 3600L] ?: return false
        fun closeEnough(a: Double, b: Double): Boolean =
            (if (a >= b) a - b else b - a) <= 0.000000001
        val fvgPattern = if (ob.direction == "RISE") {
            next.low > prev.high &&
                closeEnough(prev.high, ob.fvgLow) &&
                closeEnough(next.low, ob.fvgHigh)
        } else {
            next.high < prev.low &&
                closeEnough(next.high, ob.fvgLow) &&
                closeEnough(prev.low, ob.fvgHigh)
        }
        if (!fvgPattern) return false
        val directional = if (ob.direction == "RISE") {
            mid.close > mid.open
        } else {
            mid.close < mid.open
        }
        if (!directional) return false
        val breakLevel = if (ob.setupMode == "CONTINUATION") {
            ob.h1BosPrice.takeIf { it > 0.0 } ?: ob.h1ChochPrice
        } else {
            ob.h1ChochPrice
        }
        if (breakLevel <= 0.0) return false
        val breakClose = byEpoch[ob.h1ChochEpoch]?.close
        val displacementCloses = listOfNotNull(mid.close, next.close, breakClose)
        return if (ob.direction == "RISE") {
            displacementCloses.any { it > breakLevel }
        } else {
            displacementCloses.any { it < breakLevel }
        }
    }

    // Balance/mitigation counting starts only after the 1H OB has been
    // identified by the H1 CHoCH candle completing. A retrace into the
    // FVG/OB before that identification is formation movement, not
    // step 2 balance and not step 4 mitigation.
    private fun obMitigationStartEpoch(ob: OrderBlockState): Long {
        val fvgFormationEnd = if (ob.fvgEpoch > 0L) {
            ob.fvgEpoch + 2L * 3600L
        } else {
            Long.MAX_VALUE
        }
        val identifiedEnd = if (ob.identifiedEpoch > 0L) {
            ob.identifiedEpoch + 3600L
        } else {
            Long.MAX_VALUE
        }
        return maxOf(ob.originEpoch + 3600L, fvgFormationEnd, identifiedEnd)
    }

    private fun isValidH1OrderBlock(ob: OrderBlockState, nowSec: Long): Boolean {
        val expectedStructure = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
        return !ob.consumed && !ob.invalidated &&
            (ob.direction == "RISE" || ob.direction == "FALL") &&
            ob.low > 0.0 && ob.high > ob.low &&
            ((ob.setupMode == "REVERSAL" &&
                !ob.marketStructure.contains("CONTINUATION")) ||
                (ob.setupMode == "CONTINUATION" &&
                    ob.marketStructure.contains("CONTINUATION"))) &&
            ob.h4Structure == expectedStructure &&
            ob.h1Structure == expectedStructure &&
            (ob.firstExecutionEpoch > 0L || hasQualifiedFvg(ob)) &&
            ob.h1SweepEpoch > 0L && ob.h1ChochEpoch > ob.h1SweepEpoch &&
            ob.identifiedEpoch >= ob.h1ChochEpoch &&
            ((ob.firstExecutionEpoch > 0L && nowSec <= firstExpiryEpoch(ob)) ||
                nowSec - ob.identifiedEpoch in 0L..activeSetupWindowSec)
    }

    // Pink may form only after the H1 valid close that follows FVG + OB
    // mitigation. The legacy function name is retained for callers.
    private fun h1TouchCandleEndEpoch(ob: OrderBlockState): Long {
        return if (ob.h1ValidCloseEpoch > 0L) ob.h1ValidCloseEpoch + 3600L else 0L
    }

    private fun clearM15OrderBlock(ob: OrderBlockState, rememberExpired: Boolean = false) {
        if (rememberExpired && ob.entryObIdentifiedEpoch > 0L) {
            ob.m15ExpiredIdentifiedEpoch = maxOf(ob.m15ExpiredIdentifiedEpoch, ob.entryObIdentifiedEpoch)
        }
        ob.entryObLow = 0.0
        ob.entryObHigh = 0.0
        ob.entryObEpoch = 0L
        ob.entryObIdentifiedEpoch = 0L
        ob.m15ObTouched = false
        ob.m15ObTouchEpoch = 0L
        ob.m15ObTouchPrice = 0.0
        ob.m15ObRearmRequired = false
        ob.m15ConfirmationEpoch = 0L
        ob.m15ConfirmationClose = 0.0
        ob.pinkRevisitConfirmationEpoch = 0L
    }

    // Extreme OB: the extreme candle at the sweep. Regular OB: the last
    // opposing candle before displacement. Pink may only be identified
    // from one of those two H1 OB types.
    private fun normalizedObKind(ob: OrderBlockState): String = when (ob.obKind) {
        "EXTREME", "REGULAR" -> ob.obKind
        "" -> when (ob.setupMode) {
            "CONTINUATION" -> "REGULAR"
            "REVERSAL" -> "EXTREME"
            else -> ""
        }
        else -> ""
    }

    private fun pinkIdentifiedByExtremeOrRegular(ob: OrderBlockState): Boolean =
        normalizedObKind(ob).isNotBlank() && hasValidM15OrderBlock(ob)

    private fun hasValidM15OrderBlock(ob: OrderBlockState): Boolean {
        val h1End = h1TouchCandleEndEpoch(ob)
        return normalizedObKind(ob).isNotBlank() &&
            ob.touched && ob.fvgMitigatedEpoch > 0L && ob.h1ValidCloseEpoch > 0L &&
            h1End > 0L && !ob.h1ObRearmRequired &&
            ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow &&
            ob.entryObEpoch >= h1End &&
            ob.entryObIdentifiedEpoch >= ob.entryObEpoch + 900L &&
            ob.entryObIdentifiedEpoch >= h1End
    }

    private fun clearExecution1Block(ob: OrderBlockState) {
        ob.execution1BlockReason = ""
        ob.execution1BlockEpoch = 0L
        ob.execution1BlockClose = 0.0
        ob.execution1BlockPinkIdentifiedEpoch = 0L
    }

    private fun touchOffsetPercent(symbol: String, contractType: String = "ONETOUCH"): Double = when (symbol) {
        "R_10", "1HZ10V" -> if (contractType == "EXPIRYMISS") 0.0010 else 0.0025
        "1HZ15V" -> if (contractType == "EXPIRYMISS") 0.0014 else 0.0035
        "R_25", "1HZ25V" -> if (contractType == "EXPIRYMISS") 0.0022 else 0.0055
        "1HZ30V" -> if (contractType == "EXPIRYMISS") 0.0026 else 0.0066
        "R_50", "1HZ50V" -> if (contractType == "EXPIRYMISS") 0.0044 else 0.0110
        "R_75", "1HZ75V" -> if (contractType == "EXPIRYMISS") 0.0068 else 0.0170
        "1HZ90V" -> if (contractType == "EXPIRYMISS") 0.0080 else 0.0200
        else -> if (contractType == "EXPIRYMISS") 0.0090 else 0.0220
    }

    private fun execution1BuildingStartEpoch(ob: OrderBlockState): Long =
        if (ob.touched && ob.fvgMitigatedEpoch > 0L) {
            maxOf(ob.touchedEpoch, ob.fvgMitigatedEpoch)
        } else 0L

    private fun execution1BuildingStale(ob: OrderBlockState, nowSec: Long): Boolean {
        if (ob.firstExecutionEpoch > 0L) return false
        if (ob.pinkRevisitConfirmationEpoch > 0L &&
            ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
        ) return false
        val startEpoch = execution1BuildingStartEpoch(ob)
        if (startEpoch <= 0L) return false
        val deadlineEpoch = startEpoch + 3L * 3600L
        return if (ob.m15ConfirmationEpoch > 0L) {
            ob.m15ConfirmationEpoch > deadlineEpoch
        } else {
            nowSec > deadlineEpoch
        }
    }

    // Execution 1 filters only. Execution 2 is not checked here.
    // 1) First 15M CHoCH within 3H after 1H OB mitigation / FVG balance.
    // 2) CHoCH close at least 25% of pink height beyond pink.
    // 3) Previous day high/low must not sit between entry and Touch barrier.
    // 4) Late entrance: chase distance beyond pink must not exceed 50%
    //    of the Touch offset. The farther of confirmation close and
    //    actual entry quote is measured, so a spike after confirmation
    //    cannot turn a valid confirmation into a late entrance.
    private fun execution1FilterBlockReason(
        symbol: String,
        ob: OrderBlockState,
        pinkLow: Double,
        pinkHigh: Double,
        confirmationEpoch: Long,
        confirmationClose: Double,
        entryPrice: Double,
        ignoreStale: Boolean = false
    ): String {
        fun fmt(value: Double): String = String.format(Locale.US, "%.4f", value)
        val reasons = mutableListOf<String>()
        val startEpoch = execution1BuildingStartEpoch(ob)
        if (!ignoreStale && startEpoch > 0L &&
            confirmationEpoch > startEpoch + 3L * 3600L
        ) {
            val ageHours = (confirmationEpoch - startEpoch).toDouble() / 3600.0
            reasons.add(
                "FILTER 1 BUILDING STALE · CHoCH " +
                    String.format(Locale.US, "%.1f", ageHours) +
                    "H AFTER MITIGATION/BALANCE · LIMIT 3H"
            )
        }
        val pinkHeight = pinkHigh - pinkLow
        if (pinkHeight > 0.0 && confirmationClose > 0.0) {
            val displacement = if (ob.direction == "RISE") {
                confirmationClose - pinkHigh
            } else {
                pinkLow - confirmationClose
            }
            val required = pinkHeight * 0.25
            if (displacement + 0.000000001 < required) {
                reasons.add(
                    "FILTER 2 WEAK PINK CLOSE · DISPLACEMENT ${fmt(displacement)} " +
                        "< REQUIRED ${fmt(required)} (25% PINK HEIGHT)"
                )
            }
        }
        if (pinkHeight > 0.0 && confirmationClose > 0.0 && entryPrice > 0.0) {
            val touchOffset = (entryPrice * touchOffsetPercent(symbol))
                .coerceAtLeast(0.0001)
            val chaseDistance = if (ob.direction == "RISE") {
                maxOf(confirmationClose, entryPrice) - pinkHigh
            } else {
                pinkLow - minOf(confirmationClose, entryPrice)
            }
            val maxChase = touchOffset * 0.50
            if (chaseDistance > maxChase + 0.000000001) {
                reasons.add(
                    "FILTER 4 LATE ENTRANCE · CHASE ${fmt(chaseDistance)} " +
                        "> MAX ${fmt(maxChase)} (50% TOUCH OFFSET)"
                )
            }
        }
        val levels = dailyLevels[symbol]
        if (levels != null && entryPrice > 0.0) {
            val offset = (entryPrice * touchOffsetPercent(symbol)).coerceAtLeast(0.0001)
            if (ob.direction == "RISE") {
                val barrier = entryPrice + offset
                val prevHigh = levels.first
                if (prevHigh > entryPrice && prevHigh < barrier) {
                    reasons.add(
                        "FILTER 3 NO BARRIER ROOM · PREVIOUS DAY HIGH ${fmt(prevHigh)} " +
                            "BETWEEN ENTRY ${fmt(entryPrice)} AND TOUCH BARRIER ${fmt(barrier)}"
                    )
                }
            } else {
                val barrier = entryPrice - offset
                val prevLow = levels.second
                if (prevLow > 0.0 && prevLow < entryPrice && prevLow > barrier) {
                    reasons.add(
                        "FILTER 3 NO BARRIER ROOM · PREVIOUS DAY LOW ${fmt(prevLow)} " +
                            "BETWEEN ENTRY ${fmt(entryPrice)} AND TOUCH BARRIER ${fmt(barrier)}"
                    )
                }
            }
        }
        return reasons.joinToString(" · ")
    }

    private fun execution1LiveBlockReason(symbol: String, ob: OrderBlockState, nowSec: Long): String {
        if (ob.firstExecutionEpoch > 0L) return ""
        if (normalizedObKind(ob).isBlank()) return ""
        if (ob.m15ConfirmationEpoch > 0L) {
            val entryPrice = latestPrices[symbol]?.takeIf { it > 0.0 }
                ?: ob.m15ConfirmationClose
            return execution1FilterBlockReason(
                symbol, ob, ob.entryObLow, ob.entryObHigh,
                ob.m15ConfirmationEpoch, ob.m15ConfirmationClose, entryPrice,
                ignoreStale = ob.pinkRevisitConfirmationEpoch > 0L &&
                    ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
            )
        }
        if (ob.execution1BlockReason.isNotBlank()) return ob.execution1BlockReason
        // Once pink has formed, do not pre-block it for old building age.
        // Revisit is counted from pink identification: deep entry into
        // pink followed by a close beyond pink is the execution trigger.
        if (ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow) return ""
        val startEpoch = execution1BuildingStartEpoch(ob)
        if (startEpoch > 0L && nowSec > startEpoch + 3L * 3600L) {
            val ageHours = (nowSec - startEpoch).toDouble() / 3600.0
            return "FILTER 1 BUILDING STALE · NO CHoCH WITHIN 3H AFTER " +
                "MITIGATION/BALANCE · " +
                String.format(Locale.US, "%.1f", ageHours) + "H PASSED"
        }
        return ""
    }

    private fun m15ExecutionDeadlineEpoch(ob: OrderBlockState): Long {
        val chochDeadline = ob.entryObIdentifiedEpoch + m15ObWindowSec
        return if (ob.m15ConfirmationEpoch > 0L) {
            minOf(chochDeadline, ob.m15ConfirmationEpoch + m15ExecutionGraceSec)
        } else {
            chochDeadline
        }
    }

    private fun m15ExecutionMissed(ob: OrderBlockState, nowSec: Long): Boolean =
        ob.firstExecutionEpoch <= 0L && hasValidM15OrderBlock(ob) &&
            ob.m15ConfirmationEpoch > 0L &&
            nowSec > m15ExecutionDeadlineEpoch(ob)

    private fun firstExpiryEpoch(ob: OrderBlockState): Long = when {
        ob.firstExpiryEpoch > 0L -> ob.firstExpiryEpoch
        ob.firstExecutionEpoch > 0L -> ob.firstExecutionEpoch + executionDurationSec
        else -> 0L
    }

    private fun syncExecutionState(ob: OrderBlockState): Boolean {
        if (ob.firstExecutionEpoch <= 0L && ob.firstOriginalId.isBlank()) return false
        var changed = false
        val original = positions.values.firstOrNull {
            it.role == "ORIGINAL" && ob.firstOriginalId.isNotBlank() &&
                it.originalId == ob.firstOriginalId
        }
        if (original != null) {
            if (ob.firstExecutionEpoch <= 0L && original.executionEpoch > 0L) {
                ob.firstExecutionEpoch = original.executionEpoch
                changed = true
            }
            if (ob.firstEntryPrice <= 0.0 && original.entryLastCandleClosePrice > 0.0) {
                ob.firstEntryPrice = original.entryLastCandleClosePrice
                changed = true
            }
            if (original.stake > 0.0 && ob.firstStake != original.stake) {
                ob.firstStake = original.stake
                changed = true
            }
            if (original.durationSeconds > 0L &&
                ob.firstDurationSeconds != original.durationSeconds
            ) {
                ob.firstDurationSeconds = original.durationSeconds
                changed = true
            }
            if (original.expiryEpoch > 0L && ob.firstExpiryEpoch != original.expiryEpoch) {
                ob.firstExpiryEpoch = original.expiryEpoch
                changed = true
            }
        }
        if (ob.secondExecutionEpoch > 0L && ob.firstOriginalId.isNotBlank()) {
            val touchLeg = positions.values.firstOrNull {
                it.role == "RETEST_TOUCH" && it.originalId == ob.firstOriginalId
            }
            val riseFallLeg = positions.values.firstOrNull {
                it.role == "RETEST_RISEFALL" && it.originalId == ob.firstOriginalId
            }
            if (touchLeg != null && touchLeg.stake > 0.0 &&
                ob.secondTouchStake != touchLeg.stake
            ) {
                ob.secondTouchStake = touchLeg.stake
                changed = true
            }
            if (riseFallLeg != null && riseFallLeg.stake > 0.0 &&
                ob.secondRiseFallStake != riseFallLeg.stake
            ) {
                ob.secondRiseFallStake = riseFallLeg.stake
                changed = true
            }
            val legDuration = listOfNotNull(touchLeg, riseFallLeg)
                .firstOrNull { it.durationSeconds > 0L }?.durationSeconds ?: 0L
            if (legDuration > 0L && ob.secondDurationSeconds != legDuration) {
                ob.secondDurationSeconds = legDuration
                changed = true
            }
            val legExpiry = listOfNotNull(touchLeg, riseFallLeg)
                .map { it.expiryEpoch }.filter { it > 0L }.minOrNull() ?: 0L
            if (legExpiry > 0L && ob.secondExpiryEpoch != legExpiry) {
                ob.secondExpiryEpoch = legExpiry
                changed = true
            }
        }
        return changed
    }

    private fun retestWindowEndEpoch(ob: OrderBlockState): Long =
        if (ob.firstExecutionEpoch > 0L) firstExpiryEpoch(ob) else 0L

    private fun retestExecutionDeadlineEpoch(ob: OrderBlockState): Long =
        if (ob.retestConfirmationEpoch > 0L) {
            minOf(retestWindowEndEpoch(ob), ob.retestConfirmationEpoch + m15ExecutionGraceSec)
        } else 0L

    private fun retestExecutionReady(ob: OrderBlockState, nowSec: Long): Boolean {
        if (ob.firstExecutionEpoch <= 0L) return false
        if (ob.secondExecutionEpoch > 0L) {
            val execution2Legs = positions.values.filter {
                it.originalId == ob.firstOriginalId && it.role.startsWith("RETEST")
            }
            val hasLiveLeg = execution2Legs.any {
                it.status != "CLOSED" && !it.status.startsWith("ERROR")
            }
            val bothLegsGotContracts = listOf("RETEST_TOUCH", "RETEST_RISEFALL").all { role ->
                execution2Legs.any { it.role == role && it.contractId > 0L }
            }
            if (hasLiveLeg || bothLegsGotContracts) return false
        }
        if (!hasValidM15OrderBlock(ob) || ob.retestSweepEpoch <= 0L ||
            ob.retestConfirmationEpoch <= 0L
        ) return false
        val closeBeyondPink = if (ob.direction == "RISE") {
            ob.retestConfirmationClose > ob.entryObHigh
        } else {
            ob.retestConfirmationClose > 0.0 && ob.retestConfirmationClose < ob.entryObLow
        }
        return closeBeyondPink &&
            ob.retestConfirmationEpoch < retestWindowEndEpoch(ob) &&
            nowSec >= ob.retestConfirmationEpoch &&
            nowSec < retestWindowEndEpoch(ob) &&
            nowSec <= retestExecutionDeadlineEpoch(ob)
    }

    private fun lastClosedTradeEpoch(symbol: String, direction: String): Long {
        return positions.values
            .filter { it.symbol == symbol && it.direction == direction && it.status == "CLOSED" }
            .maxOfOrNull { maxOf(it.closedAt, it.executionEpoch) } ?: 0L
    }

    private fun m15ExecutionReady(ob: OrderBlockState, nowSec: Long): Boolean {
        val windowEnd = ob.entryObIdentifiedEpoch + m15ObWindowSec
        val closeBeyond = if (ob.direction == "RISE") {
            ob.m15ConfirmationClose > ob.entryObHigh
        } else {
            ob.m15ConfirmationClose > 0.0 && ob.m15ConfirmationClose < ob.entryObLow
        }
        val buildingStartEpoch = execution1BuildingStartEpoch(ob)
        val pinkRevisit = ob.pinkRevisitConfirmationEpoch > 0L &&
            ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
        val freshChoch = pinkRevisit || (buildingStartEpoch > 0L &&
            ob.m15ConfirmationEpoch <= buildingStartEpoch + 3L * 3600L)
        val pinkHeight = ob.entryObHigh - ob.entryObLow
        val displacement = if (ob.direction == "RISE") {
            ob.m15ConfirmationClose - ob.entryObHigh
        } else {
            ob.entryObLow - ob.m15ConfirmationClose
        }
        val displacementOk = pinkHeight > 0.0 &&
            displacement + 0.000000001 >= pinkHeight * 0.25
        return ob.firstExecutionEpoch <= 0L &&
            isValidH1OrderBlock(ob, nowSec) && hasValidM15OrderBlock(ob) &&
            ob.m15ObTouched && ob.m15ConfirmationEpoch > ob.entryObIdentifiedEpoch &&
            closeBeyond && freshChoch && displacementOk &&
            ob.m15ObTouchEpoch >= ob.entryObEpoch + 900L &&
            ob.m15ConfirmationEpoch == ob.m15ObTouchEpoch + 900L &&
            ob.m15ConfirmationEpoch <= windowEnd &&
            nowSec in ob.m15ConfirmationEpoch..m15ExecutionDeadlineEpoch(ob)
    }

    private fun orderBlockStageRank(ob: OrderBlockState, nowSec: Long): Int = when {
        ob.secondExecutionEpoch > 0L -> 9
        retestExecutionReady(ob, nowSec) -> 9
        ob.retestConfirmationEpoch > 0L -> 8
        ob.retestSweepEpoch > 0L -> 7
        ob.firstExecutionEpoch > 0L -> 6
        m15ExecutionReady(ob, nowSec) -> 6
        ob.m15ConfirmationEpoch > 0L -> 5
        hasValidM15OrderBlock(ob) -> 5
        ob.touched -> 4
        else -> 3
    }

    private fun orderBlockStageText(symbol: String, ob: OrderBlockState, nowSec: Long): String {
        val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
        val riseFallWord = if (ob.direction == "RISE") "RISE" else "FALL"
        val execution1BlockReason = execution1LiveBlockReason(symbol, ob, nowSec)
        return when {
            ob.secondExecutionEpoch > 0L ->
                "9. EXECUTION 2: $dirWord EXECUTED · TOUCH + $riseFallWord"
            retestExecutionReady(ob, nowSec) ->
                "9. EXECUTION 2: WAITING · SECOND 15M CHoCH CONFIRMED · READY"
            ob.retestConfirmationEpoch > 0L ->
                "8. SECOND 15M CHoCH: CONFIRMED"
            ob.firstExecutionEpoch > 0L && ob.retestSweepEpoch > 0L ->
                "8. SECOND 15M CHoCH: NOT CONFIRMED"
            ob.firstExecutionEpoch > 0L ->
                "7. RETEST TO STOP LOSSES: WAITING"
            m15ExecutionReady(ob, nowSec) && execution1BlockReason.isBlank() ->
                "6. EXECUTION 1: WAITING · FIRST 15M CHoCH CONFIRMED · READY"
            m15ExecutionMissed(ob, nowSec) ->
                "5. FIRST 15M CHoCH: CONFIRMED · EXECUTION 1 MISSED · RELEASED"
            execution1BlockReason.isNotBlank() ->
                "6. EXECUTION 1: BLOCKED · $execution1BlockReason"
            hasValidM15OrderBlock(ob) ->
                "5. FIRST 15M CHoCH: NOT CONFIRMED"
            normalizedObKind(ob).isNotBlank() && ob.touched &&
                ob.fvgMitigatedEpoch > 0L && ob.h1ValidCloseEpoch > 0L ->
                "5. FIRST 15M CHoCH: WAITING PINK TO FORM"
            ob.touched && ob.fvgMitigatedEpoch > 0L ->
                "5. FIRST 15M CHoCH: WAITING H1 VALID CLOSE"
            ob.touched ->
                "5. FIRST 15M CHoCH: WAITING FVG BALANCE"
            else ->
                "4. 1H ORDER BLOCK MITIGATION: WAITING"
        }
    }

    private fun primaryOrderBlock(
        symbol: String,
        list: List<OrderBlockState>,
        direction: String?,
        nowSec: Long
    ): OrderBlockState? {
        // Latest OB governs. An older OB does not keep priority because
        // it is nearer price or further advanced. Only two protections
        // remain: a setup that already executed stays primary through
        // Execution 2, and a building that missed the 3H first-CHoCH
        // window does not block a fresh building. OBs without proven
        // FVG + displacement are eliminated here as well.
        val closedH1 = candlesByIndex[symbol].orEmpty()
            .filter { it.epoch + 3600L <= nowSec }
        val validAll = list.filter {
            isValidH1OrderBlock(it, nowSec) &&
                (direction == null || it.direction == direction) &&
                hasFvgDisplacementProof(it, closedH1)
        }
        val freshValid = validAll.filter { !execution1BuildingStale(it, nowSec) }
        val valid = if (freshValid.isNotEmpty()) freshValid else validAll
        val latestFirst = compareBy<OrderBlockState> { it.identifiedEpoch }
            .thenBy { it.originEpoch }
            .thenBy { it.h1ChochEpoch }
        valid.filter { it.firstExecutionEpoch > 0L }
            .maxWithOrNull(latestFirst)?.let { return it }
        return valid.maxWithOrNull(latestFirst)
    }

    private fun resetSetupAfterTrade(symbol: String, ob: OrderBlockState): Boolean {
        // After the first execution the setup must stay alive for the retest.
        if (ob.firstExecutionEpoch > 0L) return false
        val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
        if (lastExit <= 0L || !ob.touched || ob.touchedEpoch > lastExit) return false
        ob.touched = false
        ob.touchedEpoch = 0L
        ob.touchedCandleHigh = 0.0
        ob.touchedCandleLow = 0.0
        ob.entryObLow = 0.0
        ob.entryObHigh = 0.0
        ob.entryObEpoch = 0L
        ob.entryObIdentifiedEpoch = 0L
        ob.m15ObTouched = false
        ob.m15ObTouchEpoch = 0L
        ob.m15ObTouchPrice = 0.0
        ob.m15ObRearmRequired = false
        ob.h1ObRearmRequired = false
        ob.m15ConfirmationEpoch = 0L
        ob.m15ConfirmationClose = 0.0
        ob.pinkRevisitConfirmationEpoch = 0L
        clearExecution1Block(ob)
        ob.m15ExpiredIdentifiedEpoch = 0L
        ob.fvgMitigatedEpoch = 0L
        ob.h1ValidCloseEpoch = 0L
        ob.h1ValidClosePrice = 0.0
        touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
        return true
    }

    private fun identifyM15OrderBlock(
        symbol: String,
        ob: OrderBlockState,
        candles: List<DerivApiClient.Candle>,
        nowSec: Long
    ): Boolean {
        val h1End = h1TouchCandleEndEpoch(ob)
        if (ob.firstExecutionEpoch > 0L) return false
        if (normalizedObKind(ob).isBlank()) {
            val hadPink = ob.entryObLow > 0.0 || ob.entryObHigh > 0.0 ||
                ob.entryObEpoch > 0L || ob.entryObIdentifiedEpoch > 0L ||
                ob.m15ConfirmationEpoch > 0L
            if (hadPink) clearM15OrderBlock(ob)
            return hadPink
        }
        if (!ob.touched || ob.fvgMitigatedEpoch <= 0L || h1End <= 0L ||
            ob.h1ObRearmRequired || nowSec < h1End
        ) return false
        val closed = candles.sortedBy { it.epoch }.filter { it.epoch + 900L <= nowSec }
        if (closed.isEmpty()) return false

        // Corrected sequence:
        // 1) After the H1 touch candle expires, identify the 15M OB from
        //    the latest opposing 15M candle overlapping the 1H OB. It is
        //    identified when that candle completes.
        // 2) Wait for 15M CHoCH. Execution is confirmed when a later 15M
        //    candle completes closing above the bullish 15M OB, or below
        //    the bearish 15M OB, and beyond the intervening structure.
        //    Execution must then occur within the 15-minute grace period;
        //    an older confirmation is missed and released.
        // 2b) Pink revisit is counted from pink identification. If price
        //    goes deep inside pink after identification and then a
        //    completed 15M candle closes beyond pink, that is already
        //    the revisit + CHoCH execution trigger. Do not demand a
        //    second revisit because the old building is stale. Only a
        //    CHoCH close beyond pink without that deep entry can be
        //    stale-blocked and then wait for a later pink revisit.
        //    Filters 2, 3 and 4 still apply.
        // 3) Pink realignment: if a completed 15M candle closes more than
        //    one pink width away from pink before confirmation, that far
        //    pink must not confirm. Pink moves closer to price, to the
        //    newer opposing 15M candle nearer price, and then waits for a
        //    completed 15M close beyond the new pink.
        var candidate: DerivApiClient.Candle? = null
        var candidateIdentifiedEpoch = 0L
        var structureExtreme = 0.0
        var confirmation: DerivApiClient.Candle? = null
        var blockedReason = ""
        var blockedEpoch = 0L
        var blockedClose = 0.0
        var blockedPinkIdentifiedEpoch = 0L
        var pinkRevisitConfirmationEpoch = 0L
        var revisitCandidate: DerivApiClient.Candle? = null
        var revisitAfterEpoch = 0L
        var pinkRevisited = false
        var pinkEnteredDeepAfterIdentification = false
        var locallyExpiredIdentifiedEpoch = ob.m15ExpiredIdentifiedEpoch

        for (candle in closed) {
            if (candle.epoch < h1End) continue
            val candleEnd = candle.epoch + 900L

            val currentCandidate = candidate
            if (currentCandidate != null &&
                candleEnd > candidateIdentifiedEpoch + m15ObWindowSec
            ) {
                locallyExpiredIdentifiedEpoch = maxOf(
                    locallyExpiredIdentifiedEpoch,
                    candidateIdentifiedEpoch
                )
                candidate = null
                candidateIdentifiedEpoch = 0L
                structureExtreme = 0.0
                revisitCandidate = null
                revisitAfterEpoch = 0L
                pinkRevisited = false
                pinkEnteredDeepAfterIdentification = false
            }

            val opposing = if (ob.direction == "RISE") {
                candle.close < candle.open
            } else {
                candle.close > candle.open
            }

            val activeCandidate = candidate
            val pinkWidth = if (activeCandidate != null) {
                activeCandidate.high - activeCandidate.low
            } else 0.0
            val priceMovedAwayFromPink = activeCandidate != null &&
                candle.epoch > activeCandidate.epoch && pinkWidth > 0.0 &&
                if (ob.direction == "RISE") {
                    candle.close > activeCandidate.high + pinkWidth
                } else {
                    candle.close < activeCandidate.low - pinkWidth
                }

            if (priceMovedAwayFromPink && activeCandidate != null) {
                pinkEnteredDeepAfterIdentification = false
                if (revisitCandidate === activeCandidate) {
                    revisitCandidate = null
                    revisitAfterEpoch = 0L
                    pinkRevisited = false
                }
                // Price has moved away from pink. Do not confirm the far
                // pink. Move pink closer: only a newer opposing candle
                // whose zone is nearer price can replace it.
                val closerToPrice = if (ob.direction == "RISE") {
                    candle.low > activeCandidate.low && candle.high > activeCandidate.high
                } else {
                    candle.high < activeCandidate.high && candle.low < activeCandidate.low
                }
                if (opposing && closerToPrice &&
                    candleEnd >= h1End &&
                    candleEnd > locallyExpiredIdentifiedEpoch
                ) {
                    candidate = candle
                    candidateIdentifiedEpoch = candleEnd
                    structureExtreme = if (ob.direction == "RISE") candle.high else candle.low
                } else {
                    structureExtreme = if (ob.direction == "RISE") {
                        maxOf(structureExtreme, candle.high)
                    } else {
                        minOf(structureExtreme, candle.low)
                    }
                }
                continue
            }

            if (activeCandidate != null && candle.epoch > activeCandidate.epoch) {
                val pinkMidpoint = (activeCandidate.low + activeCandidate.high) / 2.0
                if (if (ob.direction == "RISE") {
                        candle.low <= pinkMidpoint
                    } else {
                        candle.high >= pinkMidpoint
                    }
                ) {
                    pinkEnteredDeepAfterIdentification = true
                }
                if (revisitCandidate === activeCandidate &&
                    candleEnd > revisitAfterEpoch &&
                    candleTouchesZone(candle, activeCandidate.low, activeCandidate.high)
                ) {
                    pinkRevisited = true
                }
                val closeBeyondPink = if (ob.direction == "RISE") {
                    candle.close > activeCandidate.high
                } else {
                    candle.close < activeCandidate.low
                }
                val pinkRevisitConfirmed = closeBeyondPink &&
                    (pinkEnteredDeepAfterIdentification ||
                        (revisitCandidate === activeCandidate &&
                            candleEnd > revisitAfterEpoch && pinkRevisited))
                val chochConfirmed = closeBeyondPink && if (ob.direction == "RISE") {
                    candle.close > structureExtreme
                } else {
                    candle.close < structureExtreme
                }
                if (pinkRevisitConfirmed || chochConfirmed) {
                    val confirmationEpoch = candleEnd
                    val executionDeadline = minOf(
                        candidateIdentifiedEpoch + m15ObWindowSec,
                        confirmationEpoch + m15ExecutionGraceSec
                    )
                    if (nowSec <= executionDeadline) {
                        val blockReason = execution1FilterBlockReason(
                            symbol, ob, activeCandidate.low, activeCandidate.high,
                            confirmationEpoch, candle.close, candle.close,
                            ignoreStale = pinkRevisitConfirmed
                        )
                        if (blockReason.isBlank()) {
                            confirmation = candle
                            pinkRevisitConfirmationEpoch =
                                if (pinkRevisitConfirmed) confirmationEpoch else 0L
                            blockedReason = ""
                            blockedEpoch = 0L
                            blockedClose = 0.0
                            blockedPinkIdentifiedEpoch = 0L
                            break
                        }
                        blockedReason = blockReason
                        blockedEpoch = confirmationEpoch
                        blockedClose = candle.close
                        blockedPinkIdentifiedEpoch = candidateIdentifiedEpoch
                        // Stale CHoCH without deep entry into pink after
                        // identification: keep this pink and wait for a
                        // later revisit and close beyond it. If deep
                        // entry already happened, stale is ignored above
                        // and this branch is not reached for Filter 1.
                        // Weak close / barrier
                        // room may still pass on a later completed 15M
                        // close, so keep scanning for those. Late
                        // entrance releases that pink: do not chase it,
                        // wait for pullback to form a new pink or for a
                        // new latest OB.
                        if (blockReason.contains("FILTER 1")) {
                            revisitCandidate = activeCandidate
                            revisitAfterEpoch = confirmationEpoch
                            pinkRevisited = false
                        }
                        if (blockReason.contains("FILTER 4")) {
                            locallyExpiredIdentifiedEpoch = maxOf(
                                locallyExpiredIdentifiedEpoch,
                                candidateIdentifiedEpoch
                            )
                            candidate = null
                            candidateIdentifiedEpoch = 0L
                            structureExtreme = 0.0
                            revisitCandidate = null
                            revisitAfterEpoch = 0L
                            pinkRevisited = false
                            pinkEnteredDeepAfterIdentification = false
                        }
                    } else {
                        // Missed execution: expire this 15M OB and keep
                        // scanning so a later 15M OB can replace it instead
                        // of leaving a stale Stage 6 setup qualified.
                        locallyExpiredIdentifiedEpoch = maxOf(
                            locallyExpiredIdentifiedEpoch,
                            candidateIdentifiedEpoch
                        )
                        candidate = null
                        candidateIdentifiedEpoch = 0L
                        structureExtreme = 0.0
                        revisitCandidate = null
                        revisitAfterEpoch = 0L
                        pinkRevisited = false
                        pinkEnteredDeepAfterIdentification = false
                    }
                }
            }

            if (opposing && revisitCandidate == null &&
                (candleTouchesZone(candle, ob.low, ob.high) ||
                    candleTouchesZone(candle, ob.fvgLow, ob.fvgHigh)) &&
                candleEnd >= h1End &&
                candleEnd > locallyExpiredIdentifiedEpoch
            ) {
                candidate = candle
                candidateIdentifiedEpoch = candleEnd
                structureExtreme = if (ob.direction == "RISE") candle.high else candle.low
                pinkEnteredDeepAfterIdentification = false
            } else if (candidate != null) {
                structureExtreme = if (ob.direction == "RISE") {
                    maxOf(structureExtreme, candle.high)
                } else {
                    minOf(structureExtreme, candle.low)
                }
            }
        }

        if (blockedReason.isNotBlank() && !blockedReason.contains("FILTER 1") &&
            candidate != null && candidateIdentifiedEpoch != blockedPinkIdentifiedEpoch
        ) {
            blockedReason = ""
            blockedEpoch = 0L
            blockedClose = 0.0
            blockedPinkIdentifiedEpoch = 0L
        }

        val chosen = candidate
        if (chosen == null || confirmation == null &&
            nowSec > candidateIdentifiedEpoch + m15ObWindowSec
        ) {
            val hadM15State = ob.entryObLow > 0.0 || ob.entryObHigh > 0.0 ||
                ob.entryObEpoch > 0L || ob.entryObIdentifiedEpoch > 0L ||
                ob.m15ConfirmationEpoch > 0L
            val blockChanged = ob.execution1BlockReason != blockedReason ||
                ob.execution1BlockEpoch != blockedEpoch ||
                ob.execution1BlockClose != blockedClose ||
                ob.execution1BlockPinkIdentifiedEpoch != blockedPinkIdentifiedEpoch
            if (!hadM15State && !blockChanged &&
                ob.m15ExpiredIdentifiedEpoch == locallyExpiredIdentifiedEpoch
            ) return false
            clearM15OrderBlock(ob)
            ob.execution1BlockReason = blockedReason
            ob.execution1BlockEpoch = blockedEpoch
            ob.execution1BlockClose = blockedClose
            ob.execution1BlockPinkIdentifiedEpoch = blockedPinkIdentifiedEpoch
            ob.m15ExpiredIdentifiedEpoch = maxOf(
                ob.m15ExpiredIdentifiedEpoch,
                locallyExpiredIdentifiedEpoch
            )
            return true
        }

        val confirmationEpoch = confirmation?.let { it.epoch + 900L } ?: 0L
        val changed = ob.entryObLow != chosen.low ||
            ob.entryObHigh != chosen.high ||
            ob.entryObEpoch != chosen.epoch ||
            ob.entryObIdentifiedEpoch != candidateIdentifiedEpoch ||
            ob.m15ObTouched != (confirmation != null) ||
            ob.m15ObTouchEpoch != (confirmation?.epoch ?: 0L) ||
            ob.m15ObTouchPrice != (confirmation?.close ?: 0.0) ||
            ob.m15ConfirmationEpoch != confirmationEpoch ||
            ob.m15ConfirmationClose != (confirmation?.close ?: 0.0) ||
            ob.pinkRevisitConfirmationEpoch != pinkRevisitConfirmationEpoch ||
            ob.execution1BlockReason != blockedReason ||
            ob.execution1BlockEpoch != blockedEpoch ||
            ob.execution1BlockClose != blockedClose ||
            ob.execution1BlockPinkIdentifiedEpoch != blockedPinkIdentifiedEpoch
        if (!changed) return false

        ob.entryObLow = chosen.low
        ob.entryObHigh = chosen.high
        ob.entryObEpoch = chosen.epoch
        ob.entryObIdentifiedEpoch = candidateIdentifiedEpoch
        // These legacy field names now store the 15M CHoCH candle, not a
        // retouch candle: touched=true means CHoCH has completed.
        ob.m15ObTouched = confirmation != null
        ob.m15ObTouchEpoch = confirmation?.epoch ?: 0L
        ob.m15ObTouchPrice = confirmation?.close ?: 0.0
        ob.m15ObRearmRequired = false
        ob.m15ConfirmationEpoch = confirmationEpoch
        ob.m15ConfirmationClose = confirmation?.close ?: 0.0
        ob.pinkRevisitConfirmationEpoch = pinkRevisitConfirmationEpoch
        ob.execution1BlockReason = blockedReason
        ob.execution1BlockEpoch = blockedEpoch
        ob.execution1BlockClose = blockedClose
        ob.execution1BlockPinkIdentifiedEpoch = blockedPinkIdentifiedEpoch
        return true
    }

    private fun refreshOrderBlockWindows(
        symbol: String,
        ob: OrderBlockState,
        candles: List<DerivApiClient.Candle>,
        quote: Double,
        nowSec: Long
    ): Boolean {
        var changed = false

        // 15M OB window: CHoCH must confirm within 3 hours after the 15M
        // OB was identified, and execution must follow within 15 minutes
        // after confirmation. A missed confirmation is cleared and the
        // expired 15M OB is remembered so it is not selected again.
        if (m15ExecutionMissed(ob, nowSec)) {
            val confirmationEpoch = ob.m15ConfirmationEpoch
            val executionDeadline = m15ExecutionDeadlineEpoch(ob)
            val direction = ob.direction
            val identifiedEpoch = ob.entryObIdentifiedEpoch
            val alreadyExecuted = positions.values.any {
                it.symbol == symbol && it.direction == direction && it.role == "ORIGINAL" &&
                    it.entryChochCloseEpoch == ob.m15ObTouchEpoch &&
                    it.executionEpoch >= confirmationEpoch
            } || consumedEngineSignals.any {
                it.startsWith("$symbol|$direction|${ob.h1SweepEpoch}|${ob.identifiedEpoch}|") &&
                    it.endsWith("|$confirmationEpoch")
                            }
            val wasPrimary = primaryOrderBlock(
                symbol,
                activeOrderBlocksByIndex[symbol].orEmpty(),
                direction,
                nowSec
            ) === ob
            clearM15OrderBlock(ob, rememberExpired = true)
            changed = true
         if (wasPrimary && !alreadyExecuted) {
                reportMissedExecution(
                    symbol,
                    direction,
                    identifiedEpoch,
                    confirmationEpoch,
                    executionDeadline,
                    nowSec
                )
            }
        } else if (hasValidM15OrderBlock(ob) &&
            nowSec > ob.entryObIdentifiedEpoch + m15ObWindowSec
        ) {
            clearM15OrderBlock(ob, rememberExpired = true)
            changed = true
        }

        // FVG balance, 1H OB mitigation and H1 valid close are proved
        // steps. They are not cleared because pink did not form within
        // 8 hours, and a later retouch does not send the setup back to
        // waiting FVG full balance after price already balanced it.
        return changed
    }

    private fun updateObStatus(symbol: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        val primary = primaryOrderBlock(
            symbol,
            activeOrderBlocksByIndex[symbol].orEmpty()
                .filter { setupMatchesCurrentStructure(symbol, it) },
            null,
            nowSec
        )
        val currentPair = currentStructurePair(symbol)
        val currentH4 = currentPair?.first ?: ""
        val currentH1 = currentPair?.second ?: ""
        obStatus[symbol] = when {
            primary != null -> orderBlockStageText(symbol, primary, nowSec)
            (currentH4 == "BULLISH" || currentH4 == "BEARISH") && currentH4 == currentH1 ->
                "1. MARKET STRUCTURE: AGREE $currentH4 · WAITING FVG"
            currentPair != null ->
                "1. MARKET STRUCTURE: WAITING · H4 ${currentH4.ifBlank { "--" }} + H1 ${currentH1.ifBlank { "--" }} · NO AGREEMENT"
            activeLiquiditySweepsByIndex[symbol].orEmpty().isNotEmpty() ->
                "1. MARKET STRUCTURE: WAITING · MONITORING H1 LIQUIDITY SWEEP"
            else -> "1. MARKET STRUCTURE: WAITING"
        }
    }

    private fun checkIntraHourOrderBlockTouch(symbol: String, quote: Double, epoch: Long) {
        synchronized(engineLock) { checkIntraHourOrderBlockTouchLocked(symbol, quote, epoch) }
    }

    private fun checkIntraHourOrderBlockTouchLocked(symbol: String, quote: Double, epoch: Long) {
        if (!quote.isFinite() || quote <= 0.0) return
        val list = activeOrderBlocksByIndex[symbol] ?: return
        if (list.isEmpty()) return
        val nowSec = if (epoch > 0L) epoch else System.currentTimeMillis() / 1000L
        var stateChanged = false

        val iterator = list.iterator()
        while (iterator.hasNext()) {
            val ob = iterator.next()
            if (!isValidH1OrderBlock(ob, nowSec)) {
                iterator.remove()
                activeLiquiditySweepsByIndex[symbol]?.removeAll {
                    it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                }
                stateChanged = true
                continue
            }
            if (resetSetupAfterTrade(symbol, ob)) stateChanged = true
            if (nowSec < obMitigationStartEpoch(ob)) continue

            if (!ob.touched && quote in ob.low..ob.high) {
                ob.touched = true
                ob.touchedEpoch = nowSec
                ob.touchedCandleHigh = quote
                ob.touchedCandleLow = quote
                touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = nowSec
                stateChanged = true
            }
            if (ob.fvgMitigatedEpoch <= 0L && quoteBalancesFvg(ob, quote)) {
                ob.fvgMitigatedEpoch = nowSec
                stateChanged = true
            }

            if (ob.touched && ob.fvgMitigatedEpoch > 0L) {
                val m15 = m15CandlesByIndex[symbol].orEmpty()
                if (refreshOrderBlockWindows(symbol, ob, m15, quote, nowSec)) stateChanged = true
                if (m15.isNotEmpty() && identifyM15OrderBlock(symbol, ob, m15, nowSec)) {
                    stateChanged = true
                }
                if (refreshOrderBlockWindows(symbol, ob, m15, quote, nowSec)) stateChanged = true
            }
        }

        if (stateChanged) {
            syncPrimaryOrderBlock(symbol)
            updateObStatus(symbol)
            saveOrderBlockState(symbol)
        }
    }

    private fun syncPrimaryOrderBlock(symbol: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        // An unmitigated OB does not expire and may appear, and it
        // must not prohibit another building on the other side.
        // Both pipelines keep their own latest building.
        val active = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, nowSec) }
            .sortedBy { it.identifiedEpoch }
            .toMutableList()
        activeOrderBlocksByIndex[symbol] = active

        val sweeps = activeLiquiditySweepsByIndex[symbol].orEmpty().toMutableList()
        active.forEach { ob ->
            val existing = sweeps.firstOrNull {
                it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
            }
            if (existing == null) {
                sweeps.add(
                    LiquiditySweepState(
                        direction = ob.direction,
                        level = ob.h1SweepPrice,
                        sweepEpoch = ob.h1SweepEpoch,
                        chochPrice = ob.h1ChochPrice,
                        chochEpoch = ob.h1ChochEpoch,
                        status = orderBlockStageText(symbol, ob, nowSec),
                        mode = ob.setupMode
                    )
                )
            } else {
                existing.chochPrice = ob.h1ChochPrice
                existing.chochEpoch = ob.h1ChochEpoch
                existing.status = orderBlockStageText(symbol, ob, nowSec)
                existing.mode = ob.setupMode
            }
        }
        val linkedSweepKeys = active.map { "${it.direction}|${it.h1SweepEpoch}" }.toSet()
        val retainedSweeps = sweeps
            .filter { sweep ->
                "${sweep.direction}|${sweep.sweepEpoch}" in linkedSweepKeys ||
                    (nowSec - sweep.sweepEpoch in 0L..activeSetupWindowSec)
            }
            .distinctBy { "${it.direction}|${it.sweepEpoch}" }
            .sortedByDescending { it.sweepEpoch }
            .toMutableList()
        activeLiquiditySweepsByIndex[symbol] = retainedSweeps

        val bullOb = primaryOrderBlock(symbol, active, "RISE", nowSec)
        val bearOb = primaryOrderBlock(symbol, active, "FALL", nowSec)
        if (bullOb != null) bullishOrderBlocks[symbol] = bullOb else bullishOrderBlocks.remove(symbol)
        if (bearOb != null) bearishOrderBlocks[symbol] = bearOb else bearishOrderBlocks.remove(symbol)

        val bullSweep = retainedSweeps.firstOrNull { it.direction == "RISE" }
        val bearSweep = retainedSweeps.firstOrNull { it.direction == "FALL" }
        if (bullSweep != null) {
            bullishSweepLevel[symbol] = bullSweep.level
            bullishSweepTime[symbol] = bullSweep.sweepEpoch
            if (bullSweep.chochEpoch > 0L) {
                bullishChochLevel[symbol] = bullSweep.chochPrice
                bullishChochTime[symbol] = bullSweep.chochEpoch
                bullishStructure[symbol] =
                    bullOb?.takeIf { it.h1SweepEpoch == bullSweep.sweepEpoch }
                        ?.marketStructure
                        ?: "BULLISH REVERSAL (24H LOW SWEEP → BULLISH H1 CHoCH)"
            } else {
                bullishChochLevel.remove(symbol)
                bullishChochTime.remove(symbol)
                bullishStructure[symbol] = "BULLISH 24H SWEEP"
            }
        } else {
            bullishSweepLevel.remove(symbol)
            bullishSweepTime.remove(symbol)
            bullishChochLevel.remove(symbol)
            bullishChochTime.remove(symbol)
            bullishStructure.remove(symbol)
        }
        if (bearSweep != null) {
            bearishSweepLevel[symbol] = bearSweep.level
            bearishSweepTime[symbol] = bearSweep.sweepEpoch
            if (bearSweep.chochEpoch > 0L) {
                bearishChochLevel[symbol] = bearSweep.chochPrice
                bearishChochTime[symbol] = bearSweep.chochEpoch
                bearishStructure[symbol] =
                    bearOb?.takeIf { it.h1SweepEpoch == bearSweep.sweepEpoch }
                        ?.marketStructure
                        ?: "BEARISH REVERSAL (24H HIGH SWEEP → BEARISH H1 CHoCH)"
            } else {
                bearishChochLevel.remove(symbol)
                bearishChochTime.remove(symbol)
                bearishStructure[symbol] = "BEARISH 24H SWEEP"
            }
        } else {
            bearishSweepLevel.remove(symbol)
            bearishSweepTime.remove(symbol)
            bearishChochLevel.remove(symbol)
            bearishChochTime.remove(symbol)
            bearishStructure.remove(symbol)
        }

        val primary = primaryOrderBlock(symbol, active, null, nowSec)
        if (primary == null) {
            orderBlocks.remove(symbol)
        } else {
            orderBlocks[symbol] = primary
            h1SweepLevel[symbol] = primary.h1SweepPrice
            h1SweepTime[symbol] = primary.h1SweepEpoch
            h1ChochLevel[symbol] = primary.h1ChochPrice
            h1ChochTime[symbol] = primary.h1ChochEpoch
            h1BosLevel[symbol] = primary.h1ChochPrice
            h1BosTime[symbol] = primary.h1ChochEpoch
            h1MarketStructure[symbol] = primary.marketStructure
            h1StructureEpoch[symbol] = primary.h1ChochEpoch
        }
    }

    private fun structuralSwings(candles: List<DerivApiClient.Candle>, radius: Int = 2): Pair<List<Pair<Int, Double>>, List<Pair<Int, Double>>> {
        val highs = ArrayList<Pair<Int, Double>>()
        val lows = ArrayList<Pair<Int, Double>>()
        if (candles.size < (radius * 2 + 1)) return highs to lows
        for (i in radius until candles.size - radius) {
            val h = candles[i].high
            val l = candles[i].low
            var isHigh = true
            var isLow = true
            for (k in 1..radius) {
                if (h <= candles[i - k].high || h < candles[i + k].high) isHigh = false
                if (l >= candles[i - k].low || l > candles[i + k].low) isLow = false
            }
            if (isHigh) highs.add(i to h)
            if (isLow) lows.add(i to l)
        }
        return highs to lows
    }

    private fun confirmedSwings(candles: List<DerivApiClient.Candle>): Pair<List<Pair<Int, Double>>, List<Pair<Int, Double>>> {
        val highs = ArrayList<Pair<Int, Double>>()
        val lows = ArrayList<Pair<Int, Double>>()
        if (candles.size < 3) return highs to lows
        for (i in 1 until candles.lastIndex) {
            if (candles[i].high >= candles[i - 1].high && candles[i].high > candles[i + 1].high) {
                highs.add(i to candles[i].high)
            }
            if (candles[i].low <= candles[i - 1].low && candles[i].low < candles[i + 1].low) {
                lows.add(i to candles[i].low)
            }
        }
        return highs to lows
    }
        private val serviceBootEpochSec = System.currentTimeMillis() / 1000L

        private fun notificationItems(): JSONArray =
        try {
            JSONArray(
                getSharedPreferences("vi_notifications", MODE_PRIVATE)
                    .getString("items", "[]") ?: "[]"
            )
        } catch (_: Exception) {
            JSONArray()
        }

        private fun existingConnectedNotificationShown(accountId: String, mode: String): Boolean {
        val arr = notificationItems()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("title") == "Deriv account connected" &&
                item.optString("message") == "$accountId ($mode) is connected."
            ) return true
        }
        return false
        }

        private fun existingInvalidationNotificationShown(stageLabel: String): Boolean {
        val arr = notificationItems()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optString("title").contains("SETUP INVALIDATED") &&
                item.optString("message").startsWith("[$stageLabel]")
            ) return true
        }
        return false
        }

        private fun invalidatedNotificationKeys(): JSONArray =
        try {
            JSONArray(obPrefs.getString("invalidated_notification_keys", "[]") ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }

        private fun wasInvalidationNotified(key: String): Boolean {
        val arr = invalidatedNotificationKeys()
        for (i in 0 until arr.length()) {
            if (arr.optString(i) == key) return true
        }
        return false
        }

        private fun rememberInvalidationNotification(key: String) {
        val old = invalidatedNotificationKeys()
        val next = JSONArray().put(key)
        for (i in 0 until minOf(old.length(), 299)) {
            val value = old.optString(i)
            if (value.isNotBlank() && value != key) next.put(value)
        }
        obPrefs.edit()
            .putString("invalidated_notification_keys", next.toString())
            .commit()
        }

        private fun indexLabel(symbol: String): String = when (symbol) {
            "R_10" -> "VIX 10"
            "R_25" -> "VIX 25"
            "R_50" -> "VIX 50"
            "R_75" -> "VIX 75"
            "R_100" -> "VIX 100"
            "1HZ10V" -> "VIX 10 (1s)"
            "1HZ15V" -> "VIX 15 (1s)"
            "1HZ25V" -> "VIX 25 (1s)"
            "1HZ30V" -> "VIX 30 (1s)"
            "1HZ50V" -> "VIX 50 (1s)"
            "1HZ75V" -> "VIX 75 (1s)"
            "1HZ90V" -> "VIX 90 (1s)"
            "1HZ100V" -> "VIX 100 (1s)"
            else -> symbol
        }

        private fun reportMissedExecution(
            symbol: String,
            direction: String,
            identifiedEpoch: Long,
            confirmationEpoch: Long,
            executionDeadline: Long,
            nowSec: Long
        ) {
            // Release historical missed setups silently. Notify only when
            // the grace period has just expired, so restarting the app does
            // not produce a batch of old missed-setup notifications.
            if (nowSec - executionDeadline > 120L) return
            val notifyKey = "MISSED|$symbol|$direction|$identifiedEpoch|$confirmationEpoch"
            if (wasInvalidationNotified(notifyKey)) return
            rememberInvalidationNotification(notifyKey)
            val dirWord = if (direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(epoch: Long): String = fmt.format(Date(epoch * 1000L))
            postSystemNotification(
                page = "Home",
                title = "⚠️ ${indexLabel(symbol)} · EXECUTION MISSED",
                body = "[$dirWord 15M CHoCH confirmed ${ts(confirmationEpoch)}] " +
                    "15-minute execution grace expired ${ts(executionDeadline)}; " +
                    "setup released and scanning for a fresher setup.",
                notifId = (System.currentTimeMillis() % 90000L).toInt() + 9200,
                vibrate = false
            )
        }

        private fun reportInvalidation(symbol: String, stageLabel: String, reason: String) {
        val notifyKey = "$symbol|$stageLabel"
        if (wasInvalidationNotified(notifyKey) ||
            existingInvalidationNotificationShown(stageLabel)
        ) {
            rememberInvalidationNotification(notifyKey)
            obStatus[symbol] = "INVALIDATED · $reason"
            return
        }
        if ((System.currentTimeMillis() / 1000L) - serviceBootEpochSec < 20L) {
            obStatus[symbol] = "INVALIDATED · $reason"
            return
        }
        rememberInvalidationNotification(notifyKey)
        val indexLabel = this.indexLabel(symbol)
        val title = "⚠️ $indexLabel · SETUP INVALIDATED"
        val body = "[$stageLabel] $reason"
        obStatus[symbol] = "INVALIDATED · $reason"

        postSystemNotification(
            page = "Home",
            title = title,
            body = body,
            notifId = (System.currentTimeMillis() % 90000L).toInt() + 9000,
            vibrate = false
        )
    }         

    private fun structureDirection(candles: List<DerivApiClient.Candle>): String {
        val (swingHighs, swingLows) = structuralSwings(candles, radius = 2)
        if (swingHighs.size < 2 || swingLows.size < 2) return ""
        // Direction persists. Higher high + higher low establishes
        // BULLISH, lower high + lower low establishes BEARISH, and
        // mixed swings keep the last established direction instead of
        // erasing it back to RANGE. RANGE is only before any direction
        // has been established.
        var direction = "RANGE"
        var prevHigh: Double? = null
        var lastHigh: Double? = null
        var prevLow: Double? = null
        var lastLow: Double? = null
        val highByIndex = swingHighs.toMap()
        val lowByIndex = swingLows.toMap()
        val swingIndexes = (highByIndex.keys + lowByIndex.keys).sorted()
        for (index in swingIndexes) {
            highByIndex[index]?.let { high ->
                prevHigh = lastHigh
                lastHigh = high
            }
            lowByIndex[index]?.let { low ->
                prevLow = lastLow
                lastLow = low
            }
            val ph = prevHigh
            val lh = lastHigh
            val pl = prevLow
            val ll = lastLow
            if (ph != null && lh != null && pl != null && ll != null) {
                direction = when {
                    lh > ph && ll > pl -> "BULLISH"
                    lh < ph && ll < pl -> "BEARISH"
                    else -> direction
                }
            }
        }
        return direction
    }

    private fun aggregateH4(h1: List<DerivApiClient.Candle>): List<DerivApiClient.Candle> {
        return h1.sortedBy { it.epoch }
            .groupBy { it.epoch / 14400L }
            .values
            .filter { it.size == 4 }
            .map { bucket ->
                DerivApiClient.Candle(
                    epoch = bucket.first().epoch,
                    open = bucket.first().open,
                    high = bucket.maxOf { it.high },
                    low = bucket.minOf { it.low },
                    close = bucket.last().close
                )
            }
            .sortedBy { it.epoch }
    }

    // Current step-1 structure. Computed from the latest closed H1
    // candles only, never from the time an old OB was identified.
    private fun refreshCurrentStructure(
        symbol: String,
        closedH1: List<DerivApiClient.Candle>
    ): Pair<String, String> {
        val h1 = structureDirection(closedH1)
        val h4 = structureDirection(aggregateH4(closedH1))
        currentH4Structure[symbol] = h4
        currentH1Structure[symbol] = h1
        return h4 to h1
    }

    private fun currentStructurePair(symbol: String): Pair<String, String>? {
        val knownH4 = currentH4Structure[symbol]
        val knownH1 = currentH1Structure[symbol]
        if (knownH4 != null && knownH1 != null) return knownH4 to knownH1
        val nowSec = System.currentTimeMillis() / 1000L
        val closed = candlesByIndex[symbol].orEmpty()
            .sortedBy { it.epoch }
            .filter { it.epoch + 3600L <= nowSec }
        if (closed.size < 30) return null
        return refreshCurrentStructure(symbol, closed)
    }

    private fun directionMatchesCurrentStructure(symbol: String, direction: String): Boolean {
        val pair = currentStructurePair(symbol) ?: return true
        val expected = if (direction == "RISE") "BULLISH" else "BEARISH"
        return pair.first == expected && pair.second == expected
    }

    private fun setupMatchesCurrentStructure(symbol: String, ob: OrderBlockState): Boolean {
        // After Execution 1 the setup must stay alive for steps 7-9,
        // even if structure then flips, until Execution 1 expiry.
        if (ob.firstExecutionEpoch > 0L) {
            return System.currentTimeMillis() / 1000L <= firstExpiryEpoch(ob)
        }
        return directionMatchesCurrentStructure(symbol, ob.direction)
    }

    // FVG from the displacement that produced the OB. It must overlap or
    // touch the OB, be at least 10% of the OB width, and its middle candle
    // must match the OB origin/displacement candles. An overlapping FVG
    // from another day does not qualify.
    private fun findDisplacementFvg(
        direction: String,
        closed: List<DerivApiClient.Candle>,
        sweepIndex: Int,
        breakIndex: Int,
        obLow: Double,
        obHigh: Double,
        obOriginEpoch: Long
    ): Triple<Double, Double, Long>? {
        val minWidth = (obHigh - obLow) * 0.10
        var best: Triple<Double, Double, Long>? = null
        var bestDistance = Double.MAX_VALUE
        val originIndex = closed.indexOfFirst { it.epoch == obOriginEpoch }
        if (originIndex < 0) return null
        val start = maxOf((sweepIndex - 1).coerceAtLeast(1), originIndex - 1)
        val end = minOf(breakIndex, closed.lastIndex - 1, originIndex + 2)
        if (end < start) return null
        for (i in start..end) {
            val prev = closed[i - 1]
            val next = closed[i + 1]
            val zone = if (direction == "RISE") {
                if (next.low > prev.high) prev.high to next.low else null
            } else {
                if (next.high < prev.low) next.high to prev.low else null
            } ?: continue
            val fvgLow = zone.first
            val fvgHigh = zone.second
            if (fvgHigh - fvgLow < minWidth) continue
            if (fvgLow > obHigh || fvgHigh < obLow) continue
            val distance = when {
                fvgHigh < obLow -> obLow - fvgHigh
                fvgLow > obHigh -> fvgLow - obHigh
                else -> 0.0
            }
            if (distance <= bestDistance) {
                bestDistance = distance
                best = Triple(fvgLow, fvgHigh, closed[i].epoch)
            }
        }
        return best
    }

    // Step 2 + start of step 3 from closed H1 candles: OB mitigation,
    // FVG balancing, then the first H1 candle closing valid beyond both.
    private fun refreshMitigationAndValidClose(
        ob: OrderBlockState,
        h1Candles: List<DerivApiClient.Candle>,
        nowSec: Long
    ): Boolean {
        if (ob.firstExecutionEpoch > 0L) return false
        var changed = false
        val mitigationStart = obMitigationStartEpoch(ob)
        val allClosed = h1Candles.sortedBy { it.epoch }
            .filter { it.epoch + 3600L <= nowSec }
        val closed = allClosed.filter { it.epoch >= mitigationStart }

        fun containingH1(epoch: Long): DerivApiClient.Candle? =
            allClosed.firstOrNull { epoch in it.epoch until it.epoch + 3600L }

        // Live-quote and closed-15M balance/mitigation can happen inside
        // the current, still-forming H1 candle. That H1 is not in
        // allClosed yet, so proof == null there does not mean the
        // balance/mitigation is false. Clearing it delayed pink until
        // that H1 closed, while price continued without pink. Only
        // clear when a closed H1 proves it false, or it is too old
        // to still be inside the forming H1.
        val lastClosedH1End = allClosed.lastOrNull()?.let { it.epoch + 3600L } ?: 0L
        fun inFormingH1(epoch: Long): Boolean =
            epoch >= lastClosedH1End && epoch <= nowSec && nowSec - epoch < 3600L

        // Clear stored balance/mitigation that cannot be proved under the
        // exact rules. This repairs every index, including setups saved
        // when near-side FVG entry or pre-identification retrace counted.
        if (ob.touched) {
            val proof = containingH1(ob.touchedEpoch)
            if (ob.touchedEpoch < mitigationStart ||
                (proof == null && !inFormingH1(ob.touchedEpoch)) ||
                (proof != null && !candleTouchesZone(proof, ob.low, ob.high))
            ) {
                clearObMitigationEpisode(ob)
                changed = true
            }
        }
        if (ob.fvgMitigatedEpoch > 0L) {
            val proof = containingH1(ob.fvgMitigatedEpoch)
            if (ob.fvgMitigatedEpoch < mitigationStart ||
                (proof == null && !inFormingH1(ob.fvgMitigatedEpoch)) ||
                (proof != null && !candleBalancesFvg(ob, proof))
            ) {
                clearFvgBalanceEpisode(ob)
                changed = true
            }
        }
        if (ob.h1ValidCloseEpoch > 0L) {
            val proof = containingH1(ob.h1ValidCloseEpoch)
            val validClose = proof != null &&
                ob.touched && ob.fvgMitigatedEpoch > 0L &&
                ob.h1ValidCloseEpoch + 3600L > maxOf(ob.touchedEpoch, ob.fvgMitigatedEpoch) &&
                if (ob.direction == "RISE") {
                    proof.close > maxOf(ob.high, ob.fvgHigh)
                } else {
                    proof.close < minOf(ob.low, ob.fvgLow)
                }
            if (!validClose && (proof != null ||
                    ob.h1ValidCloseEpoch < mitigationStart ||
                    ob.h1ValidCloseEpoch > nowSec)
            ) {
                ob.h1ValidCloseEpoch = 0L
                ob.h1ValidClosePrice = 0.0
                clearExecution1Block(ob)
                clearM15OrderBlock(ob)
                changed = true
            }
        }

        if (!ob.touched) {
            val touch = closed.firstOrNull { candleTouchesZone(it, ob.low, ob.high) }
            if (touch != null) {
                ob.touched = true
                ob.touchedEpoch = touch.epoch
                ob.touchedCandleHigh = touch.high
                ob.touchedCandleLow = touch.low
                changed = true
            }
        }
        if (ob.fvgMitigatedEpoch <= 0L) {
            val balance = closed.firstOrNull { candleBalancesFvg(ob, it) }
            if (balance != null) {
                ob.fvgMitigatedEpoch = balance.epoch
                changed = true
            }
        }
        if (ob.touched && ob.fvgMitigatedEpoch > 0L && ob.h1ValidCloseEpoch <= 0L) {
            val mitigationEpoch = maxOf(ob.touchedEpoch, ob.fvgMitigatedEpoch)
            val valid = closed.firstOrNull { candle ->
                candle.epoch + 3600L > mitigationEpoch &&
                    if (ob.direction == "RISE") {
                        candle.close > maxOf(ob.high, ob.fvgHigh)
                    } else {
                        candle.close < minOf(ob.low, ob.fvgLow)
                    }
            }
            if (valid != null) {
                ob.h1ValidCloseEpoch = valid.epoch
                ob.h1ValidClosePrice = valid.close
                changed = true
            }
        }
        return changed
    }

    // Steps 5-6 detection from completed 15M candles. The entry area is
    // the pink zone: bullish retest must sweep below pink low, bearish
    // retest must sweep above pink high, then a completed 15M candle
    // must close back beyond pink (CHoCH) within 3 hours of execution 1.
    private fun detectRetest(
        ob: OrderBlockState,
        m15Candles: List<DerivApiClient.Candle>,
        nowSec: Long
    ): Boolean {
        if (ob.firstExecutionEpoch <= 0L || ob.secondExecutionEpoch > 0L) return false
        var changed = false
        val windowEnd = retestWindowEndEpoch(ob)
        val closed = m15Candles.sortedBy { it.epoch }.filter {
            it.epoch >= ob.m15ConfirmationEpoch &&
                it.epoch + 900L <= nowSec &&
                it.epoch + 900L <= windowEnd
        }
        var sweep: DerivApiClient.Candle? = null
        var structureExtreme = 0.0
        for (candle in closed) {
            val activeSweep = sweep
            if (activeSweep == null) {
                val swept = if (ob.direction == "RISE") {
                    candle.low < ob.entryObLow
                } else {
                    candle.high > ob.entryObHigh
                }
                if (swept) {
                    sweep = candle
                    structureExtreme = if (ob.direction == "RISE") candle.high else candle.low
                    if (ob.retestSweepEpoch != candle.epoch) {
                        ob.retestSweepEpoch = candle.epoch
                        ob.retestSweepPrice = if (ob.direction == "RISE") candle.low else candle.high
                        changed = true
                    }
                    // Same completed candle may sweep and close back beyond pink.
                    val sameCandleChoch = if (ob.direction == "RISE") {
                        candle.close > ob.entryObHigh
                    } else {
                        candle.close < ob.entryObLow
                    }
                    if (sameCandleChoch) {
                        if (ob.retestConfirmationEpoch != candle.epoch + 900L) {
                            ob.retestConfirmationEpoch = candle.epoch + 900L
                            ob.retestConfirmationClose = candle.close
                            changed = true
                        }
                        return changed
                    }
                }
            } else if (candle.epoch > activeSweep.epoch) {
                val choch = if (ob.direction == "RISE") {
                    candle.close > ob.entryObHigh && candle.close > structureExtreme
                } else {
                    candle.close < ob.entryObLow && candle.close < structureExtreme
                }
                if (choch) {
                    if (ob.retestConfirmationEpoch != candle.epoch + 900L) {
                        ob.retestConfirmationEpoch = candle.epoch + 900L
                        ob.retestConfirmationClose = candle.close
                        changed = true
                    }
                    return changed
                }
                structureExtreme = if (ob.direction == "RISE") {
                    maxOf(structureExtreme, candle.high)
                } else {
                    minOf(structureExtreme, candle.low)
                }
            }
        }
        return changed
    }

    private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) {
            val nowSec = System.currentTimeMillis() / 1000L
            val closed = candles.sortedBy { it.epoch }.filter { it.epoch + 3600L <= nowSec }
            if (closed.size < 30) return
            val (currentH4, currentH1) = refreshCurrentStructure(symbol, closed)

            activeOrderBlocksByIndex[symbol].orEmpty().forEach { existing ->
                syncExecutionState(existing)
                if (existing.secondExecutionEpoch > 0L && existing.consumed &&
                    nowSec <= firstExpiryEpoch(existing)
                ) {
                    existing.consumed = false
                }
            }
            val existingByKey = activeOrderBlocksByIndex[symbol].orEmpty()
                .associateBy { "${it.direction}|${it.h1SweepEpoch}" }
            val rebuiltObs = ArrayList<OrderBlockState>()
            val rebuiltSweeps = ArrayList<LiquiditySweepState>()
            val processedSweepKeys = HashSet<String>()
            val (swingHighs, swingLows) = structuralSwings(closed, radius = 2)

            fun buildOrderBlock(
                direction: String,
                sweepIndex: Int,
                breakIndex: Int,
                sweepLevel: Double,
                sweepEpoch: Long,
                breakLevel: Double,
                breakEpoch: Long,
                structureLabel: String
            ): OrderBlockState? {
                val searchStart = (sweepIndex - 2).coerceAtLeast(0)
                val searchEnd = (sweepIndex + 2).coerceAtMost((breakIndex - 1).coerceAtLeast(sweepIndex))
                var found: DerivApiClient.Candle? = null
                var foundKind = ""

                val extremeCandidates = (searchStart..searchEnd).sortedBy { idx ->
                    if (direction == "FALL") -closed[idx].high else closed[idx].low
                }
                for (idx in extremeCandidates) {
                    val candidate = closed[idx]
                    val closedThrough = closed.drop(breakIndex + 1).any { later ->
                        if (direction == "FALL") later.close > candidate.high else later.close < candidate.low
                    }
                    if (!closedThrough) {
                        found = candidate
                        foundKind = "EXTREME"
                        break
                    }
                }
                if (found == null) {
                    val fallbackFrom = (breakIndex - 1).coerceAtLeast(sweepIndex)
                    for (idx in fallbackFrom downTo searchStart) {
                        val candidate = closed[idx]
                        val opposing = if (direction == "FALL") {
                            candidate.close > candidate.open
                        } else {
                            candidate.close < candidate.open
                        }
                        if (!opposing) continue
                        val closedThrough = closed.drop(breakIndex + 1).any { later ->
                            if (direction == "FALL") later.close > candidate.high else later.close < candidate.low
                        }
                        if (!closedThrough) {
                            found = candidate
                            foundKind = "REGULAR"
                            break
                        }
                    }
                }
                val obCandle = found ?: return null
                // Building up is allowed on the other side before
                // current H4 + H1 agreement. An existing unmitigated
                // OB on one side must not prohibit this building.
                // Step 1 agreement is still required at Execution 1.
                val expectedStructure = if (direction == "RISE") "BULLISH" else "BEARISH"
                val h1Structure = expectedStructure
                val h4Structure = expectedStructure
                // Step 2 needs an FVG with the OB; no FVG, no setup in the list.
                val fvg = findDisplacementFvg(
                    direction, closed, sweepIndex, breakIndex,
                    obCandle.low, obCandle.high, obCandle.epoch
                ) ?: return null
                val existing = existingByKey["$direction|$sweepEpoch"]
                // If price already closed through this OB after its FVG
                // formed, the setup is finished. A later CHoCH cannot
                // bring it back as mitigation waiting.
                val formationEnd = maxOf(obCandle.epoch + 3600L, fvg.third + 2L * 3600L)
                val closedThroughAfterFormation =
                    (existing == null || existing.firstExecutionEpoch <= 0L) &&
                        closed.any { candle ->
                            candle.epoch >= formationEnd &&
                                if (direction == "RISE") {
                                    candle.close < obCandle.low
                                } else {
                                    candle.close > obCandle.high
                                }
                        }
                if (closedThroughAfterFormation) return null
                if (existing != null && !existing.consumed && !existing.invalidated) {
                    val fvgHarderToBalance = if (direction == "RISE") {
                        fvg.first < existing.fvgLow
                    } else {
                        fvg.second > existing.fvgHigh
                    }
                    existing.obKind = foundKind
                    existing.h4Structure = h4Structure
                    existing.h1Structure = h1Structure
                    existing.fvgLow = fvg.first
                    existing.fvgHigh = fvg.second
                    existing.fvgEpoch = fvg.third
                    // Rebuild must not erase a proved balance when the
                    // rebuilt FVG is the same or easier to balance.
                    // refreshMitigationAndValidClose re-proves it.
                    if (fvgHarderToBalance && existing.firstExecutionEpoch <= 0L) {
                        clearFvgBalanceEpisode(existing)
                    }
                    refreshMitigationAndValidClose(existing, closed, nowSec)
                    return existing
                }
                val created = OrderBlockState(
                    direction = direction,
                    low = obCandle.low,
                    high = obCandle.high,
                    identifiedEpoch = breakEpoch,
                    originEpoch = obCandle.epoch,
                    setupMode = "REVERSAL",
                    obKind = foundKind,
                    marketStructure = structureLabel,
                    h1SweepPrice = sweepLevel,
                    h1SweepEpoch = sweepEpoch,
                    h1ChochPrice = breakLevel,
                    h1ChochEpoch = breakEpoch,
                    h1BosPrice = breakLevel,
                    h1BosEpoch = breakEpoch
                )
                created.h4Structure = h4Structure
                created.h1Structure = h1Structure
                created.fvgLow = fvg.first
                created.fvgHigh = fvg.second
                created.fvgEpoch = fvg.third
                refreshMitigationAndValidClose(created, closed, nowSec)
                if (created.touched) {
                    touchedOrderBlockEpochs["$symbol|${created.identifiedEpoch}"] =
                        created.touchedEpoch
                }
                return created
            }

            for (i in 24 until closed.size) {
                val sweepCandle = closed[i]
                if (nowSec - sweepCandle.epoch > activeSetupWindowSec + 7L * 24L * 3600L) continue
                val prior24 = closed.subList(i - 24, i)
                val priorHigh = prior24.maxOf { it.high }
                val priorLow = prior24.minOf { it.low }

                val directions = ArrayList<String>()
                if (sweepCandle.high > priorHigh && closed[i - 1].high <= priorHigh) directions.add("FALL")
                if (sweepCandle.low < priorLow && closed[i - 1].low >= priorLow) directions.add("RISE")

                for (direction in directions) {
                    val sweepLevel = if (direction == "FALL") priorHigh else priorLow
                    val sweepEpoch = sweepCandle.epoch
                    val sweepKey = "$direction|$sweepEpoch"
                    if (!processedSweepKeys.add(sweepKey)) continue
                    if ((invalidatedSweepEpochs["$symbol|$direction"] ?: 0L) == sweepEpoch) continue
                    val existingForSweep = existingByKey[sweepKey]
                    val executedSetup = existingForSweep != null &&
                        existingForSweep.firstExecutionEpoch > 0L
                    if (sweepEpoch <= lastClosedTradeEpoch(symbol, direction) && !executedSetup) continue

                    val reclaimIndex = (i until closed.size).firstOrNull { idx ->
                        if (direction == "FALL") closed[idx].close < sweepLevel
                        else closed[idx].close > sweepLevel
                    } ?: continue
                    val extremePrice = if (direction == "FALL") {
                        (i..reclaimIndex).maxOf { closed[it].high }
                    } else {
                        (i..reclaimIndex).minOf { closed[it].low }
                    }

                    val targetSwing = if (direction == "FALL") {
                        swingLows.lastOrNull { it.first in 1 until i }
                    } else {
                        swingHighs.lastOrNull { it.first in 1 until i }
                    }
                    val breakIndex = if (targetSwing != null) {
                        (i + 1 until closed.size).firstOrNull { idx ->
                            if (direction == "FALL") closed[idx].close < targetSwing.second
                            else closed[idx].close > targetSwing.second
                        } ?: -1
                    } else -1

                    val failedBeforeChoch = if (breakIndex >= 0) {
                        (reclaimIndex + 1 until breakIndex).any { idx ->
                            if (direction == "FALL") closed[idx].close > extremePrice
                            else closed[idx].close < extremePrice
                        }
                    } else {
                        (reclaimIndex + 1 until closed.size).any { idx ->
                            if (direction == "FALL") closed[idx].close > extremePrice
                            else closed[idx].close < extremePrice
                        }
                    }
                    if (failedBeforeChoch) continue

                    if (breakIndex < 0) {
                        if (nowSec - sweepEpoch in 0L..activeSetupWindowSec) {
                            rebuiltSweeps.add(
                                LiquiditySweepState(
                                    direction = direction,
                                    level = sweepLevel,
                                    sweepEpoch = sweepEpoch,
                                    extremePrice = extremePrice,
                                    status = "WAITING H1 CHoCH"
                                )
                            )
                        }
                        continue
                    }

                    val breakLevel = targetSwing!!.second
                    val breakEpoch = closed[breakIndex].epoch
                    if (nowSec - breakEpoch !in 0L..activeSetupWindowSec) continue
                    val structureLabel = if (direction == "FALL") {
                        "BEARISH REVERSAL (24H HIGH SWEEP → BEARISH H1 CHoCH)"
                    } else {
                        "BULLISH REVERSAL (24H LOW SWEEP → BULLISH H1 CHoCH)"
                    }
                    val ob = buildOrderBlock(
                        direction = direction,
                        sweepIndex = i,
                        breakIndex = breakIndex,
                        sweepLevel = sweepLevel,
                        sweepEpoch = sweepEpoch,
                        breakLevel = breakLevel,
                        breakEpoch = breakEpoch,
                        structureLabel = structureLabel
                    )
                    if (ob == null) {
                        // CHoCH happened but every OB candidate has since been
                        // closed through, so this setup no longer exists.
                        continue
                    }
                    if (isValidH1OrderBlock(ob, nowSec) &&
                        rebuiltObs.none { it.direction == ob.direction && it.h1SweepEpoch == ob.h1SweepEpoch }
                    ) {
                        rebuiltObs.add(ob)
                    }
                    rebuiltSweeps.add(
                        LiquiditySweepState(
                            direction = direction,
                            level = sweepLevel,
                            sweepEpoch = sweepEpoch,
                            extremePrice = extremePrice,
                            chochPrice = breakLevel,
                            chochEpoch = breakEpoch,
                            status = orderBlockStageText(symbol, ob, nowSec)
                        )
                    )
                }
            }


            // Continuation building: step 1 already agrees (H4 + H1 same
            // direction), so no 24H sweep is required. The building is the
            // last opposing H1 candle before a displacement that leaves an
            // FVG and closes beyond the prior swing (BOS). It then follows
            // the same steps 2-9: FVG full balance, OB mitigation, H1
            // valid close, pink, first 15M CHoCH, Execution 1, retest,
            // second 15M CHoCH, Execution 2. Only the governing
            // continuation candidate is added here: the latest OB.
            // Other buildings are rebuilt from candles and take over by
            // the same latest-OB rule if this one invalidates.
            val continuationDirection = when {
                currentH4 == "BEARISH" && currentH1 == "BEARISH" -> "FALL"
                currentH4 == "BULLISH" && currentH1 == "BULLISH" -> "RISE"
                else -> null
            }
            if (continuationDirection != null) {
                val direction = continuationDirection
                val candidates = ArrayList<OrderBlockState>()
                for (i in 1 until closed.lastIndex) {
                    val prev = closed[i - 1]
                    val mid = closed[i]
                    val next = closed[i + 1]
                    val fvgLow: Double
                    val fvgHigh: Double
                    if (direction == "FALL") {
                        if (mid.close >= mid.open || next.high >= prev.low) continue
                        fvgLow = next.high
                        fvgHigh = prev.low
                    } else {
                        if (mid.close <= mid.open || next.low <= prev.high) continue
                        fvgLow = prev.high
                        fvgHigh = next.low
                    }
                    if (fvgHigh <= fvgLow) continue
                    val identifiedEpoch = next.epoch
                    if (nowSec - identifiedEpoch !in 0L..activeSetupWindowSec) continue
                    val targetSwing = (if (direction == "FALL") {
                        swingLows.lastOrNull { it.first < i }
                    } else {
                        swingHighs.lastOrNull { it.first < i }
                    }) ?: continue
                    val displacementBroke = if (direction == "FALL") {
                        mid.close < targetSwing.second || next.close < targetSwing.second
                    } else {
                        mid.close > targetSwing.second || next.close > targetSwing.second
                    }
                    if (!displacementBroke) continue
                    var obCandle: DerivApiClient.Candle? = null
                    for (idx in (i - 1) downTo maxOf(0, i - 2)) {
                        val candle = closed[idx]
                        val opposing = if (direction == "FALL") {
                            candle.close > candle.open
                        } else {
                            candle.close < candle.open
                        }
                        if (!opposing) continue
                        if (candle.low > fvgHigh || candle.high < fvgLow) continue
                        if (fvgHigh - fvgLow < (candle.high - candle.low) * 0.10) continue
                        obCandle = candle
                        break
                    }
                    val obOrigin = obCandle ?: continue
                    if ((invalidatedSweepEpochs["$symbol|$direction"] ?: 0L) ==
                        obOrigin.epoch
                    ) continue
                    val existing = existingByKey["$direction|${obOrigin.epoch}"]
                    if (existing != null &&
                        (existing.consumed || existing.invalidated ||
                            existing.setupMode != "CONTINUATION")
                    ) continue
                    val executedSetup = existing != null &&
                        existing.firstExecutionEpoch > 0L
                    if (obOrigin.epoch <= lastClosedTradeEpoch(symbol, direction) &&
                        !executedSetup
                    ) continue
                    val formationEnd = maxOf(
                        obOrigin.epoch + 3600L,
                        mid.epoch + 2L * 3600L,
                        identifiedEpoch + 3600L
                    )
                    val closedThroughAfterFormation = !executedSetup &&
                        closed.any { candle ->
                            candle.epoch >= formationEnd &&
                                if (direction == "FALL") {
                                    candle.close > obOrigin.high
                                } else {
                                    candle.close < obOrigin.low
                                }
                        }
                    if (closedThroughAfterFormation) continue
                    val candidate = if (existing != null) {
                        val fvgHarderToBalance = if (direction == "RISE") {
                            fvgLow < existing.fvgLow
                        } else {
                            fvgHigh > existing.fvgHigh
                        }
                        existing.obKind = "REGULAR"
                        existing.h4Structure = currentH4
                        existing.h1Structure = currentH1
                        existing.fvgLow = fvgLow
                        existing.fvgHigh = fvgHigh
                        existing.fvgEpoch = mid.epoch
                        if (fvgHarderToBalance && existing.firstExecutionEpoch <= 0L) {
                            clearFvgBalanceEpisode(existing)
                        }
                        existing
                    } else {
                        val dirWord = if (direction == "RISE") "BULLISH" else "BEARISH"
                        OrderBlockState(
                            direction = direction,
                            low = obOrigin.low,
                            high = obOrigin.high,
                            identifiedEpoch = identifiedEpoch,
                            originEpoch = obOrigin.epoch,
                            setupMode = "CONTINUATION",
                            obKind = "REGULAR",
                            marketStructure = "$dirWord CONTINUATION " +
                                "(H4+H1 AGREE → $dirWord H1 DISPLACEMENT FVG + OB)",
                            h1SweepPrice = if (direction == "FALL") {
                                obOrigin.high
                            } else {
                                obOrigin.low
                            },
                            h1SweepEpoch = obOrigin.epoch,
                            h1ChochPrice = targetSwing.second,
                            h1ChochEpoch = identifiedEpoch,
                            h1BosPrice = targetSwing.second,
                            h1BosEpoch = identifiedEpoch
                        ).also { created ->
                            created.h4Structure = currentH4
                            created.h1Structure = currentH1
                            created.fvgLow = fvgLow
                            created.fvgHigh = fvgHigh
                            created.fvgEpoch = mid.epoch
                        }
                    }
                    refreshMitigationAndValidClose(candidate, closed, nowSec)
                    if (isValidH1OrderBlock(candidate, nowSec)) {
                        candidates.add(candidate)
                    }
                }
                val uniqueCandidates = candidates
                    .filter { hasFvgDisplacementProof(it, closed) }
                    .distinctBy { "${it.direction}|${it.originEpoch}" }
                val latestContinuationFirst =
                    compareBy<OrderBlockState> { it.identifiedEpoch }
                        .thenBy { it.originEpoch }
                        .thenBy { it.h1ChochEpoch }
                val selectedContinuation = uniqueCandidates
                    .filter { it.firstExecutionEpoch > 0L }
                    .maxWithOrNull(latestContinuationFirst)
                    ?: uniqueCandidates.maxWithOrNull(latestContinuationFirst)
                if (selectedContinuation != null &&
                    rebuiltObs.none {
                        it.direction == selectedContinuation.direction &&
                            it.h1SweepEpoch == selectedContinuation.h1SweepEpoch
                    }
                ) {
                    rebuiltObs.add(selectedContinuation)
                    rebuiltSweeps.add(
                        LiquiditySweepState(
                            direction = selectedContinuation.direction,
                            level = selectedContinuation.h1SweepPrice,
                            sweepEpoch = selectedContinuation.h1SweepEpoch,
                            extremePrice = if (selectedContinuation.direction == "FALL") {
                                selectedContinuation.high
                            } else {
                                selectedContinuation.low
                            },
                            chochPrice = selectedContinuation.h1ChochPrice,
                            chochEpoch = selectedContinuation.h1ChochEpoch,
                            status = orderBlockStageText(symbol, selectedContinuation, nowSec),
                            mode = "CONTINUATION"
                        )
                    )
                }
            }

            // Preserve a still-valid restored OB if the current history page
            // does not rebuild it, provided it has not been closed through.
            existingByKey.values.forEach { existing ->
                if (!isValidH1OrderBlock(existing, nowSec)) return@forEach
                val executedSetup = existing.firstExecutionEpoch > 0L
                if (existing.h1SweepEpoch <= lastClosedTradeEpoch(symbol, existing.direction) &&
                    !executedSetup
                ) return@forEach
                if (rebuiltObs.any {
                        it.direction == existing.direction && it.h1SweepEpoch == existing.h1SweepEpoch
                    }
                ) return@forEach
                val closedThrough = !executedSetup && closed.any { candle ->
                    candle.epoch >= obMitigationStartEpoch(existing) &&
                        if (existing.direction == "RISE") candle.close < existing.low
                        else candle.close > existing.high
                }
                if (!closedThrough) {
                    rebuiltObs.add(existing)
                    rebuiltSweeps.add(
                        LiquiditySweepState(
                            direction = existing.direction,
                            level = existing.h1SweepPrice,
                            sweepEpoch = existing.h1SweepEpoch,
                            chochPrice = existing.h1ChochPrice,
                            chochEpoch = existing.h1ChochEpoch,
                            status = orderBlockStageText(symbol, existing, nowSec),
                            mode = existing.setupMode
                        )
                    )
                }
            }

            val rebuiltKeys = rebuiltObs.map { "${it.direction}|${it.h1SweepEpoch}" }.toSet()
            existingByKey.values.forEach { existing ->
                val key = "${existing.direction}|${existing.h1SweepEpoch}"
                if (key in rebuiltKeys || existing.consumed) return@forEach
                // Retest sweep may close through the OB; do not invalidate
                // an executed setup before Execution 1 expiry.
                if (existing.firstExecutionEpoch > 0L) return@forEach
                val dirWord = if (existing.direction == "RISE") "BULLISH" else "BEARISH"
                val closedThrough = closed.any { candle ->
                    candle.epoch >= obMitigationStartEpoch(existing) &&
                        if (existing.direction == "RISE") candle.close < existing.low
                        else candle.close > existing.high
                }
                when {
                    closedThrough -> {
                        existing.invalidated = true
                        invalidatedSweepEpochs["$symbol|${existing.direction}"] = existing.h1SweepEpoch
                        reportInvalidation(
                            symbol,
                            "$dirWord 1H OB ${existing.low}-${existing.high}",
                            "H1 candle closed through the order block"
                        )
                    }
                    nowSec - existing.identifiedEpoch > activeSetupWindowSec -> {
                        existing.invalidated = true
                        reportInvalidation(
                            symbol,
                            "$dirWord 1H OB ${existing.low}-${existing.high}",
                            "Order Block expired after 30 days without execution"
                        )
                    }
                }
            }

            activeOrderBlocksByIndex[symbol] = rebuiltObs
                .filter {
                    isValidH1OrderBlock(it, nowSec) &&
                        hasFvgDisplacementProof(it, closed)
                }
                .distinctBy { "${it.direction}|${it.h1SweepEpoch}|${it.identifiedEpoch}" }
                .sortedBy { it.identifiedEpoch }
                .toMutableList()
            activeLiquiditySweepsByIndex[symbol] = rebuiltSweeps
                .filter { sweep ->
                    (nowSec - sweep.sweepEpoch in 0L..activeSetupWindowSec) ||
                        rebuiltObs.any {
                            it.direction == sweep.direction &&
                                it.h1SweepEpoch == sweep.sweepEpoch &&
                                it.firstExecutionEpoch > 0L
                        }
                }
                .distinctBy { "${it.direction}|${it.sweepEpoch}" }
                .sortedByDescending { it.sweepEpoch }
                .toMutableList()
            syncPrimaryOrderBlock(symbol)
            updateObStatus(symbol)
            saveOrderBlockState(symbol)
        }
    }

    private fun evaluateOrderBlockTouchState(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) { evaluateOrderBlockTouchStateLocked(symbol, candles) }
    }

    private fun evaluateOrderBlockTouchStateLocked(symbol: String, candles: List<DerivApiClient.Candle>) {
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        if (candles.isEmpty()) return
        val nowSec = System.currentTimeMillis() / 1000L
        val closedM15 = candles.sortedBy { it.epoch }.filter { it.epoch + 900L <= nowSec }
        var anyStateChanged = false
        var anyExecutionReady = false

        val iterator = activeList.iterator()
        while (iterator.hasNext()) {
            val ob = iterator.next()
            if (syncExecutionState(ob)) anyStateChanged = true
            if (ob.secondExecutionEpoch > 0L && ob.consumed &&
                nowSec <= firstExpiryEpoch(ob)
            ) {
                ob.consumed = false
                anyStateChanged = true
            }
            if (!isValidH1OrderBlock(ob, nowSec)) {
                iterator.remove()
                activeLiquiditySweepsByIndex[symbol]?.removeAll {
                    it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                }
                anyStateChanged = true
                continue
            }

            // Legacy 15M CHoCH fields are not part of the required sequence.
            if (ob.chochEpoch != 0L || ob.chochPrice != 0.0 || ob.chochClosePrice != 0.0) {
                ob.chochEpoch = 0L
                ob.chochPrice = 0.0
                ob.chochClosePrice = 0.0
                anyStateChanged = true
            }
            if (resetSetupAfterTrade(symbol, ob)) anyStateChanged = true

            if ((ob.touched && ob.touchedEpoch in 1 until obMitigationStartEpoch(ob)) ||
                ob.fvgMitigatedEpoch in 1 until obMitigationStartEpoch(ob)
            ) {
                ob.touched = false
                ob.touchedEpoch = 0L
                ob.touchedCandleHigh = 0.0
                ob.touchedCandleLow = 0.0
                ob.entryObLow = 0.0
                ob.entryObHigh = 0.0
                ob.entryObEpoch = 0L
                ob.entryObIdentifiedEpoch = 0L
                ob.m15ObTouched = false
                ob.m15ObTouchEpoch = 0L
                ob.m15ObTouchPrice = 0.0
                ob.m15ObRearmRequired = false
                ob.h1ObRearmRequired = false
                ob.m15ConfirmationEpoch = 0L
                ob.m15ConfirmationClose = 0.0
                ob.pinkRevisitConfirmationEpoch = 0L
                clearExecution1Block(ob)
                ob.m15ExpiredIdentifiedEpoch = 0L
                ob.fvgMitigatedEpoch = 0L
                ob.h1ValidCloseEpoch = 0L
                ob.h1ValidClosePrice = 0.0
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                anyStateChanged = true
            }

            if (!ob.touched) {
                val lockedTouchEpoch = touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] ?: 0L
                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                if (lockedTouchEpoch >= obMitigationStartEpoch(ob) && lockedTouchEpoch > lastExit) {
                    ob.touched = true
                    ob.touchedEpoch = lockedTouchEpoch
                    anyStateChanged = true
                } else {
                    val firstTouch = closedM15.firstOrNull { candle ->
                        candle.epoch >= obMitigationStartEpoch(ob) &&
                            candle.epoch > lastExit &&
                            candleTouchesZone(candle, ob.low, ob.high)
                    }
                    if (firstTouch != null) {
                        ob.touched = true
                        ob.touchedEpoch = firstTouch.epoch
                        ob.touchedCandleHigh = firstTouch.high
                        ob.touchedCandleLow = firstTouch.low
                        touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = firstTouch.epoch
                        anyStateChanged = true
                    }
                }
            }

            if (ob.fvgMitigatedEpoch <= 0L && ob.firstExecutionEpoch <= 0L) {
                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                val fvgTouch = closedM15.firstOrNull { candle ->
                    candle.epoch >= obMitigationStartEpoch(ob) &&
                        candle.epoch > lastExit &&
                        candleBalancesFvg(ob, candle)
                }
                if (fvgTouch != null) {
                    ob.fvgMitigatedEpoch = fvgTouch.epoch
                    anyStateChanged = true
                }
            }
            val h1Candles = candlesByIndex[symbol].orEmpty()
            if (h1Candles.isNotEmpty() &&
                refreshMitigationAndValidClose(ob, h1Candles, nowSec)
            ) {
                if (ob.touched) {
                    touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = ob.touchedEpoch
                }
                anyStateChanged = true
            }

            if (ob.firstExecutionEpoch > 0L) {
                if (ob.secondExecutionEpoch <= 0L) {
                    if (detectRetest(ob, candles, nowSec)) anyStateChanged = true
                    if (retestExecutionReady(ob, nowSec)) {
                        anyExecutionReady = true
                    } else if (nowSec >= retestWindowEndEpoch(ob) ||
                        (ob.retestConfirmationEpoch > 0L &&
                            nowSec > retestExecutionDeadlineEpoch(ob))
                    ) {
                        // Retest window finished without Execution 2.
                        ob.consumed = true
                        iterator.remove()
                        activeLiquiditySweepsByIndex[symbol]?.removeAll {
                            it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                        }
                        anyStateChanged = true
                        continue
                    }
                } else if (nowSec > firstExpiryEpoch(ob)) {
                    ob.consumed = true
                    iterator.remove()
                    activeLiquiditySweepsByIndex[symbol]?.removeAll {
                        it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                    }
                    anyStateChanged = true
                    continue
                }
            } else if (ob.touched && ob.fvgMitigatedEpoch > 0L) {
                val quote = latestPrices[symbol] ?: 0.0
                if (refreshOrderBlockWindows(symbol, ob, candles, quote, nowSec)) {
                    anyStateChanged = true
                }
                if (identifyM15OrderBlock(symbol, ob, candles, nowSec)) anyStateChanged = true
                if (refreshOrderBlockWindows(symbol, ob, candles, quote, nowSec)) {
                    anyStateChanged = true
                }
                if (m15ExecutionReady(ob, nowSec)) anyExecutionReady = true
            }
        }

        if (anyStateChanged) {
            syncPrimaryOrderBlock(symbol)
            updateObStatus(symbol)
            saveOrderBlockState(symbol)
        } else {
            updateObStatus(symbol)
        }

        if (anyExecutionReady && accountConnected && autoTradingEnabled) {
            latestPrices[symbol]?.takeIf { it > 0.0 }?.let { evaluateOriginalEntries(symbol, it) }
        }
    }

    private fun evaluateOriginalEntries(symbol: String, quote: Double) {
        synchronized(engineLock) { evaluateOriginalEntriesLocked(symbol, quote) }
    }

    private fun evaluateOriginalEntriesLocked(symbol: String, quote: Double) {
        if (!autoTradingEnabled || !accountConnected || quote <= 0.0) return
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        val nowSec = System.currentTimeMillis() / 1000L
        activeList.forEach { syncExecutionState(it) }

        // Step 6 executes on the first completed 15M CHoCH.
        // Step 9 executes TOUCH + RISE/FALL after the retest sweep and
        // second completed 15M CHoCH, even while Execution 1 is running.
        val firstCandidates = listOfNotNull(
            primaryOrderBlock(symbol, activeList, "RISE", nowSec),
            primaryOrderBlock(symbol, activeList, "FALL", nowSec)
        ).filter {
            // Agreement side executes on first CHoCH. Other-side
            // building executes on pink revisit + close beyond pink,
            // while price is still around the pink zone.
            (setupMatchesCurrentStructure(symbol, it) ||
                (it.pinkRevisitConfirmationEpoch > 0L &&
                    it.pinkRevisitConfirmationEpoch == it.m15ConfirmationEpoch)) &&
                m15ExecutionReady(it, nowSec)
        }
        val retestCandidates = activeList.filter { retestExecutionReady(it, nowSec) }
        val readyCandidates = (retestCandidates + firstCandidates)
            .distinct()
            .sortedByDescending {
                maxOf(it.retestConfirmationEpoch, it.m15ConfirmationEpoch)
            }
        if (readyCandidates.isEmpty()) return

        for (ob in readyCandidates) {
            val isRetest = retestExecutionReady(ob, nowSec)
            if (!isRetest && resetSetupAfterTrade(symbol, ob)) {
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }
            if (!isRetest) {
                val blockReason = execution1FilterBlockReason(
                    symbol, ob, ob.entryObLow, ob.entryObHigh,
                    ob.m15ConfirmationEpoch, ob.m15ConfirmationClose, quote,
                    ignoreStale = ob.pinkRevisitConfirmationEpoch > 0L &&
                        ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
                )
                if (blockReason.isNotBlank()) {
                    if (ob.execution1BlockReason != blockReason ||
                        ob.execution1BlockEpoch != ob.m15ConfirmationEpoch ||
                        ob.execution1BlockClose != ob.m15ConfirmationClose ||
                        ob.execution1BlockPinkIdentifiedEpoch != ob.entryObIdentifiedEpoch
                    ) {
                        ob.execution1BlockReason = blockReason
                        ob.execution1BlockEpoch = ob.m15ConfirmationEpoch
                        ob.execution1BlockClose = ob.m15ConfirmationClose
                        ob.execution1BlockPinkIdentifiedEpoch = ob.entryObIdentifiedEpoch
                        syncPrimaryOrderBlock(symbol)
                        updateObStatus(symbol)
                        saveOrderBlockState(symbol)
                    }
                    continue
                }
                if (ob.execution1BlockReason.isNotBlank()) {
                    clearExecution1Block(ob)
                    syncPrimaryOrderBlock(symbol)
                    updateObStatus(symbol)
                    saveOrderBlockState(symbol)
                }
            }
            val baseSetupKey = "$symbol|${ob.direction}|${ob.h1SweepEpoch}|${ob.identifiedEpoch}|" +
                "${ob.touchedEpoch}|${ob.entryObIdentifiedEpoch}|${ob.m15ObTouchEpoch}|${ob.m15ConfirmationEpoch}"
            val touchSetupKey = if (isRetest) {
                "$baseSetupKey|RETEST_TOUCH|${ob.retestConfirmationEpoch}"
            } else {
                baseSetupKey
            }
            val riseFallSetupKey = if (isRetest) {
                "$baseSetupKey|RETEST_RISEFALL|${ob.retestConfirmationEpoch}"
            } else {
                ""
            }
            val needTouchLeg = !setupKeyAlreadyExecuted(touchSetupKey)
            val needRiseFallLeg = isRetest && !setupKeyAlreadyExecuted(riseFallSetupKey)

            if (!isRetest && !needTouchLeg) {
                if (ob.firstExecutionEpoch <= 0L) {
                    ob.firstExecutionEpoch = nowSec
                    ob.firstEntryPrice = quote
                    ob.firstDurationSeconds = executionDurationSec
                    ob.firstExpiryEpoch = nowSec + executionDurationSec
                }
                syncExecutionState(ob)
                syncPrimaryOrderBlock(symbol)
                updateObStatus(symbol)
                saveOrderBlockState(symbol)
                continue
            }
            if (isRetest && !needTouchLeg && !needRiseFallLeg) {
                if (ob.secondExecutionEpoch <= 0L) {
                    val legEpochs = positions.values
                        .filter {
                            it.originalId == ob.firstOriginalId &&
                                it.role.startsWith("RETEST")
                        }
                        .map { it.executionEpoch }
                        .filter { it > 0L }
                    ob.secondExecutionEpoch = legEpochs.minOrNull() ?: nowSec
                    ob.secondEntryPrice = quote
                }
                syncExecutionState(ob)
                syncPrimaryOrderBlock(symbol)
                updateObStatus(symbol)
                saveOrderBlockState(symbol)
                continue
            }

            val runningOnSymbol = positions.values.filter {
                it.symbol == symbol && it.status != "CLOSED" &&
                    !it.status.startsWith("ERROR")
            }
            if (!isRetest && runningOnSymbol.isNotEmpty()) return
            if (isRetest && runningOnSymbol.any {
                    !((it.role == "ORIGINAL" || it.role.startsWith("RETEST")) &&
                        it.originalId == ob.firstOriginalId)
                }
            ) return

            if (!canOpenNewTradeByPolicy()) {
                obStatus[symbol] = "TARGET REACHED (3% DAILY OR PLAN CAP) · TRADING PAUSED"
                return
            }

            val today = utcDayKey(nowSec)
            val stake = roundStake(dailyCapital * 0.03)
            val legsToOpen = (if (needTouchLeg) 1 else 0) +
                (if (needRiseFallLeg) 1 else 0)
            if (stake <= 0.0 || legsToOpen <= 0 ||
                availableBalance + 0.000001 < (stake * legsToOpen) + reservedStake()
            ) return

            val remainingDuration = if (isRetest) {
                firstExpiryEpoch(ob) - nowSec
            } else {
                executionDurationSec
            }
            if (remainingDuration <= 0L) continue

            val originalId = if (isRetest && ob.firstOriginalId.isNotBlank()) {
                ob.firstOriginalId
            } else {
                "SMC-M15-$today-$symbol-${UUID.randomUUID()}"
            }
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val riseFallWord = if (ob.direction == "RISE") "RISE" else "FALL"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(epoch: Long): String =
                if (epoch > 0L) fmt.format(Date(epoch * 1000L)) else "N/A"
            fun durationText(seconds: Long): String {
                val safe = seconds.coerceAtLeast(0L)
                val hours = safe / 3600L
                val minutes = (safe % 3600L) / 60L
                val secs = safe % 60L
                return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
            }

            val auditStage1 = if (!isRetest &&
                ob.pinkRevisitConfirmationEpoch > 0L &&
                ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
            ) {
                val pair = currentStructurePair(symbol)
                "1. MARKET STRUCTURE: H4 ${pair?.first ?: "--"} + H1 ${pair?.second ?: "--"} · " +
                    "$dirWord BUILDING AROUND PINK · PINK REVISIT CLOSE BEYOND"
            } else {
                "1. MARKET STRUCTURE: AGREE $dirWord · H4 ${ob.h4Structure} + H1 ${ob.h1Structure}"
            }
            val auditStage2 =
                "2. FAIR VALUE GAP: IDENTIFIED ${ob.fvgLow}-${ob.fvgHigh} (${ts(ob.fvgEpoch)})"
            val auditStage3 =
                "3. 1H ORDER BLOCK: $dirWord OB CANDLE ${ob.low}-${ob.high} " +
                    "(${ts(ob.originEpoch)}) · IDENTIFIED (${ts(ob.identifiedEpoch)})"
            val auditStage4 =
                "4. 1H ORDER BLOCK MITIGATION: $dirWord OB MITIGATED " +
                    "${ob.touchedCandleLow}-${ob.touchedCandleHigh} (${ts(ob.touchedEpoch)})"
            val auditStage5 = if (!isRetest &&
                ob.pinkRevisitConfirmationEpoch > 0L &&
                ob.pinkRevisitConfirmationEpoch == ob.m15ConfirmationEpoch
            ) {
                "5. FIRST 15M CHoCH: PINK REVISITED · CLOSE BEYOND PINK " +
                    "${ob.entryObLow}-${ob.entryObHigh} · CLOSE ${ob.m15ConfirmationClose} " +
                    "(${ts(ob.m15ConfirmationEpoch)})"
            } else {
                "5. FIRST 15M CHoCH: CONFIRMED · PINK 15M OB " +
                    "${ob.entryObLow}-${ob.entryObHigh} · CLOSE ${ob.m15ConfirmationClose} " +
                    "(${ts(ob.m15ConfirmationEpoch)})"
            }
            val auditStage6 = if (isRetest) {
                "6. EXECUTION 1: $dirWord EXECUTED (${ts(ob.firstExecutionEpoch)}) " +
                    "@ ${ob.firstEntryPrice} · TOUCH · STAKE ${ob.firstStake} · " +
                    "DURATION ${durationText(ob.firstDurationSeconds.takeIf { it > 0L } ?: executionDurationSec)} · " +
                    "EXPIRY ${ts(firstExpiryEpoch(ob))}"
            } else {
                "6. EXECUTION 1: $dirWord EXECUTED (${ts(nowSec)}) @ $quote · TOUCH · " +
                    "STAKE $stake · DURATION ${durationText(executionDurationSec)} · " +
                    "EXPIRY ${ts(nowSec + executionDurationSec)}"
            }
            val auditStage7 = if (isRetest) {
                "7. RETEST TO STOP LOSSES: RETESTED @ ${ob.retestSweepPrice} " +
                    "(${ts(ob.retestSweepEpoch)})"
            } else {
                "7. RETEST TO STOP LOSSES: WAITING"
            }
            val auditStage8 = if (isRetest) {
                "8. SECOND 15M CHoCH: CONFIRMED · CLOSE ${ob.retestConfirmationClose} " +
                    "(${ts(ob.retestConfirmationEpoch)})"
            } else {
                "8. SECOND 15M CHoCH: WAITING"
            }
            val auditStage9 = if (isRetest) {
                "9. EXECUTION 2: $dirWord EXECUTED (${ts(nowSec)}) @ $quote · " +
                    "TOUCH STAKE $stake + $riseFallWord STAKE $stake · " +
                    "REMAINING DURATION ${durationText(remainingDuration)} · " +
                    "EXPIRY ${ts(firstExpiryEpoch(ob))} · " +
                    "PROFIT PROTECTION COPIES EXECUTION 1"
            } else {
                "9. EXECUTION 2: WAITING"
            }

            fun submitLeg(role: String, setupKey: String, engineType: String): Boolean {
                val submitted = openPosition(
                    symbol = symbol,
                    direction = ob.direction,
                    role = role,
                    stake = stake,
                    originalId = originalId,
                    entryMssDirection = ob.marketStructure,
                    entryMssCloseEpoch = ob.originEpoch,
                    entryChochDirection = ob.direction,
                    entryChochCloseEpoch = if (isRetest) {
                        ob.retestConfirmationEpoch - 900L
                    } else {
                        ob.m15ObTouchEpoch
                    },
                    entryMssPrice = ob.low,
                    entryChochPrice = if (isRetest) {
                        ob.retestConfirmationClose
                    } else if (ob.m15ObTouchPrice > 0.0) {
                        ob.m15ObTouchPrice
                    } else {
                        quote
                    },
                    entryLastCandleClosePrice = quote,
                    entryLastCandleCloseEpoch = nowSec,
                    engineType = engineType,
                    setupKey = setupKey,
                    durationSecondsOverride = remainingDuration
                )
                if (!submitted) return false
                positions.values.firstOrNull { it.setupKey == setupKey }?.apply {
                    initialStake = stake
                    originalSignalDirection = ob.direction
                    auditStage1Text = auditStage1
                    auditStage2Text = auditStage2
                    auditStage3Text = auditStage3
                    auditStage4Text = auditStage4
                    auditStage5Text = auditStage5
                    auditStage6Text = auditStage6
                    auditStage7Text = auditStage7
                    auditStage8Text = auditStage8
                    auditStage9Text = auditStage9
                }
                return true
            }

            var submittedAnyLeg = false
            if (needTouchLeg) {
                val touchSubmitted = submitLeg(
                    role = if (isRetest) "RETEST_TOUCH" else "ORIGINAL",
                    setupKey = touchSetupKey,
                    engineType = if (isRetest) {
                        "RETEST_EXECUTION_2_TOUCH"
                    } else {
                        "CONFIRMATION_EXECUTION_1_TOUCH_6H"
                    }
                )
                if (!touchSubmitted) {
                    if (isRetest) {
                        positions.values.firstOrNull {
                            it.role == "RETEST_RISEFALL" &&
                                it.originalId == originalId &&
                                it.status != "CLOSED" &&
                                !it.status.startsWith("ERROR")
                        }?.let { requestBasketLegClose(it) }
                    }
                    return
                }
                submittedAnyLeg = true
            }
            if (needRiseFallLeg) {
                val riseFallSubmitted = submitLeg(
                    role = "RETEST_RISEFALL",
                    setupKey = riseFallSetupKey,
                    engineType = "RETEST_EXECUTION_2_RISE_FALL"
                )
                if (!riseFallSubmitted) {
                    val existingRiseFallLeg = positions.values.any {
                        it.role == "RETEST_RISEFALL" &&
                            it.originalId == originalId &&
                            it.status != "CLOSED" &&
                            !it.status.startsWith("ERROR")
                    }
                    if (!existingRiseFallLeg) {
                        positions.values.firstOrNull {
                            it.role == "RETEST_TOUCH" &&
                                it.originalId == originalId &&
                                it.status != "CLOSED" &&
                                !it.status.startsWith("ERROR")
                        }?.let { requestBasketLegClose(it) }
                    }
                    if (submittedAnyLeg) {
                        obStatus[symbol] =
                            "9. EXECUTION 2: WAITING · TOUCH SUBMITTED · $riseFallWord LEG NOT SUBMITTED"
                        syncPrimaryOrderBlock(symbol)
                        saveOrderBlockState(symbol)
                        savePositions()
                    }
                    return
                }
                submittedAnyLeg = true
            }
            if (!submittedAnyLeg) continue

            if (isRetest) {
                ob.secondExecutionEpoch = nowSec
                ob.secondEntryPrice = quote
                ob.secondTouchStake = stake
                ob.secondRiseFallStake = stake
                ob.secondDurationSeconds = remainingDuration
                ob.secondExpiryEpoch = firstExpiryEpoch(ob)
                ob.consumed = false
                syncExecutionState(ob)
                obStatus[symbol] =
                    "9. EXECUTION 2: $dirWord EXECUTED · TOUCH + $riseFallWord"
            } else {
                ob.firstExecutionEpoch = nowSec
                ob.firstEntryPrice = quote
                ob.firstOriginalId = originalId
                ob.firstStake = stake
                ob.firstDurationSeconds = executionDurationSec
                ob.firstExpiryEpoch = nowSec + executionDurationSec
                syncExecutionState(ob)
                obStatus[symbol] = "7. RETEST TO STOP LOSSES: WAITING"
            }
            freshChochDirection.remove(symbol)
            freshChochEpoch.remove(symbol)
            freshChochPrice.remove(symbol)
            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
            savePositions()
            return
        }
    }

    // Execution 1 is TOUCH. Execution 2 is TOUCH + RISE/FALL.
    // Legacy Ends Outside is unchanged.
    private fun contractTypeFor(symbol: String, direction: String, role: String): String = when {
        role == "ENDS_OUTSIDE" || direction == "ENDS OUTSIDE" -> "EXPIRYMISS"
        role == "RETEST_RISEFALL" && direction == "RISE" -> "CALL"
        role == "RETEST_RISEFALL" && direction == "FALL" -> "PUT"
        else -> "ONETOUCH"
    }

    private fun parseDerivDurationSeconds(raw: String): Long {
        val match = Regex("""^(\d+)([smhd])$""").matchEntire(raw.trim().lowercase(Locale.US)) ?: return 0L
        val value = match.groupValues[1].toLongOrNull() ?: return 0L
        val multiplier = when (match.groupValues[2]) {
            "s" -> 1L
            "m" -> 60L
            "h" -> 3600L
            "d" -> 86400L
            else -> 0L
        }
        return value * multiplier
    }

    private fun durationValueAndUnit(seconds: Long): Pair<Long, String> {
        val safe = seconds.takeIf { it > 0L } ?: executionDurationSec
        return when {
            safe % 86400L == 0L -> (safe / 86400L) to "d"
            safe % 3600L == 0L -> (safe / 3600L) to "h"
            safe % 60L == 0L -> (safe / 60L) to "m"
            else -> safe to "s"
        }
    }

    private fun cachedContractDurationSeconds(symbol: String, contractType: String): Long? {
        val raw = contractDurationCache["$symbol|$contractType"] ?: return null
        val parts = raw.split("|")
        if (parts.size != 3) return null
        val minSeconds = parts[0].toLongOrNull() ?: return null
        val maxSeconds = parts[1].toLongOrNull() ?: return null
        val cachedAt = parts[2].toLongOrNull() ?: return null
        if (System.currentTimeMillis() / 1000L - cachedAt > 86400L) return null
        if (minSeconds <= 0L || maxSeconds <= 0L || maxSeconds < minSeconds) return null
        return executionDurationSec.coerceIn(minSeconds, maxSeconds)
    }

    private fun sendProposalForPosition(position: Position): Boolean {
        val duration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: executionDurationSec)
        val offset = position.trailingCloseFloorPrice.takeIf { it > 0.0 } ?: 0.0001
        val dec = when (position.symbol) {
            "R_10", "R_25" -> 3
            "R_50" -> 4
            else -> 2
        }
        val req = ++requestCounter
        pendingRequests[req] = position.localId
        val proposal = JSONObject()
            .put("proposal", 1)
            .put("amount", roundStake(position.stake))
            .put("basis", "stake")
            .put("contract_type", position.contractType.ifBlank {
                contractTypeFor(position.symbol, position.direction, position.role)
            })
            .put("currency", accountCurrency)
            .put("duration", duration.first)
            .put("duration_unit", duration.second)
            .put("underlying_symbol", position.symbol)
            .put("req_id", req)
        when (position.contractType) {
            "EXPIRYMISS" -> {
                proposal.put("barrier", String.format(Locale.US, "+%.${dec}f", offset))
                proposal.put("barrier2", String.format(Locale.US, "-%.${dec}f", offset))
            }
            "ONETOUCH" -> {
                val sign = if (position.direction == "RISE") "+" else "-"
                proposal.put("barrier", String.format(Locale.US, "$sign%.${dec}f", offset))
            }
            else -> {
                // Other contract types: no barrier field.
            }
        }
        position.status = "REQUESTING PROPOSAL"
        if (!client.send(proposal)) {
            pendingRequests.remove(req)
            return false
        }
        savePositions()
        return true
    }

    private fun requestContractDuration(position: Position): Boolean {
        val req = ++requestCounter
        pendingContractsForRequests[req] = position.localId
        position.status = "CHECKING DURATION"
        val request = JSONObject()
            .put("contracts_for", position.symbol)
            .put("req_id", req)
        if (!client.send(request)) {
            pendingContractsForRequests.remove(req)
            return false
        }
        savePositions()
        return true
    }

    private fun handleContractsFor(json: JSONObject, localId: String) {
        val position = positions[localId] ?: return
        if (position.contractId > 0L || position.status == "CLOSED" || position.status.startsWith("ERROR")) return
        if (position.basketClosePending) {
            position.status = "CLOSED"
            position.closedAt = System.currentTimeMillis() / 1000L
            position.canSell = false
            position.trailingClosePending = false
            position.basketClosePending = false
            position.basketCloseAtMarket = false
            position.profit = 0.0
            if (!position.auditStage1Text.contains("BASKET EXIT BEFORE BUY")) {
                position.auditStage1Text =
                    (position.auditStage1Text + " · BASKET EXIT BEFORE BUY").trim(' ', '·')
            }
            savePositions()
            return
        }
        val available = json.optJSONObject("contracts_for")?.optJSONArray("available")
        var chosenMin = 0L
        var chosenMax = 0L
        var chosenScore = -1
        val expectedBarriers = when (position.contractType) {
            "CALL", "PUT" -> 0
            "EXPIRYMISS" -> 2
            else -> 1
        }
        if (available != null) {
            for (i in 0 until available.length()) {
                val item = available.optJSONObject(i) ?: continue
                if (!item.optString("contract_type").equals(position.contractType, true)) continue
                val minSeconds = parseDerivDurationSeconds(item.optString("min_contract_duration"))
                val maxSeconds = parseDerivDurationSeconds(item.optString("max_contract_duration"))
                if (minSeconds <= 0L || maxSeconds <= 0L || maxSeconds < minSeconds) continue
                var score = 0
                if (item.optString("expiry_type").equals("intraday", true)) score += 2
                if (item.optInt("barriers", -1) == expectedBarriers) score += 1
                if (score > chosenScore) {
                    chosenScore = score
                    chosenMin = minSeconds
                    chosenMax = maxSeconds
                }
            }
        }
        if (chosenMin <= 0L || chosenMax <= 0L) {
            position.status = "ERROR: ${position.contractType} duration not offered for ${position.symbol}"
            position.closedAt = System.currentTimeMillis() / 1000L
            position.canSell = false
            closePairedExecution2LegIfOtherFailed(position)
            savePositions()
            return
        }
        contractDurationCache["${position.symbol}|${position.contractType}"] =
            "$chosenMin|$chosenMax|${System.currentTimeMillis() / 1000L}"
        val requestedDuration = position.durationSeconds.takeIf { it > 0L }
            ?: executionDurationSec
        position.durationSeconds = requestedDuration.coerceIn(chosenMin, chosenMax)
        if (position.executionEpoch > 0L) {
            position.expiryEpoch = position.executionEpoch + position.durationSeconds
        }
        if (!sendProposalForPosition(position)) {
            position.status = "ERROR: Proposal request could not be sent"
            position.closedAt = System.currentTimeMillis() / 1000L
            position.canSell = false
            closePairedExecution2LegIfOtherFailed(position)
            savePositions()
        }
    }

        private fun openPosition(
        symbol: String, direction: String, role: String, stake: Double,
        originalId: String = "",
        entryMssDirection: String = "", entryMssCloseEpoch: Long = 0L,
        entryChochDirection: String = "", entryChochCloseEpoch: Long = 0L,
        entryMssPrice: Double = 0.0, entryChochPrice: Double = 0.0,
        entryLastCandleClosePrice: Double = 0.0,
        entryLastCandleCloseEpoch: Long = 0L,
        engineType: String = "",
        setupKey: String = "",
        durationSecondsOverride: Long = 0L
    ): Boolean {
        if (symbol !in indexes) return false
        val roundedStake = roundStake(stake)
        if (!accountConnected || !roundedStake.isFinite() || roundedStake <= 0.0) return false
        val localId = UUID.randomUUID().toString()
        val p = Position(localId, symbol, direction, role, roundedStake, originalId, engineType).apply {
            this.originalSignalDirection =
                if (direction == "RISE" || direction == "FALL") direction else ""
            this.initialStake = roundedStake
            this.entryMssDirection = entryMssDirection
            this.entryMssCloseEpoch = entryMssCloseEpoch
            this.entryChochDirection = entryChochDirection
            this.entryChochCloseEpoch = entryChochCloseEpoch
            this.entryMssPrice = entryMssPrice
            this.entryChochPrice = entryChochPrice
            this.entryLastCandleClosePrice = entryLastCandleClosePrice
            this.entryLastCandleCloseEpoch = entryLastCandleCloseEpoch
        }
        val contractType = contractTypeFor(symbol, direction, role)
        synchronized(positions) {
            val nowSec = System.currentTimeMillis() / 1000L
            val alreadyOccupied = positions.values.any {
                it.symbol == symbol &&
                    it.status != "CLOSED" &&
                    !it.status.startsWith("ERROR") &&
                    it.status !in setOf("BUY FAILED", "PROPOSAL FAILED") &&
                    (it.role == role && it.direction == direction)
            }
            val sameSetupBlocked = setupKey.isNotBlank() && positions.values.any {
                it.setupKey == setupKey && (
                    (it.status != "CLOSED" && !it.status.startsWith("ERROR")) ||
                        (it.status.startsWith("ERROR") &&
                            nowSec - maxOf(it.closedAt, it.executionEpoch) <
                                (if (role.startsWith("RETEST")) 60L else 900L))
                    )
            }
            val recentErrorBlocked = isExecutionRole(role) && positions.values.any {
                it.symbol == symbol && it.direction == direction &&
                    it.status.startsWith("ERROR") &&
                    nowSec - maxOf(it.closedAt, it.executionEpoch) < (
                        if (role.startsWith("RETEST") &&
                            it.role.startsWith("RETEST") &&
                            it.originalId == originalId
                        ) 60L else 900L
                    )
            }
            if (alreadyOccupied || sameSetupBlocked || recentErrorBlocked) return false
            if (isExecutionRole(role) && setupKey.isNotBlank()) {
                if (setupKeyAlreadyExecuted(setupKey)) return false
                // Lock the setup before any Deriv request is sent. If an
                // Execution 2 leg is rejected before it gets a contract,
                // setupKeyAlreadyExecuted stays false, so the paired
                // Execution 2 can retry inside its remaining window.
                consumedEngineSignals.add(setupKey)
            }
            p.setupKey = setupKey
            p.contractType = contractType
            p.status = "CHECKING DURATION"
            p.executionEpoch = nowSec
            p.openedAtEpoch = p.executionEpoch
            if (durationSecondsOverride > 0L) {
                p.durationSeconds = durationSecondsOverride
                p.expiryEpoch = p.executionEpoch + durationSecondsOverride
            }
            positions[localId] = p
        }
        val refPrice = (latestPrices[symbol] ?: entryLastCandleClosePrice).takeIf { it > 0.0 } ?: 100.0
        val defaultPct = touchOffsetPercent(symbol, contractType)
        val initialOffset = (refPrice * defaultPct).coerceAtLeast(0.0001)
        p.trailingCloseFloorPrice = initialOffset
        p.trailingCloseAttempts = 1

        val cachedDuration = cachedContractDurationSeconds(symbol, contractType)
        val submitted = if (durationSecondsOverride > 0L) {
            sendProposalForPosition(p)
        } else if (cachedDuration != null) {
            p.durationSeconds = cachedDuration
            p.expiryEpoch = p.executionEpoch + cachedDuration
            sendProposalForPosition(p)
        } else {
            requestContractDuration(p)
        }
        if (!submitted) {
            positions.remove(localId)
            if (isExecutionRole(role) && setupKey.isNotBlank()) {
                consumedEngineSignals.remove(setupKey)
            }
            savePositions()
            return false
        }
        savePositions()
        return true
            }

    private fun reconcileRestoredOriginalPairs(symbolHint: String? = null) {
        synchronized(orderBlocks) {
            val targetSymbols = if (!symbolHint.isNullOrBlank()) listOf(symbolHint) else indexes
            targetSymbols.forEach { sym ->
                val activePositions = positions.values.filter { pos ->
                    pos.symbol == sym && (pos.status == "OPEN" || pos.status == "CLOSING")
                }
                activePositions.forEach { pos ->
                    val signalDirection = pos.originalSignalDirection
                        .takeIf { it == "RISE" || it == "FALL" } ?: pos.direction
                    val matchingOb = if (pos.role == "ORIGINAL" && pos.entryChochCloseEpoch > 0L)
                        activeOrderBlocksByIndex[sym]?.firstOrNull {
                            it.direction == signalDirection && it.touched && hasValidM15OrderBlock(it) &&
                                it.m15ObTouched && it.m15ObTouchEpoch == pos.entryChochCloseEpoch
                        } else null
                    if (matchingOb != null) {
                        val setupKey = "$sym|${matchingOb.direction}|${matchingOb.h1SweepEpoch}|${matchingOb.identifiedEpoch}|" +
                            "${matchingOb.touchedEpoch}|${matchingOb.entryObIdentifiedEpoch}|${matchingOb.m15ObTouchEpoch}|${matchingOb.m15ConfirmationEpoch}"
                        consumedEngineSignals.add(setupKey)
                        if (matchingOb.firstExecutionEpoch <= 0L) {
                            matchingOb.firstExecutionEpoch =
                                pos.executionEpoch.takeIf { it > 0L } ?: System.currentTimeMillis() / 1000L
                            matchingOb.firstOriginalId = pos.originalId
                        }
                        if (matchingOb.firstOriginalId.isBlank()) {
                            matchingOb.firstOriginalId = pos.originalId
                        }
                        syncExecutionState(matchingOb)
                        // Keep the setup alive for the retest execution.
                        syncPrimaryOrderBlock(sym)
                        updateObStatus(sym)
                        saveOrderBlockState(sym)
                        savePositions()
                    }
                }
            }
        }
    }

    private fun serializeOrderBlock(ob: OrderBlockState): JSONObject = JSONObject()
        .put("direction", ob.direction)
        .put("low", ob.low)
        .put("high", ob.high)
        .put("identifiedEpoch", ob.identifiedEpoch)
        .put("originEpoch", ob.originEpoch)
        .put("setupMode", ob.setupMode)
        .put("obKind", normalizedObKind(ob))
        .put("marketStructure", ob.marketStructure)
        .put("h1SweepPrice", ob.h1SweepPrice)
        .put("h1SweepEpoch", ob.h1SweepEpoch)
        .put("h1ChochPrice", ob.h1ChochPrice)
        .put("h1ChochEpoch", ob.h1ChochEpoch)
        .put("h1BosPrice", ob.h1BosPrice)
        .put("h1BosEpoch", ob.h1BosEpoch)
        .put("touched", ob.touched)
        .put("touchedEpoch", ob.touchedEpoch)
        .put("touchedCandleHigh", ob.touchedCandleHigh)
        .put("touchedCandleLow", ob.touchedCandleLow)
        .put("m15SwingPrice", ob.m15SwingPrice)
        .put("m15SwingEpoch", ob.m15SwingEpoch)
        .put("entryObLow", ob.entryObLow)
        .put("entryObHigh", ob.entryObHigh)
        .put("entryObEpoch", ob.entryObEpoch)
        .put("entryObIdentifiedEpoch", ob.entryObIdentifiedEpoch)
        .put("m15ObTouched", ob.m15ObTouched)
        .put("m15ObTouchEpoch", ob.m15ObTouchEpoch)
        .put("m15ObTouchPrice", ob.m15ObTouchPrice)
        .put("m15ObRearmRequired", ob.m15ObRearmRequired)
        .put("h1ObRearmRequired", ob.h1ObRearmRequired)
        .put("m15ConfirmationEpoch", ob.m15ConfirmationEpoch)
        .put("m15ConfirmationClose", ob.m15ConfirmationClose)
        .put("pinkRevisitConfirmationEpoch", ob.pinkRevisitConfirmationEpoch)
        .put("execution1BlockReason", ob.execution1BlockReason)
        .put("execution1BlockEpoch", ob.execution1BlockEpoch)
        .put("execution1BlockClose", ob.execution1BlockClose)
        .put("execution1BlockPinkIdentifiedEpoch", ob.execution1BlockPinkIdentifiedEpoch)
        .put("m15ExpiredIdentifiedEpoch", ob.m15ExpiredIdentifiedEpoch)
        .put("chochEpoch", ob.chochEpoch)
        .put("chochPrice", ob.chochPrice)
        .put("chochClosePrice", ob.chochClosePrice)
        .put("entryPrice", ob.entryPrice)
        .put("entryEpoch", ob.entryEpoch)
        .put("consumed", ob.consumed)
        .put("invalidated", ob.invalidated)
        .put("h4Structure", ob.h4Structure)
        .put("h1Structure", ob.h1Structure)
        .put("fvgLow", ob.fvgLow)
        .put("fvgHigh", ob.fvgHigh)
        .put("fvgEpoch", ob.fvgEpoch)
        .put("fvgMitigatedEpoch", ob.fvgMitigatedEpoch)
        .put("h1ValidCloseEpoch", ob.h1ValidCloseEpoch)
        .put("h1ValidClosePrice", ob.h1ValidClosePrice)
        .put("firstExecutionEpoch", ob.firstExecutionEpoch)
        .put("firstEntryPrice", ob.firstEntryPrice)
        .put("firstOriginalId", ob.firstOriginalId)
        .put("firstStake", ob.firstStake)
        .put("firstDurationSeconds", ob.firstDurationSeconds)
        .put("firstExpiryEpoch", ob.firstExpiryEpoch)
        .put("retestSweepEpoch", ob.retestSweepEpoch)
        .put("retestSweepPrice", ob.retestSweepPrice)
        .put("retestConfirmationEpoch", ob.retestConfirmationEpoch)
        .put("retestConfirmationClose", ob.retestConfirmationClose)
        .put("secondExecutionEpoch", ob.secondExecutionEpoch)
        .put("secondEntryPrice", ob.secondEntryPrice)
        .put("secondTouchStake", ob.secondTouchStake)
        .put("secondRiseFallStake", ob.secondRiseFallStake)
        .put("secondDurationSeconds", ob.secondDurationSeconds)
        .put("secondExpiryEpoch", ob.secondExpiryEpoch)
            private fun deserializeOrderBlock(j: JSONObject): OrderBlockState? {
        val savedStructure = j.optString("marketStructure")
        val savedMode = j.optString("setupMode", "REVERSAL")
        val savedKind = j.optString("obKind", "")
        val restoredKind = when (savedKind) {
            "EXTREME", "REGULAR" -> savedKind
            "" -> if (savedMode == "CONTINUATION") "REGULAR" else "EXTREME"
            else -> ""
        }
        if (savedStructure.isBlank() ||
            (savedMode != "REVERSAL" && savedMode != "CONTINUATION") ||
            (savedMode == "REVERSAL" && savedStructure.contains("CONTINUATION")) ||
            (savedMode == "CONTINUATION" && !savedStructure.contains("CONTINUATION"))
        ) return null
        return OrderBlockState(
            direction = j.getString("direction"),
            low = j.getDouble("low"),
            high = j.getDouble("high"),
            identifiedEpoch = j.getLong("identifiedEpoch"),
            originEpoch = j.optLong("originEpoch", j.optLong("identifiedEpoch")),
            setupMode = savedMode,
            obKind = restoredKind,
            marketStructure = savedStructure,
            h1SweepPrice = j.optDouble("h1SweepPrice", 0.0),
            h1SweepEpoch = j.optLong("h1SweepEpoch", 0L),
            h1ChochPrice = j.optDouble("h1ChochPrice", 0.0),
            h1ChochEpoch = j.optLong("h1ChochEpoch", 0L),
            h1BosPrice = j.optDouble("h1BosPrice", 0.0),
            h1BosEpoch = j.optLong("h1BosEpoch", 0L),
            touched = j.optBoolean("touched", false),
            touchedEpoch = j.optLong("touchedEpoch", 0L),
            touchedCandleHigh = j.optDouble("touchedCandleHigh", 0.0),
            touchedCandleLow = j.optDouble("touchedCandleLow", 0.0),
            m15SwingPrice = j.optDouble("m15SwingPrice", 0.0),
            m15SwingEpoch = j.optLong("m15SwingEpoch", 0L),
            entryObLow = j.optDouble("entryObLow", 0.0),
            entryObHigh = j.optDouble("entryObHigh", 0.0),
            entryObEpoch = j.optLong("entryObEpoch", 0L),
            entryObIdentifiedEpoch = j.optLong("entryObIdentifiedEpoch", 0L),
            m15ObTouched = j.optBoolean("m15ObTouched", false),
            m15ObTouchEpoch = j.optLong("m15ObTouchEpoch", 0L),
            m15ObTouchPrice = j.optDouble("m15ObTouchPrice", 0.0),
            m15ObRearmRequired = j.optBoolean("m15ObRearmRequired", false),
            h1ObRearmRequired = j.optBoolean("h1ObRearmRequired", false),
            m15ConfirmationEpoch = j.optLong("m15ConfirmationEpoch", 0L),
            m15ConfirmationClose = j.optDouble("m15ConfirmationClose", 0.0),
            pinkRevisitConfirmationEpoch = j.optLong("pinkRevisitConfirmationEpoch", 0L),
            execution1BlockReason = j.optString("execution1BlockReason", ""),
            execution1BlockEpoch = j.optLong("execution1BlockEpoch", 0L),
            execution1BlockClose = j.optDouble("execution1BlockClose", 0.0),
            execution1BlockPinkIdentifiedEpoch = j.optLong("execution1BlockPinkIdentifiedEpoch", 0L),
            m15ExpiredIdentifiedEpoch = j.optLong("m15ExpiredIdentifiedEpoch", 0L),
            chochEpoch = j.optLong("chochEpoch", 0L),
            chochPrice = j.optDouble("chochPrice", 0.0),
            chochClosePrice = j.optDouble("chochClosePrice", 0.0),
            entryPrice = j.optDouble("entryPrice", 0.0),
            entryEpoch = j.optLong("entryEpoch", 0L),
            consumed = j.optBoolean("consumed", false),
            invalidated = j.optBoolean("invalidated", false),
            h4Structure = j.optString("h4Structure", ""),
            h1Structure = j.optString("h1Structure", ""),
            fvgLow = j.optDouble("fvgLow", 0.0),
            fvgHigh = j.optDouble("fvgHigh", 0.0),
            fvgEpoch = j.optLong("fvgEpoch", 0L),
            fvgMitigatedEpoch = j.optLong("fvgMitigatedEpoch", 0L),
            h1ValidCloseEpoch = j.optLong("h1ValidCloseEpoch", 0L),
            h1ValidClosePrice = j.optDouble("h1ValidClosePrice", 0.0),
            firstExecutionEpoch = j.optLong("firstExecutionEpoch", 0L),
            firstEntryPrice = j.optDouble("firstEntryPrice", 0.0),
            firstOriginalId = j.optString("firstOriginalId", ""),
            firstStake = j.optDouble("firstStake", 0.0),
            firstDurationSeconds = j.optLong("firstDurationSeconds", 0L),
            firstExpiryEpoch = j.optLong("firstExpiryEpoch", 0L),
            retestSweepEpoch = j.optLong("retestSweepEpoch", 0L),
            retestSweepPrice = j.optDouble("retestSweepPrice", 0.0),
            retestConfirmationEpoch = j.optLong("retestConfirmationEpoch", 0L),
            retestConfirmationClose = j.optDouble("retestConfirmationClose", 0.0),
            secondExecutionEpoch = j.optLong("secondExecutionEpoch", 0L),
            secondEntryPrice = j.optDouble("secondEntryPrice", 0.0),
            secondTouchStake = j.optDouble("secondTouchStake", 0.0),
            secondRiseFallStake = j.optDouble("secondRiseFallStake", 0.0),
            secondDurationSeconds = j.optLong("secondDurationSeconds", 0L),
            secondExpiryEpoch = j.optLong("secondExpiryEpoch", 0L)
        )
    }

    private fun serializeLiquiditySweep(sweep: LiquiditySweepState): JSONObject = JSONObject()
        .put("direction", sweep.direction)
        .put("level", sweep.level)
        .put("sweepEpoch", sweep.sweepEpoch)
        .put("extremePrice", sweep.extremePrice)
        .put("chochPrice", sweep.chochPrice)
        .put("chochEpoch", sweep.chochEpoch)
        .put("status", sweep.status)
        .put("mode", sweep.mode)

    private fun deserializeLiquiditySweep(j: JSONObject): LiquiditySweepState? {
        val direction = j.optString("direction")
        val level = j.optDouble("level", 0.0)
        val sweepEpoch = j.optLong("sweepEpoch", 0L)
        if ((direction != "RISE" && direction != "FALL") || level <= 0.0 || sweepEpoch <= 0L) return null
        return LiquiditySweepState(
            direction = direction,
            level = level,
            sweepEpoch = sweepEpoch,
            extremePrice = j.optDouble("extremePrice", 0.0),
            chochPrice = j.optDouble("chochPrice", 0.0),
            chochEpoch = j.optLong("chochEpoch", 0L),
            status = j.optString("status", "WAITING H1 CHoCH"),
            mode = j.optString("mode", "REVERSAL")
        )
    }

    fun saveOrderBlockState(symbol: String) {
        syncPrimaryOrderBlock(symbol)
        val ob = orderBlocks[symbol]
        val nowSec = System.currentTimeMillis() / 1000L
        val list = activeOrderBlocksByIndex[symbol].orEmpty().filter { isValidH1OrderBlock(it, nowSec) }
        val sweepList = activeLiquiditySweepsByIndex[symbol].orEmpty()
        val e = obPrefs.edit()
        if (ob == null) {
            e.remove("ob_state_$symbol")
        } else {
            e.putString("ob_state_$symbol", serializeOrderBlock(ob).toString())
        }
        if (list.isEmpty()) {
            e.remove("ob_list_$symbol")
        } else {
            val arr = JSONArray()
            list.forEach { arr.put(serializeOrderBlock(it)) }
            e.putString("ob_list_$symbol", arr.toString())
        }
        if (sweepList.isEmpty()) {
            e.remove("sweep_list_$symbol")
        } else {
            val sweepArr = JSONArray()
            sweepList.forEach { sweepArr.put(serializeLiquiditySweep(it)) }
            e.putString("sweep_list_$symbol", sweepArr.toString())
        }
        e.putString("ob_status_$symbol", obStatus[symbol] ?: "")
            .putString("choch_direction_$symbol", freshChochDirection[symbol] ?: "")
            .putLong("choch_epoch_$symbol", freshChochEpoch[symbol] ?: 0L)
            .putString("choch_price_$symbol", freshChochPrice[symbol]?.toString() ?: "")
            .putLong(
                "invalidated_sweep_rise_$symbol",
                invalidatedSweepEpochs["$symbol|RISE"] ?: 0L
            )
            .putLong(
                "invalidated_sweep_fall_$symbol",
                invalidatedSweepEpochs["$symbol|FALL"] ?: 0L
            )
            .commit()
    }

    private fun loadOrderBlockStates() {
        orderBlocks.clear()
        activeOrderBlocksByIndex.clear()
        activeLiquiditySweepsByIndex.clear()
        bullishOrderBlocks.clear()
        bearishOrderBlocks.clear()
        invalidatedSweepEpochs.clear()
        indexes.forEach { symbol ->
            val restoredList = mutableListOf<OrderBlockState>()
            val rawList = obPrefs.getString("ob_list_$symbol", null)
            if (!rawList.isNullOrBlank()) {
                try {
                    val arr = JSONArray(rawList)
                    for (i in 0 until arr.length()) {
                        deserializeOrderBlock(arr.getJSONObject(i))?.let {
                            if (!it.consumed && !it.invalidated) restoredList.add(it)
                        }
                    }
                } catch (_: Exception) {
                    obPrefs.edit().remove("ob_list_$symbol").apply()
                }
            } else {
                val raw = obPrefs.getString("ob_state_$symbol", null)
                if (!raw.isNullOrBlank()) {
                    try {
                        deserializeOrderBlock(JSONObject(raw))?.let {
                            if (!it.consumed && !it.invalidated) restoredList.add(it)
                        }
                    } catch (_: Exception) {
                        obPrefs.edit().remove("ob_state_$symbol").apply()
                    }
                }
            }
            val nowSec = System.currentTimeMillis() / 1000L
            activeOrderBlocksByIndex[symbol] = restoredList
                .filter { isValidH1OrderBlock(it, nowSec) }
                .distinctBy { "${it.direction}|${it.h1SweepEpoch}|${it.identifiedEpoch}" }
                .sortedBy { it.identifiedEpoch }
                .toMutableList()
            val restoredSweeps = mutableListOf<LiquiditySweepState>()
            val rawSweeps = obPrefs.getString("sweep_list_$symbol", null)
            if (!rawSweeps.isNullOrBlank()) {
                try {
                    val arr = JSONArray(rawSweeps)
                    for (i in 0 until arr.length()) {
                        deserializeLiquiditySweep(arr.getJSONObject(i))?.let { restoredSweeps.add(it) }
                    }
                } catch (_: Exception) {
                    obPrefs.edit().remove("sweep_list_$symbol").apply()
                }
            }
            activeLiquiditySweepsByIndex[symbol] = restoredSweeps
                .distinctBy { "${it.direction}|${it.sweepEpoch}" }
                .sortedByDescending { it.sweepEpoch }
                .toMutableList()
            syncPrimaryOrderBlock(symbol)
            updateObStatus(symbol)
            obPrefs.getString("ob_status_$symbol", null)?.takeIf { it.isNotBlank() }?.let { obStatus[symbol] = it }
            obPrefs.getString("choch_direction_$symbol", null)?.takeIf { it.isNotBlank() }?.let { freshChochDirection[symbol] = it }
            obPrefs.getLong("choch_epoch_$symbol", 0L).takeIf { it > 0L }?.let { freshChochEpoch[symbol] = it }
            obPrefs.getString("choch_price_$symbol", null)?.toDoubleOrNull()?.let { freshChochPrice[symbol] = it }
            obPrefs.getLong("invalidated_sweep_rise_$symbol", 0L)
                .takeIf { it > 0L }
                ?.let { invalidatedSweepEpochs["$symbol|RISE"] = it }
            obPrefs.getLong("invalidated_sweep_fall_$symbol", 0L)
                .takeIf { it > 0L }
                ?.let { invalidatedSweepEpochs["$symbol|FALL"] = it }
        }
    }

    private fun savePositionsThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastPositionsSaveAt < 5000L) return
        savePositions()
    }
    fun savePositions() {
        // Serialized snapshot: concurrent callers cannot interleave
        // writes or overwrite a newer save with an older one.
        synchronized(positionsSaveLock) {
        lastPositionsSaveAt = System.currentTimeMillis()
        val snapshot = positions.values.toList()
        val consumedSnapshot = consumedEngineSignals.toSet()
        val array = JSONArray()
        snapshot.forEach { p ->
            array.put(JSONObject()
                .put("id", p.localId).put("symbol", p.symbol).put("direction", p.direction)
                .put("role", p.role).put("stake", p.stake).put("original", p.originalId)
                .put("engineType", p.engineType)
                .put("contract", p.contractId).put("profit", p.profit).put("status", p.status)
                .put("closedAt", p.closedAt)
                .put("expiryEpoch", p.expiryEpoch)
                .put("openedAtEpoch", p.openedAtEpoch)
                .put("originalSignalDirection", p.originalSignalDirection)
                .put("entryMssDirection", p.entryMssDirection)
                .put("entryMssCloseEpoch", p.entryMssCloseEpoch)
                .put("entryChochDirection", p.entryChochDirection)
                .put("entryChochCloseEpoch", p.entryChochCloseEpoch)
                .put("entryMssPrice", p.entryMssPrice)
                .put("entryChochPrice", p.entryChochPrice)
                .put("entryLastCandleClosePrice", p.entryLastCandleClosePrice)
                .put("entryLastCandleCloseEpoch", p.entryLastCandleCloseEpoch)
                .put("executionEpoch", p.executionEpoch)
                .put("trailingActivated", p.trailingActivated)
                .put("trailingPeakPercent", p.trailingPeakPercent)
                .put("peakProfitRecorded", p.peakProfitRecorded)
                .put("trailingStopPercent", p.trailingStopPercent)
                .put("trailingFloorMissed", p.trailingFloorMissed)
                .put("trailingClosePending", p.trailingClosePending)
                .put("trailingCloseRejected", p.trailingCloseRejected)
                .put("trailingCloseFloorPrice", p.trailingCloseFloorPrice)
                .put("trailingCloseAttempts", p.trailingCloseAttempts)
                .put("lastSellAttemptEpoch", p.lastSellAttemptEpoch)
                .put("lastSellError", p.lastSellError)
                .put("basketClosePending", p.basketClosePending)
                .put("basketCloseAtMarket", p.basketCloseAtMarket)
                .put("basketNetPercent", p.basketNetPercent)
                .put("basketPeakPercent", p.basketPeakPercent)
                .put("basketStopPercent", p.basketStopPercent)
                .put("basketTrailingActivated", p.basketTrailingActivated)
                .put("basketFloorMissed", p.basketFloorMissed)
                .put("scale20Triggered", p.scale20Triggered)
                .put("scale30Triggered", p.scale30Triggered)
                .put("scale40Triggered", p.scale40Triggered)
                .put("scale50Triggered", p.scale50Triggered)
                .put("scale60Triggered", p.scale60Triggered)
                .put("scale80Triggered", p.scale80Triggered)
                .put("initialStake", p.initialStake)
                .put("exitPrice", p.exitPrice)
                .put("auditStage1Text", p.auditStage1Text)
                .put("auditStage2Text", p.auditStage2Text)
                .put("auditStage3Text", p.auditStage3Text)
                .put("auditStage4Text", p.auditStage4Text)
                .put("auditStage5Text", p.auditStage5Text)
                .put("auditStage6Text", p.auditStage6Text)
                .put("auditStage7Text", p.auditStage7Text)
                .put("auditStage8Text", p.auditStage8Text)
                .put("auditStage9Text", p.auditStage9Text)
                .put("setupKey", p.setupKey)
                .put("contractType", p.contractType)
                .put("durationSeconds", p.durationSeconds))
        }
        tradePrefs.edit()
            .putString("positions", array.toString())
            .putStringSet("consumed_engine_signals", consumedSnapshot)
            .commit()
        }
    }

    private fun loadPositions() {
        positions.clear()
        consumedEngineSignals.clear()
        consumedEngineSignals.addAll(tradePrefs.getStringSet("consumed_engine_signals", emptySet()) ?: emptySet())
        val raw = tradePrefs.getString("positions", "") ?: return
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
              try {
                val o = array.getJSONObject(i)
                val p = Position(
                    o.getString("id"), o.getString("symbol"), o.getString("direction"),
                    o.getString("role"), o.getDouble("stake"), o.optString("original"), o.optString("engineType", "")
                ).apply {
                    contractId = o.optLong("contract")
                    profit = o.optDouble("profit")
                    status = o.optString("status", "OPEN")
                    closedAt = o.optLong("closedAt", 0L)
                    expiryEpoch = o.optLong("expiryEpoch", 0L)
                    openedAtEpoch = o.optLong("openedAtEpoch", 0L)
                    originalSignalDirection = o.optString("originalSignalDirection", "")
                    entryMssDirection = o.optString("entryMssDirection", "")
                    entryMssCloseEpoch = o.optLong("entryMssCloseEpoch", 0L)
                    entryChochDirection = o.optString("entryChochDirection", "")
                    entryChochCloseEpoch = o.optLong("entryChochCloseEpoch", 0L)
                    entryMssPrice = o.optDouble("entryMssPrice", 0.0)
                    entryChochPrice = o.optDouble("entryChochPrice", 0.0)
                    entryLastCandleClosePrice = o.optDouble("entryLastCandleClosePrice", 0.0)
                    entryLastCandleCloseEpoch = o.optLong("entryLastCandleCloseEpoch", 0L)
                    executionEpoch = o.optLong("executionEpoch", openedAtEpoch)
                    trailingActivated = o.optBoolean("trailingActivated", false)
                    trailingPeakPercent = o.optDouble("trailingPeakPercent", 0.0)
                    peakProfitRecorded = o.optBoolean("peakProfitRecorded", false)
                    trailingStopPercent = o.optDouble("trailingStopPercent", 0.0)
                    trailingFloorMissed = o.optBoolean("trailingFloorMissed", false)
                    trailingClosePending = o.optBoolean("trailingClosePending", false)
trailingCloseRejected = o.optBoolean("trailingCloseRejected", false)
trailingCloseFloorPrice = o.optDouble("trailingCloseFloorPrice", 0.0)
trailingCloseAttempts = o.optInt("trailingCloseAttempts", 0)
lastSellAttemptEpoch = o.optLong("lastSellAttemptEpoch", 0L)
lastSellError = o.optString("lastSellError", "")
basketClosePending = o.optBoolean("basketClosePending", false)
basketCloseAtMarket = o.optBoolean("basketCloseAtMarket", false)
basketNetPercent = o.optDouble("basketNetPercent", 0.0)
basketPeakPercent = o.optDouble("basketPeakPercent", 0.0)
basketStopPercent = o.optDouble("basketStopPercent", 0.0)
basketTrailingActivated = o.optBoolean("basketTrailingActivated", false)
basketFloorMissed = o.optBoolean("basketFloorMissed", false)
scale20Triggered = o.optBoolean("scale20Triggered", false)
scale30Triggered = o.optBoolean("scale30Triggered", false)
scale40Triggered = o.optBoolean("scale40Triggered", false)
scale50Triggered = o.optBoolean("scale50Triggered", false)
scale60Triggered = o.optBoolean("scale60Triggered", false)
                scale80Triggered = o.optBoolean("scale80Triggered", false)
initialStake = o.optDouble("initialStake", o.getDouble("stake"))
exitPrice = o.optDouble("exitPrice", 0.0)
auditStage1Text = o.optString("auditStage1Text", "")
auditStage2Text = o.optString("auditStage2Text", "")
auditStage3Text = o.optString("auditStage3Text", "")
auditStage4Text = o.optString("auditStage4Text", "")
auditStage5Text = o.optString("auditStage5Text", "")
auditStage6Text = o.optString("auditStage6Text", "")
auditStage7Text = o.optString("auditStage7Text", "")
auditStage8Text = o.optString("auditStage8Text", "")
auditStage9Text = o.optString("auditStage9Text", "")
setupKey = o.optString("setupKey", "")
contractType = o.optString("contractType", "")
durationSeconds = o.optLong("durationSeconds", 0L)
}
val auditDirection = when {
    p.auditStage6Text.contains("BEARISH TOUCH BARRIER -") || p.auditStage5Text.contains("BEARISH TOUCH BARRIER -") -> "FALL"
    p.auditStage6Text.contains("BULLISH TOUCH BARRIER +") || p.auditStage5Text.contains("BULLISH TOUCH BARRIER +") -> "RISE"
    else -> null
}
if (auditDirection != null) p.direction = auditDirection
if (p.originalSignalDirection.isBlank() &&
    (p.entryChochDirection == "RISE" || p.entryChochDirection == "FALL")) {
    p.originalSignalDirection = p.entryChochDirection
}
if (p.role == "ORIGINAL" &&
    (p.originalSignalDirection == "RISE" || p.originalSignalDirection == "FALL")) {
    p.direction = p.originalSignalDirection
}
p.trailingClosePending = false
if (p.status == "CLOSING") p.status = "OPEN"
if (p.status.startsWith("ERROR") && p.closedAt <= 0L) {
    p.closedAt = p.executionEpoch
}
if (p.contractId <= 0L && p.status != "CLOSED" && !p.status.startsWith("ERROR")) {
    p.status = "RECONCILING"
}
positions[p.localId] = p
if (p.contractId > 0 && p.status != "CLOSED" && accountConnected &&
client.getAccountType()?.equals(executionMode, true) == true
) subscribePosition(p.contractId)
              } catch (_: Exception) { }
}
} catch (_: Exception) { }
    }
    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VolatilitiesIndicator::DerivWebSocketWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {}
        try {
            if (wifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "VolatilitiesIndicator::DerivWifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {} finally { wakeLock = null }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {} finally { wifiLock = null }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    availableInternetNetworks.add(network)
                    if (internetWasLost) {
                        internetWasLost = false
                        reconnectStoredSessionIfAllowed(forceReconnect = true)
                    } else {
                        reconnectStoredSessionIfAllowed()
                    }
                }

                override fun onLost(network: Network) {
                    availableInternetNetworks.remove(network)
                    internetWasLost = true
                    serviceHandler.postDelayed({
                        if (internetWasLost && availableInternetNetworks.isNotEmpty()) {
                            internetWasLost = false
                            reconnectStoredSessionIfAllowed(forceReconnect = true)
                        }
                    }, 2_000L)
                }
            }
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (_: Exception) {}
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {} finally { networkCallback = null }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleWakeupHeartbeat()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        serviceHandler.removeCallbacks(candleRefreshTask)
        savePositions()
        unregisterNetworkCallback()
        releaseWakeLock()
        activityCallback = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            try { nm.deleteNotificationChannel("deriv_connection_service") } catch (_: Exception) {}
            val channel = NotificationChannel(CHANNEL_ID, "Deriv background engine", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Maintains the 24/7 Deriv market and trading engine."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)

            val tradeChannel = NotificationChannel(TRADE_CHANNEL_ID, "Trade & setup alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Alerts when a trade executes, closes, or a setup is invalidated."
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 500L, 250L, 500L)
            }
            nm.createNotificationChannel(tradeChannel)
        }
    }

    fun clearAlertNotifications() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                nm.activeNotifications.forEach { sbn ->
                    if (sbn.id != NOTIFICATION_ID) {
                        nm.cancel(sbn.id)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun vibrateTwiceLong() {
        try {
            val pattern = longArrayOf(0L, 500L, 250L, 500L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}
    }

    private fun positionTradeLabel(position: Position): String = when {
        position.contractType == "CALL" -> "BULLISH RISE"
        position.contractType == "PUT" -> "BEARISH FALL"
        position.direction == "RISE" -> "BULLISH TOUCH"
        position.direction == "FALL" -> "BEARISH TOUCH"
        else -> position.direction
    }

    private fun notifyTradeExecuted(position: Position) {
        val label = indexLabel(position.symbol)
        val title = "$label · ${positionTradeLabel(position)} EXECUTED"
        val body = "Stake: ${String.format(Locale.US, "%.${moneyScale()}f", position.stake)} $accountCurrency ($executionMode) · ${position.engineType.ifBlank { "5-STAGE H1 OB CLOSE" }}"
        postSystemNotification(
            page = "Trade",
            title = title,
            body = body,
            notifId = (System.currentTimeMillis() % 90000L).toInt() + 8000,
            vibrate = true
        )
    }

    private fun notifyTradeClosed(position: Position) {
        val label = indexLabel(position.symbol)
        val sign = if (position.profit > 0.0) "+" else ""
        val title = "$label · ${positionTradeLabel(position)} CLOSED"
        val body = "Final P/L: $sign${String.format(Locale.US, "%.${moneyScale()}f", position.profit)} $accountCurrency ($executionMode)"
        postSystemNotification(
            page = "Trade",
            title = title,
            body = body,
            notifId = (System.currentTimeMillis() % 90000L).toInt() + 8500,
            vibrate = true
        )
    }

    private fun postSystemNotification(page: String, title: String, body: String, notifId: Int, vibrate: Boolean) {
        // Notifications ON/OFF button in Settings. When OFF, no alert
        // pop-up, no vibration and no unread notification item.
        if (!settingsPrefs.getBoolean("notifications_enabled", true)) return
        if (vibrate) vibrateTwiceLong()
        var unreadCount = 1
        try {
            val prefs = getSharedPreferences("vi_notifications", MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString("items", "[]")) } catch (_: Exception) { JSONArray() }
            val item = JSONObject()
                .put("page", page)
                .put("title", title)
                .put("message", body)
                .put("time", System.currentTimeMillis() / 1000L)
                .put("read", false)
            val next = JSONArray().put(item)
            for (i in 0 until minOf(arr.length(), 149)) {
                val existing = arr.getJSONObject(i)
                if (!existing.optBoolean("read", false)) unreadCount++
                next.put(existing)
            }
            prefs.edit().putString("items", next.toString()).commit()
        } catch (_: Exception) {}

        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_tab", page)
            }
            val pi = PendingIntent.getActivity(
                this,
                (System.currentTimeMillis() % 100000L).toInt(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, TRADE_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION") Notification.Builder(this)
            }
            @Suppress("DEPRECATION")
            val alert = builder
                .setSmallIcon(R.drawable.volatilities_indicator_logo)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setNumber(unreadCount)
                .setBadgeIconType(Notification.BADGE_ICON_SMALL)
                .setDefaults(if (vibrate) Notification.DEFAULT_ALL else Notification.DEFAULT_SOUND)
                .setPriority(Notification.PRIORITY_HIGH)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            getSystemService(NotificationManager::class.java)?.notify(notifId, alert)
        } catch (_: Exception) {}
    }

    private fun updateNotificationText(statusText: String) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (_: Exception) {}
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
Notification.Builder(this, CHANNEL_ID)
} else {
@Suppress("DEPRECATION") Notification.Builder(this)
}
        return builder
            .setSmallIcon(R.drawable.volatilities_indicator_logo)
            .setContentTitle("Volatilities Indicator")
            .setContentText(statusText)
            .setContentIntent(pendingIntent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val EXTRA_PLATFORM_USER_ID = "za.co.volatilitiesindicator.app.EXTRA_PLATFORM_USER_ID"
        const val CHANNEL_ID = "deriv_connection_service_silent_v2"
        const val TRADE_CHANNEL_ID = "trade_execution_alerts"
        const val NOTIFICATION_ID = 7401
        const val ACTION_BOOT_RECONNECT = "za.co.volatilitiesindicator.app.ACTION_BOOT_RECONNECT"
        const val ACTION_HEARTBEAT = "za.co.volatilitiesindicator.app.ACTION_HEARTBEAT"
    }
        }
        
