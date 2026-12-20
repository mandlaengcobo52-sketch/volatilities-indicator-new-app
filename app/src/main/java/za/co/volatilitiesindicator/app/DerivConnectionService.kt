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
        "1HZ10V", "1HZ25V", "1HZ50V", "1HZ75V", "1HZ100V",
        "JD10", "JD25", "JD50", "JD75", "JD100"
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
    val orderBlockPool get() = activeOrderBlocksByIndex
    val activeLiquidityByIndex = ConcurrentHashMap<String, List<LiquidityLevelState>>()
    // Valid setups are discovered over 30 days and then retained until
    // mitigated/executed or invalidated. A touch remains executable for
    // 8 hours, including when the device/account was offline.
    val activeLookbackSec = 30L * 24L * 3600L
    val touchExecutionWindowSec = 8L * 3600L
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
    private val lastH1EvalEpoch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastM15EvalEpoch = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastH1EvalAtSec = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val lastM15EvalAtSec = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val entryCandleRefreshAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    // Entry rule: after OB touch, an H1 candle must CLOSE outside the OB in
    // the trade direction (bullish: above OB high; bearish: below OB low).
    // Closing inside the OB does not execute; wait for a later H1 close outside.
    // The confirmation remains executable until 8 hours after the touch, so
    // a device/account returning online inside that window still executes.
    private fun touchEntryDueEpoch(touchedEpoch: Long): Long =
        if (touchedEpoch <= 0L) 0L else (touchedEpoch / 3600L) * 3600L + 3600L

    private fun refreshObConfirmation(
        symbol: String,
        ob: OrderBlockState,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): DerivApiClient.Candle? {
        var confirmation: DerivApiClient.Candle? = null
        var missed = false
        if (ob.touched && ob.touchedEpoch > 0L) {
            if (nowSec - ob.touchedEpoch > touchExecutionWindowSec) {
                missed = true
            } else {
                val h1 = candlesByIndex[symbol].orEmpty().sortedBy { it.epoch }
                val closed = if (h1.size >= 2) h1.dropLast(1) else emptyList()
                val touchHourEpoch = (ob.touchedEpoch / 3600L) * 3600L
                for (candle in closed) {
                    if (candle.epoch < touchHourEpoch) continue
                    val confirmClose = if (ob.direction == "RISE") candle.close > ob.high else candle.close < ob.low
                    val invalidClose = if (ob.direction == "RISE") candle.close < ob.low else candle.close > ob.high
                    if (invalidClose) {
                        confirmation = null
                        missed = false
                        break
                    }
                    if (confirmation == null && confirmClose) {
                        confirmation = candle
                        missed = false
                        // Keep scanning: a later H1 close through the OB
                        // invalidates this confirmation before execution.
                    }
                }
            }
        }
        ob.confirmationEpoch = confirmation?.epoch ?: 0L
        ob.confirmationClosePrice = confirmation?.close ?: 0.0
        ob.confirmationMissed = missed && confirmation == null
        return confirmation
    }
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
        var confirmationEpoch: Long = 0L,
        var confirmationClosePrice: Double = 0.0,
        var confirmationMissed: Boolean = false,
        var touchedCandleHigh: Double = 0.0,
        var touchedCandleLow: Double = 0.0,
        var m15SwingPrice: Double = 0.0,
        var m15SwingEpoch: Long = 0L,
        var entryObLow: Double = 0.0,
        var entryObHigh: Double = 0.0,
        var entryObEpoch: Long = 0L,
        var m15ObTouched: Boolean = false,
        var m15ObTouchEpoch: Long = 0L,
        var chochEpoch: Long = 0L,
        var chochPrice: Double = 0.0,
        var chochClosePrice: Double = 0.0,
        var entryPrice: Double = 0.0,
        var entryEpoch: Long = 0L,
        var consumed: Boolean = false,
        var invalidated: Boolean = false,
        var mitigatedEpoch: Long = 0L,
        var awaitingFreshTouch: Boolean = false
    )

    data class LiquidityLevelState(
        val side: String, // BUY above price, SELL below price
        val level: Double,
        val formedEpoch: Long,
        val source: String
    )

    fun orderBlockKey(symbol: String, ob: OrderBlockState): String =
        "$symbol|${ob.direction}|${ob.identifiedEpoch}|${ob.originEpoch}|${ob.low}|${ob.high}"

    private fun expireTouchIfNeeded(symbol: String, ob: OrderBlockState, nowSec: Long): Boolean {
        if (!ob.touched || ob.touchedEpoch <= 0L) return false
        if (nowSec - ob.touchedEpoch <= touchExecutionWindowSec) return false
        // The OB itself is not invalidated. Only this touch is spent; price
        // must leave the zone and enter again for a fresh 8-hour window.
        ob.mitigatedEpoch = maxOf(ob.mitigatedEpoch, ob.touchedEpoch)
        ob.touched = false
        ob.touchedEpoch = 0L
        ob.confirmationEpoch = 0L
        ob.confirmationClosePrice = 0.0
        ob.confirmationMissed = true
        ob.awaitingFreshTouch = true
        touchedOrderBlockEpochs.remove(orderBlockKey(symbol, ob))
        touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
        return true
    }

    private fun markOrderBlockTouched(
        symbol: String,
        ob: OrderBlockState,
        epoch: Long,
        candleHigh: Double,
        candleLow: Double
    ) {
        ob.touched = true
        ob.touchedEpoch = epoch
        ob.touchedCandleHigh = candleHigh
        ob.touchedCandleLow = candleLow
        ob.awaitingFreshTouch = false
        ob.confirmationMissed = false
        touchedOrderBlockEpochs[orderBlockKey(symbol, ob)] = epoch
    }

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
        var trailingStopPercent: Double = 0.0,
        var trailingClosePending: Boolean = false,
        var trailingCloseRejected: Boolean = false,
        var trailingCloseFloorPrice: Double = 0.0,
        var trailingCloseAttempts: Int = 0,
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
        var auditStage5Text: String = ""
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
                candlesByIndex[sym]?.let { evaluateH1OrderBlock(sym, it) }
                m15CandlesByIndex[sym]?.let { evaluateOrderBlockTouchState(sym, it) }
                latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
            }
        }
    }
    fun onManualRefreshM15(symbol: String) {
        candlesByIndex[symbol]?.let { evaluateH1OrderBlock(symbol, it) }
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
                if (!wasAlreadyConnected) {
                    // Force the next H1/M15 batch for every symbol to rebuild
                    // the 30-day lists and reconstruct any touch/confirmation
                    // that happened while offline, even inside the same candle.
                    lastH1EvalEpoch.clear()
                    lastM15EvalEpoch.clear()
                }
                updateNotificationText("Connected $accountId ($executionMode) · Engine Active 24/7")
                client.requestBalance()
                client.requestOpenTrades()
                candlesByIndex.forEach { (symbol, candles) -> evaluateH1OrderBlock(symbol, candles) }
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
                val nowSec = System.currentTimeMillis() / 1000L
                val forceFullH1Eval = sorted.size >= 720 &&
                    nowSec - (lastH1EvalAtSec[symbol] ?: 0L) >= 600L
                if (lastH1EvalEpoch[symbol] != sorted.last().epoch || forceFullH1Eval) {
                    lastH1EvalEpoch[symbol] = sorted.last().epoch
                    lastH1EvalAtSec[symbol] = nowSec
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
                val nowSec = System.currentTimeMillis() / 1000L
                val forceM15Eval = sorted.size >= 480 &&
                    nowSec - (lastM15EvalAtSec[symbol] ?: 0L) >= 60L
                if (lastM15EvalEpoch[symbol] != sorted.last().epoch || forceM15Eval) {
                    lastM15EvalEpoch[symbol] = sorted.last().epoch
                    lastM15EvalAtSec[symbol] = nowSec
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
            ?.takeIf { !it.invalidated && !it.consumed }
        val runningPos = positions.values.firstOrNull {
            it.symbol == symbol && it.direction == direction &&
                it.status != "CLOSED" && !it.status.startsWith("ERROR")
        }
        val running = runningPos != null
        val sweepLevel = ob?.h1SweepPrice?.takeIf { it > 0.0 }
            ?: (if (direction == "RISE") bullishSweepLevel[symbol] else bearishSweepLevel[symbol]) ?: 0.0
        val sweepEpoch = ob?.h1SweepEpoch?.takeIf { it > 0L }
            ?: (if (direction == "RISE") bullishSweepTime[symbol] else bearishSweepTime[symbol]) ?: 0L
        val chochLevel = ob?.h1ChochPrice?.takeIf { it > 0.0 }
            ?: (if (direction == "RISE") bullishChochLevel[symbol] else bearishChochLevel[symbol]) ?: 0.0
        val chochEpoch = ob?.h1ChochEpoch?.takeIf { it > 0L }
            ?: (if (direction == "RISE") bullishChochTime[symbol] else bearishChochTime[symbol]) ?: 0L
        val stage1 = running || ob != null || (sweepLevel > 0.0 && sweepEpoch > 0L)
        val stage2 = running || ob != null || (chochLevel > 0.0 && chochEpoch > 0L)
        val stage3 = running || ob != null
        val stage4 = running || (ob != null && ob.touched &&
            System.currentTimeMillis() / 1000L - ob.touchedEpoch <= touchExecutionWindowSec)
        val stage5 = running
        val nowSec = System.currentTimeMillis() / 1000L
        if (ob != null) expireTouchIfNeeded(symbol, ob, nowSec)
        if (ob != null && ob.touched) refreshObConfirmation(symbol, ob, nowSec)
        val entryDueEpoch = if (ob != null && ob.confirmationEpoch > 0L) ob.confirmationEpoch + 3600L else 0L
        val touchExpiresEpoch = if (ob != null && ob.touched && ob.touchedEpoch > 0L) {
            ob.touchedEpoch + touchExecutionWindowSec
        } else 0L
        return JSONObject()
            .put("direction", direction)
            .put("running", running)
            .put("stage1", stage1)
            .put("stage2", stage2)
            .put("stage3", stage3)
            .put("stage4", stage4)
            .put("stage5", stage5)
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
            .put("touch_expires_epoch", touchExpiresEpoch)
            .put("mitigated_epoch", ob?.mitigatedEpoch ?: 0L)
            .put("awaiting_fresh_touch", ob?.awaitingFreshTouch ?: false)
            .put("confirmation_epoch", ob?.confirmationEpoch ?: 0L)
            .put("confirmation_close", ob?.confirmationClosePrice ?: 0.0)
            .put("confirmation_missed", ob?.confirmationMissed ?: false)
            .put("entry_due_epoch", entryDueEpoch)
            .put(
                "execution_text",
                when {
                    running -> "RUNNING (${runningPos?.stake ?: 0.0} $accountCurrency)"
                    entryDueEpoch > 0L && !autoTradingEnabled -> "READY · AUTO OFF · EXECUTE BY $touchExpiresEpoch"
                    entryDueEpoch > 0L -> "READY TO EXECUTE · BY $touchExpiresEpoch"
                    ob != null && ob.awaitingFreshTouch -> "MITIGATED · WAITING EXIT + FRESH TOUCH"
                    ob != null && ob.touched && ob.confirmationMissed -> "TOUCH WINDOW EXPIRED · WAITING FRESH TOUCH"
                    ob != null && ob.touched && direction == "RISE" -> "WAITING H1 CLOSE ABOVE OB"
                    ob != null && ob.touched -> "WAITING H1 CLOSE BELOW OB"
                    else -> "WAITING"
                }
            )
    }

    private fun activeOrderBlocksJson(symbol: String): JSONArray {
        val nowSec = System.currentTimeMillis() / 1000L
        val out = JSONArray()
        activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { !it.consumed && !it.invalidated }
            .sortedByDescending { it.identifiedEpoch }
            .forEach { ob ->
                expireTouchIfNeeded(symbol, ob, nowSec)
                if (ob.touched) refreshObConfirmation(symbol, ob, nowSec)
                val status = when {
                    ob.touched && ob.confirmationEpoch > 0L -> "READY_TO_EXECUTE"
                    ob.touched -> "TOUCHED_WAITING_H1_CLOSE"
                    ob.awaitingFreshTouch -> "MITIGATED_WAITING_FRESH_TOUCH"
                    ob.mitigatedEpoch > 0L -> "ACTIVE_AFTER_MITIGATION"
                    else -> "ACTIVE_UNMITIGATED"
                }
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
                        .put("touch_expires_epoch", if (ob.touched && ob.touchedEpoch > 0L) ob.touchedEpoch + touchExecutionWindowSec else 0L)
                        .put("mitigated_epoch", ob.mitigatedEpoch)
                        .put("awaiting_fresh_touch", ob.awaitingFreshTouch)
                        .put("confirmation_epoch", ob.confirmationEpoch)
                        .put("confirmation_close", ob.confirmationClosePrice)
                        .put("confirmation_missed", ob.confirmationMissed)
                        .put("status", status)
                )
            }
        return out
    }

    private fun activeLiquidityJson(symbol: String): JSONArray {
        val quote = latestPrices[symbol] ?: 0.0
        val out = JSONArray()
        activeLiquidityByIndex[symbol].orEmpty()
            .filter { level ->
                quote <= 0.0 ||
                    (level.side == "BUY" && level.level > quote) ||
                    (level.side == "SELL" && level.level < quote)
            }
            .forEach { level ->
                out.put(
                    JSONObject()
                        .put("side", level.side)
                        .put("level", level.level)
                        .put("formed_epoch", level.formedEpoch)
                        .put("source", level.source)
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
                        .put("active_liquidity", activeLiquidityJson(symbol))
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
                            .put("trailing_activated", p.trailingActivated)
                            .put("trailing_peak_percent", p.trailingPeakPercent)
                            .put("trailing_stop_percent", p.trailingStopPercent)
                            .put("audit_stage1", p.auditStage1Text)
                            .put("audit_stage2", p.auditStage2Text)
                            .put("audit_stage3", p.auditStage3Text)
                            .put("audit_stage4", p.auditStage4Text)
                            .put("audit_stage5", p.auditStage5Text)
                        when {
                            p.status == "CLOSED" -> {
                                closedPl += p.profit
                                if (closed.length() < 50) closed.put(obj)
                            }
                            p.status.startsWith("ERROR") -> {
                                if (closed.length() < 50) closed.put(obj)
                            }
                            p.status == "OPEN" || p.status == "CLOSING" -> {
                                openPl += p.profit
                                open.put(obj)
                            }
                            else -> open.put(obj)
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

    private fun reconnectStoredSessionIfAllowed() {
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
            client.ensureConnectedOnResume(derivToken, mode, selectedAcctId)
        }
    }
        // =========================================================================
    // TRADE DATA & STEPPED TRAILING STOP (+20% / +60% / +10%, NO STOP LOSS)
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
        val localId = pendingRequests[reqId]
        val error = json.optJSONObject("error")
        if (error != null) {
            if (localId != null) {
                pendingRequests.remove(reqId)
                val failedPosition = positions[localId]
                if (failedPosition != null) {
                    val wasTrailingClose = failedPosition.trailingClosePending
                    failedPosition.status = if (failedPosition.contractId > 0L) "OPEN" else "ERROR: ${error.optString("message", "Deriv request failed")}"
                    if (failedPosition.contractId <= 0L && failedPosition.closedAt <= 0L) {
                        failedPosition.closedAt = System.currentTimeMillis() / 1000L
                    }
                    failedPosition.trailingClosePending = false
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
                if (proposalId.isBlank() || proposalObj == null) {
                    position.status = "ERROR: Proposal failed"
                    if (position.closedAt <= 0L) position.closedAt = System.currentTimeMillis() / 1000L
                    savePositions()
                    return
                }
                val isEndsOutside = position.role == "ENDS_OUTSIDE" || position.direction == "ENDS OUTSIDE"
                val isTouchContract = position.direction == "RISE" || position.direction == "FALL"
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
                        val retryProposal = JSONObject()
                            .put("proposal", 1)
                            .put("amount", roundStake(position.stake))
                            .put("basis", "stake")
                            .put("currency", accountCurrency)
                            .put("duration", 3)
                            .put("duration_unit", "h")
                            .put("underlying_symbol", position.symbol)
                            .put("req_id", retryReq)
                        if (isEndsOutside) {
                            if (!position.auditStage5Text.contains("ENDS OUTSIDE BARRIERS")) {
                                position.auditStage5Text =
                                    (position.auditStage5Text + " · ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)").trim(' ', '·')
                            }
                            retryProposal.put("contract_type", "EXPIRYMISS")
                                .put("barrier", bHigh)
                                .put("barrier2", bLow)
                        } else {
                            val touchBarrier = if (position.direction == "RISE") bHigh else bLow
                            val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
                            if (!position.auditStage5Text.contains("TOUCH BARRIER")) {
                                position.auditStage5Text =
                                    (position.auditStage5Text + " · $sideLbl TOUCH BARRIER $touchBarrier (TARGET +100% PROFIT)").trim(' ', '·')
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
                    if (position.closedAt <= 0L) position.closedAt = System.currentTimeMillis() / 1000L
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
                    if (position.closedAt <= 0L) position.closedAt = System.currentTimeMillis() / 1000L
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
                    closingPosition.closedAt = System.currentTimeMillis() / 1000L
                    notifyTradeClosed(closingPosition)
                }
                savePositions()
                m15CandlesByIndex[closingPosition.symbol]?.let { evaluateOrderBlockTouchState(closingPosition.symbol, it) }
                latestPrices[closingPosition.symbol]?.let { evaluateOriginalEntries(closingPosition.symbol, it) }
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
                    if (it.closedAt <= 0L) it.closedAt = nowSec2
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
    
    // Pyramid ladder:
    // ORIGINAL trailing trigger +30% / protect +20%.
    // Pyramid legs execute at ORIGINAL +30%, +40%, +50%, +60%.
    // Each pyramid leg then trails from its own profit:
    // SCALE_30 +40/+30, SCALE_40 +50/+40, SCALE_50 +60/+50, SCALE_60 +70/+60.
    // Legacy SCALE_20 and SCALE_80 entries only protect already-open old legs.
    private fun trailingSchedule(role: String): Pair<Double, Double> = when (role) {
        "SCALE_30" -> 40.0 to 30.0
        "SCALE_40" -> 50.0 to 40.0
        "SCALE_50" -> 60.0 to 50.0
        "SCALE_60" -> 70.0 to 60.0
        "SCALE_20" -> 40.0 to 30.0
        "SCALE_80" -> 70.0 to 60.0
        else -> 30.0 to 20.0
    }

    private fun trailingActivationPercent(role: String, isEndsOutside: Boolean = false): Double =
        trailingSchedule(role).first

    private fun trailingProtectionPercent(peakPercent: Double, role: String = "ORIGINAL", isEndsOutside: Boolean = false): Double {
        if (!peakPercent.isFinite()) return 0.0
        val (trigger, protect) = trailingSchedule(role)
        if (peakPercent < trigger) return 0.0
        val completedSteps = floor((peakPercent - trigger) / 10.0).toInt().coerceAtLeast(0)
        return protect + (completedSteps * 10.0)
    }

    private fun evaluateProfitPyramiding(position: Position, currentPercent: Double, nowEpoch: Long) {
        if (position.role != "ORIGINAL" || position.status != "OPEN" || !autoTradingEnabled || !accountConnected) return
        if (!canOpenNewTradeByPolicy()) return
        val baseStake = roundStake((dailyCapital * 0.01).takeIf { it > 0.0 } ?: position.initialStake)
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
        // Do not mix ladders inside a setup that already started under the old
        // +20/+40/+60/+80 rule. The new ladder starts cleanly on the next setup.
        val hasLegacyPyramidLeg = position.scale20Triggered || position.scale80Triggered ||
            positions.values.any { sibling ->
                sibling.originalId == parentOriginalId &&
                    (sibling.role == "SCALE_20" || sibling.role == "SCALE_80") &&
                    !sibling.status.startsWith("ERROR")
            }
        if (hasLegacyPyramidLeg) return
        // Four pyramid legs, each 1%: execute at ORIGINAL +30%, +40%, +50%, +60%.
        // Together with the 1% original, maximum planned exposure is 5%.
        val legs = listOf(
            Triple(30.0, "SCALE_30", position.scale30Triggered),
            Triple(40.0, "SCALE_40", position.scale40Triggered),
            Triple(50.0, "SCALE_50", position.scale50Triggered),
            Triple(60.0, "SCALE_60", position.scale60Triggered)
        )
        for ((triggerPct, role, alreadyTriggered) in legs) {
            if (currentPercent < triggerPct) continue
            val existingLeg = positions.values.any { sibling ->
                sibling.originalId == parentOriginalId &&
                    sibling.role == role &&
                    !sibling.status.startsWith("ERROR")
            }
            if (alreadyTriggered || existingLeg) {
                when (role) {
                    "SCALE_30" -> position.scale30Triggered = true
                    "SCALE_40" -> position.scale40Triggered = true
                    "SCALE_50" -> position.scale50Triggered = true
                    "SCALE_60" -> position.scale60Triggered = true
                }
                continue
            }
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
                engineType = "SCALE_IN_+${triggerPct.toInt()}%"
            )
            if (submitted) {
                when (role) {
                    "SCALE_30" -> position.scale30Triggered = true
                    "SCALE_40" -> position.scale40Triggered = true
                    "SCALE_50" -> position.scale50Triggered = true
                    "SCALE_60" -> position.scale60Triggered = true
                }
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == role }?.apply {
                    direction = lockedDirection
                    originalSignalDirection = lockedDirection
                    auditStage1Text = "PYRAMID SCALE-IN (+${triggerPct.toInt()}% PROFIT TRIGGERED ON ORIGINAL)"
                    auditStage2Text = position.auditStage1Text
                    auditStage3Text = position.auditStage3Text
                    auditStage4Text = position.auditStage4Text
                    auditStage5Text = position.auditStage5Text
                }
                savePositions()
            }
        }
    }
        private fun evaluateContractTrailingStop(position: Position) {
        if (position.status != "OPEN" || position.contractId <= 0L ||
            position.stake <= 0.0 || !position.stake.isFinite() ||
            position.trailingClosePending || !position.canSell) return

        val nowEpoch = System.currentTimeMillis() / 1000L
        if (position.openedAtEpoch > 0L && (nowEpoch - position.openedAtEpoch) < 5L) return

        val currentPercent = (position.profit / position.stake) * 100.0   
        val isEndsOutside = isEndsOutsidePosition(position)
        val maxAllowedPct = if (isEndsOutside) 65.0 else 105.0
        val hardTpTriggerPct = if (isEndsOutside) 57.0 else 94.0
        val hardTpFloorPct = if (isEndsOutside) 54.0 else 90.0
            
            
        if (!currentPercent.isFinite()) return

        if (position.profit > 0.0 && position.role == "ORIGINAL") {
            evaluateProfitPyramiding(position, currentPercent, nowEpoch)
        }

        if (currentPercent >= hardTpTriggerPct && position.profit > 0.0) {
            position.trailingActivated = true
            if (currentPercent > position.trailingPeakPercent) position.trailingPeakPercent = currentPercent
            position.trailingStopPercent = hardTpFloorPct
            position.trailingCloseAttempts += 1
            position.trailingClosePending = true
            position.status = "CLOSING"
            val useMarketFallback = position.trailingCloseRejected || position.trailingCloseAttempts >= 3
            val minimumPayout = if (useMarketFallback) 0.0 else roundStake(position.stake * (1.0 + (hardTpFloorPct / 100.0)))
            position.trailingCloseFloorPrice = minimumPayout
            savePositions()
            val req = ++requestCounter
            pendingRequests[req] = position.localId
            if (!client.send(JSONObject().put("sell", position.contractId).put("price", minimumPayout).put("req_id", req))) {
                pendingRequests.remove(req)
                position.trailingClosePending = false
                position.status = "OPEN"
                savePositions()
            }
            return
        }

        val activationPct = trailingActivationPercent(position.role, isEndsOutside)
        if (!position.trailingActivated) {
            if (currentPercent < activationPct) return
            position.trailingActivated = true
            position.trailingPeakPercent = currentPercent
            position.trailingStopPercent = trailingProtectionPercent(currentPercent, position.role, isEndsOutside)
        }

        if (currentPercent > position.trailingPeakPercent) {
            position.trailingPeakPercent = currentPercent
            position.trailingCloseRejected = false
            position.trailingCloseAttempts = 0
        }
        position.trailingStopPercent = trailingProtectionPercent(position.trailingPeakPercent, position.role, isEndsOutside)
        savePositions()

        if (currentPercent <= position.trailingStopPercent &&
            currentPercent < position.trailingPeakPercent) {
            position.trailingCloseAttempts += 1
            position.trailingClosePending = true
            position.status = "CLOSING"
            val useMarketFallback = position.trailingCloseRejected || position.trailingCloseAttempts >= 3 || position.trailingStopPercent <= 0.0
            val protectedFloorPercent = (position.trailingStopPercent - 2.0).coerceAtLeast(0.0)
            val minimumPayout = if (useMarketFallback) 0.0 else roundStake(position.stake * (1.0 + (protectedFloorPercent / 100.0)))
            position.trailingCloseFloorPrice = minimumPayout
            savePositions()
            val req = ++requestCounter
            pendingRequests[req] = position.localId
            if (!client.send(JSONObject().put("sell", position.contractId).put("price", minimumPayout).put("req_id", req))) {
                pendingRequests.remove(req)
                position.trailingClosePending = false
                position.status = "OPEN"
                savePositions()
            }
        }
    }

    fun closeRunningPosition(localId: String): Boolean {
        val position = positions[localId] ?: return false
        if (!accountConnected || position.contractId <= 0L || !position.canSell || position.status != "OPEN") {
            return false
        }
        position.status = "CLOSING"
        savePositions()
        val req = ++requestCounter
        pendingRequests[req] = position.localId
        val sent = client.send(JSONObject().put("sell", position.contractId).put("price", 0).put("req_id", req))
        if (!sent) {
            pendingRequests.remove(req)
            position.status = "OPEN"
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
        .filter { it.status == "REQUESTING PROPOSAL" || it.status == "BUYING" || it.status == "PROPOSAL" }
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

    private fun checkIntraHourOrderBlockTouch(symbol: String, quote: Double, epoch: Long) {
        synchronized(engineLock) { checkIntraHourOrderBlockTouchLocked(symbol, quote, epoch) }
    }
    private fun checkIntraHourOrderBlockTouchLocked(symbol: String, quote: Double, epoch: Long) {
        if (!quote.isFinite() || quote <= 0.0) return
        val list = activeOrderBlocksByIndex[symbol] ?: return
        if (list.isEmpty()) return
        val nowSec = if (epoch > 0L) epoch else (System.currentTimeMillis() / 1000L)
        var stateChanged = false

        val iterator = list.iterator()
        while (iterator.hasNext()) {
            val ob = iterator.next()
            if (ob.consumed || ob.invalidated) {
                iterator.remove()
                stateChanged = true
                continue
            }
            if (expireTouchIfNeeded(symbol, ob, nowSec)) stateChanged = true
            if (nowSec < (ob.identifiedEpoch + 3600L)) continue

            val touchBuffer = ((ob.high - ob.low) * 0.05).coerceAtLeast(0.0)
            val favourableOutside = if (ob.direction == "RISE") {
                quote > ob.high + touchBuffer
            } else {
                quote < ob.low - touchBuffer
            }
            if (ob.awaitingFreshTouch && favourableOutside) {
                // The spent touch has now left the zone. The next entry is a
                // genuinely fresh touch with its own 8-hour window.
                ob.awaitingFreshTouch = false
                ob.confirmationMissed = false
                stateChanged = true
            }

            if (!ob.touched && !ob.awaitingFreshTouch &&
                quote >= (ob.low - touchBuffer) && quote <= (ob.high + touchBuffer)
            ) {
                markOrderBlockTouched(symbol, ob, nowSec, quote, quote)
                obStatus[symbol] = "STAGE 4 ${if (ob.direction == "RISE") "BULLISH" else "BEARISH"} 1H OB TOUCHED · EXECUTE WITHIN 8H AFTER H1 CLOSE ${if (ob.direction == "RISE") "ABOVE" else "BELOW"} OB"
                stateChanged = true
            }
        }

        if (stateChanged) {
            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
        }
        // Entry requires an H1 close outside the OB; onTick/onCandles evaluate it.
    }

    private fun syncPrimaryOrderBlock(symbol: String) {
        val list = activeOrderBlocksByIndex[symbol]
        val active = list?.filter { !it.consumed && !it.invalidated }.orEmpty()

        val bullOb = active.lastOrNull { it.direction == "RISE" && it.touched }
            ?: active.lastOrNull { it.direction == "RISE" }
        val bearOb = active.lastOrNull { it.direction == "FALL" && it.touched }
            ?: active.lastOrNull { it.direction == "FALL" }

        if (bullOb != null) bullishOrderBlocks[symbol] = bullOb else bullishOrderBlocks.remove(symbol)
        if (bearOb != null) bearishOrderBlocks[symbol] = bearOb else bearishOrderBlocks.remove(symbol)

        if (active.isEmpty()) {
            orderBlocks.remove(symbol)
        } else {
            orderBlocks[symbol] = active.lastOrNull { it.touched } ?: active.last()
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
        val indexLabel = when (symbol) {
            "R_10" -> "VIX 10"
            "R_25" -> "VIX 25"
            "R_50" -> "VIX 50"
            "R_75" -> "VIX 75"
            "R_100" -> "VIX 100"
            "1HZ10V" -> "VIX 10 (1s)"
            "1HZ25V" -> "VIX 25 (1s)"
            "1HZ50V" -> "VIX 50 (1s)"
            "1HZ75V" -> "VIX 75 (1s)"
            "1HZ100V" -> "VIX 100 (1s)"
            "JD10" -> "JUMP 10"
            "JD25" -> "JUMP 25"
            "JD50" -> "JUMP 50"
            "JD75" -> "JUMP 75"
            "JD100" -> "JUMP 100"
            else -> symbol
        }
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
    }    private fun refreshActiveLiquidity(symbol: String, closed: List<DerivApiClient.Candle>) {
        if (closed.isEmpty()) {
            activeLiquidityByIndex[symbol] = emptyList()
            return
        }
        val cutoffEpoch = closed.last().epoch - activeLookbackSec
        val suffixMaxHigh = DoubleArray(closed.size + 1) { Double.NEGATIVE_INFINITY }
        val suffixMinLow = DoubleArray(closed.size + 1) { Double.POSITIVE_INFINITY }
        for (i in closed.lastIndex downTo 0) {
            suffixMaxHigh[i] = maxOf(closed[i].high, suffixMaxHigh[i + 1])
            suffixMinLow[i] = minOf(closed[i].low, suffixMinLow[i + 1])
        }

        val levels = LinkedHashMap<String, LiquidityLevelState>()
        fun addLevel(side: String, level: Double, formedEpoch: Long, source: String) {
            if (level <= 0.0 || formedEpoch < cutoffEpoch) return
            val key = "$side|$level|$formedEpoch"
            val existing = levels[key]
            levels[key] = if (existing == null) {
                LiquidityLevelState(side, level, formedEpoch, source)
            } else if (existing.source.contains(source)) {
                existing
            } else {
                existing.copy(source = "${existing.source} + $source")
            }
        }

        // Every unswept H1 swing from the last 30 days stays on the list.
        // It leaves only when a later candle actually trades through it.
        val (swingHighs, swingLows) = structuralSwings(closed, radius = 2)
        swingHighs.forEach { (idx, level) ->
            if (closed[idx].epoch >= cutoffEpoch && suffixMaxHigh[idx + 1] <= level) {
                addLevel("BUY", level, closed[idx].epoch, "H1 SWING HIGH")
            }
        }
        swingLows.forEach { (idx, level) ->
            if (closed[idx].epoch >= cutoffEpoch && suffixMinLow[idx + 1] >= level) {
                addLevel("SELL", level, closed[idx].epoch, "H1 SWING LOW")
            }
        }

        val epochToIndex = closed.withIndex().associate { it.value.epoch to it.index }

        // Previous-day high/low are active liquidity until swept.
        val latestDay = utcDayKey(closed.last().epoch)
        val prevDayCandles = closed.filter { utcDayKey(it.epoch) < latestDay }
        if (prevDayCandles.isNotEmpty()) {
            val prevDayKey = utcDayKey(prevDayCandles.last().epoch)
            val targetCandles = prevDayCandles.filter { utcDayKey(it.epoch) == prevDayKey }
            val prevHighCandle = targetCandles.maxByOrNull { it.high }
            val prevLowCandle = targetCandles.minByOrNull { it.low }
            if (prevHighCandle != null) {
                val idx = epochToIndex[prevHighCandle.epoch] ?: -1
                if (idx >= 0 && suffixMaxHigh[idx + 1] <= prevHighCandle.high) {
                    addLevel("BUY", prevHighCandle.high, prevHighCandle.epoch, "PREV DAY HIGH")
                }
            }
            if (prevLowCandle != null) {
                val idx = epochToIndex[prevLowCandle.epoch] ?: -1
                if (idx >= 0 && suffixMinLow[idx + 1] >= prevLowCandle.low) {
                    addLevel("SELL", prevLowCandle.low, prevLowCandle.epoch, "PREV DAY LOW")
                }
            }
        }

        // The rolling 24H extremes used by the sweep rule are also shown
        // while they remain unswept.
        val last24 = closed.takeLast(24)
        val high24 = last24.maxByOrNull { it.high }
        val low24 = last24.minByOrNull { it.low }
        if (high24 != null) {
            val idx = epochToIndex[high24.epoch] ?: -1
            if (idx >= 0 && suffixMaxHigh[idx + 1] <= high24.high) {
                addLevel("BUY", high24.high, high24.epoch, "24H HIGH")
            }
        }
        if (low24 != null) {
            val idx = epochToIndex[low24.epoch] ?: -1
            if (idx >= 0 && suffixMinLow[idx + 1] >= low24.low) {
                addLevel("SELL", low24.low, low24.epoch, "24H LOW")
            }
        }

        val buySide = levels.values.filter { it.side == "BUY" }.sortedBy { it.level }
        val sellSide = levels.values.filter { it.side == "SELL" }.sortedByDescending { it.level }
        activeLiquidityByIndex[symbol] = buySide + sellSide
    }

    private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) {
            if (candles.size < 10) return
            val closed = candles.sortedBy { it.epoch }.dropLast(1)
            if (closed.size < 8) return

            val nowCheckSec = System.currentTimeMillis() / 1000L
            val activeList = activeOrderBlocksByIndex.getOrPut(symbol) { mutableListOf() }
            refreshActiveLiquidity(symbol, closed)
            var listChanged = false

            // Retention rule: an OB stays active indefinitely after discovery
            // until it is executed/mitigated or an H1 candle closes through
            // it. A newer opposite CHoCH does not cancel it, and an old touch
            // only spends that touch; it does not invalidate the OB.
            val iter = activeList.iterator()
            while (iter.hasNext()) {
                val existing = iter.next()
                if (existing.consumed || existing.invalidated) {
                    iter.remove()
                    listChanged = true
                    continue
                }
                if (expireTouchIfNeeded(symbol, existing, nowCheckSec)) listChanged = true

                val invalidatingCandle = closed.firstOrNull { c ->
                    c.epoch > existing.identifiedEpoch &&
                        if (existing.direction == "RISE") c.close < existing.low
                        else c.close > existing.high
                }
                if (invalidatingCandle != null) {
                    val dirWord = if (existing.direction == "RISE") "BULLISH" else "BEARISH"
                    existing.invalidated = true
                    if (existing.h1SweepEpoch > 0L) {
                        invalidatedSweepEpochs["$symbol|${existing.direction}"] = existing.h1SweepEpoch
                    }
                    val boundaryDesc = if (existing.direction == "RISE") {
                        "below OB low ${existing.low}"
                    } else {
                        "above OB high ${existing.high}"
                    }
                    reportInvalidation(
                        symbol,
                        "$dirWord 1H OB ${existing.low}-${existing.high}",
                        "H1 candle closed at ${invalidatingCandle.close} ($boundaryDesc)"
                    )
                    iter.remove()
                    listChanged = true
                }
            }

            if (listChanged) {
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
            }

            val (highs, lows) = structuralSwings(closed, radius = 2)
            if (highs.size < 2 || lows.size < 2) return

            val cutoffEpoch = closed.last().epoch - activeLookbackSec
            val suffixMaxClose = DoubleArray(closed.size + 1) { Double.NEGATIVE_INFINITY }
            val suffixMinClose = DoubleArray(closed.size + 1) { Double.POSITIVE_INFINITY }
            for (i in closed.lastIndex downTo 0) {
                suffixMaxClose[i] = maxOf(closed[i].close, suffixMaxClose[i + 1])
                suffixMinClose[i] = minOf(closed[i].close, suffixMinClose[i + 1])
            }

            var unconfirmedBearLvl = 0.0; var unconfirmedBearEp = 0L
            var unconfirmedBullLvl = 0.0; var unconfirmedBullEp = 0L
            var newObAdded = false

            // Scan every sweep event in the last 30 days. The prior-24H
            // extreme must be broken and reclaimed; after that, the setup is
            // retained until mitigated/executed or invalidated.
            for (sweepCandleIdx in closed.indices) {
                val sweepCandle = closed[sweepCandleIdx]
                if (sweepCandle.epoch < cutoffEpoch || sweepCandleIdx < 6) continue

                val priorStart = (sweepCandleIdx - 24).coerceAtLeast(0)
                val priorIndices = (priorStart until sweepCandleIdx).filter {
                    closed[it].epoch >= sweepCandle.epoch - (24L * 3600L)
                }
                if (priorIndices.size < 6) continue

                val candidateSweeps = mutableListOf<Triple<String, Double, Pair<Int, Double>>>()

                val highIdx = priorIndices.maxByOrNull { closed[it].high }
                if (highIdx != null && highIdx < sweepCandleIdx - 1) {
                    val sweepLevel = closed[highIdx].high
                    if (sweepCandle.high > sweepLevel) {
                        val reclaimIdx = (sweepCandleIdx..closed.lastIndex)
                            .firstOrNull { closed[it].close < sweepLevel }
                        if (reclaimIdx != null) {
                            val extremeHigh = (sweepCandleIdx..reclaimIdx).maxOf { closed[it].high }
                            if (suffixMaxClose[reclaimIdx + 1] <= extremeHigh) {
                                candidateSweeps.add(Triple("FALL", sweepLevel, sweepCandleIdx to extremeHigh))
                            }
                        }
                    }
                }

                val lowIdx = priorIndices.minByOrNull { closed[it].low }
                if (lowIdx != null && lowIdx < sweepCandleIdx - 1) {
                    val sweepLevel = closed[lowIdx].low
                    if (sweepCandle.low < sweepLevel) {
                        val reclaimIdx = (sweepCandleIdx..closed.lastIndex)
                            .firstOrNull { closed[it].close > sweepLevel }
                        if (reclaimIdx != null) {
                            val extremeLow = (sweepCandleIdx..reclaimIdx).minOf { closed[it].low }
                            if (suffixMinClose[reclaimIdx + 1] >= extremeLow) {
                                candidateSweeps.add(Triple("RISE", sweepLevel, sweepCandleIdx to extremeLow))
                            }
                        }
                    }
                }

                for ((h1Direction, sweepLevel, sweepAndExtreme) in candidateSweeps) {
                    val sweepExtreme = sweepAndExtreme.second
                    val sweepEpoch = sweepCandle.epoch

                    if ((invalidatedSweepEpochs["$symbol|$h1Direction"] ?: 0L) == sweepEpoch) continue

                    val targetSwing = if (h1Direction == "FALL") {
                        lows.lastOrNull { it.first in 1 until sweepCandleIdx }
                    } else {
                        highs.lastOrNull { it.first in 1 until sweepCandleIdx }
                    }

                    val breakIndex = if (targetSwing != null && sweepCandleIdx + 1 <= closed.lastIndex) {
                        (sweepCandleIdx + 1..closed.lastIndex).firstOrNull { idx ->
                            if (h1Direction == "FALL") closed[idx].close < targetSwing.second
                            else closed[idx].close > targetSwing.second
                        } ?: -1
                    } else -1

                    if (targetSwing == null || breakIndex < 0) {
                        if (h1Direction == "FALL" && sweepEpoch > unconfirmedBearEp) {
                            unconfirmedBearLvl = sweepLevel; unconfirmedBearEp = sweepEpoch
                        } else if (h1Direction == "RISE" && sweepEpoch > unconfirmedBullEp) {
                            unconfirmedBullLvl = sweepLevel; unconfirmedBullEp = sweepEpoch
                        }
                        continue
                    }

                    val breakLevel = targetSwing.second
                    val breakEpoch = closed[breakIndex].epoch
                    val structureLabel = if (h1Direction == "FALL") {
                        "BEARISH REVERSAL (24H HIGH SWEEP → BEARISH H1 CHoCH)"
                    } else {
                        "BULLISH REVERSAL (24H LOW SWEEP → BULLISH H1 CHoCH)"
                    }

                    if (h1Direction == "FALL") {
                        if (breakEpoch >= (bearishChochTime[symbol] ?: 0L)) {
                            bearishSweepLevel[symbol] = sweepLevel
                            bearishSweepTime[symbol] = sweepEpoch
                            bearishChochLevel[symbol] = breakLevel
                            bearishChochTime[symbol] = breakEpoch
                            bearishStructure[symbol] = structureLabel
                        }
                    } else {
                        if (breakEpoch >= (bullishChochTime[symbol] ?: 0L)) {
                            bullishSweepLevel[symbol] = sweepLevel
                            bullishSweepTime[symbol] = sweepEpoch
                            bullishChochLevel[symbol] = breakLevel
                            bullishChochTime[symbol] = breakEpoch
                            bullishStructure[symbol] = structureLabel
                        }
                    }

                    if (breakEpoch >= (h1StructureEpoch[symbol] ?: 0L)) {
                        h1SweepLevel[symbol] = sweepLevel
                        h1SweepTime[symbol] = sweepEpoch
                        h1MarketStructure[symbol] = structureLabel
                        h1ChochLevel[symbol] = breakLevel
                        h1ChochTime[symbol] = breakEpoch
                        h1BosLevel[symbol] = breakLevel
                        h1BosTime[symbol] = breakEpoch
                        h1StructureEpoch[symbol] = breakEpoch
                        if (h1Direction == "FALL") {
                            h1SwingHighPrice[symbol] = sweepExtreme
                            h1SwingHighEpoch[symbol] = sweepEpoch
                        } else {
                            h1SwingLowPrice[symbol] = sweepExtreme
                            h1SwingLowEpoch[symbol] = sweepEpoch
                        }
                    }

                    if (activeList.any {
                            it.direction == h1Direction &&
                                (it.h1SweepEpoch == sweepEpoch || it.identifiedEpoch == breakEpoch)
                        }) continue
                    if (consumedEngineSignals.any {
                            it.startsWith("$symbol|$h1Direction|$breakEpoch|")
                        }) continue

                    val obSearchStart = (sweepCandleIdx - 2).coerceAtLeast(0)
                    val obSearchEnd = (sweepCandleIdx + 2)
                        .coerceAtMost((breakIndex - 1).coerceAtLeast(sweepCandleIdx))
                    var foundOb: OrderBlockState? = null

                    fun makeOb(obIdx: Int): OrderBlockState {
                        val obCandle = closed[obIdx]
                        return OrderBlockState(
                            direction = h1Direction,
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
                    fun closedThroughOb(obIdx: Int): Boolean {
                        val obCandle = closed[obIdx]
                        return if (h1Direction == "FALL") {
                            suffixMaxClose[breakIndex + 1] > obCandle.high
                        } else {
                            suffixMinClose[breakIndex + 1] < obCandle.low
                        }
                    }

                    val extremeCandidates = (obSearchStart..obSearchEnd).sortedBy { idx ->
                        if (h1Direction == "FALL") -closed[idx].high else closed[idx].low
                    }
                    for (obIdx in extremeCandidates) {
                        if (closedThroughOb(obIdx)) continue
                        foundOb = makeOb(obIdx)
                        break
                    }

                    if (foundOb == null) {
                        val fallbackFrom = (breakIndex - 1).coerceAtLeast(sweepCandleIdx)
                        for (obIdx in fallbackFrom downTo obSearchStart) {
                            val obCandle = closed[obIdx]
                            val isOpposing = if (h1Direction == "FALL") {
                                obCandle.close > obCandle.open
                            } else {
                                obCandle.close < obCandle.open
                            }
                            if (!isOpposing || closedThroughOb(obIdx)) continue
                            foundOb = makeOb(obIdx)
                            break
                        }
                    }

                    val created = foundOb ?: continue
                    if (activeList.any {
                            it.direction == created.direction &&
                                it.originEpoch == created.originEpoch &&
                                it.low == created.low && it.high == created.high
                        }) continue

                    // Reconstruct touches while offline. An old touch is
                    // mitigated and must exit/re-enter; a touch inside the
                    // last 8 hours remains executable on reconnect.
                    val createdBuffer = ((created.high - created.low) * 0.05).coerceAtLeast(0.0)
                    var awaitingFreshTouch = false
                    for (laterCandle in closed.drop(breakIndex + 1)) {
                        val overlaps = laterCandle.high >= (created.low - createdBuffer) &&
                            laterCandle.low <= (created.high + createdBuffer)
                        val favourableOutside = if (created.direction == "RISE") {
                            laterCandle.low > created.high + createdBuffer
                        } else {
                            laterCandle.high < created.low - createdBuffer
                        }
                        if (awaitingFreshTouch) {
                            if (favourableOutside) awaitingFreshTouch = false
                            continue
                        }
                        if (!overlaps) continue
                        if (nowCheckSec - laterCandle.epoch <= touchExecutionWindowSec) {
                            markOrderBlockTouched(
                                symbol, created, laterCandle.epoch,
                                laterCandle.high, laterCandle.low
                            )
                            break
                        }
                        created.mitigatedEpoch = laterCandle.epoch
                        awaitingFreshTouch = true
                    }
                    created.awaitingFreshTouch = awaitingFreshTouch && !created.touched
                    created.confirmationMissed = !created.touched && created.mitigatedEpoch > 0L

                    // Never delete older valid OBs when a newer one appears.
                    activeList.add(created)
                    newObAdded = true
                }
            }

            if (activeList.none { it.direction == "RISE" } && unconfirmedBullEp > 0L &&
                unconfirmedBullEp > (bullishChochTime[symbol] ?: 0L)
            ) {
                bullishSweepLevel[symbol] = unconfirmedBullLvl
                bullishSweepTime[symbol] = unconfirmedBullEp
                bullishStructure[symbol] = "BULLISH 24H SWEEP"
                bullishChochLevel.remove(symbol); bullishChochTime.remove(symbol)
            }
            if (activeList.none { it.direction == "FALL" } && unconfirmedBearEp > 0L &&
                unconfirmedBearEp > (bearishChochTime[symbol] ?: 0L)
            ) {
                bearishSweepLevel[symbol] = unconfirmedBearLvl
                bearishSweepTime[symbol] = unconfirmedBearEp
                bearishStructure[symbol] = "BEARISH 24H SWEEP"
                bearishChochLevel.remove(symbol); bearishChochTime.remove(symbol)
            }

            activeList.sortBy { it.identifiedEpoch }
            syncPrimaryOrderBlock(symbol)
            val bullCount = activeList.count { it.direction == "RISE" }
            val bearCount = activeList.count { it.direction == "FALL" }
            obStatus[symbol] = when {
                bullCount > 0 && bearCount > 0 ->
                    "SMC ACTIVE · $bullCount BULLISH & $bearCount BEARISH 1H OBs ARMED"
                bullCount > 0 -> "STAGE 1–3 CONFIRMED · $bullCount BULLISH 1H OB(s) ARMED"
                bearCount > 0 -> "STAGE 1–3 CONFIRMED · $bearCount BEARISH 1H OB(s) ARMED"
                else -> "SCANNING SMC H1 STRUCTURE"
            }
            if (newObAdded) {
                freshChochDirection.remove(symbol)
                freshChochEpoch.remove(symbol)
                freshChochPrice.remove(symbol)
            }
            saveOrderBlockState(symbol)
        }
    }

    private fun evaluateOrderBlockTouchState(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) { evaluateOrderBlockTouchStateLocked(symbol, candles) }
    }
    private fun evaluateOrderBlockTouchStateLocked(symbol: String, candles: List<DerivApiClient.Candle>) {
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        if (activeList.isEmpty() || candles.size < 2) return
        val closed = candles.sortedBy { it.epoch }.dropLast(1)
        if (closed.isEmpty()) return

        val nowCheckSec = System.currentTimeMillis() / 1000L
        var anyStateChanged = false
        val iter = activeList.iterator()

        while (iter.hasNext()) {
            val ob = iter.next()
            if (ob.consumed || ob.invalidated) {
                iter.remove()
                anyStateChanged = true
                continue
            }

            // Legacy 15M CHoCH state is no longer used.
            if (ob.chochEpoch != 0L || ob.chochPrice != 0.0 || ob.chochClosePrice != 0.0) {
                ob.chochEpoch = 0L
                ob.chochPrice = 0.0
                ob.chochClosePrice = 0.0
                anyStateChanged = true
            }

            if (expireTouchIfNeeded(symbol, ob, nowCheckSec)) anyStateChanged = true

            val lastDirTradeExit = positions.values
                .filter { it.symbol == symbol && it.direction == ob.direction && it.status == "CLOSED" }
                .maxOfOrNull { maxOf(it.closedAt, it.executionEpoch) } ?: 0L

            if (lastDirTradeExit > 0L && ob.touched && ob.touchedEpoch <= lastDirTradeExit) {
                ob.mitigatedEpoch = maxOf(ob.mitigatedEpoch, ob.touchedEpoch)
                ob.touched = false
                ob.touchedEpoch = 0L
                ob.confirmationEpoch = 0L
                ob.confirmationClosePrice = 0.0
                ob.confirmationMissed = true
                ob.awaitingFreshTouch = true
                touchedOrderBlockEpochs.remove(orderBlockKey(symbol, ob))
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                anyStateChanged = true
            }

            val touchBuffer = ((ob.high - ob.low) * 0.05).coerceAtLeast(0.0)

            // H1 backfill records the hour start. Refine it to the first
            // overlapping M15 candle so the 8-hour deadline is from the
            // actual touch, not up to an hour early.
            if (ob.touched && ob.touchedEpoch > 0L && ob.touchedEpoch % 3600L == 0L) {
                val refined = closed.firstOrNull { candle ->
                    candle.epoch >= ob.identifiedEpoch + 3600L &&
                        candle.epoch >= ob.touchedEpoch &&
                        candle.epoch < ob.touchedEpoch + 3600L &&
                        candle.high >= (ob.low - touchBuffer) &&
                        candle.low <= (ob.high + touchBuffer)
                }
                if (refined != null && refined.epoch > ob.touchedEpoch) {
                    markOrderBlockTouched(symbol, ob, refined.epoch, refined.high, refined.low)
                    anyStateChanged = true
                }
            }

            val lockedTouchEpoch = maxOf(
                touchedOrderBlockEpochs[orderBlockKey(symbol, ob)] ?: 0L,
                touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] ?: 0L
            )
            if (!ob.touched && !ob.awaitingFreshTouch && lockedTouchEpoch > lastDirTradeExit &&
                lockedTouchEpoch > ob.identifiedEpoch &&
                nowCheckSec - lockedTouchEpoch <= touchExecutionWindowSec
            ) {
                val lockedCandle = closed.lastOrNull { it.epoch <= lockedTouchEpoch }
                markOrderBlockTouched(
                    symbol, ob, lockedTouchEpoch,
                    lockedCandle?.high ?: ob.high,
                    lockedCandle?.low ?: ob.low
                )
                anyStateChanged = true
            } else if (!ob.touched && lockedTouchEpoch > 0L &&
                nowCheckSec - lockedTouchEpoch > touchExecutionWindowSec
            ) {
                if (lockedTouchEpoch > ob.identifiedEpoch && lockedTouchEpoch > ob.mitigatedEpoch) {
                    ob.mitigatedEpoch = lockedTouchEpoch
                    ob.awaitingFreshTouch = true
                    ob.confirmationMissed = true
                }
                touchedOrderBlockEpochs.remove(orderBlockKey(symbol, ob))
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                anyStateChanged = true
            }

            if (!ob.touched) {
                var awaitingFreshTouch = ob.awaitingFreshTouch
                // Reconstruct the full touch history available in M15.
                // Touches older than 8 hours, or before the last same-side
                // trade exit, are mitigated: price must leave favourably
                // and enter again. A later touch inside 8 hours executes
                // even if it happened while the device was offline.
                for (candle in closed) {
                    if (candle.epoch < ob.identifiedEpoch + 3600L) continue
                    val overlaps = candle.high >= (ob.low - touchBuffer) &&
                        candle.low <= (ob.high + touchBuffer)
                    val favourableOutside = if (ob.direction == "RISE") {
                        candle.low > ob.high + touchBuffer
                    } else {
                        candle.high < ob.low - touchBuffer
                    }
                    if (awaitingFreshTouch) {
                        if (favourableOutside) awaitingFreshTouch = false
                        continue
                    }
                    if (!overlaps) continue
                    if (candle.epoch <= lastDirTradeExit ||
                        nowCheckSec - candle.epoch > touchExecutionWindowSec
                    ) {
                        if (candle.epoch > ob.mitigatedEpoch) {
                            ob.mitigatedEpoch = candle.epoch
                            anyStateChanged = true
                        }
                        awaitingFreshTouch = true
                        continue
                    }
                    markOrderBlockTouched(symbol, ob, candle.epoch, candle.high, candle.low)
                    awaitingFreshTouch = false
                    obStatus[symbol] = "STAGE 4 ${if (ob.direction == "RISE") "BULLISH" else "BEARISH"} 1H OB TOUCHED · EXECUTE WITHIN 8H AFTER H1 CLOSE ${if (ob.direction == "RISE") "ABOVE" else "BELOW"} OB"
                    anyStateChanged = true
                    break
                }
                if (ob.awaitingFreshTouch != awaitingFreshTouch) {
                    ob.awaitingFreshTouch = awaitingFreshTouch
                    anyStateChanged = true
                }
                if (!ob.touched && ob.mitigatedEpoch > 0L && !ob.confirmationMissed) {
                    ob.confirmationMissed = true
                    anyStateChanged = true
                }
            }

            if (ob.touched && ob.touchedEpoch in 1 until ob.identifiedEpoch) {
                // Touch predates the setup itself: stale state from an older OB.
                ob.touched = false; ob.touchedEpoch = 0L
                ob.confirmationEpoch = 0L; ob.confirmationClosePrice = 0.0
                ob.confirmationMissed = false; ob.awaitingFreshTouch = false
                touchedOrderBlockEpochs.remove(orderBlockKey(symbol, ob))
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                anyStateChanged = true
            }
            if (!ob.touched || ob.touchedEpoch <= 0L) continue

            val oldConfirmationEpoch = ob.confirmationEpoch
            val oldConfirmationMissed = ob.confirmationMissed
            val confirmation = refreshObConfirmation(symbol, ob, nowCheckSec)
            if (ob.confirmationEpoch != oldConfirmationEpoch || ob.confirmationMissed != oldConfirmationMissed) {
                anyStateChanged = true
            }
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val outsideWord = if (ob.direction == "RISE") "ABOVE" else "BELOW"
            obStatus[symbol] = when {
                confirmation != null -> "STAGE 5 $dirWord H1 CLOSED $outsideWord OB · ${if (autoTradingEnabled) "EXECUTING" else "READY · AUTO OFF"} · 8H TOUCH WINDOW"
                ob.confirmationMissed -> "STAGE 4 $dirWord TOUCH WINDOW EXPIRED · WAITING EXIT + FRESH TOUCH"
                else -> "STAGE 4 $dirWord 1H OB TOUCHED · WAITING H1 CLOSE $outsideWord OB · 8H WINDOW"
            }

            if (confirmation != null) {
                val currentQuote = latestPrices[symbol] ?: closed.last().close
                if (currentQuote > 0.0) {
                    evaluateOriginalEntries(symbol, currentQuote)
                }
            }
        }

        if (anyStateChanged) {
            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
        }
    }

        private fun evaluateOriginalEntries(symbol: String, quote: Double) {
        synchronized(engineLock) { evaluateOriginalEntriesLocked(symbol, quote) }
    }
    private fun evaluateOriginalEntriesLocked(symbol: String, quote: Double) {
        if (!autoTradingEnabled || !accountConnected || quote <= 0.0) return
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        val nowSec = System.currentTimeMillis() / 1000L

        // Stage 5 execution: only after an H1 candle closes outside the OB
        // in the trade direction. Closing inside the OB never executes.
        val readyCandidates = activeList
            .filter {
                !it.consumed && !it.invalidated && it.touched && it.touchedEpoch > 0L &&
                    nowSec - it.touchedEpoch <= touchExecutionWindowSec &&
                    refreshObConfirmation(symbol, it, nowSec) != null
            }
            .sortedWith(compareBy<OrderBlockState> { it.touchedEpoch }.thenBy { it.confirmationEpoch })
        if (readyCandidates.isEmpty()) return

        for (ob in readyCandidates) {
            val confirmationEpoch = ob.confirmationEpoch
            val confirmationClose = ob.confirmationClosePrice
            val entryDueEpoch = confirmationEpoch + 3600L
            val lastDirTradeExit = positions.values
                .filter { it.symbol == symbol && it.direction == ob.direction && it.status == "CLOSED" }
                .maxOfOrNull { maxOf(it.closedAt, it.executionEpoch) } ?: 0L
            if (lastDirTradeExit > 0L && ob.touchedEpoch <= lastDirTradeExit) {
                ob.mitigatedEpoch = maxOf(ob.mitigatedEpoch, ob.touchedEpoch)
                ob.touched = false
                ob.touchedEpoch = 0L
                ob.confirmationEpoch = 0L
                ob.confirmationClosePrice = 0.0
                ob.confirmationMissed = true
                ob.awaitingFreshTouch = true
                touchedOrderBlockEpochs.remove(orderBlockKey(symbol, ob))
                touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }

            val setupKey = "$symbol|${ob.direction}|${ob.identifiedEpoch}|${ob.touchedEpoch}|$confirmationEpoch|$entryDueEpoch"
            if (setupKey in consumedEngineSignals) {
                ob.consumed = true
                activeList.remove(ob)
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }

            if (positions.values.any {
                it.symbol == symbol && it.status != "CLOSED" &&
                    !it.status.startsWith("ERROR")
            }) return

            if (!canOpenNewTradeByPolicy()) {
                obStatus[symbol] = "TARGET REACHED (3% DAILY OR PLAN CAP) · TRADING PAUSED"
                return
            }

            val today = utcDayKey(nowSec)
            val stake = roundStake(dailyCapital * 0.01)
            if (stake <= 0.0 || availableBalance + 0.000001 < stake + reservedStake()) return
            val originalId = "H1-OB-CLOSE-$today-$symbol-SMC-${UUID.randomUUID()}"
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(ep: Long): String = if (ep > 0L) fmt.format(Date(ep * 1000L)) else "N/A"
            val submitted = openPosition(
                symbol = symbol, direction = ob.direction, role = "ORIGINAL", stake = stake,
                originalId = originalId, entryMssDirection = ob.marketStructure,
                entryMssCloseEpoch = ob.originEpoch, entryChochDirection = ob.direction,
                entryChochCloseEpoch = entryDueEpoch, entryMssPrice = ob.low,
                entryChochPrice = confirmationClose, entryLastCandleClosePrice = quote,
                entryLastCandleCloseEpoch = nowSec, engineType = "SMC_DIRECTIONAL"
            )
            if (!submitted) continue
            positions.values.firstOrNull { it.originalId == originalId }?.apply {
                initialStake = stake
                originalSignalDirection = ob.direction
                auditStage1Text = "1. $dirWord 24H LIQUIDITY SWEEP H1 @ ${ob.h1SweepPrice} (${ts(ob.h1SweepEpoch)})"
                auditStage2Text = "2. $dirWord H1 CHoCH @ ${ob.h1ChochPrice} (${ts(ob.h1ChochEpoch)})"
                auditStage3Text = "3. $dirWord 1H OB ${ob.low}-${ob.high} (${ts(ob.originEpoch)})"
                auditStage4Text = "4. $dirWord TOUCH 1H OB (${ts(ob.touchedEpoch)})"
                auditStage5Text = "5. $dirWord EXECUTION AFTER H1 CLOSE ${if (ob.direction == "RISE") "ABOVE" else "BELOW"} OB @ $confirmationClose (${ts(entryDueEpoch)})"
            }
            ob.consumed = true
            consumedEngineSignals.add(setupKey)
            activeList.remove(ob)
            freshChochDirection.remove(symbol); freshChochEpoch.remove(symbol); freshChochPrice.remove(symbol)
            syncPrimaryOrderBlock(symbol)
            obStatus[symbol] = "STAGE 5 $dirWord SMC EXECUTED (${ob.direction}) · SCANNING NEXT SETUP"
            saveOrderBlockState(symbol)
            savePositions()
            return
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
        engineType: String = ""
    ): Boolean {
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
        synchronized(positions) {
            val alreadyOccupied = positions.values.any {
                it.symbol == symbol &&
                    it.status != "CLOSED" &&
                    !it.status.startsWith("ERROR") &&
                    it.status !in setOf("BUY FAILED", "PROPOSAL FAILED") &&
                    (it.role == role && it.direction == direction)
            }
            if (alreadyOccupied) return false
            p.status = "REQUESTING PROPOSAL"
            p.executionEpoch = System.currentTimeMillis() / 1000L
            p.openedAtEpoch = p.executionEpoch
            positions[localId] = p
        }
        val req = ++requestCounter
        pendingRequests[req] = localId
                    val contractType = when {
            role == "ENDS_OUTSIDE" || direction == "ENDS OUTSIDE" -> "EXPIRYMISS"
            else -> "ONETOUCH"
        }
        val proposal = JSONObject()
            .put("proposal", 1)
            .put("amount", roundStake(roundedStake))
            .put("basis", "stake")
            .put("contract_type", contractType)
            .put("currency", accountCurrency)
            .put("duration", 3)
            .put("duration_unit", "h")
            .put("underlying_symbol", symbol)
            .put("req_id", req)
        val refPrice = (latestPrices[symbol] ?: entryLastCandleClosePrice).takeIf { it > 0.0 } ?: 100.0
        val defaultPct = when (symbol) {
            "R_10", "1HZ10V", "JD10" -> if (contractType == "EXPIRYMISS") 0.0010 else 0.0025
            "R_25", "1HZ25V", "JD25" -> if (contractType == "EXPIRYMISS") 0.0022 else 0.0055
            "R_50", "1HZ50V", "JD50" -> if (contractType == "EXPIRYMISS") 0.0044 else 0.0110
            "R_75", "1HZ75V", "JD75" -> if (contractType == "EXPIRYMISS") 0.0068 else 0.0170
            else -> if (contractType == "EXPIRYMISS") 0.0090 else 0.0220
        }
        val initialOffset = (refPrice * defaultPct).coerceAtLeast(0.0001)
        p.trailingCloseFloorPrice = initialOffset
        p.trailingCloseAttempts = 1
        val dec = when (symbol) {
            "R_10", "R_25" -> 3
            "R_50" -> 4
            else -> 2
        }
        if (contractType == "EXPIRYMISS") {
            proposal.put("barrier", String.format(Locale.US, "+%.${dec}f", initialOffset))
            proposal.put("barrier2", String.format(Locale.US, "-%.${dec}f", initialOffset))
        } else {
            val sign = if (direction == "RISE") "+" else "-"
            proposal.put("barrier", String.format(Locale.US, "$sign%.${dec}f", initialOffset))
        }

        if (!client.send(proposal)) {
            pendingRequests.remove(req)
            positions.remove(localId)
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
                    val matchingOb = if (pos.role == "ORIGINAL" && pos.entryChochCloseEpoch > 0L)
                        activeOrderBlocksByIndex[sym]?.firstOrNull {
                            it.direction == pos.direction && it.touched &&
                                ((it.confirmationEpoch > 0L && it.confirmationEpoch + 3600L == pos.entryChochCloseEpoch) ||
                                    touchEntryDueEpoch(it.touchedEpoch) == pos.entryChochCloseEpoch)
                        } else null
                    if (matchingOb != null) {
                        val setupKey = "$sym|${matchingOb.direction}|${matchingOb.identifiedEpoch}|${matchingOb.touchedEpoch}|${matchingOb.confirmationEpoch}|${pos.entryChochCloseEpoch}"
                        matchingOb.consumed = true
                        consumedEngineSignals.add(setupKey)
                        activeOrderBlocksByIndex[sym]?.remove(matchingOb)
                        syncPrimaryOrderBlock(sym)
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
        .put("confirmationEpoch", ob.confirmationEpoch)
        .put("confirmationClosePrice", ob.confirmationClosePrice)
        .put("confirmationMissed", ob.confirmationMissed)
        .put("touchedCandleHigh", ob.touchedCandleHigh)
        .put("touchedCandleLow", ob.touchedCandleLow)
        .put("m15SwingPrice", ob.m15SwingPrice)
        .put("m15SwingEpoch", ob.m15SwingEpoch)
        .put("entryObLow", ob.entryObLow)
        .put("entryObHigh", ob.entryObHigh)
        .put("entryObEpoch", ob.entryObEpoch)
        .put("m15ObTouched", ob.m15ObTouched)
        .put("m15ObTouchEpoch", ob.m15ObTouchEpoch)
        .put("chochEpoch", ob.chochEpoch)
        .put("chochPrice", ob.chochPrice)
        .put("chochClosePrice", ob.chochClosePrice)
        .put("entryPrice", ob.entryPrice)
        .put("entryEpoch", ob.entryEpoch)
        .put("consumed", ob.consumed)
        .put("invalidated", ob.invalidated)
        .put("mitigatedEpoch", ob.mitigatedEpoch)
        .put("awaitingFreshTouch", ob.awaitingFreshTouch)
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
            touched = j.optBoolean("touched", false),
            touchedEpoch = j.optLong("touchedEpoch", 0L),
            confirmationEpoch = j.optLong("confirmationEpoch", 0L),
            confirmationClosePrice = j.optDouble("confirmationClosePrice", 0.0),
            confirmationMissed = j.optBoolean("confirmationMissed", false),
            touchedCandleHigh = j.optDouble("touchedCandleHigh", 0.0),
            touchedCandleLow = j.optDouble("touchedCandleLow", 0.0),
            m15SwingPrice = j.optDouble("m15SwingPrice", 0.0),
            m15SwingEpoch = j.optLong("m15SwingEpoch", 0L),
            entryObLow = j.optDouble("entryObLow", 0.0),
            entryObHigh = j.optDouble("entryObHigh", 0.0),
            entryObEpoch = j.optLong("entryObEpoch", 0L),
            m15ObTouched = j.optBoolean("m15ObTouched", false),
            m15ObTouchEpoch = j.optLong("m15ObTouchEpoch", 0L),
            chochEpoch = j.optLong("chochEpoch", 0L),
            chochPrice = j.optDouble("chochPrice", 0.0),
            chochClosePrice = j.optDouble("chochClosePrice", 0.0),
            entryPrice = j.optDouble("entryPrice", 0.0),
            entryEpoch = j.optLong("entryEpoch", 0L),
            consumed = j.optBoolean("consumed", false),
            invalidated = j.optBoolean("invalidated", false),
            mitigatedEpoch = j.optLong("mitigatedEpoch", 0L),
            awaitingFreshTouch = j.optBoolean("awaitingFreshTouch", false)
        )
    }

    fun saveOrderBlockState(symbol: String) {
        syncPrimaryOrderBlock(symbol)
        val ob = orderBlocks[symbol]
        val list = activeOrderBlocksByIndex[symbol].orEmpty().filter { !it.consumed && !it.invalidated }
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
            if (restoredList.isNotEmpty()) {
                val nowSec = System.currentTimeMillis() / 1000L
                val deduped = restoredList
                    .distinctBy { orderBlockKey(symbol, it) }
                    .sortedBy { it.identifiedEpoch }
                    .toMutableList()
                deduped.forEach { expireTouchIfNeeded(symbol, it, nowSec) }
                activeOrderBlocksByIndex[symbol] = deduped
                syncPrimaryOrderBlock(symbol)
            }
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
                .put("trailingStopPercent", p.trailingStopPercent)
                .put("trailingClosePending", p.trailingClosePending)
                .put("trailingCloseRejected", p.trailingCloseRejected)
                .put("trailingCloseFloorPrice", p.trailingCloseFloorPrice)
                .put("trailingCloseAttempts", p.trailingCloseAttempts)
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
                .put("auditStage5Text", p.auditStage5Text))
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
                    trailingStopPercent = o.optDouble("trailingStopPercent", 0.0)
                    trailingClosePending = o.optBoolean("trailingClosePending", false)
trailingCloseRejected = o.optBoolean("trailingCloseRejected", false)
trailingCloseFloorPrice = o.optDouble("trailingCloseFloorPrice", 0.0)
trailingCloseAttempts = o.optInt("trailingCloseAttempts", 0)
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
}
val auditDirection = when {
    p.auditStage5Text.contains("BEARISH TOUCH BARRIER -") -> "FALL"
    p.auditStage5Text.contains("BULLISH TOUCH BARRIER +") -> "RISE"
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
    p.closedAt = p.executionEpoch.takeIf { it > 0L } ?: p.openedAtEpoch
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
                    reconnectStoredSessionIfAllowed()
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
        val label = when (position.symbol) {
            "R_10" -> "VIX 10"
            "R_25" -> "VIX 25"
            "R_50" -> "VIX 50"
            "R_75" -> "VIX 75"
            "R_100" -> "VIX 100"
            else -> position.symbol
        }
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
        val label = when (position.symbol) {
            "R_10" -> "VIX 10"
            "R_25" -> "VIX 25"
            "R_50" -> "VIX 50"
            "R_75" -> "VIX 75"
            "R_100" -> "VIX 100"
            else -> position.symbol
        }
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
        

