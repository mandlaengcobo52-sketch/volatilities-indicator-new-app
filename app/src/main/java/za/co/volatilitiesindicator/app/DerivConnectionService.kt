// START DerivConnectionService.kt — PART 1 OF 4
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
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val subscribedContracts = Collections.newSetFromMap(ConcurrentHashMap(mapOf(0L to true)).apply { clear() })
    private val serviceHandler = Handler(Looper.getMainLooper())
    private val candleRefreshTask = object : Runnable {
        override fun run() {
            client.refreshHistoricalCandles()
            if (!accountConnected && !client.isConnected() && !client.isConnecting()) {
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
    val indexes = listOf("R_10", "R_25", "R_50", "R_75", "R_100")
    val latestPrices = ConcurrentHashMap(mapOf("R_10" to 0.0)).apply { clear() }
    val latestTickEpochs = ConcurrentHashMap(mapOf("R_10" to 0L)).apply { clear() }
    val candlesByIndex = ConcurrentHashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    val m15CandlesByIndex = ConcurrentHashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    val dailyLevels = ConcurrentHashMap(mapOf("R_10" to (0.0 to 0.0))).apply { clear() }

    val positions = ConcurrentHashMap(mapOf("init" to Position("init", "R_10", "RISE", "ORIGINAL", 0.0))).apply { clear() }
    val pendingRequests = ConcurrentHashMap(mapOf(0 to "")).apply { clear() }
    val orderBlocks = ConcurrentHashMap(mapOf("init" to OrderBlockState("RISE", 0.0, 0.0, 0L))).apply { clear() }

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

    @Volatile var marketFeedConnected = false
    @Volatile var accountConnected = false
    @Volatile var activeAccountId = ""
    @Volatile var executionMode = "DEMO"
    @Volatile var availableBalance = 0.0
    @Volatile var dailyCapital = 0.0
    @Volatile var accountCurrency = "USD"
    @Volatile var tradingDayKey = ""
    @Volatile var autoTradingEnabled = true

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
        var m15ObTouched: Boolean = false,
        var m15ObTouchEpoch: Long = 0L,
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
        var initialStake: Double = stake,
        var exitPrice: Double = 0.0,
        var auditStage1Text: String = "",
        var auditStage2Text: String = "",
        var auditStage3Text: String = "",
        var auditStage4Text: String = "",
        var auditStage5Text: String = ""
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
loadPositions()
if (tradingDayKey.isNotBlank()) {
originalTriggered.addAll(tradePrefs.getStringSet("triggered_$tradingDayKey", emptySet()) ?: emptySet())
}
loadOrderBlockStates()
}
// END DerivConnectionService.kt — PART 1 OF 4

// START DerivConnectionService.kt — PART 2 OF 4
    val client: DerivApiClient by lazy {
        DerivApiClient(object : DerivApiClient.Callback {

            override fun onConnecting(message: String) {
                accountConnected = false
                updateNotificationText("Reconnecting to Deriv...")
                activityCallback?.onConnecting(message)
            }

            override fun onConnected(accountId: String, accountType: String) {
                val connectedMode = if (accountType.equals("REAL", true)) "REAL" else "DEMO"
                if (connectedMode != executionMode || activeAccountId != accountId) {
                    activeAccountId = accountId
                    switchExecutionMode(connectedMode, forceReload = true)
                }
                accountConnected = true
                updateNotificationText("Connected $accountId ($executionMode) · Engine Active 24/7")
                client.requestBalance()
                client.requestOpenTrades()
                m15CandlesByIndex.forEach { (symbol, candles) -> evaluateFreshM15Choch(symbol, candles) }
                activityCallback?.onConnected(accountId, accountType)
            }

            override fun onBalance(balance: Double, currency: String) {
                availableBalance = balance
                accountCurrency = currency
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
                accountConnected = false
                subscribedContracts.clear()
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
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", true)
        val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        switchExecutionMode(savedMode)
        val notification = buildNotification("Maintaining Deriv connection & 24/7 engine")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        client.requestHistoricalCandles()
        serviceHandler.removeCallbacks(candleRefreshTask)
        serviceHandler.postDelayed(candleRefreshTask, 15_000L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_BOOT_RECONNECT) {
            reconnectStoredSessionIfAllowed()
        } else {
            val requestedOwner = intent.getStringExtra(EXTRA_PLATFORM_USER_ID).orEmpty()
            if (requestedOwner.isNotBlank()) setPlatformUser(requestedOwner)
        }
        return START_STICKY
    }

    private fun reconnectStoredSessionIfAllowed() {
        val platformToken = platformPrefs.getString("token", "").orEmpty()
        val mode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        val tokenKey = if (mode == "REAL") "real_token" else "demo_token"
        val derivToken = oauthPrefs.getString(tokenKey, "").orEmpty()
        if (platformToken.isNotBlank() && derivToken.isNotBlank()) {
            switchExecutionMode(mode)
            client.ensureConnectedOnResume(derivToken, mode)
        }
    }

    // =========================================================================
    // TRADE DATA & STEPPED TRAILING STOP (+20% / +10%, NO STOP LOSS)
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
                val proposalId = json.optJSONObject("proposal")?.optString("id", "").orEmpty()
                val position = positions[localId] ?: return
                if (proposalId.isBlank()) {
                    position.status = "PROPOSAL FAILED"
                    return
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
                position.status = "CLOSING"
val useMarketFallback = position.trailingCloseRejected || position.trailingCloseAttempts >= 3
val minimumPayout = if (useMarketFallback) 0.0 else roundStake(position.stake * 1.90)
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
if (!position.trailingActivated) {
if (currentPercent < 20.0) return
position.trailingActivated = true
position.trailingPeakPercent = currentPercent
position.trailingStopPercent = trailingProtectionPercent(currentPercent)
}
if (currentPercent > position.trailingPeakPercent) {
position.trailingPeakPercent = currentPercent
position.trailingCloseRejected = false
position.trailingCloseAttempts = 0
}
position.trailingStopPercent = trailingProtectionPercent(position.trailingPeakPercent)
savePositions()
if (position.profit > 0.0 && currentPercent > 0.0 &&
currentPercent <= position.trailingStopPercent &&
currentPercent < position.trailingPeakPercent) {
position.trailingCloseAttempts += 1
position.trailingClosePending = true
position.status = "CLOSING"
val useMarketFallback = position.trailingCloseRejected || position.trailingCloseAttempts >= 3
val protectedFloorPercent = (position.trailingStopPercent - 2.0).coerceAtLeast(1.0)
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
// END DerivConnectionService.kt — PART 2 OF 4

// START DerivConnectionService.kt — PART 3 OF 4
// =========================================================================
// 6-STAGE DUAL ENGINE (REVERSAL & CONTINUATION · 10% STAKE · FULL AUDIT)
// =========================================================================
    private fun utcDayKey(epochSeconds: Long): String = "CYCLE_${epochSeconds / (3L * 86400L)}"

    private fun roundStake(value: Double): Double =
        BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()

    private fun calculatePreviousDailyLevels(symbol: String, candles: List<DerivApiClient.Candle>) {
        val grouped = candles.groupBy { it.epoch / 86400L }.toSortedMap()
        if (grouped.size < 2) return
        val currentDay = System.currentTimeMillis() / 1000L / 86400L
        val completed = grouped.filterKeys { it < currentDay }.entries.lastOrNull() ?: return
        val high = completed.value.maxOf { it.high }
        val low = completed.value.minOf { it.low }
        if (high > low && high.isFinite() && low.isFinite()) {
            dailyLevels[symbol] = high to low
        }
    }

    private fun confirmedSwings(candles: List<DerivApiClient.Candle>): Pair<List<Pair<Int, Double>>, List<Pair<Int, Double>>> {
        val highs = ArrayList(listOf(0 to 0.0)).apply { clear() }
        val lows = ArrayList(listOf(0 to 0.0)).apply { clear() }
        if (candles.size < 5) return highs to lows
        for (i in 1 until candles.lastIndex) {
            if (candles[i].high >= candles[i - 1].high && candles[i].high > candles[i + 1].high) highs.add(i to candles[i].high)
            if (candles[i].low <= candles[i - 1].low && candles[i].low < candles[i + 1].low) lows.add(i to candles[i].low)
        }
        return highs to lows
    }

    private fun structuralSwings(candles: List<DerivApiClient.Candle>, radius: Int = 2): Pair<List<Pair<Int, Double>>, List<Pair<Int, Double>>> {
        val highs = ArrayList(listOf(0 to 0.0)).apply { clear() }
        val lows = ArrayList(listOf(0 to 0.0)).apply { clear() }
        if (candles.size < radius * 2 + 3) return confirmedSwings(candles)
        for (i in radius until candles.size - radius) {
            var isHigh = true
            var isLow = true
            for (offset in 1..radius) {
                if (candles[i].high < candles[i - offset].high || candles[i].high <= candles[i + offset].high) isHigh = false
                if (candles[i].low > candles[i - offset].low || candles[i].low >= candles[i + offset].low) isLow = false
            }
            if (isHigh) highs.add(i to candles[i].high)
            if (isLow) lows.add(i to candles[i].low)
        }
        return if (highs.size >= 2 && lows.size >= 2) highs to lows else confirmedSwings(candles)
    }

    private fun checkIntraHourOrderBlockTouch(symbol: String, quote: Double, epoch: Long) {
        synchronized(orderBlocks) {
            val ob = orderBlocks[symbol] ?: return
            if (ob.invalidated || ob.consumed || ob.touched) return
            if (!quote.isFinite() || quote < ob.low || quote > ob.high) return
            val liveM15 = m15CandlesByIndex[symbol]?.lastOrNull()
            val liveH1 = candlesByIndex[symbol]?.lastOrNull()
            val touchEpoch = (liveM15?.epoch ?: liveH1?.epoch ?: epoch).takeIf { it > 0L }
                ?: (System.currentTimeMillis() / 1000L)
            ob.touched = true
            touchedOrderBlockEpochs["$symbol|${ob.identifiedEpoch}"] = touchEpoch
            ob.touchedEpoch = touchEpoch
            ob.touchedCandleHigh = maxOf(liveH1?.high ?: quote, quote)
            ob.touchedCandleLow = minOf(liveH1?.low ?: quote, quote)
            saveOrderBlockState(symbol)
        }
        m15CandlesByIndex[symbol]?.let { evaluateFreshM15Choch(symbol, it) }
    }

    private fun evaluateH1OrderBlock(symbol: String, candles: List<DerivApiClient.Candle>) {
        synchronized(orderBlocks) {
            if (candles.size < 14) return
            val closed = candles.sortedBy { it.epoch }.dropLast(1)
            if (closed.size < 13) return
            val (highs, lows) = structuralSwings(closed, radius = 2)

            val active = orderBlocks[symbol]
            if (active != null) {
                val isStaleSetup = active.h1SweepEpoch > 0L && (closed.last().epoch - active.h1SweepEpoch) > (48L * 3600L)
                if (active.invalidated || active.high <= active.low || isStaleSetup) {
                    orderBlocks.remove(symbol)
                    saveOrderBlockState(symbol)
                } else if (!active.consumed) {
                    val subsequentCandles = closed.filter { it.epoch > active.identifiedEpoch }
                    var invalidatedNow = false
                    for (candle in subsequentCandles) {
                        val broken = if (active.direction == "RISE") candle.close < active.low else candle.close > active.high
                        if (broken) {
                            invalidatedNow = true
                            break
                        }
                        if (!active.touched && candle.high >= active.low && candle.low <= active.high) {
                            active.touched = true
                            active.touchedEpoch = candle.epoch
                            active.touchedCandleHigh = candle.high
                            active.touchedCandleLow = candle.low
                            saveOrderBlockState(symbol)
                        }
                    }
                    if (invalidatedNow) {
                        orderBlocks.remove(symbol)
                        obStatus[symbol] = "H1 ORDER BLOCK INVALIDATED · SCANNING FOR NEW SETUP"
                        freshChochDirection.remove(symbol)
                        freshChochEpoch.remove(symbol)
                        freshChochPrice.remove(symbol)
                        saveOrderBlockState(symbol)
                    } else if (active.touched) {
                        m15CandlesByIndex[symbol]?.let { evaluateFreshM15Choch(symbol, it) }
                    }
                }
            }

            if (highs.size < 2 || lows.size < 2) return

            var h1Direction = ""
            var setupMode = "REVERSAL"
            var sweepLevel = 0.0
            var sweepCandleIdx = -1
            var sweepExtreme = 0.0

            for (i in closed.lastIndex downTo 6) {
                val c = closed[i]

                val priorHigh = highs.lastOrNull { it.first < i - 1 }
                if (priorHigh != null && c.high > priorHigh.second && closed[i - 1].high <= priorHigh.second) {
                    val reclaimIdx = (i..minOf(i + 3, closed.lastIndex)).firstOrNull { idx -> closed[idx].close < priorHigh.second }
                    if (reclaimIdx != null) {
                        val extremeHigh = (i..reclaimIdx).maxOf { closed[it].high }
                        if (closed.drop(reclaimIdx + 1).none { it.close > extremeHigh }) {
                            val olderHigh = highs.lastOrNull { it.first < priorHigh.first }
                            val isContinuation = olderHigh != null && priorHigh.second < olderHigh.second
                            h1Direction = "FALL"
                            setupMode = if (isContinuation) "CONTINUATION" else "REVERSAL"
                            sweepLevel = priorHigh.second
                            sweepCandleIdx = i
                            sweepExtreme = extremeHigh
                            break
                        }
                    }
                }

                val priorLow = lows.lastOrNull { it.first < i - 1 }
                if (priorLow != null && c.low < priorLow.second && closed[i - 1].low >= priorLow.second) {
                    val reclaimIdx = (i..minOf(i + 3, closed.lastIndex)).firstOrNull { idx -> closed[idx].close > priorLow.second }
                    if (reclaimIdx != null) {
                        val extremeLow = (i..reclaimIdx).minOf { closed[it].low }
                        if (closed.drop(reclaimIdx + 1).none { it.close < extremeLow }) {
                            val olderLow = lows.lastOrNull { it.first < priorLow.first }
                            val isContinuation = olderLow != null && priorLow.second > olderLow.second
                            h1Direction = "RISE"
                            setupMode = if (isContinuation) "CONTINUATION" else "REVERSAL"
                            sweepLevel = priorLow.second
                            sweepCandleIdx = i
                            sweepExtreme = extremeLow
                            break
                        }
                    }
                }
            }

            if (h1Direction.isBlank() || sweepCandleIdx < 0) return
            val sweepEpoch = closed[sweepCandleIdx].epoch
            if ((closed.last().epoch - sweepEpoch) > (48L * 3600L)) return

            val breakTag = if (setupMode == "CONTINUATION") "H1 BOS" else "H1 CHoCH"
            val structureLabel = if (h1Direction == "FALL") {
                "BEARISH $setupMode (BEARISH SWEEP → BEARISH $breakTag)"
            } else {
                "BULLISH $setupMode (BULLISH SWEEP → BULLISH $breakTag)"
            }
            h1MarketStructure[symbol] = structureLabel
            h1SweepLevel[symbol] = sweepLevel
            h1SweepTime[symbol] = sweepEpoch

            val targetSwing = if (h1Direction == "FALL") lows.lastOrNull { it.first <= sweepCandleIdx }
            else highs.lastOrNull { it.first <= sweepCandleIdx }

            val breakIndex = if (targetSwing != null) {
                (sweepCandleIdx + 1..closed.lastIndex).firstOrNull { idx ->
                    if (h1Direction == "FALL") closed[idx].close < targetSwing.second
                    else closed[idx].close > targetSwing.second
                } ?: -1
            } else -1

            if (targetSwing == null || breakIndex < 0) {
               }
}
private fun evaluateOriginalEntries(symbol: String, quote: Double) {
if (!autoTradingEnabled || !accountConnected || dailyCapital <= 0.0 || !quote.isFinite()) return
val ob = orderBlocks[symbol] ?: return
if (ob.consumed || ob.invalidated || ob.chochEpoch <= 0L) return
val setupKey = "$symbol|${ob.direction}|${ob.originEpoch}|${ob.h1SweepEpoch}"
if (setupKey in consumedEngineSignals) {
ob.consumed = true
saveOrderBlockState(symbol)
return
}
val today = utcDayKey(System.currentTimeMillis() / 1000L)
if (positions.values.any {
it.symbol == symbol && it.status != "CLOSED" &&
!it.status.startsWith("ERROR") && it.status !in setOf("BUY FAILED", "PROPOSAL FAILED")
}) return
val stake = roundStake(dailyCapital * 0.10)
if (stake <= 0.0 || availableBalance + 0.000001 < stake) return
val originalId = "H1-M15-CHOCH-${today}-${symbol}-${UUID.randomUUID()}"
val submitted = openPosition(
symbol = symbol,
direction = ob.direction,
role = "ORIGINAL",
stake = stake,
originalId = originalId,
entryMssDirection = ob.marketStructure,
entryMssCloseEpoch = ob.originEpoch,
entryChochDirection = ob.direction,
entryChochCloseEpoch = ob.chochEpoch,
entryMssPrice = ob.low,
entryChochPrice = ob.chochPrice,
entryLastCandleClosePrice = quote,
entryLastCandleCloseEpoch = System.currentTimeMillis() / 1000L,
engineType = "RISE_FALL_6_STAGE_${ob.setupMode}"
)
if (!submitted) return
val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
val st2Name = if (ob.setupMode == "CONTINUATION") "$dirWord H1 BOS" else "$dirWord H1 CHoCH"
val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
fun ts(ep: Long): String = if (ep > 0L) fmt.format(Date(ep * 1000L)) else "N/A"
positions.values.firstOrNull { it.originalId == originalId }?.apply {
initialStake = stake
auditStage1Text = "1. $dirWord LIQUIDITY SWEEP H1 @ ${ob.h1SweepPrice} (${ts(ob.h1SweepEpoch)})"
auditStage2Text = "2. $st2Name @ ${ob.h1ChochPrice} (${ts(ob.h1ChochEpoch)})"
auditStage3Text = "3. $dirWord 1H OB ${ob.low}-${ob.high} (${ts(ob.originEpoch)})"
auditStage4Text = "4. $dirWord TOUCH 1H OB (${ts(ob.touchedEpoch)})"
auditStage5Text = "5. $dirWord CHoCH ON 15M @ ${ob.chochPrice} (${ts(ob.chochEpoch)})"
}
ob.consumed = true
consumedEngineSignals.add(setupKey)
obStatus[symbol] = "STAGE 6 EXECUTED (${ob.setupMode}) · SCANNING NEXT SETUP"
saveOrderBlockState(symbol)
savePositions()
}
// END DerivConnectionService.kt — PART 3 OF 4 

// START DerivConnectionService.kt — PART 4 OF 4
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
                    it.status !in setOf("BUY FAILED", "PROPOSAL FAILED")
            }
            if (alreadyOccupied) return false
            p.status = "REQUESTING PROPOSAL"
            positions[localId] = p
        }
        val req = ++requestCounter
        pendingRequests[req] = localId
        val contractType = if (direction == "RISE") "CALL" else "PUT"
        val proposal = JSONObject()
            .put("proposal", 1)
            .put("amount", roundStake(roundedStake))
            .put("basis", "stake")
            .put("contract_type", contractType)
            .put("currency", accountCurrency)
            .put("duration", 3)
            .put("duration_unit", "d")
            .put("underlying_symbol", symbol)
            .put("req_id", req)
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
                val hasActive = positions.values.any { pos ->
                    pos.symbol == sym && (pos.status == "OPEN" || pos.status == "CLOSING")
                }
                if (hasActive) {
                    orderBlocks[sym]?.let { ob ->
                        val setupKey = "$sym|${ob.direction}|${ob.originEpoch}|${ob.h1SweepEpoch}"
                        var changed = false
                        if (!ob.consumed) {
                            ob.consumed = true
                            changed = true
                        }
                        if (consumedEngineSignals.add(setupKey)) changed = true
                        if (changed) {
                            saveOrderBlockState(sym)
                            savePositions()
                        }
                    }
                }
            }
        }
    }

    // =========================================================================
    // PERSISTENCE (SINGLE WRITER IN SERVICE)
    // =========================================================================
    fun saveOrderBlockState(symbol: String) {
        val ob = orderBlocks[symbol]
        val e = obPrefs.edit()
        if (ob == null) {
            e.remove("ob_state_$symbol")
        } else {
            val json = JSONObject()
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
                .put("m15ObTouched", ob.m15ObTouched)
                .put("m15ObTouchEpoch", ob.m15ObTouchEpoch)
                .put("chochEpoch", ob.chochEpoch)
                .put("chochPrice", ob.chochPrice)
                .put("chochClosePrice", ob.chochClosePrice)
                .put("entryPrice", ob.entryPrice)
                .put("entryEpoch", ob.entryEpoch)
                .put("consumed", ob.consumed)
                .put("invalidated", ob.invalidated)
            e.putString("ob_state_$symbol", json.toString())
        }
        e.putString("ob_status_$symbol", obStatus[symbol] ?: "")
            .putString("choch_direction_$symbol", freshChochDirection[symbol] ?: "")
            .putLong("choch_epoch_$symbol", freshChochEpoch[symbol] ?: 0L)
            .putString("choch_price_$symbol", freshChochPrice[symbol]?.toString() ?: "")
            .commit()
    }

    private fun loadOrderBlockStates() {
        orderBlocks.clear()
        indexes.forEach { symbol ->
            val raw = obPrefs.getString("ob_state_$symbol", null)
            if (!raw.isNullOrBlank()) {
                try {
                    val j = JSONObject(raw)
                    val savedStructure = j.optString("marketStructure")
                    if (savedStructure.isNotBlank()) {
                        orderBlocks[symbol] = OrderBlockState(
                            direction = j.getString("direction"),
                            low = j.getDouble("low"),
                            high = j.getDouble("high"),
                            identifiedEpoch = j.getLong("identifiedEpoch"),
                            originEpoch = j.optLong("originEpoch", j.optLong("identifiedEpoch")),
                            setupMode = j.optString("setupMode", "REVERSAL"),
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
                            m15ObTouched = j.optBoolean("m15ObTouched", false),
                            m15ObTouchEpoch = j.optLong("m15ObTouchEpoch", 0L),
                            chochEpoch = j.optLong("chochEpoch", 0L),
                            chochPrice = j.optDouble("chochPrice", 0.0),
                            chochClosePrice = j.optDouble("chochClosePrice", 0.0),
                            entryPrice = j.optDouble("entryPrice", 0.0),
                            entryEpoch = j.optLong("entryEpoch", 0L),
                            consumed = j.optBoolean("consumed", false),
                            invalidated = j.optBoolean("invalidated", false)
                        )
                    }
                } catch (_: Exception) {
                    obPrefs.edit().remove("ob_state_$symbol").apply()
                }
            }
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
                val item = JSONObject()
.put("page", "Trade")
.put("title", title)
.put("message", body)
.put("time", System.currentTimeMillis() / 1000L)
.put("read", false)
val next = JSONArray().put(item)
for (i in 0 until minOf(arr.length(), 149)) next.put(arr.get(i))
prefs.edit().putString("items", next.toString()).apply()
} catch (: Exception) {}
try {
val openTradeIntent = Intent(this, MainActivity::class.java).apply {
flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
putExtra("open_tab", "Trade")
}
val pi = PendingIntent.getActivity(
this,
(System.currentTimeMillis() % 100000L).toInt(),
openTradeIntent,
PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
)
val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
Notification.Builder(this, TRADE_CHANNEL_ID)
} else {
@Suppress("DEPRECATION") Notification.Builder(this)
}
val alert = builder
.setSmallIcon(R.drawable.volatilities_indicator_logo)
.setContentTitle(title)
.setContentText(body)
.setContentIntent(pi)
.setAutoCancel(true)
.build()
getSystemService(NotificationManager::class.java)?.notify((System.currentTimeMillis() % 90000L).toInt() + 8000, alert)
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
        const val CHANNEL_ID = "deriv_connection_service"
        const val TRADE_CHANNEL_ID = "trade_execution_alerts"
        const val NOTIFICATION_ID = 7401
        const val ACTION_BOOT_RECONNECT = "za.co.volatilitiesindicator.app.ACTION_BOOT_RECONNECT"
    }
}
// END DerivConnectionService.kt — PART 4 OF 4
