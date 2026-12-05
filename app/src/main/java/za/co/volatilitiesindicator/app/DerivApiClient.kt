package za.co.volatilitiesindicator.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DerivApiClient(
    private val callback: Callback
) {

        data class Candle(
        val epoch: Long,
        val open: Double,
        val high: Double,
        val low: Double,
        val close: Double
    )

    interface Callback {

        fun onConnecting(message: String)

        fun onConnected(
            accountId: String,
            accountType: String
        )

        fun onBalance(
            balance: Double,
            currency: String
        )

        fun onTick(
            symbol: String,
            quote: Double,
            epoch: Long
        )

        fun onCandles(
            symbol: String,
            candles: List<Candle>
        ) {
            // Optional callback for H1 historical candle data.
        }

        fun onM15Candles(
            symbol: String,
            candles: List<Candle>
        ) {
            // Optional callback for completed/in-progress M15 candle history.
        }

        fun onMarketDataError(symbol: String, message: String) {
            // Optional callback for public market-data errors.
        }

        fun onError(message: String)
        
                fun onTradeData(json: JSONObject) {
            // Optional callback for open trades and trade history.
                }

        fun onDisconnected()
    }

    companion object {

        /*
         * CURRENT DERIV API
         *
         * REST base:
         * https://api.derivws.com
         *
         * Authenticated WebSocket URL is obtained
         * through the OTP endpoint.
         */
        private const val API_BASE_URL =
            "https://api.derivws.com"

        private const val ACCOUNTS_URL =
            "$API_BASE_URL/trading/v1/options/accounts"

        private const val OTP_URL =
            "$API_BASE_URL/trading/v1/options/accounts"

        /*
         * Current OAuth token endpoint.
         */
        const val OAUTH_TOKEN_URL =
            "https://auth.deriv.com/oauth2/token"

        /*
         * Current OAuth authorization endpoint.
         *
         * IMPORTANT:
         * It is /oauth2/auth
         * NOT /oauth2/authorize
         */
        const val OAUTH_AUTH_URL =
            "https://auth.deriv.com/oauth2/auth"

        /*
         * This redirect URI must remain exactly the
         * URI registered against the OAuth application.
         */
        const val OAUTH_REDIRECT_URI =
            "https://volatilitiesindicator.org.za/accounts/account-callback.php"

        /*
         * The application requests trading access.
         */
        const val OAUTH_SCOPE =
            "trade"

        /*
         * Existing OAuth client IDs from the project.
         *
         * These are preserved from the ZIP.
         */
        private const val DEMO_CLIENT_ID =
            "34fz6VSRiNSQnELXjApVH"

        private const val REAL_CLIENT_ID =
    "34fz9hcgpdwSzNCVeUgMR"

        /*
         * Return the client ID selected by the
         * application execution mode.
         */
        fun clientId(
            mode: String
        ): String {

            return if (
                mode.equals(
                    "REAL",
                    ignoreCase = true
                )
            ) {

                REAL_CLIENT_ID

            } else {

                DEMO_CLIENT_ID
            }
        }

        /*
         * Current REST API base.
         */
        const val API_BASE =
            API_BASE_URL
    }

    /*
     * HTTP client.
     *
     * Used for:
     *
     * 1. Getting the user's Options accounts.
     * 2. Getting the authenticated WebSocket OTP.
     */
        private val client = OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(0, java.util.concurrent.TimeUnit.SECONDS) // Required for persistent WebSockets
        .writeTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS) // Keeps mobile carrier NAT alive
        .retryOnConnectionFailure(true)
        .build()
        

    /*
     * WebSocket client.
     *
     * The actual authenticated WebSocket URL is supplied
     * by Deriv's OTP endpoint.
     */
    private val webSocketClient =
        OkHttpClient.Builder()
            .pingInterval(
                20,
                TimeUnit.SECONDS
            )
            .connectTimeout(
                30,
                TimeUnit.SECONDS
            )
            .readTimeout(
                0,
                TimeUnit.MILLISECONDS
            )
            .writeTimeout(
                30,
                TimeUnit.SECONDS
            )
            .retryOnConnectionFailure(true)
            .build()

    /*
     * Scheduler for:
     *
     * - application heartbeat
     * - automatic recovery
     */
    private val scheduler:
        ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor()

    private var heartbeatFuture:
        ScheduledFuture<*>? = null

    private var reconnectFuture:
        ScheduledFuture<*>? = null

    private var webSocket:
        WebSocket? = null

    @Volatile
    private var lastAuthenticatedMessageAt: Long = 0L
        @Volatile
    private var lastMarketDataMessageAt: Long = 0L

    private var marketDataWatchdogFuture: ScheduledFuture<*>? = null

    @Volatile
    private var connectingStartedAt: Long = 0L
    
    private var marketDataSocket: WebSocket? = null
    private var marketDataEndpointIndex = 0
    private var marketDataAttempt = 0
    private var marketDataTimeout: java.util.concurrent.ScheduledFuture<*>? = null
    private var marketDataReconnectFuture: ScheduledFuture<*>? = null
    private val marketDataEndpoints = listOf(
        "wss://ws.binaryws.com/websockets/v3?app_id=1089",
        "wss://ws.binaryws.com/websockets/v3",
        "wss://api.derivws.com/trading/v1/options/ws/public"
    )

private var marketDataRequestId = 1000
private val candleRequestSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
private val m15CandleRequestSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
private val candleSubscriptionSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
private val m15CandleSubscriptionSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
private val cachedH1Candles = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Long, Candle>>()
private val cachedM15Candles = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Long, Candle>>()


