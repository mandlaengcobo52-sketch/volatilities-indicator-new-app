package za.co.volatilitiesindicator.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.round

class DerivConnectionService : Service() {

    interface Listener {
        fun onLog(line: String)
        fun onState(balance: Double, currency: String, openTrades: String, status: String)
    }

    inner class LocalBinder : Binder() {
        fun service(): DerivConnectionService = this@DerivConnectionService
    }

    enum class Direction { RISE, FALL }

    data class Candle(
        val epoch: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    data class OrderBlock(
        val direction: Direction,
        val top: Double,
        val bottom: Double,
        val epoch: Long
    )

    data class Setup(
        val symbol: String,
        val direction: Direction,
        val h1Ob: OrderBlock,
        val mitigationHourEpoch: Long,
        var m15Ob: OrderBlock? = null,
        var identified: Boolean = false,
        var lastCheckedM15Epoch: Long = 0L
    )

    data class OpenTrade(
        val contractId: Long,
        val symbol: String,
        val direction: Direction,
        val stake: Double,
        val buyPrice: Double,
        val trigger: Double,
        var peakProfitPct: Double = Double.NEGATIVE_INFINITY,
        var floorPct: Double? = null,
        var profitPct: Double = 0.0,
        var closing: Boolean = false
    )

    data class PendingBuy(
        val symbol: String,
        val direction: Direction,
        val stake: Double,
        val trigger: Double
    )

    companion object {
        const val ACTION_CONNECT = "za.co.volatilitiesindicator.app.CONNECT"
        const val ACTION_DISCONNECT = "za.co.volatilitiesindicator.app.DISCONNECT"
        const val ACTION_BOOT_RECONNECT = "za.co.volatilitiesindicator.app.BOOT_RECONNECT"
        const val EXTRA_TOKEN = "token"

        // Change only this line if you use your own Deriv app id.
        private const val APP_ID = 1089

        // Rise/Fall indexes for this setup.
        private val INDEXES = listOf("1HZ10V", "1HZ25V", "1HZ75V")

        // Three stakes: first trigger 30, second 40, third 50.
        private val TRIGGERS = listOf(30.0, 40.0, 50.0)
        private const val DURATION_HOURS = 3
        private const val CHANNEL_ID = "rise_fall_execution"
        private const val NOTIFICATION_ID = 41
    }

    var listener: Listener? = null

    private val binder = LocalBinder()
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var token: String = ""
    private var running = false
    private var authorized = false
    private var marketSubscribed = false
    private var balance = 0.0
    private var currency = "USD"
    private var status = "Disconnected"
    private var reqId = 0
    private var connectionGeneration = 0

    private val pendingBuys = mutableMapOf<Int, PendingBuy>()
    private val h1Candles = mutableMapOf<String, MutableMap<Long, Candle>>()
    private val m15Candles = mutableMapOf<String, MutableMap<Long, Candle>>()
    private val lastPrice = mutableMapOf<String, Double>()
    private val bullishOb = mutableMapOf<String, OrderBlock>()
    private val bearishOb = mutableMapOf<String, OrderBlock>()
    private val armed = mutableMapOf<String, Boolean>()
    private val setups = mutableMapOf<String, Setup>()
    private val openTrades = mutableMapOf<Long, OpenTrade>()

    private val pingRunnable = object : Runnable {
        override fun run() {
            if (running && authorized) send(JSONObject().put("ping", 1))
            if (running) handler.postDelayed(this, 30_000L)
        }
    }

    private val reconnectRunnable = Runnable {
        if (running) connect()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT, ACTION_BOOT_RECONNECT -> {
                token = intent.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty().ifBlank {
                    getSharedPreferences("rise_fall", android.content.Context.MODE_PRIVATE)
                        .getString("token", "")
                        .orEmpty()
                }
                if (token.isEmpty()) {
                    log("Token is empty")
                    publishState()
                    return START_NOT_STICKY
                }
                running = true
                startInForeground()
                connect()
            }
            ACTION_DISCONNECT -> stopTrading()
        }
        return START_STICKY
    }

