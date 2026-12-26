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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
        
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
    private val m15ObWindowSec = 180L * 60L
    // The 180-minute window starts when the pink 15M OB is identified.
    // A later 15M candle must tap the pink OB and close beyond it in the
    // trade direction. Execution then has a 15-minute grace.
    private val m15ExecutionGraceSec = 15L * 60L
    // After a basket closes, the same index cannot open another original
    // in the same direction for 3 hours. The opposite direction remains
    // allowed unless its own 3-hour lock is still active.
    private val sameDirectionLockSec = 3L * 60L * 60L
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
    val weakRejectedStatus = ConcurrentHashMap<String, String>()
    private val directionLockStatus = ConcurrentHashMap<String, String>()
    private val directionLockStatusUntil = ConcurrentHashMap<String, Long>()
    @Volatile var lastWeakRejectionStatus: String = ""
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

    // Leg 1: H1 liquidity sweep -> H1 CHoCH -> 1H OB + FVG -> FVG
    // mitigation -> pink 15M OB -> first later 15M candle taps pink and
    // closes beyond it -> execution. No second candle.
    // Leg 2: independent 24H Touch from the latest bullish/bearish
    // OB+FVG zones existing at the start of the UTC day.
    // Leg 1 is standalone. Leg 3: independent 24H Rise/Fall opened
    // simultaneously with Leg 2 only, never with Leg 1.
    @Volatile private var lastPositionsSaveAt = 0L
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
        var low: Double,
        var high: Double,
        var identifiedEpoch: Long,
        var originEpoch: Long = identifiedEpoch,
        val setupMode: String = "REVERSAL",
        var marketStructure: String = "",
        var h1SweepPrice: Double = 0.0,
        var h1SweepEpoch: Long = 0L,
        var h1ChochPrice: Double = 0.0,
        var h1ChochEpoch: Long = 0L,
        var h1BosPrice: Double = 0.0,
        var h1BosEpoch: Long = 0L,
        var oppositeObLow: Double = 0.0,
        var oppositeObHigh: Double = 0.0,
        var oppositeObOriginEpoch: Long = 0L,
        var oppositeFvgLow: Double = 0.0,
        var oppositeFvgHigh: Double = 0.0,
        var oppositeFvgEpoch: Long = 0L,
        var oppositeMitigationEpoch: Long = 0L,
        var oppositeMitigationPrice: Double = 0.0,
        var deliveryEpoch: Long = 0L,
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
        var entryObDeadlineEpoch: Long = 0L,
        var entryObRelocated: Boolean = false,
        var m15ObTouched: Boolean = false,
        var m15ObTouchEpoch: Long = 0L,
        var m15ObTouchPrice: Double = 0.0,
        var m15ObRearmRequired: Boolean = false,
        var h1ObRearmRequired: Boolean = false,
        var m15FirstTriggerEpoch: Long = 0L,
        var m15FirstTriggerClose: Double = 0.0,
        var m15ConfirmationEpoch: Long = 0L,
        var m15ConfirmationClose: Double = 0.0,
        var poiInducementPrice: Double = 0.0,
        var poiInducementEpoch: Long = 0L,
        var poiInducementSweptEpoch: Long = 0L,
        var poiFvgLow: Double = 0.0,
        var poiFvgHigh: Double = 0.0,
        var poiFvgEpoch: Long = 0L,
        var poiGoldenOverlap: Boolean = false,
        var poiOpposingZoneDistancePct: Double = 0.0,
        var m15ExpiredIdentifiedEpoch: Long = 0L,
        var chochEpoch: Long = 0L,
        var chochPrice: Double = 0.0,
        var chochClosePrice: Double = 0.0,
        var entryPrice: Double = 0.0,
        var entryEpoch: Long = 0L,
        var consumed: Boolean = false,
        var invalidated: Boolean = false
    )

    private data class PoiAttempt(
        val touchCandle: DerivApiClient.Candle,
        val pinkCandle: DerivApiClient.Candle,
        val identifiedEpoch: Long,
        val deadlineEpoch: Long,
        val relocated: Boolean,
        val inducementPrice: Double,
        val inducementEpoch: Long,
        val inducementSweptEpoch: Long,
        val fvgLow: Double,
        val fvgHigh: Double,
        val fvgEpoch: Long,
        val firstTriggerCandle: DerivApiClient.Candle?,
        val triggerCandle: DerivApiClient.Candle?
    )

    private data class ObFvgZone(
        val direction: String,
        val low: Double,
        val high: Double,
        val originEpoch: Long,
        val fvgLow: Double,
        val fvgHigh: Double,
        val fvgEpoch: Long
    )

    private val leg2ZonesByIndex = ConcurrentHashMap<String, List<ObFvgZone>>()
    private val leg2ZoneDayByIndex = ConcurrentHashMap<String, Long>()

    data class LiquiditySweepState(
        val direction: String,
        val level: Double,
        val sweepEpoch: Long,
        var extremePrice: Double = 0.0,
        var chochPrice: Double = 0.0,
        var chochEpoch: Long = 0L,
        var status: String = "WAITING H1 CHoCH"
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
        var continuationBasketActive: Boolean = false,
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
        var setupKey: String = "",
        var contractType: String = "",
        var durationSeconds: Long = 0L,
        var reentryAnchorEpoch: Long = 0L,
        var reentryCount: Int = 0,
        var reentryTriggered: Boolean = false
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
        directionLockStatus.clear()
        directionLockStatusUntil.clear()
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
                evaluateLeg2Entries(sym)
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
        leg2ZonesByIndex.clear()
        leg2ZoneDayByIndex.clear()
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

        override fun onPlannedSessionRefresh() {
                updateNotificationText("Refreshing Deriv session...")
                activityCallback?.onPlannedSessionRefresh()
            }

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
                    indexes.forEach { sym ->
                        evaluateLeg2Entries(sym)
                        latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
                    }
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
                if (autoTradingEnabled && accountConnected) {
                    indexes.forEach { sym -> evaluateLeg2Entries(sym) }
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
                val wasConnected = accountConnected
                accountConnected = false
                subscribedContracts.clear()
                updateNotificationText("Disconnected · Auto-reconnect active")
                if (wasConnected) {
                    postSystemNotification(
                        page = "Accounts",
                        title = "Deriv account disconnected",
                        body = "Connection lost ($executionMode). Auto-reconnect active.",
                        notifId = (System.currentTimeMillis() % 90000L).toInt() + 7600,
                        vibrate = false
                    )
                }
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
        val ob = (if (direction == "RISE") bullishOrderBlocks[symbol] else bearishOrderBlocks[symbol])
            ?.takeIf { isValidH1OrderBlock(it, System.currentTimeMillis() / 1000L) }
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
        val executionReady = ob != null && m15ExecutionReady(ob, nowSec)
        val executionWindowEndsEpoch = if (ob != null && hasValidM15OrderBlock(ob)) {
            m15ExecutionDeadlineEpoch(ob)
        } else 0L
        return JSONObject()
            .put("direction", direction)
            .put("setup_mode", ob?.setupMode ?: "REVERSAL")
            .put("opposite_ob_low", ob?.oppositeObLow ?: 0.0)
            .put("opposite_ob_high", ob?.oppositeObHigh ?: 0.0)
            .put("opposite_ob_origin_epoch", ob?.oppositeObOriginEpoch ?: 0L)
            .put("opposite_fvg_low", ob?.oppositeFvgLow ?: 0.0)
            .put("opposite_fvg_high", ob?.oppositeFvgHigh ?: 0.0)
            .put("opposite_fvg_epoch", ob?.oppositeFvgEpoch ?: 0L)
            .put("opposite_mitigation_epoch", ob?.oppositeMitigationEpoch ?: 0L)
            .put("opposite_mitigation_price", ob?.oppositeMitigationPrice ?: 0.0)
            .put("delivery_epoch", ob?.deliveryEpoch ?: 0L)
            .put("running", running)
            .put("stage1", running || ob != null || (sweepLevel > 0.0 && sweepEpoch > 0L))
            .put("stage2", running || ob != null || (chochLevel > 0.0 && chochEpoch > 0L))
            .put("stage3", running || ob != null)
            .put("stage4", running || (ob != null && (poiEpisodeActive(symbol, ob, nowSec) || hasValidM15OrderBlock(ob))))
            .put("stage5", running || (ob != null && hasValidM15OrderBlock(ob) && !m15ExecutionMissed(ob, nowSec)))
            .put("stage6", running || executionReady)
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
            .put("m15_ob_low", ob?.entryObLow ?: 0.0)
            .put("m15_ob_high", ob?.entryObHigh ?: 0.0)
            .put("m15_ob_epoch", ob?.entryObEpoch ?: 0L)
            .put("m15_ob_identified_epoch", ob?.entryObIdentifiedEpoch ?: 0L)
            .put("m15_ob_deadline_epoch", ob?.let { m15TriggerDeadlineEpoch(it) } ?: 0L)
            .put("m15_ob_relocated", ob?.entryObRelocated ?: false)
            .put("m15_ob_touched", ob?.m15ObTouched ?: false)
            .put("m15_ob_touch_epoch", ob?.m15ObTouchEpoch ?: 0L)
            .put("h1_touch_candle_end_epoch", ob?.let { h1TouchCandleEndEpoch(it) } ?: 0L)
            .put("h1_ob_rearm_required", ob?.h1ObRearmRequired ?: false)
            .put("m15_first_trigger_epoch", ob?.m15FirstTriggerEpoch ?: 0L)
            .put("m15_first_trigger_close", ob?.m15FirstTriggerClose ?: 0.0)
            .put("m15_confirmation_epoch", ob?.m15ConfirmationEpoch ?: 0L)
            .put("m15_confirmation_close", ob?.m15ConfirmationClose ?: 0.0)
            .put("poi_inducement_price", ob?.poiInducementPrice ?: 0.0)
            .put("poi_inducement_epoch", ob?.poiInducementEpoch ?: 0L)
            .put("poi_inducement_swept_epoch", ob?.poiInducementSweptEpoch ?: 0L)
            .put("poi_fvg_low", ob?.poiFvgLow ?: 0.0)
            .put("poi_fvg_high", ob?.poiFvgHigh ?: 0.0)
            .put("poi_fvg_epoch", ob?.poiFvgEpoch ?: 0L)
            .put("poi_golden_overlap", ob?.poiGoldenOverlap ?: false)
            .put("poi_opposing_zone_distance_pct", ob?.poiOpposingZoneDistancePct ?: 0.0)
            .put("execution_ready", executionReady)
            .put("execution_window_ends_epoch", executionWindowEndsEpoch)
            .put(
                "execution_text",
                when {
                    running -> "RUNNING (${runningPos?.stake ?: 0.0} $accountCurrency)"
                    executionReady && !autoTradingEnabled -> "POI TRIGGER CONFIRMED · READY · AUTO OFF · EXECUTE WITHIN 15M GRACE"
                    executionReady -> "POI TRIGGER CONFIRMED · READY TO EXECUTE · 15M GRACE OPEN"
                    ob != null && m15ExecutionMissed(ob, nowSec) -> "POI TRIGGER CONFIRMED · EXECUTION MISSED · RELEASED"
                    ob != null && hasValidM15OrderBlock(ob) && ob.m15ConfirmationEpoch > 0L -> "POI TRIGGER CONFIRMED · EXECUTION NOT READY"
                    ob != null && hasValidM15OrderBlock(ob) && ob.m15FirstTriggerEpoch > 0L -> "FIRST PINK TRIGGER CONFIRMED · EXECUTION NOT READY"
                    ob != null && hasValidM15OrderBlock(ob) -> "WAITING FIRST 15M TAP OF PINK OB + CLOSE BEYOND IT WITHIN 180M"
                    ob != null && poiEpisodeActive(symbol, ob, nowSec) -> "H1 FVG MITIGATED · WAITING PINK 15M OB IDENTIFICATION"
                    ob != null && poiMustLeaveFirst(symbol, ob, nowSec) -> "WAITING PRICE TO LEAVE AND RETURN TO H1 FVG"
                    ob != null && ob.touched -> "WAITING PRICE TO RETURN TO H1 FVG"
                    ob != null -> "OB + FVG · WAITING PRICE TO MITIGATE H1 FVG"
                    else -> "WAITING"
                }
            )
    }

    private fun activeOrderBlocksJson(symbol: String): JSONArray {
        val out = JSONArray()
        activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, System.currentTimeMillis() / 1000L) }
            .sortedByDescending { it.identifiedEpoch }
            .forEach { ob ->
                out.put(
                    JSONObject()
                        .put("direction", ob.direction)
                        .put("setup_mode", ob.setupMode)
                        .put("opposite_ob_low", ob.oppositeObLow)
                        .put("opposite_ob_high", ob.oppositeObHigh)
                        .put("opposite_ob_origin_epoch", ob.oppositeObOriginEpoch)
                        .put("opposite_fvg_low", ob.oppositeFvgLow)
                        .put("opposite_fvg_high", ob.oppositeFvgHigh)
                        .put("opposite_fvg_epoch", ob.oppositeFvgEpoch)
                        .put("opposite_mitigation_epoch", ob.oppositeMitigationEpoch)
                        .put("opposite_mitigation_price", ob.oppositeMitigationPrice)
                        .put("delivery_epoch", ob.deliveryEpoch)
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
                        .put("m15_ob_low", ob.entryObLow)
                        .put("m15_ob_high", ob.entryObHigh)
                        .put("m15_ob_epoch", ob.entryObEpoch)
                        .put("m15_ob_identified_epoch", ob.entryObIdentifiedEpoch)
                        .put("m15_ob_deadline_epoch", m15TriggerDeadlineEpoch(ob))
                        .put("m15_ob_relocated", ob.entryObRelocated)
                        .put("m15_ob_touched", ob.m15ObTouched)
                        .put("m15_ob_touch_epoch", ob.m15ObTouchEpoch)
                        .put("h1_touch_candle_end_epoch", h1TouchCandleEndEpoch(ob))
                        .put("h1_ob_rearm_required", ob.h1ObRearmRequired)
                        .put("m15_first_trigger_epoch", ob.m15FirstTriggerEpoch)
                        .put("m15_first_trigger_close", ob.m15FirstTriggerClose)
                        .put("m15_confirmation_epoch", ob.m15ConfirmationEpoch)
                        .put("m15_confirmation_close", ob.m15ConfirmationClose)
                        .put("poi_inducement_price", ob.poiInducementPrice)
                        .put("poi_inducement_epoch", ob.poiInducementEpoch)
                        .put("poi_inducement_swept_epoch", ob.poiInducementSweptEpoch)
                        .put("poi_fvg_low", ob.poiFvgLow)
                        .put("poi_fvg_high", ob.poiFvgHigh)
                        .put("poi_fvg_epoch", ob.poiFvgEpoch)
                        .put("poi_golden_overlap", ob.poiGoldenOverlap)
                        .put("poi_opposing_zone_distance_pct", ob.poiOpposingZoneDistancePct)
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
                        .put("weak_rejected_status", weakRejectedStatus[symbol] ?: "")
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
                            .put("peak_profit_recorded", p.peakProfitRecorded)
                            .put("trailing_stop_percent", p.trailingStopPercent)
                            .put("basket_close_pending", p.basketClosePending)
                            .put("basket_close_at_market", p.basketCloseAtMarket)
                            .put("basket_net_percent", p.basketNetPercent)
                            .put("basket_peak_percent", p.basketPeakPercent)
                            .put("basket_stop_percent", p.basketStopPercent)
                .put("continuation_basket_active", p.continuationBasketActive)
                            .put("trailing_close_attempts", p.trailingCloseAttempts)
                            .put("last_sell_error", p.lastSellError)
                            .put("audit_stage1", p.auditStage1Text)
                            .put("audit_stage2", p.auditStage2Text)
                            .put("audit_stage3", p.auditStage3Text)
                            .put("audit_stage4", p.auditStage4Text)
                            .put("audit_stage5", p.auditStage5Text)
                            .put("audit_stage6", p.auditStage6Text)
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
                    .put("last_weak_rejection_status", lastWeakRejectionStatus)
                    .put("pipelines", pipelinesJson())
                    .put("published_at", System.currentTimeMillis() / 1000L)
                val body = "action=publish&status_json=" +
                    URLEncoder.encode(status.toString(), "UTF-8")
                val conn = URL("https://volatilitiesindicator.org.za/engine-api.php")
                    .openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val responseCode = conn.responseCode
                val responseText = try {
                    val stream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
                    stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
                } catch (_: Throwable) { "" }
                conn.disconnect()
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
        val conn = URL("https://volatilitiesindicator.org.za/engine-api.php")
            .openConnection() as HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = try {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            } catch (_: Throwable) { "" }
            code to text
        } finally {
            conn.disconnect()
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
                if (position.contractId > 0L || position.status == "BUYING" ||
                    position.status == "OPEN" || position.status == "CLOSING" ||
                    position.status == "CLOSED"
                ) return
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
                    recordDirectionLockIfBasketClosed(position)
                    maybeImmediateReentryAfterQuickClose(position)
                    savePositions()
                    return
                }
                if (proposalId.isBlank() || proposalObj == null) {
                    position.status = "ERROR: Proposal failed"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
                    savePositions()
                    return
                }
                val isEndsOutside = position.role == "ENDS_OUTSIDE" || position.direction == "ENDS OUTSIDE"
                val isTouchContract = position.contractType == "ONETOUCH"
                val isRiseFallContract = position.contractType == "CALL" || position.contractType == "PUT"
                if (isRiseFallContract) {
                    position.trailingCloseAttempts = 0
                    position.trailingCloseFloorPrice = 0.0
                    if (!position.auditStage6Text.contains("RISE/FALL CONTRACT")) {
                        val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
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
                        val retryDuration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: 21600L)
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
                            if (!position.auditStage6Text.contains("ENDS OUTSIDE BARRIERS")) {
                                position.auditStage6Text =
                                    (position.auditStage6Text + " · ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)").trim(' ', '·')
                            }
                            retryProposal.put("contract_type", "EXPIRYMISS")
                                .put("barrier", bHigh)
                                .put("barrier2", bLow)
                        } else {
                            val touchBarrier = if (position.direction == "RISE") bHigh else bLow
                            val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
                            if (!position.auditStage6Text.contains("TOUCH BARRIER")) {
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
                    savePositions()
                }
            }
            "buy" -> {
                if (localId == null) return
                pendingRequests.remove(reqId)
                val buy = json.optJSONObject("buy") ?: return
                val position = positions[localId] ?: return
                val boughtContractId = buy.optLong("contract_id", 0L)
                if (position.contractId > 0L && boughtContractId > 0L &&
                    boughtContractId != position.contractId
                ) {
                    val duplicate = Position(
                        "DERIV-$boughtContractId", position.symbol, position.direction,
                        "EXISTING", position.stake
                    ).apply {
                        contractType = position.contractType
                        contractId = boughtContractId
                        initialStake = position.stake
                        expiryEpoch = position.expiryEpoch
                        openedAtEpoch = buy.optLong(
                            "purchase_time", System.currentTimeMillis() / 1000L
                        )
                        executionEpoch = openedAtEpoch
                        status = "OPEN"
                        basketClosePending = true
                        basketCloseAtMarket = true
                    }
                    positions[duplicate.localId] = duplicate
                    subscribePosition(boughtContractId)
                    savePositions()
                    return
                }
                position.contractId = boughtContractId
                if (position.contractId <= 0L) {
                    position.status = "ERROR: Buy failed"
                    position.closedAt = System.currentTimeMillis() / 1000L
                    position.canSell = false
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
                if (position.role == "ORIGINAL" && position.reentryAnchorEpoch <= 0L) {
                    position.reentryAnchorEpoch = position.executionEpoch
                }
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
                    recordDirectionLockIfBasketClosed(closingPosition)
                    notifyTradeClosed(closingPosition)
                    maybeImmediateReentryAfterQuickClose(closingPosition)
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
                }.forEach {
                    it.status = "ERROR: Buy never confirmed by Deriv"
                    it.closedAt = nowSec2
                    it.canSell = false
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
            recordDirectionLockIfBasketClosed(position)
            notifyTradeClosed(position)
            maybeImmediateReentryAfterQuickClose(position)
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
    
    // Agreed Touch protection:
    //   ORIGINAL stake 1% of daily capital, duration 6 hours, no stop loss.
    //   Early floor arms at ORIGINAL peak +5%: floor is peak - 5,
    //   capped at +30%. It closes the ORIGINAL before scale opens.
    //   One SCALE stake 1% of daily capital, opened only when ORIGINAL
    //   reaches +50%, expires with the ORIGINAL. Maximum planned
    //   exposure is 2% for a new basket.
    //   Basket protection arms at +50% and protects +30% combined
    //   profit on one original stake. The basket floor then trails
    //   20 points below basket peak: +60% peak protects +40%, +70%
    //   protects +50%, +80% protects +60%. At +85% basket peak it
    //   protects +85%, then +95%, +105%, and every further +10%
    //   reached. If basket profit falls to the floor, both legs close.
    // Leg 2 and Leg 3 are independent: protection arms at +50%.
    // Leg 2 floor is peak - 30. Leg 3 floor is peak - 10.
    // Both close at +92%. They never close with the Leg 1 basket.
    // Legacy Ends Outside positions keep their previous stepped protection;
    // no new Ends Outside position is created by this rule.
    private fun trailingActivationPercent(role: String, isEndsOutside: Boolean = false): Double =
        when {
            isEndsOutside -> 30.0
            role == "ORIGINAL" -> 5.0
            else -> 50.0
        }

    private fun trailingProtectionPercent(peakPercent: Double, role: String = "ORIGINAL", isEndsOutside: Boolean = false): Double {
        if (!peakPercent.isFinite()) return 0.0
        if (isEndsOutside) {
            if (peakPercent < 30.0) return 0.0
            val completedSteps = floor((peakPercent - 30.0) / 10.0).toInt().coerceAtLeast(0)
            return 20.0 + (completedSteps * 10.0)
        }
        if (role.startsWith("LEG_2")) {
            return if (peakPercent < 50.0) 0.0 else peakPercent - 30.0
        }
        if (role.startsWith("LEG_3")) {
            return if (peakPercent < 50.0) 0.0 else peakPercent - 10.0
        }
        if (role != "ORIGINAL" || peakPercent < 5.0) return 0.0
        return minOf(30.0, peakPercent - 5.0)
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
                    sibling.status != "CLOSED" &&
                    !sibling.status.startsWith("ERROR") && (
                        (sibling.originalId == parentOriginalId &&
                            sibling.role.startsWith("SCALE_")) ||
                        ((sibling.role.startsWith("SCALE_") ||
                            sibling.role.startsWith("RELAY_") ||
                            sibling.role == "EXISTING") &&
                            sibling.symbol == original.symbol &&
                            sibling.direction == original.direction &&
                            sibling.expiryEpoch > 0L && original.expiryEpoch > 0L &&
                            kotlin.math.abs(sibling.expiryEpoch - original.expiryEpoch) <= 60L)
                    )
            }
            .sortedBy { it.role }
            .forEach { requestBasketLegClose(it) }
    }

    // Combined basket protection: net percent is original + scale profit
    // divided by one original stake. It arms when basket profit reaches
    // +50% and protects +30%. The floor trails 20 points below basket
    // peak until +85%, where it protects +85%, then +95%, +105%, and so
    // on. If basket profit falls to the floor, both legs close. Before
    // scale opens, the ORIGINAL early floor arms at peak +5%.
    private fun evaluateBasketNetProtection(original: Position): Boolean {
        if (original.role != "ORIGINAL" || isEndsOutsidePosition(original) ||
            (!original.continuationBasketActive &&
                (original.status != "OPEN" || original.basketClosePending))
        ) return original.basketClosePending && !original.continuationBasketActive

        val parentOriginalId = original.originalId.ifBlank { original.localId }
        val legs = positions.values.filter { sibling ->
            sibling.localId != original.localId &&
                sibling.originalId == parentOriginalId &&
                sibling.role.startsWith("SCALE_") &&
                !sibling.status.startsWith("ERROR") &&
                (sibling.contractId > 0L || sibling.status == "CLOSED")
        }
        if (original.continuationBasketActive && legs.isNotEmpty() &&
            legs.none { it.status != "CLOSED" && !it.status.startsWith("ERROR") }
        ) {
            original.continuationBasketActive = false
            savePositions()
            return false
        }

        val baseStake = original.initialStake.takeIf { it > 0.0 && it.isFinite() }
            ?: original.stake.takeIf { it > 0.0 && it.isFinite() }
            ?: return false
        val basketProfit = original.profit + legs.sumOf { it.profit }
        val basketNetPercent = (basketProfit / baseStake) * 100.0
        if (!basketNetPercent.isFinite()) return false

        val oldPeakPercent = original.basketPeakPercent
        val oldStopPercent = original.basketStopPercent
        original.basketNetPercent = basketNetPercent
        if (legs.isEmpty() && original.trailingPeakPercent > original.basketPeakPercent) {
            original.basketPeakPercent = original.trailingPeakPercent
        }
        if (basketNetPercent > original.basketPeakPercent) {
            original.basketPeakPercent = basketNetPercent
        }
        original.basketStopPercent = when {
            original.basketPeakPercent >= 85.0 ->
                85.0 + floor((original.basketPeakPercent - 85.0) / 10.0) * 10.0
            original.basketPeakPercent >= 50.0 ->
                floor(original.basketPeakPercent - 20.0)
            else -> 0.0
        }

        if (original.basketPeakPercent < 50.0 ||
            basketNetPercent > original.basketStopPercent
        ) {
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
        original.continuationBasketActive = false
        original.basketClosePending = true
        original.basketCloseAtMarket = true
        closePyramidBasket(original)
        if (original.canSell && !original.trailingClosePending) {
            requestPositionClose(original, 0.0)
        }
        savePositions()
        return true
    }

    private fun evaluateProfitPyramiding(position: Position, currentPercent: Double, nowEpoch: Long) {
        if (position.role != "ORIGINAL" || position.status != "OPEN" || !autoTradingEnabled || !accountConnected) return
        if (!position.canSell && position.openedAtEpoch > 0L && nowEpoch - position.openedAtEpoch > 120L) return
        val pyramidDurationSeconds = if (position.expiryEpoch > nowEpoch) position.expiryEpoch - nowEpoch else 0L
        if (position.expiryEpoch > 0L && pyramidDurationSeconds < 900L) return
        if (!currentPercent.isFinite() || position.basketClosePending) return
        if (!canOpenNewTradeByPolicy()) return
        val baseStake = roundStake(if (dailyCapital > 0.0) dailyCapital * 0.01 else position.initialStake)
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

        // Transition guard: a setup already carrying legacy RELAY legs
        // does not receive new SCALE legs after upgrading. Those relay
        // legs finish under their own trailing floors; new setups use
        // SCALE_IN only.
        val hasLegacyRelayLeg = positions.values.any { sibling ->
            sibling.originalId == parentOriginalId &&
                sibling.localId != position.localId &&
                sibling.role.startsWith("RELAY_") &&
                !sibling.status.startsWith("ERROR")
        }
        if (hasLegacyRelayLeg) return

        // Hard cap: maximum one scale-in leg per setup, including any leg
        // already opened under a previous ladder.
        val existingPyramidRoles = positions.values
            .filter { sibling ->
                sibling.originalId == parentOriginalId &&
                    sibling.role.startsWith("SCALE_") &&
                    !sibling.status.startsWith("ERROR")
            }
            .map { it.role }
            .toSet()
        var pyramidCount = existingPyramidRoles.size
        if (pyramidCount >= 1) return

        // One scale-in leg at 1% of daily capital: opened only when
        // ORIGINAL reaches +50%. Basket protection arms at +30%.
        // scale30Triggered is the legacy persisted field name for the one
        // scale trigger; existing SCALE_30 legs also block a second scale.
        val legs = listOf(
            Triple(50.0, "SCALE_50", position.scale30Triggered)
        )
        for ((triggerPct, role, alreadyTriggered) in legs) {
            if (currentPercent < triggerPct) continue
            val existingLeg = role in existingPyramidRoles
            if (alreadyTriggered || existingLeg) {
                position.scale30Triggered = true
                continue
            }
            if (pyramidCount >= 1) continue
            if (existingPyramidRoles.isNotEmpty()) continue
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
                position.scale30Triggered = true
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == role }?.apply {
                    direction = lockedDirection
                    originalSignalDirection = lockedDirection
                    auditStage1Text = "PYRAMID SCALE-IN (+${triggerPct.toInt()}% PROFIT TRIGGERED ON ORIGINAL · EXPIRES WITH ORIGINAL)"
                    auditStage2Text = position.auditStage1Text
                    auditStage3Text = position.auditStage3Text
                    auditStage4Text = position.auditStage4Text
                    auditStage5Text = position.auditStage5Text
                    auditStage6Text = position.auditStage6Text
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
        val isLeg2 = position.role.startsWith("LEG_2")
        val isLeg3 = position.role.startsWith("LEG_3")
        val isIndependentLeg = isLeg2 || isLeg3
        val hardTpTriggerPct = if (isIndependentLeg) 92.0 else 57.0
        val hardTpFloorPct = if (isIndependentLeg) 92.0 else 54.0
        val wasActivated = position.trailingActivated
        val oldPeakPercent = position.trailingPeakPercent
        val oldStopPercent = position.trailingStopPercent
        val peakPercent = maxOf(position.trailingPeakPercent, currentPercent)
        if (!position.peakProfitRecorded || peakPercent > position.trailingPeakPercent) {
            position.trailingPeakPercent = peakPercent
            position.peakProfitRecorded = true
        }

        // Record peak and floor even when the contract is not sellable yet.
        // Otherwise a profit peak and reversal before sell becomes
        // available would lose the protection that was already earned.
        val earlyFloorApplies = !isEndsOutside && position.role == "ORIGINAL"
        val legFloorApplies = !isEndsOutside && isIndependentLeg
        if ((isEndsOutside || earlyFloorApplies || legFloorApplies) &&
            peakPercent >= trailingActivationPercent(position.role, isEndsOutside)
        ) {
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
            position.trailingStopPercent = trailingProtectionPercent(
                position.trailingPeakPercent,
                position.role,
                isEndsOutside
            )
        } else if (!isEndsOutside) {
            // No individual floor for SCALE, no ORIGINAL early floor
            // before peak +5%, and no Leg 2/Leg 3 floor before peak +50%.
            // There is no stop loss below those peaks.
            position.trailingActivated = false
            position.trailingStopPercent = 0.0
        }

        val hardExit = (isEndsOutside || isIndependentLeg) &&
            peakPercent >= hardTpTriggerPct && position.profit > 0.0
        if (hardExit) {
            position.trailingActivated = true
            position.trailingPeakPercent = peakPercent
            position.trailingStopPercent = hardTpFloorPct
        }
        val endsOutsideFloorExit = isEndsOutside && position.trailingActivated &&
            peakPercent >= trailingActivationPercent(position.role, isEndsOutside) &&
            currentPercent <= position.trailingStopPercent &&
            currentPercent < peakPercent
        val earlyFloorExit = earlyFloorApplies && !position.scale30Triggered &&
            position.trailingActivated && peakPercent >= 5.0 &&
            currentPercent <= position.trailingStopPercent &&
            currentPercent < peakPercent
        val legFloorExit = legFloorApplies && position.trailingActivated &&
            peakPercent >= 50.0 &&
            currentPercent <= position.trailingStopPercent &&
            currentPercent < peakPercent
        val floorExit = endsOutsideFloorExit || earlyFloorExit || legFloorExit

        val basketOriginal = when {
            position.role == "ORIGINAL" -> position
            position.role.startsWith("SCALE_") -> positions.values.firstOrNull { candidate ->
                candidate.role == "ORIGINAL" &&
                    candidate.originalId.ifBlank { candidate.localId } == position.originalId
            }
            else -> null
        }

        // Combined protection is evaluated on both original and scale
        // contract updates, because either leg's profit can move the
        // combined net through its protected level.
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
            if (!isEndsOutside && floorExit && !isIndependentLeg) {
                // If a Leg 1 basket leg closes on its individual floor,
                // the other basket leg closes too. Leg 2/Leg 3 do not.
                if (position.role == "ORIGINAL") {
                    closePyramidBasket(position)
                } else if (position.role.startsWith("SCALE_")) {
                    basketOriginal?.let { original ->
                        requestBasketLegClose(original)
                        closePyramidBasket(original)
                    }
                }
            }
        }

        // The scale-in is a new contract, so do not block it merely
        // because the original is not yet valid to sell. It is blocked
        // once an exit has latched.
        if (!position.basketClosePending &&
            position.profit > 0.0 &&
            position.role == "ORIGINAL"
        ) {
            evaluateProfitPyramiding(position, currentPercent, nowEpoch)
        }

        if (!position.basketClosePending) {
            if (position.trailingActivated != wasActivated ||
                position.trailingPeakPercent != oldPeakPercent ||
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
            position.trailingStopPercent <= 0.0
        // The close triggers at the protected floor. Allow only 0.5 point of
        // sell-price tolerance for movement while the request is in flight;
        // the old 2-point tolerance surrendered too much of the floor.
        val protectedFloorPercent = if (hardExit) {
            hardTpFloorPct
        } else {
            (position.trailingStopPercent - 0.5).coerceAtLeast(0.0)
        }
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

    private fun priceInZone(price: Double, low: Double, high: Double): Boolean {
        if (!price.isFinite() || low <= 0.0 || high <= low) return false
        val buffer = ((high - low) * 0.05).coerceAtLeast(0.0)
        return price >= low - buffer && price <= high + buffer
    }

    private fun candleOverlapsZone(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean {
        if (low <= 0.0 || high <= low) return false
        val buffer = ((high - low) * 0.05).coerceAtLeast(0.0)
        return candle.high >= low - buffer && candle.low <= high + buffer
    }

    private fun orderBlockKey(ob: OrderBlockState): String =
        "${ob.direction}|REVERSAL|${ob.h1SweepEpoch}"

    private fun volatilityForSymbol(symbol: String): Double = when (symbol) {
        "R_10", "1HZ10V" -> 10.0
        "1HZ15V" -> 15.0
        "R_25", "1HZ25V" -> 25.0
        "1HZ30V" -> 30.0
        "R_50", "1HZ50V" -> 50.0
        "R_75", "1HZ75V" -> 75.0
        "1HZ90V" -> 90.0
        "R_100", "1HZ100V" -> 100.0
        else -> 0.0
    }

    private fun hasQualifyingH1Fvg(ob: OrderBlockState): Boolean {
        val obWidth = ob.high - ob.low
        val fvgWidth = ob.poiFvgHigh - ob.poiFvgLow
        if (obWidth <= 0.0 || ob.poiFvgLow <= 0.0 || fvgWidth < obWidth * 0.10 ||
            ob.poiFvgEpoch <= 0L
        ) return false
        return if (ob.direction == "RISE") {
            ob.poiFvgLow <= ob.high && ob.poiFvgHigh >= ob.low
        } else {
            ob.poiFvgHigh >= ob.low && ob.poiFvgLow <= ob.high
        }
    }

    private fun isValidH1OrderBlock(ob: OrderBlockState, nowSec: Long): Boolean {
        if (ob.consumed || ob.invalidated ||
            (ob.direction != "RISE" && ob.direction != "FALL") ||
            ob.low <= 0.0 || ob.high <= ob.low || !hasQualifyingH1Fvg(ob) ||
            ob.marketStructure.contains("CONTINUATION") ||
            nowSec - ob.identifiedEpoch !in 0L..activeSetupWindowSec
        ) return false
        return ob.setupMode == "REVERSAL" &&
            ob.h1SweepEpoch > 0L &&
            ob.h1ChochEpoch > ob.h1SweepEpoch &&
            ob.identifiedEpoch >= ob.h1ChochEpoch
    }

    private fun h1TouchCandleEndEpoch(ob: OrderBlockState): Long {
        return if (ob.touchedEpoch > 0L) (ob.touchedEpoch / 3600L) * 3600L + 3600L else 0L
    }

    private fun clearM15OrderBlock(ob: OrderBlockState, rememberExpired: Boolean = false) {
        if (rememberExpired && ob.entryObIdentifiedEpoch > 0L) {
            ob.m15ExpiredIdentifiedEpoch = maxOf(ob.m15ExpiredIdentifiedEpoch, ob.entryObIdentifiedEpoch)
        }
        ob.entryObLow = 0.0
        ob.entryObHigh = 0.0
        ob.entryObEpoch = 0L
        ob.entryObIdentifiedEpoch = 0L
        ob.entryObDeadlineEpoch = 0L
        ob.entryObRelocated = false
        ob.m15ObTouched = false
        ob.m15ObTouchEpoch = 0L
        ob.m15ObTouchPrice = 0.0
        ob.m15ObRearmRequired = false
        ob.m15FirstTriggerEpoch = 0L
        ob.m15FirstTriggerClose = 0.0
        ob.m15ConfirmationEpoch = 0L
        ob.m15ConfirmationClose = 0.0
        ob.poiInducementPrice = 0.0
        ob.poiInducementEpoch = 0L
        ob.poiInducementSweptEpoch = 0L
        ob.poiGoldenOverlap = false
        ob.poiOpposingZoneDistancePct = 0.0
    }

    private fun poiGoldenOverlap(ob: OrderBlockState): Boolean {
        val sweep = ob.h1SweepPrice
        val choch = ob.h1ChochPrice
        if (sweep <= 0.0 || choch <= 0.0 || sweep == choch) return false
        val range = kotlin.math.abs(sweep - choch)
        val goldenLow: Double
        val goldenHigh: Double
        if (ob.direction == "RISE") {
            goldenLow = choch - range * 0.8
            goldenHigh = choch - range * 0.618
        } else {
            goldenLow = choch + range * 0.618
            goldenHigh = choch + range * 0.8
        }
        return ob.high >= goldenLow && ob.low <= goldenHigh
    }

    private fun poiOpposingZoneDistancePct(
        symbol: String,
        ob: OrderBlockState,
        referencePrice: Double
    ): Double {
        if (referencePrice <= 0.0) return 0.0
        val nowSec = System.currentTimeMillis() / 1000L
        val distances = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { it !== ob && it.direction != ob.direction && isValidH1OrderBlock(it, nowSec) }
            .mapNotNull { other ->
                val distance = if (ob.direction == "RISE") {
                    other.low - referencePrice
                } else {
                    referencePrice - other.high
                }
                distance.takeIf { it > 0.0 }
            }
        val nearest = distances.minOrNull() ?: return 0.0
        return nearest / referencePrice * 100.0
    }

    private fun m15TriggerDeadlineEpoch(ob: OrderBlockState): Long {
        return if (ob.entryObDeadlineEpoch > 0L) {
            ob.entryObDeadlineEpoch
        } else {
            ob.entryObIdentifiedEpoch + m15ObWindowSec
        }
    }

    private fun hasValidM15OrderBlock(ob: OrderBlockState): Boolean {
        val h1End = h1TouchCandleEndEpoch(ob)
        return ob.touched && h1End > 0L && !ob.h1ObRearmRequired &&
            ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow &&
            ob.entryObEpoch >= (ob.touchedEpoch / 900L) * 900L &&
            ob.entryObIdentifiedEpoch == ob.entryObEpoch + 900L &&
            m15TriggerDeadlineEpoch(ob) >= ob.entryObIdentifiedEpoch &&
            ob.poiInducementPrice > 0.0 && ob.poiInducementEpoch > 0L
    }

    private fun m15ExecutionDeadlineEpoch(ob: OrderBlockState): Long {
        return if (ob.m15ConfirmationEpoch > 0L) {
            ob.m15ConfirmationEpoch + m15ExecutionGraceSec
        } else {
            m15TriggerDeadlineEpoch(ob)
        }
    }

    private fun m15ExecutionMissed(ob: OrderBlockState, nowSec: Long): Boolean =
        hasValidM15OrderBlock(ob) && ob.m15ConfirmationEpoch > 0L &&
            nowSec > m15ExecutionDeadlineEpoch(ob)

    private fun lastClosedTradeEpoch(symbol: String, direction: String): Long {
        return positions.values
            .filter { it.symbol == symbol && it.direction == direction && it.status == "CLOSED" }
            .maxOfOrNull { maxOf(it.closedAt, it.executionEpoch) } ?: 0L
    }

    private fun directionLockKey(symbol: String, direction: String): String =
        "direction_lock_until_${symbol}_$direction"

    private fun basketParentId(position: Position): String =
        position.originalId.ifBlank { position.localId }

    private fun isBasketLeg(position: Position): Boolean =
        position.role == "ORIGINAL" || position.role.startsWith("SCALE_")

    private fun recordDirectionLockIfBasketClosed(position: Position) {
        if (!isBasketLeg(position)) return
        val direction = lockedSetupDirection(position) ?: return
        val parentId = basketParentId(position)
        val siblings = positions.values.filter { sibling ->
            sibling.symbol == position.symbol &&
                basketParentId(sibling) == parentId &&
                isBasketLeg(sibling) &&
                !sibling.status.startsWith("ERROR")
        }
        if (siblings.isEmpty() || siblings.any { it.status != "CLOSED" }) return
        val basketClosedAt = siblings
            .filter { it.contractId > 0L }
            .maxOfOrNull { it.closedAt } ?: return
        if (basketClosedAt <= 0L) return
        val lockUntil = basketClosedAt + sameDirectionLockSec
        val key = directionLockKey(position.symbol, direction)
        if (lockUntil > tradePrefs.getLong(key, 0L)) {
            tradePrefs.edit().putLong(key, lockUntil).commit()
        }
    }

    private fun maybeImmediateReentryAfterQuickClose(closedPosition: Position) {
        val parentId = basketParentId(closedPosition)
        val original = if (closedPosition.role == "ORIGINAL") {
            closedPosition
        } else {
            positions.values.firstOrNull { candidate ->
                candidate.role == "ORIGINAL" &&
                    basketParentId(candidate) == parentId
            }
        } ?: return

        if (original.status != "CLOSED" || original.contractId <= 0L ||
            original.reentryTriggered || !autoTradingEnabled || !accountConnected
        ) return
        if (original.contractType.isNotBlank() && original.contractType != "ONETOUCH") return

        val siblings = positions.values.filter { sibling ->
            sibling.symbol == original.symbol &&
                basketParentId(sibling) == parentId &&
                isBasketLeg(sibling) &&
                !sibling.status.startsWith("ERROR")
        }
        if (siblings.isEmpty() || siblings.any { it.status != "CLOSED" }) return

        val basketClosedAt = siblings
            .filter { it.contractId > 0L }
            .maxOfOrNull { it.closedAt } ?: return
        val anchorEpoch = original.reentryAnchorEpoch.takeIf { it > 0L }
            ?: original.executionEpoch.takeIf { it > 0L }
            ?: original.openedAtEpoch
        val cutoffEpoch = anchorEpoch + 3600L
        if (anchorEpoch <= 0L || basketClosedAt <= anchorEpoch ||
            basketClosedAt >= cutoffEpoch
        ) return

        // One immediate attempt for this basket close. The new original keeps
        // the same anchor, so it can re-enter again only before the original
        // execution + 60 minutes cutoff.
        original.reentryTriggered = true
        if (original.reentryAnchorEpoch <= 0L) {
            original.reentryAnchorEpoch = anchorEpoch
        }
        if (!canOpenNewTradeByPolicy()) {
            savePositions()
            return
        }

        val direction = lockedSetupDirection(original) ?: run {
            savePositions()
            return
        }
        val stake = roundStake(
            if (dailyCapital > 0.0) dailyCapital * 0.01 else original.initialStake
        )
        if (stake <= 0.0 || availableBalance + 0.000001 < stake + reservedStake()) {
            savePositions()
            return
        }

        val nextCount = original.reentryCount + 1
        val today = utcDayKey(basketClosedAt)
        val reentryOriginalId = "SMC-REENTRY-$today-${original.symbol}-${UUID.randomUUID()}"
        val baseSetupKey = original.setupKey.ifBlank { parentId }
        val submitted = openPosition(
            symbol = original.symbol,
            direction = direction,
            role = "ORIGINAL",
            stake = stake,
            originalId = reentryOriginalId,
            entryMssDirection = original.entryMssDirection,
            entryMssCloseEpoch = original.entryMssCloseEpoch,
            entryChochDirection = original.entryChochDirection,
            entryChochCloseEpoch = original.entryChochCloseEpoch,
            entryMssPrice = original.entryMssPrice,
            entryChochPrice = original.entryChochPrice,
            entryLastCandleClosePrice = latestPrices[original.symbol]
                ?: original.entryLastCandleClosePrice,
            entryLastCandleCloseEpoch = basketClosedAt,
            engineType = "SMC_DIRECTIONAL_REENTRY_$nextCount",
            setupKey = "$baseSetupKey|REENTRY|$nextCount|$basketClosedAt"
        )
        if (!submitted) {
            savePositions()
            return
        }

        positions.values.firstOrNull { it.originalId == reentryOriginalId }?.apply {
            initialStake = stake
            originalSignalDirection = direction
            reentryAnchorEpoch = anchorEpoch
            reentryCount = nextCount
            auditStage1Text = original.auditStage1Text
            auditStage2Text = original.auditStage2Text
            auditStage3Text = original.auditStage3Text
            auditStage4Text = original.auditStage4Text
            auditStage5Text = original.auditStage5Text
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            auditStage6Text = (original.auditStage6Text +
                " · IMMEDIATE RE-ENTRY $nextCount" +
                " · PREVIOUS BASKET CLOSED ${fmt.format(Date(basketClosedAt * 1000L))}" +
                " · INITIAL EXECUTION ${fmt.format(Date(anchorEpoch * 1000L))}" +
                " · CUTOFF ${fmt.format(Date(cutoffEpoch * 1000L))}" +
                " · NO FRESH TRIGGER").trim(' ', '·')
        }
        savePositions()
    }

    private fun directionLockUntilEpoch(symbol: String, direction: String): Long {
        val persistedLockUntil = tradePrefs.getLong(directionLockKey(symbol, direction), 0L)
        // Derive the lock from retained closed baskets as well, so baskets
        // closed before this upgrade are honoured immediately. The
        // persisted value above keeps the lock if trade history is cleared.
        val derivedBasketClosedAt = positions.values
            .filter { position ->
                position.symbol == symbol &&
                    isBasketLeg(position) &&
                    position.contractId > 0L &&
                    position.status == "CLOSED" &&
                    position.closedAt > 0L &&
                    lockedSetupDirection(position) == direction
            }
            .groupBy { basketParentId(it) }
            .values
            .filter { group ->
                val parentId = basketParentId(group.first())
                positions.values.none { sibling ->
                    sibling.symbol == symbol &&
                        basketParentId(sibling) == parentId &&
                        isBasketLeg(sibling) &&
                        sibling.status != "CLOSED" &&
                        !sibling.status.startsWith("ERROR")
                }
            }
            .maxOfOrNull { group -> group.maxOf { it.closedAt } } ?: 0L
        val derivedLockUntil = if (derivedBasketClosedAt > 0L) {
            derivedBasketClosedAt + sameDirectionLockSec
        } else {
            0L
        }
        return maxOf(persistedLockUntil, derivedLockUntil)
    }

    private fun m15ExecutionReady(ob: OrderBlockState, nowSec: Long): Boolean {
        val windowEnd = m15TriggerDeadlineEpoch(ob)
        val firstCloseBeyondPink = if (ob.direction == "RISE") {
            ob.m15FirstTriggerClose > ob.entryObHigh
        } else {
            ob.m15FirstTriggerClose > 0.0 && ob.m15FirstTriggerClose < ob.entryObLow
        }
        return isValidH1OrderBlock(ob, nowSec) && hasValidM15OrderBlock(ob) &&
            ob.m15ObTouched && ob.m15ConfirmationEpoch > ob.entryObIdentifiedEpoch &&
            firstCloseBeyondPink &&
            ob.m15ConfirmationClose == ob.m15FirstTriggerClose &&
            ob.m15FirstTriggerEpoch >= ob.entryObIdentifiedEpoch &&
            ob.m15ObTouchEpoch == ob.m15FirstTriggerEpoch &&
            ob.m15ConfirmationEpoch == ob.m15ObTouchEpoch + 900L &&
            ob.m15ConfirmationEpoch <= windowEnd &&
            nowSec in ob.m15ConfirmationEpoch..m15ExecutionDeadlineEpoch(ob)
    }

    private fun poiEpisodeActive(symbol: String, ob: OrderBlockState, nowSec: Long): Boolean {
        if (!ob.touched || ob.touchedEpoch <= 0L) return false
        if (!hasValidM15OrderBlock(ob) && ob.m15ExpiredIdentifiedEpoch > 0L) return false
        if (hasValidM15OrderBlock(ob)) {
            val activeUntil = if (ob.m15ConfirmationEpoch > 0L) {
                m15ExecutionDeadlineEpoch(ob)
            } else {
                m15TriggerDeadlineEpoch(ob)
            }
            if (nowSec <= activeUntil) return true
        }
        val touchHour = (ob.touchedEpoch / 3600L) * 3600L
        if (nowSec < touchHour + 3600L) return true
        val closed = m15CandlesByIndex[symbol].orEmpty()
            .sortedBy { it.epoch }
            .filter { it.epoch + 900L <= nowSec }
        if ((closed.isEmpty() || closed.last().epoch < touchHour + 3600L) &&
            nowSec < touchHour + 7200L
        ) return true
        val leaveSearchFrom = if (ob.entryObIdentifiedEpoch > 0L) {
            ob.entryObIdentifiedEpoch
        } else {
            touchHour
        }
        val leftAfterEpisode = closed.any {
            it.epoch >= leaveSearchFrom && it.close !in ob.poiFvgLow..ob.poiFvgHigh
        }
        if (!leftAfterEpisode) return false
        val quote = latestPrices[symbol] ?: 0.0
        if (quote > 0.0 && priceInZone(quote, ob.poiFvgLow, ob.poiFvgHigh)) return true
        val latestReturn = closed.lastOrNull {
            it.epoch >= leaveSearchFrom && candleOverlapsZone(it, ob.poiFvgLow, ob.poiFvgHigh)
        }
        return latestReturn != null &&
            nowSec < (latestReturn.epoch / 3600L) * 3600L + 3600L
    }

    private fun poiMustLeaveFirst(symbol: String, ob: OrderBlockState, nowSec: Long): Boolean {
        if (!ob.touched || poiEpisodeActive(symbol, ob, nowSec)) return false
        val quote = latestPrices[symbol] ?: 0.0
        if (quote > 0.0) return priceInZone(quote, ob.poiFvgLow, ob.poiFvgHigh)
        val lastClosed = m15CandlesByIndex[symbol].orEmpty()
            .sortedBy { it.epoch }
            .lastOrNull { it.epoch + 900L <= nowSec }
        return lastClosed != null && lastClosed.close in ob.poiFvgLow..ob.poiFvgHigh
    }

    private fun weakSetupScore(symbol: String, ob: OrderBlockState, quote: Double): Pair<Int, String> {
        var score = 0
        val reasons = mutableListOf<String>()

        val pinkObWidth = ob.entryObHigh - ob.entryObLow
        val chochMargin = if (ob.direction == "RISE") {
            ob.m15ConfirmationClose - ob.poiInducementPrice
        } else {
            ob.poiInducementPrice - ob.m15ConfirmationClose
        }
        if (pinkObWidth > 0.0 && chochMargin < pinkObWidth * 0.15) {
            score += 2
            reasons.add("WEAK CHoCH MARGIN")
        }

        val nowSec = System.currentTimeMillis() / 1000L
        val volatility = when (symbol) {
            "R_10", "1HZ10V" -> 10.0
            "1HZ15V" -> 15.0
            "R_25", "1HZ25V" -> 25.0
            "1HZ30V" -> 30.0
            "R_50", "1HZ50V" -> 50.0
            "R_75", "1HZ75V" -> 75.0
            "1HZ90V" -> 90.0
            "R_100", "1HZ100V" -> 100.0
            else -> 0.0
        }
        val activeObs = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, nowSec) }
        val onlyObInDirection = activeObs.count { it.direction == ob.direction && it.setupMode == ob.setupMode } <= 1
        val oppositeExtreme = activeObs
            .filter { it.direction != ob.direction }
            .mapNotNull { other ->
                val extreme = if (ob.direction == "RISE") {
                    maxOf(other.high, other.h1SweepPrice)
                } else {
                    listOf(other.low, other.h1SweepPrice)
                        .filter { it > 0.0 }
                        .minOrNull() ?: 0.0
                }
                extreme.takeIf { it > 0.0 }
            }
            .let { extremes ->
                if (ob.direction == "RISE") extremes.maxOrNull() else extremes.minOrNull()
            } ?: 0.0
        val travelPct = when {
            oppositeExtreme <= 0.0 -> 0.0
            ob.direction == "RISE" ->
                ((oppositeExtreme - ob.high) / oppositeExtreme * 100.0).coerceAtLeast(0.0)
            else ->
                ((ob.low - oppositeExtreme) / oppositeExtreme * 100.0).coerceAtLeast(0.0)
        }
        // Five times the expected 6-hour move is a long journey into the OB.
        // Example: VIX 100 threshold is about 13.09%; this setup travelled
        // from the 521 area to the 361 bullish OB, about 30%.
        val longTravelToOb = volatility > 0.0 &&
            travelPct >= volatility * 0.130855

        // Age alone is not weakness when this is the only active OB in its
        // direction and price has travelled a long distance to reach it.
        if (ob.originEpoch > 0L && ob.touchedEpoch > ob.originEpoch + 72L * 3600L &&
            !(onlyObInDirection && longTravelToOb)
        ) {
            score += 1
            reasons.add("1H OB ORIGIN >72H AT TOUCH")
        }

        // An opposite CHoCH before touch is the move that delivered price
        // to this OB. It only supersedes this setup if it occurs after the
        // OB has been touched and confirmation is already in progress.
        val supersededByOppositeChoch = ob.setupMode == "REVERSAL" && activeObs.any { other ->
            other !== ob &&
                other.setupMode == "REVERSAL" &&
                other.direction != ob.direction &&
                other.h1ChochEpoch > maxOf(ob.identifiedEpoch, ob.touchedEpoch) &&
                other.h1ChochEpoch <= nowSec
        }
        if (supersededByOppositeChoch) {
            score += 2
            reasons.add("SUPERSEDED BY FRESHER OPPOSITE H1 CHoCH")
        }

        val referencePrice = ob.m15ConfirmationClose.takeIf { it > 0.0 } ?: quote
        if (volatility > 0.0 && referencePrice > 0.0) {
            val h1ObWidthPct = ((ob.high - ob.low) / referencePrice) * 100.0
            val expected6hMovePct = volatility * 0.026171
            if (h1ObWidthPct > expected6hMovePct) {
                score += 1
                reasons.add("1H OB WIDER THAN 6H VOLATILITY")
            }

            val estimatedBarrier = if (ob.direction == "RISE") {
                referencePrice * (1.0 + volatility * 0.0001)
            } else {
                referencePrice * (1.0 - volatility * 0.0001)
            }
            if (estimatedBarrier in ob.low..ob.high) {
                score += 1
                reasons.add("ESTIMATED BARRIER INSIDE 1H OB")
            }
        }

        val openStake = positions.values
            .filter { it.status != "CLOSED" && !it.status.startsWith("ERROR") }
            .sumOf { it.stake }
        if (dailyCapital > 0.0 && openStake >= dailyCapital * 0.06 - 0.01) {
            score += 1
            reasons.add("ALREADY 6%+ STAKE OPEN")
        }

        return score to reasons.joinToString(" · ")
    }

    private fun orderBlockStageRank(symbol: String, ob: OrderBlockState, nowSec: Long): Int = when {
        m15ExecutionReady(ob, nowSec) -> 70
        hasValidM15OrderBlock(ob) && ob.m15ConfirmationEpoch > 0L -> 60
        hasValidM15OrderBlock(ob) && ob.m15FirstTriggerEpoch > 0L -> 55
        hasValidM15OrderBlock(ob) -> 50
        poiEpisodeActive(symbol, ob, nowSec) -> 45
        ob.touched -> 40
        else -> 30
    }

    private fun orderBlockStageText(symbol: String, ob: OrderBlockState, nowSec: Long): String {
        val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
        return when {
            m15ExecutionReady(ob, nowSec) -> "STAGE 6 $dirWord POI TRIGGER CONFIRMED · EXECUTION READY WITHIN 15M GRACE"
            m15ExecutionMissed(ob, nowSec) -> "$dirWord POI TRIGGER CONFIRMED · EXECUTION MISSED · RELEASED"
            hasValidM15OrderBlock(ob) && ob.m15ConfirmationEpoch > 0L -> "$dirWord POI TRIGGER CONFIRMED · EXECUTION NOT READY"
            hasValidM15OrderBlock(ob) && ob.m15FirstTriggerEpoch > 0L -> "STAGE 5 $dirWord FIRST PINK TRIGGER CONFIRMED · EXECUTION NOT READY"
            hasValidM15OrderBlock(ob) -> "STAGE 5 $dirWord ${if (ob.entryObRelocated) "RELOCATED " else ""}PINK 15M OB IDENTIFIED · WAITING FIRST 15M TAP + CLOSE BEYOND PINK WITHIN 180M"
            poiEpisodeActive(symbol, ob, nowSec) -> "STAGE 4 $dirWord H1 FVG MITIGATED · WAITING PINK 15M OB IDENTIFICATION"
            ob.touched && poiMustLeaveFirst(symbol, ob, nowSec) -> "STAGE 4 $dirWord · WAITING PRICE TO LEAVE AND RETURN TO H1 FVG"
            ob.touched -> "STAGE 4 $dirWord · WAITING PRICE TO RETURN TO H1 FVG"
            else -> "STAGE 3 $dirWord 1H OB + FVG IDENTIFIED · WAITING PRICE TO MITIGATE H1 FVG"
        }
    }

    private fun displayPrimaryOrderBlock(
        symbol: String,
        list: List<OrderBlockState>,
        nowSec: Long
    ): OrderBlockState? {
        return list
            .filter { isValidH1OrderBlock(it, nowSec) }
            .maxWithOrNull(
                compareBy<OrderBlockState> { orderBlockStageRank(symbol, it, nowSec) }
                    .thenByDescending { if (it.m15ConfirmationEpoch > 0L) it.m15ConfirmationEpoch else Long.MAX_VALUE }
                    .thenBy { it.originEpoch }
                    .thenBy { it.identifiedEpoch }
            )
    }

    private fun primaryOrderBlock(
        list: List<OrderBlockState>,
        direction: String?,
        nowSec: Long,
        setupMode: String? = null
    ): OrderBlockState? {
        // Newest-origin valid OB governs within its side.
        return list
            .filter {
                isValidH1OrderBlock(it, nowSec) &&
                    (direction == null || it.direction == direction) &&
                    (setupMode == null || it.setupMode == setupMode)
            }
            .maxWithOrNull(
                compareBy<OrderBlockState> { it.originEpoch }
                    .thenBy { it.identifiedEpoch }
            )
    }

    private fun sidePrimaryOrderBlock(
        symbol: String,
        list: List<OrderBlockState>,
        direction: String,
        nowSec: Long
    ): OrderBlockState? {
        // Pipeline display only: furthest stage, then earliest completed
        // trigger. Execution candidates remain separate per path.
        return list
            .filter { isValidH1OrderBlock(it, nowSec) && it.direction == direction }
            .maxWithOrNull(
                compareBy<OrderBlockState> { orderBlockStageRank(symbol, it, nowSec) }
                    .thenByDescending { if (it.m15ConfirmationEpoch > 0L) it.m15ConfirmationEpoch else Long.MAX_VALUE }
                    .thenBy { it.originEpoch }
                    .thenBy { it.identifiedEpoch }
            )
    }

    private fun resetSetupAfterTrade(symbol: String, ob: OrderBlockState): Boolean {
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
        ob.entryObDeadlineEpoch = 0L
        ob.entryObRelocated = false
        ob.m15ObTouched = false
        ob.m15ObTouchEpoch = 0L
        ob.m15ObTouchPrice = 0.0
        ob.m15ObRearmRequired = false
        ob.h1ObRearmRequired = false
        ob.m15FirstTriggerEpoch = 0L
        ob.m15FirstTriggerClose = 0.0
        ob.m15ConfirmationEpoch = 0L
        ob.m15ConfirmationClose = 0.0
        ob.poiInducementPrice = 0.0
        ob.poiInducementEpoch = 0L
        ob.poiInducementSweptEpoch = 0L
        ob.poiGoldenOverlap = false
        ob.poiOpposingZoneDistancePct = 0.0
        ob.m15ExpiredIdentifiedEpoch = 0L
        touchedOrderBlockEpochs.remove("$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}")
        return true
    }

    private fun identifyM15OrderBlock(
        symbol: String,
        ob: OrderBlockState,
        candles: List<DerivApiClient.Candle>,
        nowSec: Long
    ): Boolean {
        if (!ob.touched || ob.touchedEpoch <= 0L) return false
        val closed = candles.sortedBy { it.epoch }
            .filter { it.epoch + 900L <= nowSec }
        if (closed.isEmpty()) return false

        // Simplified POI sequence:
        // 1) Price mitigates the qualifying H1 FVG.
        // 2) Inside that touch hour, the first opposing 15M candle at or
        //    after the touch candle is the pink 15M OB. It does not have
        //    to overlap the POI. It is identified when that candle closes.
        // 3) Within 180 minutes after pink identification, a first later
        //    15M candle must tap the pink OB range and close beyond it:
        //    above pink high for bullish, below pink low for bearish.
        //    That first candle completes trigger. No second candle.
        // 4) If price pushes beyond pink and forms 15M CHoCH against the
        //    setup, pink relocates to the opposing CHoCH candle. The first
        //    relocation gets a fresh 180-minute window. Further opposing
        //    candles beyond relocated pink move the spot again without
        //    resetting the deadline. An H1 close through the 1H OB still
        //    invalidates the setup; a far-side 15M close inside the hour
        //    does not end the attempt by itself.
        // 5) No inducement sweep or close-inside-POI is required.
        // After a failed, missed, expired or grace-expired attempt, price
        // must leave the FVG and return before another attempt can form.
        var selected: PoiAttempt? = null
        var searchEpoch = maxOf(
            ob.identifiedEpoch + 3600L,
            (ob.touchedEpoch / 3600L) * 3600L
        )
        var requireLeave = false

        episodeLoop@ while (true) {
            var touchIndex = -1
            for (index in closed.indices) {
                val candle = closed[index]
                if (candle.epoch < searchEpoch) continue
                val overlaps = candleOverlapsZone(candle, ob.poiFvgLow, ob.poiFvgHigh)
                if (requireLeave) {
                    if (candle.close !in ob.poiFvgLow..ob.poiFvgHigh) requireLeave = false
                    continue
                }
                if (overlaps) {
                    touchIndex = index
                    break
                }
            }
            if (touchIndex < 0) break

            val touchCandle = closed[touchIndex]
            val episodeHour = (touchCandle.epoch / 3600L) * 3600L
            val hourCandles = closed.filter {
                it.epoch in episodeHour until episodeHour + 3600L
            }
            val pinkCandle = hourCandles.firstOrNull { candle ->
                val opposing = if (ob.direction == "RISE") {
                    candle.close < candle.open
                } else {
                    candle.close > candle.open
                }
                candle.epoch >= touchCandle.epoch && opposing
            }
            if (pinkCandle == null) {
                val hourComplete = hourCandles.any { it.epoch == episodeHour + 2700L }
                if (episodeHour + 3600L <= nowSec && hourComplete) {
                    searchEpoch = episodeHour + 3600L
                    requireLeave = hourCandles.lastOrNull()?.let { it.close in ob.poiFvgLow..ob.poiFvgHigh } == true
                    continue@episodeLoop
                }
                if (ob.touchedEpoch != touchCandle.epoch ||
                    ob.entryObEpoch > 0L || ob.m15ConfirmationEpoch > 0L
                ) {
                    ob.touched = true
                    ob.touchedEpoch = touchCandle.epoch
                    ob.touchedCandleHigh = touchCandle.high
                    ob.touchedCandleLow = touchCandle.low
                    clearM15OrderBlock(ob)
                    ob.h1ObRearmRequired = false
                    ob.m15ExpiredIdentifiedEpoch = 0L
                    touchedOrderBlockEpochs["$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}"] = touchCandle.epoch
                    return true
                }
                break
            }

            val originalIdentifiedEpoch = pinkCandle.epoch + 900L
            var currentPinkCandle: DerivApiClient.Candle = pinkCandle
            var deadline = originalIdentifiedEpoch + m15ObWindowSec
            var pinkRelocated = false
            val inducementCandles = hourCandles.filter {
                it.epoch in touchCandle.epoch..pinkCandle.epoch
            }
            val inducementCandle = if (ob.direction == "RISE") {
                inducementCandles.minByOrNull { it.low }
            } else {
                inducementCandles.maxByOrNull { it.high }
            } ?: break
            // Keep inducement inside the POI even if the touch/pink candle
            // wicked through the far edge.
            val inducementPrice = if (ob.direction == "RISE") {
                maxOf(inducementCandle.low, ob.low)
            } else {
                minOf(inducementCandle.high, ob.high)
            }

            val pinkIndex = closed.indexOfFirst { it.epoch == pinkCandle.epoch }
            val swingSearchStart = maxOf(1, pinkIndex - 12)
            val m15SwingPrice = if (ob.direction == "RISE") {
                (pinkIndex - 1 downTo swingSearchStart).firstOrNull { index ->
                    closed[index].low < closed[index - 1].low &&
                        closed[index].low < closed[index + 1].low
                }?.let { closed[it].low } ?: pinkCandle.low
            } else {
                (pinkIndex - 1 downTo swingSearchStart).firstOrNull { index ->
                    closed[index].high > closed[index - 1].high &&
                        closed[index].high > closed[index + 1].high
                }?.let { closed[it].high } ?: pinkCandle.high
            }

            var firstTriggerCandle: DerivApiClient.Candle? = null
            var triggerCandle: DerivApiClient.Candle? = null
            var decisionEnd = 0L
            var attemptEnded = false

            for (index in closed.indices) {
                val candle = closed[index]
                if (candle.epoch < originalIdentifiedEpoch) continue
                val candleEnd = candle.epoch + 900L
                if (candleEnd > deadline) break

                val farSideClose = if (ob.direction == "RISE") {
                    candle.close < ob.low
                } else {
                    candle.close > ob.high
                }
                // The last 15M close of the hour is the H1 close. Only that
                // far-side close invalidates here; an intra-hour far-side
                // 15M close can still form CHoCH and relocate pink.
                if (farSideClose && candleEnd % 3600L == 0L) {
                    decisionEnd = candleEnd
                    attemptEnded = true
                    break
                }

                val tapsPink = candleOverlapsZone(
                    candle,
                    currentPinkCandle.low,
                    currentPinkCandle.high
                )
                val closeBeyondPink = if (ob.direction == "RISE") {
                    candle.close > currentPinkCandle.high
                } else {
                    candle.close < currentPinkCandle.low
                }
                if (tapsPink && closeBeyondPink) {
                    firstTriggerCandle = candle
                    triggerCandle = candle
                    decisionEnd = candleEnd
                    break
                }

                val opposingPushCandle = if (ob.direction == "RISE") {
                    candle.close < candle.open
                } else {
                    candle.close > candle.open
                }
                val chochRelocation = !pinkRelocated && opposingPushCandle &&
                    (if (ob.direction == "RISE") {
                        candle.close < m15SwingPrice &&
                            candle.close < currentPinkCandle.low
                    } else {
                        candle.close > m15SwingPrice &&
                            candle.close > currentPinkCandle.high
                    })
                val furtherRelocation = pinkRelocated && opposingPushCandle &&
                    (if (ob.direction == "RISE") {
                        candle.close < currentPinkCandle.low
                    } else {
                        candle.close > currentPinkCandle.high
                    })
                if (chochRelocation) {
                    currentPinkCandle = candle
                    pinkRelocated = true
                    deadline = candleEnd + m15ObWindowSec
                } else if (furtherRelocation) {
                    currentPinkCandle = candle
                }
            }

            val attempt = PoiAttempt(
                touchCandle = touchCandle,
                pinkCandle = currentPinkCandle,
                identifiedEpoch = currentPinkCandle.epoch + 900L,
                deadlineEpoch = deadline,
                relocated = pinkRelocated,
                inducementPrice = inducementPrice,
                inducementEpoch = inducementCandle.epoch,
                inducementSweptEpoch = 0L,
                fvgLow = ob.poiFvgLow,
                fvgHigh = ob.poiFvgHigh,
                fvgEpoch = ob.poiFvgEpoch,
                firstTriggerCandle = firstTriggerCandle,
                triggerCandle = triggerCandle
            )

            when {
                triggerCandle != null &&
                    nowSec <= decisionEnd + m15ExecutionGraceSec -> {
                    selected = attempt
                    break@episodeLoop
                }
                triggerCandle != null -> {
                    searchEpoch = decisionEnd
                    requireLeave = true
                    continue@episodeLoop
                }
                attemptEnded -> {
                    searchEpoch = decisionEnd
                    requireLeave = false
                    continue@episodeLoop
                }
                nowSec > deadline -> {
                    searchEpoch = deadline
                    requireLeave = true
                    continue@episodeLoop
                }
                else -> {
                    selected = attempt
                    break@episodeLoop
                }
            }
        }

        val attempt = selected
        if (attempt == null) {
            val changed = ob.entryObLow > 0.0 || ob.entryObHigh > 0.0 ||
                ob.entryObEpoch > 0L || ob.entryObIdentifiedEpoch > 0L ||
                ob.entryObDeadlineEpoch > 0L || ob.entryObRelocated ||
                ob.m15ConfirmationEpoch > 0L || ob.h1ObRearmRequired ||
                ob.poiInducementPrice > 0.0
            clearM15OrderBlock(ob)
            ob.h1ObRearmRequired = false
            // Keep m15ExpiredIdentifiedEpoch until price leaves and returns
            // or a new pink attempt starts. The same 1H setup remains active;
            // only the expired pink attempt has ended.
            return changed
        }

        val firstTrigger = attempt.firstTriggerCandle
        val trigger = attempt.triggerCandle
        val confirmationEpoch = trigger?.let { it.epoch + 900L } ?: 0L
        val goldenOverlap = poiGoldenOverlap(ob)
        val opposingDistance = poiOpposingZoneDistancePct(
            symbol,
            ob,
            trigger?.close ?: attempt.pinkCandle.close
        )
        val changed = ob.touchedEpoch != attempt.touchCandle.epoch ||
            ob.entryObLow != attempt.pinkCandle.low ||
            ob.entryObHigh != attempt.pinkCandle.high ||
            ob.entryObEpoch != attempt.pinkCandle.epoch ||
            ob.entryObIdentifiedEpoch != attempt.identifiedEpoch ||
            ob.entryObDeadlineEpoch != attempt.deadlineEpoch ||
            ob.entryObRelocated != attempt.relocated ||
            ob.m15ObTouched != (trigger != null) ||
            ob.m15ObTouchEpoch != (trigger?.epoch ?: 0L) ||
            ob.m15ObTouchPrice != (trigger?.close ?: 0.0) ||
            ob.m15FirstTriggerEpoch != (firstTrigger?.epoch ?: 0L) ||
            ob.m15FirstTriggerClose != (firstTrigger?.close ?: 0.0) ||
            ob.m15ConfirmationEpoch != confirmationEpoch ||
            ob.m15ConfirmationClose != (trigger?.close ?: 0.0) ||
            ob.poiInducementPrice != attempt.inducementPrice ||
            ob.poiInducementEpoch != attempt.inducementEpoch ||
            ob.poiInducementSweptEpoch != attempt.inducementSweptEpoch ||
            ob.poiFvgLow != attempt.fvgLow ||
            ob.poiFvgHigh != attempt.fvgHigh ||
            ob.poiFvgEpoch != attempt.fvgEpoch ||
            ob.poiGoldenOverlap != goldenOverlap ||
            ob.poiOpposingZoneDistancePct != opposingDistance ||
            ob.h1ObRearmRequired || ob.m15ExpiredIdentifiedEpoch > 0L
        if (!changed) return false

        ob.touched = true
        ob.touchedEpoch = attempt.touchCandle.epoch
        ob.touchedCandleHigh = attempt.touchCandle.high
        ob.touchedCandleLow = attempt.touchCandle.low
        ob.entryObLow = attempt.pinkCandle.low
        ob.entryObHigh = attempt.pinkCandle.high
        ob.entryObEpoch = attempt.pinkCandle.epoch
        ob.entryObIdentifiedEpoch = attempt.identifiedEpoch
        ob.entryObDeadlineEpoch = attempt.deadlineEpoch
        ob.entryObRelocated = attempt.relocated
        // Legacy field names store first trigger candle:
        // touched=true means first-candle trigger completed.
        ob.m15ObTouched = trigger != null
        ob.m15ObTouchEpoch = trigger?.epoch ?: 0L
        ob.m15ObTouchPrice = trigger?.close ?: 0.0
        ob.m15ObRearmRequired = false
        ob.h1ObRearmRequired = false
        ob.m15FirstTriggerEpoch = firstTrigger?.epoch ?: 0L
        ob.m15FirstTriggerClose = firstTrigger?.close ?: 0.0
        ob.m15ConfirmationEpoch = confirmationEpoch
        ob.m15ConfirmationClose = trigger?.close ?: 0.0
        ob.poiInducementPrice = attempt.inducementPrice
        ob.poiInducementEpoch = attempt.inducementEpoch
        ob.poiInducementSweptEpoch = attempt.inducementSweptEpoch
        ob.poiFvgLow = attempt.fvgLow
        ob.poiFvgHigh = attempt.fvgHigh
        ob.poiFvgEpoch = attempt.fvgEpoch
        ob.poiGoldenOverlap = goldenOverlap
        ob.poiOpposingZoneDistancePct = opposingDistance
        ob.m15ExpiredIdentifiedEpoch = 0L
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
        if (ob.h1ObRearmRequired) {
            ob.h1ObRearmRequired = false
            changed = true
        }

        // The POI trigger must complete by the pink deadline. Original
        // pink gets 180 minutes; first CHoCH relocation gets a fresh 180
        // minutes and later moves do not reset it. Execution then has a
        // 15-minute grace.
        // identifyM15OrderBlock requires price to leave and return to the
        // FVG before another attempt after failure, miss or expiry.
        if (m15ExecutionMissed(ob, nowSec)) {
            val confirmationEpoch = ob.m15ConfirmationEpoch
            val executionDeadline = m15ExecutionDeadlineEpoch(ob)
            val direction = ob.direction
            val identifiedEpoch = ob.entryObIdentifiedEpoch
            val wasPrimary = primaryOrderBlock(
                activeOrderBlocksByIndex[symbol].orEmpty(),
                direction,
                nowSec,
                ob.setupMode
            ) === ob
            clearM15OrderBlock(ob, rememberExpired = true)
            changed = true
            if (wasPrimary) {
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
            ob.m15ConfirmationEpoch <= 0L &&
            nowSec > m15TriggerDeadlineEpoch(ob)
        ) {
            val direction = ob.direction
            val identifiedEpoch = ob.entryObIdentifiedEpoch
            val triggerDeadline = m15TriggerDeadlineEpoch(ob)
            val wasPrimary = primaryOrderBlock(
                activeOrderBlocksByIndex[symbol].orEmpty(),
                direction,
                nowSec,
                ob.setupMode
            ) === ob
            clearM15OrderBlock(ob, rememberExpired = true)
            changed = true
            if (wasPrimary) {
                reportPoiTriggerWindowExpired(
                    symbol,
                    direction,
                    identifiedEpoch,
                    triggerDeadline,
                    nowSec
                )
            }
        }
        return changed
    }

    private fun updateObStatus(symbol: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        val primary = displayPrimaryOrderBlock(symbol, activeOrderBlocksByIndex[symbol].orEmpty(), nowSec)
        val rejected = weakRejectedStatus[symbol].orEmpty()
        val lockStatus = directionLockStatus[symbol].orEmpty()
        val lockStatusUntil = directionLockStatusUntil[symbol] ?: 0L
        if (lockStatusUntil <= nowSec) {
            directionLockStatus.remove(symbol)
            directionLockStatusUntil.remove(symbol)
        }
        obStatus[symbol] = when {
            primary != null && orderBlockStageRank(symbol, primary, nowSec) >= 50 ->
                orderBlockStageText(symbol, primary, nowSec)
            lockStatus.isNotBlank() && lockStatusUntil > nowSec -> lockStatus
            rejected.isNotBlank() -> rejected
            primary != null -> orderBlockStageText(symbol, primary, nowSec)
            activeLiquiditySweepsByIndex[symbol].orEmpty().isNotEmpty() ->
                "STAGE 1-2 · MONITORING H1 LIQUIDITY SWEEPS AND CHoCH"
            else -> "WAITING FOR H1 LIQUIDITY SWEEP"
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
            if (nowSec < ob.identifiedEpoch + 3600L) continue

            if (!ob.touched && priceInZone(quote, ob.poiFvgLow, ob.poiFvgHigh)) {
                ob.touched = true
                ob.touchedEpoch = nowSec
                ob.touchedCandleHigh = quote
                ob.touchedCandleLow = quote
                touchedOrderBlockEpochs["$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}"] = nowSec
                stateChanged = true
            }

            if (ob.touched) {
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
        val active = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, nowSec) }
            .sortedWith(compareBy<OrderBlockState> { it.originEpoch }.thenBy { it.identifiedEpoch })
            .toMutableList()
        activeOrderBlocksByIndex[symbol] = active

        val sweeps = activeLiquiditySweepsByIndex[symbol].orEmpty().toMutableList()
        active.filter { it.setupMode == "REVERSAL" }.forEach { ob ->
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
                        status = orderBlockStageText(symbol, ob, nowSec)
                    )
                )
            } else {
                existing.chochPrice = ob.h1ChochPrice
                existing.chochEpoch = ob.h1ChochEpoch
                existing.status = orderBlockStageText(symbol, ob, nowSec)
            }
        }
        val linkedSweepKeys = active.filter { it.setupMode == "REVERSAL" }.map { "${it.direction}|${it.h1SweepEpoch}" }.toSet()
        val retainedSweeps = sweeps
            .filter { sweep ->
                (nowSec - sweep.sweepEpoch in 0L..activeSetupWindowSec) ||
                    "${sweep.direction}|${sweep.sweepEpoch}" in linkedSweepKeys
            }
            .distinctBy { "${it.direction}|${it.sweepEpoch}" }
            .sortedByDescending { it.sweepEpoch }
            .toMutableList()
        activeLiquiditySweepsByIndex[symbol] = retainedSweeps

        val bullOb = sidePrimaryOrderBlock(symbol, active, "RISE", nowSec)
        val bearOb = sidePrimaryOrderBlock(symbol, active, "FALL", nowSec)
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
                bullishStructure[symbol] = "BULLISH REVERSAL (24H LOW SWEEP → BULLISH H1 CHoCH)"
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
                bearishStructure[symbol] = "BEARISH REVERSAL (24H HIGH SWEEP → BEARISH H1 CHoCH)"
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

        val primary = displayPrimaryOrderBlock(symbol, active, nowSec)
        if (primary == null) {
            orderBlocks.remove(symbol)
        } else {
            orderBlocks[symbol] = primary
            if (primary.setupMode == "REVERSAL") {
                h1SweepLevel[symbol] = primary.h1SweepPrice
                h1SweepTime[symbol] = primary.h1SweepEpoch
                h1ChochLevel[symbol] = primary.h1ChochPrice
                h1ChochTime[symbol] = primary.h1ChochEpoch
                h1BosLevel[symbol] = primary.h1ChochPrice
                h1BosTime[symbol] = primary.h1ChochEpoch
                h1StructureEpoch[symbol] = primary.h1ChochEpoch
            } else {
                h1SweepLevel.remove(symbol)
                h1SweepTime.remove(symbol)
                h1ChochLevel.remove(symbol)
                h1ChochTime.remove(symbol)
                h1BosLevel.remove(symbol)
                h1BosTime.remove(symbol)
                h1StructureEpoch[symbol] = primary.oppositeMitigationEpoch
            }
            h1MarketStructure[symbol] = primary.marketStructure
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
                body = "[$dirWord POI trigger confirmed ${ts(confirmationEpoch)}] " +
                    "15-minute execution grace expired ${ts(executionDeadline)}; " +
                    "setup released and scanning for a fresher setup.",
                notifId = (System.currentTimeMillis() % 90000L).toInt() + 9200,
                vibrate = false
            )
        }

        private fun reportPoiTriggerWindowExpired(
            symbol: String,
            direction: String,
            identifiedEpoch: Long,
            triggerDeadline: Long,
            nowSec: Long
        ) {
            // Notify only for a just-expired attempt, not historical attempts
            // released silently when the app restarts or reloads candles.
            if (nowSec - triggerDeadline > 120L) return
            val notifyKey = "POI_EXPIRED|$symbol|$direction|$identifiedEpoch"
            if (wasInvalidationNotified(notifyKey)) return
            rememberInvalidationNotification(notifyKey)
            val dirWord = if (direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(epoch: Long): String = fmt.format(Date(epoch * 1000L))
            postSystemNotification(
                page = "Home",
                title = "⚠️ ${indexLabel(symbol)} · POI TRIGGER WINDOW EXPIRED",
                body = "[$dirWord pink 15M OB identified ${ts(identifiedEpoch)}] " +
                    "180-minute POI trigger window expired ${ts(triggerDeadline)}. " +
                    "Same 1H setup remains active; next pink attempt waits for price to leave and return to the POI, or return if already outside.",
                notifId = (System.currentTimeMillis() % 90000L).toInt() + 9500,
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
    private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) {
            val nowSec = System.currentTimeMillis() / 1000L
            val closed = candles.sortedBy { it.epoch }.filter { it.epoch + 3600L <= nowSec }
            if (closed.size < 30) return

            val existingByKey = activeOrderBlocksByIndex[symbol].orEmpty()
                .associateBy { orderBlockKey(it) }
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
                val selectedIndex = (breakIndex - 1 downTo searchStart)
                    .firstOrNull { idx ->
                        val candidate = closed[idx]
                        if (direction == "FALL") {
                            candidate.close > candidate.open
                        } else {
                            candidate.close < candidate.open
                        }
                    }
                val obCandle = selectedIndex?.let { closed[it] } ?: return null
                val closedThrough = closed.drop(breakIndex + 1).any { later ->
                    if (direction == "FALL") later.close > obCandle.high
                    else later.close < obCandle.low
                }
                if (closedThrough) return null

                // Hard FVG gate: same-direction H1 FVG created by the
                // displacement leg from OB origin through CHoCH and the
                // next H1 candle. It must overlap or touch the OB edge
                // and be at least 10% of OB width. No qualifying FVG
                // means this OB is rejected and never enters active list.
                val obWidth = obCandle.high - obCandle.low
                val minFvgWidth = obWidth * 0.10
                val firstPatternIndex = (selectedIndex ?: return null) + 2
                val lastPatternIndex = minOf(breakIndex + 1, closed.lastIndex)
                var fvgLow = 0.0
                var fvgHigh = 0.0
                var fvgEpoch = 0L
                var fvgDistance = Double.MAX_VALUE
                if (lastPatternIndex >= firstPatternIndex) {
                    for (patternIndex in firstPatternIndex..lastPatternIndex) {
                        val firstCandle = closed[patternIndex - 2]
                        val thirdCandle = closed[patternIndex]
                        val candidateLow: Double
                        val candidateHigh: Double
                        val candidateDistance: Double
                        if (direction == "RISE") {
                            if (thirdCandle.low <= firstCandle.high) continue
                            candidateLow = firstCandle.high
                            candidateHigh = thirdCandle.low
                            if (candidateLow > obCandle.high || candidateHigh < obCandle.low) continue
                            candidateDistance = kotlin.math.abs(obCandle.high - candidateLow)
                        } else {
                            if (thirdCandle.high >= firstCandle.low) continue
                            candidateLow = thirdCandle.high
                            candidateHigh = firstCandle.low
                            if (candidateHigh < obCandle.low || candidateLow > obCandle.high) continue
                            candidateDistance = kotlin.math.abs(candidateHigh - obCandle.low)
                        }
                        if (candidateHigh - candidateLow < minFvgWidth) continue
                        if (candidateDistance < fvgDistance) {
                            fvgLow = candidateLow
                            fvgHigh = candidateHigh
                            fvgEpoch = thirdCandle.epoch
                            fvgDistance = candidateDistance
                        }
                    }
                }
                if (fvgEpoch <= 0L || fvgHigh <= fvgLow) return null

                val existing = existingByKey["$direction|REVERSAL|$sweepEpoch"]
                val target: OrderBlockState
                if (existing != null && !existing.consumed && !existing.invalidated) {
                    val matches = existing.originEpoch == obCandle.epoch &&
                        existing.low == obCandle.low &&
                        existing.high == obCandle.high &&
                        existing.identifiedEpoch == breakEpoch &&
                        existing.h1ChochEpoch == breakEpoch
                    if (!matches) {
                        touchedOrderBlockEpochs.remove(
                            "$symbol|${existing.direction}|${existing.setupMode}|${existing.originEpoch}|${existing.identifiedEpoch}"
                        )
                        existing.low = obCandle.low
                        existing.high = obCandle.high
                        existing.originEpoch = obCandle.epoch
                        existing.identifiedEpoch = breakEpoch
                        existing.h1SweepPrice = sweepLevel
                        existing.h1SweepEpoch = sweepEpoch
                        existing.h1ChochPrice = breakLevel
                        existing.h1ChochEpoch = breakEpoch
                        existing.h1BosPrice = breakLevel
                        existing.h1BosEpoch = breakEpoch
                        existing.touched = false
                        existing.touchedEpoch = 0L
                        existing.touchedCandleHigh = 0.0
                        existing.touchedCandleLow = 0.0
                        clearM15OrderBlock(existing)
                        existing.h1ObRearmRequired = false
                        existing.m15ExpiredIdentifiedEpoch = 0L
                    }
                    target = existing
                } else {
                    target = OrderBlockState(
                        direction = direction,
                        low = obCandle.low,
                        high = obCandle.high,
                        identifiedEpoch = breakEpoch,
                        originEpoch = obCandle.epoch,
                        setupMode = "REVERSAL",
                        marketStructure = structureLabel,
                        h1SweepPrice = sweepLevel,
                        h1SweepEpoch = sweepEpoch,
                        h1ChochPrice = breakLevel,
                        h1ChochEpoch = breakEpoch,
                        h1BosPrice = breakLevel,
                        h1BosEpoch = breakEpoch
                    )
                }
                target.poiFvgLow = fvgLow
                target.poiFvgHigh = fvgHigh
                target.poiFvgEpoch = fvgEpoch
                // FVG mitigation is set only by a live tick inside the FVG
                // or by the first closed M15 candle overlapping it. An H1
                // candle must not move the touch back to start of its hour.
                return target
            }

            for (i in 24 until closed.size) {
                val sweepCandle = closed[i]
                if (nowSec - sweepCandle.epoch > activeSetupWindowSec + 7L * 24L * 3600L) continue
                val prior24 = closed.subList(i - 24, i)
                val priorHigh = prior24.maxOf { it.high }
                val priorLow = prior24.minOf { it.low }

                // A 24H sweep may reclaim immediately or within the next
                // two H1 candles. VIX 10 fell through the prior 24H low,
                // closed below it, then reclaimed and travelled up; the
                // old same-candle-only reclaim recorded no bullish sweep.
                val directions = ArrayList<String>()
                if (sweepCandle.high > priorHigh && closed[i - 1].high <= priorHigh) directions.add("FALL")
                if (sweepCandle.low < priorLow && closed[i - 1].low >= priorLow) directions.add("RISE")

                for (direction in directions) {
                    val sweepLevel = if (direction == "FALL") priorHigh else priorLow
                    val sweepEpoch = sweepCandle.epoch
                    val sweepKey = "$direction|$sweepEpoch"
                    if (!processedSweepKeys.add(sweepKey)) continue
                    if ((invalidatedSweepEpochs["$symbol|$direction"] ?: 0L) == sweepEpoch) continue
                    if (sweepEpoch <= lastClosedTradeEpoch(symbol, direction)) continue

                    val reclaimIndex = (i until minOf(i + 3, closed.size))
                        .firstOrNull { idx ->
                            if (direction == "FALL") {
                                closed[idx].close < sweepLevel
                            } else {
                                closed[idx].close > sweepLevel
                            }
                        } ?: continue
                    val sweepCandles = closed.subList(i, reclaimIndex + 1)
                    val extremePrice = if (direction == "FALL") {
                        sweepCandles.maxOf { it.high }
                    } else {
                        sweepCandles.minOf { it.low }
                    }

                    val targetSwing = if (direction == "FALL") {
                        swingLows.lastOrNull { it.first in 1 until i }
                    } else {
                        swingHighs.lastOrNull { it.first in 1 until i }
                    }
                    val breakIndex = if (targetSwing != null) {
                        (reclaimIndex + 1 until closed.size).firstOrNull { idx ->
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
                    val reclaimLabel = if (reclaimIndex > i) ", DELAYED RECLAIM" else ""
                    val structureLabel = if (direction == "FALL") {
                        "BEARISH REVERSAL (24H HIGH SWEEP$reclaimLabel → BEARISH H1 CHoCH)"
                    } else {
                        "BULLISH REVERSAL (24H LOW SWEEP$reclaimLabel → BULLISH H1 CHoCH)"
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
                        rebuiltObs.none { orderBlockKey(it) == orderBlockKey(ob) }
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


            // Leg 2 zone scan. Scan every H1 OB+FVG zone and keep, for
            // each side, the latest zone that already existed at the
            // start of the current UTC day and had not been closed
            // through before that day started.
            val obFvgZones = ArrayList<ObFvgZone>()
            for (patternIndex in 2..closed.lastIndex) {
                val firstCandle = closed[patternIndex - 2]
                val thirdCandle = closed[patternIndex]
                if (thirdCandle.low > firstCandle.high) {
                    val fvgLow = firstCandle.high
                    val fvgHigh = thirdCandle.low
                    val originIndex = (patternIndex - 1 downTo maxOf(0, patternIndex - 4))
                        .firstOrNull { idx ->
                            val candidate = closed[idx]
                            candidate.close < candidate.open &&
                                fvgLow <= candidate.high && fvgHigh >= candidate.low &&
                                fvgHigh - fvgLow >= (candidate.high - candidate.low) * 0.10
                        }
                    if (originIndex != null) {
                        val origin = closed[originIndex]
                        obFvgZones.add(
                            ObFvgZone(
                                direction = "RISE",
                                low = origin.low,
                                high = origin.high,
                                originEpoch = origin.epoch,
                                fvgLow = fvgLow,
                                fvgHigh = fvgHigh,
                                fvgEpoch = thirdCandle.epoch
                            )
                        )
                    }
                }
                if (thirdCandle.high < firstCandle.low) {
                    val fvgLow = thirdCandle.high
                    val fvgHigh = firstCandle.low
                    val originIndex = (patternIndex - 1 downTo maxOf(0, patternIndex - 4))
                        .firstOrNull { idx ->
                            val candidate = closed[idx]
                            candidate.close > candidate.open &&
                                fvgLow <= candidate.high && fvgHigh >= candidate.low &&
                                fvgHigh - fvgLow >= (candidate.high - candidate.low) * 0.10
                        }
                    if (originIndex != null) {
                        val origin = closed[originIndex]
                        obFvgZones.add(
                            ObFvgZone(
                                direction = "FALL",
                                low = origin.low,
                                high = origin.high,
                                originEpoch = origin.epoch,
                                fvgLow = fvgLow,
                                fvgHigh = fvgHigh,
                                fvgEpoch = thirdCandle.epoch
                            )
                        )
                    }
                }
            }
            val dedupedZones = obFvgZones
                .groupBy { "${it.direction}|${it.originEpoch}" }
                .values
                .mapNotNull { group ->
                    group.minWithOrNull(
                        compareBy<ObFvgZone> { zone ->
                            if (zone.direction == "RISE") {
                                kotlin.math.abs(zone.high - zone.fvgLow)
                            } else {
                                kotlin.math.abs(zone.fvgHigh - zone.low)
                            }
                        }.thenBy { it.fvgEpoch }
                    )
                }

            fun zoneClosedThrough(
                zone: ObFvgZone,
                fromExclusiveEpoch: Long,
                untilInclusiveEpoch: Long
            ): Boolean = closed.any { candle ->
                candle.epoch > fromExclusiveEpoch &&
                    candle.epoch <= untilInclusiveEpoch &&
                    if (zone.direction == "RISE") candle.close < zone.low
                    else candle.close > zone.high
            }

            val utcDayStartEpoch = (nowSec / 86400L) * 86400L
            val leg2Zones = listOf("RISE", "FALL").mapNotNull { zoneDirection ->
                dedupedZones
                    .filter { zone ->
                        zone.direction == zoneDirection &&
                            zone.originEpoch < utcDayStartEpoch &&
                            zone.fvgEpoch < utcDayStartEpoch &&
                            !zoneClosedThrough(
                                zone,
                                zone.fvgEpoch,
                                utcDayStartEpoch - 3600L
                            )
                    }
                    .maxWithOrNull(
                        compareBy<ObFvgZone> { it.fvgEpoch }
                            .thenBy { it.originEpoch }
                    )
            }
            leg2ZonesByIndex[symbol] = leg2Zones
            leg2ZoneDayByIndex[symbol] = utcDayStartEpoch

            // Preserve a still-valid restored OB if the current history page
            // does not rebuild it, provided it has not been closed through.
            existingByKey.values.forEach { existing ->
                if (!isValidH1OrderBlock(existing, nowSec)) return@forEach
                val setupStartEpoch = existing.h1SweepEpoch
                if (setupStartEpoch <= lastClosedTradeEpoch(symbol, existing.direction)) return@forEach
                if (rebuiltObs.any { orderBlockKey(it) == orderBlockKey(existing) }) return@forEach
                val sweepIndex = closed.indexOfFirst {
                    it.epoch == existing.h1SweepEpoch
                }
                val breakIndex = closed.indexOfFirst {
                    it.epoch == existing.h1ChochEpoch
                }
                if (sweepIndex >= 0 && breakIndex > sweepIndex) {
                    val sweepCandle = closed[sweepIndex]
                    val sweepValid = if (existing.direction == "RISE") {
                        sweepCandle.low < existing.h1SweepPrice &&
                            sweepCandle.close > existing.h1SweepPrice
                    } else {
                        sweepCandle.high > existing.h1SweepPrice &&
                            sweepCandle.close < existing.h1SweepPrice
                    }
                    val selectedIndex = (
                        breakIndex - 1 downTo (sweepIndex - 2).coerceAtLeast(0)
                    ).firstOrNull { idx ->
                        val candidate = closed[idx]
                        if (existing.direction == "FALL") {
                            candidate.close > candidate.open
                        } else {
                            candidate.close < candidate.open
                        }
                    }
                    val selected = selectedIndex?.let { closed[it] }
                    if (!sweepValid || selected == null ||
                        existing.originEpoch != selected.epoch ||
                        existing.low != selected.low ||
                        existing.high != selected.high
                    ) return@forEach
                }
                val closedThrough = closed.any { candle ->
                    candle.epoch > existing.identifiedEpoch &&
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
                            status = orderBlockStageText(symbol, existing, nowSec)
                        )
                    )
                }
            }

            val rebuiltKeys = rebuiltObs.map { orderBlockKey(it) }.toSet()
            existingByKey.values.forEach { existing ->
                val key = orderBlockKey(existing)
                if (key in rebuiltKeys || existing.consumed) return@forEach
                val dirWord = if (existing.direction == "RISE") "BULLISH" else "BEARISH"
                val closedThrough = closed.any { candle ->
                    candle.epoch > existing.identifiedEpoch &&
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
                .filter { isValidH1OrderBlock(it, nowSec) }
                .distinctBy { orderBlockKey(it) }
                .sortedWith(compareBy<OrderBlockState> { it.originEpoch }.thenBy { it.identifiedEpoch })
                .toMutableList()
            activeLiquiditySweepsByIndex[symbol] = rebuiltSweeps
                .distinctBy { "${it.direction}|${it.sweepEpoch}" }
                .sortedByDescending { it.sweepEpoch }
                .toMutableList()
            syncPrimaryOrderBlock(symbol)
            updateObStatus(symbol)
            saveOrderBlockState(symbol)
            evaluateLeg2EntriesLocked(symbol)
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

            if (ob.touched && ob.touchedEpoch in 1 until ob.identifiedEpoch + 3600L) {
                ob.touched = false
                ob.touchedEpoch = 0L
                ob.touchedCandleHigh = 0.0
                ob.touchedCandleLow = 0.0
                ob.entryObLow = 0.0
                ob.entryObHigh = 0.0
                ob.entryObEpoch = 0L
                ob.entryObIdentifiedEpoch = 0L
                ob.entryObDeadlineEpoch = 0L
                ob.entryObRelocated = false
                ob.m15ObTouched = false
                ob.m15ObTouchEpoch = 0L
                ob.m15ObTouchPrice = 0.0
                ob.m15ObRearmRequired = false
                ob.h1ObRearmRequired = false
                ob.m15FirstTriggerEpoch = 0L
                ob.m15FirstTriggerClose = 0.0
                ob.m15ConfirmationEpoch = 0L
                ob.m15ConfirmationClose = 0.0
                ob.poiInducementPrice = 0.0
                ob.poiInducementEpoch = 0L
                ob.poiInducementSweptEpoch = 0L
                ob.poiGoldenOverlap = false
                ob.poiOpposingZoneDistancePct = 0.0
                ob.m15ExpiredIdentifiedEpoch = 0L
                touchedOrderBlockEpochs.remove("$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}")
                anyStateChanged = true
            }

            if (!ob.touched) {
                val lockedTouchEpoch = touchedOrderBlockEpochs["$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}"] ?: 0L
                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                if (lockedTouchEpoch >= ob.identifiedEpoch + 3600L && lockedTouchEpoch > lastExit) {
                    ob.touched = true
                    ob.touchedEpoch = lockedTouchEpoch
                    anyStateChanged = true
                } else {
                    val firstTouch = closedM15.firstOrNull { candle ->
                        candle.epoch >= ob.identifiedEpoch + 3600L &&
                            candle.epoch > lastExit &&
                            candleOverlapsZone(candle, ob.poiFvgLow, ob.poiFvgHigh)
                    }
                    if (firstTouch != null) {
                        ob.touched = true
                        ob.touchedEpoch = firstTouch.epoch
                        ob.touchedCandleHigh = firstTouch.high
                        ob.touchedCandleLow = firstTouch.low
                        touchedOrderBlockEpochs["$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|${ob.identifiedEpoch}"] = firstTouch.epoch
                        anyStateChanged = true
                    }
                }
            }

            if (ob.touched) {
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


    private fun evaluateLeg2Entries(symbol: String) {
        synchronized(engineLock) { evaluateLeg2EntriesLocked(symbol) }
    }

    // Leg 2: independent 24H Touch. Uses only the latest bullish and
    // bearish OB+FVG zones that existed at the start of the UTC day.
    // Price must mitigate one of those zones today, then a later closed
    // 1H candle must close beyond the inducement. Execution grace is
    // 60 minutes after that trigger candle closes. One Leg 2 per index.
    // Leg 3 Rise/Fall is submitted at the same time as Leg 2 when no
    // Leg 3 is running on this index. Leg 1 is standalone and does not
    // open Leg 3. Leg 2/Leg 3 do not close with the Leg 1 basket or
    // with each other. No direction lock and no re-entry.
    private fun evaluateLeg2EntriesLocked(symbol: String) {
        if (!autoTradingEnabled || !accountConnected) return
        val nowSec = System.currentTimeMillis() / 1000L
        val utcDayStartEpoch = (nowSec / 86400L) * 86400L
        if (leg2ZoneDayByIndex[symbol] != utcDayStartEpoch) return
        val zones = leg2ZonesByIndex[symbol].orEmpty()
        if (zones.isEmpty()) return
        if (positions.values.any {
                it.symbol == symbol && it.role.startsWith("LEG_2") &&
                    it.status != "CLOSED" && !it.status.startsWith("ERROR")
            }
        ) return
        if (!canOpenNewTradeByPolicy()) return
        val stake = roundStake(dailyCapital * 0.01)
        val leg3Occupied = positions.values.any {
            it.symbol == symbol && it.role.startsWith("LEG_3") &&
                it.status != "CLOSED" && !it.status.startsWith("ERROR")
        }
        if (stake <= 0.0 ||
            availableBalance + 0.000001 < stake + reservedStake()
        ) return
        // Leg 2 must not be blocked merely because balance cannot also
        // fund Leg 3. In that case Leg 2 executes and Leg 3 is blocked.
        val leg3Funded = !leg3Occupied &&
            availableBalance + 0.000001 >= stake * 2.0 + reservedStake()

        val closed = candlesByIndex[symbol].orEmpty()
            .sortedBy { it.epoch }
            .filter { it.epoch + 3600L <= nowSec }
        if (closed.size < 30) return
        val (swingHighs, swingLows) = structuralSwings(closed, radius = 2)

        var bestZone: ObFvgZone? = null
        var bestMitigation: DerivApiClient.Candle? = null
        var bestTrigger: DerivApiClient.Candle? = null
        var bestInducementPrice = 0.0
        var bestInducementEpoch = 0L
        var bestSetupKey = ""

        for (zone in zones) {
            val unionLow = minOf(zone.low, zone.fvgLow)
            val unionHigh = maxOf(zone.high, zone.fvgHigh)
            for (mitigationIndex in closed.indices) {
                val mitigation = closed[mitigationIndex]
                if (mitigation.epoch < utcDayStartEpoch) continue
                if (mitigation.epoch < zone.fvgEpoch + 3600L) continue
                if (!candleOverlapsZone(mitigation, unionLow, unionHigh)) continue
                val previous = closed.getOrNull(mitigationIndex - 1)
                if (previous != null &&
                    candleOverlapsZone(previous, unionLow, unionHigh)
                ) continue

                val closedThroughBeforeMitigation = closed.any { candle ->
                    candle.epoch >= utcDayStartEpoch &&
                        candle.epoch < mitigation.epoch &&
                        if (zone.direction == "RISE") candle.close < zone.low
                        else candle.close > zone.high
                }
                if (closedThroughBeforeMitigation) continue

                val inducement = if (zone.direction == "RISE") {
                    swingHighs.lastOrNull {
                        it.first < mitigationIndex && it.second > zone.high
                    }
                } else {
                    swingLows.lastOrNull {
                        it.first < mitigationIndex && it.second < zone.low
                    }
                }
                val inducementPrice = inducement?.second
                    ?: if (zone.direction == "RISE") zone.high else zone.low
                val inducementEpoch = inducement?.let { closed[it.first].epoch }
                    ?: zone.originEpoch

                var trigger: DerivApiClient.Candle? = null
                for (idx in mitigationIndex + 1..closed.lastIndex) {
                    val candle = closed[idx]
                    val invalidated = if (zone.direction == "RISE") {
                        candle.close < zone.low
                    } else {
                        candle.close > zone.high
                    }
                    if (invalidated) break
                    val beyondInducement = if (zone.direction == "RISE") {
                        candle.close > inducementPrice
                    } else {
                        candle.close < inducementPrice
                    }
                    if (beyondInducement) {
                        trigger = candle
                        break
                    }
                }
                val triggerCandle = trigger ?: continue
                val graceSec = nowSec - (triggerCandle.epoch + 3600L)
                if (graceSec !in 0L..3600L) continue

                val setupKey = "$symbol|LEG_2|${zone.direction}|$utcDayStartEpoch|" +
                    "${zone.originEpoch}|${zone.fvgEpoch}|${mitigation.epoch}|" +
                    "${triggerCandle.epoch}"
                if (setupKey in consumedEngineSignals) continue
                if (bestTrigger == null || triggerCandle.epoch < bestTrigger.epoch) {
                    bestZone = zone
                    bestMitigation = mitigation
                    bestTrigger = triggerCandle
                    bestInducementPrice = inducementPrice
                    bestInducementEpoch = inducementEpoch
                    bestSetupKey = setupKey
                }
            }
        }

        val zone = bestZone ?: return
        val mitigation = bestMitigation ?: return
        val trigger = bestTrigger ?: return
        val today = utcDayKey(nowSec)
        val originalId = "LEG2-$today-$symbol-${UUID.randomUUID()}"
        val dirWord = if (zone.direction == "RISE") "BULLISH" else "BEARISH"
        val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
        fun ts(epoch: Long): String = if (epoch > 0L) fmt.format(Date(epoch * 1000L)) else "N/A"

        val submitted = openPosition(
            symbol = symbol,
            direction = zone.direction,
            role = "LEG_2_H1_TOUCH",
            stake = stake,
            originalId = originalId,
            entryMssDirection = "LEG 2 $dirWord H1 OB+FVG",
            entryMssCloseEpoch = zone.originEpoch,
            entryChochDirection = zone.direction,
            entryChochCloseEpoch = trigger.epoch,
            entryMssPrice = bestInducementPrice,
            entryChochPrice = trigger.close,
            entryLastCandleClosePrice = latestPrices[symbol] ?: trigger.close,
            entryLastCandleCloseEpoch = nowSec,
            engineType = "LEG_2_H1_TOUCH_24H",
            setupKey = bestSetupKey,
            durationSecondsOverride = 86400L
        )
        if (!submitted) return
        consumedEngineSignals.add(bestSetupKey)
        positions.values.firstOrNull { it.originalId == originalId }?.apply {
            initialStake = stake
            originalSignalDirection = zone.direction
            auditStage1Text = "LEG 2 · $dirWord LATEST OB+FVG EXISTING AT UTC DAY START · OB ${zone.low}-${zone.high} (origin ${ts(zone.originEpoch)}) · FVG ${zone.fvgLow}-${zone.fvgHigh} (${ts(zone.fvgEpoch)})"
            auditStage2Text = "LEG 2 · ZONE MITIGATED TODAY · 1H CANDLE ${ts(mitigation.epoch)} · ${mitigation.low}-${mitigation.high}"
            auditStage3Text = "LEG 2 · INDUCEMENT $bestInducementPrice (${ts(bestInducementEpoch)})"
            auditStage4Text = "LEG 2 · LATER 1H CLOSE BEYOND INDUCEMENT · CLOSE ${trigger.close} (${ts(trigger.epoch)}) · 60M GRACE"
            auditStage5Text = "LEG 2 · 24H TOUCH · 1% DAILY CAPITAL · INDEPENDENT"
            auditStage6Text = "LEG 2 · PROTECTION ARMS +50% · FLOOR PEAK-30 · CLOSE +92%"
        }

        // Leg 3 executes simultaneously with Leg 2 only. Leg 1 never
        // opens Leg 3. If a Leg 3 is already running on this index,
        // Leg 2 still executes and no second Leg 3 is opened.
        var leg3StatusText = when {
            leg3Occupied -> " · LEG 3 ALREADY RUNNING"
            !leg3Funded -> " · LEG 3 BLOCKED · INSUFFICIENT BALANCE FOR SECOND 1%"
            else -> " · LEG 3 BLOCKED"
        }
        if (leg3Funded) {
            val leg3OriginalId = "LEG3-$today-$symbol-${UUID.randomUUID()}"
            val leg3Submitted = openPosition(
                symbol = symbol,
                direction = zone.direction,
                role = "LEG_3_RISE_FALL",
                stake = stake,
                originalId = leg3OriginalId,
                entryMssDirection = "LEG 2 $dirWord H1 OB+FVG",
                entryMssCloseEpoch = zone.originEpoch,
                entryChochDirection = zone.direction,
                entryChochCloseEpoch = trigger.epoch,
                entryMssPrice = bestInducementPrice,
                entryChochPrice = trigger.close,
                entryLastCandleClosePrice = latestPrices[symbol] ?: trigger.close,
                entryLastCandleCloseEpoch = nowSec,
                engineType = "LEG_3_RISE_FALL_24H",
                setupKey = "$bestSetupKey|LEG_3",
                durationSecondsOverride = 86400L
            )
            if (leg3Submitted) {
                leg3StatusText = " · LEG 3 EXECUTED WITH LEG 2"
                positions.values.firstOrNull { it.originalId == leg3OriginalId }?.apply {
                    initialStake = stake
                    originalSignalDirection = zone.direction
                    auditStage1Text = "LEG 3 · OPENED WITH LEG 2 · $dirWord ${zone.direction}"
                    auditStage2Text = "LEG 3 · 24H RISE/FALL · 1% DAILY CAPITAL · INDEPENDENT"
                    auditStage3Text = "LEG 3 · PROTECTION ARMS +50% · FLOOR PEAK-10 · CLOSE +92%"
                    auditStage4Text = "LEG 3 · DOES NOT CLOSE WITH LEG 1 BASKET OR LEG 2 · NO RE-ENTRY · NO DIRECTION LOCK"
                }
            }
        }
        positions.values.firstOrNull { it.originalId == originalId }?.apply {
            auditStage6Text += leg3StatusText
        }
        savePositions()
    }

    private fun evaluateOriginalEntries(symbol: String, quote: Double) {
        synchronized(engineLock) { evaluateOriginalEntriesLocked(symbol, quote) }
    }

    private fun evaluateOriginalEntriesLocked(symbol: String, quote: Double) {
        if (!autoTradingEnabled || !accountConnected || quote <= 0.0) return
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        val nowSec = System.currentTimeMillis() / 1000L

        // Stage 6 execution gate: OB + FVG only; price mitigates FVG;
        // first opposing 15M candle inside touch hour is the pink OB; a
        // later 15M candle must tap pink and close beyond it within
        // 180 minutes. Execution then has a 15-minute grace.
        // No Ends Outside trade is submitted. Leg 1 is standalone:
        // it never opens Leg 3. Leg 3 opens only with Leg 2.
        // Leg 2/Leg 3 do not block this entry.

        val readyCandidates = activeList
    .filter { m15ExecutionReady(it, nowSec) }
            .sortedWith(
                compareBy<OrderBlockState> { it.m15ConfirmationEpoch }
                    .thenBy { it.entryObIdentifiedEpoch }
                    .thenByDescending { it.originEpoch }
            )
        if (readyCandidates.isEmpty()) return

        for (ob in readyCandidates) {
            if (resetSetupAfterTrade(symbol, ob)) {
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }
            val setupKey = "$symbol|${ob.direction}|${ob.setupMode}|${ob.originEpoch}|" +
                "${ob.h1SweepEpoch}|${ob.oppositeMitigationEpoch}|${ob.identifiedEpoch}|" +
                "${ob.touchedEpoch}|${ob.entryObIdentifiedEpoch}|${ob.m15ObTouchEpoch}|${ob.m15ConfirmationEpoch}"
            if (setupKey in consumedEngineSignals) {
                ob.consumed = true
                activeList.remove(ob)
                activeLiquiditySweepsByIndex[symbol]?.removeAll {
                    it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                }
                syncPrimaryOrderBlock(symbol)
                updateObStatus(symbol)
                saveOrderBlockState(symbol)
                continue
            }

            val directionLockUntil = directionLockUntilEpoch(symbol, ob.direction)
            if (nowSec < directionLockUntil) {
                val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
                clearM15OrderBlock(ob, rememberExpired = true)
                syncPrimaryOrderBlock(symbol)
                val lockFmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
                val lockStatus = "STAGE 6 $dirWord TRIGGER EXPIRED · " +
                    "SAME-DIRECTION LOCK 3H · ${indexLabel(symbol)} $dirWord LOCKED UNTIL " +
                    "${lockFmt.format(Date(directionLockUntil * 1000L))} · " +
                    "WAITING OTHER SIDE OR FRESH TRIGGER"
                directionLockStatus[symbol] = lockStatus
                directionLockStatusUntil[symbol] = directionLockUntil
                obStatus[symbol] = lockStatus
                saveOrderBlockState(symbol)
                continue
            }

            if (positions.values.any {
                    it.symbol == symbol && it.status != "CLOSED" &&
                        !it.status.startsWith("ERROR") &&
                        (it.role == "ORIGINAL" || it.role.startsWith("SCALE_") ||
                            it.role.startsWith("RELAY_") || it.role == "EXISTING")
                }
            ) return

            if (!canOpenNewTradeByPolicy()) {
                obStatus[symbol] = "TARGET REACHED (3% DAILY OR PLAN CAP) · TRADING PAUSED"
                return
            }

            val today = utcDayKey(nowSec)
            val stake = roundStake(dailyCapital * 0.01)
            if (stake <= 0.0 ||
                availableBalance + 0.000001 < stake + reservedStake()
            ) return

            val (weakScore, weakReasons) = weakSetupScore(symbol, ob, quote)
            if (weakScore >= 2) {
                ob.consumed = true
                consumedEngineSignals.add(setupKey)
                activeList.remove(ob)
                activeLiquiditySweepsByIndex[symbol]?.removeAll {
                    it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                }
                if (true) {
                    freshChochDirection.remove(symbol)
                    freshChochEpoch.remove(symbol)
                    freshChochPrice.remove(symbol)
                }
                syncPrimaryOrderBlock(symbol)
                val rejectedFmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
                fun rejectedTs(epoch: Long): String =
                    if (epoch > 0L) rejectedFmt.format(Date(epoch * 1000L)) else "N/A"
                val rejectedStatus = "WEAK SETUP REJECTED · ${indexLabel(symbol)} · " +
                    "${if (ob.direction == "RISE") "BULLISH" else "BEARISH"} · " +
                    "${rejectedTs(nowSec)} · SCORE $weakScore · $weakReasons · " +
                    "1H OB origin ${rejectedTs(ob.originEpoch)}, identified ${rejectedTs(ob.identifiedEpoch)}, " +
                    "touched ${rejectedTs(ob.touchedEpoch)} · SCANNING NEXT SETUP"
                weakRejectedStatus[symbol] = rejectedStatus
                lastWeakRejectionStatus = rejectedStatus
                obStatus[symbol] = rejectedStatus
                postSystemNotification(
                    page = "Home",
                    title = "⚠️ ${indexLabel(symbol)} · WEAK SETUP REJECTED",
                    body = rejectedStatus,
                    notifId = (System.currentTimeMillis() % 90000L).toInt() + 9300,
                    vibrate = false
                )
                saveOrderBlockState(symbol)
                continue
            }
            val originalId = "SMC-M15-$today-$symbol-${UUID.randomUUID()}"
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(epoch: Long): String = if (epoch > 0L) fmt.format(Date(epoch * 1000L)) else "N/A"

            val submitted = openPosition(
                symbol = symbol,
                direction = ob.direction,
                role = "ORIGINAL",
                stake = stake,
                originalId = originalId,
                entryMssDirection = ob.marketStructure,
                entryMssCloseEpoch = ob.originEpoch,
                entryChochDirection = ob.direction,
                entryChochCloseEpoch = ob.m15ObTouchEpoch,
                entryMssPrice = ob.low,
                entryChochPrice = if (ob.m15ObTouchPrice > 0.0) ob.m15ObTouchPrice else quote,
                entryLastCandleClosePrice = quote,
                entryLastCandleCloseEpoch = nowSec,
                engineType = "SMC_DIRECTIONAL",
                setupKey = setupKey
            )
            if (!submitted) return

            positions.values.firstOrNull { it.originalId == originalId }?.apply {
                initialStake = stake
                originalSignalDirection = ob.direction
                auditStage1Text = "1. $dirWord H1 LIQUIDITY SWEEP @ ${ob.h1SweepPrice} (${ts(ob.h1SweepEpoch)})"
                auditStage2Text = "2. $dirWord H1 CHoCH @ ${ob.h1ChochPrice} (${ts(ob.h1ChochEpoch)})"
                auditStage3Text = "3. $dirWord 1H OB + FVG IDENTIFIED · OB ${ob.low}-${ob.high} · FVG ${ob.poiFvgLow}-${ob.poiFvgHigh} (origin ${ts(ob.originEpoch)}, identified ${ts(ob.identifiedEpoch)}, FVG ${ts(ob.poiFvgEpoch)})"
                auditStage4Text = "4. $dirWord H1 FVG MITIGATED (${ts(ob.touchedEpoch)})"
                auditStage5Text = "5. $dirWord ${if (ob.entryObRelocated) "RELOCATED " else ""}PINK 15M OB IDENTIFIED ${ob.entryObLow}-${ob.entryObHigh} (origin ${ts(ob.entryObEpoch)}, identified ${ts(ob.entryObIdentifiedEpoch)}, trigger by ${ts(m15TriggerDeadlineEpoch(ob))})"
                auditStage6Text = "6. $dirWord FIRST-CANDLE PINK TRIGGER · ${ts(ob.m15FirstTriggerEpoch)} TAPPED PINK OB · CLOSE ${ob.m15FirstTriggerClose} ${if (ob.direction == "RISE") "ABOVE PINK HIGH ${ob.entryObHigh}" else "BELOW PINK LOW ${ob.entryObLow}"} · COMPLETED ${ts(ob.m15ConfirmationEpoch)} · NO SECOND CANDLE · WITHIN 180M WINDOW"
            }

            ob.consumed = true
            consumedEngineSignals.add(setupKey)
            activeList.remove(ob)
            activeLiquiditySweepsByIndex[symbol]?.removeAll {
                it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
            }
            if (true) {
                freshChochDirection.remove(symbol)
                freshChochEpoch.remove(symbol)
                freshChochPrice.remove(symbol)
            }
            syncPrimaryOrderBlock(symbol)
            obStatus[symbol] = "STAGE 6 $dirWord SMC EXECUTED (${ob.direction}) · LEG 1 STANDALONE · SCANNING NEXT SETUP"
            saveOrderBlockState(symbol)
            savePositions()
            return
        }
    }


    // Leg 1 and Leg 2 are ONETOUCH. Leg 3 is Rise/Fall (CALL/PUT).
    // Legacy Ends Outside is unchanged.
    private fun contractTypeFor(symbol: String, direction: String, role: String): String = when {
        role.startsWith("LEG_3") -> if (direction == "RISE") "CALL" else "PUT"
        role == "ENDS_OUTSIDE" || direction == "ENDS OUTSIDE" -> "EXPIRYMISS"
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
        val safe = seconds.takeIf { it > 0L } ?: 21600L
        return when {
            safe == 86400L -> 24L to "h"
            safe % 86400L == 0L -> (safe / 86400L) to "d"
            safe % 3600L == 0L -> (safe / 3600L) to "h"
            safe % 60L == 0L -> (safe / 60L) to "m"
            else -> safe to "s"
        }
    }

    private fun cachedContractDurationRange(
        symbol: String,
        contractType: String
    ): Pair<Long, Long>? {
        val raw = contractDurationCache["$symbol|$contractType"] ?: return null
        val parts = raw.split("|")
        if (parts.size != 3) return null
        val minSeconds = parts[0].toLongOrNull() ?: return null
        val maxSeconds = parts[1].toLongOrNull() ?: return null
        val cachedAt = parts[2].toLongOrNull() ?: return null
        if (System.currentTimeMillis() / 1000L - cachedAt > 86400L) return null
        if (minSeconds <= 0L || maxSeconds <= 0L || maxSeconds < minSeconds) return null
        return minSeconds to maxSeconds
    }

    private fun cachedContractDurationSeconds(symbol: String, contractType: String): Long? {
        val range = cachedContractDurationRange(symbol, contractType) ?: return null
        return 21600L.coerceIn(range.first, range.second)
    }

    private fun sendProposalForPosition(position: Position): Boolean {
        val duration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: 21600L)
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
            recordDirectionLockIfBasketClosed(position)
            maybeImmediateReentryAfterQuickClose(position)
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
            savePositions()
            return
        }
        contractDurationCache["${position.symbol}|${position.contractType}"] =
            "$chosenMin|$chosenMax|${System.currentTimeMillis() / 1000L}"
        val requestedDurationSeconds = position.durationSeconds
        if (requestedDurationSeconds > 0L &&
            requestedDurationSeconds !in chosenMin..chosenMax
        ) {
            // Never silently shorten an agreed duration. Leg 2/Leg 3 must
            // be exactly 24H; a scale leg must expire with its original.
            position.status = "ERROR: Requested ${requestedDurationSeconds}s duration not offered for ${position.contractType} ${position.symbol} (offered ${chosenMin}s-${chosenMax}s)"
            position.closedAt = System.currentTimeMillis() / 1000L
            position.canSell = false
            savePositions()
            return
        }
        position.durationSeconds = if (requestedDurationSeconds > 0L) {
            requestedDurationSeconds
        } else {
            21600L.coerceIn(chosenMin, chosenMax)
        }
        if (position.executionEpoch > 0L) {
            position.expiryEpoch = position.executionEpoch + position.durationSeconds
        }
        if (!sendProposalForPosition(position)) {
            position.status = "ERROR: Proposal request could not be sent"
            position.closedAt = System.currentTimeMillis() / 1000L
            position.canSell = false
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
                    (when {
                        role == "ORIGINAL" ->
                            it.role == "ORIGINAL" || it.role.startsWith("SCALE_") ||
                                it.role.startsWith("RELAY_") || it.role == "EXISTING"
                        role.startsWith("LEG_2") -> it.role.startsWith("LEG_2")
                        role.startsWith("LEG_3") -> it.role.startsWith("LEG_3")
                        else ->
                            (it.role == role && it.direction == direction) ||
                                (role.startsWith("SCALE_") && it.role == "EXISTING" &&
                                    it.direction == direction)
                    })
            }
            val sameSetupBlocked = setupKey.isNotBlank() && positions.values.any {
                it.setupKey == setupKey && (
                    (it.status != "CLOSED" && !it.status.startsWith("ERROR")) ||
                        (it.status.startsWith("ERROR") &&
                            nowSec - maxOf(it.closedAt, it.executionEpoch) < 900L)
                    )
            }
            val recentErrorBlocked = role == "ORIGINAL" && positions.values.any {
                it.symbol == symbol && it.direction == direction &&
                    it.status.startsWith("ERROR") &&
                    nowSec - maxOf(it.closedAt, it.executionEpoch) < 900L
            }
            if (alreadyOccupied || sameSetupBlocked || recentErrorBlocked) return false
            if (role == "ORIGINAL" && setupKey.isNotBlank()) {
                if (setupKey in consumedEngineSignals) return false
                // Lock the setup before any Deriv request is sent. A rejected
                // proposal therefore cannot fire the same setup again.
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
        val defaultPct = when (symbol) {
            "R_10", "1HZ10V" -> if (contractType == "EXPIRYMISS") 0.0010 else 0.0025
            "1HZ15V" -> if (contractType == "EXPIRYMISS") 0.0014 else 0.0035
            "R_25", "1HZ25V" -> if (contractType == "EXPIRYMISS") 0.0022 else 0.0055
            "1HZ30V" -> if (contractType == "EXPIRYMISS") 0.0026 else 0.0066
            "R_50", "1HZ50V" -> if (contractType == "EXPIRYMISS") 0.0044 else 0.0110
            "R_75", "1HZ75V" -> if (contractType == "EXPIRYMISS") 0.0068 else 0.0170
            "1HZ90V" -> if (contractType == "EXPIRYMISS") 0.0080 else 0.0200
            else -> if (contractType == "EXPIRYMISS") 0.0090 else 0.0220
        }
        val initialOffset = (refPrice * defaultPct).coerceAtLeast(0.0001)
        p.trailingCloseFloorPrice = initialOffset
        p.trailingCloseAttempts = 1

        val cachedDuration = cachedContractDurationSeconds(symbol, contractType)
        val cachedRange = cachedContractDurationRange(symbol, contractType)
        val submitted = if (durationSecondsOverride > 0L && cachedRange != null &&
            durationSecondsOverride !in cachedRange.first..cachedRange.second
        ) {
            p.status = "ERROR: Requested ${durationSecondsOverride}s duration not offered for $contractType $symbol (offered ${cachedRange.first}s-${cachedRange.second}s)"
            p.closedAt = System.currentTimeMillis() / 1000L
            p.canSell = false
            savePositions()
            true
        } else if (durationSecondsOverride > 0L && cachedRange == null) {
            // Validate the exact agreed duration with Deriv first. This
            // prevents a 24H Leg 2/Leg 3 proposal being sent blindly and
            // rejected without a clear duration error.
            requestContractDuration(p)
        } else if (durationSecondsOverride > 0L) {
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
            if (role == "ORIGINAL" && setupKey.isNotBlank()) {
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
                        matchingOb.consumed = true
                        consumedEngineSignals.add(setupKey)
                        activeOrderBlocksByIndex[sym]?.remove(matchingOb)
                        activeLiquiditySweepsByIndex[sym]?.removeAll {
                            it.direction == matchingOb.direction && it.sweepEpoch == matchingOb.h1SweepEpoch
                        }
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
        .put("marketStructure", ob.marketStructure)
        .put("h1SweepPrice", ob.h1SweepPrice)
        .put("h1SweepEpoch", ob.h1SweepEpoch)
        .put("h1ChochPrice", ob.h1ChochPrice)
        .put("h1ChochEpoch", ob.h1ChochEpoch)
        .put("h1BosPrice", ob.h1BosPrice)
        .put("h1BosEpoch", ob.h1BosEpoch)
        .put("oppositeObLow", ob.oppositeObLow)
        .put("oppositeObHigh", ob.oppositeObHigh)
        .put("oppositeObOriginEpoch", ob.oppositeObOriginEpoch)
        .put("oppositeFvgLow", ob.oppositeFvgLow)
        .put("oppositeFvgHigh", ob.oppositeFvgHigh)
        .put("oppositeFvgEpoch", ob.oppositeFvgEpoch)
        .put("oppositeMitigationEpoch", ob.oppositeMitigationEpoch)
        .put("oppositeMitigationPrice", ob.oppositeMitigationPrice)
        .put("deliveryEpoch", ob.deliveryEpoch)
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
        .put("entryObDeadlineEpoch", ob.entryObDeadlineEpoch)
        .put("entryObRelocated", ob.entryObRelocated)
        .put("m15ObTouched", ob.m15ObTouched)
        .put("m15ObTouchEpoch", ob.m15ObTouchEpoch)
        .put("m15ObTouchPrice", ob.m15ObTouchPrice)
        .put("m15ObRearmRequired", ob.m15ObRearmRequired)
        .put("h1ObRearmRequired", ob.h1ObRearmRequired)
        .put("m15FirstTriggerEpoch", ob.m15FirstTriggerEpoch)
        .put("m15FirstTriggerClose", ob.m15FirstTriggerClose)
        .put("m15ConfirmationEpoch", ob.m15ConfirmationEpoch)
        .put("m15ConfirmationClose", ob.m15ConfirmationClose)
        .put("poiInducementPrice", ob.poiInducementPrice)
        .put("poiInducementEpoch", ob.poiInducementEpoch)
        .put("poiInducementSweptEpoch", ob.poiInducementSweptEpoch)
        .put("poiFvgLow", ob.poiFvgLow)
        .put("poiFvgHigh", ob.poiFvgHigh)
        .put("poiFvgEpoch", ob.poiFvgEpoch)
        .put("poiGoldenOverlap", ob.poiGoldenOverlap)
        .put("poiOpposingZoneDistancePct", ob.poiOpposingZoneDistancePct)
        .put("m15ExpiredIdentifiedEpoch", ob.m15ExpiredIdentifiedEpoch)
        .put("chochEpoch", ob.chochEpoch)
        .put("chochPrice", ob.chochPrice)
        .put("chochClosePrice", ob.chochClosePrice)
        .put("entryPrice", ob.entryPrice)
        .put("entryEpoch", ob.entryEpoch)
        .put("consumed", ob.consumed)
        .put("invalidated", ob.invalidated)
            private fun deserializeOrderBlock(j: JSONObject): OrderBlockState? {
        val savedStructure = j.optString("marketStructure")
        val savedMode = j.optString("setupMode", "REVERSAL")
        if (savedStructure.isBlank() || savedMode != "REVERSAL" || savedStructure.contains("CONTINUATION")) return null
        return OrderBlockState(
            direction = j.getString("direction"),
            low = j.getDouble("low"),
            high = j.getDouble("high"),
            identifiedEpoch = j.getLong("identifiedEpoch"),
            originEpoch = j.optLong("originEpoch", j.optLong("identifiedEpoch")),
            setupMode = savedMode,
            marketStructure = savedStructure,
            h1SweepPrice = j.optDouble("h1SweepPrice", 0.0),
            h1SweepEpoch = j.optLong("h1SweepEpoch", 0L),
            h1ChochPrice = j.optDouble("h1ChochPrice", 0.0),
            h1ChochEpoch = j.optLong("h1ChochEpoch", 0L),
            h1BosPrice = j.optDouble("h1BosPrice", 0.0),
            h1BosEpoch = j.optLong("h1BosEpoch", 0L),
            oppositeObLow = j.optDouble("oppositeObLow", 0.0),
            oppositeObHigh = j.optDouble("oppositeObHigh", 0.0),
            oppositeObOriginEpoch = j.optLong("oppositeObOriginEpoch", 0L),
            oppositeFvgLow = j.optDouble("oppositeFvgLow", 0.0),
            oppositeFvgHigh = j.optDouble("oppositeFvgHigh", 0.0),
            oppositeFvgEpoch = j.optLong("oppositeFvgEpoch", 0L),
            oppositeMitigationEpoch = j.optLong("oppositeMitigationEpoch", 0L),
            oppositeMitigationPrice = j.optDouble("oppositeMitigationPrice", 0.0),
            deliveryEpoch = j.optLong("deliveryEpoch", 0L),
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
            entryObDeadlineEpoch = j.optLong("entryObDeadlineEpoch", 0L),
            entryObRelocated = j.optBoolean("entryObRelocated", false),
            m15ObTouched = j.optBoolean("m15ObTouched", false),
            m15ObTouchEpoch = j.optLong("m15ObTouchEpoch", 0L),
            m15ObTouchPrice = j.optDouble("m15ObTouchPrice", 0.0),
            m15ObRearmRequired = j.optBoolean("m15ObRearmRequired", false),
            h1ObRearmRequired = j.optBoolean("h1ObRearmRequired", false),
            m15FirstTriggerEpoch = j.optLong("m15FirstTriggerEpoch", 0L),
            m15FirstTriggerClose = j.optDouble("m15FirstTriggerClose", 0.0),
            m15ConfirmationEpoch = j.optLong("m15ConfirmationEpoch", 0L),
            m15ConfirmationClose = j.optDouble("m15ConfirmationClose", 0.0),
            poiInducementPrice = j.optDouble("poiInducementPrice", 0.0),
            poiInducementEpoch = j.optLong("poiInducementEpoch", 0L),
            poiInducementSweptEpoch = j.optLong("poiInducementSweptEpoch", 0L),
            poiFvgLow = j.optDouble("poiFvgLow", 0.0),
            poiFvgHigh = j.optDouble("poiFvgHigh", 0.0),
            poiFvgEpoch = j.optLong("poiFvgEpoch", 0L),
            poiGoldenOverlap = j.optBoolean("poiGoldenOverlap", false),
            poiOpposingZoneDistancePct = j.optDouble("poiOpposingZoneDistancePct", 0.0),
            m15ExpiredIdentifiedEpoch = j.optLong("m15ExpiredIdentifiedEpoch", 0L),
            chochEpoch = j.optLong("chochEpoch", 0L),
            chochPrice = j.optDouble("chochPrice", 0.0),
            chochClosePrice = j.optDouble("chochClosePrice", 0.0),
            entryPrice = j.optDouble("entryPrice", 0.0),
            entryEpoch = j.optLong("entryEpoch", 0L),
            consumed = j.optBoolean("consumed", false),
            invalidated = j.optBoolean("invalidated", false)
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
            status = j.optString("status", "WAITING H1 CHoCH")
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
            .putString("weak_rejected_status_$symbol", weakRejectedStatus[symbol] ?: "")
            .putString("last_weak_rejection_status", lastWeakRejectionStatus)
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
        weakRejectedStatus.clear()
        lastWeakRejectionStatus =
            obPrefs.getString("last_weak_rejection_status", "") ?: ""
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
                .distinctBy { orderBlockKey(it) }
                .sortedWith(compareBy<OrderBlockState> { it.originEpoch }.thenBy { it.identifiedEpoch })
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
            obPrefs.getString("weak_rejected_status_$symbol", null)?.takeIf { it.isNotBlank() }?.let { weakRejectedStatus[symbol] = it }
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
        lastPositionsSaveAt = System.currentTimeMillis()
        val array = JSONArray()
        positions.values.forEach { p ->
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
                .put("continuationBasketActive", p.continuationBasketActive)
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
                .put("setupKey", p.setupKey)
                .put("contractType", p.contractType)
                .put("durationSeconds", p.durationSeconds)
                .put("reentryAnchorEpoch", p.reentryAnchorEpoch)
                .put("reentryCount", p.reentryCount)
                .put("reentryTriggered", p.reentryTriggered))
        }
        tradePrefs.edit()
            .putString("positions", array.toString())
            .putStringSet("consumed_engine_signals", consumedEngineSignals.toSet())
            .commit()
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
                    peakProfitRecorded = o.optBoolean("peakProfitRecorded", trailingPeakPercent > 0.0 || trailingActivated)
                    trailingStopPercent = o.optDouble("trailingStopPercent", 0.0)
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
continuationBasketActive = o.optBoolean("continuationBasketActive", false)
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
setupKey = o.optString("setupKey", "")
contractType = o.optString("contractType", "")
durationSeconds = o.optLong("durationSeconds", 0L)
reentryAnchorEpoch = o.optLong("reentryAnchorEpoch", 0L)
reentryCount = o.optInt("reentryCount", 0)
reentryTriggered = o.optBoolean("reentryTriggered", false)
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

    private fun notifyTradeExecuted(position: Position) {
        val label = indexLabel(position.symbol)
        val title = "$label · ${position.direction} EXECUTED"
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
        val title = "$label · ${position.direction} CLOSED"
        val finalPercent = if (position.stake > 0.0) (position.profit / position.stake) * 100.0 else 0.0
        val peakText = if (position.peakProfitRecorded) {
            val peakPercent = maxOf(position.trailingPeakPercent, finalPercent)
            val growthLabel = when {
                peakPercent <= 0.0 -> "NEVER GREW"
                peakPercent < 10.0 -> "WEAK GROWTH"
                peakPercent < 20.0 -> "+10% TO +19% GROWTH"
                peakPercent < 30.0 -> "+20% TO +29% GROWTH"
                else -> "+30%+ GROWTH"
            }
            " · Peak reached: ${String.format(Locale.US, "%+.1f%%", peakPercent)} · $growthLabel"
        } else {
            " · Peak reached: NOT RECORDED"
        }
        val body = "Final P/L: $sign${String.format(Locale.US, "%.${moneyScale()}f", position.profit)} $accountCurrency ($executionMode)$peakText"
        postSystemNotification(
            page = "Trade",
            title = title,
            body = body,
            notifId = (System.currentTimeMillis() % 90000L).toInt() + 8500,
            vibrate = true
        )
    }

    private fun postSystemNotification(page: String, title: String, body: String, notifId: Int, vibrate: Boolean) {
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
        