private val candleIndexes = listOf(
    "R_10",
    "R_25",
    "R_50",
    "R_75",
    "R_100"
)

    private var accessToken:
        String? = null

    private var accountType:
        String =
        "DEMO"

    private var accountId:
        String? = null

    private var connected =
        false

    private var connecting =
        false

    /*
     * TRUE only when the user deliberately
     * disconnected.
     */
    private var manuallyDisconnected =
        false

    // Stops authenticated-account reconnects without stopping public index data.
    private var accountManuallyDisconnected = false

    private var reconnectScheduled =
        false
    private var reconnectAttempt = 0

    /*
     * Connect after OAuth succeeds.
     */
    fun connectWithAccessToken(
        token: String,
        accountType: String
    ) {

        val cleanToken =
            token.trim()

        if (
            cleanToken.isEmpty()
        ) {

            callback.onError(
                "Deriv access token is empty."
            )

            return
        }

        accessToken =
            cleanToken

        this.accountType =
            if (
                accountType.equals(
                    "REAL",
                    ignoreCase = true
                )
            ) {

                "REAL"

            } else {

                "DEMO"
            }

        manuallyDisconnected =
            false
        accountManuallyDisconnected = false

        // Cancel only authenticated-account reconnect work.
        // The public market-data socket must remain alive while accounts switch.
        cancelReconnect()

        stopHeartbeat()

        closeSocketOnly()

        callback.onConnecting(
            "Connecting to Deriv account..."
        )

        /*
         * First obtain the account belonging to
         * the requested mode.
         */
        loadAccountsAndConnect()
    }

    /*
     * Compatibility method retained because existing
     * MainActivity may call connect(token).
     */
    fun connect(
        token: String
    ) {

        connectWithAccessToken(
            token,
            "DEMO"
        )
    }

    /*
     * Get all Options accounts associated with
     * the OAuth token.
     *
     * Current Deriv endpoint:
     *
     * GET
     * /trading/v1/options/accounts
     */
    private fun loadAccountsAndConnect() {

        val token =
            accessToken

        if (
            token.isNullOrBlank()
        ) {

            callback.onError(
                "No Deriv access token available."
            )

            return
        }

        if (
            manuallyDisconnected || accountManuallyDisconnected
        ) {

            return
        }

        callback.onConnecting(
            "Loading Deriv ${accountType.lowercase()} account..."
        )

        val request =
            Request.Builder()
                .url(
                    ACCOUNTS_URL
                )
                .addHeader(
                    "Authorization",
                    "Bearer $token"
                )
                .get()
                .build()

        httpClient
            .newCall(
                request
            )
            .enqueue(
                object :
                    okhttp3.Callback {

                    override fun onFailure(
                        call: okhttp3.Call,
                        e: java.io.IOException
                    ) {
                                                if (
                            manuallyDisconnected || accountManuallyDisconnected
                        ) {

                            return
                        }

                        callback.onError(
                            "Unable to load Deriv accounts: ${
                                e.message
                                    ?: "network error"
                            }"
                        )

                        scheduleReconnect()
                    }

                    override fun onResponse(
                        call: okhttp3.Call,
                        response: Response
                    ) {
                        response.use { res ->
                            if (manuallyDisconnected || accountManuallyDisconnected) return

                            val body = res.body?.string().orEmpty()
                                                        if (!res.isSuccessful) {
                                val message = formatApiError(res.code, body)
                                callback.onError("Deriv account request failed: $message")
                                scheduleReconnect()
                                return
                                                        }                         

                            try {
                                handleAccountsResponse(JSONObject(body))
                            } catch (e: Exception) {
                                callback.onError(
                                    "Invalid Deriv accounts response: ${e.message ?: "invalid response"}"
                                )
                                scheduleReconnect()
                            }
                        }
                    }
                }
            )
    }

    /*
     * Process the current Deriv account response.
     */
    private fun handleAccountsResponse(
        json: JSONObject
    ) {

        /*
         * Deriv returns the account collection in data.
         *
         * Depending on the API response/version, data can be
         * an array or a single object. Handle both safely.
         */

        val accounts = mutableListOf<JSONObject>()

        val dataArray =
            json.optJSONArray("data")

        if (dataArray != null) {

            for (
                index in 0 until dataArray.length()
            ) {

                dataArray.optJSONObject(index)
                    ?.let { accounts.add(it) }
            }

        } else {

            json.optJSONObject("data")
                ?.let { accounts.add(it) }
        }

        if (accounts.isEmpty()) {

            callback.onError(
                "No Deriv trading accounts were returned."
            )

            return
        }

        var selectedAccount: JSONObject? = null

        for (
            item in accounts
        ) {

            val type =
                item.optString(
                    "account_type",
                    ""
                ).trim()

            if (
                type.equals(
                    accountType,
                    ignoreCase = true
                )
            ) {

                selectedAccount =
                    item

                break
            }
        }

        if (selectedAccount == null) {

            val available =
                accounts.joinToString(", ") {
                    it.optString(
                        "account_type",
                        "unknown"
                    )
                }

            callback.onError(
                "No ${accountType.lowercase()} Deriv account was found. Available account types: $available"
            )

            return
        }

        val selectedId =
            selectedAccount
                ?.optString(
                    "account_id",
                    ""
                )
                ?.trim()
                .orEmpty()

        if (selectedId.isEmpty()) {

            callback.onError(
                "Deriv returned a ${accountType.lowercase()} account without an account ID."
            )

            return
        }

        accountId =
            selectedId

        callback.onConnecting(
            "Opening authenticated Deriv ${accountType.lowercase()} connection..."
        )

        requestWebSocketOtp(
            selectedId
        )
    }

    private fun requestWebSocketOtp(
        selectedAccountId: String
    ) {

        val token =
            accessToken

        if (
            token.isNullOrBlank()
        ) {

            callback.onError(
                "No Deriv access token available for WebSocket authentication."
            )

            return
        }

        val url =
            "$OTP_URL/$selectedAccountId/otp"
        val request =
            Request.Builder()
                .url(
                    url
                )
                .addHeader(
                    "Authorization",
                    "Bearer $token"
                    )
                .post(
                    okhttp3.FormBody.Builder()
                        .build()
                )
                .build()

        httpClient
            .newCall(
                request
            )
            .enqueue(
                object :
                    okhttp3.Callback {

                    override fun onFailure(
                        call: okhttp3.Call,
                        e: java.io.IOException
                    ) {

                        if (
                            manuallyDisconnected || accountManuallyDisconnected
                        ) {

                            return
                        }

                        callback.onError(
                            "Unable to obtain Deriv WebSocket OTP: ${
                                e.message
                                    ?: "network error"
                            }"
                        )

                        scheduleReconnect()
                    }

                    override fun onResponse(
                        call: okhttp3.Call,
                        response: Response
                    ) {
                        if (manuallyDisconnected || accountManuallyDisconnected) {
                            response.close()
                            return
                        }

                        val body =
                            response.body
                                ?.string()
                                .orEmpty()

                        if (
                            !response.isSuccessful
                        ) {

                            val message =
                                formatApiError(
                                    response.code,
                                    body
                                )

                            callback.onError(
                                "Deriv WebSocket authentication failed: $message"
                            )

                            /*
                             * Authentication/account errors should not
                             * hammer the API with automatic retries.
                             */
                                                        scheduleReconnect()

                            return
                        }

                        try {
                            val json =
                                JSONObject(
                                    body
                                )

                            val websocketUrl =
                                extractWebSocketUrl(
                                    json
                                )
                                     if (
                                websocketUrl.isNullOrBlank()
                            ) {

                                callback.onError(
                                    "Deriv did not return a WebSocket URL."
                                )

                                scheduleReconnect()

                                return
                            }

                            openAuthenticatedWebSocket(
                                websocketUrl
                            )

                        } catch (
                            e: Exception
                        ) {

                            callback.onError(
                                "Invalid Deriv OTP response: ${
                                    e.message
                                        ?: "invalid response"
                                }"
                            )

                            scheduleReconnect()
                        }
                    }
                }
            )
    }

    /*
     * Extract the WebSocket URL.
     *
     * Deriv may return the URL in the data object.
     * We check the common response structures rather
     * than assuming only one JSON layout.
     */
    private fun extractWebSocketUrl(
        json: JSONObject
    ): String? {

        val direct =
            json.optString(
                "websocket_url",
                ""
            ).trim()

        if (
            direct.isNotEmpty()
        ) {

            return direct
        }

        val data =
            json.optJSONObject(
                "data"
            )

        if (
            data != null
        ) {

            val url =
                data.optString(
                    "url",
                    ""
                ).trim()

            if (
                url.isNotEmpty()
            ) {

                return url
            }

            val websocketUrl =
                data.optString(
                    "websocket_url",
                    ""
                   ).trim()

            if (
                websocketUrl.isNotEmpty()
               ) {
                return websocketUrl
            }

            val websocket =
                data.optString(
                    "websocket",
                    ""
                ).trim()
                if (
                websocket.isNotEmpty()
            ) {

                return websocket
            }
        }

        /*
         * Keep a fallback for an unusual response where
         * data itself is represented as a string URL.
         */
        val dataString =
            json.optString(
                "data",
                ""
            ).trim()

        if (
            dataString.startsWith("ws://") ||
            dataString.startsWith("wss://")
        ) {

            return dataString
        }

        return null
    }

    /*
     * Open the authenticated WebSocket returned by
     * Deriv's OTP endpoint.
     */
    private fun openAuthenticatedWebSocket(
        websocketUrl: String
    ) {

        if (
            manuallyDisconnected || accountManuallyDisconnected
        ) {

            return
        }

        connecting =
            true
                connectingStartedAt = System.currentTimeMillis()
        connected =
            false

        callback.onConnecting(
            "Connecting to authenticated Deriv WebSocket..."
        )

        val request =
            Request.Builder()
                .url(
                    websocketUrl
                )
                .build()

        webSocket =
            webSocketClient
                .newWebSocket(
                    request,
                    object :
                        WebSocketListener() {

                        override fun onOpen(
                            socket: WebSocket,
                            response: Response
                        ) {

                            if (
                                manuallyDisconnected || accountManuallyDisconnected
                            ) {

                                socket.close(
                                    1000,
                                    "Manual disconnect"
                                )

                                return
                            }

                            connecting =
                                false

                            connected =
                                true
                            lastAuthenticatedMessageAt = System.currentTimeMillis()

                            reconnectScheduled =
                                false
                            reconnectAttempt = 0
                                        lastMarketDataMessageAt = System.currentTimeMillis()
            

                            callback.onConnected(
                                accountId
                                    ?: "",
                                accountType
                            )
                            subscribeToLiveTicks()

                            startHeartbeat()

                            requestBalance(
                                socket
                            )

                            // Keep public index subscriptions active independently
                            // from the authenticated trading-account connection.
                            requestHistoricalCandles()

                            /*
                             * Immediately request the current
                             * account balance after connection.
                             */
                        }
                        override fun onMessage(
                            socket: WebSocket,
                            text: String
                        ) {

                            /*
                             * Ignore messages from an obsolete
                             * WebSocket.
                             */
                            if (
                                webSocket !== socket
                            ) {

                                return
                            }

                            lastAuthenticatedMessageAt = System.currentTimeMillis()
                            handleWebSocketMessage(
                                text
                            )
                        }

                        override fun onClosing(
                            socket: WebSocket,
                            code: Int,
                            reason: String
                        ) {

                            if (
                                webSocket !== socket
                            ) {

                                return
                            }

                            connected =
                                false

                            connecting =
                                false

                            stopHeartbeat()
                        }

                        override fun onClosed(
                            socket: WebSocket,
                            code: Int,
                            reason: String
                        ) {

                            /*
                             * IMPORTANT:
                             *
                             * An old socket can finish closing after
                             * a replacement socket has already been
                             * created.
                             *
                             * Never let that old callback disconnect
                             * the new socket.
                             */
                            if (
                                webSocket !== socket
                            ) {

                                return
                            }

                            connected =
                                false

                            connecting =
                                false

                            stopHeartbeat()

                            webSocket =
                                null

                            callback.onDisconnected()

                            if (
                                !manuallyDisconnected && !accountManuallyDisconnected
                            ) {

                                scheduleReconnect()
                            }
                        }

                        override fun onFailure(
                            socket: WebSocket,
                            t: Throwable,
                            response: Response?
                        ) {

                            /*
                             * Ignore failures from an obsolete socket.
                             */
                            if (
                                webSocket !== socket
                            ) {

                                return
                            }

                            connected =
                                false

                            connecting =
                                false

                            stopHeartbeat()

                            webSocket =
                                null

                            val message =
                                t.message
                                    ?.takeIf {
                                        it.isNotBlank()
                                    }
                                    ?: "WebSocket connection failed"

                            callback.onError(
                                "Deriv WebSocket error: $message"
                            )

                            callback.onDisconnected()

                            if (
                                !manuallyDisconnected && !accountManuallyDisconnected
                            ) {

                                scheduleReconnect()
                            }
                        }
                    }
                )

        /*
         * Keep the newly created socket as the active socket.
         */
        webSocket =
            webSocket
    }

    /*
     * Process messages received from Deriv.
     */
     // =============================================================
