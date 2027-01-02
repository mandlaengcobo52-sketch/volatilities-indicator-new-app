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

    data class DerivAccountInfo(
        val accountId: String,
        val accountType: String,
        val currency: String
    )

    interface Callback {
        fun onPlannedSessionRefresh() {}
        fun onConnecting(message: String)
        fun onConnected(accountId: String, accountType: String)
        fun onBalance(balance: Double, currency: String)
        fun onTick(symbol: String, quote: Double, epoch: Long)
        fun onCandles(symbol: String, candles: List<Candle>) {}
        fun onM15Candles(symbol: String, candles: List<Candle>) {}
        fun onMarketDataError(symbol: String, message: String) {}
        fun onError(message: String)
        fun onTradeData(json: JSONObject) {}
        fun onAccountsLoaded(accounts: List<DerivAccountInfo>) {}
        fun onDisconnected()
    }

        companion object {
        private val API_BASE_URL = "https://" + listOf("api", "derivws", "com").joinToString(".")
        private val ACCOUNTS_URL = "$API_BASE_URL/trading/v1/options/accounts"
        private val OTP_URL = "$API_BASE_URL/trading/v1/options/accounts"

        val OAUTH_TOKEN_URL = "https://" + listOf("auth", "deriv", "com").joinToString(".") + "/oauth2/token"
        val OAUTH_AUTH_URL = "https://" + listOf("auth", "deriv", "com").joinToString(".") + "/oauth2/auth"
        val OAUTH_REDIRECT_URI = "https://" + listOf("volatilitiesindicator", "org", "za").joinToString(".") + "/accounts/account-callback.php"
        const val OAUTH_SCOPE = "trade"

        private const val DEMO_CLIENT_ID = "34fz6VSRiNSQnELXjApVH"
        private const val REAL_CLIENT_ID = "34fz9hcgpdwSzNCVeUgMR"

        fun clientId(mode: String): String {
            return if (mode.equals("REAL", ignoreCase = true)) REAL_CLIENT_ID else DEMO_CLIENT_ID
        }

        val API_BASE = API_BASE_URL
        }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val webSocketClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var connectWatchdogFuture: ScheduledFuture<*>? = null
    private var sessionRefreshFuture: ScheduledFuture<*>? = null
    private var plannedRefreshDeadlineFuture: ScheduledFuture<*>? = null
    @Volatile private var plannedSessionRefresh = false
    @Volatile private var plannedRefreshConnectInProgress = false
    @Volatile private var plannedRefreshDeadlineAt = 0L
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var pendingWebSocket: WebSocket? = null
    @Volatile private var connectedSinceAt: Long = 0L

    @Volatile private var lastAuthenticatedMessageAt: Long = 0L
    @Volatile private var lastMarketDataMessageAt: Long = 0L
    private var marketDataWatchdogFuture: ScheduledFuture<*>? = null
    @Volatile private var connectingStartedAt: Long = 0L

    @Volatile private var marketDataSocket: WebSocket? = null
    private var marketDataEndpointIndex = 0
    private var marketDataAttempt = 0
    private var marketDataTimeout: ScheduledFuture<*>? = null
    private var marketDataReconnectFuture: ScheduledFuture<*>? = null
    private val marketDataEndpoints = listOf(
        "wss://" + listOf("api", "derivws", "com").joinToString(".") + "/trading/v1/options/ws/public",
        "wss://" + listOf("ws", "binaryws", "com").joinToString(".") + "/websockets/v3?app_id=1089",
        "wss://" + listOf("ws", "binaryws", "com").joinToString(".") + "/websockets/v3"
    )    
    private var marketDataRequestId = 1000
    private val candleRequestSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val m15CandleRequestSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val candleSubscriptionSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val m15CandleSubscriptionSymbols = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private val cachedH1Candles = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Long, Candle>>()
    private val cachedM15Candles = java.util.concurrent.ConcurrentHashMap<String, MutableMap<Long, Candle>>()
    private val candleIndexes = listOf(
        "R_10", "R_25", "R_50", "R_75", "R_100",
        "1HZ10V", "1HZ15V", "1HZ25V", "1HZ30V", "1HZ50V", "1HZ75V", "1HZ90V", "1HZ100V"
    )

    @Volatile private var accessToken: String? = null
    @Volatile private var accountType: String = "DEMO"
    @Volatile private var accountId: String? = null
    @Volatile private var preferredAccountId: String? = null
    @Volatile var availableAccounts: List<DerivAccountInfo> = emptyList()

    @Volatile private var connected = false
    @Volatile private var connecting = false
    @Volatile private var manuallyDisconnected = false
    @Volatile private var accountManuallyDisconnected = false
    @Volatile private var reconnectScheduled = false
    @Volatile private var reconnectAttempt = 0
    @Volatile private var connectionGeneration = 0
    private val subscriptionSymbols = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Boolean>>()

    private fun notifyConnecting(message: String) {
        if (!plannedSessionRefresh) callback.onConnecting(message)
    }

    private fun cancelSessionRefreshTimer() {
        sessionRefreshFuture?.cancel(false)
        sessionRefreshFuture = null
    }

    private fun cancelPlannedSessionRefresh() {
        plannedSessionRefresh = false
        plannedRefreshConnectInProgress = false
        plannedRefreshDeadlineAt = 0L
        plannedRefreshDeadlineFuture?.cancel(false)
        plannedRefreshDeadlineFuture = null
        cancelSessionRefreshTimer()
    }

    private fun plannedRefreshInGrace(): Boolean =
        plannedSessionRefresh && System.currentTimeMillis() <= plannedRefreshDeadlineAt

    private fun notifyError(message: String) {
        if (!plannedRefreshInGrace()) callback.onError(message)
    }

    private fun activeSocketConnected(): Boolean = connected && webSocket != null

    private fun closePendingSocketOnly(reason: String = "Superseded socket") {
        val socket = pendingWebSocket
        pendingWebSocket = null
        try { socket?.close(1000, reason) } catch (_: Exception) {}
    }

    private fun closeActiveSocketOnly(reason: String = "Reconnecting") {
        val socket = webSocket
        webSocket = null
        connected = false
        connectedSinceAt = 0L
        lastAuthenticatedMessageAt = 0L
        try { socket?.close(1000, reason) } catch (_: Exception) {}
    }

    private fun cancelConnectWatchdog() {
        connectWatchdogFuture?.cancel(false)
        connectWatchdogFuture = null
    }

    private fun scheduleConnectWatchdog(generation: Int) {
        cancelConnectWatchdog()
        try {
            connectWatchdogFuture = scheduler.schedule({
                try { handleConnectWatchdog(generation) } catch (_: Exception) {}
            }, 60, TimeUnit.SECONDS)
        } catch (_: Exception) {}
    }

    private fun handleConnectWatchdog(generation: Int) {
        if (generation != connectionGeneration || manuallyDisconnected ||
            accountManuallyDisconnected || !connecting
        ) return
        // Invalidate a stuck accounts/OTP/authorize attempt. A working
        // active socket is kept during planned refresh; only the stuck
        // replacement attempt is abandoned and retried.
        connectionGeneration++
        connecting = false
        closePendingSocketOnly("Connection timeout")
        if (activeSocketConnected()) {
            plannedSessionRefresh = true
            plannedRefreshDeadlineAt = System.currentTimeMillis() + 90_000L
            scheduleReconnect()
        } else {
            connected = false
            connectedSinceAt = 0L
            stopHeartbeat()
            callback.onError("Deriv connection timed out. Auto-reconnect active.")
            callback.onDisconnected()
            scheduleReconnect()
        }
    }

    private fun failConnectAttempt(message: String?, generation: Int) {
        if (generation != connectionGeneration || manuallyDisconnected ||
            accountManuallyDisconnected
        ) return
        connecting = false
        closePendingSocketOnly("Connection failed")
        if (!activeSocketConnected()) {
            connected = false
            connectedSinceAt = 0L
        }
        if (!message.isNullOrBlank()) notifyError(message)
        scheduleReconnect()
    }

    private fun promotePendingSocket(socket: WebSocket) {
        val oldSocket = webSocket
        pendingWebSocket = null
        webSocket = socket
        connecting = false
        connected = true
        connectedSinceAt = System.currentTimeMillis()
        lastAuthenticatedMessageAt = connectedSinceAt
        cancelReconnect()
        cancelConnectWatchdog()
        if (oldSocket != null && oldSocket !== socket) {
            try { oldSocket.close(1000, "Session refreshed") } catch (_: Exception) {}
        }
        scheduleSessionRefresh()
        callback.onConnected(accountId ?: "", accountType)
        startHeartbeat()
        requestBalance(socket)
        requestHistoricalCandles()
    }

    private fun handleAccountSocketClosed(socket: WebSocket, errorMessage: String?) {
        val wasActive = webSocket === socket
        val wasPending = pendingWebSocket === socket
        if (!wasActive && !wasPending) return
        if (wasPending) pendingWebSocket = null
        if (wasActive) {
            webSocket = null
            connected = false
            connectedSinceAt = 0L
            stopHeartbeat()
        }
        if (manuallyDisconnected || accountManuallyDisconnected) {
            connecting = false
            return
        }
        if (wasPending && activeSocketConnected()) {
            // Replacement failed, but the old account socket is still usable.
            connecting = false
            if (!errorMessage.isNullOrBlank()) notifyError(errorMessage)
            scheduleReconnect()
            return
        }
        if (wasActive && connecting) {
            // A replacement attempt is already running. Report the real
            // disconnect and let that attempt succeed or fail on its own.
            callback.onDisconnected()
            return
        }
        connecting = false
        if (!errorMessage.isNullOrBlank()) notifyError(errorMessage)
        if (!plannedRefreshInGrace()) callback.onDisconnected()
        scheduleReconnect()
    }

    private fun handleAccountSocketClosedFromListener(
        socket: WebSocket,
        generation: Int,
        errorMessage: String?
    ) {
        // OkHttp can theoretically call back before newWebSocket() returns
        // and the caller assigns pendingWebSocket.
        if (webSocket !== socket && pendingWebSocket == null &&
            generation == connectionGeneration
        ) {
            pendingWebSocket = socket
        }
        handleAccountSocketClosed(socket, errorMessage)
    }

    private fun handleActiveSocketSendFailure(socket: WebSocket) {
        if (webSocket !== socket || !connected) return
        webSocket = null
        connected = false
        connectedSinceAt = 0L
        stopHeartbeat()
        try { socket.cancel() } catch (_: Exception) {}
        if (manuallyDisconnected || accountManuallyDisconnected) return
        callback.onDisconnected()
        if (!connecting) scheduleReconnect()
    }

    private fun scheduleSessionRefresh() {
        cancelPlannedSessionRefresh()
        try {
            sessionRefreshFuture = scheduler.schedule({
                try {
                    if (manuallyDisconnected || accountManuallyDisconnected ||
                        !activeSocketConnected()
                    ) {
                        return@schedule
                    }
                    val token = accessToken
                    if (token.isNullOrBlank()) return@schedule
                    plannedSessionRefresh = true
                    plannedRefreshDeadlineAt = System.currentTimeMillis() + 90_000L
                    callback.onPlannedSessionRefresh()
                    try {
                        plannedRefreshDeadlineFuture = scheduler.schedule({
                            if (plannedSessionRefresh && !activeSocketConnected() &&
                                !manuallyDisconnected && !accountManuallyDisconnected
                            ) {
                                plannedSessionRefresh = false
                                plannedRefreshDeadlineAt = 0L
                                callback.onError(
                                    "Deriv planned session refresh did not reconnect in time. Auto-reconnect active."
                                )
                                callback.onDisconnected()
                            }
                        }, 90, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                    }
                    plannedRefreshConnectInProgress = true
                    connectWithAccessToken(token, accountType, preferredAccountId)
                } catch (_: Exception) {
                    if (!manuallyDisconnected && !accountManuallyDisconnected) {
                        scheduleReconnect()
                    }
                }
            }, 20, TimeUnit.MINUTES)
        } catch (_: Exception) {
        }
    }

    fun connectWithAccessToken(
        token: String,
        accountType: String,
        targetAccountId: String? = null
    ) {
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) {
            callback.onError("Deriv access token is empty.")
            return
        }

        val plannedConnect = plannedRefreshConnectInProgress
        plannedRefreshConnectInProgress = false
        if (!plannedConnect) cancelPlannedSessionRefresh()

        accessToken = cleanToken
        this.accountType = if (accountType.equals("REAL", ignoreCase = true)) "REAL" else "DEMO"
        this.preferredAccountId = targetAccountId?.trim()?.takeIf { it.isNotEmpty() }

        manuallyDisconnected = false
        accountManuallyDisconnected = false
        connectionGeneration++
        val generation = connectionGeneration
        cancelReconnect()

        // Planned 20-minute refresh must not disconnect a working socket
        // before its replacement is ready. Keep sending/heartbeat on the
        // old socket and swap only in promotePendingSocket().
        val keepActiveForPlannedRefresh =
            plannedConnect && plannedSessionRefresh && activeSocketConnected()
        closePendingSocketOnly(
            if (keepActiveForPlannedRefresh) "Refreshing Deriv session" else "Reconnecting"
        )
        if (keepActiveForPlannedRefresh) {
            plannedRefreshDeadlineAt = System.currentTimeMillis() + 90_000L
            connected = true
        } else {
            stopHeartbeat()
            closeActiveSocketOnly()
            connected = false
        }
        connecting = true
        connectingStartedAt = System.currentTimeMillis()

        notifyConnecting("Connecting to Deriv account...")
        scheduleConnectWatchdog(generation)
        loadAccountsAndConnect()
    }

    fun connect(token: String) {
        connectWithAccessToken(token, "DEMO", null)
    }

    private fun loadAccountsAndConnect() {
        val generation = connectionGeneration
        val token = accessToken
        if (token.isNullOrBlank()) {
            failConnectAttempt("No Deriv access token available.", generation)
            return
        }
        if (manuallyDisconnected || accountManuallyDisconnected) return

        notifyConnecting("Loading Deriv ${accountType.lowercase()} account...")
        val request = Request.Builder()
            .url(ACCOUNTS_URL)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        httpClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                failConnectAttempt(
                    "Unable to load Deriv accounts: ${e.message ?: "network error"}",
                    generation
                )
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use { res ->
                    if (manuallyDisconnected || accountManuallyDisconnected ||
                        generation != connectionGeneration
                    ) return
                    val body = res.body?.string().orEmpty()
                    if (!res.isSuccessful) {
                        val message = formatApiError(res.code, body)
                        if (res.code == 401 || res.code == 403) {
                            openLegacyAuthorizeWebSocket(token, generation)
                            return
                        }
                        failConnectAttempt("Deriv account request failed: $message", generation)
                        return
                    }
                    try {
                        handleAccountsResponse(JSONObject(body), generation)
                    } catch (e: Exception) {
                        failConnectAttempt(
                            "Invalid Deriv accounts response: ${e.message ?: "invalid response"}",
                            generation
                        )
                    }
                }
            }
        })
    }
    private fun handleAccountsResponse(json: JSONObject, generation: Int = connectionGeneration) {
        val accounts = mutableListOf<JSONObject>()
        val dataArray = json.optJSONArray("data")
        if (dataArray != null) {
            for (index in 0 until dataArray.length()) {
                dataArray.optJSONObject(index)?.let { accounts.add(it) }
            }
        } else {
            json.optJSONObject("data")?.let { accounts.add(it) }
        }

        if (accounts.isEmpty()) {
            failConnectAttempt("No Deriv trading accounts were returned.", generation)
            return
        }

        val parsedInfos = accounts.mapNotNull { item ->
            val id = item.optString("account_id", "").trim()
            val type = item.optString("account_type", "").trim().uppercase()
            val curr = item.optString("currency", "USD").trim().uppercase().ifBlank { "USD" }
            if (id.isNotEmpty()) DerivAccountInfo(id, type, curr) else null
        }
        availableAccounts = parsedInfos
        callback.onAccountsLoaded(parsedInfos)

        var selectedAccount: JSONObject? = null
        val wantedId = preferredAccountId
        if (!wantedId.isNullOrBlank()) {
            selectedAccount = accounts.firstOrNull {
                val itemType = it.optString("account_type", "").trim()
                it.optString("account_id", "").trim().equals(wantedId, ignoreCase = true) &&
                    (itemType.isBlank() || itemType.equals(accountType, ignoreCase = true))
            }
        }

        if (selectedAccount == null) {
            for (item in accounts) {
                val type = item.optString("account_type", "").trim()
                if (type.equals(accountType, ignoreCase = true)) {
                    selectedAccount = item
                    break
                }
            }
        }

        if (selectedAccount == null) {
            val available = accounts.joinToString(", ") { it.optString("account_type", "unknown") }
            failConnectAttempt(
                "No ${accountType.lowercase()} Deriv account was found. Available account types: $available",
                generation
            )
            return
        }

        val selectedId = selectedAccount.optString("account_id", "").trim()
        if (selectedId.isEmpty()) {
            failConnectAttempt(
                "Deriv returned a ${accountType.lowercase()} account without an account ID.",
                generation
            )
            return
        }

        accountId = selectedId
        preferredAccountId = selectedId
        notifyConnecting("Opening authenticated Deriv ${accountType.lowercase()} ($selectedId) connection...")
        requestWebSocketOtp(selectedId, generation)
    }
    private fun requestWebSocketOtp(selectedAccountId: String, generation: Int = connectionGeneration) {
        val token = accessToken
        if (token.isNullOrBlank()) {
            failConnectAttempt("No Deriv access token available for WebSocket authentication.", generation)
            return
        }

        val url = "$OTP_URL/$selectedAccountId/otp"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .post(okhttp3.FormBody.Builder().build())
            .build()

        httpClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                failConnectAttempt(
                    "Unable to obtain Deriv WebSocket OTP: ${e.message ?: "network error"}",
                    generation
                )
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                val body = response.use { it.body?.string().orEmpty() }
                if (manuallyDisconnected || accountManuallyDisconnected ||
                    generation != connectionGeneration
                ) return
                if (!response.isSuccessful) {
                    val message = formatApiError(response.code, body)
                    failConnectAttempt("Deriv WebSocket authentication failed: $message", generation)
                    return
                }
                try {
                    val json = JSONObject(body)
                    val websocketUrl = extractWebSocketUrl(json)
                    if (websocketUrl.isNullOrBlank()) {
                        failConnectAttempt("Deriv did not return a WebSocket URL.", generation)
                        return
                    }
                    openAuthenticatedWebSocket(websocketUrl, generation)
                } catch (e: Exception) {
                    failConnectAttempt(
                        "Invalid Deriv OTP response: ${e.message ?: "invalid response"}",
                        generation
                    )
                }
            }
        })
    }

    private fun extractWebSocketUrl(json: JSONObject): String? {
        val direct = json.optString("websocket_url", "").trim()
        if (direct.isNotEmpty()) return direct

        val data = json.optJSONObject("data")
        if (data != null) {
            val url = data.optString("url", "").trim()
            if (url.isNotEmpty()) return url
            val websocketUrl = data.optString("websocket_url", "").trim()
            if (websocketUrl.isNotEmpty()) return websocketUrl
            val websocket = data.optString("websocket", "").trim()
            if (websocket.isNotEmpty()) return websocket
        }

        val dataString = json.optString("data", "").trim()
        if (dataString.startsWith("ws://") || dataString.startsWith("wss://")) return dataString
        return null
    }
    private fun openAuthenticatedWebSocket(websocketUrl: String, generation: Int = connectionGeneration) {
        if (manuallyDisconnected || accountManuallyDisconnected ||
            generation != connectionGeneration
        ) return

        connecting = true
        connectingStartedAt = System.currentTimeMillis()
        if (!activeSocketConnected()) connected = false
        notifyConnecting("Connecting to authenticated Deriv WebSocket...")

        val request = Request.Builder().url(websocketUrl).build()
        val socket = webSocketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(socket: WebSocket, response: Response) {
                if (manuallyDisconnected || accountManuallyDisconnected ||
                    generation != connectionGeneration
                ) {
                    if (pendingWebSocket === socket) pendingWebSocket = null
                    socket.close(1000, "Superseded socket")
                    return
                }
                if (pendingWebSocket !== socket) {
                    if (pendingWebSocket == null) {
                        pendingWebSocket = socket
                    } else {
                        socket.close(1000, "Superseded socket")
                        return
                    }
                }
                promotePendingSocket(socket)
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (webSocket !== socket) return
                lastAuthenticatedMessageAt = System.currentTimeMillis()
                handleWebSocketMessage(text)
            }

            override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                handleAccountSocketClosedFromListener(
                    socket, generation,
                    "Deriv WebSocket closed ($code $reason). Auto-reconnect active."
                )
            }

            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                handleAccountSocketClosedFromListener(
                    socket, generation,
                    "Deriv WebSocket closed ($code $reason). Auto-reconnect active."
                )
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                val message = t.message?.takeIf { it.isNotBlank() }
                    ?: "WebSocket connection failed"
                handleAccountSocketClosedFromListener(
                    socket,
                    generation,
                    "Deriv WebSocket error: $message"
                )
            }
        })
        if (generation == connectionGeneration && connecting &&
            webSocket !== socket && pendingWebSocket == null
        ) {
            pendingWebSocket = socket
        }
    }
    private fun openLegacyAuthorizeWebSocket(token: String, generation: Int = connectionGeneration) {
        if (manuallyDisconnected || accountManuallyDisconnected ||
            generation != connectionGeneration
        ) return
        connecting = true
        connectingStartedAt = System.currentTimeMillis()
        if (!activeSocketConnected()) connected = false
        notifyConnecting("Authorizing Deriv token on WebSocket...")

        val wsUrl = "wss://" + listOf("ws", "derivws", "com").joinToString(".") +
            "/websockets/v3?app_id=1089"
        val request = Request.Builder().url(wsUrl).build()
        val socket = webSocketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(socket: WebSocket, response: Response) {
                if (manuallyDisconnected || accountManuallyDisconnected ||
                    generation != connectionGeneration
                ) {
                    if (pendingWebSocket === socket) pendingWebSocket = null
                    socket.close(1000, "Superseded socket")
                    return
                }
                if (pendingWebSocket !== socket) {
                    if (pendingWebSocket == null) {
                        pendingWebSocket = socket
                    } else {
                        socket.close(1000, "Superseded socket")
                        return
                    }
                }
                val sent = socket.send(JSONObject().put("authorize", token).toString())
                if (!sent) {
                    handleAccountSocketClosed(
                        socket,
                        "Deriv authorization request could not be sent. Auto-reconnect active."
                    )
                    try { socket.cancel() } catch (_: Exception) {}
                }
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (webSocket === socket) {
                    lastAuthenticatedMessageAt = System.currentTimeMillis()
                    handleWebSocketMessage(text)
                    return
                }
                if (pendingWebSocket !== socket ||
                    generation != connectionGeneration
                ) return
                val json = try { JSONObject(text) } catch (_: Exception) { return }
                if (json.has("error")) {
                    val errorObj = json.optJSONObject("error")
                    val errCode = errorObj?.optString("code", "") ?: ""
                    val err = errorObj?.optString("message", "Authorization failed")
                        ?: "Authorization failed"
                    pendingWebSocket = null
                    connecting = false
                    try { socket.close(1000, "Auth failed") } catch (_: Exception) {}
                    if (errCode.equals("InvalidToken", true)) {
                        // Do not permanently trap the client in a manual-
                        // disconnect state. Back off and keep auto-reconnect
                        // available for a refreshed/stored token.
                        reconnectAttempt = 6
                    }
                    if (activeSocketConnected()) {
                        notifyError("Deriv authorization failed ($err). Auto-reconnect active.")
                    } else {
                        connected = false
                        connectedSinceAt = 0L
                        notifyError("Deriv authorization failed ($err). Auto-reconnect active.")
                        if (!plannedRefreshInGrace()) callback.onDisconnected()
                    }
                    scheduleReconnect()
                    return
                }
                if (json.optString("msg_type") == "authorize") {
                    val auth = json.optJSONObject("authorize") ?: return
                    val loginId = auth.optString("loginid", "").trim()
                    val isVirtual = auth.optInt("is_virtual", 0) == 1
                    accountType = if (isVirtual) "DEMO" else "REAL"
                    accountId = loginId
                    preferredAccountId = loginId

                    val acctList = auth.optJSONArray("account_list")
                    if (acctList != null) {
                        val infos = mutableListOf<DerivAccountInfo>()
                        for (i in 0 until acctList.length()) {
                            val item = acctList.optJSONObject(i) ?: continue
                            val id = item.optString("loginid", "").trim()
                            val type = if (item.optInt("is_virtual", 0) == 1) "DEMO" else "REAL"
                            val curr = item.optString("currency", "USD").trim()
                                .uppercase().ifBlank { "USD" }
                            if (id.isNotEmpty()) infos.add(DerivAccountInfo(id, type, curr))
                        }
                        availableAccounts = infos
                        callback.onAccountsLoaded(infos)
                    }
                    promotePendingSocket(socket)
                }
            }

            override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                handleAccountSocketClosedFromListener(
                    socket, generation,
                    "Deriv WebSocket closed ($code $reason). Auto-reconnect active."
                )
            }

            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                handleAccountSocketClosedFromListener(
                    socket, generation,
                    "Deriv WebSocket closed ($code $reason). Auto-reconnect active."
                )
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                handleAccountSocketClosedFromListener(
                    socket,
                    generation,
                    "Deriv WebSocket error: ${t.message ?: "connection failed"}"
                )
            }
        })
        if (generation == connectionGeneration && connecting &&
            webSocket !== socket && pendingWebSocket == null
        ) {
            pendingWebSocket = socket
        }
    }
        private val liveIndexes = listOf(
        "R_10", "R_25", "R_50", "R_75", "R_100",
        "1HZ10V", "1HZ15V", "1HZ25V", "1HZ30V", "1HZ50V", "1HZ75V", "1HZ90V", "1HZ100V"
    )

    fun subscribeToLiveTicks() {
        if (!activeSocketConnected()) {
            if (!plannedRefreshInGrace()) callback.onError("Cannot subscribe to prices: Deriv is not connected.")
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

    fun requestHistoricalCandles() {
        if (marketDataSocket != null) {
            startMarketDataWatchdog()
            return
        }
        connectMarketDataEndpoint()
    }

    private fun connectMarketDataEndpoint() {
        if (marketDataSocket != null) {
            startMarketDataWatchdog()
            return
        }
        startMarketDataWatchdog()
        val endpoint = marketDataEndpoints[marketDataEndpointIndex]
        lastMarketDataMessageAt = System.currentTimeMillis()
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
                        try { webSocket.close(1011, "Market-data response timeout") } catch (_: Exception) {}
                    }
                }, 40, TimeUnit.SECONDS)

                                val forgetAll = JSONObject().apply {
                    put("forget_all", JSONArray(listOf("candles", "ticks")))
                }
                webSocket.send(forgetAll.toString())

                candleIndexes.forEachIndexed { index, symbol ->
                    val delayMs = (index + 1) * 160L
                    scheduler.schedule({
                        if (marketDataSocket !== webSocket || manuallyDisconnected) return@schedule
                        val h1ReqId = marketDataRequestId++
                        candleRequestSymbols[h1ReqId] = symbol
                        // H1 is history-only (no subscription): 13 symbols x
                        // (M15 + ticks) = 30 subscriptions. Subscribing H1 too
                        // made 45 and Deriv rejected the last symbols with
                        // "subscription limit exceeded". H1 is refreshed by
                        // refreshHistoricalCandles() instead.
                        webSocket.send(JSONObject().apply {
                            put("ticks_history", symbol)
                            // 1,000 H1 candles = 41+ days: full 30-day
                            // active OB/liquidity discovery plus prior-24H
                            // context for sweeps near the cutoff.
                            put("count", 1000)
                            put("end", "latest")
                            put("style", "candles")
                            put("granularity", 3600)
                            put("req_id", h1ReqId)
                        }.toString())

                        val m15ReqId = marketDataRequestId++
                        m15CandleRequestSymbols[m15ReqId] = symbol
                        webSocket.send(JSONObject().apply {
                            put("ticks_history", symbol)
                            put("count", 1000)
                            put("end", "latest")
                            put("style", "candles")
                            put("granularity", 900)
                            put("subscribe", 1)
                            put("req_id", m15ReqId)
                        }.toString())

                        webSocket.send(JSONObject().apply {
                            put("ticks", symbol)
                            put("subscribe", 1)
                            put("req_id", marketDataRequestId++)
                        }.toString())
                    }, delayMs, TimeUnit.MILLISECONDS)
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (marketDataSocket !== webSocket) return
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
                        if (failedSymbol in candleIndexes) callback.onMarketDataError(failedSymbol, message)
                        val isSubscriptionLimit = message.contains("subscription limit", ignoreCase = true)
                        if (!isSubscriptionLimit && failedSymbol in candleIndexes && marketDataEndpointIndex < marketDataEndpoints.lastIndex) {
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
                    val subscriptionId = json.optJSONObject("subscription")?.optString("id", "").orEmpty()
                    val subscriptionInfo = if (subscriptionId.isNotBlank()) subscriptionSymbols[subscriptionId] else null
                    val isM15Request = subscriptionInfo?.second == true ||
                        m15CandleRequestSymbols.containsKey(requestId) ||
                        m15CandleSubscriptionSymbols.containsKey(requestId) ||
                        echoRequest?.optInt("granularity", 3600) == 900
                    val trackedSymbol = subscriptionInfo?.first ?: if (isM15Request) {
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
                            if (subscriptionId.isNotBlank()) subscriptionSymbols[subscriptionId] = symbol to true
                            val cache = cachedM15Candles.getOrPut(symbol) { java.util.concurrent.ConcurrentHashMap() }
                            if (candles.size >= 100) cache.clear()
                            candles.forEach { cache[it.epoch] = it }
                            if (cache.size > 1100) { val cutoff = (cache.keys.maxOrNull() ?: 0L) - 1100L * 900L; cache.keys.removeIf { it < cutoff } }
                            callback.onM15Candles(symbol, cache.values.sortedBy { it.epoch })
                        } else {
                            candleRequestSymbols.remove(requestId)
                            if (hasOngoingSubscription) candleSubscriptionSymbols[requestId] = symbol
                            if (subscriptionId.isNotBlank()) subscriptionSymbols[subscriptionId] = symbol to false
                            val cache = cachedH1Candles.getOrPut(symbol) { java.util.concurrent.ConcurrentHashMap() }
                            if (candles.size >= 100) cache.clear()
                            candles.forEach { cache[it.epoch] = it }
                            if (cache.size > 1100) { val cutoff = (cache.keys.maxOrNull() ?: 0L) - 1100L * 3600L; cache.keys.removeIf { it < cutoff } }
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
                } catch (_: Exception) { }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (marketDataSocket !== webSocket) return
                marketDataSocket = null
                marketDataTimeout?.cancel(false)
                marketDataTimeout = null
                candleRequestSymbols.clear()
                m15CandleRequestSymbols.clear()
                candleSubscriptionSymbols.clear()
                m15CandleSubscriptionSymbols.clear()
                subscriptionSymbols.clear()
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
                subscriptionSymbols.clear()
                if (manuallyDisconnected) return
                if (code == 1011 && marketDataAttempt < marketDataEndpoints.size - 1) {
                    marketDataAttempt++
                    marketDataEndpointIndex = (marketDataEndpointIndex + 1) % marketDataEndpoints.size
                    scheduleMarketDataReconnect(700L)
                } else {
                    marketDataAttempt = 0
                    if (code == 1011) marketDataEndpointIndex = 0
                    scheduleMarketDataReconnect(1000L)
                }
            }
        })
        marketDataSocket = socket
    }

    private fun scheduleMarketDataReconnect(delayMs: Long) {
        if (manuallyDisconnected) return
        val safeDelay = delayMs.coerceIn(500L, 5000L)
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = scheduler.schedule({
            if (!manuallyDisconnected && marketDataSocket == null) {
                connectMarketDataEndpoint()
            }
        }, safeDelay, TimeUnit.MILLISECONDS)
    }

    private fun startMarketDataWatchdog() {
        if (marketDataWatchdogFuture?.isDone == false) return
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
                    marketDataSocket = null
                    candleRequestSymbols.clear()
                    m15CandleRequestSymbols.clear()
                    candleSubscriptionSymbols.clear()
                    m15CandleSubscriptionSymbols.clear()
                subscriptionSymbols.clear()
                    try { socket.cancel() } catch (_: Exception) {}
                    connectMarketDataEndpoint()
                }
            } catch (_: Exception) { }
        }, 5, 5, TimeUnit.SECONDS)
    }

    fun forceReconnectNow() {
        if (manuallyDisconnected) return
        marketDataAttempt = 0
        val socket = marketDataSocket
        val stale = lastMarketDataMessageAt > 0L &&
            System.currentTimeMillis() - lastMarketDataMessageAt > 45_000L
        if (socket == null) {
            connectMarketDataEndpoint()
        } else if (stale) {
            marketDataSocket = null
            candleRequestSymbols.clear()
            m15CandleRequestSymbols.clear()
            candleSubscriptionSymbols.clear()
            m15CandleSubscriptionSymbols.clear()
            subscriptionSymbols.clear()
            try { socket.cancel() } catch (_: Exception) {}
            connectMarketDataEndpoint()
        } else {
            refreshHistoricalCandles()
        }
    }

        @Volatile private var lastRefreshRequestedAt: Long = 0L

    fun refreshHistoricalCandles() {
        val socket = marketDataSocket
        if (socket == null) {
            requestHistoricalCandles()
            return
        }
        val now = System.currentTimeMillis()
        if (lastMarketDataMessageAt > 0L && now - lastMarketDataMessageAt > 45_000L) {
            marketDataSocket = null
            candleRequestSymbols.clear()
            m15CandleRequestSymbols.clear()
            candleSubscriptionSymbols.clear()
            m15CandleSubscriptionSymbols.clear()
            subscriptionSymbols.clear()
            try { socket.cancel() } catch (_: Exception) {}
            connectMarketDataEndpoint()
            return
        }
        if (now - lastRefreshRequestedAt < 25_000L) return
        lastRefreshRequestedAt = now

        val activeM15 = m15CandleSubscriptionSymbols.values.toSet()

        candleIndexes.forEachIndexed { index, symbol ->
            val delayMs = index * 160L
            scheduler.schedule({
                if (marketDataSocket !== socket || manuallyDisconnected) return@schedule
                // H1 top-up (history only, never subscribed). Reload the
                // full 1,000-candle/30-day-plus history whenever the cache
                // is short (for example after reconnect); otherwise top up
                // the last 16 hours so offline touches/confirmations are
                // reconstructed inside the 8-hour execution window.
                val h1ReqId = marketDataRequestId++
                candleRequestSymbols[h1ReqId] = symbol
                socket.send(JSONObject().apply {
                    put("ticks_history", symbol)
                    put("count", if ((cachedH1Candles[symbol]?.size ?: 0) < 720) 1000 else 16)
                    put("end", "latest")
                    put("style", "candles")
                    put("granularity", 3600)
                    put("req_id", h1ReqId)
                }.toString())
                if (symbol !in activeM15) {
                    val m15ReqId = marketDataRequestId++
                    m15CandleRequestSymbols[m15ReqId] = symbol
                    socket.send(JSONObject().apply {
                        put("ticks_history", symbol)
                        put("count", 1000)
                        put("end", "latest")
                        put("style", "candles")
                        put("granularity", 900)
                        put("subscribe", 1)
                        put("req_id", m15ReqId)
                    }.toString())
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }
    private fun handleWebSocketMessage(text: String) {
        try {
            val json = JSONObject(text)
            val tick = json.optJSONObject("tick")
            if (tick != null) {
                val symbol = tick.optString("symbol", "")
                val quote = tick.optDouble("quote", Double.NaN)
                val epoch = tick.optLong("epoch", 0L)
                if (symbol in liveIndexes && !quote.isNaN() && quote.isFinite()) {
                    callback.onTick(symbol, quote, epoch)
                }
            }
            val tradeMessageType = json.optString("msg_type", "")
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

            if (json.has("error")) {
                val error = json.optJSONObject("error")
                val message = error?.optString("message", "")?.takeIf { it.isNotBlank() } ?: "Unknown Deriv WebSocket error"
                callback.onError("Deriv: $message")
                return
            }

            if (json.optString("msg_type", "").equals("balance", ignoreCase = true) || json.has("balance")) {
                handleBalanceMessage(json)
            }
        } catch (e: Exception) {
            callback.onError("Invalid Deriv WebSocket message: ${e.message ?: "invalid message"}")
        }
    }

    private fun handleBalanceMessage(json: JSONObject) {
        val balanceObject = json.optJSONObject("balance")
        if (balanceObject != null) {
            val balance = balanceObject.optDouble("balance", Double.NaN)
            val currency = balanceObject.optString("currency", "").trim()
            if (!balance.isNaN()) callback.onBalance(balance, currency)
            return
        }
        val directBalance = json.optDouble("balance", Double.NaN)
        if (!directBalance.isNaN()) {
            val currency = json.optString("currency", "").trim()
            callback.onBalance(directBalance, currency)
        }
    }

    private fun requestBalance(socket: WebSocket) {
        if (!connected || webSocket !== socket) return
        try {
            val request = JSONObject().put("balance", 1).put("req_id", System.currentTimeMillis().toInt())
            socket.send(request.toString())
        } catch (e: Exception) {
            callback.onError("Unable to request Deriv balance: ${e.message ?: "request failed"}")
        }
    }

    fun requestBalance() {
        if (!activeSocketConnected()) {
            if (!plannedRefreshInGrace()) callback.onError("Deriv is not connected.")
            return
        }
        val socket = webSocket ?: run {
            callback.onError("Deriv WebSocket is unavailable.")
            return
        }
        requestBalance(socket)
    }
    private fun startHeartbeat() {
        stopHeartbeat()
        heartbeatFuture = scheduler.scheduleAtFixedRate({
            try {
                if (manuallyDisconnected || accountManuallyDisconnected || !connected) {
                    return@scheduleAtFixedRate
                }
                val socket = webSocket ?: run {
                    if (!connecting) scheduleReconnect()
                    return@scheduleAtFixedRate
                }
                val now = System.currentTimeMillis()
                if (connectedSinceAt > 0L && now - connectedSinceAt > 60_000L) {
                    reconnectAttempt = 0
                }
                val lastMessage = lastAuthenticatedMessageAt
                if (lastMessage > 0L && now - lastMessage > 65_000L) {
                    val replacementInProgress = connecting
                    connected = false
                    connectedSinceAt = 0L
                    if (!replacementInProgress) connecting = false
                    stopHeartbeat()
                    try { socket.cancel() } catch (_: Exception) {}
                    if (webSocket === socket) webSocket = null
                    callback.onDisconnected()
                    if (!replacementInProgress) scheduleReconnect()
                    return@scheduleAtFixedRate
                }
                val pingSent = socket.send(JSONObject().put("ping", 1).toString())
                requestBalance(socket)
                if (!pingSent) handleActiveSocketSendFailure(socket)
            } catch (_: Exception) { }
        }, 15, 15, TimeUnit.SECONDS)
    }

    private fun stopHeartbeat() {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
    }

    private fun formatApiError(statusCode: Int, body: String): String {
        if (body.isBlank()) return "HTTP $statusCode"
        return try {
            val json = JSONObject(body)
            val errors = json.optJSONArray("errors")
            if (errors != null && errors.length() > 0) {
                val first = errors.optJSONObject(0)
                if (first != null) {
                    val code = first.optString("code", "")
                    val message = first.optString("message", "")
                    return when {
                        code.isNotBlank() && message.isNotBlank() -> "$code: $message"
                        message.isNotBlank() -> message
                        code.isNotBlank() -> code
                        else -> "HTTP $statusCode"
                    }
                }
            }
            val error = json.optJSONObject("error")
            if (error != null) {
                val code = error.optString("code", "")
                val message = error.optString("message", "")
                return when {
                    code.isNotBlank() && message.isNotBlank() -> "$code: $message"
                    message.isNotBlank() -> message
                    code.isNotBlank() -> code
                    else -> "HTTP $statusCode"
                }
            }
            json.optString("message", "").takeIf { it.isNotBlank() } ?: "HTTP $statusCode"
        } catch (_: Exception) {
            "HTTP $statusCode"
        }
    }

    private fun scheduleReconnect() {
        if (manuallyDisconnected || accountManuallyDisconnected || reconnectScheduled) return
        connecting = false
        reconnectScheduled = true
        val delaySeconds = when {
            plannedRefreshInGrace() && activeSocketConnected() -> 15L
            plannedRefreshInGrace() -> 2L
            else -> minOf(60L, 2L shl reconnectAttempt.coerceAtMost(5))
        }
        if (!plannedRefreshInGrace()) {
            reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
        }
        reconnectFuture = scheduler.schedule({
            reconnectScheduled = false
            try {
                if (manuallyDisconnected || accountManuallyDisconnected) return@schedule
                val token = accessToken
                if (token.isNullOrBlank()) {
                    callback.onError("Cannot reconnect: Deriv access token is unavailable.")
                    return@schedule
                }
                if (plannedSessionRefresh) plannedRefreshConnectInProgress = true
                connectWithAccessToken(token, accountType, preferredAccountId)
            } catch (_: Exception) {
                if (!manuallyDisconnected && !accountManuallyDisconnected) {
                    scheduleReconnect()
                }
            }
        }, delaySeconds, TimeUnit.SECONDS)
    }

    private fun cancelReconnect() {
        reconnectFuture?.cancel(false)
        reconnectFuture = null
        reconnectScheduled = false
    }

    fun disconnect() {
        connectionGeneration++
        manuallyDisconnected = true
        accountManuallyDisconnected = true
        cancelPlannedSessionRefresh()
        cancelReconnect()
        cancelConnectWatchdog()
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null
        marketDataWatchdogFuture?.cancel(false)
        marketDataWatchdogFuture = null
        stopHeartbeat()
        closePendingSocketOnly("Manual disconnect")
        closeActiveSocketOnly("Manual disconnect")
        try { marketDataSocket?.close(1000, "Manual disconnect") } catch (_: Exception) {}
        marketDataSocket = null
        marketDataTimeout?.cancel(false)
        marketDataTimeout = null
        candleRequestSymbols.clear()
        m15CandleRequestSymbols.clear()
        candleSubscriptionSymbols.clear()
        m15CandleSubscriptionSymbols.clear()
        subscriptionSymbols.clear()
        connected = false
        connecting = false
        accountId = null
        callback.onDisconnected()
    }

    fun disconnectAccount() {
        connectionGeneration++
        accountManuallyDisconnected = true
        cancelPlannedSessionRefresh()
        cancelReconnect()
        cancelConnectWatchdog()
        stopHeartbeat()
        closePendingSocketOnly("Trading account disconnected")
        closeActiveSocketOnly("Trading account disconnected")
        connected = false
        connecting = false
        accountId = null
        accessToken = null
        callback.onDisconnected()
    }

    fun isConnected(): Boolean = activeSocketConnected()

    fun ensureConnectedOnResume(token: String, selectedAccountType: String, targetAccountId: String? = null) {
        if (manuallyDisconnected || token.isBlank()) return
        // Callers check the saved manual-disconnect preference before using
        // stored-session reconnect. Clear only the internal account flag so
        // InvalidToken/platform-user disconnect cannot trap auto-reconnect.
        accountManuallyDisconnected = false
        if (marketDataSocket == null) connectMarketDataEndpoint()
        val now = System.currentTimeMillis()
        val stuckConnecting = connecting && (now - connectingStartedAt > 20_000L)
        if (connecting && !stuckConnecting) return
        if (reconnectScheduled && !stuckConnecting) return
        val socket = webSocket
        val lastMessageAt = lastAuthenticatedMessageAt
        val stale = lastMessageAt > 0L && now - lastMessageAt > 65_000L
        if (activeSocketConnected() && socket != null && !stale && !connecting) return
        if (activeSocketConnected() && socket != null && !stale && connecting) return
        connecting = false
        cancelReconnect()
        if (plannedSessionRefresh) plannedRefreshConnectInProgress = true
        connectWithAccessToken(token, selectedAccountType, targetAccountId ?: preferredAccountId)
    }

    fun reconnectAfterNetworkChange(token: String, selectedAccountType: String, targetAccountId: String? = null) {
        if (manuallyDisconnected || token.isBlank()) return
        accountManuallyDisconnected = false
        cancelPlannedSessionRefresh()
        cancelReconnect()
        cancelConnectWatchdog()
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null
        stopHeartbeat()

        val oldAccountSocket = webSocket
        val oldPendingSocket = pendingWebSocket
        webSocket = null
        pendingWebSocket = null
        connected = false
        connecting = false
        connectedSinceAt = 0L
        lastAuthenticatedMessageAt = 0L
        try { oldAccountSocket?.cancel() } catch (_: Exception) {}
        try { oldPendingSocket?.cancel() } catch (_: Exception) {}

        val oldMarketSocket = marketDataSocket
        marketDataSocket = null
        marketDataTimeout?.cancel(false)
        marketDataTimeout = null
        try { oldMarketSocket?.cancel() } catch (_: Exception) {}
        candleRequestSymbols.clear()
        m15CandleRequestSymbols.clear()
        candleSubscriptionSymbols.clear()
        m15CandleSubscriptionSymbols.clear()
        subscriptionSymbols.clear()
        marketDataAttempt = 0
        marketDataEndpointIndex = 0
        lastMarketDataMessageAt = 0L

        try { httpClient.connectionPool.evictAll() } catch (_: Exception) {}
        try { webSocketClient.connectionPool.evictAll() } catch (_: Exception) {}

        connectMarketDataEndpoint()
        connectWithAccessToken(token, selectedAccountType, targetAccountId ?: preferredAccountId)
    }

    fun isConnecting(): Boolean = connecting
    fun getAccountId(): String? = accountId
    fun getAccountType(): String = accountType
    fun isManuallyDisconnected(): Boolean = manuallyDisconnected || accountManuallyDisconnected

    fun switchAccount(newAccountType: String, targetAccountId: String? = null) {
        val normalized = if (newAccountType.equals("REAL", ignoreCase = true)) "REAL" else "DEMO"
        val cleanTarget = targetAccountId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized == accountType && activeSocketConnected() &&
            (cleanTarget == null || cleanTarget.equals(accountId, ignoreCase = true))
        ) {
            return
        }
        val token = accessToken
        if (token.isNullOrBlank()) {
            callback.onError("Cannot switch account: Deriv access token is unavailable.")
            return
        }
        cancelPlannedSessionRefresh()
        accountType = normalized
        if (cleanTarget != null) preferredAccountId = cleanTarget
        connectionGeneration++
        val generation = connectionGeneration
        manuallyDisconnected = false
        accountManuallyDisconnected = false
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null
        cancelReconnect()
        stopHeartbeat()
        closePendingSocketOnly("Switching account")
        closeActiveSocketOnly("Switching account")
        connecting = true
        connectingStartedAt = System.currentTimeMillis()
        connected = false
        callback.onConnecting("Switching to Deriv $accountType${if (cleanTarget != null) " ($cleanTarget)" else ""} account...")
        scheduleConnectWatchdog(generation)
        loadAccountsAndConnect()
    }

    fun send(request: JSONObject): Boolean {
        if (!activeSocketConnected()) {
            if (!plannedRefreshInGrace()) callback.onError("Deriv is not connected.")
            return false
        }
        val socket = webSocket ?: run {
            callback.onError("Deriv WebSocket is unavailable.")
            return false
        }
        return try {
            val sent = socket.send(request.toString())
            if (!sent) handleActiveSocketSendFailure(socket)
            sent
        } catch (e: Exception) {
            callback.onError("Unable to send Deriv request: ${e.message ?: "send failed"}")
            handleActiveSocketSendFailure(socket)
            false
        }
    }

    fun requestTradeHistory() {
        send(JSONObject().put("profit_table", 1).put("limit", 50).put("sort", "DESC").put("description", 1))
    }

    fun requestOpenTrades() {
        if (!activeSocketConnected()) {
            callback.onError("Cannot request open trades: Deriv is not connected.")
            return
        }
        send(JSONObject().put("portfolio", 1))
        send(JSONObject().put("proposal_open_contract", 1).put("subscribe", 1))
    }

    fun refreshBalance() {
        if (!activeSocketConnected()) {
            callback.onError("Deriv is not connected.")
            return
        }
        webSocket?.let { requestBalance(it) }
    }

    fun destroy() {
        connectionGeneration++
        manuallyDisconnected = true
        accountManuallyDisconnected = true
        cancelPlannedSessionRefresh()
        cancelReconnect()
        cancelConnectWatchdog()
        marketDataReconnectFuture?.cancel(false)
        marketDataReconnectFuture = null
        marketDataWatchdogFuture?.cancel(false)
        marketDataWatchdogFuture = null
        stopHeartbeat()
        closePendingSocketOnly("Client destroyed")
        closeActiveSocketOnly("Client destroyed")
        try { marketDataSocket?.close(1000, "Client destroyed") } catch (_: Exception) {}
        marketDataSocket = null
        marketDataTimeout?.cancel(false)
        marketDataTimeout = null
        candleRequestSymbols.clear()
        m15CandleRequestSymbols.clear()
        candleSubscriptionSymbols.clear()
        m15CandleSubscriptionSymbols.clear()
                subscriptionSymbols.clear()
        connected = false
        connecting = false
        accountId = null
        try { scheduler.shutdownNow() } catch (_: Exception) {}
        try { httpClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
        try { webSocketClient.dispatcher.executorService.shutdown() } catch (_: Exception) {}
    }
}