    fun stopTrading() {
        connectionGeneration++
        synchronized(lock) {
            running = false
            authorized = false
            marketSubscribed = false
            status = "Disconnected"
        }
        handler.removeCallbacks(pingRunnable)
        handler.removeCallbacks(reconnectRunnable)
        webSocket?.close(1000, "disconnect")
        webSocket = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        publishState()
        stopSelf()
    }

    private fun connect() {
        if (!running || token.isEmpty()) return
        handler.removeCallbacks(reconnectRunnable)
        authorized = false
        marketSubscribed = false
        status = "Connecting"
        publishState()

        val generation = ++connectionGeneration
        val request = Request.Builder()
            .url("wss://ws.derivws.com/websockets/v3?app_id=$APP_ID")
            .build()

        webSocket?.close(1000, "reconnect")
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != connectionGeneration) return
                log("Deriv connected, authorizing")
                send(JSONObject().put("authorize", token))
                handler.removeCallbacks(pingRunnable)
                handler.postDelayed(pingRunnable, 30_000L)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != connectionGeneration) return
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation != connectionGeneration) return
                synchronized(lock) {
                    authorized = false
                    marketSubscribed = false
                    status = "Connection failed"
                }
                log("Connection failed: ${t.message}")
                publishState()
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != connectionGeneration) return
                synchronized(lock) {
                    authorized = false
                    marketSubscribed = false
                    if (running) status = "Reconnecting"
                }
                publishState()
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!running) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, 5_000L)
    }

    private fun send(obj: JSONObject): Int {
        val id = synchronized(lock) { ++reqId }
        obj.put("req_id", id)
        webSocket?.send(obj.toString())
        return id
    }

    private fun handleMessage(text: String) {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            log("Bad Deriv message: ${e.message}")
            return
        }

        synchronized(lock) {
            val error = root.optJSONObject("error")
            if (error != null) {
                val id = root.optJSONObject("echo_req")?.optInt("req_id", 0) ?: 0
                if (id != 0) pendingBuys.remove(id)
                log("Deriv error: ${error.optString("message", "unknown error")}")
                publishState()
                return
            }

            when (root.optString("msg_type")) {
                "authorize" -> handleAuthorize(root)
                "balance" -> handleBalance(root)
                "candles" -> handleCandles(root)
                "ohlc" -> handleOhlc(root)
                "tick" -> handleTick(root)
                "buy" -> handleBuy(root)
                "sell" -> handleSell(root)
                "proposal_open_contract" -> handleOpenContract(root)
                "portfolio" -> handlePortfolio(root)
            }
        }
    }

    private fun handleAuthorize(root: JSONObject) {
        val auth = root.optJSONObject("authorize") ?: return
        authorized = true
        balance = jsonDouble(auth, "balance")
        currency = auth.optString("currency", "USD").ifBlank { "USD" }
        status = "Connected"
        log("Authorized: $currency ${fmt(balance)}")
        subscribeAccountAndMarket()
        publishState()
    }

    private fun handleBalance(root: JSONObject) {
        val obj = root.optJSONObject("balance") ?: return
        balance = jsonDouble(obj, "balance")
        currency = obj.optString("currency", currency).ifBlank { currency }
        publishState()
    }

    private fun subscribeAccountAndMarket() {
        if (marketSubscribed) return
        marketSubscribed = true

        send(JSONObject().put("balance", 1).put("subscribe", 1))
        send(JSONObject().put("portfolio", 1))

        for (symbol in INDEXES) {
            send(JSONObject().put("ticks", symbol).put("subscribe", 1))
            subscribeCandles(symbol, 3600)
            subscribeCandles(symbol, 900)
        }
    }

    private fun subscribeCandles(symbol: String, granularity: Int) {
        send(
            JSONObject()
                .put("ticks_history", symbol)
                .put("adjust_start_time", 1)
                .put("count", 200)
                .put("end", "latest")
                .put("style", "candles")
                .put("granularity", granularity)
                .put("subscribe", 1)
        )
    }

    private fun handleCandles(root: JSONObject) {
        val echo = root.optJSONObject("echo_req") ?: return
        val symbol = echo.optString("ticks_history")
        val granularity = echo.optInt("granularity")
        val array = root.optJSONArray("candles") ?: return
        val map = candleMap(symbol, granularity)

        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val candle = parseCandle(item, "epoch") ?: continue
            map[candle.epoch] = candle
        }
        trimCandles(map)

        if (granularity == 3600) updateH1OrderBlocks(symbol)
        checkSetupProgress(symbol, System.currentTimeMillis() / 1000L)
    }

    private fun handleOhlc(root: JSONObject) {
        val obj = root.optJSONObject("ohlc") ?: return
        val symbol = obj.optString("symbol")
        val granularity = obj.optInt("granularity")
        val candle = parseCandle(obj, "open_time") ?: return
        val map = candleMap(symbol, granularity)
        map[candle.epoch] = candle
        trimCandles(map)

        if (granularity == 3600) updateH1OrderBlocks(symbol)
        if (granularity == 900) checkSetupProgress(symbol, System.currentTimeMillis() / 1000L)
    }

    private fun handleTick(root: JSONObject) {
        val tick = root.optJSONObject("tick") ?: return
        val symbol = tick.optString("symbol")
        val price = jsonDouble(tick, "quote")
        val epoch = tick.optLong("epoch", System.currentTimeMillis() / 1000L)
        if (symbol.isBlank() || price <= 0.0) return

        lastPrice[symbol] = price
        checkMitigation(symbol, price, epoch)
        checkSetupProgress(symbol, epoch)
    }

    private fun candleMap(symbol: String, granularity: Int): MutableMap<Long, Candle> {
        return if (granularity == 3600) {
            h1Candles.getOrPut(symbol) { mutableMapOf() }
        } else {
            m15Candles.getOrPut(symbol) { mutableMapOf() }
        }
    }

    private fun trimCandles(map: MutableMap<Long, Candle>) {
        if (map.size <= 300) return
        val remove = map.keys.sorted().take(map.size - 300)
        remove.forEach { map.remove(it) }
    }

    private fun closedCandles(map: Map<Long, Candle>?): List<Candle> {
        val sorted = map?.values?.sortedBy { it.epoch }.orEmpty()
        return if (sorted.size > 1) sorted.dropLast(1) else emptyList()
    }

    private fun updateH1OrderBlocks(symbol: String) {
        val closed = closedCandles(h1Candles[symbol])
        if (closed.size < 7) return

        var latestBullish: OrderBlock? = null
        var latestBearish: OrderBlock? = null

        for (i in 5 until closed.lastIndex) {
            val obCandle = closed[i]
            val displacement = closed[i + 1]
            val prior = closed.subList(i - 5, i)
            val priorHigh = prior.maxOf { it.high }
            val priorLow = prior.minOf { it.low }
            val obBody = abs(obCandle.close - obCandle.open)
            val displacementBody = abs(displacement.close - displacement.open)

            val bullish = obCandle.close < obCandle.open &&
                displacement.close > displacement.open &&
                displacement.close > priorHigh &&
                displacementBody >= obBody

            val bearish = obCandle.close > obCandle.open &&
                displacement.close < displacement.open &&
                displacement.close < priorLow &&
                displacementBody >= obBody

            if (bullish) {
                latestBullish = OrderBlock(Direction.RISE, obCandle.high, obCandle.low, obCandle.epoch)
            }
            if (bearish) {
                latestBearish = OrderBlock(Direction.FALL, obCandle.high, obCandle.low, obCandle.epoch)
            }
        }

        if (latestBullish != null && bullishOb[symbol] != latestBullish) {
            bullishOb[symbol] = latestBullish
            log("$symbol 1H bullish OB ${fmt(latestBullish.bottom)} - ${fmt(latestBullish.top)}")
        }
        if (latestBearish != null && bearishOb[symbol] != latestBearish) {
            bearishOb[symbol] = latestBearish
            log("$symbol 1H bearish OB ${fmt(latestBearish.bottom)} - ${fmt(latestBearish.top)}")
        }
    }

    private fun checkMitigation(symbol: String, price: Double, epoch: Long) {
        bullishOb[symbol]?.let { ob ->
            val key = armedKey(symbol, ob)
            val isArmed = armed[key]
            if (isArmed == null) {
                armed[key] = price > ob.top
            } else if (!isArmed && price > ob.top) {
                armed[key] = true
            } else if (isArmed && price <= ob.top) {
                armed[key] = false
                onMitigation(symbol, ob, epoch)
            }
        }

        bearishOb[symbol]?.let { ob ->
            val key = armedKey(symbol, ob)
            val isArmed = armed[key]
            if (isArmed == null) {
                armed[key] = price < ob.bottom
            } else if (!isArmed && price < ob.bottom) {
                armed[key] = true
            } else if (isArmed && price >= ob.bottom) {
                armed[key] = false
                onMitigation(symbol, ob, epoch)
            }
        }
    }

    private fun armedKey(symbol: String, ob: OrderBlock): String {
        return "$symbol|${ob.direction}|${ob.epoch}"
    }

    private fun onMitigation(symbol: String, ob: OrderBlock, epoch: Long) {
        val side = if (ob.direction == Direction.RISE) "bullish" else "bearish"
        log("$symbol price reached 1H $side OB")

        // Rule: other side OB mitigated closes all opened trades on same index.
        closeOppositeTrades(symbol, ob.direction)

        val mitigationHourEpoch = (epoch / 3600L) * 3600L
        setups[symbol] = Setup(symbol, ob.direction, ob, mitigationHourEpoch)
        log("$symbol setup waiting for 1H expiry, then 15min OB")
        publishState()
    }

    private fun closeOppositeTrades(symbol: String, mitigatedDirection: Direction) {
        val toClose = openTrades.values.filter {
            it.symbol == symbol && it.direction != mitigatedDirection && !it.closing
        }
        for (trade in toClose) {
            sellTrade(trade, "other side OB mitigated")
        }
    }

    private fun checkSetupProgress(symbol: String, epoch: Long) {
        val setup = setups[symbol] ?: return

        if (!setup.identified) {
            if (epoch < setup.mitigationHourEpoch + 3600L) return
            val m15Ob = identifyM15OrderBlock(setup) ?: return
            setup.m15Ob = m15Ob
            setup.identified = true
            log("$symbol 15min OB identified ${fmt(m15Ob.bottom)} - ${fmt(m15Ob.top)}, waiting 15min CHoCH")
            publishState()
        }

        if (isM15ChochComplete(setup)) {
            setups.remove(symbol)
            execute(setup)
        }
    }

    private fun identifyM15OrderBlock(setup: Setup): OrderBlock? {
        val closed = closedCandles(m15Candles[setup.symbol])
        if (closed.isEmpty()) return null

        val hourCandles = closed.filter {
            it.epoch >= setup.mitigationHourEpoch && it.epoch < setup.mitigationHourEpoch + 3600L
        }
        val source = if (hourCandles.isNotEmpty()) hourCandles else closed.takeLast(4)

        val candle = if (setup.direction == Direction.RISE) {
            source.lastOrNull { it.close < it.open } ?: source.minByOrNull { it.low }
        } else {
            source.lastOrNull { it.close > it.open } ?: source.maxByOrNull { it.high }
        } ?: return null

        return OrderBlock(setup.direction, candle.high, candle.low, candle.epoch)
    }

    private fun isM15ChochComplete(setup: Setup): Boolean {
        val m15Ob = setup.m15Ob ?: return false
        val closed = closedCandles(m15Candles[setup.symbol])
        if (closed.size < 6) return false

        for (index in closed.indices) {
            val candle = closed[index]
            if (candle.epoch < setup.mitigationHourEpoch + 3600L) continue
            if (candle.epoch <= setup.lastCheckedM15Epoch) continue
            setup.lastCheckedM15Epoch = candle.epoch
            if (index < 5) continue

            val prior = closed.subList(index - 5, index)
            val complete = if (setup.direction == Direction.RISE) {
                candle.close > prior.maxOf { it.high } && candle.close > m15Ob.top
            } else {
                candle.close < prior.minOf { it.low } && candle.close < m15Ob.bottom
            }

            if (complete) {
                log("${setup.symbol} 15min CHoCH complete")
                return true
            }
        }
        return false
    }

    private fun execute(setup: Setup) {
        if (!authorized || balance <= 0.0) {
            log("${setup.symbol} execution skipped, not authorized or balance is zero")
            return
        }

        val stake = max(0.35, round(balance * 0.01 * 100.0) / 100.0)
        val contractType = if (setup.direction == Direction.RISE) "CALL" else "PUT"
        log("${setup.symbol} execute ${setup.direction} 3 x $currency ${fmt(stake)}")

        for (trigger in TRIGGERS) {
            val parameters = JSONObject()
                .put("amount", stake)
                .put("basis", "stake")
                .put("contract_type", contractType)
                .put("currency", currency)
                .put("duration", DURATION_HOURS)
                .put("duration_unit", "h")
                .put("symbol", setup.symbol)

            val request = JSONObject()
                .put("buy", 1)
                .put("price", stake)
                .put("parameters", parameters)

            val id = send(request)
            pendingBuys[id] = PendingBuy(setup.symbol, setup.direction, stake, trigger)
        }
        publishState()
    }

    private fun handleBuy(root: JSONObject) {
        val buy = root.optJSONObject("buy") ?: return
        val req = root.optJSONObject("echo_req")?.optInt("req_id", 0) ?: 0
        val pending = pendingBuys.remove(req)
        val contractId = buy.optLong("contract_id", 0L)
        val buyPrice = jsonDouble(buy, "buy_price")
        if (pending == null || contractId == 0L || buyPrice <= 0.0) {
            log("Buy response received without pending stake")
            return
        }

        val trade = OpenTrade(
            contractId = contractId,
            symbol = pending.symbol,
            direction = pending.direction,
            stake = pending.stake,
            buyPrice = buyPrice,
            trigger = pending.trigger
        )
        openTrades[contractId] = trade
        log("${trade.symbol} ${trade.direction} opened, trigger +${trade.trigger.toInt()}%, stake ${fmt(trade.stake)}")
        subscribeOpenContract(contractId)
        publishState()
    }

    private fun subscribeOpenContract(contractId: Long) {
        send(
            JSONObject()
                .put("proposal_open_contract", 1)
                .put("contract_id", contractId)
                .put("subscribe", 1)
        )
    }

    private fun handleOpenContract(root: JSONObject) {
        val poc = root.optJSONObject("proposal_open_contract") ?: return
        val contractId = poc.optLong("contract_id", 0L)
        val trade = openTrades[contractId] ?: return

        val bidPrice = jsonDouble(poc, "bid_price")
        val profit = jsonDouble(poc, "profit")
        trade.profitPct = when {
            bidPrice > 0.0 && trade.buyPrice > 0.0 -> (bidPrice - trade.buyPrice) / trade.buyPrice * 100.0
            trade.buyPrice > 0.0 -> profit / trade.buyPrice * 100.0
            else -> 0.0
        }

        if (trade.profitPct > trade.peakProfitPct) {
            trade.peakProfitPct = trade.profitPct
        }

        if (trade.peakProfitPct >= trade.trigger) {
            val newFloor = floor(trade.peakProfitPct / 10.0) * 10.0 - 10.0
            if (trade.floorPct == null || newFloor > (trade.floorPct ?: Double.NEGATIVE_INFINITY)) {
                trade.floorPct = newFloor
                log("${trade.symbol} ${trade.direction} trigger +${trade.trigger.toInt()}% floor +${newFloor.toInt()}%")
            }
        }

        val sold = poc.optInt("is_sold", 0) == 1 ||
            poc.optString("status") in listOf("sold", "won", "lost")

        if (sold) {
            openTrades.remove(contractId)
            log("${trade.symbol} ${trade.direction} closed, profit ${fmt(profit)}")
            publishState()
            return
        }

        val floorPct = trade.floorPct
        if (!trade.closing && floorPct != null && trade.profitPct <= floorPct) {
            sellTrade(trade, "floor +${floorPct.toInt()}% reached")
        }
        publishState()
    }

    private fun sellTrade(trade: OpenTrade, reason: String) {
        if (trade.closing) return
        trade.closing = true
        log("${trade.symbol} ${trade.direction} closing: $reason")
        send(
            JSONObject()
                .put("sell", trade.contractId)
                .put("price", 0)
        )
        publishState()
    }

    private fun handleSell(root: JSONObject) {
        val sell = root.optJSONObject("sell") ?: return
        val contractId = sell.optLong("contract_id", 0L)
        val soldFor = jsonDouble(sell, "sold_for")
        log("Contract $contractId sold for ${fmt(soldFor)}")
        publishState()
    }

    private fun handlePortfolio(root: JSONObject) {
        val contracts = root.optJSONObject("portfolio")?.optJSONArray("contracts") ?: return
        for (i in 0 until contracts.length()) {
            val item = contracts.optJSONObject(i) ?: continue
            val contractType = item.optString("contract_type")
            if (contractType != "CALL" && contractType != "PUT") continue

            val symbol = item.optString("symbol").ifBlank { item.optString("underlying") }
            if (symbol !in INDEXES) continue

            val contractId = item.optLong("contract_id", 0L)
            if (contractId == 0L || openTrades.containsKey(contractId)) continue

            val direction = if (contractType == "CALL") Direction.RISE else Direction.FALL
            val sameSideCount = openTrades.values.count { it.symbol == symbol && it.direction == direction }
            val trigger = TRIGGERS[sameSideCount % TRIGGERS.size]
            val buyPrice = jsonDouble(item, "buy_price")
            if (buyPrice <= 0.0) continue

            openTrades[contractId] = OpenTrade(
                contractId = contractId,
                symbol = symbol,
                direction = direction,
                stake = buyPrice,
                buyPrice = buyPrice,
                trigger = trigger
            )
            subscribeOpenContract(contractId)
        }
        publishState()
    }

    private fun parseCandle(obj: JSONObject, epochKey: String): Candle? {
        val epoch = obj.optLong(epochKey, 0L)
        if (epoch == 0L) return null
        return Candle(
            epoch = epoch,
            open = jsonDouble(obj, "open"),
            high = jsonDouble(obj, "high"),
            low = jsonDouble(obj, "low"),
            close = jsonDouble(obj, "close")
        )
    }

    private fun jsonDouble(obj: JSONObject, key: String): Double {
        return obj.optString(key).toDoubleOrNull() ?: obj.optDouble(key, 0.0)
    }

    private fun fmt(value: Double): String = String.format("%.2f", value)

    private fun log(message: String) {
        Log.d("RiseFall", message)
        listener?.onLog(message)
    }

    private fun publishState() {
        listener?.onState(balance, currency, openTradesText(), status)
    }

    private fun openTradesText(): String {
        if (openTrades.isEmpty()) return "No open trades"
        return openTrades.values
            .sortedWith(compareBy<OpenTrade> { it.symbol }.thenBy { it.trigger })
            .joinToString("\n") { trade ->
                val floorText = trade.floorPct?.let { "+${it.toInt()}%" } ?: "not triggered"
                val peakText = if (trade.peakProfitPct == Double.NEGATIVE_INFINITY) {
                    "0%"
                } else {
                    "${fmt(trade.peakProfitPct)}%"
                }
                "${trade.symbol} ${trade.direction} trigger +${trade.trigger.toInt()}% " +
                    "profit ${fmt(trade.profitPct)}% peak $peakText floor $floorText"
            }
    }

    private fun startInForeground() {
        createNotificationChannel()
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Rise/Fall execution")
            .setContentText("Monitoring 1H OB and 15min CHoCH")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Rise/Fall execution",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }
}