// LIVE INDEX PRICE SUBSCRIPTIONS
// =============================================================

private val liveIndexes = listOf(
    "R_10",
    "R_25",
    "R_50",
    "R_75",
    "R_100"
)

fun subscribeToLiveTicks() {

    if (!connected) {
        callback.onError(
            "Cannot subscribe to prices: Deriv is not connected."
        )
        return
    }
    for (symbol in liveIndexes) {

        val request = JSONObject().apply {
            put("ticks", symbol)
            put("subscribe", 1)
        }

        send(request)
    }
}
// =============================================================
// HISTORICAL CANDLE CONNECTION
// =============================================================

fun requestHistoricalCandles() {
    if (marketDataSocket != null) return
    connectMarketDataEndpoint()
}

private fun connectMarketDataEndpoint() {
    if (marketDataSocket != null) return

    val endpoint = marketDataEndpoints[marketDataEndpointIndex]
    android.util.Log.i("DerivCandles", "Connecting market data endpoint ${marketDataEndpointIndex + 1}/${marketDataEndpoints.size}: $endpoint")
    val request = Request.Builder().url(endpoint).build()

    val socket = webSocketClient.newWebSocket(request, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (marketDataSocket != null && marketDataSocket !== webSocket) {
                webSocket.close(1000, "Superseded market-data socket")
                return
            }
            marketDataSocket = webSocket
            marketDataAttempt = 0
            lastMarketDataMessageAt = System.currentTimeMillis()
            startMarketDataWatchdog()

            marketDataTimeout?.cancel(false)
            marketDataTimeout = scheduler.schedule({
                if (marketDataSocket === webSocket) {
                    android.util.Log.e("DerivCandles", "Market-data endpoint opened but did not complete candle loading within 40 seconds: $endpoint")
                    try { webSocket.close(1011, "Market-data response timeout") } catch (_: Exception) {}
                }
            }, 40, java.util.concurrent.TimeUnit.SECONDS)

            val forgetAll = JSONObject().apply {
                put("forget_all", JSONArray(listOf("candles", "ticks")))
            }
            webSocket.send(forgetAll.toString())

            for (symbol in candleIndexes) {
                val requestId = marketDataRequestId++
                candleRequestSymbols[requestId] = symbol
                val message = JSONObject().apply {
                    put("ticks_history", symbol)
                    put("count", 500)
                    put("end", "latest")
                    put("style", "candles")
                    put("granularity", 3600)
                    put("subscribe", 1)
                    put("req_id", requestId)
                }
                webSocket.send(message.toString())
            }
            for (symbol in candleIndexes) {
                val requestId = marketDataRequestId++
                m15CandleRequestSymbols[requestId] = symbol
                val message = JSONObject().apply {
                    put("ticks_history", symbol)
                    put("count", 500)
                    put("end", "latest")
                    put("style", "candles")
                    put("granularity", 900)
                    put("subscribe", 1)
                    put("req_id", requestId)
                }
                webSocket.send(message.toString())
            }
            for (symbol in candleIndexes) {
                val tickRequest = JSONObject().apply {
                    put("ticks", symbol)
                    put("subscribe", 1)
                    put("req_id", marketDataRequestId++)
                }
                webSocket.send(tickRequest.toString())
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                lastMarketDataMessageAt = System.currentTimeMillis()
                
                val json = JSONObject(text)
                val apiError = json.optJSONObject("error")
                if (apiError != null) {
                    val failedReqId = json.optInt("req_id", -1)
                    val failedSymbol = json.optJSONObject("echo_req")?.optString("ticks_history", "")
                        ?.takeIf { it in candleIndexes }
                        ?: candleRequestSymbols.remove(failedReqId)
                        ?: m15CandleRequestSymbols.remove(failedReqId)
                        ?: ""
                    candleRequestSymbols.remove(failedReqId)
                    m15CandleRequestSymbols.remove(failedReqId)
                    candleSubscriptionSymbols.remove(failedReqId)
                    m15CandleSubscriptionSymbols.remove(failedReqId)
                    val message = apiError.optString("message", "Deriv market-data request failed")
                    android.util.Log.e("DerivCandles", "Endpoint $endpoint returned API error: ${apiError.optString("code")} - $message")
                    if (failedSymbol in candleIndexes) callback.onMarketDataError(failedSymbol, message)
                    // An open socket with API errors is not proof that this endpoint supports v3 candle requests.
                    if (failedSymbol in candleIndexes && marketDataEndpointIndex < marketDataEndpoints.lastIndex) {
                        try { webSocket.close(1011, "Endpoint does not support candle request") } catch (_: Exception) {}
                    }
                    return
                }

                val tick = json.optJSONObject("tick")
                if (tick != null) {
                    val tickSymbol = tick.optString("symbol", "")
                    val quote = tick.optDouble("quote", Double.NaN)
                    val epoch = tick.optLong("epoch", 0L)
                    if (tickSymbol in candleIndexes && quote.isFinite()) callback.onTick(tickSymbol, quote, epoch)
                }

                val echoRequest = json.optJSONObject("echo_req")
                val requestId = json.optInt("req_id", -1)
                val isM15Request = m15CandleRequestSymbols.containsKey(requestId) ||
                    m15CandleSubscriptionSymbols.containsKey(requestId) ||
                    echoRequest?.optInt("granularity", 3600) == 900
                val trackedSymbol = if (isM15Request) {
                    m15CandleRequestSymbols[requestId] ?: m15CandleSubscriptionSymbols[requestId]
                } else {
                    candleRequestSymbols[requestId] ?: candleSubscriptionSymbols[requestId]
                }
                val symbol = echoRequest?.optString("ticks_history", "")?.takeIf { it in candleIndexes }
                    ?: trackedSymbol.orEmpty()
                if (symbol !in candleIndexes) return

                val ohlcUpdate = json.optJSONObject("ohlc")
                val candlesJson = json.optJSONArray("candles")
                    ?: json.optJSONObject("history")?.optJSONArray("candles")
                    ?: if (ohlcUpdate != null) JSONArray().put(ohlcUpdate) else null
                if (candlesJson == null) {
                    callback.onMarketDataError(symbol, "Deriv returned no ${if (isM15Request) "M15" else "H1"} candles for $symbol.")
                    if (isM15Request) m15CandleRequestSymbols.remove(requestId) else candleRequestSymbols.remove(requestId)
                    return
                }
                val candles = mutableListOf<Candle>()
                for (i in 0 until candlesJson.length()) {
                    val item = candlesJson.optJSONObject(i) ?: continue
                    val epoch = item.optLong("open_time", 0L).takeIf { it > 0L } ?: item.optLong("epoch", 0L)
                    val open = item.optDouble("open", Double.NaN)
                    val high = item.optDouble("high", Double.NaN)
                    val low = item.optDouble("low", Double.NaN)
                    val close = item.optDouble("close", Double.NaN)
                    if (epoch > 0L && open.isFinite() && high.isFinite() && low.isFinite() && close.isFinite()) {
                        candles.add(Candle(epoch = epoch, open = open, high = high, low = low, close = close))
                    }
                }
                                if (candles.isNotEmpty()) {
                    val hasOngoingSubscription = json.has("subscription") || ohlcUpdate != null
                    if (isM15Request) {
                        m15CandleRequestSymbols.remove(requestId)
                        if (hasOngoingSubscription) m15CandleSubscriptionSymbols[requestId] = symbol
                        val cache = cachedM15Candles.getOrPut(symbol) { java.util.concurrent.ConcurrentHashMap() }
                        if (candles.size > 1) cache.clear()
                        candles.forEach { cache[it.epoch] = it }
                        callback.onM15Candles(symbol, cache.values.sortedBy { it.epoch })
                    } else {
                        candleRequestSymbols.remove(requestId)
                        if (hasOngoingSubscription) candleSubscriptionSymbols[requestId] = symbol
                        val cache = cachedH1Candles.getOrPut(symbol) { java.util.concurrent.ConcurrentHashMap() }
                        if (candles.size > 1) cache.clear()
                        candles.forEach { cache[it.epoch] = it }
                        callback.onCandles(symbol, cache.values.sortedBy { it.epoch })
                    }
                    if (candleRequestSymbols.isEmpty() && m15CandleRequestSymbols.isEmpty()) {
                        marketDataTimeout?.cancel(false)
                        marketDataTimeout = null
                    }
                                
                } else {
                    if (isM15Request) m15CandleRequestSymbols.remove(requestId)
                    else candleRequestSymbols.remove(requestId)
                    callback.onMarketDataError(symbol, "Deriv returned a candle response, but no valid candles could be read.")
                }
            } catch (e: Exception) {
                android.util.Log.e("DerivCandles", "Candle response parsing failed: ${e.message}; response=$text", e)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (marketDataSocket !== webSocket) return
            android.util.Log.e("DerivCandles", "Market-data endpoint failed: $endpoint; HTTP=${response?.code}; ${t.message}")
            marketDataSocket = null
            marketDataTimeout?.cancel(false)
            marketDataTimeout = null
            candleRequestSymbols.clear()
            m15CandleRequestSymbols.clear()
            candleSubscriptionSymbols.clear()
            m15CandleSubscriptionSymbols.clear()
            if (manuallyDisconnected) return
            if (marketDataAttempt < marketDataEndpoints.size - 1) {
                marketDataAttempt++
                marketDataEndpointIndex = (marketDataEndpointIndex + 1) % marketDataEndpoints.size
                scheduleMarketDataReconnect(700L)
            } else {
                for (symbol in candleIndexes) {
                    callback.onMarketDataError(symbol, "Market-data connection failed; retrying automatically. Last HTTP=${response?.code ?: "unknown"}; ${t.message ?: "network error"}")
                }
                marketDataAttempt = 0
                marketDataEndpointIndex = 0
                scheduleMarketDataReconnect(5000L)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (marketDataSocket !== webSocket) return
            marketDataSocket = null
            marketDataTimeout?.cancel(false)
            marketDataTimeout = null
            candleRequestSymbols.clear()
            m15CandleRequestSymbols.clear()
            candleSubscriptionSymbols.clear()
            m15CandleSubscriptionSymbols.clear()
            if (manuallyDisconnected) return
            if (code == 1011 && marketDataAttempt < marketDataEndpoints.size - 1) {
                marketDataAttempt++
                marketDataEndpointIndex = (marketDataEndpointIndex + 1) % marketDataEndpoints.size
                scheduleMarketDataReconnect(700L)
            } else {
                // A normal/remote close can also leave the index monitor stuck; reconnect it.
                marketDataAttempt = 0
                if (code == 1011) marketDataEndpointIndex = 0
                scheduleMarketDataReconnect(1000L)
            }
        }
    })
    // Keep the pending socket reference so repeated calls don't create parallel connections.
    marketDataSocket = socket
}
    private fun scheduleMarketDataReconnect(delayMs: Long) {
        if (manuallyDisconnected) return
        val safeDelay = delayMs.coerceIn(500L, 2500L)
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = scheduler.schedule({
            if (!manuallyDisconnected && marketDataSocket == null) {
                connectMarketDataEndpoint()
            }
        }, safeDelay, TimeUnit.MILLISECONDS)
    }
    
