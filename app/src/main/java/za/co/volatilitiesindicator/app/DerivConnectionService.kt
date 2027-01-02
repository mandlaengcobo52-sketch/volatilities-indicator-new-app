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
    // No setup time limits: a setup does not expire by age, by an
    // identification window, by a CHoCH window, or by an execution grace.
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
    private val lastEntrySequenceRefreshMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val entryCandleRefreshAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Required sequence: H4 liquidity sweep -> H4 CHoCH -> 4H OB identification
    // -> 4H OB touch -> that 4H candle expires -> H4 and H1 structure agree
    // -> H1 OB + FVG in the same direction -> price balances the FVG
    // -> price mitigates the H1 OB -> that H1 candle closes without closing
    // beyond the OB -> pink 15M OB forms -> a later 15M candle taps pink
    // and closes beyond it -> H4/H1 structure is rechecked -> execution.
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
        val low: Double,
        val high: Double,
        val identifiedEpoch: Long,
        val originEpoch: Long = identifiedEpoch,
        val setupMode: String = "REVERSAL",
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
        var h4StructureDirection: String = "",
        var h4StructureEpoch: Long = 0L,
        var h4StructurePrice: Double = 0.0,
        var h1StructureDirection: String = "",
        var h1StructureEpoch: Long = 0L,
        var h1StructurePrice: Double = 0.0,
        var h1ObLow: Double = 0.0,
        var h1ObHigh: Double = 0.0,
        var h1ObEpoch: Long = 0L,
        var h1ObIdentifiedEpoch: Long = 0L,
        var fvgLow: Double = 0.0,
        var fvgHigh: Double = 0.0,
        var fvgEpoch: Long = 0L,
        var fvgIdentifiedEpoch: Long = 0L,
        var fvgBalanced: Boolean = false,
        var fvgBalancedEpoch: Long = 0L,
        var fvgBalancedPrice: Double = 0.0,
        var h1ObMitigationEpoch: Long = 0L,
        var h1ObMitigationPrice: Double = 0.0,
        var h1ObMitigatedEndEpoch: Long = 0L,
        var h1ObMitigationClose: Double = 0.0,
        var structureRecheckEpoch: Long = 0L,
        // entryOb* is the pink 15M OB. The legacy field names are kept so
        // saved state and the web pipeline remain readable.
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
        var m15ExpiredIdentifiedEpoch: Long = 0L,
        var chochEpoch: Long = 0L,
        var chochPrice: Double = 0.0,
        var chochClosePrice: Double = 0.0,
        var entryPrice: Double = 0.0,
        var entryEpoch: Long = 0L,
        var consumed: Boolean = false,
        var invalidated: Boolean = false
    )

    private data class StructureEvent(
        val direction: String,
        val epoch: Long,
        val price: Double
    )

    private data class EntrySequenceCandidate(
        val progress: Int,
        val h1ObLow: Double,
        val h1ObHigh: Double,
        val h1ObEpoch: Long,
        val h1ObIdentifiedEpoch: Long,
        val fvgLow: Double,
        val fvgHigh: Double,
        val fvgEpoch: Long,
        val fvgIdentifiedEpoch: Long,
        val fvgBalancedEpoch: Long,
        val fvgBalancedPrice: Double,
        val h1ObMitigationEpoch: Long,
        val h1ObMitigationPrice: Double,
        val h1ObMitigatedEndEpoch: Long,
        val h1ObMitigationClose: Double,
        val pinkLow: Double,
        val pinkHigh: Double,
        val pinkEpoch: Long,
        val pinkIdentifiedEpoch: Long,
        val pinkTouchEpoch: Long,
        val pinkTouchPrice: Double,
        val confirmationEpoch: Long,
        val confirmationClose: Double
    )

    data class LiquiditySweepState(
        val direction: String,
        val level: Double,
        val sweepEpoch: Long,
        var extremePrice: Double = 0.0,
        var chochPrice: Double = 0.0,
        var chochEpoch: Long = 0L,
        var status: String = "WAITING H4 CHoCH"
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
                candlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
                latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
            }
        }
    }
    fun onManualRefreshM15(symbol: String) {
        candlesByIndex[symbol]?.let { evaluateOrderBlockTouchState(symbol, it) }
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
                candlesByIndex.forEach { (symbol, candles) -> evaluateOrderBlockTouchState(symbol, candles) }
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
                    candlesByIndex[symbol]?.let { evaluateOrderBlockTouchState(symbol, it) }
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
                val nowSec = System.currentTimeMillis() / 1000L
                val latestClosedEpoch = sorted.lastOrNull { it.epoch + 900L <= nowSec }?.epoch ?: 0L
                if (latestClosedEpoch > 0L && lastM15EvalEpoch[symbol] != latestClosedEpoch) {
                    lastM15EvalEpoch[symbol] = latestClosedEpoch
                    candlesByIndex[symbol]?.let { evaluateOrderBlockTouchState(symbol, it) }
                    if (accountConnected && autoTradingEnabled) {
                        latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
                    }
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
                    candlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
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
        val executionReady = ob != null && m15ExecutionReady(ob, nowSec)
        val executionWindowEndsEpoch = 0L
        return JSONObject()
            .put("direction", direction)
            .put("running", running)
            .put("stage1", running || ob != null || (sweepLevel > 0.0 && sweepEpoch > 0L))
            .put("stage2", running || ob != null || (chochLevel > 0.0 && chochEpoch > 0L))
            .put("stage3", running || ob != null)
            .put("stage4", running || (ob != null && ob.touched))
            .put("stage5", running || (ob != null && hasH1ObFvg(ob)))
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
            .put("h4_structure_direction", ob?.h4StructureDirection ?: "")
            .put("h4_structure_epoch", ob?.h4StructureEpoch ?: 0L)
            .put("h1_structure_direction", ob?.h1StructureDirection ?: "")
            .put("h1_structure_epoch", ob?.h1StructureEpoch ?: 0L)
            .put("h1_ob_low", ob?.h1ObLow ?: 0.0)
            .put("h1_ob_high", ob?.h1ObHigh ?: 0.0)
            .put("h1_ob_epoch", ob?.h1ObEpoch ?: 0L)
            .put("h1_ob_identified_epoch", ob?.h1ObIdentifiedEpoch ?: 0L)
            .put("fvg_low", ob?.fvgLow ?: 0.0)
            .put("fvg_high", ob?.fvgHigh ?: 0.0)
            .put("fvg_epoch", ob?.fvgEpoch ?: 0L)
            .put("fvg_identified_epoch", ob?.fvgIdentifiedEpoch ?: 0L)
            .put("fvg_balanced", ob?.fvgBalanced ?: false)
            .put("fvg_balanced_epoch", ob?.fvgBalancedEpoch ?: 0L)
            .put("h1_ob_mitigation_epoch", ob?.h1ObMitigationEpoch ?: 0L)
            .put("h1_ob_mitigated_end_epoch", ob?.h1ObMitigatedEndEpoch ?: 0L)
            .put("pink_ob_low", ob?.entryObLow ?: 0.0)
            .put("pink_ob_high", ob?.entryObHigh ?: 0.0)
            .put("pink_ob_epoch", ob?.entryObEpoch ?: 0L)
            .put("pink_ob_identified_epoch", ob?.entryObIdentifiedEpoch ?: 0L)
            .put("pink_ob_touched", ob?.m15ObTouched ?: false)
            .put("pink_ob_touch_epoch", ob?.m15ObTouchEpoch ?: 0L)
            .put("m15_ob_low", ob?.entryObLow ?: 0.0)
            .put("m15_ob_high", ob?.entryObHigh ?: 0.0)
            .put("m15_ob_epoch", ob?.entryObEpoch ?: 0L)
            .put("m15_ob_identified_epoch", ob?.entryObIdentifiedEpoch ?: 0L)
            .put("m15_ob_touched", ob?.m15ObTouched ?: false)
            .put("m15_ob_touch_epoch", ob?.m15ObTouchEpoch ?: 0L)
            .put("h1_touch_candle_end_epoch", ob?.let { h1TouchCandleEndEpoch(it) } ?: 0L)
            .put("h1_ob_rearm_required", ob?.h1ObRearmRequired ?: false)
            .put("m15_confirmation_epoch", ob?.m15ConfirmationEpoch ?: 0L)
            .put("m15_confirmation_close", ob?.m15ConfirmationClose ?: 0.0)
            .put("execution_ready", executionReady)
            .put("execution_window_ends_epoch", executionWindowEndsEpoch)
            .put(
                "execution_text",
                when {
                    running -> "RUNNING (${runningPos?.stake ?: 0.0} $accountCurrency)"
                    executionReady && !autoTradingEnabled -> "PINK TAP + 15M CLOSE CONFIRMED · READY · AUTO OFF"
                    executionReady -> "PINK TAP + 15M CLOSE CONFIRMED · READY TO EXECUTE"
                    ob != null && hasValidPinkOrderBlock(ob) && ob.m15ConfirmationEpoch > 0L -> "PINK CONFIRMED · WAITING H4/H1 STRUCTURE RECHECK"
                    ob != null && hasValidPinkOrderBlock(ob) && ob.m15ObTouched -> "PINK TAPPED · WAITING 15M CLOSE BEYOND PINK"
                    ob != null && hasValidPinkOrderBlock(ob) -> "PINK IDENTIFIED · WAITING PINK TAP"
                    ob != null && hasH1ObFvg(ob) && ob.h1ObMitigatedEndEpoch > 0L -> "H1 OB MITIGATED · WAITING PINK FORMATION"
                    ob != null && hasH1ObFvg(ob) && ob.h1ObMitigationEpoch > 0L -> "H1 OB MITIGATED · WAITING H1 CANDLE CLOSE"
                    ob != null && hasH1ObFvg(ob) && ob.fvgBalanced -> "FVG BALANCED · WAITING H1 OB MITIGATION"
                    ob != null && hasH1ObFvg(ob) -> "H1 OB + FVG IDENTIFIED · WAITING FVG BALANCE"
                    ob != null && ob.touched && nowSec < h1TouchCandleEndEpoch(ob) -> "WAITING 4H TOUCH CANDLE EXPIRY"
                    ob != null && ob.touched -> "WAITING H4/H1 STRUCTURE + H1 OB + FVG"
                    ob != null -> "WAITING 4H OB TOUCH"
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
                        .put("h4_structure_direction", ob.h4StructureDirection)
                        .put("h1_structure_direction", ob.h1StructureDirection)
                        .put("h1_ob_low", ob.h1ObLow)
                        .put("h1_ob_high", ob.h1ObHigh)
                        .put("h1_ob_epoch", ob.h1ObEpoch)
                        .put("h1_ob_identified_epoch", ob.h1ObIdentifiedEpoch)
                        .put("fvg_low", ob.fvgLow)
                        .put("fvg_high", ob.fvgHigh)
                        .put("fvg_balanced", ob.fvgBalanced)
                        .put("fvg_balanced_epoch", ob.fvgBalancedEpoch)
                        .put("h1_ob_mitigation_epoch", ob.h1ObMitigationEpoch)
                        .put("h1_ob_mitigated_end_epoch", ob.h1ObMitigatedEndEpoch)
                        .put("pink_ob_low", ob.entryObLow)
                        .put("pink_ob_high", ob.entryObHigh)
                        .put("pink_ob_epoch", ob.entryObEpoch)
                        .put("pink_ob_identified_epoch", ob.entryObIdentifiedEpoch)
                        .put("pink_ob_touched", ob.m15ObTouched)
                        .put("pink_ob_touch_epoch", ob.m15ObTouchEpoch)
                        .put("m15_ob_low", ob.entryObLow)
                        .put("m15_ob_high", ob.entryObHigh)
                        .put("m15_ob_epoch", ob.entryObEpoch)
                        .put("m15_ob_identified_epoch", ob.entryObIdentifiedEpoch)
                        .put("m15_ob_touched", ob.m15ObTouched)
                        .put("m15_ob_touch_epoch", ob.m15ObTouchEpoch)
                        .put("h1_touch_candle_end_epoch", h1TouchCandleEndEpoch(ob))
                        .put("h1_ob_rearm_required", ob.h1ObRearmRequired)
                        .put("m15_confirmation_epoch", ob.m15ConfirmationEpoch)
                        .put("m15_confirmation_close", ob.m15ConfirmationClose)
                        .put("status", orderBlockStageText(ob, System.currentTimeMillis() / 1000L))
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
                            .put("basket_close_pending", p.basketClosePending)
                            .put("basket_close_at_market", p.basketCloseAtMarket)
                            .put("basket_net_percent", p.basketNetPercent)
                            .put("basket_peak_percent", p.basketPeakPercent)
                            .put("basket_stop_percent", p.basketStopPercent)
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
                        val retryDuration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: 10800L)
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
                position.contractId = buy.optLong("contract_id", 0L)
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
                candlesByIndex[closingPosition.symbol]?.let { evaluateOrderBlockTouchState(closingPosition.symbol, it) }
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
            notifyTradeClosed(position)
            savePositions()
            candlesByIndex[position.symbol]?.let { evaluateOrderBlockTouchState(position.symbol, it) }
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
    
    // Progressive profit-protection rule for ORIGINAL and every pyramid leg.
    // Room is larger while profit is developing and smaller when substantial
    // profit is already available and little upside remains:
    //   peak +30% -> floor +15%   peak +45% -> floor +30%
    //   peak +60% -> floor +45%   peak +75% -> floor +65%
    //   peak +85% -> floor +75%   peak +90% -> close
    // Between those anchors the floor moves in 1-point steps: 15 points of
    // room below +75% peak, then 10 points of room from +75% to +90%.
    // Pyramid legs execute only when the ORIGINAL reaches +30% and +60%.
    // Once a pyramid leg is bought, basket-net protection also applies:
    // combined original + pyramid profit is measured in percent of one
    // execution stake, with a minimum +15% net floor and then a floor
    // 15 points below the basket net peak. This stops an equal-size
    // pyramid loss from wiping out the original's protected profit.
    // When the ORIGINAL reaches its floor, the basket net floor or +90%,
    // its pyramid legs close as one basket instead of being left exposed.
    // A pyramid reaching its own floor or +90% closes that leg.
    // Legacy Ends Outside positions keep their previous stepped protection;
    // no new Ends Outside position is created by this rule.
    private fun trailingActivationPercent(role: String, isEndsOutside: Boolean = false): Double = when {
        isEndsOutside -> 30.0
        role == "SECOND" -> 15.0
        role == "THIRD" -> 25.0
        else -> 30.0
    }
    private fun trailingProtectionPercent(peakPercent: Double, role: String = "ORIGINAL", isEndsOutside: Boolean = false): Double {
        if (!peakPercent.isFinite()) return 0.0
        if (isEndsOutside) {
            if (peakPercent < 30.0) return 0.0
            val completedSteps = floor((peakPercent - 30.0) / 10.0).toInt().coerceAtLeast(0)
            return 20.0 + (completedSteps * 10.0)
        }
        return when (role) {
            // Original: trigger +30%, protects +30%, then floor trails
            // 10 points behind peak.
            "ORIGINAL" -> if (peakPercent < 30.0) 0.0
                else maxOf(30.0, floor(peakPercent - 10.0))
            // Second: trigger +15%, protects +10%, then floor trails
            // 5 points behind peak.
            "SECOND" -> if (peakPercent < 15.0) 0.0
                else maxOf(10.0, floor(peakPercent - 5.0))
            // Third: trigger +25%, protects +20%, then floor trails
            // 5 points behind peak.
            "THIRD" -> if (peakPercent < 25.0) 0.0
                else maxOf(20.0, floor(peakPercent - 5.0))
            else -> when {
                peakPercent >= 90.0 -> 90.0
                peakPercent >= 75.0 -> floor(peakPercent - 10.0)
                peakPercent >= 30.0 -> floor(peakPercent - 15.0)
                else -> 0.0
            }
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
        val isThreeLeg = position.role == "ORIGINAL" ||
            position.role == "SECOND" || position.role == "THIRD"
        val hardTpTriggerPct = if (isEndsOutside) 57.0 else 90.0
        val hardTpFloorPct = if (isEndsOutside) 54.0 else 90.0
        val wasActivated = position.trailingActivated
        val oldPeakPercent = position.trailingPeakPercent
        val oldStopPercent = position.trailingStopPercent
position.peakProfitRecorded = true
if (currentPercent > position.trailingPeakPercent) {
    position.trailingPeakPercent = currentPercent
}
        val peakPercent = position.trailingPeakPercent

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
            position.trailingStopPercent = trailingProtectionPercent(
                position.trailingPeakPercent,
                position.role,
                isEndsOutside
            )
        }

        val hardExit = !isThreeLeg && peakPercent >= hardTpTriggerPct &&
            (!isEndsOutside || position.profit > 0.0)
        if (hardExit) {
            position.trailingActivated = true
            position.trailingPeakPercent = peakPercent
            position.trailingStopPercent = hardTpFloorPct
        }
        val floorExit = position.trailingActivated &&
            peakPercent >= trailingActivationPercent(position.role, isEndsOutside) &&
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
        val protectedFloorPercent = if (hardExit && !isEndsOutside) {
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

    private fun isValidH1OrderBlock(ob: OrderBlockState, nowSec: Long): Boolean {
        return !ob.consumed && !ob.invalidated &&
            (ob.direction == "RISE" || ob.direction == "FALL") &&
            ob.low > 0.0 && ob.high > ob.low &&
            ob.setupMode == "REVERSAL" &&
            !ob.marketStructure.contains("CONTINUATION") &&
            ob.h1SweepEpoch > 0L && ob.h1ChochEpoch > ob.h1SweepEpoch &&
            ob.identifiedEpoch >= ob.h1ChochEpoch &&
            ob.identifiedEpoch <= nowSec
    }

    private fun h1TouchCandleEndEpoch(ob: OrderBlockState): Long {
        return if (ob.touchedEpoch > 0L) (ob.touchedEpoch / 14400L) * 14400L + 14400L else 0L
    }

    private fun clearEntrySequence(ob: OrderBlockState, rememberExpired: Boolean = false) {
        if (rememberExpired && ob.entryObIdentifiedEpoch > 0L) {
            ob.m15ExpiredIdentifiedEpoch = maxOf(ob.m15ExpiredIdentifiedEpoch, ob.entryObIdentifiedEpoch)
        }
        ob.h1ObLow = 0.0
        ob.h1ObHigh = 0.0
        ob.h1ObEpoch = 0L
        ob.h1ObIdentifiedEpoch = 0L
        ob.fvgLow = 0.0
        ob.fvgHigh = 0.0
        ob.fvgEpoch = 0L
        ob.fvgIdentifiedEpoch = 0L
        ob.fvgBalanced = false
        ob.fvgBalancedEpoch = 0L
        ob.fvgBalancedPrice = 0.0
        ob.h1ObMitigationEpoch = 0L
        ob.h1ObMitigationPrice = 0.0
        ob.h1ObMitigatedEndEpoch = 0L
        ob.h1ObMitigationClose = 0.0
        ob.structureRecheckEpoch = 0L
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
    }

    private fun hasH1ObFvg(ob: OrderBlockState): Boolean {
        val h4End = h1TouchCandleEndEpoch(ob)
        return ob.touched && h4End > 0L &&
            ob.h1ObLow > 0.0 && ob.h1ObHigh > ob.h1ObLow &&
            ob.h1ObEpoch >= h4End &&
            ob.fvgLow > 0.0 && ob.fvgHigh > ob.fvgLow &&
            ob.fvgEpoch >= h4End &&
            ob.h1ObIdentifiedEpoch >= ob.fvgEpoch + 3600L &&
            ob.fvgIdentifiedEpoch == ob.h1ObIdentifiedEpoch
    }

    private fun hasValidPinkOrderBlock(ob: OrderBlockState): Boolean {
        return hasH1ObFvg(ob) && ob.fvgBalanced &&
            ob.h1ObMitigationEpoch > 0L && ob.h1ObMitigatedEndEpoch > 0L &&
            ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow &&
            ob.entryObEpoch >= ob.h1ObMitigatedEndEpoch &&
            ob.entryObIdentifiedEpoch >= ob.entryObEpoch + 900L
    }

    private fun lastClosedTradeEpoch(symbol: String, direction: String): Long {
        return positions.values
            .filter { it.symbol == symbol && it.direction == direction && it.status == "CLOSED" }
            .maxOfOrNull { maxOf(it.closedAt, it.executionEpoch) } ?: 0L
    }

    private fun m15ExecutionReady(ob: OrderBlockState, nowSec: Long): Boolean {
        val closeBeyond = if (ob.direction == "RISE") {
            ob.m15ConfirmationClose > ob.entryObHigh
        } else {
            ob.m15ConfirmationClose > 0.0 && ob.m15ConfirmationClose < ob.entryObLow
        }
        return isValidH1OrderBlock(ob, nowSec) && hasValidPinkOrderBlock(ob) &&
            ob.m15ObTouched &&
            ob.m15ObTouchEpoch >= ob.entryObIdentifiedEpoch &&
            ob.m15ConfirmationEpoch >= ob.m15ObTouchEpoch + 900L &&
            closeBeyond &&
            ob.h4StructureDirection == ob.direction &&
            ob.h1StructureDirection == ob.direction &&
            ob.structureRecheckEpoch >= ob.m15ConfirmationEpoch &&
            nowSec >= ob.m15ConfirmationEpoch
    }

    private fun orderBlockStageRank(ob: OrderBlockState, nowSec: Long): Int = when {
        m15ExecutionReady(ob, nowSec) -> 6
        hasValidPinkOrderBlock(ob) -> 6
        hasH1ObFvg(ob) && ob.h1ObMitigatedEndEpoch > 0L -> 5
        hasH1ObFvg(ob) -> 5
        ob.touched -> 4
        else -> 3
    }

    private fun orderBlockStageText(ob: OrderBlockState, nowSec: Long): String {
        val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
        return when {
            m15ExecutionReady(ob, nowSec) -> "STAGE 6 $dirWord PINK TAP + 15M CLOSE CONFIRMED · EXECUTION READY"
            hasValidPinkOrderBlock(ob) && ob.m15ConfirmationEpoch > 0L -> "STAGE 6 $dirWord PINK CONFIRMED · WAITING H4/H1 STRUCTURE RECHECK"
            hasValidPinkOrderBlock(ob) && ob.m15ObTouched -> "STAGE 6 $dirWord PINK TAPPED · WAITING 15M CLOSE BEYOND PINK"
            hasValidPinkOrderBlock(ob) -> "STAGE 6 $dirWord PINK IDENTIFIED · WAITING PINK TAP"
            hasH1ObFvg(ob) && ob.h1ObMitigatedEndEpoch > 0L -> "STAGE 5 $dirWord H1 OB MITIGATED · WAITING PINK FORMATION"
            hasH1ObFvg(ob) && ob.h1ObMitigationEpoch > 0L -> "STAGE 5 $dirWord H1 OB MITIGATED · WAITING H1 CANDLE CLOSE"
            hasH1ObFvg(ob) && ob.fvgBalanced -> "STAGE 5 $dirWord FVG BALANCED · WAITING H1 OB MITIGATION"
            hasH1ObFvg(ob) -> "STAGE 5 $dirWord H1 OB + FVG IDENTIFIED · WAITING FVG BALANCE"
            ob.touched && nowSec < h1TouchCandleEndEpoch(ob) -> "STAGE 4 $dirWord 4H OB TOUCHED · WAITING 4H CANDLE EXPIRY"
            ob.touched -> "STAGE 4 $dirWord 4H OB TOUCHED · WAITING H4/H1 STRUCTURE + H1 OB + FVG"
            else -> "STAGE 3 $dirWord 4H OB IDENTIFIED · WAITING 4H OB TOUCH"
        }
    }

    private fun primaryOrderBlock(
        list: List<OrderBlockState>,
        direction: String?,
        nowSec: Long
    ): OrderBlockState? {
        // Current setup rule: the latest valid 4H OB for the side governs
        // the pipeline and execution. Older OBs remain in the active list,
        // but an older advanced setup must not be presented or executed as
        // the current setup after a newer OB has been identified. This also
        // keeps the pipeline aligned with the latest OB drawn on the chart.
        return list
            .filter { isValidH1OrderBlock(it, nowSec) && (direction == null || it.direction == direction) }
            .maxWithOrNull(
                compareBy<OrderBlockState> { it.identifiedEpoch }
                    .thenBy { it.originEpoch }
                    .thenBy { it.h1SweepEpoch }
            )
    }

    private fun resetSetupAfterTrade(symbol: String, ob: OrderBlockState): Boolean {
        val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
        if (lastExit <= 0L || !ob.touched || ob.touchedEpoch > lastExit) return false
        ob.touched = false
        ob.touchedEpoch = 0L
        ob.touchedCandleHigh = 0.0
        ob.touchedCandleLow = 0.0
        clearEntrySequence(ob)
        ob.m15ExpiredIdentifiedEpoch = 0L
        touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
        return true
    }

    private fun aggregateClosedCandles(
        candles: List<DerivApiClient.Candle>,
        durationSec: Long,
        nowSec: Long
    ): List<DerivApiClient.Candle> {
        return candles.sortedBy { it.epoch }
            .groupBy { (it.epoch / durationSec) * durationSec }
            .entries.sortedBy { it.key }
            .filter { it.key + durationSec <= nowSec && it.value.isNotEmpty() }
            .map { (epoch, bucket) ->
                val ordered = bucket.sortedBy { it.epoch }
                DerivApiClient.Candle(
                    epoch = epoch,
                    open = ordered.first().open,
                    high = ordered.maxOf { it.high },
                    low = ordered.minOf { it.low },
                    close = ordered.last().close
                )
            }
    }

    private fun structureEvents(
        candles: List<DerivApiClient.Candle>,
        durationSec: Long,
        nowSec: Long
    ): List<StructureEvent> {
        val closed = candles.sortedBy { it.epoch }
            .filter { it.epoch + durationSec <= nowSec }
        if (closed.size < 3) return emptyList()
        val events = ArrayList<StructureEvent>()
        var latestSwingHighIndex = -1
        var latestSwingHigh = 0.0
        var latestSwingLowIndex = -1
        var latestSwingLow = 0.0
        var lastBullishSwingIndex = -1
        var lastBearishSwingIndex = -1

        for (i in 2..closed.lastIndex) {
            val swingIndex = i - 1
            val swing = closed[swingIndex]
            if (swing.high >= closed[swingIndex - 1].high && swing.high > closed[i].high) {
                latestSwingHighIndex = swingIndex
                latestSwingHigh = swing.high
            }
            if (swing.low <= closed[swingIndex - 1].low && swing.low < closed[i].low) {
                latestSwingLowIndex = swingIndex
                latestSwingLow = swing.low
            }
            val candle = closed[i]
            if (latestSwingHighIndex > lastBullishSwingIndex &&
                latestSwingHigh > 0.0 && candle.close > latestSwingHigh
            ) {
                events.add(StructureEvent("RISE", candle.epoch + durationSec, latestSwingHigh))
                lastBullishSwingIndex = latestSwingHighIndex
            } else if (latestSwingLowIndex > lastBearishSwingIndex &&
                latestSwingLow > 0.0 && candle.close < latestSwingLow
            ) {
                events.add(StructureEvent("FALL", candle.epoch + durationSec, latestSwingLow))
                lastBearishSwingIndex = latestSwingLowIndex
            }
        }
        return events
    }

    private fun refreshEntrySequence(
        symbol: String,
        ob: OrderBlockState,
        h1Candles: List<DerivApiClient.Candle>,
        nowSec: Long
    ): Boolean {
        val h4TouchEnd = h1TouchCandleEndEpoch(ob)
        if (!ob.touched || h4TouchEnd <= 0L || nowSec < h4TouchEnd) return false
        val closedH1 = h1Candles.sortedBy { it.epoch }
            .filter { it.epoch + 3600L <= nowSec }
        if (closedH1.isEmpty()) return false
        val m15 = m15CandlesByIndex[symbol].orEmpty().sortedBy { it.epoch }
        val bullish = ob.direction == "RISE"
        val oppositeDirection = if (bullish) "FALL" else "RISE"

        val h1Events = structureEvents(closedH1, 3600L, nowSec)
        val h4Candles = aggregateClosedCandles(closedH1, 14400L, nowSec)
        val h4Events = structureEvents(h4Candles, 14400L, nowSec)

        fun structureAt(events: List<StructureEvent>, epoch: Long): StructureEvent? =
            events.lastOrNull { it.epoch <= epoch }

        fun h4AgreesAt(epoch: Long): Boolean =
            h4Events.none {
                it.direction == oppositeDirection &&
                    it.epoch > ob.h1ChochEpoch && it.epoch <= epoch
            }

        fun isOpposing(candle: DerivApiClient.Candle): Boolean =
            if (bullish) candle.close < candle.open else candle.close > candle.open

        fun overlaps(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean =
            candle.high >= low && candle.low <= high

        fun closesBeyond(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean =
            if (bullish) candle.close > high else candle.close < low

        fun closesThrough(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean =
            if (bullish) candle.close < low else candle.close > high

        val candidates = ArrayList<EntrySequenceCandidate>()

        for (cIndex in 2..closedH1.lastIndex) {
            val a = closedH1[cIndex - 2]
            val b = closedH1[cIndex - 1]
            val c = closedH1[cIndex]
            if (b.epoch < h4TouchEnd || c.epoch < h4TouchEnd) continue

            val fvgLow: Double
            val fvgHigh: Double
            if (bullish) {
                if (a.high >= c.low) continue
                fvgLow = a.high
                fvgHigh = c.low
            } else {
                if (a.low <= c.high) continue
                fvgLow = c.high
                fvgHigh = a.low
            }
            val pairIdentifiedEpoch = c.epoch + 3600L
            if (pairIdentifiedEpoch > nowSec) continue

            // H4 structure comes from the pipeline H4 CHoCH and must not
            // have flipped against the setup. H1 structure must already
            // agree when the H1 OB + FVG pair is identified.
            if (!h4AgreesAt(pairIdentifiedEpoch)) continue
            val h1Structure = structureAt(h1Events, pairIdentifiedEpoch)
            if (h1Structure?.direction != ob.direction) continue

            var h1ObCandle: DerivApiClient.Candle? = null
            for (k in (cIndex - 2) downTo 0) {
                val candle = closedH1[k]
                if (candle.epoch < h4TouchEnd) break
                if (isOpposing(candle)) {
                    h1ObCandle = candle
                    break
                }
            }
            val h1Ob = h1ObCandle ?: continue

            // Balancing means price returns through the full FVG.
            // Mitigation means price then taps/penetrates the H1 OB.
            // 15M candles order the two events inside the H1 candle.
            // If the pair is older than the retained 15M history, H1
            // candles are used for the same ordering.
            val firstM15Epoch = m15.firstOrNull()?.epoch ?: Long.MAX_VALUE
            val useM15Events = firstM15Epoch <= pairIdentifiedEpoch + 900L
            val eventCandles = if (useM15Events) {
                m15.filter { it.epoch >= pairIdentifiedEpoch }
            } else {
                closedH1.filter { it.epoch >= pairIdentifiedEpoch }
            }

            var balancedCandle: DerivApiClient.Candle? = null
            var mitigationCandle: DerivApiClient.Candle? = null
            var sequenceBroken = false
            for (candle in eventCandles) {
                val fullyBalanced = if (bullish) candle.low <= fvgLow else candle.high >= fvgHigh
                if (balancedCandle == null && fullyBalanced) {
                    balancedCandle = candle
                }
                if (balancedCandle != null && overlaps(candle, h1Ob.low, h1Ob.high)) {
                    mitigationCandle = candle
                    break
                }
                if (balancedCandle == null && overlaps(candle, h1Ob.low, h1Ob.high)) {
                    sequenceBroken = true
                    break
                }
            }
            if (sequenceBroken) continue

            val mitigationHourEpoch = mitigationCandle?.let { (it.epoch / 3600L) * 3600L } ?: 0L
            val mitigationH1 = if (mitigationHourEpoch > 0L) {
                closedH1.firstOrNull { it.epoch == mitigationHourEpoch }
            } else null
            if (mitigationH1 != null && closesThrough(mitigationH1, h1Ob.low, h1Ob.high)) continue

            val firstInvalidH1Close = closedH1.firstOrNull { candle ->
                candle.epoch >= pairIdentifiedEpoch &&
                    closesThrough(candle, h1Ob.low, h1Ob.high)
            }
            if (firstInvalidH1Close != null &&
                (mitigationCandle == null || firstInvalidH1Close.epoch < mitigationHourEpoch)
            ) continue

            val mitigatedEndEpoch = mitigationH1?.let { it.epoch + 3600L } ?: 0L
            val mitigationClose = mitigationH1?.close ?: 0.0

            // Pink forms only after the mitigation H1 candle has closed
            // without closing beyond the H1 OB. Pink is the latest
            // opposing 15M candle before a 15M displacement close beyond
            // its far edge. A later 15M candle must tap pink, then a 15M
            // candle must close beyond pink. The tap and close may be in
            // the same 15M candle or on different 15M candles.
            var potentialPink: DerivApiClient.Candle? = null
            var pink: DerivApiClient.Candle? = null
            var pinkIdentifiedEpoch = 0L
            var pinkTouchCandle: DerivApiClient.Candle? = null
            var confirmationCandle: DerivApiClient.Candle? = null

            if (mitigatedEndEpoch > 0L) {
                for (candle in m15) {
                    if (candle.epoch < mitigatedEndEpoch) continue
                    val closed = candle.epoch + 900L <= nowSec
                    val activePink = pink

                    if (activePink != null && candle.epoch >= pinkIdentifiedEpoch) {
                        if (pinkTouchCandle == null && overlaps(candle, activePink.low, activePink.high)) {
                            pinkTouchCandle = candle
                        }
                        val touchCandle = pinkTouchCandle
                        // Confirmation may close in the tap candle itself
                        // or in any later 15M candle after the tap.
                        if (touchCandle != null && closed &&
                            candle.epoch >= touchCandle.epoch &&
                            closesBeyond(candle, activePink.low, activePink.high)
                        ) {
                            confirmationCandle = candle
                            break
                        }
                        if (closed && closesThrough(candle, activePink.low, activePink.high)) {
                            pink = null
                            pinkIdentifiedEpoch = 0L
                            pinkTouchCandle = null
                            potentialPink = if (isOpposing(candle)) candle else null
                            continue
                        }
                    }

                    val potential = potentialPink
                    if (potential != null && closed && candle.epoch > potential.epoch) {
                        if (closesBeyond(candle, potential.low, potential.high)) {
                            // A newer pink replaces an untouched older pink.
                            // Once pink has been tapped, that pink governs
                            // until confirmation or invalidation.
                            if (pink == null || pinkTouchCandle == null) {
                                pink = potential
                                pinkIdentifiedEpoch = candle.epoch + 900L
                                pinkTouchCandle = null
                            }
                            potentialPink = null
                            continue
                        }
                        if (closesThrough(candle, potential.low, potential.high)) {
                            potentialPink = null
                        }
                    }

                    if (closed && isOpposing(candle)) {
                        potentialPink = candle
                    }
                }
            }

            val confirmationEpoch = confirmationCandle?.let { it.epoch + 900L } ?: 0L
            if (firstInvalidH1Close != null && mitigatedEndEpoch > 0L &&
                firstInvalidH1Close.epoch >= mitigationHourEpoch &&
                (confirmationEpoch == 0L || firstInvalidH1Close.epoch + 3600L <= confirmationEpoch)
            ) continue

            val progress = when {
                confirmationCandle != null -> 6
                pinkTouchCandle != null -> 5
                pink != null -> 4
                mitigatedEndEpoch > 0L -> 3
                mitigationCandle != null -> 2
                balancedCandle != null -> 1
                else -> 0
            }

            candidates.add(
                EntrySequenceCandidate(
                    progress = progress,
                    h1ObLow = h1Ob.low,
                    h1ObHigh = h1Ob.high,
                    h1ObEpoch = h1Ob.epoch,
                    h1ObIdentifiedEpoch = pairIdentifiedEpoch,
                    fvgLow = fvgLow,
                    fvgHigh = fvgHigh,
                    fvgEpoch = b.epoch,
                    fvgIdentifiedEpoch = pairIdentifiedEpoch,
                    fvgBalancedEpoch = balancedCandle?.epoch ?: 0L,
                    fvgBalancedPrice = if (balancedCandle != null) {
                        if (bullish) fvgLow else fvgHigh
                    } else 0.0,
                    h1ObMitigationEpoch = mitigationCandle?.epoch ?: 0L,
                    h1ObMitigationPrice = mitigationCandle?.let { candle ->
                        if (bullish) maxOf(candle.low, h1Ob.low) else minOf(candle.high, h1Ob.high)
                    } ?: 0.0,
                    h1ObMitigatedEndEpoch = mitigatedEndEpoch,
                    h1ObMitigationClose = mitigationClose,
                    pinkLow = pink?.low ?: 0.0,
                    pinkHigh = pink?.high ?: 0.0,
                    pinkEpoch = pink?.epoch ?: 0L,
                    pinkIdentifiedEpoch = pinkIdentifiedEpoch,
                    pinkTouchEpoch = pinkTouchCandle?.epoch ?: 0L,
                    pinkTouchPrice = run {
                        val pinkZone = pink
                        val touchZone = pinkTouchCandle
                        if (pinkZone != null && touchZone != null) {
                            if (bullish) maxOf(touchZone.low, pinkZone.low)
                            else minOf(touchZone.high, pinkZone.high)
                        } else 0.0
                    },
                    confirmationEpoch = confirmationEpoch,
                    confirmationClose = confirmationCandle?.close ?: 0.0
                )
            )
        }

        val chosen = candidates.maxWithOrNull(
            compareBy<EntrySequenceCandidate> { it.progress }
                .thenBy { it.fvgIdentifiedEpoch }
                .thenBy { it.h1ObEpoch }
        )

        val latestH4Event = structureAt(h4Events, nowSec)
        val currentH4Direction: String
        val currentH4Epoch: Long
        val currentH4Price: Double
        if (latestH4Event != null && latestH4Event.epoch > ob.h1ChochEpoch) {
            currentH4Direction = latestH4Event.direction
            currentH4Epoch = latestH4Event.epoch
            currentH4Price = latestH4Event.price
        } else {
            currentH4Direction = ob.direction
            currentH4Epoch = ob.h1ChochEpoch
            currentH4Price = ob.h1ChochPrice
        }
        val latestH1Event = structureAt(h1Events, nowSec)
        val currentH1Direction = latestH1Event?.direction ?: ""
        val currentH1Epoch = latestH1Event?.epoch ?: 0L
        val currentH1Price = latestH1Event?.price ?: 0.0

        val before = listOf<Any>(
            ob.h4StructureDirection, ob.h4StructureEpoch, ob.h4StructurePrice,
            ob.h1StructureDirection, ob.h1StructureEpoch, ob.h1StructurePrice,
            ob.h1ObLow, ob.h1ObHigh, ob.h1ObEpoch, ob.h1ObIdentifiedEpoch,
            ob.fvgLow, ob.fvgHigh, ob.fvgEpoch, ob.fvgIdentifiedEpoch,
            ob.fvgBalanced, ob.fvgBalancedEpoch, ob.fvgBalancedPrice,
            ob.h1ObMitigationEpoch, ob.h1ObMitigationPrice,
            ob.h1ObMitigatedEndEpoch, ob.h1ObMitigationClose,
            ob.entryObLow, ob.entryObHigh, ob.entryObEpoch, ob.entryObIdentifiedEpoch,
            ob.m15ObTouched, ob.m15ObTouchEpoch, ob.m15ObTouchPrice,
            ob.m15ConfirmationEpoch, ob.m15ConfirmationClose
        ).joinToString("|")

        ob.h4StructureDirection = currentH4Direction
        ob.h4StructureEpoch = currentH4Epoch
        ob.h4StructurePrice = currentH4Price
        ob.h1StructureDirection = currentH1Direction
        ob.h1StructureEpoch = currentH1Epoch
        ob.h1StructurePrice = currentH1Price

        if (chosen == null) {
            val hadSequence = ob.h1ObLow > 0.0 || ob.fvgLow > 0.0 || ob.entryObLow > 0.0
            if (hadSequence) clearEntrySequence(ob)
            ob.h4StructureDirection = currentH4Direction
            ob.h4StructureEpoch = currentH4Epoch
            ob.h4StructurePrice = currentH4Price
            ob.h1StructureDirection = currentH1Direction
            ob.h1StructureEpoch = currentH1Epoch
            ob.h1StructurePrice = currentH1Price
        } else {
            ob.h1ObLow = chosen.h1ObLow
            ob.h1ObHigh = chosen.h1ObHigh
            ob.h1ObEpoch = chosen.h1ObEpoch
            ob.h1ObIdentifiedEpoch = chosen.h1ObIdentifiedEpoch
            ob.fvgLow = chosen.fvgLow
            ob.fvgHigh = chosen.fvgHigh
            ob.fvgEpoch = chosen.fvgEpoch
            ob.fvgIdentifiedEpoch = chosen.fvgIdentifiedEpoch
            ob.fvgBalanced = chosen.fvgBalancedEpoch > 0L
            ob.fvgBalancedEpoch = chosen.fvgBalancedEpoch
            ob.fvgBalancedPrice = chosen.fvgBalancedPrice
            ob.h1ObMitigationEpoch = chosen.h1ObMitigationEpoch
            ob.h1ObMitigationPrice = chosen.h1ObMitigationPrice
            ob.h1ObMitigatedEndEpoch = chosen.h1ObMitigatedEndEpoch
            ob.h1ObMitigationClose = chosen.h1ObMitigationClose
            ob.entryObLow = chosen.pinkLow
            ob.entryObHigh = chosen.pinkHigh
            ob.entryObEpoch = chosen.pinkEpoch
            ob.entryObIdentifiedEpoch = chosen.pinkIdentifiedEpoch
            ob.m15ObTouched = chosen.pinkTouchEpoch > 0L
            ob.m15ObTouchEpoch = chosen.pinkTouchEpoch
            ob.m15ObTouchPrice = chosen.pinkTouchPrice
            ob.m15ObRearmRequired = false
            ob.h1ObRearmRequired = false
            ob.m15ConfirmationEpoch = chosen.confirmationEpoch
            ob.m15ConfirmationClose = chosen.confirmationClose
            if (chosen.confirmationEpoch > 0L) {
                ob.structureRecheckEpoch = maxOf(ob.structureRecheckEpoch, nowSec)
            } else {
                ob.structureRecheckEpoch = 0L
            }
        }

        val after = listOf<Any>(
            ob.h4StructureDirection, ob.h4StructureEpoch, ob.h4StructurePrice,
            ob.h1StructureDirection, ob.h1StructureEpoch, ob.h1StructurePrice,
            ob.h1ObLow, ob.h1ObHigh, ob.h1ObEpoch, ob.h1ObIdentifiedEpoch,
            ob.fvgLow, ob.fvgHigh, ob.fvgEpoch, ob.fvgIdentifiedEpoch,
            ob.fvgBalanced, ob.fvgBalancedEpoch, ob.fvgBalancedPrice,
            ob.h1ObMitigationEpoch, ob.h1ObMitigationPrice,
            ob.h1ObMitigatedEndEpoch, ob.h1ObMitigationClose,
            ob.entryObLow, ob.entryObHigh, ob.entryObEpoch, ob.entryObIdentifiedEpoch,
            ob.m15ObTouched, ob.m15ObTouchEpoch, ob.m15ObTouchPrice,
            ob.m15ConfirmationEpoch, ob.m15ConfirmationClose
        ).joinToString("|")

        return before != after ||
            (ob.m15ConfirmationEpoch > 0L && ob.structureRecheckEpoch < ob.m15ConfirmationEpoch)
    }

    private fun updateObStatus(symbol: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        val primary = primaryOrderBlock(activeOrderBlocksByIndex[symbol].orEmpty(), null, nowSec)
        obStatus[symbol] = when {
            primary != null -> orderBlockStageText(primary, nowSec)
            activeLiquiditySweepsByIndex[symbol].orEmpty().isNotEmpty() ->
                "STAGE 1-2 · MONITORING H4 LIQUIDITY SWEEPS AND CHoCH"
            else -> "WAITING FOR H4 LIQUIDITY SWEEP"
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
            if (nowSec < ob.identifiedEpoch + 14400L) continue

            if (!ob.touched && priceInZone(quote, ob.low, ob.high)) {
                ob.touched = true
                ob.touchedEpoch = nowSec
                ob.touchedCandleHigh = quote
                ob.touchedCandleLow = quote
                touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = nowSec
                stateChanged = true
            }

            if (ob.touched) {
                val h1 = candlesByIndex[symbol].orEmpty()
                val nowMs = System.currentTimeMillis()
                val lastRefreshMs = lastEntrySequenceRefreshMs[symbol] ?: 0L
                if (h1.isNotEmpty() && nowMs - lastRefreshMs >= 5000L) {
                    lastEntrySequenceRefreshMs[symbol] = nowMs
                    if (refreshEntrySequence(symbol, ob, h1, nowSec)) stateChanged = true
                }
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
                        status = orderBlockStageText(ob, nowSec)
                    )
                )
            } else {
                existing.chochPrice = ob.h1ChochPrice
                existing.chochEpoch = ob.h1ChochEpoch
                existing.status = orderBlockStageText(ob, nowSec)
            }
        }
        val retainedSweeps = sweeps
            .distinctBy { "${it.direction}|${it.sweepEpoch}" }
            .sortedByDescending { it.sweepEpoch }
            .toMutableList()
        activeLiquiditySweepsByIndex[symbol] = retainedSweeps

        val bullOb = primaryOrderBlock(active, "RISE", nowSec)
        val bearOb = primaryOrderBlock(active, "FALL", nowSec)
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
                bullishStructure[symbol] = "BULLISH REVERSAL (96H LOW SWEEP → BULLISH 4H CHoCH)"
            } else {
                bullishChochLevel.remove(symbol)
                bullishChochTime.remove(symbol)
                bullishStructure[symbol] = "BULLISH 96H SWEEP"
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
                bearishStructure[symbol] = "BEARISH REVERSAL (96H HIGH SWEEP → BEARISH 4H CHoCH)"
            } else {
                bearishChochLevel.remove(symbol)
                bearishChochTime.remove(symbol)
                bearishStructure[symbol] = "BEARISH 96H SWEEP"
            }
        } else {
            bearishSweepLevel.remove(symbol)
            bearishSweepTime.remove(symbol)
            bearishChochLevel.remove(symbol)
            bearishChochTime.remove(symbol)
            bearishStructure.remove(symbol)
        }

        val primary = primaryOrderBlock(active, null, nowSec)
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

    private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) {
            val nowSec = System.currentTimeMillis() / 1000L
            val closed = aggregateH4(candles).filter { it.epoch + 14400L <= nowSec }
            if (closed.size < 30) return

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
                            break
                        }
                    }
                }
                val obCandle = found ?: return null
                val existing = existingByKey["$direction|$sweepEpoch"]
                if (existing != null && !existing.consumed && !existing.invalidated) {
                    return existing
                }
                val created = OrderBlockState(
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
                val firstTouch = closed.firstOrNull { candle ->
                    candle.epoch >= created.identifiedEpoch + 14400L &&
                        candleOverlapsZone(candle, created.low, created.high)
                }
                if (firstTouch != null) {
                    created.touched = true
                    created.touchedEpoch = firstTouch.epoch
                    created.touchedCandleHigh = firstTouch.high
                    created.touchedCandleLow = firstTouch.low
                    touchedOrderBlockEpochs["$symbol|${created.identifiedEpoch}"] = firstTouch.epoch
                }
                return created
            }

            for (i in 24 until closed.size) {
                val sweepCandle = closed[i]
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
                    if (sweepEpoch <= lastClosedTradeEpoch(symbol, direction)) continue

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
                        rebuiltSweeps.add(
                            LiquiditySweepState(
                                direction = direction,
                                level = sweepLevel,
                                sweepEpoch = sweepEpoch,
                                extremePrice = extremePrice,
                                status = "WAITING H4 CHoCH"
                            )
                        )
                        continue
                    }

                    val breakLevel = targetSwing!!.second
                    val breakEpoch = closed[breakIndex].epoch
                    val structureLabel = if (direction == "FALL") {
                        "BEARISH REVERSAL (96H HIGH SWEEP → BEARISH 4H CHoCH)"
                    } else {
                        "BULLISH REVERSAL (96H LOW SWEEP → BULLISH 4H CHoCH)"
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
                            status = orderBlockStageText(ob, nowSec)
                        )
                    )
                }
            }

            // Preserve a still-valid restored OB if the current history page
            // does not rebuild it, provided it has not been closed through.
            existingByKey.values.forEach { existing ->
                if (!isValidH1OrderBlock(existing, nowSec)) return@forEach
                if (existing.h1SweepEpoch <= lastClosedTradeEpoch(symbol, existing.direction)) return@forEach
                if (rebuiltObs.any {
                        it.direction == existing.direction && it.h1SweepEpoch == existing.h1SweepEpoch
                    }
                ) return@forEach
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
                            status = orderBlockStageText(existing, nowSec)
                        )
                    )
                }
            }

            val rebuiltKeys = rebuiltObs.map { "${it.direction}|${it.h1SweepEpoch}" }.toSet()
            existingByKey.values.forEach { existing ->
                val key = "${existing.direction}|${existing.h1SweepEpoch}"
                if (key in rebuiltKeys || existing.consumed) return@forEach
                val dirWord = if (existing.direction == "RISE") "BULLISH" else "BEARISH"
                val closedThrough = closed.any { candle ->
                    candle.epoch > existing.identifiedEpoch &&
                        if (existing.direction == "RISE") candle.close < existing.low
                        else candle.close > existing.high
                }
                if (closedThrough) {
                    existing.invalidated = true
                    invalidatedSweepEpochs["$symbol|${existing.direction}"] = existing.h1SweepEpoch
                    reportInvalidation(
                        symbol,
                        "$dirWord 4H OB ${existing.low}-${existing.high}",
                        "H4 candle closed through the order block"
                    )
                }
            }

            activeOrderBlocksByIndex[symbol] = rebuiltObs
                .filter { isValidH1OrderBlock(it, nowSec) }
                .distinctBy { "${it.direction}|${it.h1SweepEpoch}|${it.identifiedEpoch}" }
                .sortedBy { it.identifiedEpoch }
                .toMutableList()
            activeLiquiditySweepsByIndex[symbol] = rebuiltSweeps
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
        val closedM15 = candles.sortedBy { it.epoch }.filter { it.epoch + 3600L <= nowSec }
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

            // Legacy 1H CHoCH fields are not part of the required sequence.
            if (ob.chochEpoch != 0L || ob.chochPrice != 0.0 || ob.chochClosePrice != 0.0) {
                ob.chochEpoch = 0L
                ob.chochPrice = 0.0
                ob.chochClosePrice = 0.0
                anyStateChanged = true
            }
            if (resetSetupAfterTrade(symbol, ob)) anyStateChanged = true

            if (ob.touched && ob.touchedEpoch in 1 until ob.identifiedEpoch + 14400L) {
                ob.touched = false
                ob.touchedEpoch = 0L
                ob.touchedCandleHigh = 0.0
                ob.touchedCandleLow = 0.0
                clearEntrySequence(ob)
                ob.m15ExpiredIdentifiedEpoch = 0L
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                anyStateChanged = true
            }

            if (!ob.touched) {
                val lockedTouchEpoch = touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] ?: 0L
                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                if (lockedTouchEpoch >= ob.identifiedEpoch + 14400L && lockedTouchEpoch > lastExit) {
                    ob.touched = true
                    ob.touchedEpoch = lockedTouchEpoch
                    anyStateChanged = true
                } else {
                    val firstTouch = closedM15.firstOrNull { candle ->
                        candle.epoch >= ob.identifiedEpoch + 14400L &&
                            candle.epoch > lastExit &&
                            candleOverlapsZone(candle, ob.low, ob.high)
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

            if (ob.touched) {
                lastEntrySequenceRefreshMs[symbol] = System.currentTimeMillis()
                if (refreshEntrySequence(symbol, ob, candles, nowSec)) anyStateChanged = true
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

        // Stage 6 execution gate: H4/H1 structure agree; H1 OB + FVG;
        // FVG balances first; H1 OB is mitigated; that H1 candle closes
        // without closing beyond the OB; pink forms; a later 15M candle
        // taps pink and closes beyond it; H4/H1 structure is rechecked.
        // No Ends Outside trade is submitted.
        // Only the latest valid OB on each side can execute. An older OB
        // that reached Stage 5/6 before a newer OB was identified is
        // superseded for execution, even though it remains in the list.
        val readyCandidates = listOfNotNull(
            primaryOrderBlock(activeList, "RISE", nowSec),
            primaryOrderBlock(activeList, "FALL", nowSec)
        )
            .filter { m15ExecutionReady(it, nowSec) }
            .sortedByDescending { it.m15ConfirmationEpoch }
        if (readyCandidates.isEmpty()) return

        for (ob in readyCandidates) {
            if (resetSetupAfterTrade(symbol, ob)) {
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }
            val setupKey = "$symbol|${ob.direction}|${ob.h1SweepEpoch}|${ob.identifiedEpoch}|" +
                "${ob.touchedEpoch}|${ob.h1ObIdentifiedEpoch}|${ob.fvgIdentifiedEpoch}|" +
                "${ob.fvgBalancedEpoch}|${ob.h1ObMitigatedEndEpoch}|${ob.entryObIdentifiedEpoch}|" +
                "${ob.m15ObTouchEpoch}|${ob.m15ConfirmationEpoch}"
            val consumedPrefix = "$symbol|${ob.direction}|${ob.h1SweepEpoch}|${ob.identifiedEpoch}|"
            val consumedSuffix = "|${ob.m15ConfirmationEpoch}"
            if (consumedEngineSignals.any { it.startsWith(consumedPrefix) && it.endsWith(consumedSuffix) }) {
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

            if (positions.values.any {
                    it.symbol == symbol && it.status != "CLOSED" &&
                        !it.status.startsWith("ERROR")
                }
            ) return

            if (!canOpenNewTradeByPolicy()) {
                obStatus[symbol] = "TARGET REACHED (3% DAILY OR PLAN CAP) · TRADING PAUSED"
                return
            }

            val today = utcDayKey(nowSec)
            // Three legs opened simultaneously, 2% each, 3-hour lifecycle.
            val stake = roundStake(dailyCapital * 0.02)
            if (stake <= 0.0 || availableBalance + 0.000001 < stake * 3.0 + reservedStake()) return
            val originalId = "SMC-H1-$today-$symbol-${UUID.randomUUID()}"
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(epoch: Long): String = if (epoch > 0L) fmt.format(Date(epoch * 1000L)) else "N/A"

            val submittedLegs = listOf("ORIGINAL", "SECOND", "THIRD").map { legRole ->
                openPosition(
                    symbol = symbol,
                    direction = ob.direction,
                    role = legRole,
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
                    setupKey = if (legRole == "ORIGINAL") setupKey else "$setupKey|$legRole",
                    durationSecondsOverride = 10800L
                )
            }
            if (submittedLegs.none { it }) return

            positions.values.filter { it.originalId == originalId }.forEach { leg -> leg.apply {
                initialStake = stake
                originalSignalDirection = ob.direction
                auditStage1Text = "1. $dirWord H4 LIQUIDITY SWEEP @ ${ob.h1SweepPrice} (${ts(ob.h1SweepEpoch)})"
                auditStage2Text = "2. $dirWord H4 CHoCH @ ${ob.h1ChochPrice} (${ts(ob.h1ChochEpoch)})"
                auditStage3Text = "3. $dirWord 4H OB IDENTIFIED ${ob.low}-${ob.high} (origin ${ts(ob.originEpoch)}, identified ${ts(ob.identifiedEpoch)})"
                auditStage4Text = "4. $dirWord 4H OB TOUCHED (${ts(ob.touchedEpoch)}) · H4 CANDLE ENDED ${ts(h1TouchCandleEndEpoch(ob))}"
                auditStage5Text = "5. $dirWord H4/H1 STRUCTURE AGREE · 1H OB ${ob.h1ObLow}-${ob.h1ObHigh} (origin ${ts(ob.h1ObEpoch)}, identified ${ts(ob.h1ObIdentifiedEpoch)}) · FVG ${ob.fvgLow}-${ob.fvgHigh} BALANCED ${ts(ob.fvgBalancedEpoch)} · 1H OB MITIGATED ${ts(ob.h1ObMitigationEpoch)} · H1 CLOSE ${ob.h1ObMitigationClose} ${if (ob.direction == "RISE") "NOT BELOW" else "NOT ABOVE"} 1H OB (${ts(ob.h1ObMitigatedEndEpoch)})"
                auditStage6Text = "6. $dirWord PINK 15M OB ${ob.entryObLow}-${ob.entryObHigh} (origin ${ts(ob.entryObEpoch)}, identified ${ts(ob.entryObIdentifiedEpoch)}) · PINK TAPPED ${ts(ob.m15ObTouchEpoch)} · 15M CLOSE ${ob.m15ConfirmationClose} ${if (ob.direction == "RISE") "ABOVE" else "BELOW"} PINK (${ts(ob.m15ConfirmationEpoch)}) · H4/H1 STRUCTURE RECHECKED"
            } }

            ob.consumed = true
            consumedEngineSignals.add(setupKey)
            activeList.remove(ob)
            activeLiquiditySweepsByIndex[symbol]?.removeAll {
                it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
            }
            freshChochDirection.remove(symbol)
            freshChochEpoch.remove(symbol)
            freshChochPrice.remove(symbol)
            syncPrimaryOrderBlock(symbol)
            obStatus[symbol] = "STAGE 6 $dirWord PINK SMC EXECUTED 3 x 2% (${ob.direction}) · SCANNING NEXT SETUP"
            saveOrderBlockState(symbol)
            savePositions()
            return
        }
    }


    // New trades are ONETOUCH only. Legacy Ends Outside is unchanged.
    private fun contractTypeFor(symbol: String, direction: String, role: String): String = when {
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
        val safe = seconds.takeIf { it > 0L } ?: 10800L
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
        return 10800L.coerceIn(minSeconds, maxSeconds)
    }

    private fun sendProposalForPosition(position: Position): Boolean {
        val duration = durationValueAndUnit(position.durationSeconds.takeIf { it > 0L } ?: 10800L)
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
            savePositions()
            return
        }
        contractDurationCache["${position.symbol}|${position.contractType}"] =
            "$chosenMin|$chosenMax|${System.currentTimeMillis() / 1000L}"
        position.durationSeconds = 10800L.coerceIn(chosenMin, chosenMax)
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
                    (it.role == role && it.direction == direction)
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
                            it.direction == signalDirection && it.touched && hasValidPinkOrderBlock(it) &&
                                it.m15ObTouched && it.m15ObTouchEpoch == pos.entryChochCloseEpoch
                        } else null
                    if (matchingOb != null) {
                        val setupKey = "$sym|${matchingOb.direction}|${matchingOb.h1SweepEpoch}|${matchingOb.identifiedEpoch}|" +
                            "${matchingOb.touchedEpoch}|${matchingOb.h1ObIdentifiedEpoch}|${matchingOb.fvgIdentifiedEpoch}|" +
                            "${matchingOb.fvgBalancedEpoch}|${matchingOb.h1ObMitigatedEndEpoch}|${matchingOb.entryObIdentifiedEpoch}|" +
                            "${matchingOb.m15ObTouchEpoch}|${matchingOb.m15ConfirmationEpoch}"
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
        .put("touched", ob.touched)
        .put("touchedEpoch", ob.touchedEpoch)
        .put("touchedCandleHigh", ob.touchedCandleHigh)
        .put("touchedCandleLow", ob.touchedCandleLow)
        .put("m15SwingPrice", ob.m15SwingPrice)
        .put("m15SwingEpoch", ob.m15SwingEpoch)
        .put("h4StructureDirection", ob.h4StructureDirection)
        .put("h4StructureEpoch", ob.h4StructureEpoch)
        .put("h4StructurePrice", ob.h4StructurePrice)
        .put("h1StructureDirection", ob.h1StructureDirection)
        .put("h1StructureEpoch", ob.h1StructureEpoch)
        .put("h1StructurePrice", ob.h1StructurePrice)
        .put("h1ObLow", ob.h1ObLow)
        .put("h1ObHigh", ob.h1ObHigh)
        .put("h1ObEpoch", ob.h1ObEpoch)
        .put("h1ObIdentifiedEpoch", ob.h1ObIdentifiedEpoch)
        .put("fvgLow", ob.fvgLow)
        .put("fvgHigh", ob.fvgHigh)
        .put("fvgEpoch", ob.fvgEpoch)
        .put("fvgIdentifiedEpoch", ob.fvgIdentifiedEpoch)
        .put("fvgBalanced", ob.fvgBalanced)
        .put("fvgBalancedEpoch", ob.fvgBalancedEpoch)
        .put("fvgBalancedPrice", ob.fvgBalancedPrice)
        .put("h1ObMitigationEpoch", ob.h1ObMitigationEpoch)
        .put("h1ObMitigationPrice", ob.h1ObMitigationPrice)
        .put("h1ObMitigatedEndEpoch", ob.h1ObMitigatedEndEpoch)
        .put("h1ObMitigationClose", ob.h1ObMitigationClose)
        .put("structureRecheckEpoch", ob.structureRecheckEpoch)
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
        if (savedStructure.isBlank() || savedMode != "REVERSAL" || savedStructure.contains("CONTINUATION") || !savedStructure.contains("4H")) return null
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
            touched = j.optBoolean("touched", false),
            touchedEpoch = j.optLong("touchedEpoch", 0L),
            touchedCandleHigh = j.optDouble("touchedCandleHigh", 0.0),
            touchedCandleLow = j.optDouble("touchedCandleLow", 0.0),
            m15SwingPrice = j.optDouble("m15SwingPrice", 0.0),
            m15SwingEpoch = j.optLong("m15SwingEpoch", 0L),
            h4StructureDirection = j.optString("h4StructureDirection", ""),
            h4StructureEpoch = j.optLong("h4StructureEpoch", 0L),
            h4StructurePrice = j.optDouble("h4StructurePrice", 0.0),
            h1StructureDirection = j.optString("h1StructureDirection", ""),
            h1StructureEpoch = j.optLong("h1StructureEpoch", 0L),
            h1StructurePrice = j.optDouble("h1StructurePrice", 0.0),
            h1ObLow = j.optDouble("h1ObLow", 0.0),
            h1ObHigh = j.optDouble("h1ObHigh", 0.0),
            h1ObEpoch = j.optLong("h1ObEpoch", 0L),
            h1ObIdentifiedEpoch = j.optLong("h1ObIdentifiedEpoch", 0L),
            fvgLow = j.optDouble("fvgLow", 0.0),
            fvgHigh = j.optDouble("fvgHigh", 0.0),
            fvgEpoch = j.optLong("fvgEpoch", 0L),
            fvgIdentifiedEpoch = j.optLong("fvgIdentifiedEpoch", 0L),
            fvgBalanced = j.optBoolean("fvgBalanced", false),
            fvgBalancedEpoch = j.optLong("fvgBalancedEpoch", 0L),
            fvgBalancedPrice = j.optDouble("fvgBalancedPrice", 0.0),
            h1ObMitigationEpoch = j.optLong("h1ObMitigationEpoch", 0L),
            h1ObMitigationPrice = j.optDouble("h1ObMitigationPrice", 0.0),
            h1ObMitigatedEndEpoch = j.optLong("h1ObMitigatedEndEpoch", 0L),
            h1ObMitigationClose = j.optDouble("h1ObMitigationClose", 0.0),
            structureRecheckEpoch = j.optLong("structureRecheckEpoch", 0L),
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
            status = j.optString("status", "WAITING H4 CHoCH").replace("H1 CHoCH", "H4 CHoCH")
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
                .put("durationSeconds", p.durationSeconds))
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
                    peakProfitRecorded = o.optBoolean("peakProfitRecorded", false)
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
                    // Losing one network (e.g. Wi-Fi) while another
                    // (e.g. mobile data) remains must not tear down a
                    // working Deriv socket. Only a total loss counts;
                    // onAvailable then force-reconnects.
                    if (availableInternetNetworks.isEmpty()) {
                        internetWasLost = true
                    }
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
        val body = "Stake: ${String.format(Locale.US, "%.${moneyScale()}f", position.stake)} $accountCurrency ($executionMode) · ${position.engineType.ifBlank { "6-STAGE H4/H1 FVG PINK" }}"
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
        
