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
import java.util.UUID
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
    val activeLiquiditySweepsByIndex = ConcurrentHashMap<String, MutableList<LiquiditySweepState>>()
    val activeSetupWindowSec: Long = 30L * 24L * 3600L
    val m15ExecutionWindowSec: Long = 8L * 3600L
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
    @Volatile var autoTradingEnabled = true
    @Volatile var platformUserRole = "admin"
    @Volatile var investorPlanCode = ""
    @Volatile var investorPlanStatus = ""
    @Volatile var planStartCapital = 0.0
    @Volatile var availableDerivAccounts: List<DerivApiClient.DerivAccountInfo> = emptyList()

    private var requestCounter = 7000
    val consumedEngineSignals = Collections.newSetFromMap(ConcurrentHashMap(mapOf("init" to true)).apply { clear() })
    val originalTriggered = Collections.newSetFromMap(ConcurrentHashMap(mapOf("init" to true)).apply { clear() })

    private val settingsPrefs by lazy { getSharedPreferences("vi_settings", MODE_PRIVATE) }
    private val oauthPrefs by lazy { SecureTokenStore.oauthPrefs(this) }
    private val platformPrefs by lazy { SecureTokenStore.platformPrefs(this) }
    private val obPrefs by lazy { getSharedPreferences("vi_persistent_order_blocks", MODE_PRIVATE) }
    private val tradePrefs get() = getSharedPreferences(
        "vi_trade_engine_${executionMode.lowercase(Locale.US)}_${activeAccountId.ifBlank { "default" }}",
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
        var entryObLow: Double = 0.0,
        var entryObHigh: Double = 0.0,
        var entryObEpoch: Long = 0L,
        var entryObIdentifiedEpoch: Long = 0L,
        var m15ObTouched: Boolean = false,
        var m15ObTouchEpoch: Long = 0L,
        var m15ObTouchPrice: Double = 0.0,
        var m15ObRearmRequired: Boolean = false,
        var chochEpoch: Long = 0L,
        var chochPrice: Double = 0.0,
        var chochClosePrice: Double = 0.0,
        var entryPrice: Double = 0.0,
        var entryEpoch: Long = 0L,
        var consumed: Boolean = false,
        var invalidated: Boolean = false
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
        var trailingStopPercent: Double = 0.0,
        var trailingClosePending: Boolean = false,
        var trailingCloseRejected: Boolean = false,
        var trailingCloseFloorPrice: Double = 0.0,
        var trailingCloseAttempts: Int = 0,
        var scale20Triggered: Boolean = false,
        var scale30Triggered: Boolean = false,
        var scale40Triggered: Boolean = false,
        var scale60Triggered: Boolean = false,
        var initialStake: Double = stake,
        var exitPrice: Double = 0.0,
        var auditStage1Text: String = "",
        var auditStage2Text: String = "",
        var auditStage3Text: String = "",
        var auditStage4Text: String = "",
        var auditStage5Text: String = "",
        var auditStage6Text: String = ""
    )

    data class LiquiditySweepState(
        val direction: String,
        val level: Double,
        val sweepEpoch: Long,
        var extremePrice: Double = 0.0,
        var chochPrice: Double = 0.0,
        var chochEpoch: Long = 0L,
        var status: String = "WAITING H1 CHoCH"
    )
    fun getPlatformUserId(): String = activePlatformUserId

    fun setPlatformUser(userId: String) {
        val normalized = userId.trim()
        if (normalized == activePlatformUserId) return
        if (activePlatformUserId.isNotBlank() || client.isConnected() || client.isConnecting()) {
            client.disconnectAccount()
        }
        activePlatformUserId = normalized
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
        val saved = tradePrefs.getFloat(key, 0f).toDouble()
        if (saved <= 0.0) {
            planStartCapital = currentBalance
            tradePrefs.edit().putFloat(key, currentBalance.toFloat()).apply()
        } else {
            planStartCapital = saved
        }
    }
    fun canOpenNewTradeByPolicy(): Boolean {
        val isCappedRole = platformUserRole == "user" || platformUserRole == "investor"
        if (!isCappedRole) return true

        val today = utcDayKey(System.currentTimeMillis() / 1000L)
        val openBal = tradePrefs.getFloat("cycle_open_$today", dailyCapital.toFloat()).toDouble().takeIf { it > 0.0 } ?: dailyCapital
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
                m15CandlesByIndex[sym]?.let { evaluateFreshM15Choch(sym, it) }
                latestPrices[sym]?.let { evaluateOriginalEntries(sym, it) }
            }
        }
    }
    fun onManualRefreshM15(symbol: String) {
        m15CandlesByIndex[symbol]?.let { evaluateFreshM15Choch(symbol, it) }
        latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
    }
    fun switchExecutionMode(mode: String, forceReload: Boolean = false) {
        val normalized = if (mode.equals("REAL", true)) "REAL" else "DEMO"
        if (!forceReload && executionMode == normalized && tradingDayKey.isNotBlank()) return
        if (tradingDayKey.isNotBlank() && activeAccountId.isNotBlank()) savePositions()
        executionMode = normalized        
        pendingRequests.clear()
        subscribedContracts.clear()
        oauthPrefs.edit().putString("oauth_mode", executionMode).apply()
        positions.clear()
        originalTriggered.clear()
        consumedEngineSignals.clear()
        consumedEngineSignals.addAll(tradePrefs.getStringSet("consumed_engine_signals", emptySet()) ?: emptySet())
        tradingDayKey = tradePrefs.getString("day_key", "").orEmpty()
        dailyCapital = tradePrefs.getFloat("daily_capital", 0f).toDouble()
        platformUserRole = settingsPrefs.getString("platform_user_role", "admin").orEmpty()
        investorPlanCode = settingsPrefs.getString("investor_plan_code", "").orEmpty()
        investorPlanStatus = settingsPrefs.getString("investor_plan_status", "").orEmpty()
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
                    activeAccountId = accountId
                    switchExecutionMode(connectedMode, forceReload = true)
                }
                oauthPrefs.edit().putString("selected_deriv_account_id", accountId).apply()
                accountConnected = true
                updateNotificationText("Connected $accountId ($executionMode) · Engine Active 24/7")
                client.requestBalance()
                client.requestOpenTrades()
                m15CandlesByIndex.forEach { (symbol, candles) -> evaluateFreshM15Choch(symbol, candles) }
                if (!wasAlreadyConnected) {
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
                availableBalance = balance
                accountCurrency = currency
                ensurePlanBaselineCapital(balance)
                val today = utcDayKey(System.currentTimeMillis() / 1000L)
                if (tradingDayKey != today) {
                    tradingDayKey = today
                    dailyCapital = balance
                    originalTriggered.clear()
                    val editor = tradePrefs.edit()
                        .putString("day_key", today)
                        .putFloat("daily_capital", balance.toFloat())
                    if (!tradePrefs.contains("cycle_open_$today")) {
                        editor.putFloat("cycle_open_$today", balance.toFloat())
                    }
                    editor.apply()
                } else if (dailyCapital <= 0.0) {
                    dailyCapital = tradePrefs.getFloat("daily_capital", balance.toFloat()).toDouble()
                }
                activityCallback?.onBalance(balance, currency)
            }

            override fun onTick(symbol: String, quote: Double, epoch: Long) {
                if (symbol !in indexes || !quote.isFinite()) return
                synchronized(latestTickEpochs) {
                    val prev = latestTickEpochs[symbol] ?: Long.MIN_VALUE
                    if (epoch > 0L && epoch <= prev) return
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
                evaluateH1OrderBlock(symbol, sorted)
                reconcileRestoredOriginalPairs(symbol)
                if (!latestPrices.containsKey(symbol)) latestPrices[symbol] = sorted.last().close
                activityCallback?.onCandles(symbol, candles)
            }

            override fun onM15Candles(symbol: String, candles: List<DerivApiClient.Candle>) {
                if (symbol !in indexes || candles.isEmpty()) return
                val sorted = candles.sortedBy { it.epoch }
                m15CandlesByIndex[symbol] = sorted
                evaluateFreshM15Choch(symbol, sorted)
                latestPrices[symbol]?.let { evaluateOriginalEntries(symbol, it) }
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
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", true)
        val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        switchExecutionMode(savedMode)
        val notification = buildNotification("Maintaining Deriv connection & 24/7 dual engine")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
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
                    m15CandlesByIndex[sym]?.let { evaluateFreshM15Choch(sym, it) }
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

    private fun reconnectStoredSessionIfAllowed() {
        val platformToken = platformPrefs.getString("token", "").orEmpty()
        val mode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        val tokenKey = if (mode == "REAL") "real_token" else "demo_token"
        val derivToken = oauthPrefs.getString(tokenKey, "").orEmpty()
        val selectedAcctId = oauthPrefs.getString("selected_deriv_account_id", null)
        if (platformToken.isNotBlank() && derivToken.isNotBlank()) {
            switchExecutionMode(mode)
            client.ensureConnectedOnResume(derivToken, mode, selectedAcctId)
        }
    }
        // =========================================================================
    // TRADE DATA & STEPPED TRAILING STOP (+20% / +60% / +10%, NO STOP LOSS)
    // =========================================================================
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
                    position.status = "PROPOSAL FAILED"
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
                            if (position.auditStage6Text.isBlank()) {
                                position.auditStage6Text = "6. ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)"
                            } else if (!position.auditStage6Text.contains("ENDS OUTSIDE BARRIERS")) {
                                position.auditStage6Text += " · ENDS OUTSIDE BARRIERS $bHigh / $bLow (TARGET +60% PROFIT)"
                            }
                            retryProposal.put("contract_type", "EXPIRYMISS")
                                .put("barrier", bHigh)
                                .put("barrier2", bLow)
                        } else {
                            val touchBarrier = if (position.direction == "RISE") bHigh else bLow
                            val sideLbl = if (position.direction == "RISE") "BULLISH" else "BEARISH"
                            if (position.auditStage6Text.isBlank()) {
                                position.auditStage6Text = "6. $sideLbl TOUCH BARRIER $touchBarrier (TARGET +100% PROFIT)"
                            } else if (!position.auditStage6Text.contains("TOUCH BARRIER")) {
                                position.auditStage6Text += " · $sideLbl TOUCH BARRIER $touchBarrier (TARGET +100% PROFIT)"
                            }
                            retryProposal.put("contract_type", "ONETOUCH")
                                .put("barrier", touchBarrier)
                        }
                        if (client.send(retryProposal)) return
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
                client.send(buy)
            }
            "buy" -> {
                if (localId == null) return
                pendingRequests.remove(reqId)
                val buy = json.optJSONObject("buy") ?: return
                val position = positions[localId] ?: return
                position.contractId = buy.optLong("contract_id", 0L)
                if (position.contractId <= 0L) {
                    position.status = "BUY FAILED"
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
                m15CandlesByIndex[closingPosition.symbol]?.let { evaluateFreshM15Choch(closingPosition.symbol, it) }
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
                    val scUpper = c.optString("shortcode", "").uppercase(Locale.US)
                    val direction = when {
                        ctUpper == "CALL" -> "RISE"
                        ctUpper == "PUT" -> "FALL"
                        ctUpper == "ONETOUCH" -> if (scUpper.contains("_-")) "FALL" else "RISE"
                        ctUpper.startsWith("EXPIRYMISS") -> "ENDS OUTSIDE"
                        else -> continue
                    }
                    val stake = c.optDouble("buy_price", c.optDouble("purchase_price", 0.0))
                    val existing = positions.values.firstOrNull { it.contractId == id }
                    val portfolioExpiry = c.optLong("date_expiry", 0L)
                    val portfolioPurchase = c.optLong("purchase_time", 0L)
                    if (existing != null) {
                        existing.direction = direction
                        existing.expiryEpoch = portfolioExpiry.takeIf { it > 0L } ?: existing.expiryEpoch
                        if (portfolioPurchase > 0L) {
                            existing.openedAtEpoch = portfolioPurchase
                            if (existing.executionEpoch <= 0L) existing.executionEpoch = portfolioPurchase
                        }
                        if (existing.status != "CLOSING") existing.status = "OPEN"
                    } else {
                        val restored = Position("DERIV-$id", symbol, direction, "EXISTING", stake).apply {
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
            val scUpper = contract.optString("shortcode", "").uppercase(Locale.US)
            val direction = when {
                ctUpper == "CALL" -> "RISE"
                ctUpper == "PUT" -> "FALL"
                ctUpper == "ONETOUCH" -> if (scUpper.contains("_-")) "FALL" else "RISE"
                ctUpper.startsWith("EXPIRYMISS") -> "ENDS OUTSIDE"
                else -> return
            }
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
            m15CandlesByIndex[position.symbol]?.let { evaluateFreshM15Choch(position.symbol, it) }
            latestPrices[position.symbol]?.let { evaluateOriginalEntries(position.symbol, it) }
            return
        } else if (position.status != "CLOSING") {
            position.status = "OPEN"
        }
        if (position.status == "OPEN" && !isSold) {
            evaluateContractTrailingStop(position)
        }
        savePositions()
    }
        private fun isEndsOutsidePosition(position: Position): Boolean =
        position.role == "ENDS_OUTSIDE" || position.direction == "ENDS OUTSIDE"
    
            private fun trailingActivationPercent(role: String, isEndsOutside: Boolean = false): Double = when {
        role == "SCALE_20" || role == "SCALE_30" || role == "SCALE_40" -> 10.0
        else -> 20.0
    }

    private fun trailingProtectionPercent(peakPercent: Double, role: String = "ORIGINAL", isEndsOutside: Boolean = false): Double {
        if (!peakPercent.isFinite()) return 0.0
        val activation = trailingActivationPercent(role, isEndsOutside)
        if (peakPercent < activation) return 0.0
        if (role == "SCALE_20" || role == "SCALE_30" || role == "SCALE_40") {
            val completedSteps = floor((peakPercent - 10.0) / 10.0).toInt().coerceAtLeast(0)
            return completedSteps * 10.0
        }
        val completedSteps = floor((peakPercent - 20.0) / 10.0).toInt().coerceAtLeast(0)
        return (completedSteps * 10.0) + 10.0
    }

    private fun evaluateProfitPyramiding(position: Position, currentPercent: Double, nowEpoch: Long) {
        if (position.role != "ORIGINAL" || position.status != "OPEN" || !autoTradingEnabled || !accountConnected) return
        if (!canOpenNewTradeByPolicy()) return

        val baseStake = roundStake((dailyCapital * 0.01).takeIf { it > 0.0 } ?: position.initialStake)
        if (baseStake <= 0.0 || availableBalance + 0.000001 < baseStake) return
        val parentOriginalId = position.originalId.ifBlank { position.localId }

        if (!position.scale20Triggered && currentPercent >= 20.0) {
            position.scale20Triggered = true
            savePositions()
            val submitted = openPosition(
                symbol = position.symbol,
                direction = position.direction,
                role = "SCALE_20",
                stake = baseStake,
                originalId = parentOriginalId,
                entryMssDirection = position.entryMssDirection,
                entryMssCloseEpoch = position.entryMssCloseEpoch,
                entryChochDirection = position.entryChochDirection,
                entryChochCloseEpoch = position.entryChochCloseEpoch,
                entryMssPrice = position.entryMssPrice,
                entryChochPrice = position.entryChochPrice,
                entryLastCandleClosePrice = latestPrices[position.symbol] ?: position.entryLastCandleClosePrice,
                entryLastCandleCloseEpoch = nowEpoch,
                engineType = "SCALE_IN_+20%"
            )
            if (submitted) {
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == "SCALE_20" }?.apply {
                    auditStage1Text = "PYRAMID SCALE-IN (+20% PROFIT TRIGGERED ON ORIGINAL) · " + position.auditStage1Text
                    auditStage2Text = position.auditStage2Text
                    auditStage3Text = position.auditStage3Text
                    auditStage4Text = position.auditStage4Text
                    auditStage5Text = position.auditStage5Text
                    auditStage6Text = position.auditStage6Text
                }
                savePositions()
            }
        }

        if (!position.scale30Triggered && currentPercent >= 30.0) {
            position.scale30Triggered = true
            savePositions()
            val submitted = openPosition(
                symbol = position.symbol,
                direction = position.direction,
                role = "SCALE_30",
                stake = baseStake,
                originalId = parentOriginalId,
                entryMssDirection = position.entryMssDirection,
                entryMssCloseEpoch = position.entryMssCloseEpoch,
                entryChochDirection = position.entryChochDirection,
                entryChochCloseEpoch = position.entryChochCloseEpoch,
                entryMssPrice = position.entryMssPrice,
                entryChochPrice = position.entryChochPrice,
                entryLastCandleClosePrice = latestPrices[position.symbol] ?: position.entryLastCandleClosePrice,
                entryLastCandleCloseEpoch = nowEpoch,
                engineType = "SCALE_IN_+30%"
            )
            if (submitted) {
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == "SCALE_30" }?.apply {
                    auditStage1Text = "PYRAMID SCALE-IN (+30% PROFIT TRIGGERED ON ORIGINAL) · " + position.auditStage1Text
                    auditStage2Text = position.auditStage2Text
                    auditStage3Text = position.auditStage3Text
                    auditStage4Text = position.auditStage4Text
                    auditStage5Text = position.auditStage5Text
                    auditStage6Text = position.auditStage6Text
                }
                savePositions()
            }
        }

        if (!position.scale40Triggered && currentPercent >= 40.0) {
            position.scale40Triggered = true
            savePositions()
            val submitted = openPosition(
                symbol = position.symbol,
                direction = position.direction,
                role = "SCALE_40",
                stake = baseStake,
                originalId = parentOriginalId,
                entryMssDirection = position.entryMssDirection,
                entryMssCloseEpoch = position.entryMssCloseEpoch,
                entryChochDirection = position.entryChochDirection,
                entryChochCloseEpoch = position.entryChochCloseEpoch,
                entryMssPrice = position.entryMssPrice,
                entryChochPrice = position.entryChochPrice,
                entryLastCandleClosePrice = latestPrices[position.symbol] ?: position.entryLastCandleClosePrice,
                entryLastCandleCloseEpoch = nowEpoch,
                engineType = "SCALE_IN_+40%"
            )
            if (submitted) {
                positions.values.firstOrNull { it.originalId == parentOriginalId && it.role == "SCALE_40" }?.apply {
                    auditStage1Text = "PYRAMID SCALE-IN (+40% PROFIT TRIGGERED ON ORIGINAL) · " + position.auditStage1Text
                    auditStage2Text = position.auditStage2Text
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
            position.trailingClosePending || !position.canSell) return

        val nowEpoch = System.currentTimeMillis() / 1000L
        if (position.openedAtEpoch > 0L && (nowEpoch - position.openedAtEpoch) < 5L) return

        val currentPercent = (position.profit / position.stake) * 100.0   
        val isEndsOutside = isEndsOutsidePosition(position)
        val maxAllowedPct = if (isEndsOutside) 65.0 else 105.0
        val hardTpTriggerPct = if (isEndsOutside) 57.0 else 94.0
        val hardTpFloorPct = if (isEndsOutside) 54.0 else 90.0
            
            
        if (!currentPercent.isFinite() || currentPercent > maxAllowedPct) return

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
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()
    }


    private fun priceInZone(price: Double, low: Double, high: Double): Boolean =
        price.isFinite() && low.isFinite() && high.isFinite() &&
            low > 0.0 && high >= low && price >= low && price <= high

    private fun candleOverlapsZone(candle: DerivApiClient.Candle, low: Double, high: Double): Boolean =
        candle.high >= low && candle.low <= high

    private fun isValidH1OrderBlock(
        ob: OrderBlockState,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean =
        !ob.consumed && !ob.invalidated &&
            (ob.direction == "RISE" || ob.direction == "FALL") &&
            ob.low.isFinite() && ob.high.isFinite() && ob.low > 0.0 && ob.high >= ob.low &&
            ob.h1SweepPrice > 0.0 && ob.h1SweepEpoch > 0L &&
            ob.h1ChochPrice > 0.0 && ob.h1ChochEpoch > ob.h1SweepEpoch &&
            ob.originEpoch > 0L && ob.identifiedEpoch == ob.h1ChochEpoch &&
            nowSec - ob.identifiedEpoch in 0L..activeSetupWindowSec

    private fun hasValidM15OrderBlock(ob: OrderBlockState): Boolean =
        ob.touched && ob.touchedEpoch > 0L &&
            ob.entryObLow.isFinite() && ob.entryObHigh.isFinite() &&
            ob.entryObLow > 0.0 && ob.entryObHigh >= ob.entryObLow &&
            ob.entryObEpoch + 900L >= ob.touchedEpoch &&
            ob.entryObIdentifiedEpoch > ob.entryObEpoch &&
            ob.entryObIdentifiedEpoch >= ob.touchedEpoch

    private fun lastClosedTradeEpoch(symbol: String, direction: String): Long =
        positions.values
            .filter {
                it.symbol == symbol &&
                    (it.originalSignalDirection.ifBlank { it.direction } == direction) &&
                    it.status == "CLOSED" && it.closedAt > 0L
            }
            .maxOfOrNull { it.closedAt } ?: 0L

    private fun m15ExecutionReady(
        ob: OrderBlockState,
        nowSec: Long,
        lastExitEpoch: Long
    ): Boolean =
        hasValidM15OrderBlock(ob) && ob.m15ObTouched && !ob.m15ObRearmRequired &&
            ob.m15ObTouchEpoch >= ob.entryObIdentifiedEpoch &&
            ob.m15ObTouchEpoch > lastExitEpoch &&
            nowSec - ob.m15ObTouchEpoch in 0L..m15ExecutionWindowSec &&
            priceInZone(ob.m15ObTouchPrice, ob.entryObLow, ob.entryObHigh)

    private fun primaryOrderBlock(
        symbol: String,
        direction: String,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): OrderBlockState? =
        activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { it.direction == direction && isValidH1OrderBlock(it, nowSec) }
            .maxWithOrNull(
                compareBy<OrderBlockState> {
                    when {
                        m15ExecutionReady(it, nowSec, lastClosedTradeEpoch(symbol, direction)) -> 5
                        it.m15ObTouched && !it.m15ObRearmRequired -> 4
                        hasValidM15OrderBlock(it) -> 3
                        it.touched -> 2
                        else -> 1
                    }
                }.thenBy { it.identifiedEpoch }
            )

    private fun resetTouchAfterTrade(ob: OrderBlockState) {
        ob.touched = false
        ob.touchedEpoch = 0L
        ob.touchedCandleHigh = 0.0
        ob.touchedCandleLow = 0.0
        ob.m15SwingPrice = 0.0
        ob.m15SwingEpoch = 0L
        ob.entryObLow = 0.0
        ob.entryObHigh = 0.0
        ob.entryObEpoch = 0L
        ob.entryObIdentifiedEpoch = 0L
        ob.m15ObTouched = false
        ob.m15ObTouchEpoch = 0L
        ob.m15ObTouchPrice = 0.0
        ob.m15ObRearmRequired = false
        ob.chochEpoch = 0L
        ob.chochPrice = 0.0
        ob.chochClosePrice = 0.0
        ob.entryPrice = 0.0
        ob.entryEpoch = 0L
    }

    private fun refreshM15TouchEpisode(
        ob: OrderBlockState,
        closedM15: List<DerivApiClient.Candle>,
        nowSec: Long,
        lastExitEpoch: Long
    ): Boolean {
        if (!hasValidM15OrderBlock(ob)) return false
        var changed = false
        val episodes = mutableListOf<Pair<Long, Double>>()
        var inside = false
        closedM15
            .filter { it.epoch + 900L >= ob.entryObIdentifiedEpoch && it.epoch > lastExitEpoch }
            .forEach { candle ->
                val overlaps = candleOverlapsZone(candle, ob.entryObLow, ob.entryObHigh)
                if (overlaps && !inside) {
                    val touchEpoch = maxOf(candle.epoch, ob.entryObIdentifiedEpoch)
                    val touchPrice = when {
                        priceInZone(candle.open, ob.entryObLow, ob.entryObHigh) -> candle.open
                        priceInZone(candle.close, ob.entryObLow, ob.entryObHigh) -> candle.close
                        ob.direction == "RISE" -> ob.entryObHigh
                        else -> ob.entryObLow
                    }
                    episodes.add(touchEpoch to touchPrice)
                }
                inside = overlaps
            }
        val latestEpisode = episodes.lastOrNull()
        if (latestEpisode == null) {
            // Preserve a live tick touch inside the current, still-open M15 candle.
            if (ob.m15ObTouched && !ob.m15ObRearmRequired &&
                ob.m15ObTouchEpoch >= ob.entryObIdentifiedEpoch &&
                nowSec - ob.m15ObTouchEpoch in 0L..m15ExecutionWindowSec &&
                priceInZone(ob.m15ObTouchPrice, ob.entryObLow, ob.entryObHigh)
            ) return false
            if (ob.m15ObTouched || ob.m15ObRearmRequired) {
                ob.m15ObTouched = false
                ob.m15ObTouchEpoch = 0L
                ob.m15ObTouchPrice = 0.0
                ob.m15ObRearmRequired = false
                changed = true
            }
            return changed
        }
        val expired = nowSec - latestEpisode.first > m15ExecutionWindowSec
        val stillInside = closedM15.lastOrNull()?.let {
            candleOverlapsZone(it, ob.entryObLow, ob.entryObHigh)
        } == true
        val newTouched = !expired || stillInside
        val newRearm = expired && stillInside
        if (ob.m15ObTouched != newTouched ||
            ob.m15ObTouchEpoch != latestEpisode.first ||
            ob.m15ObTouchPrice != latestEpisode.second ||
            ob.m15ObRearmRequired != newRearm
        ) {
            ob.m15ObTouched = newTouched
            ob.m15ObTouchEpoch = if (newTouched) latestEpisode.first else 0L
            ob.m15ObTouchPrice = if (newTouched) latestEpisode.second else 0.0
            ob.m15ObRearmRequired = newRearm
            changed = true
        }
        return changed
    }

    private fun identifyM15OrderBlock(
        symbol: String,
        ob: OrderBlockState,
        candles: List<DerivApiClient.Candle>,
        nowSec: Long = System.currentTimeMillis() / 1000L
    ): Boolean {
        if (!ob.touched || ob.touchedEpoch <= 0L || candles.size < 4) return false
        val closed = candles.sortedBy { it.epoch }.dropLast(1)
        if (closed.size < 3) return false
        val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
        if (ob.touchedEpoch <= lastExit) return false

        if (hasValidM15OrderBlock(ob)) {
            val invalidated = closed.any {
                it.epoch >= ob.entryObIdentifiedEpoch &&
                    if (ob.direction == "RISE") it.close < ob.entryObLow
                    else it.close > ob.entryObHigh
            }
            if (!invalidated) {
                return refreshM15TouchEpisode(ob, closed, nowSec, lastExit)
            }
            ob.entryObLow = 0.0
            ob.entryObHigh = 0.0
            ob.entryObEpoch = 0L
            ob.entryObIdentifiedEpoch = 0L
            ob.m15ObTouched = false
            ob.m15ObTouchEpoch = 0L
            ob.m15ObTouchPrice = 0.0
            ob.m15ObRearmRequired = false
        }

        val h1Height = (ob.high - ob.low).coerceAtLeast(0.0000001)
        var best: OrderBlockState? = null
        var bestScore = -1.0
        for (i in closed.indices) {
            val candidate = closed[i]
            if (candidate.epoch + 900L <= ob.touchedEpoch) continue
            val opposing = if (ob.direction == "RISE") {
                candidate.close < candidate.open
            } else {
                candidate.close > candidate.open
            }
            if (!opposing) continue
            val overlap = minOf(candidate.high, ob.high) - maxOf(candidate.low, ob.low)
            val candidateMid = (candidate.low + candidate.high) / 2.0
            if (overlap <= 0.0 || candidateMid < ob.low || candidateMid > ob.high) continue

            var displacement: DerivApiClient.Candle? = null
            val end = minOf(closed.lastIndex, i + 12)
            for (j in i + 1..end) {
                val later = closed[j]
                val closesBeyondCandidate = if (ob.direction == "RISE") {
                    later.close > candidate.high
                } else {
                    later.close < candidate.low
                }
                if (!closesBeyondCandidate) continue
                val localExtremeBroken = if (ob.direction == "RISE") {
                    val priorHigh = closed.subList(i, j).maxOf { it.high }
                    later.close > priorHigh
                } else {
                    val priorLow = closed.subList(i, j).minOf { it.low }
                    later.close < priorLow
                }
                if (localExtremeBroken) {
                    displacement = later
                    break
                }
            }
            val displacementCandle = displacement ?: continue
            val identifiedEpoch = displacementCandle.epoch + 900L
            if (identifiedEpoch > nowSec + 900L) continue
            val invalidatedAfterIdentification = closed.any {
                it.epoch >= identifiedEpoch &&
                    if (ob.direction == "RISE") it.close < candidate.low
                    else it.close > candidate.high
            }
            if (invalidatedAfterIdentification) continue

            val score = overlap / h1Height
            val bestIdentified = best?.entryObIdentifiedEpoch ?: 0L
            if (identifiedEpoch > bestIdentified ||
                (identifiedEpoch == bestIdentified && score > bestScore)
            ) {
                bestScore = score
                best = ob.copy(
                    entryObLow = candidate.low,
                    entryObHigh = candidate.high,
                    entryObEpoch = candidate.epoch,
                    entryObIdentifiedEpoch = identifiedEpoch
                )
            }
        }
        val found = best ?: return false
        ob.entryObLow = found.entryObLow
        ob.entryObHigh = found.entryObHigh
        ob.entryObEpoch = found.entryObEpoch
        ob.entryObIdentifiedEpoch = found.entryObIdentifiedEpoch
        ob.m15SwingPrice = if (ob.direction == "RISE") found.entryObHigh else found.entryObLow
        ob.m15SwingEpoch = found.entryObIdentifiedEpoch
        refreshM15TouchEpisode(ob, closed, nowSec, lastExit)
        return true
    }

    private fun updateObStatus(symbol: String, nowSec: Long = System.currentTimeMillis() / 1000L) {
        val primary = listOfNotNull(
            primaryOrderBlock(symbol, "RISE", nowSec),
            primaryOrderBlock(symbol, "FALL", nowSec)
        ).maxWithOrNull(
            compareBy<OrderBlockState> {
                when {
                    m15ExecutionReady(it, nowSec, lastClosedTradeEpoch(symbol, it.direction)) -> 5
                    it.m15ObTouched && !it.m15ObRearmRequired -> 4
                    hasValidM15OrderBlock(it) -> 3
                    it.touched -> 2
                    else -> 1
                }
            }.thenBy { it.identifiedEpoch }
        )
        obStatus[symbol] = when {
            primary == null -> {
                val sweep = activeLiquiditySweepsByIndex[symbol].orEmpty()
                    .filter { nowSec - it.sweepEpoch in 0L..activeSetupWindowSec }
                    .maxByOrNull { it.sweepEpoch }
                when {
                    sweep == null -> "SCANNING H1 LIQUIDITY SWEEPS (30 DAYS)"
                    sweep.chochEpoch > 0L ->
                        "STAGE 2 ${if (sweep.direction == "RISE") "BULLISH" else "BEARISH"} H1 CHoCH · IDENTIFYING 1H OB"
                    else ->
                        "STAGE 1 ${if (sweep.direction == "RISE") "BULLISH" else "BEARISH"} H1 LIQUIDITY SWEEP · WAITING CHoCH"
                }
            }
            m15ExecutionReady(primary, nowSec, lastClosedTradeEpoch(symbol, primary.direction)) ->
                "STAGE 6 ${if (primary.direction == "RISE") "BULLISH" else "BEARISH"} 15M OB TOUCHED · EXECUTION"
            primary.m15ObTouched && primary.m15ObRearmRequired ->
                "STAGE 6 ${if (primary.direction == "RISE") "BULLISH" else "BEARISH"} TOUCH EXPIRED · WAITING EXIT AND RETOUCH 15M OB"
            hasValidM15OrderBlock(primary) ->
                "STAGE 5 ${if (primary.direction == "RISE") "BULLISH" else "BEARISH"} 15M OB IDENTIFIED · WAITING TOUCH"
            primary.touched ->
                "STAGE 4 ${if (primary.direction == "RISE") "BULLISH" else "BEARISH"} 1H OB TOUCHED · IDENTIFYING 15M OB"
            else ->
                "STAGE 3 ${if (primary.direction == "RISE") "BULLISH" else "BEARISH"} 1H OB ARMED · WAITING TOUCH"
        }
    }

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
        if (!quote.isFinite() || quote <= 0.0) return
        val list = activeOrderBlocksByIndex[symbol] ?: return
        if (list.isEmpty()) return
        val nowSec = if (epoch > 0L) epoch else (System.currentTimeMillis() / 1000L)
        var stateChanged = false
        var needM15Evaluation = false

        synchronized(list) {
            val iterator = list.iterator()
            while (iterator.hasNext()) {
                val ob = iterator.next()
                if (ob.consumed || ob.invalidated || !isValidH1OrderBlock(ob, nowSec)) {
                    iterator.remove()
                    stateChanged = true
                    continue
                }

                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                if (ob.touched && ob.touchedEpoch <= lastExit) {
                    resetTouchAfterTrade(ob)
                    touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                    stateChanged = true
                }
                if (nowSec < ob.identifiedEpoch + 3600L || nowSec <= lastExit) continue

                if (!ob.touched && priceInZone(quote, ob.low, ob.high)) {
                    ob.touched = true
                    ob.touchedEpoch = nowSec
                    ob.touchedCandleHigh = quote
                    ob.touchedCandleLow = quote
                    touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = nowSec
                    stateChanged = true
                    needM15Evaluation = true
                }
                if (!ob.touched) continue

                if (!hasValidM15OrderBlock(ob)) {
                    needM15Evaluation = true
                    continue
                }

                val insideM15 = priceInZone(quote, ob.entryObLow, ob.entryObHigh)
                if (insideM15) {
                    if (!ob.m15ObTouched && !ob.m15ObRearmRequired) {
                        ob.m15ObTouched = true
                        ob.m15ObTouchEpoch = nowSec
                        ob.m15ObTouchPrice = quote
                        stateChanged = true
                    } else if (ob.m15ObTouched && !ob.m15ObRearmRequired &&
                        nowSec - ob.m15ObTouchEpoch > m15ExecutionWindowSec
                    ) {
                        ob.m15ObRearmRequired = true
                        stateChanged = true
                    }
                } else if (ob.m15ObRearmRequired) {
                    ob.m15ObTouched = false
                    ob.m15ObTouchEpoch = 0L
                    ob.m15ObTouchPrice = 0.0
                    ob.m15ObRearmRequired = false
                    stateChanged = true
                } else if (ob.m15ObTouched &&
                    nowSec - ob.m15ObTouchEpoch > m15ExecutionWindowSec
                ) {
                    ob.m15ObTouched = false
                    ob.m15ObTouchEpoch = 0L
                    ob.m15ObTouchPrice = 0.0
                    stateChanged = true
                }
            }
        }

        if (needM15Evaluation) {
            m15CandlesByIndex[symbol]?.let { evaluateFreshM15Choch(symbol, it) }
        }
        if (stateChanged) {
            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
        }
    }

    private fun syncPrimaryOrderBlock(symbol: String) {
        val nowSec = System.currentTimeMillis() / 1000L
        val active = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, nowSec) }

        // Keep the liquidity registry complete even immediately after restart,
        // before the next H1 scan rebuilds every unconfirmed sweep.
        val sweepList = activeLiquiditySweepsByIndex.getOrPut(symbol) { mutableListOf() }
        synchronized(sweepList) {
            sweepList.removeAll { nowSec - it.sweepEpoch !in 0L..activeSetupWindowSec }
            active.forEach { ob ->
                val existing = sweepList.firstOrNull {
                    it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                }
                val status = when {
                    m15ExecutionReady(ob, nowSec, lastClosedTradeEpoch(symbol, ob.direction)) ->
                        "STAGE 6 · 15M OB TOUCHED"
                    ob.m15ObTouched && ob.m15ObRearmRequired ->
                        "STAGE 6 · TOUCH EXPIRED · WAITING RETOUCH"
                    hasValidM15OrderBlock(ob) -> "STAGE 5 · 15M OB IDENTIFIED"
                    ob.touched -> "STAGE 4 · 1H OB TOUCHED"
                    else -> "STAGE 3 · 1H OB ARMED"
                }
                if (existing == null) {
                    sweepList.add(
                        LiquiditySweepState(
                            direction = ob.direction,
                            level = ob.h1SweepPrice,
                            sweepEpoch = ob.h1SweepEpoch,
                            chochPrice = ob.h1ChochPrice,
                            chochEpoch = ob.h1ChochEpoch,
                            status = status
                        )
                    )
                } else {
                    existing.chochPrice = ob.h1ChochPrice
                    existing.chochEpoch = ob.h1ChochEpoch
                    existing.status = status
                }
            }
            sweepList.sortByDescending { it.sweepEpoch }
        }

        fun syncSide(direction: String) {
            val primary = primaryOrderBlock(symbol, direction, nowSec)
            val latestSweep = synchronized(sweepList) {
                sweepList.filter { it.direction == direction }.maxByOrNull { it.sweepEpoch }
            }
            if (direction == "RISE") {
                if (primary != null) bullishOrderBlocks[symbol] = primary
                else bullishOrderBlocks.remove(symbol)
                when {
                    primary != null -> {
                        bullishSweepLevel[symbol] = primary.h1SweepPrice
                        bullishSweepTime[symbol] = primary.h1SweepEpoch
                        bullishChochLevel[symbol] = primary.h1ChochPrice
                        bullishChochTime[symbol] = primary.h1ChochEpoch
                        bullishStructure[symbol] = primary.marketStructure
                    }
                    latestSweep != null -> {
                        bullishSweepLevel[symbol] = latestSweep.level
                        bullishSweepTime[symbol] = latestSweep.sweepEpoch
                        if (latestSweep.chochEpoch > 0L) {
                            bullishChochLevel[symbol] = latestSweep.chochPrice
                            bullishChochTime[symbol] = latestSweep.chochEpoch
                        } else {
                            bullishChochLevel.remove(symbol)
                            bullishChochTime.remove(symbol)
                        }
                        bullishStructure[symbol] = "BULLISH 24H LIQUIDITY SWEEP"
                    }
                    else -> {
                        bullishSweepLevel.remove(symbol); bullishSweepTime.remove(symbol)
                        bullishChochLevel.remove(symbol); bullishChochTime.remove(symbol)
                        bullishStructure.remove(symbol)
                    }
                }
            } else {
                if (primary != null) bearishOrderBlocks[symbol] = primary
                else bearishOrderBlocks.remove(symbol)
                when {
                    primary != null -> {
                        bearishSweepLevel[symbol] = primary.h1SweepPrice
                        bearishSweepTime[symbol] = primary.h1SweepEpoch
                        bearishChochLevel[symbol] = primary.h1ChochPrice
                        bearishChochTime[symbol] = primary.h1ChochEpoch
                        bearishStructure[symbol] = primary.marketStructure
                    }
                    latestSweep != null -> {
                        bearishSweepLevel[symbol] = latestSweep.level
                        bearishSweepTime[symbol] = latestSweep.sweepEpoch
                        if (latestSweep.chochEpoch > 0L) {
                            bearishChochLevel[symbol] = latestSweep.chochPrice
                            bearishChochTime[symbol] = latestSweep.chochEpoch
                        } else {
                            bearishChochLevel.remove(symbol)
                            bearishChochTime.remove(symbol)
                        }
                        bearishStructure[symbol] = "BEARISH 24H LIQUIDITY SWEEP"
                    }
                    else -> {
                        bearishSweepLevel.remove(symbol); bearishSweepTime.remove(symbol)
                        bearishChochLevel.remove(symbol); bearishChochTime.remove(symbol)
                        bearishStructure.remove(symbol)
                    }
                }
            }
        }
        syncSide("RISE")
        syncSide("FALL")

        val primaryOverall = listOfNotNull(
            primaryOrderBlock(symbol, "RISE", nowSec),
            primaryOrderBlock(symbol, "FALL", nowSec)
        ).maxWithOrNull(
            compareBy<OrderBlockState> {
                when {
                    m15ExecutionReady(it, nowSec, lastClosedTradeEpoch(symbol, it.direction)) -> 5
                    it.m15ObTouched && !it.m15ObRearmRequired -> 4
                    hasValidM15OrderBlock(it) -> 3
                    it.touched -> 2
                    else -> 1
                }
            }.thenBy { it.identifiedEpoch }
        )
        if (primaryOverall == null) {
            orderBlocks.remove(symbol)
            val latestSweep = synchronized(sweepList) { sweepList.maxByOrNull { it.sweepEpoch } }
            if (latestSweep == null) {
                h1SweepLevel.remove(symbol); h1SweepTime.remove(symbol)
                h1ChochLevel.remove(symbol); h1ChochTime.remove(symbol)
                h1BosLevel.remove(symbol); h1BosTime.remove(symbol)
                h1MarketStructure.remove(symbol); h1StructureEpoch.remove(symbol)
            } else {
                h1SweepLevel[symbol] = latestSweep.level
                h1SweepTime[symbol] = latestSweep.sweepEpoch
                h1MarketStructure[symbol] =
                    if (latestSweep.direction == "RISE") "BULLISH 24H LIQUIDITY SWEEP"
                    else "BEARISH 24H LIQUIDITY SWEEP"
                if (latestSweep.chochEpoch > 0L) {
                    h1ChochLevel[symbol] = latestSweep.chochPrice
                    h1ChochTime[symbol] = latestSweep.chochEpoch
                    h1BosLevel[symbol] = latestSweep.chochPrice
                    h1BosTime[symbol] = latestSweep.chochEpoch
                    h1StructureEpoch[symbol] = latestSweep.chochEpoch
                } else {
                    h1ChochLevel.remove(symbol); h1ChochTime.remove(symbol)
                    h1BosLevel.remove(symbol); h1BosTime.remove(symbol)
                    h1StructureEpoch[symbol] = latestSweep.sweepEpoch
                }
            }
        } else {
            orderBlocks[symbol] = primaryOverall
            h1SweepLevel[symbol] = primaryOverall.h1SweepPrice
            h1SweepTime[symbol] = primaryOverall.h1SweepEpoch
            h1ChochLevel[symbol] = primaryOverall.h1ChochPrice
            h1ChochTime[symbol] = primaryOverall.h1ChochEpoch
            h1BosLevel[symbol] = primaryOverall.h1ChochPrice
            h1BosTime[symbol] = primaryOverall.h1ChochEpoch
            h1MarketStructure[symbol] = primaryOverall.marketStructure
            h1StructureEpoch[symbol] = primaryOverall.identifiedEpoch
        }
        updateObStatus(symbol, nowSec)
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

        private fun reportInvalidation(symbol: String, stageLabel: String, reason: String) {
        if ((System.currentTimeMillis() / 1000L) - serviceBootEpochSec < 20L) {
            obStatus[symbol] = "INVALIDATED · $reason"
            return
        }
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
    }         
        private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(engineLock) {
            if (candles.size < 30) return
            val closed = candles.sortedBy { it.epoch }.dropLast(1)
            if (closed.size < 29) return

            val nowSec = System.currentTimeMillis() / 1000L
            val latestEpoch = closed.last().epoch
            val cutoffEpoch = latestEpoch - activeSetupWindowSec
            val activeList = activeOrderBlocksByIndex.getOrPut(symbol) { mutableListOf() }
            var listChanged = false

            synchronized(activeList) {
                val iter = activeList.iterator()
                while (iter.hasNext()) {
                    val existing = iter.next()
                    if (existing.consumed || existing.invalidated ||
                        !isValidH1OrderBlock(existing, nowSec)
                    ) {
                        iter.remove()
                        listChanged = true
                        continue
                    }
                    val invalidatingCandle = closed.firstOrNull { c ->
                        c.epoch >= existing.identifiedEpoch + 3600L &&
                            if (existing.direction == "RISE") c.close < existing.low
                            else c.close > existing.high
                    }
                    if (invalidatingCandle != null) {
                        existing.invalidated = true
                        reportInvalidation(
                            symbol,
                            "${if (existing.direction == "RISE") "BULLISH" else "BEARISH"} 1H OB ${existing.low}-${existing.high}",
                            "H1 candle closed at ${invalidatingCandle.close} " +
                                if (existing.direction == "RISE") "(below OB low ${existing.low})"
                                else "(above OB high ${existing.high})"
                        )
                        iter.remove()
                        listChanged = true
                        continue
                    }
                    val lastExit = lastClosedTradeEpoch(symbol, existing.direction)
                    if (existing.touched && existing.touchedEpoch <= lastExit) {
                        resetTouchAfterTrade(existing)
                        touchedOrderBlockEpochs.remove("$symbol|${existing.identifiedEpoch}")
                        listChanged = true
                    }
                    if (!existing.touched) {
                        val touch = closed.firstOrNull { c ->
                            c.epoch >= existing.identifiedEpoch + 3600L &&
                                c.epoch > lastExit &&
                                candleOverlapsZone(c, existing.low, existing.high)
                        }
                        if (touch != null) {
                            existing.touched = true
                            existing.touchedEpoch = touch.epoch
                            existing.touchedCandleHigh = touch.high
                            existing.touchedCandleLow = touch.low
                            touchedOrderBlockEpochs["$symbol|${existing.identifiedEpoch}"] = touch.epoch
                            listChanged = true
                        }
                    }
                }
            }

            val (highs, lows) = structuralSwings(closed, radius = 2)
            val prior24High = DoubleArray(closed.size) { Double.NaN }
            val prior24Low = DoubleArray(closed.size) { Double.NaN }
            for (i in closed.indices) {
                val fromEpoch = closed[i].epoch - 24L * 3600L
                var high = Double.NEGATIVE_INFINITY
                var low = Double.POSITIVE_INFINITY
                var count = 0
                var j = i - 1
                while (j >= 0 && closed[j].epoch >= fromEpoch) {
                    high = maxOf(high, closed[j].high)
                    low = minOf(low, closed[j].low)
                    count++
                    j--
                }
                if (count >= 12) {
                    prior24High[i] = high
                    prior24Low[i] = low
                }
            }

            val rebuiltSweeps = LinkedHashMap<String, LiquiditySweepState>()
            var newObAdded = false

            for (i in closed.indices) {
                val sweepCandle = closed[i]
                if (sweepCandle.epoch < cutoffEpoch) continue
                val candidates = mutableListOf<Triple<String, Double, Double>>()
                val highLevel = prior24High[i]
                val lowLevel = prior24Low[i]
                val previousBrokeHigh = i > 0 && !prior24High[i - 1].isNaN() &&
                    closed[i - 1].high > prior24High[i - 1]
                val previousBrokeLow = i > 0 && !prior24Low[i - 1].isNaN() &&
                    closed[i - 1].low < prior24Low[i - 1]
                if (!highLevel.isNaN() && sweepCandle.high > highLevel && !previousBrokeHigh) {
                    candidates.add(Triple("FALL", highLevel, sweepCandle.high))
                }
                if (!lowLevel.isNaN() && sweepCandle.low < lowLevel && !previousBrokeLow) {
                    candidates.add(Triple("RISE", lowLevel, sweepCandle.low))
                }

                for ((direction, sweepLevel, _) in candidates) {
                    val sweepEpoch = sweepCandle.epoch
                    val sweepKey = "$direction|$sweepEpoch"
                    if (rebuiltSweeps.containsKey(sweepKey)) continue

                    val lastSetupTradeEpoch = positions.values
                        .filter {
                            it.symbol == symbol &&
                                (it.originalSignalDirection.ifBlank { it.direction } == direction) &&
                                !it.status.startsWith("ERROR")
                        }
                        .maxOfOrNull { maxOf(it.executionEpoch, it.closedAt) } ?: 0L
                    if (lastSetupTradeEpoch > 0L && sweepEpoch <= lastSetupTradeEpoch) continue

                    val reclaimIdx = (i..closed.lastIndex).firstOrNull { idx ->
                        if (direction == "FALL") closed[idx].close < sweepLevel
                        else closed[idx].close > sweepLevel
                    } ?: continue
                    val sweepExtreme = if (direction == "FALL") {
                        (i..reclaimIdx).maxOf { closed[it].high }
                    } else {
                        (i..reclaimIdx).minOf { closed[it].low }
                    }
                    val failedIdx = (reclaimIdx + 1..closed.lastIndex).firstOrNull { idx ->
                        if (direction == "FALL") closed[idx].close > sweepExtreme
                        else closed[idx].close < sweepExtreme
                    } ?: -1

                    val targetSwing = if (direction == "FALL") {
                        lows.lastOrNull { it.first in 1 until i }
                    } else {
                        highs.lastOrNull { it.first in 1 until i }
                    }
                    val breakStart = maxOf(i + 1, reclaimIdx)
                    val breakIndex = if (targetSwing != null && breakStart <= closed.lastIndex) {
                        (breakStart..closed.lastIndex).firstOrNull { idx ->
                            if (direction == "FALL") closed[idx].close < targetSwing.second
                            else closed[idx].close > targetSwing.second
                        } ?: -1
                    } else -1

                    if (failedIdx >= 0 && (breakIndex < 0 || failedIdx < breakIndex)) continue

                    val sweepState = LiquiditySweepState(
                        direction = direction,
                        level = sweepLevel,
                        sweepEpoch = sweepEpoch,
                        extremePrice = sweepExtreme,
                        status = "WAITING H1 CHoCH"
                    )
                    rebuiltSweeps[sweepKey] = sweepState
                    if (targetSwing == null || breakIndex < 0) continue

                    val breakLevel = targetSwing.second
                    val breakEpoch = closed[breakIndex].epoch
                    if (nowSec - breakEpoch !in 0L..activeSetupWindowSec) {
                        rebuiltSweeps.remove(sweepKey)
                        continue
                    }
                    sweepState.chochPrice = breakLevel
                    sweepState.chochEpoch = breakEpoch
                    sweepState.status = "H1 CHoCH CONFIRMED · IDENTIFYING 1H OB"

                    val existingOb = synchronized(activeList) {
                        activeList.firstOrNull {
                            it.direction == direction && it.h1SweepEpoch == sweepEpoch &&
                                isValidH1OrderBlock(it, nowSec)
                        }
                    }
                    if (existingOb != null) continue

                    val structureLabel = if (direction == "FALL") {
                        "BEARISH REVERSAL (24H HIGH SWEEP → BEARISH H1 CHoCH)"
                    } else {
                        "BULLISH REVERSAL (24H LOW SWEEP → BULLISH H1 CHoCH)"
                    }
                    fun buildOb(obIdx: Int): OrderBlockState? {
                        val obCandle = closed[obIdx]
                        val closedThrough = closed.drop(breakIndex + 1).any { later ->
                            later.epoch >= breakEpoch + 3600L &&
                                if (direction == "FALL") later.close > obCandle.high
                                else later.close < obCandle.low
                        }
                        if (closedThrough) return null
                        return OrderBlockState(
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

                    val nearStart = (i - 2).coerceAtLeast(0)
                    val nearEnd = (i + 2).coerceAtMost((breakIndex - 1).coerceAtLeast(i))
                    val nearCandidates = (nearStart..nearEnd)
                        .filter { idx ->
                            val c = closed[idx]
                            if (direction == "FALL") c.close > c.open else c.close < c.open
                        }
                        .sortedBy { idx ->
                            if (direction == "FALL") -closed[idx].high else closed[idx].low
                        }
                    var foundOb: OrderBlockState? = null
                    for (obIdx in nearCandidates) {
                        foundOb = buildOb(obIdx)
                        if (foundOb != null) break
                    }
                    if (foundOb == null) {
                        for (obIdx in (breakIndex - 1) downTo nearStart) {
                            val c = closed[obIdx]
                            val opposing = if (direction == "FALL") c.close > c.open else c.close < c.open
                            if (!opposing) continue
                            foundOb = buildOb(obIdx)
                            if (foundOb != null) break
                        }
                    }
                    val created = foundOb ?: continue
                    val lastExit = lastClosedTradeEpoch(symbol, direction)
                    val touch = closed.drop(breakIndex + 1).firstOrNull { c ->
                        c.epoch >= created.identifiedEpoch + 3600L &&
                            c.epoch > lastExit &&
                            candleOverlapsZone(c, created.low, created.high)
                    }
                    if (touch != null) {
                        created.touched = true
                        created.touchedEpoch = touch.epoch
                        created.touchedCandleHigh = touch.high
                        created.touchedCandleLow = touch.low
                        touchedOrderBlockEpochs["$symbol|${created.identifiedEpoch}"] = touch.epoch
                    }
                    synchronized(activeList) {
                        if (activeList.none {
                                it.direction == direction && it.h1SweepEpoch == sweepEpoch
                            }
                        ) {
                            activeList.add(created)
                            newObAdded = true
                            listChanged = true
                        }
                    }
                }
            }

            synchronized(activeList) {
                activeList.sortBy { it.identifiedEpoch }
            }
            val finalSweeps = rebuiltSweeps.values
                .filter { nowSec - it.sweepEpoch in 0L..activeSetupWindowSec }
                .sortedByDescending { it.sweepEpoch }
                .toMutableList()
            activeLiquiditySweepsByIndex[symbol] = finalSweeps

            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
            if (activeList.any { it.touched }) {
                m15CandlesByIndex[symbol]?.let { evaluateFreshM15Choch(symbol, it) }
            }
        }
                    }

    private fun evaluateFreshM15Choch(symbol: String, candles: List<DerivApiClient.Candle>) {
        val activeList = activeOrderBlocksByIndex[symbol] ?: return
        if (candles.size < 4) return
        val closed = candles.sortedBy { it.epoch }.dropLast(1)
        if (closed.size < 3) return
        val nowSec = System.currentTimeMillis() / 1000L
        var anyStateChanged = false
        var executionReady = false

        synchronized(activeList) {
            val iter = activeList.iterator()
            while (iter.hasNext()) {
                val ob = iter.next()
                if (ob.consumed || ob.invalidated || !isValidH1OrderBlock(ob, nowSec)) {
                    iter.remove()
                    anyStateChanged = true
                    continue
                }
                val lastExit = lastClosedTradeEpoch(symbol, ob.direction)
                if (ob.touched && ob.touchedEpoch <= lastExit) {
                    resetTouchAfterTrade(ob)
                    touchedOrderBlockEpochs.remove("$symbol|${ob.identifiedEpoch}")
                    anyStateChanged = true
                }
                if (!ob.touched) {
                    val lockedTouch = touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] ?: 0L
                    if (lockedTouch >= ob.identifiedEpoch + 3600L && lockedTouch > lastExit) {
                        ob.touched = true
                        ob.touchedEpoch = lockedTouch
                        anyStateChanged = true
                    } else {
                        val touch = closed.firstOrNull { c ->
                            c.epoch >= ob.identifiedEpoch + 3600L &&
                                c.epoch > lastExit &&
                                candleOverlapsZone(c, ob.low, ob.high)
                        }
                        if (touch != null) {
                            ob.touched = true
                            ob.touchedEpoch = touch.epoch
                            ob.touchedCandleHigh = touch.high
                            ob.touchedCandleLow = touch.low
                            touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = touch.epoch
                            anyStateChanged = true
                        }
                    }
                }
                if (!ob.touched) continue
                if (identifyM15OrderBlock(symbol, ob, candles, nowSec)) {
                    anyStateChanged = true
                }
                if (m15ExecutionReady(ob, nowSec, lastExit)) executionReady = true
            }
        }

        if (anyStateChanged) {
            syncPrimaryOrderBlock(symbol)
            saveOrderBlockState(symbol)
        } else {
            syncPrimaryOrderBlock(symbol)
        }
        if (executionReady) {
            latestPrices[symbol]?.takeIf { it > 0.0 }?.let {
                evaluateOriginalEntries(symbol, it)
            }
        }
                    }

        private fun evaluateOriginalEntries(symbol: String, quote: Double) {
        if (!autoTradingEnabled || !accountConnected || quote <= 0.0) return
        val activeList = activeOrderBlocksByIndex[symbol] ?: return

        val nowForReady = System.currentTimeMillis() / 1000L
        val readyCandidates = synchronized(activeList) {
            activeList.filter {
                isValidH1OrderBlock(it, nowForReady) &&
                    m15ExecutionReady(it, nowForReady, lastClosedTradeEpoch(symbol, it.direction))
            }.sortedByDescending { it.m15ObTouchEpoch }
        }
        if (readyCandidates.isEmpty()) return

        for (ob in readyCandidates) {
            val lastDirTradeExit = lastClosedTradeEpoch(symbol, ob.direction)
            if (!m15ExecutionReady(ob, System.currentTimeMillis() / 1000L, lastDirTradeExit)) {
                if (ob.touched && ob.touchedEpoch <= lastDirTradeExit) {
                    resetTouchAfterTrade(ob)
                    syncPrimaryOrderBlock(symbol)
                    saveOrderBlockState(symbol)
                }
                continue
            }

            val setupKey = "$symbol|${ob.direction}|${ob.identifiedEpoch}|${ob.entryObIdentifiedEpoch}|${ob.m15ObTouchEpoch}"
            if (setupKey in consumedEngineSignals) {
                ob.consumed = true
                synchronized(activeList) { activeList.remove(ob) }
                syncPrimaryOrderBlock(symbol)
                saveOrderBlockState(symbol)
                continue
            }

            if (positions.values.any {
                it.symbol == symbol && it.status != "CLOSED" &&
                    !it.status.startsWith("ERROR") && !it.trailingCloseRejected
            }) return

            if (!canOpenNewTradeByPolicy()) {
                obStatus[symbol] = "TARGET REACHED (3% DAILY OR PLAN CAP) · TRADING PAUSED"
                return
            }

            val today = utcDayKey(System.currentTimeMillis() / 1000L)
            val stake = roundStake(dailyCapital * 0.01)
            val endsOutsideStake = roundStake(dailyCapital * 0.03)
            val totalRequiredStake = roundStake((stake * 2.0) + endsOutsideStake)
            if (stake <= 0.0 || availableBalance + 0.000001 < totalRequiredStake) return

            val originalId = "H1-M15-CHOCH-$today-$symbol-TRIPLE-${UUID.randomUUID()}"
            val nowSec = System.currentTimeMillis() / 1000L
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
            fun ts(ep: Long): String = if (ep > 0L) fmt.format(Date(ep * 1000L)) else "N/A"

            val stage1Audit = "1. $dirWord 24H LIQUIDITY SWEEP H1 @ ${ob.h1SweepPrice} (${ts(ob.h1SweepEpoch)})"
            val stage2Audit = "2. $dirWord H1 CHoCH @ ${ob.h1ChochPrice} (${ts(ob.h1ChochEpoch)})"
            val stage3Audit = "3. $dirWord 1H OB ${ob.low}-${ob.high} (origin ${ts(ob.originEpoch)} · identified ${ts(ob.identifiedEpoch)})"
            val stage4Audit = "4. $dirWord TOUCH 1H OB (${ts(ob.touchedEpoch)})"
            val stage5Audit = "5. $dirWord 15M OB ${ob.entryObLow}-${ob.entryObHigh} (origin ${ts(ob.entryObEpoch)} · identified ${ts(ob.entryObIdentifiedEpoch)})"
            val stage6Audit = "6. $dirWord TOUCH 15M OB @ ${ob.m15ObTouchPrice} (${ts(ob.m15ObTouchEpoch)}) · EXECUTION"

            // 1. Submit RISE leg (with +20% stepped trailing stop & pyramiding)
            val riseSubmitted = openPosition(
                symbol = symbol,
                direction = "RISE",
                role = "ORIGINAL",
                stake = stake,
                originalId = originalId,
                entryMssDirection = ob.marketStructure,
                entryMssCloseEpoch = ob.originEpoch,
                entryChochDirection = ob.direction,
                entryChochCloseEpoch = ob.m15ObTouchEpoch,
                entryMssPrice = ob.low,
                entryChochPrice = ob.m15ObTouchPrice,
                entryLastCandleClosePrice = quote,
                entryLastCandleCloseEpoch = nowSec,
                                engineType = "TOUCH_100%_CAP_BULLISH"
            )

            // 2. Submit BEARISH TOUCH leg simultaneously (+100% cap, +20% trailing stop & pyramiding)
            val fallSubmitted = openPosition(
                symbol = symbol,
                direction = "FALL",
                role = "ORIGINAL",
                stake = stake,
                originalId = originalId,
                entryMssDirection = ob.marketStructure,
                entryMssCloseEpoch = ob.originEpoch,
                entryChochDirection = ob.direction,
                entryChochCloseEpoch = ob.m15ObTouchEpoch,
                entryMssPrice = ob.low,
                entryChochPrice = ob.m15ObTouchPrice,
                entryLastCandleClosePrice = quote,
                entryLastCandleCloseEpoch = nowSec,
                engineType = "TOUCH_100%_CAP_BEARISH"
            )

            if (!riseSubmitted && !fallSubmitted) continue

            if (riseSubmitted) {
                positions.values.firstOrNull {
                    it.originalId == originalId && it.role == "ORIGINAL" && it.direction == "RISE"
                }?.apply {
                    initialStake = stake
                    originalSignalDirection = ob.direction
                    auditStage1Text = stage1Audit
                    auditStage2Text = stage2Audit
                    auditStage3Text = stage3Audit
                    auditStage4Text = stage4Audit
                    auditStage5Text = stage5Audit
                    auditStage6Text = stage6Audit
                }
            }

            if (fallSubmitted) {
                positions.values.firstOrNull {
                    it.originalId == originalId && it.role == "ORIGINAL" && it.direction == "FALL"
                }?.apply {
                    initialStake = stake
                    originalSignalDirection = ob.direction
                    auditStage1Text = stage1Audit
                    auditStage2Text = stage2Audit
                    auditStage3Text = stage3Audit
                    auditStage4Text = stage4Audit
                    auditStage5Text = stage5Audit
                    auditStage6Text = stage6Audit
                }
            }

            // 3. Submit ENDS OUTSIDE leg simultaneously (with +45% stepped trailing stop & +80% target)
            if (endsOutsideStake > 0.0) {
                val endsSubmitted = openPosition(
                    symbol = symbol,
                    direction = "ENDS OUTSIDE",
                    role = "ENDS_OUTSIDE",
                    stake = endsOutsideStake,
                    originalId = originalId,
                    entryMssDirection = ob.marketStructure,
                    entryMssCloseEpoch = ob.originEpoch,
                    entryChochDirection = ob.direction,
                    entryChochCloseEpoch = ob.m15ObTouchEpoch,
                    entryMssPrice = ob.low,
                    entryChochPrice = ob.m15ObTouchPrice,
                    entryLastCandleClosePrice = quote,
                    entryLastCandleCloseEpoch = nowSec,
                                        engineType = "ENDS_OUTSIDE_3%_CAP_60%_PROFIT"
                )
                if (endsSubmitted) {
                    positions.values.firstOrNull {
                        it.originalId == originalId && it.role == "ENDS_OUTSIDE"
                    }?.apply {
                        initialStake = endsOutsideStake
                        originalSignalDirection = ob.direction
                        auditStage1Text = stage1Audit
                        auditStage2Text = stage2Audit
                        auditStage3Text = stage3Audit
                        auditStage4Text = stage4Audit
                        auditStage5Text = stage5Audit
                    auditStage6Text = "$stage6Audit · ENDS OUTSIDE BARRIERS (TARGET +60% PROFIT AT EXPIRY)"
                    }
                }
            }
            ob.consumed = true
            consumedEngineSignals.add(setupKey)
            synchronized(activeList) { activeList.remove(ob) }
            activeLiquiditySweepsByIndex[symbol]?.let { sweeps ->
                synchronized(sweeps) {
                    sweeps.removeAll {
                        it.direction == ob.direction && it.sweepEpoch == ob.h1SweepEpoch
                    }
                }
            }
            freshChochDirection.remove(symbol)
            freshChochEpoch.remove(symbol)
            freshChochPrice.remove(symbol)
            syncPrimaryOrderBlock(symbol)
            obStatus[symbol] = if (activeList.isNotEmpty()) {
                "STAGE 6 $dirWord 15M OB TOUCH EXECUTED (RISE+FALL+ENDS) · OTHER ACTIVE OBs RETAINED"
            } else {
                "STAGE 6 $dirWord 15M OB TOUCH EXECUTED (RISE+FALL+ENDS) · SCANNING NEXT SETUP"
            }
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
                    val setupDirection = pos.originalSignalDirection.ifBlank { pos.direction }
                    val matchingOb = activeOrderBlocksByIndex[sym]?.firstOrNull {
                        it.direction == setupDirection &&
                            it.m15ObTouchEpoch > 0L &&
                            it.m15ObTouchEpoch == pos.entryChochCloseEpoch
                    }
                    if (matchingOb != null) {
                        val setupKey = "$sym|${matchingOb.direction}|${matchingOb.identifiedEpoch}|${matchingOb.entryObIdentifiedEpoch}|${matchingOb.m15ObTouchEpoch}"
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
            chochEpoch = j.optLong("chochEpoch", 0L),
            chochPrice = j.optDouble("chochPrice", 0.0),
            chochClosePrice = j.optDouble("chochClosePrice", 0.0),
            entryPrice = j.optDouble("entryPrice", 0.0),
            entryEpoch = j.optLong("entryEpoch", 0L),
            consumed = j.optBoolean("consumed", false),
            invalidated = j.optBoolean("invalidated", false)
        )
    }

    private fun serializeLiquiditySweep(sw: LiquiditySweepState): JSONObject = JSONObject()
        .put("direction", sw.direction)
        .put("level", sw.level)
        .put("sweepEpoch", sw.sweepEpoch)
        .put("extremePrice", sw.extremePrice)
        .put("chochPrice", sw.chochPrice)
        .put("chochEpoch", sw.chochEpoch)
        .put("status", sw.status)

    private fun deserializeLiquiditySweep(j: JSONObject): LiquiditySweepState? {
        val direction = j.optString("direction")
        val level = j.optDouble("level", 0.0)
        val epoch = j.optLong("sweepEpoch", 0L)
        if ((direction != "RISE" && direction != "FALL") || level <= 0.0 || epoch <= 0L) return null
        return LiquiditySweepState(
            direction = direction,
            level = level,
            sweepEpoch = epoch,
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
        val list = activeOrderBlocksByIndex[symbol].orEmpty()
            .filter { isValidH1OrderBlock(it, nowSec) }
        val sweeps = activeLiquiditySweepsByIndex[symbol].orEmpty()
            .filter { nowSec - it.sweepEpoch in 0L..activeSetupWindowSec }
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
        if (sweeps.isEmpty()) {
            e.remove("liquidity_sweep_list_$symbol")
        } else {
            val sweepArr = JSONArray()
            sweeps.forEach { sweepArr.put(serializeLiquiditySweep(it)) }
            e.putString("liquidity_sweep_list_$symbol", sweepArr.toString())
        }
        e.putString("ob_status_$symbol", obStatus[symbol] ?: "")
            .putString("choch_direction_$symbol", freshChochDirection[symbol] ?: "")
            .putLong("choch_epoch_$symbol", freshChochEpoch[symbol] ?: 0L)
            .putString("choch_price_$symbol", freshChochPrice[symbol]?.toString() ?: "")
            .commit()
    }

    private fun loadOrderBlockStates() {
        orderBlocks.clear()
        activeOrderBlocksByIndex.clear()
        bullishOrderBlocks.clear()
        bearishOrderBlocks.clear()
        activeLiquiditySweepsByIndex.clear()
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
            val validRestored = restoredList
                .filter { isValidH1OrderBlock(it, nowSec) }
                .distinctBy { "${it.direction}|${it.h1SweepEpoch}|${it.identifiedEpoch}|${it.originEpoch}" }
                .toMutableList()
            activeOrderBlocksByIndex[symbol] = validRestored
            val restoredSweeps = mutableListOf<LiquiditySweepState>()
            val rawSweeps = obPrefs.getString("liquidity_sweep_list_$symbol", null)
            if (!rawSweeps.isNullOrBlank()) {
                try {
                    val arr = JSONArray(rawSweeps)
                    for (i in 0 until arr.length()) {
                        deserializeLiquiditySweep(arr.getJSONObject(i))?.let {
                            if (nowSec - it.sweepEpoch in 0L..activeSetupWindowSec) {
                                restoredSweeps.add(it)
                            }
                        }
                    }
                } catch (_: Exception) {
                    obPrefs.edit().remove("liquidity_sweep_list_$symbol").apply()
                }
            }
            activeLiquiditySweepsByIndex[symbol] = restoredSweeps
                .distinctBy { "${it.direction}|${it.sweepEpoch}" }
                .sortedByDescending { it.sweepEpoch }
                .toMutableList()
            syncPrimaryOrderBlock(symbol)
            obPrefs.getString("ob_status_$symbol", null)?.takeIf { it.isNotBlank() }?.let { obStatus[symbol] = it }
            obPrefs.getString("choch_direction_$symbol", null)?.takeIf { it.isNotBlank() }?.let { freshChochDirection[symbol] = it }
            obPrefs.getLong("choch_epoch_$symbol", 0L).takeIf { it > 0L }?.let { freshChochEpoch[symbol] = it }
            obPrefs.getString("choch_price_$symbol", null)?.toDoubleOrNull()?.let { freshChochPrice[symbol] = it }
        }
    }

    fun savePositions() {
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
                .put("scale60Triggered", p.scale60Triggered)
                .put("initialStake", p.initialStake)
                .put("exitPrice", p.exitPrice)
                .put("auditStage1Text", p.auditStage1Text)
                .put("auditStage2Text", p.auditStage2Text)
                .put("auditStage3Text", p.auditStage3Text)
                .put("auditStage4Text", p.auditStage4Text)
                .put("auditStage5Text", p.auditStage5Text)
                .put("auditStage6Text", p.auditStage6Text))
        }
        tradePrefs.edit()
            .putString("positions", array.toString())
            .putStringSet("consumed_engine_signals", consumedEngineSignals.toSet())
            .commit()
    }

    private fun loadPositions() {
        consumedEngineSignals.clear()
        consumedEngineSignals.addAll(tradePrefs.getStringSet("consumed_engine_signals", emptySet()) ?: emptySet())
        val raw = tradePrefs.getString("positions", "") ?: return
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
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
scale60Triggered = o.optBoolean("scale60Triggered", false)
initialStake = o.optDouble("initialStake", o.getDouble("stake"))
exitPrice = o.optDouble("exitPrice", 0.0)
auditStage1Text = o.optString("auditStage1Text", "")
auditStage2Text = o.optString("auditStage2Text", "")
auditStage3Text = o.optString("auditStage3Text", "")
auditStage4Text = o.optString("auditStage4Text", "")
auditStage5Text = o.optString("auditStage5Text", "")
auditStage6Text = o.optString("auditStage6Text", "")
}
positions[p.localId] = p
if (p.contractId > 0 && p.status != "CLOSED" && accountConnected &&
client.getAccountType()?.equals(executionMode, true) == true
) subscribePosition(p.contractId)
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
        val body = "Stake: ${String.format(Locale.US, "%.2f", position.stake)} $accountCurrency ($executionMode) · ${position.engineType.ifBlank { "6-STAGE H1/M15" }}"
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
        val body = "Final P/L: $sign${String.format(Locale.US, "%.2f", position.profit)} $accountCurrency ($executionMode)"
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
        