private fun startMarketDataWatchdog() {
    marketDataWatchdogFuture?.cancel(false)
    marketDataWatchdogFuture = scheduler.scheduleAtFixedRate({
        try {
            if (manuallyDisconnected) return@scheduleAtFixedRate
            val socket = marketDataSocket
            if (socket == null) {
                connectMarketDataEndpoint()
                return@scheduleAtFixedRate
            }
            val now = System.currentTimeMillis()
            if (lastMarketDataMessageAt > 0L && now - lastMarketDataMessageAt > 45_000L) {
                android.util.Log.w("DerivCandles", "Market-data socket stalled >45s; forcing reconnect")
                marketDataSocket = null
                candleRequestSymbols.clear()
                m15CandleRequestSymbols.clear()
                candleSubscriptionSymbols.clear()
                m15CandleSubscriptionSymbols.clear()
                try { socket.cancel() } catch (_: Exception) {}
                connectMarketDataEndpoint()
            }
        } catch (_: Exception) {
        }
    }, 25, 25, TimeUnit.SECONDS)
}

    private fun startMarketDataWatchdog() {
        ...
    }   // ⬅️ Wait until you see this closing brace of startMarketDataWatchdog()

    fun forceReconnectNow() {
        if (manuallyDisconnected) return
        marketDataAttempt = 0
        tradeAttempt = 0
        if (marketDataSocket == null) {
            connectMarketDataEndpoint()
        }
        if (tradeSocket == null && authToken.isNotBlank()) {
            connectTradeEndpoint()
        }
    }
    
// =============================================================
// REFRESH HISTORICAL CANDLES
// =============================================================

fun refreshHistoricalCandles() {

    val socket = marketDataSocket

    if (socket == null) {
        requestHistoricalCandles()
        return
    }

    for (symbol in candleIndexes) {
        val requestId = marketDataRequestId++
        candleRequestSymbols[requestId] = symbol
        val message = JSONObject().apply {
            put("ticks_history", symbol)
            put("count", 1000)
            put("end", "latest")
            put("style", "candles")
            put("granularity", 3600)
            put("req_id", requestId)
        }
        if (!socket.send(message.toString())) {
            android.util.Log.e("DerivCandles", "Failed to request refreshed H1 candles for $symbol")
        }
    }

    for (symbol in candleIndexes) {
        val requestId = marketDataRequestId++
        m15CandleRequestSymbols[requestId] = symbol
        val message = JSONObject().apply {
            put("ticks_history", symbol)
            put("count", 1000)
            put("end", "latest")
            put("style", "candles")
            put("granularity", 900)
            put("req_id", requestId)
        }
        if (!socket.send(message.toString())) {
            android.util.Log.e("DerivCandles", "Failed to request refreshed M15 candles for $symbol")
        }
    }

    android.util.Log.d(
        "DerivCandles",
        "Historical candle refresh requested for all indexes"
    )
}
    private fun handleWebSocketMessage(
        text: String
    ) {

        try {

            val json =
                JSONObject(
                    text
                )
                android.util.Log.d(
    "DerivLiveFeed",
    "WebSocket response: $text"
)
                // =============================================================
// PROCESS LIVE TICK RESPONSES
// =============================================================

val tick = json.optJSONObject("tick")

if (tick != null) {

    val symbol = tick.optString("symbol", "")
    val quote = tick.optDouble("quote", Double.NaN)
    val epoch = tick.optLong("epoch", 0L)

    if (
        symbol in liveIndexes &&
        !quote.isNaN() &&
        quote.isFinite()
    ) {
        callback.onTick(
            symbol,
            quote,
            epoch
        )
    }
}
            val tradeMessageType = json.optString("msg_type", "")

            /*
             * Forward every response needed by the trade execution state machine.
             * Proposal and buy responses are essential: MainActivity matches their
             * req_id values to pending orders and advances PROPOSAL -> BUY -> OPEN.
             * Deriv error responses also need to reach that handler so it can release
             * the correct index lock instead of waiting for the proposal timeout.
             */
            if (
                tradeMessageType == "portfolio" ||
                tradeMessageType == "profit_table" ||
                tradeMessageType == "proposal_open_contract" ||
                tradeMessageType == "proposal" ||
                tradeMessageType == "buy" ||
                tradeMessageType == "sell" ||
                    tradeMessageType == "contracts_for" ||
                json.has("error")
            ) {
                callback.onTradeData(json)
            }

            /*
             * Deriv WebSocket error. Forwarding above allows the pending trade
 Forwarding above allows the pending trade
             * request to be resolved; this callback preserves general error reporting.
             */
            if (json.has("error")) {
                val error = json.optJSONObject("error")
                val message = error
                ?.optString("message", "")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Unknown Deriv WebSocket error"

                callback.onError("Deriv: $message")
                return
            }

            /*
             * Balance response.
             */
            if (
                json.optString(
                    "msg_type",
                    ""
                ).equals(
                    "balance",
                    ignoreCase = true
                )
            ) {

                handleBalanceMessage(
                    json
                )

                return
            }

            /*
             * Fallback for responses containing balance
             * without the expected msg_type.
             */
            if (
                json.has(
                    "balance"
                )
            ) {

                handleBalanceMessage(
                    json
                )
            }

        } catch (
            e: Exception
        ) {

            callback.onError(
                "Invalid Deriv WebSocket message: ${
                    e.message
                        ?: "invalid message"
                }"
            )
        }
    }

    /*
     * Process the balance response.
     */
    private fun handleBalanceMessage(
        json: JSONObject
    ) {

        val balanceObject =
            json.optJSONObject(
                "balance"
            )

        if (
            balanceObject != null
        ) {

            val balance =
                balanceObject.optDouble(
                    "balance",
                    Double.NaN
                )

            val currency =
                balanceObject.optString(
                    "currency",
                    ""
                ).trim()

            if (
                !balance.isNaN()
            ) {

                callback.onBalance(
                    balance,
                    currency
                )
            }

            return
        }

        /*
         * Fallback if balance is returned directly.
         */
        val directBalance =
            json.optDouble(
                "balance",
                Double.NaN
            )

        if (
            !directBalance.isNaN()
        ) {
            val currency =
                json.optString(
                    "currency",
                    ""
                ).trim()
                callback.onBalance(
                directBalance,
                currency
            )
        }
    }

    /*
     * Internal balance request used by the active
     * WebSocket callbacks and heartbeat.
     */
    private fun requestBalance(
        socket: WebSocket
    ) {

        if (
            !connected
        ) {

            return
        }
        try {

            val request =
                JSONObject()

            request.put(
                "balance",
                1
            )

            request.put(
                "req_id",
                System.currentTimeMillis()
                    .toInt()
            )

            socket.send(
                request.toString()
            )

        } catch (
            e: Exception
        ) {

            callback.onError(
                "Unable to request Deriv balance: ${
                    e.message
                        ?: "request failed"
                }"
            )
        }
    }

    /*
     * PUBLIC balance refresh.
     *
     * MainActivity calls this method without supplying
     * a WebSocket.
     *
     * This is deliberately PUBLIC.
     */
    fun requestBalance() {

        if (
            !connected
        ) {

            callback.onError(
                "Deriv is not connected."
            )

            return
        }

        val socket =
            webSocket

        if (
            socket == null
        ) {

            callback.onError(
                "Deriv WebSocket is unavailable."
            )

            return
        }

        requestBalance(
            socket
        )
    }

    /*
     * Start the application heartbeat.
     */
    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatFuture = scheduler.scheduleAtFixedRate(
            {
                try {
                    if (manuallyDisconnected || accountManuallyDisconnected || !connected) {
                        return@scheduleAtFixedRate
                    }
                    val socket = webSocket ?: run {
                        scheduleReconnect()
                        return@scheduleAtFixedRate
                    }
                    val now = System.currentTimeMillis()
                    val lastMessage = lastAuthenticatedMessageAt
                    if (lastMessage > 0L && now - lastMessage > 65_000L) {
                        // A half-open network can leave OkHttp's socket reference present without useful traffic.
                        connected = false
                        connecting = false
                        stopHeartbeat()
                        try { socket.cancel() } catch (_: Exception) {}
                        if (webSocket === socket) webSocket = null
                        callback.onDisconnected()
                        scheduleReconnect()
                        return@scheduleAtFixedRate
                    }
                    requestBalance(socket)
                } catch (_: Exception) {
                    // The WebSocket listener or stale-connection watchdog will retry safely.
                }
            },
            20,
            20,
            TimeUnit.SECONDS
            )
    }

    /*
     * Stop the application heartbeat.
     */
    private fun stopHeartbeat() {
        heartbeatFuture?.cancel(true)
        heartbeatFuture = null
    }

    /*
     * Format an HTTP error returned by Deriv.
     *
     * Current Deriv REST errors use:
     *
     * {
     *     "errors": [
     *         {
     *             "status": 401,
     *             "code": "Unauthorized",
     *             "message": "..."
     *         }
     *     ]
     * }
     */
    private fun formatApiError(
        statusCode: Int,
        body: String
    ): String {

        if (
            body.isBlank()
        ) {

            return "HTTP $statusCode"
        }

        return try {

            val json =
                JSONObject(
                    body
                )

            val errors =
                json.optJSONArray(
                    "errors"
                )

            if (
                errors != null &&
                errors.length() > 0
            ) {
                val first =
                    errors.optJSONObject(
                        0
                    )

                if (
                    first != null
                ) {

                    val code =
                        first.optString(
                            "code",
                            ""
                        )

                    val message =
                        first.optString(
                            "message",
                            ""
                        )

                    when {

                        code.isNotBlank() &&
                            message.isNotBlank() ->
                            "$code: $message"

                        message.isNotBlank() ->
                            message

                        code.isNotBlank() ->
                            code

                        else ->
                            "HTTP $statusCode"
                    }

                } else {

                    "HTTP $statusCode"
                }

            } else {

                val error =
                    json.optJSONObject(
                        "error"
                    )

                if (
                    error != null
                ) {

                    val code =
                        error.optString(
                            "code",
                            ""
                        )

                    val message =
                        error.optString(
                            "message",
                            ""
                        )

                    when {

                        code.isNotBlank() &&
                            message.isNotBlank() ->
                            "$code: $message"

                        message.isNotBlank() ->
                            message

                        code.isNotBlank() ->
                            code

                        else ->
                            "HTTP $statusCode"
                    }

                } else {

                    val message =
                        json.optString(
                            "message",
                            ""
                        )

                    if (
                        message.isNotBlank()
                    ) {

                        message

                    } else {

                        "HTTP $statusCode"
                    }
                }
            }

        } catch (
            _: Exception
        ) {

            "HTTP $statusCode"
        }
    }
    /*
     * Schedule an automatic reconnect.
     *
     * Automatic reconnection is disabled when the user
     * deliberately disconnects.
     */
    private fun scheduleReconnect() {

        if (
            manuallyDisconnected || accountManuallyDisconnected
        ) {
            return
        }

        if (
            reconnectScheduled
        ) {

            return
        }

        reconnectScheduled = true
        // Back off repeated resets instead of hammering the OAuth/account/WebSocket flow.
        // Delay sequence: 5s, 10s, 20s, then 30s maximum. Successful connection resets it.
        val delaySeconds = minOf(30L, 5L shl reconnectAttempt.coerceAtMost(3))
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(4)
        reconnectFuture = scheduler.schedule({
            reconnectScheduled = false
            if (manuallyDisconnected || accountManuallyDisconnected) return@schedule

            val token = accessToken
            if (token.isNullOrBlank()) {
                callback.onError("Cannot reconnect: Deriv access token is unavailable.")
                return@schedule
            }

            connectWithAccessToken(token, accountType)
        }, delaySeconds, TimeUnit.SECONDS)
    }

    /*
     * Cancel a pending automatic reconnect.
     */
    private fun cancelReconnect() {

        reconnectFuture
            ?.cancel(
                true
            )

        reconnectFuture =
            null

        reconnectScheduled =
            false
    }

    /*
     * Close only the current WebSocket.
     *
     * This does NOT mean the user deliberately
     * disconnected.
     */
    private fun closeSocketOnly() {

        try {

            webSocket
                ?.close(
                    1000,
                    "Reconnecting"
                )

        } catch (
            _: Exception
        ) {
        }

        webSocket =
            null

        // Do not close marketDataSocket here. It is a separate public
        // connection and must continue supplying index ticks during
        // DEMO/REAL account changes and authenticated reconnects.

        connected =
            false
        lastAuthenticatedMessageAt = 0L

        connecting =
            false
    }

    /*
     * Manual disconnect.
     *
     * Automatic reconnection is deliberately disabled
     * until connectWithAccessToken() is called again.
     */
    fun disconnect() {

        manuallyDisconnected =
            true
        accountManuallyDisconnected = true

        cancelReconnect()
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null

        stopHeartbeat()

        try {

            webSocket
                ?.close(
                    1000,
                    "Manual disconnect"
                )

        } catch (
            _: Exception
        ) {
        }

        webSocket =
            null
try {
    marketDataSocket?.close(1000, "Manual disconnect")
} catch (_: Exception) {
}

marketDataSocket = null

marketDataTimeout?.cancel(false)
marketDataTimeout = null

candleRequestSymbols.clear()
        m15CandleRequestSymbols.clear()
        candleSubscriptionSymbols.clear()
        m15CandleSubscriptionSymbols.clear()
        connected =
            false

        connecting =
            false

        accountId =
            null

        callback.onDisconnected()
    }

    /*
     * Disconnect only the authenticated trading account.
     * The public market-data socket and its reconnect loop remain active.
     */
    fun disconnectAccount() {
        accountManuallyDisconnected = true
        cancelReconnect()
        stopHeartbeat()

        try {
            webSocket?.close(1000, "Trading account disconnected")
        } catch (_: Exception) {
        }
        webSocket = null

        connected = false
        connecting = false
        lastAuthenticatedMessageAt = 0L
        accountId = null
        accessToken = null

        callback.onDisconnected()
    }

    /*
     * Return whether the authenticated WebSocket
     * is currently connected.
     */
    fun isConnected(): Boolean {

        return connected
    }

    /**
     * Recheck the authenticated Deriv connection when the Activity returns to
     * the foreground. A socket can appear connected after Android has suspended
     * the app/network, so also check the age of the last authenticated message.
     * This does not reconnect after an intentional manual disconnect.
     */
         fun ensureConnectedOnResume(token: String, selectedAccountType: String) {
        if (manuallyDisconnected || accountManuallyDisconnected || token.isBlank()) return

        if (marketDataSocket == null && !manuallyDisconnected) {
            connectMarketDataEndpoint()
        }

        val now = System.currentTimeMillis()
        val stuckConnecting = connecting && (now - connectingStartedAt > 20_000L)
        if (connecting && !stuckConnecting) return

        val socket = webSocket
        val lastMessageAt = lastAuthenticatedMessageAt
        val stale = lastMessageAt > 0L && now - lastMessageAt > 45_000L

        if (connected && socket != null && !stale) return

        connecting = false
        cancelReconnect()
        connectWithAccessToken(token, selectedAccountType)
         }
         
    /*
     * Return whether the client is currently trying
     * to establish a connection.
     */
    fun isConnecting(): Boolean {

        return connecting
    }

    /*
     * Return the currently selected Deriv account ID.
     */
    fun getAccountId(): String? {

        return accountId
    }

    /*
     * Return the current execution account type.
     */
    fun getAccountType(): String {

        return accountType
    }

    /*
     * Return whether the disconnect was deliberately
     * requested by the user.
     */
     fun isManuallyDisconnected(): Boolean {

        return manuallyDisconnected || accountManuallyDisconnected
    }
    /*
     * Change between DEMO and REAL.
     *
     * The account-specific OTP must be requested again.
     */
    fun switchAccount(
        newAccountType: String
    ) {

        val normalized =
            if (
                newAccountType.equals(
                    "REAL",
                    ignoreCase = true
                )
            ) {

                "REAL"

            } else {

                "DEMO"
            }

        if (
            normalized == accountType &&
            connected
        ) {

            return
        }

        val token =
            accessToken

        if (
            token.isNullOrBlank()
        ) {

            callback.onError(
                "Cannot switch account: Deriv access token is unavailable."
            )

            return
        }

        accountType =
            normalized

        manuallyDisconnected =
            false
        accountManuallyDisconnected = false

        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null
        cancelReconnect()

        stopHeartbeat()

        closeSocketOnly()

        callback.onConnecting(
            "Switching to Deriv $accountType account..."
        )

        loadAccountsAndConnect()
    }

    /*
     * Send a raw WebSocket request.
     *
     * Retained for the existing trading layer.
     */
    fun send(
        request: JSONObject
    ): Boolean {

        if (
            !connected
        ) {
            callback.onError(
                "Deriv is not connected."
            )

            return false
        }

        val socket =
            webSocket

        if (
            socket == null
        ) {

            callback.onError(
                "Deriv WebSocket is unavailable."
            )

            return false
        }

        return try {

            socket.send(
                request.toString()
            )

        } catch (
            e: Exception
        ) {

            callback.onError(
                "Unable to send Deriv request: ${
                    e.message
                        ?: "send failed"
                }"
            )

            false
        }
    }

    /*
     * Request a fresh balance manually.
     */
     fun requestTradeHistory() {
    val request = JSONObject()
        .put("profit_table", 1)
        .put("limit", 50)
        .put("sort", "DESC")
        .put("description", 1)

    send(request)
     }
         fun requestOpenTrades() {
    if (!connected) {
        callback.onError("Cannot request open trades: Deriv is not connected.")
        return
    }

    val request = JSONObject()
        .put("portfolio", 1)

    send(request)

    val liveRequest = JSONObject()
        .put("proposal_open_contract", 1)
        .put("subscribe", 1)

    send(liveRequest)
         }
    fun refreshBalance() {

        if (
            !connected
        ) {

            callback.onError(
                "Deriv is not connected."
            )

            return
        }

        webSocket
            ?.let {
                requestBalance(
                    it
                )
            }
    }
        /*
     * Release all resources when the client is permanently
     * no longer required.
     */
    fun destroy() {

        manuallyDisconnected =
            true
        accountManuallyDisconnected = true

        cancelReconnect()
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null

        stopHeartbeat()

        try {

            webSocket
                ?.close(
                    1000,
                    "Client destroyed"
                )

        } catch (
           _: Exception
        ) {
        }

        webSocket =
            null

        try { marketDataSocket?.close(1000, "Client destroyed") } catch (_: Exception) {}
        marketDataSocket = null
        marketDataTimeout?.cancel(false)
        marketDataTimeout = null
        candleRequestSymbols.clear()
        m15CandleRequestSymbols.clear()
        candleSubscriptionSymbols.clear()
        m15CandleSubscriptionSymbols.clear()

        connected =
            false

        connecting =
            false

        accountId =
            null

        try {

            scheduler.shutdownNow()

        } catch (
            _: Exception
        ) {
        }

        try {

            httpClient
                .dispatcher
                .executorService
                .shutdown()

        } catch (
            _: Exception
        ) {
        }

        try {

            webSocketClient
                .dispatcher
                .executorService
                .shutdown()

        } catch (
            _: Exception
        ) {
        }
    }
}
