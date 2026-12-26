package za.co.volatilitiesindicator.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.OpenableColumns
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

typealias OrderBlockState = DerivConnectionService.OrderBlockState
typealias LiquiditySweepState = DerivConnectionService.LiquiditySweepState
typealias Position = DerivConnectionService.Position

class MainActivity : Activity() {

    private var connectionService: DerivConnectionService? = null
    private var isBound = false

        private val indexes = listOf(
        "R_10", "R_25", "R_50", "R_75", "R_100",
        "1HZ10V", "1HZ15V", "1HZ25V", "1HZ30V", "1HZ50V", "1HZ75V", "1HZ90V", "1HZ100V"
    )
    private val latestPrices = HashMap(mapOf("R_10" to 0.0)).apply { clear() }
    private val candlesByIndex = HashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    private val m15CandlesByIndex = HashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    private val dailyLevels = HashMap(mapOf("R_10" to (0.0 to 0.0))).apply { clear() }
    private val positions = HashMap(mapOf("init" to Position("init", "R_10", "RISE", "ORIGINAL", 0.0))).apply { clear() }
    private val orderBlocks = HashMap(mapOf("init" to OrderBlockState("RISE", 0.0, 0.0, 0L))).apply { clear() }
    private val orderBlockPool = HashMap(mapOf("R_10" to listOf(OrderBlockState("RISE", 0.0, 0.0, 0L)))).apply { clear() }
    private val liquiditySweepPool = HashMap(mapOf("R_10" to listOf(LiquiditySweepState("RISE", 0.0, 0L)))).apply { clear() }
    private val h1MarketStructure = HashMap(mapOf("R_10" to "")).apply { clear() }
    private val h1SweepLevel = HashMap(mapOf("R_10" to 0.0)).apply { clear() }
    private val h1SweepTime = HashMap(mapOf("R_10" to 0L)).apply { clear() }
    private val h1ChochLevel = HashMap(mapOf("R_10" to 0.0)).apply { clear() }
    private val h1ChochTime = HashMap(mapOf("R_10" to 0L)).apply { clear() }
    private val h1BosLevel = HashMap(mapOf("R_10" to 0.0)).apply { clear() }
    private val h1BosTime = HashMap(mapOf("R_10" to 0L)).apply { clear() }
    private val livePriceViews = HashMap(mapOf("R_10" to null as TextView?)).apply { clear() }
    private val auditViews = HashMap(mapOf("R_10" to null as TextView?)).apply { clear() }
    private val decisionViews = HashMap(mapOf("R_10" to null as TextView?)).apply { clear() }
    private val qualificationViews = HashMap(mapOf("R_10" to null as TextView?)).apply { clear() }
    private val checklistContainers = HashMap(mapOf("R_10" to null as LinearLayout?)).apply { clear() }
    private val chartViews = HashMap(mapOf("R_10" to null as SmcCandleChartView?)).apply { clear() }
    private val chartTimeframes = HashMap(mapOf("R_10" to "H1")).apply { clear() }
    // Both lists start collapsed for every symbol. A symbol is present in a
    // set only after the user taps that list header to expand it.
    private val expandedOrderBlockLists = HashSet<String>()
    private val expandedLiquiditySweepLists = HashSet<String>()
    private val lastIndexHeavyUpdateMs = HashMap(mapOf("R_10" to 0L)).apply { clear() }
    private val lastIndexCardSignature = HashMap(mapOf("R_10" to "")).apply { clear() }
    private val tradePlViews = HashMap(mapOf("init" to null as TextView?)).apply { clear() }
    private val tradeTrailViews = HashMap(mapOf("init" to null as TextView?)).apply { clear() }
    private var tradeLedgerView: TextView? = null
    private var homeBalanceView: TextView? = null
    private var homePlSummaryView: TextView? = null
    private var accountsBalanceView: TextView? = null
    private var lastRenderedRunningCount = -1
    private var lastRenderedClosedCount = -1
    private var lastRenderedTradeSignature = ""
    private var lastRenderedRunningSignature = ""
    private var marketFeedConnected = false
    private var accountConnected = false
    private var accountLabel = "Not connected"
    private var balanceLabel = "Balance unavailable"
    private var executionMode = "DEMO"
    private var availableBalance = 0.0
    private var dailyCapital = 0.0
    private var accountCurrency = "USD"
    private var tradingDayKey = ""
    private var autoTradingEnabled = false
    private var pendingOAuthUri: Uri? = null
    private var darkInterface = true
    private var isActivityVisible = false
    private var selectedTab = "Home"
    private var renderedTab = ""
    private var inAccountSubPage = false
    private var activeScrollView: ScrollView? = null
    private var pendingProofType = "subscription"
    private var pendingProofUserId = ""
    private var platformAuthenticated = false
    private var platformToken = ""
    private var platformUser = JSONObject()
    private var platformUserName = ""
    private var platformUserRole = "user"
    private var selectedRegistrationRole = "user"
    private var activeDevices = JSONArray()
    private var recentDevices = JSONArray()
    private var activeDevicesStatus = "Loading active devices..."
    private var activeDevicesInFlight = false
    private var activeDevicesLastFetchMs = 0L
    private var activeDevicesCardView: LinearLayout? = null
    private val notifications = ArrayList(listOf(JSONObject())).apply { clear() }
    private val settingsPrefs by lazy { getSharedPreferences("vi_settings", MODE_PRIVATE) }
    private val oauthPrefs by lazy { SecureTokenStore.oauthPrefs(this) }
    private val platformPrefs by lazy { SecureTokenStore.platformPrefs(this) }
    private val notifPrefs by lazy { getSharedPreferences("vi_notifications", MODE_PRIVATE) }
    private val tradePrefs get() = getSharedPreferences(
        "vi_trade_engine_${platformUser.optString("id", "").ifBlank { "default" }}_${executionMode.lowercase(Locale.US)}_${(connectionService?.activeAccountId ?: "").ifBlank { "default" }}",
        MODE_PRIVATE
    )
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
                    val queryUrl = "$ep?name=${java.net.URLEncoder.encode(hostname, "UTF-8")}&type=A"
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

    private val httpClient = OkHttpClient.Builder()
        .dns(fallbackDns)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

    private val platformAuthUrl = "https://" + "volatilitiesindicator.org.za/mobile-auth.php"
    private val investmentApiUrl = "https://" + "volatilitiesindicator.org.za/investment-api.php"
    private val engineApiUrl = "https://" + "volatilitiesindicator.org.za/engine-api.php"

    private val green get() = if (darkInterface) Color.rgb(0, 200, 83) else Color.rgb(0, 158, 64)
    private val yellow get() = Color.rgb(255, 214, 0)
    private val cyan get() = if (darkInterface) Color.rgb(77, 208, 225) else Color.rgb(106, 27, 154)
    private val blue get() = Color.rgb(33, 150, 243)
    private val red get() = Color.rgb(244, 67, 54)
    private val purple get() = Color.rgb(156, 39, 176)
    private val pageColor get() = if (darkInterface) Color.rgb(0, 7, 5) else Color.rgb(245, 247, 250)
    private val cardColor get() = if (darkInterface) Color.rgb(5, 25, 18) else Color.WHITE
    private val lineColor get() = Color.rgb(0, 200, 83)
    private val ink get() = if (darkInterface) Color.rgb(255, 214, 0) else Color.rgb(28, 39, 51)
    private val muted get() = if (darkInterface) Color.rgb(166, 184, 175) else Color.rgb(69, 90, 100)
        override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                getSharedPreferences("vi_crash", MODE_PRIVATE).edit()
                    .putString("last_crash", android.util.Log.getStackTraceString(throwable))
                    .commit()
            } catch (_: Throwable) { }
            prevHandler?.uncaughtException(thread, throwable)
        }

        darkInterface = settingsPrefs.getBoolean("dark_interface", true)
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", false)
        executionMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        platformToken = platformPrefs.getString("token", "").orEmpty()
        loadNotifications()

        val lastCrash = getSharedPreferences("vi_crash", MODE_PRIVATE).getString("last_crash", "").orEmpty()
        if (lastCrash.isNotBlank()) {
            getSharedPreferences("vi_crash", MODE_PRIVATE).edit().remove("last_crash").apply()
            AlertDialog.Builder(this)
                .setTitle("Previous Crash Details")
                .setMessage(lastCrash.take(1500))
                .setPositiveButton("OK", null)
                .show()
        }

        if (platformToken.isNotBlank()) {
            verifyPlatformSession()
        } else {
            showPlatformAuthScreen(false, "")
        }
        handleOAuthCallback(intent?.data)
        handleNotificationIntent(intent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9105)
                }
            } catch (_: Throwable) { }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthCallback(intent?.data)
        handleNotificationIntent(intent)
    }

    private val notifPrefListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "items") {
            runOnUiThread {
                loadNotifications()
                if (platformAuthenticated && !inAccountSubPage) {
                    render()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityVisible = true
        notifPrefs.registerOnSharedPreferenceChangeListener(notifPrefListener)
        loadNotifications()
        if (platformAuthenticated && !isBound) {
            bindDerivService()
        }
        syncFromService()
        if (platformAuthenticated && !inAccountSubPage) {
            render()
        }
    }

    override fun onPause() {
        isActivityVisible = false
        try {
            notifPrefs.unregisterOnSharedPreferenceChangeListener(notifPrefListener)
        } catch (_: Exception) { }
        super.onPause()
    }

    override fun onDestroy() {
        if (isBound) {
            connectionService?.detachActivity(serviceCallback)
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }
        private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? DerivConnectionService.LocalBinder ?: return
            connectionService = binder.getService()
            isBound = true
            connectionService?.attachActivity(serviceCallback)
            val userId = platformUser.optString("id", "")
            if (userId.isNotBlank()) {
                connectionService?.setPlatformUser(userId)
            }
            connectionService?.updatePlatformPolicy(
                role = platformUserRole,
                planCode = platformUser.optString("investor_plan", ""),
                planStatus = platformUser.optString("investor_plan_status", "")
            )
            syncFromService()
            pendingOAuthUri?.let { pendingOAuthUri = null; handleOAuthCallback(it) }
            val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
            val tokenKey = if (savedMode == "REAL") "real_token" else "demo_token"
            val savedToken = oauthPrefs.getString(tokenKey, "").orEmpty()
            if (savedToken.isNotBlank() && connectionService?.accountConnected != true &&
                !oauthPrefs.getBoolean("deriv_manual_disconnect", false)) {
                connectionService?.switchExecutionMode(savedMode)
                connectionService?.client?.ensureConnectedOnResume(savedToken, savedMode)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            connectionService = null
            isBound = false
        }
    }

    private fun bindDerivService() {
        val uid = platformUser.optString("id", "")
        if (uid.isNotBlank()) {
            val owner = oauthPrefs.getString("deriv_owner_user_id", "").orEmpty()
            if (owner.isNotBlank() && owner != uid) {
                oauthPrefs.edit()
                    .remove("real_token").remove("demo_token")
                    .remove("selected_deriv_account_id").remove("saved_accounts_json")
                    .putBoolean("deriv_manual_disconnect", false)
                    .apply()
            }
            oauthPrefs.edit().putString("deriv_owner_user_id", uid).apply()
        }
        val intent = Intent(this, DerivConnectionService::class.java).apply {
            putExtra(DerivConnectionService.EXTRA_PLATFORM_USER_ID, platformUser.optString("id", ""))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    // One status definition for the whole Trade screen. A rejected proposal
    // is history only, never a running trade.
    private fun isRunningTrade(p: Position): Boolean =
        p.status != "CLOSED" && !p.status.startsWith("ERROR")

    private fun isHistoryTrade(p: Position): Boolean =
        p.status == "CLOSED" || p.status.startsWith("ERROR")

    private fun runningTradeSignature(): String =
        positions.values.filter { isRunningTrade(it) }
            .sortedBy { it.localId }
            .joinToString("|") { "${it.localId}:${it.status}:${it.contractId}:${it.canSell}:${it.basketClosePending}:${it.basketCloseAtMarket}:${it.trailingClosePending}:${it.trailingCloseRejected}:${it.trailingCloseAttempts}:${it.lastSellError}" }

    private fun tradeListSignature(): String {
        val running = runningTradeSignature()
        val history = positions.values.filter { isHistoryTrade(it) }
            .sortedBy { it.localId }
            .joinToString("|") { "${it.localId}:${it.status}:${it.closedAt}" }
        return "$running#$history"
    }

    private fun syncFromService() {
        val svc = connectionService ?: return
        marketFeedConnected = svc.marketFeedConnected
        accountConnected = svc.accountConnected
        executionMode = svc.executionMode
        availableBalance = svc.availableBalance
        dailyCapital = svc.dailyCapital
        accountCurrency = svc.accountCurrency
        tradingDayKey = svc.tradingDayKey
        autoTradingEnabled = svc.autoTradingEnabled

        latestPrices.clear(); latestPrices.putAll(svc.latestPrices)
        candlesByIndex.clear(); candlesByIndex.putAll(svc.candlesByIndex)
        m15CandlesByIndex.clear(); m15CandlesByIndex.putAll(svc.m15CandlesByIndex)
        dailyLevels.clear(); dailyLevels.putAll(svc.dailyLevels)
        positions.clear(); positions.putAll(svc.positions)
        orderBlocks.clear(); orderBlocks.putAll(svc.orderBlocks)
        orderBlockPool.clear(); orderBlockPool.putAll(svc.activeOrderBlocksByIndex)
        liquiditySweepPool.clear(); liquiditySweepPool.putAll(svc.activeLiquiditySweepsByIndex)

        h1MarketStructure.clear(); h1MarketStructure.putAll(svc.h1MarketStructure)
        h1SweepLevel.clear(); h1SweepLevel.putAll(svc.h1SweepLevel)
        h1SweepTime.clear(); h1SweepTime.putAll(svc.h1SweepTime)
        h1ChochLevel.clear(); h1ChochLevel.putAll(svc.h1ChochLevel)
        h1ChochTime.clear(); h1ChochTime.putAll(svc.h1ChochTime)
        h1BosLevel.clear(); h1BosLevel.putAll(svc.h1BosLevel)
        h1BosTime.clear(); h1BosTime.putAll(svc.h1BosTime)

        if (accountConnected) {
            val id = svc.client.getAccountId().orEmpty()
            accountLabel = if (id.isNotBlank()) "$id ($executionMode)" else "Connected ($executionMode)"
            balanceLabel = formatMoney(availableBalance, accountCurrency)
        } else {
            accountLabel = "Not connected"
            balanceLabel = "Balance unavailable"
        }
    }
            private val serviceCallback = object : DerivApiClient.Callback {
        override fun onPlannedSessionRefresh() {
            // Keep the connected label during the planned hourly socket swap.
            // A real failure still arrives through onDisconnected.
        }

        override fun onConnecting(message: String) {
            runOnUiThread {
                accountConnected = false
                accountLabel = message
                if (platformAuthenticated && !inAccountSubPage && renderedTab != selectedTab) {
                    render()
                }
            }
        }

        override fun onConnected(accountId: String, accountType: String) {
            runOnUiThread {
                val connectedMode = if (accountType.equals("REAL", true)) "REAL" else "DEMO"
                executionMode = connectedMode
                val nextLabel = "$accountId ($accountType)"
                val wasAlreadyConnected = accountConnected && accountLabel == nextLabel
                accountConnected = true
                accountLabel = nextLabel
                syncFromService()
                if (platformUserRole == "investor" || platformUserRole == "trader") {
                    selectedTab = "Trade"
                }
                if (!wasAlreadyConnected) {
                    toast("Deriv $executionMode account connected.")
                }
                if (!inAccountSubPage) {
                    render()
                }
            }
        }

        override fun onBalance(balance: Double, currency: String) {
            runOnUiThread {
                val currencyChanged = accountCurrency != currency
                availableBalance = balance
                accountCurrency = currency
                balanceLabel = "Balance: ${formatMoney(balance, currency)}"
                val actId = connectionService?.activeAccountId.orEmpty()
                val modeKey = if (executionMode.equals("REAL", true)) "real_token" else "demo_token"
                val tok = oauthPrefs.getString(modeKey, "").orEmpty()
                if (actId.isNotBlank() && tok.isNotBlank()) {
                    saveLinkedDerivAccount(actId, executionMode, currency, tok)
                }
                homeBalanceView?.text = balanceLabel
                accountsBalanceView?.text = "Currency: $accountCurrency · $balanceLabel"
                if (selectedTab == "Trade") {
                    updateTradeTabLive()
                }
                if (currencyChanged && platformAuthenticated && !inAccountSubPage) {
                    render()
                }
            }
        }

        override fun onTick(symbol: String, quote: Double, epoch: Long) {
            runOnUiThread {
                val wasFeedOffline = !marketFeedConnected
                latestPrices[symbol] = quote
                marketFeedConnected = true
                connectionService?.orderBlocks?.get(symbol)?.let { orderBlocks[symbol] = it }
                if (selectedTab == "Home") {
                    if (wasFeedOffline) {
                        render()
                    } else {
                        updateIndexCardLive(symbol)
                    }
                }
            }
        }

        override fun onCandles(symbol: String, candles: List<DerivApiClient.Candle>) {
            runOnUiThread {
                val hadNoCandles = candlesByIndex[symbol].isNullOrEmpty()
                candlesByIndex[symbol] = candles
                marketFeedConnected = true
                syncFromService()
                if (selectedTab == "Home") {
                    if (hadNoCandles) {
                        render()
                    } else {
                        updateIndexCardLive(symbol)
                    }
                }
            }
        }

        override fun onMarketDataError(symbol: String, message: String) {
            runOnUiThread {
                val isTransientRetry = message.contains("retrying", ignoreCase = true) ||
                    message.contains("520") ||
                    message.contains("timeout", ignoreCase = true) ||
                    message.contains("timed out", ignoreCase = true) ||
                    message.contains("invalid symbol", ignoreCase = true)
                if (isActivityVisible && !isTransientRetry) {
                    toast("${displayIndexName(symbol)}: $message")
                }
            }
        }

        override fun onError(message: String) {
            runOnUiThread {
                val isTransientRetry = message.contains("retrying", ignoreCase = true) ||
                    message.contains("reconnect", ignoreCase = true) ||
                    message.contains("520") ||
                    message.contains("timeout", ignoreCase = true) ||
                    message.contains("timed out", ignoreCase = true)
                if (isActivityVisible && !isTransientRetry) {
                    toast(message)
                }
            }
        }

        override fun onTradeData(json: JSONObject) {
            runOnUiThread {
                loadNotifications()
                syncFromService()

                val newTradeSignature = tradeListSignature()
                val newRunningSignature = runningTradeSignature()
                if (selectedTab == "Trade") {
                    // Rebuild only when the actual running/history list changes.
                    // Live P/L updates must not recreate the ScrollView.
                    if (lastRenderedTradeSignature != newTradeSignature) {
                        render()
                    } else {
                        updateTradeTabLive()
                    }
                } else if (selectedTab == "Home") {
                    if (lastRenderedRunningSignature != newRunningSignature) {
                        lastRenderedRunningSignature = newRunningSignature
                        render()
                    } else {
                        updateHomeAccountSummary()
                    }
                }
            }
        }

        override fun onDisconnected() {
            runOnUiThread {
                accountConnected = false
                accountLabel = "Disconnected"
                if (platformAuthenticated && !inAccountSubPage) {
                    render()
                }
            }
        }
        }
            // =========================================================================
    // PLATFORM AUTHENTICATION (USER, INVESTOR, TRADER, ADMIN)
    // =========================================================================
    private fun verifyPlatformSession() {
        showLoadingScreen("Verifying account session...")
        platformRequest("profile") { result ->
            if (result.optBoolean("ok")) {
                val user = result.optJSONObject("user") ?: JSONObject()
                platformUser = user
                platformUserName = user.optString("full_name", "")
                platformUserRole = user.optString("role", "user").lowercase(Locale.US)
                platformAuthenticated = true
                fetchActiveDevices(true)
                bindDerivService()
                val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
                val tokenKey = if (savedMode == "REAL") "real_token" else "demo_token"
                val hasSavedDerivToken = oauthPrefs.getString(tokenKey, "").orEmpty().isNotBlank()

                platformPrefs.edit().putString("cached_user", user.toString()).apply()
                when (platformUserRole) {
                    "admin" -> {
                        if (hasSavedDerivToken) {
                            selectedTab = "Home"
                            render()
                        } else {
                            showDerivRequiredScreen()
                        }
                    }
                    "investor", "trader" -> {
                        if (hasSavedDerivToken) {
                            selectedTab = "Trade"
                            render()
                        } else {
                            showInvestorDerivScreen()
                        }
                    }
                    else -> openUserProfile()
                }
            } else {
                val msg = result.optString("message", "")
                val explicitlyInvalid = msg.contains("invalid token", true) ||
                    msg.contains("session expired", true) ||
                    msg.contains("unauthorized", true)

                val cachedUserRaw = platformPrefs.getString("cached_user", "").orEmpty()
                if (!explicitlyInvalid && cachedUserRaw.isNotBlank()) {
                    val user = try { JSONObject(cachedUserRaw) } catch (_: Exception) { JSONObject() }
                    platformUser = user
                    platformUserName = user.optString("full_name", "")
                    platformUserRole = user.optString("role", "user").lowercase(Locale.US)
                    platformAuthenticated = true
                fetchActiveDevices(true)
                    bindDerivService()
                    selectedTab = if (platformUserRole == "investor" || platformUserRole == "trader") "Trade" else "Home"
                    render()
                } else {
                    platformToken = ""
                    platformPrefs.edit().remove("token").remove("cached_user").apply()
                    settingsPrefs.edit().remove("platform_user_role").remove("investor_plan_code").remove("investor_plan_status").apply()
                    showPlatformAuthScreen(false, msg.ifBlank { "Please sign in." })
                }
            }
        }
    }

    private fun showLoadingScreen(message: String) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(pageColor)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "VOLATILITIES INDICATOR"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = message
            textSize = 14f
            setTextColor(cyan)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(20))
        })
        root.addView(actionButton("RETRY SESSION", true) { verifyPlatformSession() })
        root.addView(space(8))
        root.addView(actionButton("GO TO LOGIN", false) { showPlatformAuthScreen(false, "") })
        setContentView(root)
    }

    private fun showPlatformAuthScreen(registerMode: Boolean, statusMessage: String) {
        val scroll = ScrollView(this).apply { setBackgroundColor(pageColor) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.volatilities_indicator_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        root.addView(logo, LinearLayout.LayoutParams(dp(110), dp(110)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        root.addView(TextView(this).apply {
            text = "VOLATILITIES INDICATOR"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(16))
        })

        val panel = card()
        panel.addView(TextView(this).apply {
            text = if (registerMode) "CREATE ACCOUNT" else "ACCOUNT LOGIN"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            gravity = Gravity.CENTER
        })
        val status = TextView(this).apply {
            text = statusMessage
            textSize = 13f
            setTextColor(cyan)
            setPadding(0, dp(6), 0, dp(10))
        }
        panel.addView(status)
        var firstInput: EditText? = null
        var surnameInput: EditText? = null
        var phoneInput: EditText? = null
        var confirmInput: EditText? = null

        if (registerMode) {
            panel.addView(TextView(this).apply {
                text = "SELECT ACCOUNT TYPE"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, dp(4), 0, dp(6))
            })
            val roleChoices = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
            val userChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "USER — Standard platform account"
                textSize = 14f
                setTextColor(Color.WHITE)
                isChecked = selectedRegistrationRole == "user"
            }
            val investorChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "INVESTOR — Deriv trading account"
                textSize = 14f
                setTextColor(Color.WHITE)
                isChecked = selectedRegistrationRole == "investor"
            }
            val traderChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "TRADER — Deriv account (Unlimited days, trades & profit)"
                textSize = 14f
                setTextColor(Color.WHITE)
                isChecked = selectedRegistrationRole == "trader"
            }
            roleChoices.addView(userChoice)
            roleChoices.addView(investorChoice)
            roleChoices.addView(traderChoice)
            roleChoices.setOnCheckedChangeListener { _, checkedId ->
                selectedRegistrationRole = when (checkedId) {
                    investorChoice.id -> "investor"
                    traderChoice.id -> "trader"
                    else -> "user"
                }
            }
            panel.addView(roleChoices)
            panel.addView(space(8))

            firstInput = authInput("First name", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME)
            surnameInput = authInput("Surname", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PERSON_NAME)
            phoneInput = authInput("Contact number", InputType.TYPE_CLASS_PHONE)
            panel.addView(firstInput); panel.addView(space(8))
            panel.addView(surnameInput); panel.addView(space(8))
            panel.addView(phoneInput); panel.addView(space(8))
        }

        val emailInput = authInput("Email address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val passInput = authInput("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        panel.addView(emailInput); panel.addView(space(8))
        panel.addView(passInput); panel.addView(space(8))

        if (registerMode) {
            confirmInput = authInput("Confirm password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
            panel.addView(confirmInput); panel.addView(space(10))
        }

        var authInFlight = false
        panel.addView(actionButton(if (registerMode) "REGISTER" else "LOGIN", true) {
            if (authInFlight) return@actionButton
            val emailVal = emailInput.text.toString().trim()
            val passVal = passInput.text.toString()
            if (emailVal.isBlank() || passVal.isBlank()) {
                status.text = "Please enter your email and password."
                return@actionButton
            }
            val fields = HashMap(mapOf("email" to emailVal, "password" to passVal))
            if (registerMode) {
                fields["role"] = selectedRegistrationRole
                fields["first_name"] = firstInput?.text?.toString()?.trim().orEmpty()
                fields["surname"] = surnameInput?.text?.toString()?.trim().orEmpty()
                fields["phone"] = phoneInput?.text?.toString()?.trim().orEmpty()
                fields["password_confirm"] = confirmInput?.text?.toString().orEmpty()
            }
            authInFlight = true
            status.text = if (registerMode) "Submitting application..." else "Signing in..."
            platformRequest(if (registerMode) "register" else "login", fields) { result ->
                authInFlight = false
                if (!result.optBoolean("ok")) {
                    status.text = result.optString("message", "Authentication failed.")
                    return@platformRequest
                }
                if (registerMode) {
                    showPlatformAuthScreen(false, result.optString("message", "Application submitted. Sign in after approval."))
                    return@platformRequest
                }
                val token = result.optString("token", "")
                val user = result.optJSONObject("user") ?: JSONObject()
                if (token.isBlank()) {
                    status.text = "Login did not return a valid session."
                    return@platformRequest
                }
                platformToken = token
                platformPrefs.edit().putString("token", token).apply()
                platformUser = user
                platformUserName = user.optString("full_name", "")
                platformUserRole = user.optString("role", "user").lowercase(Locale.US)
                platformAuthenticated = true
                fetchActiveDevices(true)
                bindDerivService()

                when (platformUserRole) {
                    "admin" -> showDerivRequiredScreen()
                    "investor", "trader" -> showInvestorDerivScreen()
                    else -> openUserProfile()
                }
            }
        })
        panel.addView(TextView(this).apply {
            text = if (registerMode) "Already have an account? Login" else "New user? Register here"
            textSize = 15f
            setTextColor(green)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(6))
            setOnClickListener { showPlatformAuthScreen(!registerMode, "") }
        })

        root.addView(panel)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun submitPlatformAuth(action: String, fields: Map<String, String>, status: TextView) {
        platformRequest(action, fields) { result ->
            if (!result.optBoolean("ok")) {
                status.text = result.optString("message", "Authentication failed.")
                return@platformRequest
            }
            if (action == "register") {
                showPlatformAuthScreen(false, result.optString("message", "Application submitted. Sign in after approval."))
                return@platformRequest
            }
            val token = result.optString("token", "")
            val user = result.optJSONObject("user") ?: JSONObject()
            if (token.isBlank()) {
                status.text = "Login did not return a valid session."
                return@platformRequest
            }
            platformToken = token
            platformPrefs.edit().putString("token", token).apply()
            platformUser = user
            platformUserName = user.optString("full_name", "")
            platformUserRole = user.optString("role", "user").lowercase(Locale.US)
            platformAuthenticated = true
                fetchActiveDevices(true)
            bindDerivService()
            connectionService?.updatePlatformPolicy(
                role = platformUserRole,
                planCode = user.optString("investor_plan", ""),
                planStatus = user.optString("investor_plan_status", "")
            )

            when (platformUserRole) {
                "admin" -> showDerivRequiredScreen()
                "investor", "trader" -> showInvestorDerivScreen()
                else -> openUserProfile()
            }
        }
    }

    private fun signOutPlatform() {
        if (platformToken.isNotBlank()) {
            engineRequest("remove_device", mapOf("device_id" to currentDeviceId())) { }
        }
        platformRequest("logout") { }
        platformAuthenticated = false
        platformToken = ""
        platformUser = JSONObject()
        platformUserName = ""
        platformUserRole = "user"
        platformPrefs.edit().remove("token").remove("cached_user").apply()
                    settingsPrefs.edit().remove("platform_user_role").remove("investor_plan_code").remove("investor_plan_status").apply()
        oauthPrefs.edit().remove("real_token").remove("demo_token").remove("pkce_verifier").remove("oauth_state").remove("selected_deriv_account_id").remove("saved_accounts_json").remove("deriv_owner_user_id").apply()

        accountConnected = false
        accountLabel = "Not connected"
        balanceLabel = "Balance unavailable"
        availableBalance = 0.0
        dailyCapital = 0.0
        tradingDayKey = ""
        positions.clear()
        orderBlocks.clear()
        inAccountSubPage = false
        activeScrollView = null

        connectionService?.setPlatformUser("")
        showPlatformAuthScreen(false, "Signed out.")
    }
        private fun showDerivRequiredScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(pageColor)
        }
        val panel = card()
        panel.addView(TextView(this).apply {
            text = "CONNECT DERIV ACCOUNT"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(green)
        })
        panel.addView(TextView(this).apply {
            text = "Connect your Deriv DEMO or REAL account to monitor live ticks, dual 6-stage setups, and automated trades."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ink)
            setPadding(0, dp(14), 0, dp(16))
        })
        panel.addView(actionButton("CONNECT DERIV ACCOUNT", true) { showAccountModeDialog() })
        panel.addView(space(8))
        panel.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        root.addView(panel)
        setContentView(root)
    }

    private fun showInvestorDerivScreen() {
        val isTrader = platformUserRole == "trader"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(pageColor)
        }
        val panel = card()
        panel.addView(TextView(this).apply {
            text = if (isTrader) "TRADER ACCOUNT APPROVED" else "INVESTOR ACCOUNT APPROVED"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(green)
        })
        panel.addView(TextView(this).apply {
            text = if (isTrader) {
                "Welcome${if (platformUserName.isNotBlank()) ", $platformUserName" else ""}. Continue to Deriv to connect your trading account with unlimited days, unlimited trades, and unlimited monthly profit."
            } else {
                "Welcome${if (platformUserName.isNotBlank()) ", $platformUserName" else ""}. Continue to Deriv to register a free account or log in to your existing account. After successful Deriv login, you will enter the Investor trading area."
            }
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ink)
            setPadding(0, dp(14), 0, dp(16))
        })
        panel.addView(actionButton("REGISTER / LOGIN WITH DERIV", true) { showAccountModeDialog() })
        panel.addView(space(8))
        panel.addView(actionButton("CONTINUE WITHOUT DERIV", false) {
            selectedTab = "Trade"
            activeScrollView = null
            render()
        })
        panel.addView(space(8))
        panel.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        root.addView(panel)
        setContentView(root)
    }

    private fun saveLinkedDerivAccount(accountId: String, mode: String, currency: String, token: String) {
        if (accountId.isBlank() || token.isBlank()) return
        try {
            val raw = oauthPrefs.getString("saved_accounts_json", "[]").orEmpty()
            val arr = JSONArray(raw)
            val next = JSONArray()
            next.put(JSONObject()
                .put("account_id", accountId)
                .put("account_type", mode.uppercase(Locale.US))
                .put("currency", currency.uppercase(Locale.US).ifBlank { "USD" })
                .put("token", token))
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (!item.optString("account_id").equals(accountId, ignoreCase = true)) {
                    next.put(item)
                }
            }
            oauthPrefs.edit().putString("saved_accounts_json", next.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun getSavedDerivAccounts(): List<JSONObject> {
        val list = mutableListOf<JSONObject>()
        try {
            val arr = JSONArray(oauthPrefs.getString("saved_accounts_json", "[]").orEmpty())
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(it) }
            }
        } catch (_: Exception) {}
        return list
    }

        private fun showAccountModeDialog() {
        val options = arrayOf("DEMO Account (Deriv OAuth)", "REAL Account (Deriv OAuth)")
        AlertDialog.Builder(this)
            .setTitle("Select Deriv Account Mode")
            .setItems(options) { _, which ->
                startDerivOAuth(if (which == 0) "DEMO" else "REAL")
            }
            .setNegativeButton("Cancel", null)
            .show()
        }
        
    private fun showAddAccountDialog() {
        val options = arrayOf(
            "Sign in to Another Deriv Account (REAL — BTC / ZAR / USD)",
            "Sign in to Another Deriv Account (DEMO)",
            "Paste Deriv Access Token Directly"
        )
        AlertDialog.Builder(this)
            .setTitle("Add Another Deriv Account")
            .setItems(options) { _, which ->
                when (which) {
                    0, 1 -> {
                        val mode = if (which == 0) "REAL" else "DEMO"
                        oauthPrefs.edit()
                            .remove("selected_deriv_account_id")
                            .putBoolean("force_oauth_login_prompt", true)
                            .apply()
                        toast("On Deriv's page, tap 'Switch account' or sign in to your BTC / ZAR account.")
                        startDerivOAuth(mode)
                    }
                    2 -> showPasteTokenDialog()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPasteTokenDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }
        val tokenInput = authInput("Paste Deriv OAuth Access Token", android.text.InputType.TYPE_CLASS_TEXT)
        box.addView(tokenInput)
        box.addView(space(10))
        val modeSpinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("REAL", "DEMO"))
        }
        box.addView(modeSpinner)

        AlertDialog.Builder(this)
            .setTitle("Add Account by Access Token")
            .setView(box)
            .setPositiveButton("Connect") { _, _ ->
                val tok = tokenInput.text.toString().trim()
                val mode = modeSpinner.selectedItem?.toString() ?: "REAL"
                if (tok.isNotBlank()) {
                    val key = if (mode == "REAL") "real_token" else "demo_token"
                    oauthPrefs.edit()
                        .putString("oauth_mode", mode)
                        .putString(key, tok)
                        .remove("selected_deriv_account_id")
                        .putBoolean("deriv_manual_disconnect", false)
                        .apply()
                    connectionService?.switchExecutionMode(mode, forceReload = true, targetAccountId = "")
                    connectionService?.client?.connectWithAccessToken(tok, mode, null)
                    toast("Connecting $mode account...")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startDerivOAuth(mode: String) {
        val svc = connectionService
        if (svc == null) {
            toast("Service is initializing. Please try again.")
            return
        }
        val normalizedMode = if (mode.equals("REAL", true)) "REAL" else "DEMO"
        val verifierBytes = ByteArray(32)
        SecureRandom().nextBytes(verifierBytes)
        val verifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val challengeDigest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        val challenge = Base64.encodeToString(challengeDigest, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val state = "android-" + UUID.randomUUID().toString()
        val forceLoginPrompt = oauthPrefs.getBoolean("force_oauth_login_prompt", false)

        oauthPrefs.edit()
            .putString("oauth_mode", normalizedMode)
            .putBoolean("deriv_manual_disconnect", false)
            .putString("pkce_verifier", verifier)
            .putString("oauth_state", state)
            .remove("force_oauth_login_prompt")
            .apply()
        svc.switchExecutionMode(normalizedMode)

        val uriBuilder = Uri.parse(DerivApiClient.OAUTH_AUTH_URL).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", DerivApiClient.clientId(normalizedMode))
            .appendQueryParameter("redirect_uri", DerivApiClient.OAUTH_REDIRECT_URI)
            .appendQueryParameter("scope", DerivApiClient.OAUTH_SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
        if (forceLoginPrompt) {
            uriBuilder.appendQueryParameter("prompt", "login")
        }
        startActivity(Intent(Intent.ACTION_VIEW, uriBuilder.build()))
    }

    private fun handleOAuthCallback(uri: Uri?) {
        if (uri == null || uri.scheme != "volatilitiesindicator" || uri.host != "oauth-callback") return
        val svc = connectionService
        if (svc == null) { pendingOAuthUri = uri; return }
        val returnedState = uri.getQueryParameter("state").orEmpty()
        val savedState = oauthPrefs.getString("oauth_state", "").orEmpty()
        if (savedState.isBlank() || returnedState != savedState) {
            toast("Deriv OAuth callback state did not match. Please try connecting again.")
            return
        }
        val mode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        val code = uri.getQueryParameter("code").orEmpty()
        val verifier = oauthPrefs.getString("pkce_verifier", "").orEmpty()
        if (code.isBlank() || verifier.isBlank()) {
            toast("Deriv OAuth callback did not include an authorization code.")
            return
}
val body = FormBody.Builder()
.add("grant_type", "authorization_code")
.add("client_id", DerivApiClient.clientId(mode))
.add("code", code)
.add("redirect_uri", DerivApiClient.OAUTH_REDIRECT_URI)
.add("code_verifier", verifier)
.build()
val req = Request.Builder().url(DerivApiClient.OAUTH_TOKEN_URL).post(body).build()
toast("Completing Deriv $mode authorization...")
httpClient.newCall(req).enqueue(object : Callback {
override fun onFailure(call: Call, e: IOException) {
runOnUiThread { toast("Deriv token exchange failed: ${e.message ?: "network error"}") }
}
override fun onResponse(call: Call, response: Response) {
val raw = response.use { it.body?.string().orEmpty() }
runOnUiThread {
val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
val accessToken = json.optString("access_token", "").trim()
if (accessToken.isBlank()) {
toast(json.optString("error_description", "Deriv OAuth token exchange failed."))
return@runOnUiThread
}
oauthPrefs.edit()
.putString("oauth_mode", mode)
.putString(if (mode == "REAL") "real_token" else "demo_token", accessToken)
.remove("pkce_verifier")
.remove("oauth_state")
.putBoolean("deriv_manual_disconnect", false)
.apply()
val selectedAcctId = oauthPrefs.getString("selected_deriv_account_id", null)
svc.switchExecutionMode(mode, forceReload = true, targetAccountId = selectedAcctId ?: "")
svc.client.connectWithAccessToken(accessToken, mode, selectedAcctId)
selectedTab = if (platformUserRole == "investor" || platformUserRole == "trader") "Trade" else "Home"
activeScrollView = null
render()
}
}
})
    }
    // =========================================================================
    // MAIN SHELL, TOP HEADER BAR & BOTTOM NAVIGATION
    // =========================================================================
    private fun render() {
        val isClientTrader = platformUserRole == "investor" || platformUserRole == "trader"
        if (isClientTrader && selectedTab !in listOf("Trade", "Accounts", "Profile")) {
            selectedTab = "Trade"
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageColor)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(10))
            setBackgroundColor(pageColor)
        }
        topBar.addView(TextView(this).apply {
            text = selectedTab.uppercase(Locale.US)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cyan)
        }, LinearLayout.LayoutParams(0, -2, 1f))

        val refreshBtn = TextView(this).apply {
            text = "↻ REFRESH"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(green)
            background = rounded(cardColor, lineColor, 20)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                connectionService?.client?.refreshHistoricalCandles()
                indexes.forEach { sym -> connectionService?.onManualRefreshM15(sym) }
                syncFromService()
                render()
                toast("Market candles & dual setups refreshed.")
            }
        }
        topBar.addView(refreshBtn)
        topBar.addView(spaceWidth(8))

        loadNotifications()
        val unreadCount = notifications.count { !it.optBoolean("read", false) }
        val bellBtn = TextView(this).apply {
            text = if (unreadCount > 0) "🔔 $unreadCount" else "🔔"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cyan)
            background = rounded(if (darkInterface) Color.BLACK else Color.WHITE, lineColor, 20)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener {
                loadNotifications()
                showNotificationsDialog()
            }
        }
        topBar.addView(bellBtn)
        root.addView(topBar)

        val prevScrollY = if (renderedTab == selectedTab) activeScrollView?.scrollY ?: 0 else 0
        val scroll = ScrollView(this).apply { isFillViewport = true }
        activeScrollView = scroll
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(24))
        }

        when (selectedTab) {
            "Home" -> showHome(body)
            "Trade" -> showTrade(body)
            "Accounts" -> showAccounts(body)
            "Profile" -> showInvestorProfile(body)
            "Settings" -> showSettings(body)
            else -> showHome(body)
        }

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(bottomNavigation())
        setContentView(root)
        renderedTab = selectedTab
        if (prevScrollY > 0) {
            scroll.post { scroll.scrollTo(0, prevScrollY) }
        }
    }

    private fun bottomNavigation(): LinearLayout {
        val isClientTrader = platformUserRole == "investor" || platformUserRole == "trader"
        val tabs = if (isClientTrader) listOf("Trade", "Accounts", "Profile") else listOf("Home", "Trade", "Accounts", "Settings")
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(if (darkInterface) Color.rgb(0, 7, 5) else Color.WHITE)
            setPadding(dp(4), dp(8), dp(4), dp(10))
        }
        tabs.forEach { tab ->
            val active = selectedTab == tab
            nav.addView(TextView(this).apply {
                text = tab
                textSize = 12f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (active) green else cyan)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setOnClickListener {
                    if (selectedTab != tab) activeScrollView = null
                    selectedTab = tab
                    renderedTab = ""
                    render()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        return nav
    }
        private fun showHome(body: LinearLayout) {
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }
        brandRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.volatilities_indicator_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(58), dp(58)))
        brandRow.addView(spaceWidth(12))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(text("VOLATILITIES", 19f, green, true))
        titleCol.addView(text("INDICATOR", 19f, green, true))
        titleCol.addView(text("Dual-sided SMC market monitor", 13f, green))
        brandRow.addView(titleCol)
        body.addView(brandRow)

        val feedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }
        feedRow.addView(text("DERIV MARKET FEED", 12f, green, true), LinearLayout.LayoutParams(0, -2, 1f))
        val feedLive = marketFeedConnected || latestPrices.values.any { it > 0.0 }
        feedRow.addView(pill(if (feedLive) "LIVE" else "CONNECTING", feedLive))
        body.addView(feedRow)

        body.addView(autoTradeButton())
        body.addView(space(10))

        val acctCard = card()
        acctCard.addView(text("TRADING ACCOUNT", 12f, green, true))
        acctCard.addView(space(4))
        acctCard.addView(text(accountLabel, 17f, if (darkInterface) Color.WHITE else Color.rgb(244, 67, 54), true))
        val isReal = executionMode.equals("REAL", true)
        acctCard.addView(text("Account mode: $executionMode", 12f, if (isReal) green else yellow, true))

        val balView = text(balanceLabel, 13f, blue)
        homeBalanceView = balView
        acctCard.addView(balView)

        val plSummary = text("", 12f, green, true)
        homePlSummaryView = plSummary
        acctCard.addView(plSummary)
        updateHomeAccountSummary()

        acctCard.addView(text(if (accountConnected) "ACCOUNT CONNECTED ($executionMode)" else "ACCOUNT NOT CONNECTED", 12f, if (accountConnected) green else red, true))
        acctCard.addView(space(10))
        acctCard.addView(actionButton(if (accountConnected) "SWITCH / RECONNECT DERIV" else "CONNECT DERIV ACCOUNT", true) {
            showAccountModeDialog()
        })
        body.addView(acctCard)

        body.addView(space(12))
        body.addView(text("INDEX MONITOR", 16f, green, true))
        body.addView(text("Live Deriv prices & dual Bullish/Bearish SMC pipelines.", 12f, if (darkInterface) Color.WHITE else muted))
        body.addView(space(8))

        livePriceViews.clear()
        auditViews.clear()
        decisionViews.clear()
        qualificationViews.clear()
        checklistContainers.clear()
        chartViews.clear()

        indexes.forEach { symbol ->
            val idxCard = card()
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(text(displayIndexName(symbol), 15f, indexColor(symbol), true), LinearLayout.LayoutParams(0, -2, 1f))
            val priceView = text("--", 20f, blue, true)
            livePriceViews[symbol] = priceView
            topRow.addView(priceView)
            idxCard.addView(topRow)

            val auditView = text("", 10.5f, cyan)
            auditViews[symbol] = auditView
            idxCard.addView(auditView)

            val levels = dailyLevels[symbol]
            if (levels != null) {
                idxCard.addView(space(4))
                idxCard.addView(text("PREVIOUS DAY HIGH: ${formatPrice(symbol, levels.first)}", 11f, green, true))
                idxCard.addView(text("PREVIOUS DAY LOW: ${formatPrice(symbol, levels.second)}", 11f, red, true))
            }

            idxCard.addView(divider())
            idxCard.addView(text("MASTER DECISION:", 11f, ink, true))
            val decView = text("WAITING FOR BULLISH / BEARISH H1 LIQUIDITY SWEEP", 12f, green, true)
            decisionViews[symbol] = decView
            idxCard.addView(decView)

            val qualView = text("", 11f, green, true)
            qualificationViews[symbol] = qualView
            idxCard.addView(qualView)

            val chkBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            checklistContainers[symbol] = chkBox
            idxCard.addView(chkBox)

            val activeTf = chartTimeframes[symbol] ?: "H1"
            val chartView = SmcCandleChartView(this, symbol).apply {
                visibility = if (activeTf == "HIDE") View.GONE else View.VISIBLE
            }
            chartViews[symbol] = chartView

            val tfRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(4))
            }
            val btnH1 = TextView(this).apply {
                text = "H1 CHART"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }
            val btnM15 = TextView(this).apply {
                text = "15M CHART"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }
            val btnHide = TextView(this).apply {
                text = "HIDE"
                textSize = 10.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }

            fun styleChartButtons(selected: String) {
                listOf("H1" to btnH1, "15M" to btnM15, "HIDE" to btnHide).forEach { (mode, btn) ->
                    val on = selected == mode
                    btn.setTextColor(if (on) Color.BLACK else cyan)
                    btn.background = rounded(if (on) green else Color.TRANSPARENT, lineColor, 8)
                }
            }
            styleChartButtons(activeTf)

            btnH1.setOnClickListener {
                chartTimeframes[symbol] = "H1"
                styleChartButtons("H1")
                chartView.visibility = View.VISIBLE
                chartView.invalidate()
            }
            btnM15.setOnClickListener {
                chartTimeframes[symbol] = "15M"
                styleChartButtons("15M")
                chartView.visibility = View.VISIBLE
                chartView.invalidate()
            }
            btnHide.setOnClickListener {
                chartTimeframes[symbol] = "HIDE"
                styleChartButtons("HIDE")
                chartView.visibility = View.GONE
            }

            tfRow.addView(btnH1)
            tfRow.addView(spaceWidth(6))
            tfRow.addView(btnM15)
            tfRow.addView(spaceWidth(6))
            tfRow.addView(btnHide)
            idxCard.addView(tfRow)
            idxCard.addView(chartView, LinearLayout.LayoutParams(-1, dp(235)).apply {
                topMargin = dp(4)
            })

            val legendRow = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            legendRow.addView(text("${displayIndexName(symbol)} · DUAL STRUCTURE MARKINGS", 11f, cyan, true))
            val keysRow1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, 0)
            }
            keysRow1.addView(text("■ Orange: Pipeline Liquidity Sweep", 10.5f, Color.rgb(255, 152, 0), true), LinearLayout.LayoutParams(0, -2, 1f))
            keysRow1.addView(text("■ Blue: Pipeline H1 CHoCH", 10.5f, Color.rgb(33, 150, 243), true), LinearLayout.LayoutParams(0, -2, 1f))
            val keysRow2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, 0)
            }
            keysRow2.addView(text("■ Green Zone: Pipeline Bullish 1H OB", 10.5f, Color.rgb(0, 200, 83), true), LinearLayout.LayoutParams(0, -2, 1f))
            keysRow2.addView(text("■ Red Zone: Pipeline Bearish 1H OB", 10.5f, Color.rgb(244, 67, 54), true), LinearLayout.LayoutParams(0, -2, 1f))
            val keysRow3 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(2), 0, 0)
            }
            keysRow3.addView(text("■ Pink Zone: Identified 15M OB", 10.5f, Color.rgb(255, 64, 170), true), LinearLayout.LayoutParams(0, -2, 1f))
            keysRow3.addView(text("15M OB ▲ Bullish · ▼ Bearish", 10.5f, Color.rgb(255, 64, 170), true), LinearLayout.LayoutParams(0, -2, 1f))
            legendRow.addView(keysRow1)
            legendRow.addView(keysRow2)
            legendRow.addView(keysRow3)
            idxCard.addView(legendRow)

            body.addView(idxCard)
            updateIndexCardLive(symbol, forceHeavy = true)
        }
        body.addView(space(10))
        val dlCard = card()
        dlCard.addView(text("DOWNLOAD ANDROID APP", 13f, green, true))
        dlCard.addView(text("Install or share the latest Volatilities Indicator APK.", 12f, muted))
        dlCard.addView(space(8))
        dlCard.addView(actionButton("⬇ DOWNLOAD ANDROID APP", true) {
            val apkUri = Uri.parse("https://" + "volatilitiesindicator.org.za/volatilities-indicator-release.apk")
            startActivity(Intent(Intent.ACTION_VIEW, apkUri))
        })
        body.addView(dlCard)
    }

    private fun updateHomeAccountSummary() {
        homeBalanceView?.text = balanceLabel
        val openPl = positions.values.filter { it.status == "OPEN" || it.status == "CLOSING" }.sumOf { it.profit }
        val closedPl = positions.values.filter { it.status == "CLOSED" }.sumOf { it.profit }
        val totalPl = openPl + closedPl
        val plLines = listOf(
            "OPEN TRADE P/L: ${formatSignedMoney(openPl)}" to openPl,
            "CLOSED TRADE P/L: ${formatSignedMoney(closedPl)}" to closedPl,
            "TOTAL TRADE P/L: ${formatSignedMoney(totalPl)}" to totalPl
        )
        val plSummary = android.text.SpannableStringBuilder()
        plLines.forEachIndexed { index, (line, value) ->
            if (index > 0) plSummary.append("\n")
            val start = plSummary.length
            plSummary.append(line)
            val plLineColor = when {
                value < 0.0 -> red
                value > 0.0 -> green
                else -> muted
            }
            plSummary.setSpan(
                android.text.style.ForegroundColorSpan(plLineColor),
                start,
                plSummary.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        homePlSummaryView?.text = plSummary
    }
    private fun updateIndexCardLive(symbol: String, forceHeavy: Boolean = false) {
        val price = latestPrices[symbol]
        val priceText = if (price != null && price > 0.0) formatPrice(symbol, price) else "--"
        livePriceViews[symbol]?.let { if (it.text.toString() != priceText) it.text = priceText }

        // Scrolling fix: ticks update only the price text. The audit line,
        // checklist views and chart are heavy work, so they run at most
        // once every 750 ms per symbol, and the checklist is rebuilt only
        // when its signature actually changes.
        val nowMs = System.currentTimeMillis()
        if (!forceHeavy && nowMs - (lastIndexHeavyUpdateMs[symbol] ?: 0L) < 750L) return
        lastIndexHeavyUpdateMs[symbol] = nowMs

        val svc = connectionService
        fun hasQualifyingFvg(ob: OrderBlockState?): Boolean {
            if (ob == null || ob.invalidated || ob.consumed) return false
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
        val bullOb = svc?.bullishOrderBlocks?.get(symbol)?.takeIf { hasQualifyingFvg(it) }
        val bearOb = svc?.bearishOrderBlocks?.get(symbol)?.takeIf { hasQualifyingFvg(it) }
        val runningPos = positions.values.firstOrNull {
            it.symbol == symbol && it.status != "CLOSED" && !it.status.startsWith("ERROR")
        }

        // Keep each pipeline internally consistent: when a primary OB exists,
        // show that OB's own sweep and CHoCH. Do not mix in a newer waiting
        // sweep, which previously produced "CHoCH 0.000".
        val bullSweepLvl = if (bullOb?.setupMode == "OB_TO_OB") 0.0 else bullOb?.h1SweepPrice?.takeIf { it > 0.0 }
            ?: (svc?.bullishSweepLevel?.get(symbol) ?: 0.0)
        val bullSweepEp = if (bullOb?.setupMode == "OB_TO_OB") 0L else bullOb?.h1SweepEpoch?.takeIf { it > 0L }
            ?: (svc?.bullishSweepTime?.get(symbol) ?: 0L)
        val bullChochLvl = if (bullOb?.setupMode == "OB_TO_OB") 0.0 else bullOb?.h1ChochPrice?.takeIf { it > 0.0 }
            ?: (svc?.bullishChochLevel?.get(symbol) ?: 0.0)
        val bullChochEp = if (bullOb?.setupMode == "OB_TO_OB") 0L else bullOb?.h1ChochEpoch?.takeIf { it > 0L }
            ?: (svc?.bullishChochTime?.get(symbol) ?: 0L)

        val bearSweepLvl = if (bearOb?.setupMode == "OB_TO_OB") 0.0 else bearOb?.h1SweepPrice?.takeIf { it > 0.0 }
            ?: (svc?.bearishSweepLevel?.get(symbol) ?: 0.0)
        val bearSweepEp = if (bearOb?.setupMode == "OB_TO_OB") 0L else bearOb?.h1SweepEpoch?.takeIf { it > 0L }
            ?: (svc?.bearishSweepTime?.get(symbol) ?: 0L)
        val bearChochLvl = if (bearOb?.setupMode == "OB_TO_OB") 0.0 else bearOb?.h1ChochPrice?.takeIf { it > 0.0 }
            ?: (svc?.bearishChochLevel?.get(symbol) ?: 0.0)
        val bearChochEp = if (bearOb?.setupMode == "OB_TO_OB") 0L else bearOb?.h1ChochEpoch?.takeIf { it > 0L }
            ?: (svc?.bearishChochTime?.get(symbol) ?: 0L)

        val bullRunning = runningPos?.direction == "RISE"
        val bearRunning = runningPos?.direction == "FALL"

        val nowSec = nowMs / 1000L
        fun h1TouchEnd(ob: OrderBlockState?): Long {
            return if (ob != null && ob.touchedEpoch > 0L) {
                (ob.touchedEpoch / 3600L) * 3600L + 3600L
            } else 0L
        }
        fun pinkDeadline(ob: OrderBlockState?): Long {
            if (ob == null) return 0L
            return if (ob.entryObDeadlineEpoch > 0L) {
                ob.entryObDeadlineEpoch
            } else {
                ob.entryObIdentifiedEpoch + 180L * 60L
            }
        }
        fun hasM15Ob(ob: OrderBlockState?): Boolean {
            val h1End = h1TouchEnd(ob)
            return ob != null && ob.touched && h1End > 0L && !ob.h1ObRearmRequired &&
                ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow &&
                ob.entryObEpoch >= (ob.touchedEpoch / 900L) * 900L &&
                ob.entryObIdentifiedEpoch == ob.entryObEpoch + 900L &&
                pinkDeadline(ob) >= ob.entryObIdentifiedEpoch &&
                ob.poiInducementPrice > 0.0 && ob.poiInducementEpoch > 0L
        }
        fun executionDeadline(ob: OrderBlockState?): Long {
            if (ob == null || ob.m15ConfirmationEpoch <= 0L) return 0L
            return ob.m15ConfirmationEpoch + 15L * 60L
        }
        fun executionMissed(ob: OrderBlockState?): Boolean =
            hasM15Ob(ob) && (ob?.m15ConfirmationEpoch ?: 0L) > 0L &&
                nowSec > executionDeadline(ob)
        fun executionReady(ob: OrderBlockState?): Boolean {
            if (ob == null || !hasM15Ob(ob)) return false
            val windowEnd = pinkDeadline(ob)
            val closeBeyondPink = if (ob.direction == "RISE") {
                ob.m15ConfirmationClose > ob.entryObHigh
            } else {
                ob.m15ConfirmationClose > 0.0 && ob.m15ConfirmationClose < ob.entryObLow
            }
            return ob.m15ObTouched && ob.m15ConfirmationEpoch > ob.entryObIdentifiedEpoch &&
                closeBeyondPink &&
                ob.m15ObTouchEpoch >= ob.entryObIdentifiedEpoch &&
                ob.m15ConfirmationEpoch == ob.m15ObTouchEpoch + 900L &&
                ob.m15ConfirmationEpoch <= windowEnd &&
                nowSec in ob.m15ConfirmationEpoch..executionDeadline(ob)
        }
        fun poiEpisodeActive(ob: OrderBlockState?): Boolean {
            if (ob == null || !ob.touched || ob.touchedEpoch <= 0L) return false
            if (!hasM15Ob(ob) && ob.m15ExpiredIdentifiedEpoch > 0L) return false
            if (hasM15Ob(ob)) {
                val activeUntil = if (ob.m15ConfirmationEpoch > 0L) {
                    executionDeadline(ob)
                } else {
                    pinkDeadline(ob)
                }
                if (nowSec <= activeUntil) return true
            }
            val touchHour = (ob.touchedEpoch / 3600L) * 3600L
            if (nowSec < touchHour + 3600L) return true
            val closed = (m15CandlesByIndex[symbol]?.takeIf { it.isNotEmpty() }
                ?: svc?.m15CandlesByIndex?.get(symbol)).orEmpty()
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
            if (quote > 0.0 && quote in ob.poiFvgLow..ob.poiFvgHigh) return true
            val latestReturn = closed.lastOrNull {
                it.epoch >= leaveSearchFrom && it.high >= ob.poiFvgLow && it.low <= ob.poiFvgHigh
            }
            return latestReturn != null &&
                nowSec < (latestReturn.epoch / 3600L) * 3600L + 3600L
        }
        fun poiMustLeaveFirst(ob: OrderBlockState?): Boolean {
            if (ob == null || !ob.touched || poiEpisodeActive(ob)) return false
            val quote = latestPrices[symbol] ?: 0.0
            if (quote > 0.0) return quote in ob.poiFvgLow..ob.poiFvgHigh
            val lastClosed = (m15CandlesByIndex[symbol]?.takeIf { it.isNotEmpty() }
                ?: svc?.m15CandlesByIndex?.get(symbol)).orEmpty()
                .sortedBy { it.epoch }
                .lastOrNull { it.epoch + 900L <= nowSec }
            return lastClosed != null && lastClosed.close in ob.poiFvgLow..ob.poiFvgHigh
        }
        fun stageText(ob: OrderBlockState): String {
            val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
            val pathWord = if (ob.setupMode == "OB_TO_OB") "OB-TO-OB " else ""
            return when {
                executionReady(ob) -> "STAGE 6 $pathWord$dirWord POI TRIGGER CONFIRMED · EXECUTION READY UNTIL ${formatDateTime(executionDeadline(ob))}"
                executionMissed(ob) -> "$pathWord$dirWord POI TRIGGER CONFIRMED · EXECUTION MISSED · RELEASED"
                hasM15Ob(ob) && ob.m15ConfirmationEpoch > 0L -> "$pathWord$dirWord POI TRIGGER CONFIRMED · EXECUTION NOT READY"
                hasM15Ob(ob) -> "STAGE 5 $pathWord$dirWord ${if (ob.entryObRelocated) "RELOCATED " else ""}PINK 15M OB IDENTIFIED · WAITING 15M TAP + CLOSE BEYOND PINK WITHIN 180M"
                poiEpisodeActive(ob) -> "STAGE 4 $pathWord$dirWord H1 FVG MITIGATED · WAITING PINK 15M OB IDENTIFICATION"
                ob.touched && poiMustLeaveFirst(ob) -> "STAGE 4 $pathWord$dirWord · WAITING PRICE TO LEAVE AND RETURN TO H1 FVG"
                ob.touched -> "STAGE 4 $pathWord$dirWord · WAITING PRICE TO RETURN TO H1 FVG"
                ob.setupMode == "OB_TO_OB" -> "STAGE 3 OB-TO-OB $dirWord · OPPOSITE OB MITIGATED · WAITING DELIVERY TO THIS OB+FVG"
                else -> "STAGE 3 $dirWord 1H OB + FVG IDENTIFIED · WAITING PRICE TO MITIGATE H1 FVG"
            }
        }

        val validOrderBlocks = (svc?.activeOrderBlocksByIndex?.get(symbol) ?: orderBlockPool[symbol].orEmpty())
            .filter { hasQualifyingFvg(it) && it.low > 0.0 && it.high > it.low }
        val validLiquiditySweeps = (svc?.activeLiquiditySweepsByIndex?.get(symbol) ?: liquiditySweepPool[symbol].orEmpty())
            .filter { it.level > 0.0 && it.sweepEpoch > 0L }
        val orderBlocksExpanded = symbol in expandedOrderBlockLists
        val liquiditySweepsExpanded = symbol in expandedLiquiditySweepLists

        fun obSignature(ob: OrderBlockState?): String = if (ob == null) "-" else listOf(
            ob.direction, ob.setupMode, ob.low, ob.high, ob.originEpoch, ob.identifiedEpoch,
            ob.h1SweepPrice, ob.h1SweepEpoch, ob.h1ChochPrice, ob.h1ChochEpoch,
            ob.oppositeObLow, ob.oppositeObHigh, ob.oppositeObOriginEpoch,
            ob.oppositeFvgLow, ob.oppositeFvgHigh, ob.oppositeFvgEpoch,
            ob.oppositeMitigationEpoch, ob.oppositeMitigationPrice, ob.deliveryEpoch,
            ob.touched, ob.touchedEpoch, ob.entryObLow, ob.entryObHigh,
            ob.entryObEpoch, ob.entryObIdentifiedEpoch, ob.entryObDeadlineEpoch,
            ob.entryObRelocated, ob.m15ObTouched,
            ob.m15ObTouchEpoch, ob.m15ObRearmRequired, ob.h1ObRearmRequired,
            ob.m15ConfirmationEpoch, ob.m15ConfirmationClose, ob.m15ExpiredIdentifiedEpoch,
            ob.poiInducementPrice, ob.poiInducementEpoch, ob.poiInducementSweptEpoch,
            ob.poiFvgLow, ob.poiFvgHigh, ob.poiFvgEpoch, ob.poiGoldenOverlap,
            ob.poiOpposingZoneDistancePct
        ).joinToString(",")
        fun sweepSignature(sweep: LiquiditySweepState): String = listOf(
            sweep.direction, sweep.level, sweep.sweepEpoch, sweep.extremePrice,
            sweep.chochPrice, sweep.chochEpoch, sweep.status
        ).joinToString(",")

        val bullReady = executionReady(bullOb)
        val bearReady = executionReady(bearOb)
        val signature = buildString {
            append(autoTradingEnabled).append('|')
            append(runningPos?.localId).append('|').append(runningPos?.status).append('|')
            append(runningPos?.direction).append('|').append(runningPos?.stake).append('|')
            append(obSignature(bullOb)).append('|').append(obSignature(bearOb)).append('|')
            append(bullSweepLvl).append(',').append(bullSweepEp).append(',')
            append(bullChochLvl).append(',').append(bullChochEp).append('|')
            append(bearSweepLvl).append(',').append(bearSweepEp).append(',')
            append(bearChochLvl).append(',').append(bearChochEp).append('|')
            append(bullReady).append('|').append(bearReady).append('|')
            append(validOrderBlocks.size).append('|')
            append(validOrderBlocks.maxOfOrNull { it.identifiedEpoch } ?: 0L).append('|')
            append(validLiquiditySweeps.size).append('|')
            append(validLiquiditySweeps.maxOfOrNull { it.sweepEpoch } ?: 0L).append('|')
            append(orderBlocksExpanded).append('|').append(liquiditySweepsExpanded)
            // Collapsed lists need only their counts. Expanded lists include
            // every row in the signature so a stage change refreshes them.
            if (orderBlocksExpanded) {
                append('|')
                validOrderBlocks.forEach { append(obSignature(it)).append(';') }
            }
            if (liquiditySweepsExpanded) {
                append('|')
                validLiquiditySweeps.forEach { append(sweepSignature(it)).append(';') }
            }
        }

        // Audit line is cheap enough at the throttled rate and is not part of
        // the checklist signature, because candle OHLC changes every tick.
        val h1List = candlesByIndex[symbol]?.takeIf { it.isNotEmpty() } ?: svc?.candlesByIndex?.get(symbol)
        val m15List = m15CandlesByIndex[symbol]?.takeIf { it.isNotEmpty() } ?: svc?.m15CandlesByIndex?.get(symbol)
        val lastH1 = h1List?.lastOrNull()
        val lastM15 = m15List?.lastOrNull()
        val auditSb = StringBuilder()
        if (lastH1 != null) {
            auditSb.append("H1 (${h1List.size}) · O ${formatPrice(symbol, lastH1.open)} H ${formatPrice(symbol, lastH1.high)} L ${formatPrice(symbol, lastH1.low)} C ${formatPrice(symbol, lastH1.close)}")
        }
        if (lastM15 != null) {
            if (auditSb.isNotEmpty()) auditSb.append("\n")
            auditSb.append("15M (${m15List.size}) · O ${formatPrice(symbol, lastM15.open)} H ${formatPrice(symbol, lastM15.high)} L ${formatPrice(symbol, lastM15.low)} C ${formatPrice(symbol, lastM15.close)}")
        }
        val auditText = auditSb.toString()
        auditViews[symbol]?.let { if (it.text.toString() != auditText) it.text = auditText }

        if (!forceHeavy && signature == lastIndexCardSignature[symbol]) {
            // Nothing structural changed. Still refresh the chart's live
            // price line, but only at this throttled rate.
            chartViews[symbol]?.invalidate()
            return
        }
        lastIndexCardSignature[symbol] = signature

        val bullS1 = bullRunning || bullOb?.setupMode == "OB_TO_OB" || (bullSweepLvl > 0.0 && bullSweepEp > 0L)
        val bullS2 = bullRunning || (bullOb?.setupMode == "OB_TO_OB" && bullOb.deliveryEpoch > 0L) || (bullChochLvl > 0.0 && bullChochEp > 0L)
        val bullS3 = bullRunning || bullOb != null
        val bullS4 = bullRunning || (bullOb != null && (poiEpisodeActive(bullOb) || hasM15Ob(bullOb)))
        val bullS5 = bullRunning || (hasM15Ob(bullOb) && !executionMissed(bullOb))
        val bullS6 = bullRunning || bullReady

        val bearS1 = bearRunning || bearOb?.setupMode == "OB_TO_OB" || (bearSweepLvl > 0.0 && bearSweepEp > 0L)
        val bearS2 = bearRunning || (bearOb?.setupMode == "OB_TO_OB" && bearOb.deliveryEpoch > 0L) || (bearChochLvl > 0.0 && bearChochEp > 0L)
        val bearS3 = bearRunning || bearOb != null
        val bearS4 = bearRunning || (bearOb != null && (poiEpisodeActive(bearOb) || hasM15Ob(bearOb)))
        val bearS5 = bearRunning || (hasM15Ob(bearOb) && !executionMissed(bearOb))
        val bearS6 = bearRunning || bearReady

        val masterDecision = when {
            runningPos != null -> "TRADE RUNNING · ${if (runningPos.direction == "RISE") "BULLISH" else "BEARISH"} (${runningPos.direction})"
            bullReady -> "STAGE 6 ${if (bullOb?.setupMode == "OB_TO_OB") "OB-TO-OB " else ""}BULLISH POI TRIGGER CONFIRMED · EXECUTING RISE"
            bearReady -> "STAGE 6 ${if (bearOb?.setupMode == "OB_TO_OB") "OB-TO-OB " else ""}BEARISH POI TRIGGER CONFIRMED · EXECUTING FALL"
            bullOb != null && bearOb != null && (bullOb.touched || bearOb.touched) ->
                "DUAL PIPELINE · ${stageText(bullOb)} | ${stageText(bearOb)}"
            bullOb != null && bullOb.touched -> stageText(bullOb)
            bearOb != null && bearOb.touched -> stageText(bearOb)
            bullOb != null && bearOb != null -> "DUAL STAGE 3 · BULL OB + FVG (${formatPrice(symbol, bullOb.poiFvgLow)}-${formatPrice(symbol, bullOb.poiFvgHigh)}) & BEAR OB + FVG (${formatPrice(symbol, bearOb.poiFvgLow)}-${formatPrice(symbol, bearOb.poiFvgHigh)})"
            bullOb != null && bullOb.setupMode == "OB_TO_OB" -> stageText(bullOb)
            bearOb != null && bearOb.setupMode == "OB_TO_OB" -> stageText(bearOb)
            bullOb != null -> "STAGE 3 BULLISH 1H OB + FVG (${formatPrice(symbol, bullOb.poiFvgLow)}-${formatPrice(symbol, bullOb.poiFvgHigh)}) · WAITING PRICE TO MITIGATE H1 FVG"
            bearOb != null -> "STAGE 3 BEARISH 1H OB + FVG (${formatPrice(symbol, bearOb.poiFvgLow)}-${formatPrice(symbol, bearOb.poiFvgHigh)}) · WAITING PRICE TO MITIGATE H1 FVG"
            bullS1 || bearS1 -> "DUAL SCANNER · MONITORING H1 SWEEPS & CHoCH (BOTH SIDES)"
            else -> "WAITING FOR STAGE 1 BULLISH / BEARISH H1 LIQUIDITY SWEEP"
        }

        val decView = decisionViews[symbol]
        decView?.text = masterDecision
        decView?.setTextColor(when {
            runningPos != null -> blue
            bearS4 && !bullS4 -> red
            else -> green
        })

        qualificationViews[symbol]?.text =
            "MODE: DUAL-SIDED REVERSAL + OB-TO-OB · ORIGINAL FIRST · SECOND TOUCH + THIRD RISE/FALL TOGETHER AFTER INDUCEMENT SWEEP + SECOND 15M CHoCH"

        val box = checklistContainers[symbol] ?: return
        box.removeAllViews()

        fun addSideSection(
            headerTitle: String,
            accentColor: Int,
            isRunningSide: Boolean,
            s1: Boolean, sweepLvl: Double, sweepEp: Long,
            s2: Boolean, chochLvl: Double, chochEp: Long,
            s3: Boolean, ob: OrderBlockState?,
            s4: Boolean,
            s5: Boolean,
            s6: Boolean
        ) {
            box.addView(TextView(this).apply {
                text = headerTitle
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isRunningSide) blue else accentColor)
                setPadding(0, dp(6), 0, dp(2))
            })

            val executionText = when {
                isRunningSide -> "RUNNING (${formatStake(runningPos!!.stake)})"
                executionReady(ob) && !autoTradingEnabled -> "POI TRIGGER CONFIRMED · READY · AUTO OFF · EXECUTE BY ${formatDateTime(executionDeadline(ob))}"
                executionReady(ob) -> "POI TRIGGER CONFIRMED · READY TO EXECUTE UNTIL ${formatDateTime(executionDeadline(ob))}"
                executionMissed(ob) -> "POI TRIGGER CONFIRMED · EXECUTION MISSED · RELEASED"
                hasM15Ob(ob) && (ob?.m15ConfirmationEpoch ?: 0L) > 0L -> "POI TRIGGER CONFIRMED · EXECUTION NOT READY"
                hasM15Ob(ob) -> "WAITING 15M TAP OF PINK OB + CLOSE BEYOND IT WITHIN 180M"
                poiEpisodeActive(ob) -> "H1 FVG MITIGATED · WAITING PINK 15M OB IDENTIFICATION"
                poiMustLeaveFirst(ob) -> "WAITING PRICE TO LEAVE AND RETURN TO H1 FVG"
                ob != null && ob.touched -> "WAITING PRICE TO RETURN TO H1 FVG"
                ob != null && ob.setupMode == "OB_TO_OB" -> "OB-TO-OB · OPPOSITE OB MITIGATED · WAITING DELIVERY TO THIS OB+FVG"
                ob != null -> "OB + FVG · WAITING PRICE TO MITIGATE H1 FVG"
                else -> "WAITING"
            }
            val stageLines = listOf(
                (if (ob?.setupMode == "OB_TO_OB") {
                    "1. OB-TO-OB OPPOSITE OB+FVG MITIGATED [✓] OB ${formatPrice(symbol, ob.oppositeObLow)}-${formatPrice(symbol, ob.oppositeObHigh)} · FVG ${formatPrice(symbol, ob.oppositeFvgLow)}-${formatPrice(symbol, ob.oppositeFvgHigh)} @ ${formatPrice(symbol, ob.oppositeMitigationPrice)} @ ${formatDateTime(ob.oppositeMitigationEpoch)}"
                } else {
                    "1. LIQUIDITY SWEEP H1 [${if (s1) "✓" else " "}] ${if (s1) "${formatPrice(symbol, sweepLvl)} @ ${formatDateTime(sweepEp)}" else "WAITING"}"
                }) to s1,
                (if (ob?.setupMode == "OB_TO_OB") {
                    "2. OB-TO-OB DELIVERY [${if (s2) "✓" else " "}] ${if (ob.deliveryEpoch > 0L) "DELIVERED @ ${formatDateTime(ob.deliveryEpoch)}" else "WAITING DELIVERY TO THIS OB+FVG"}"
                } else {
                    "2. H1 CHoCH [${if (s2) "✓" else " "}] ${if (s2) "${formatPrice(symbol, chochLvl)} @ ${formatDateTime(chochEp)}" else "WAITING"}"
                }) to s2,
                "${if (ob?.setupMode == "OB_TO_OB") "3. OB-TO-OB TARGET 1H OB + FVG" else "3. 1H OB + FVG IDENTIFIED"} [${if (s3) "✓" else " "}] ${if (ob != null) "OB ${formatPrice(symbol, ob.low)}-${formatPrice(symbol, ob.high)} · FVG ${formatPrice(symbol, ob.poiFvgLow)}-${formatPrice(symbol, ob.poiFvgHigh)} (origin ${formatDateTime(ob.originEpoch)}, ${if (ob.setupMode == "OB_TO_OB") "pair armed" else "identified"} ${formatDateTime(ob.identifiedEpoch)})" else if (isRunningSide) "ACTIVE TRADE" else "WAITING"}" to s3,
                "4. MITIGATE H1 FVG [${if (s4) "✓" else " "}] ${when {
                    ob?.touched == true && poiEpisodeActive(ob) -> "MITIGATED @ ${formatDateTime(ob.touchedEpoch)} · EPISODE ACTIVE"
                    ob?.touched == true && poiMustLeaveFirst(ob) -> "MITIGATED @ ${formatDateTime(ob.touchedEpoch)} · WAITING LEAVE AND RETURN"
                    ob?.touched == true -> "MITIGATED @ ${formatDateTime(ob.touchedEpoch)} · WAITING RETURN"
                    isRunningSide -> "ACTIVE TRADE"
                    else -> "WAITING"
                }}" to s4,
                "5. ${if (ob?.entryObRelocated == true) "RELOCATED " else ""}PINK 15M OB [${if (s5) "✓" else " "}] ${if (hasM15Ob(ob) && ob != null) "${formatPrice(symbol, ob.entryObLow)}-${formatPrice(symbol, ob.entryObHigh)} (origin ${formatDateTime(ob.entryObEpoch)}, identified ${formatDateTime(ob.entryObIdentifiedEpoch)}) · TRIGGER BY ${formatDateTime(pinkDeadline(ob))}" else if (isRunningSide) "ACTIVE TRADE" else "WAITING"}" to s5,
                "6. POI TRIGGER / EXECUTION [${if (s6) "✓" else " "}] ${when {
                    ob != null && ob.m15ConfirmationEpoch > 0L -> "TRIGGER CONFIRMED @ ${formatDateTime(ob.m15ConfirmationEpoch)} · TAPPED PINK · CLOSE ${formatPrice(symbol, ob.m15ConfirmationClose)} ${if (ob.direction == "RISE") "ABOVE PINK HIGH" else "BELOW PINK LOW"} · $executionText"
                    else -> executionText
                }}" to s6
            )

            stageLines.forEach { (txt, done) ->
                box.addView(TextView(this).apply {
                    text = txt
                    textSize = 10.5f
                    typeface = if (done) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (done) (if (isRunningSide) blue else accentColor) else cyan)
                    setPadding(dp(6), dp(1), 0, dp(1))
                })
            }
        }

        addSideSection(
            headerTitle = "▲ BULLISH PIPELINE (BULLISH TOUCH)",
            accentColor = green,
            isRunningSide = bullRunning,
            s1 = bullS1, sweepLvl = bullSweepLvl, sweepEp = bullSweepEp,
            s2 = bullS2, chochLvl = bullChochLvl, chochEp = bullChochEp,
            s3 = bullS3, ob = bullOb,
            s4 = bullS4,
            s5 = bullS5,
            s6 = bullS6
        )

        addSideSection(
            headerTitle = "▼ BEARISH PIPELINE (BEARISH TOUCH)",
            accentColor = red,
            isRunningSide = bearRunning,
            s1 = bearS1, sweepLvl = bearSweepLvl, sweepEp = bearSweepEp,
            s2 = bearS2, chochLvl = bearChochLvl, chochEp = bearChochEp,
            s3 = bearS3, ob = bearOb,
            s4 = bearS4,
            s5 = bearS5,
            s6 = bearS6
        )

        box.addView(divider())
        box.addView(text(
            "${if (orderBlocksExpanded) "▼" else "▶"} ACTIVE ORDER BLOCKS (${validOrderBlocks.size}) · ${if (orderBlocksExpanded) "TAP TO COLLAPSE" else "TAP TO EXPAND"}",
            11.5f, cyan, true
        ).apply {
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!expandedOrderBlockLists.add(symbol)) expandedOrderBlockLists.remove(symbol)
                updateIndexCardLive(symbol, forceHeavy = true)
            }
        })
        if (orderBlocksExpanded) {
            if (validOrderBlocks.isEmpty()) {
                box.addView(text("No active Order Blocks.", 10.5f, muted))
            } else {
                validOrderBlocks.sortedByDescending { it.identifiedEpoch }
                    .forEachIndexed { index, ob ->
                        val dirWord = if (ob.direction == "RISE") "BULLISH" else "BEARISH"
                        val color = if (ob.direction == "RISE") green else red
                        val m15Text = if (hasM15Ob(ob)) {
                            "Pink 15M OB ${formatPrice(symbol, ob.entryObLow)}-${formatPrice(symbol, ob.entryObHigh)} identified ${formatDateTime(ob.entryObIdentifiedEpoch)}" +
                                when {
                                    executionMissed(ob) -> " · POI trigger confirmed ${formatDateTime(ob.m15ConfirmationEpoch)} close ${formatPrice(symbol, ob.m15ConfirmationClose)} · MISSED · RELEASED"
                                    ob.m15ConfirmationEpoch > 0L -> " · POI trigger confirmed ${formatDateTime(ob.m15ConfirmationEpoch)} close ${formatPrice(symbol, ob.m15ConfirmationClose)}"
                                    else -> " · waiting 15M tap of pink OB + close beyond it within 180M"
                                }
                        } else when {
                            poiEpisodeActive(ob) -> "Pink 15M OB not identified yet"
                            poiMustLeaveFirst(ob) -> "Pink 15M OB cleared · waiting price to leave and return"
                            ob.touched -> "Pink 15M OB cleared · waiting price to return"
                            else -> "Pink 15M OB waiting price to mitigate H1 FVG"
                        }
                        box.addView(text(
                            "${index + 1}. ${if (ob.setupMode == "OB_TO_OB") "OB-TO-OB " else ""}$dirWord 1H OB + FVG · OB ${formatPrice(symbol, ob.low)}-${formatPrice(symbol, ob.high)} · FVG ${formatPrice(symbol, ob.poiFvgLow)}-${formatPrice(symbol, ob.poiFvgHigh)}\n" +
                                "Origin ${formatDateTime(ob.originEpoch)} · ${if (ob.setupMode == "OB_TO_OB") "Pair armed" else "Identified"} ${formatDateTime(ob.identifiedEpoch)}\n" +
                                (if (ob.setupMode == "OB_TO_OB") {
                                    "Opposite OB ${formatPrice(symbol, ob.oppositeObLow)}-${formatPrice(symbol, ob.oppositeObHigh)} · Opposite FVG ${formatPrice(symbol, ob.oppositeFvgLow)}-${formatPrice(symbol, ob.oppositeFvgHigh)} mitigated @ ${formatPrice(symbol, ob.oppositeMitigationPrice)} @ ${formatDateTime(ob.oppositeMitigationEpoch)} · Delivery ${if (ob.deliveryEpoch > 0L) formatDateTime(ob.deliveryEpoch) else "WAITING"}\n"
                                } else {
                                    "Sweep ${formatPrice(symbol, ob.h1SweepPrice)} @ ${formatDateTime(ob.h1SweepEpoch)} · CHoCH ${formatPrice(symbol, ob.h1ChochPrice)} @ ${formatDateTime(ob.h1ChochEpoch)}\n"
                                }) +
                                "FVG mitigation ${if (ob.touched) formatDateTime(ob.touchedEpoch) else "WAITING"} · $m15Text\n" +
                                stageText(ob),
                            10.5f,
                            color
                        ))
                        box.addView(space(4))
                    }
            }
        }

        box.addView(divider())
        box.addView(text(
            "${if (liquiditySweepsExpanded) "▼" else "▶"} ACTIVE LIQUIDITY SWEEPS (${validLiquiditySweeps.size}) · ${if (liquiditySweepsExpanded) "TAP TO COLLAPSE" else "TAP TO EXPAND"}",
            11.5f, Color.rgb(255, 152, 0), true
        ).apply {
            setPadding(0, dp(8), 0, dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!expandedLiquiditySweepLists.add(symbol)) expandedLiquiditySweepLists.remove(symbol)
                updateIndexCardLive(symbol, forceHeavy = true)
            }
        })
        if (liquiditySweepsExpanded) {
            if (validLiquiditySweeps.isEmpty()) {
                box.addView(text("No active liquidity sweeps.", 10.5f, muted))
            } else {
                validLiquiditySweeps.sortedByDescending { it.sweepEpoch }
                    .forEachIndexed { index, sweep ->
                        val dirWord = if (sweep.direction == "RISE") "BULLISH" else "BEARISH"
                        val color = if (sweep.direction == "RISE") green else red
                        val chochText = if (sweep.chochEpoch > 0L) {
                            "CHoCH ${formatPrice(symbol, sweep.chochPrice)} @ ${formatDateTime(sweep.chochEpoch)}"
                        } else {
                            "Waiting H1 CHoCH"
                        }
                        box.addView(text(
                            "${index + 1}. $dirWord SWEEP ${formatPrice(symbol, sweep.level)} @ ${formatDateTime(sweep.sweepEpoch)}\n" +
                                "Extreme ${if (sweep.extremePrice > 0.0) formatPrice(symbol, sweep.extremePrice) else "N/A"} · $chochText\n" +
                                sweep.status,
                            10.5f,
                            color
                        ))
                        box.addView(space(4))
                    }
            }
        }

        chartViews[symbol]?.invalidate()
    }
        private inner class SmcCandleChartView(context: Context, private val symbol: String) : View(context) {
        private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(1).toFloat()
        }
        private val gridPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 1f
        }
        private val bullPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 200, 83)
            style = android.graphics.Paint.Style.FILL
            strokeWidth = dp(1).toFloat()
        }
        private val bearPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(244, 67, 54)
            style = android.graphics.Paint.Style.FILL
            strokeWidth = dp(1).toFloat()
        }
        private val bullObFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 0, 200, 83)
            style = android.graphics.Paint.Style.FILL
        }
        private val bullObStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(0, 200, 83)
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val bearObFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 244, 67, 54)
            style = android.graphics.Paint.Style.FILL
        }
        private val bearObStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(244, 67, 54)
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val m15ObFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 255, 64, 170)
            style = android.graphics.Paint.Style.FILL
        }
        private val m15ObStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 64, 170)
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
        }
        private val sweepPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 152, 0)
            strokeWidth = dp(2).toFloat()
            pathEffect = android.graphics.DashPathEffect(floatArrayOf(12f, 6f), 0f)
        }
        private val chochPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(33, 150, 243)
            strokeWidth = dp(2).toFloat()
        }
        private val livePricePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 214, 0)
            strokeWidth = dp(1).toFloat().coerceAtLeast(2.5f)
            pathEffect = android.graphics.DashPathEffect(floatArrayOf(6f, 4f), 0f)
        }
        private val livePriceBadgePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 214, 0)
            style = android.graphics.Paint.Style.FILL
        }
        private val livePriceTextPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 9.5f * resources.displayMetrics.density
            typeface = Typeface.DEFAULT_BOLD
        }
        private val labelPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 9.5f * resources.displayMetrics.density
            typeface = Typeface.DEFAULT_BOLD
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            bgPaint.color = if (darkInterface) Color.rgb(2, 13, 9) else Color.rgb(250, 252, 251)
            borderPaint.color = lineColor
            gridPaint.color = if (darkInterface) Color.argb(30, 77, 208, 225) else Color.argb(30, 0, 0, 0)

            val rect = android.graphics.RectF(1f, 1f, w - 1f, h - 1f)
            canvas.drawRoundRect(rect, dp(10).toFloat(), dp(10).toFloat(), bgPaint)
            canvas.drawRoundRect(rect, dp(10).toFloat(), dp(10).toFloat(), borderPaint)

            val tf = chartTimeframes[symbol] ?: "H1"
            val rawList = if (tf == "15M") {
                m15CandlesByIndex[symbol]?.takeIf { it.size >= 2 }
                    ?: connectionService?.m15CandlesByIndex?.get(symbol)
            } else {
                candlesByIndex[symbol]?.takeIf { it.size >= 2 }
                    ?: connectionService?.candlesByIndex?.get(symbol)
            }
            val visibleCount = if (tf == "15M") 46 else 40
            val candles = rawList?.takeLast(visibleCount).orEmpty()
            if (candles.size < 2) {
                labelPaint.color = cyan
                canvas.drawText("Loading $tf candles...", dp(12).toFloat(), h / 2f, labelPaint)
                return
            }

            val svc = connectionService
            // Chart rule: draw the exact OBs selected for the bullish and
            // bearish pipelines. Do not independently select another OB
            // from the active pool, because that can draw a different zone
            // from the setup shown in the pipeline. The full active lists
            // remain available in the collapsible sections.
            fun hasQualifyingFvg(ob: OrderBlockState): Boolean {
                val obWidth = ob.high - ob.low
                val fvgWidth = ob.poiFvgHigh - ob.poiFvgLow
                if (ob.consumed || ob.invalidated || obWidth <= 0.0 || ob.poiFvgLow <= 0.0 ||
                    fvgWidth < obWidth * 0.10 || ob.poiFvgEpoch <= 0L
                ) return false
                return if (ob.direction == "RISE") {
                    ob.poiFvgLow <= ob.high && ob.poiFvgHigh >= ob.low
                } else {
                    ob.poiFvgHigh >= ob.low && ob.poiFvgLow <= ob.high
                }
            }
            val bullOb = svc?.bullishOrderBlocks?.get(symbol)?.takeIf { hasQualifyingFvg(it) }
            val bearOb = svc?.bearishOrderBlocks?.get(symbol)?.takeIf { hasQualifyingFvg(it) }
            val activeObs = listOfNotNull(bullOb, bearOb)
            val identifiedM15Obs = activeObs.filter { ob ->
                val h1End = if (ob.touchedEpoch > 0L) {
                    (ob.touchedEpoch / 3600L) * 3600L + 3600L
                } else 0L
                ob.touched && h1End > 0L && !ob.h1ObRearmRequired &&
                    ob.entryObLow > 0.0 && ob.entryObHigh > ob.entryObLow &&
                    ob.entryObEpoch >= (ob.touchedEpoch / 900L) * 900L &&
                    ob.entryObIdentifiedEpoch == ob.entryObEpoch + 900L &&
                    (if (ob.entryObDeadlineEpoch > 0L) ob.entryObDeadlineEpoch else ob.entryObIdentifiedEpoch + 180L * 60L) >= ob.entryObIdentifiedEpoch &&
                    ob.poiInducementPrice > 0.0 && ob.poiInducementEpoch > 0L
            }

            // Sweep and CHoCH markings also come from those same pipeline
            // OBs, never from a different latest sweep in the pool.
            val bullSweep = bullOb
                ?.takeIf { it.h1SweepPrice > 0.0 && it.h1SweepEpoch > 0L }
                ?.let {
                    LiquiditySweepState(
                        direction = "RISE",
                        level = it.h1SweepPrice,
                        sweepEpoch = it.h1SweepEpoch,
                        chochPrice = it.h1ChochPrice,
                        chochEpoch = it.h1ChochEpoch,
                        status = "PIPELINE"
                    )
                }
            val bearSweep = bearOb
                ?.takeIf { it.h1SweepPrice > 0.0 && it.h1SweepEpoch > 0L }
                ?.let {
                    LiquiditySweepState(
                        direction = "FALL",
                        level = it.h1SweepPrice,
                        sweepEpoch = it.h1SweepEpoch,
                        chochPrice = it.h1ChochPrice,
                        chochEpoch = it.h1ChochEpoch,
                        status = "PIPELINE"
                    )
                }
            val activeSweeps = listOfNotNull(bullSweep, bearSweep)

            val bullSweepLvl = bullSweep?.level ?: 0.0
            val bullSweepEp = bullSweep?.sweepEpoch ?: 0L
            val bearSweepLvl = bearSweep?.level ?: 0.0
            val bearSweepEp = bearSweep?.sweepEpoch ?: 0L

            val bullChochLvl = bullSweep?.chochPrice ?: 0.0
            val bullChochEp = bullSweep?.chochEpoch ?: 0L
            val bearChochLvl = bearSweep?.chochPrice ?: 0.0
            val bearChochEp = bearSweep?.chochEpoch ?: 0L

            val liveQuote = latestPrices[symbol] ?: candles.last().close

            var minP = candles.minOf { it.low }
            var maxP = candles.maxOf { it.high }
            if (liveQuote > 0.0) {
                minP = minOf(minP, liveQuote)
                maxP = maxOf(maxP, liveQuote)
            }
            activeObs.forEach { zone ->
                minP = minOf(minP, zone.low)
                maxP = maxOf(maxP, zone.high)
            }
            identifiedM15Obs.forEach { zone ->
                minP = minOf(minP, zone.entryObLow)
                maxP = maxOf(maxP, zone.entryObHigh)
            }
            activeSweeps.flatMap { listOf(it.level, it.chochPrice) }
                .filter { it > 0.0 }.forEach { lvl ->
                minP = minOf(minP, lvl)
                maxP = maxOf(maxP, lvl)
            }

            val span = (maxP - minP).coerceAtLeast(0.0001)
            minP -= span * 0.10
            maxP += span * 0.12
            val totalSpan = maxP - minP

            val samplePrice = listOf(liveQuote, maxP, bullSweepLvl, bearSweepLvl).firstOrNull { it > 0.0 } ?: 10000.0
            val badgePadX = dp(5).toFloat()
            val badgeW = livePriceTextPaint.measureText(formatPrice(symbol, samplePrice)) + badgePadX * 2f

            val padLeft = dp(8).toFloat()
            val padRight = badgeW + dp(10).toFloat()
            val padTop = dp(14).toFloat()
            val padBottom = dp(20).toFloat()
            val plotW = (w - padLeft - padRight).coerceAtLeast(10f)
            val plotH = (h - padTop - padBottom).coerceAtLeast(10f)

            fun priceToY(p: Double): Float {
                val ratio = ((p - minP) / totalSpan).toFloat().coerceIn(0f, 1f)
                return padTop + plotH * (1f - ratio)
            }

            val stepX = plotW / candles.size.toFloat()
            fun epochToX(ep: Long): Float {
                if (ep <= 0L) return padLeft
                val idx = candles.indexOfLast { it.epoch <= ep }
                return if (idx < 0) padLeft else padLeft + (idx + 0.5f) * stepX
            }

            for (g in 0..3) {
                val frac = g / 3f
                val gp = minP + totalSpan * frac
                val gy = priceToY(gp)
                canvas.drawLine(padLeft, gy, padLeft + plotW, gy, gridPaint)
            }

            // 1. Dual Order Block Zones — Green for Bullish (RISE), Red for Bearish (FALL)
            activeObs.forEach { zone ->
                val obStartX = epochToX(zone.originEpoch)
                val obTopY = priceToY(zone.high)
                val obBotY = priceToY(zone.low)
                val fill = if (zone.direction == "RISE") bullObFillPaint else bearObFillPaint
                val stroke = if (zone.direction == "RISE") bullObStrokePaint else bearObStrokePaint
                canvas.drawRect(obStartX, obTopY, padLeft + plotW, obBotY, fill)
                canvas.drawRect(obStartX, obTopY, padLeft + plotW, obBotY, stroke)
            }

            // Identified 15M OB zones — Pink, drawn above the 1H zones.
            identifiedM15Obs.forEach { zone ->
                val m15StartX = epochToX(zone.entryObEpoch)
                val m15TopY = priceToY(zone.entryObHigh)
                val m15BotY = priceToY(zone.entryObLow)
                canvas.drawRect(m15StartX, m15TopY, padLeft + plotW, m15BotY, m15ObFillPaint)
                canvas.drawRect(m15StartX, m15TopY, padLeft + plotW, m15BotY, m15ObStrokePaint)
            }

            val minLineStartX = padLeft + plotW - (stepX * 10f)

            // 2. Dual H1 Liquidity Sweep Lines — Orange
            activeSweeps.map { it.level to it.sweepEpoch }.forEach { (lvl, ep) ->
                if (lvl > 0.0 && ep > 0L) {
                    val candleX = epochToX(ep)
                    val startX = minOf(candleX, minLineStartX).coerceAtLeast(padLeft)
                    val sy = priceToY(lvl)
                    canvas.drawLine(startX, sy, padLeft + plotW, sy, sweepPaint)
                    labelPaint.color = Color.rgb(255, 152, 0)
                    canvas.drawCircle(candleX, sy, dp(3).toFloat(), labelPaint)
                }
            }

                        // 3. Dual H1 CHoCH Lines — Blue
            activeSweeps.filter { it.chochEpoch > 0L && it.chochPrice > 0.0 }
                .map { it.chochPrice to it.chochEpoch }.forEach { (lvl, ep) ->
                if (lvl > 0.0 && ep > 0L) {
                    val candleX = epochToX(ep)
                    val startX = minOf(candleX, minLineStartX).coerceAtLeast(padLeft)
                    val cy = priceToY(lvl)
                    canvas.drawLine(startX, cy, padLeft + plotW, cy, chochPaint)
                    labelPaint.color = Color.rgb(33, 150, 243)
                    canvas.drawCircle(candleX, cy, dp(3).toFloat(), labelPaint)
                }
            }

            // 4. Candlesticks
            val bodyHalfW = (stepX * 0.34f).coerceAtLeast(1.5f)
            candles.forEachIndexed { idx, c ->
                val cx = padLeft + (idx + 0.5f) * stepX
                val isBull = c.close >= c.open
                val paint = if (isBull) bullPaint else bearPaint
                val highY = priceToY(c.high)
                val lowY = priceToY(c.low)
                val openY = priceToY(c.open)
                val closeY = priceToY(c.close)
                canvas.drawLine(cx, highY, cx, lowY, paint)
                val top = minOf(openY, closeY)
                val bot = maxOf(openY, closeY).coerceAtLeast(top + 1.5f)
                canvas.drawRect(cx - bodyHalfW, top, cx + bodyHalfW, bot, paint)
            }

            // Pink 15M OB direction labels.
            identifiedM15Obs.forEach { zone ->
                val m15StartX = epochToX(zone.entryObEpoch)
                val m15TopY = priceToY(zone.entryObHigh)
                val m15BotY = priceToY(zone.entryObLow)
                labelPaint.color = Color.rgb(255, 64, 170)
                val label = if (zone.direction == "RISE") "15M OB ▲" else "15M OB ▼"
                val labelY = minOf(m15BotY - dp(2).toFloat(), m15TopY + dp(12).toFloat())
                    .coerceAtLeast(padTop + dp(10).toFloat())
                canvas.drawText(label, m15StartX + dp(4).toFloat(), labelY, labelPaint)
            }

            // 5. Live Price Line + Right-Side Price Badges
            val badgeLeft = padLeft + plotW + dp(4).toFloat()
            val badgeRight = w - dp(6).toFloat()
            val fm = livePriceTextPaint.fontMetrics
            val badgeH = (fm.descent - fm.ascent) + dp(3).toFloat()

            val rightTags = ArrayList<Triple<Double, Int, Int>>()
            if (bullSweepLvl > 0.0 && bullSweepEp > 0L) rightTags.add(Triple(bullSweepLvl, Color.rgb(255, 152, 0), Color.BLACK))
            if (bearSweepLvl > 0.0 && bearSweepEp > 0L) rightTags.add(Triple(bearSweepLvl, Color.rgb(255, 152, 0), Color.BLACK))
            if (bullChochLvl > 0.0 && bullChochEp > 0L) rightTags.add(Triple(bullChochLvl, Color.rgb(33, 150, 243), Color.WHITE))
            if (bearChochLvl > 0.0 && bearChochEp > 0L) rightTags.add(Triple(bearChochLvl, Color.rgb(33, 150, 243), Color.WHITE))
            bullOb?.let {
                rightTags.add(Triple(it.high, Color.rgb(0, 200, 83), Color.BLACK))
                rightTags.add(Triple(it.low, Color.rgb(0, 200, 83), Color.BLACK))
            }
            bearOb?.let {
                rightTags.add(Triple(it.high, Color.rgb(244, 67, 54), Color.WHITE))
                rightTags.add(Triple(it.low, Color.rgb(244, 67, 54), Color.WHITE))
            }
            identifiedM15Obs.forEach { zone ->
                rightTags.add(Triple(zone.entryObHigh, Color.rgb(255, 64, 170), Color.WHITE))
                rightTags.add(Triple(zone.entryObLow, Color.rgb(255, 64, 170), Color.WHITE))
            }
            if (liveQuote > 0.0) {
                val liveY = priceToY(liveQuote)
                canvas.drawLine(padLeft, liveY, badgeLeft, liveY, livePricePaint)
                rightTags.add(Triple(liveQuote, Color.rgb(255, 214, 0), Color.BLACK))
            }

            val placedRects = ArrayList<android.graphics.RectF>()
            val sortedTags = rightTags.sortedBy { priceToY(it.first) }
            for ((priceVal, bgCol, txtCol) in sortedTags) {
                var topY = (priceToY(priceVal) - badgeH / 2f).coerceIn(padTop, padTop + plotH - badgeH)
                for (prev in placedRects) {
                    if (topY < prev.bottom + 2f && (topY + badgeH) > prev.top - 2f) {
                        topY = (prev.bottom + 2f).coerceAtMost(padTop + plotH - badgeH)
                    }
                }
                val bRect = android.graphics.RectF(badgeLeft, topY, badgeRight, topY + badgeH)
                placedRects.add(bRect)

                livePriceBadgePaint.color = bgCol
                livePriceTextPaint.color = txtCol
                canvas.drawRoundRect(bRect, dp(4).toFloat(), dp(4).toFloat(), livePriceBadgePaint)
                val label = formatPrice(symbol, priceVal)
                val textBaseline = topY + (badgeH - (fm.descent - fm.ascent)) / 2f - fm.ascent
                canvas.drawText(label, badgeLeft + badgePadX, textBaseline, livePriceTextPaint)
            }
            livePriceBadgePaint.color = Color.rgb(255, 214, 0)
            livePriceTextPaint.color = Color.BLACK
        }
        }
        private fun showTrade(body: LinearLayout) {
        body.addView(text("RUNNING TRADES", 16f, green, true))
        body.addView(space(6))
        // Keep history clearing reachable at the top. The user must never
        // need to scroll through running cards to reach this button.
        body.addView(actionButton("CLEAR TRADING HISTORY", false) {
            val closedIds = positions.values.filter { isHistoryTrade(it) }.map { it.localId }
            closedIds.forEach {
                positions.remove(it)
                connectionService?.positions?.remove(it)
            }
            connectionService?.savePositions()
            lastRenderedTradeSignature = tradeListSignature()
            lastRenderedRunningSignature = runningTradeSignature()
            render()
            toast("Completed trade history cleared.")
        })
        body.addView(space(8))
        tradePlViews.clear()
        tradeTrailViews.clear()
        tradeTimeViews.clear()

        val running = positions.values.filter { isRunningTrade(it) }
            .sortedByDescending { it.executionEpoch.takeIf { ep -> ep > 0L } ?: it.openedAtEpoch }
        if (running.isEmpty()) {
            val emptyCard = card()
            emptyCard.addView(text("No running trades.", 13f, muted))
            body.addView(emptyCard)
        } else {
            running.forEach { p ->
                val pc = card()
                val dirTitle = when {
                    p.contractType == "CALL" -> "BULLISH RISE"
                    p.contractType == "PUT" -> "BEARISH FALL"
                    p.direction == "RISE" -> "BULLISH TOUCH"
                    p.direction == "FALL" -> "BEARISH TOUCH"
                    else -> p.direction
                }
                pc.addView(text("${displayIndexName(p.symbol)} · $dirTitle (${p.status})", 15f, if (p.direction == "FALL" || p.contractType == "PUT") red else green, true))
                
                pc.addView(text("Engine: ${p.engineType.ifBlank { "RISE_FALL_6_STAGE_REVERSAL" }}", 11f, cyan))
                pc.addView(text("Stake: ${formatMoney(p.stake, accountCurrency)}", 13f, yellow, true))

                val timeView = text("", 12f, cyan, true)
                tradeTimeViews[p.localId] = timeView
                pc.addView(timeView)

                val plView = text("", 14f, if (p.profit >= 0) green else red, true)
                tradePlViews[p.localId] = plView
                pc.addView(plView)

                val trailView = text("", 11f, yellow, true)
                tradeTrailViews[p.localId] = trailView
                pc.addView(trailView)

                if (p.canSell && p.status == "OPEN") {
                    pc.addView(space(8))
                    pc.addView(actionButton("CLOSE TRADE NOW", false) {
                        AlertDialog.Builder(this)
                            .setTitle("Confirm Close Trade")
                            .setMessage("Close ${displayIndexName(p.symbol)} (${p.direction}) now?\nCurrent P/L: ${formatSignedMoney(p.profit)}")
                            .setPositiveButton("YES, CLOSE TRADE") { _, _ ->
                                connectionService?.closeRunningPosition(p.localId)
                                syncFromService()
                                render()
                                toast("Closing ${displayIndexName(p.symbol)}...")
                            }
                            .setNegativeButton("CANCEL", null)
                            .show()
                    })
                }
                body.addView(pc)
            }
        }

        body.addView(divider())
        body.addView(text("TRADE HISTORY", 16f, cyan, true))
        body.addView(text("Completed contracts with full 6-stage timestamp audit.", 12f, if (darkInterface) Color.WHITE else muted))
        body.addView(space(8))
        val closed = positions.values.filter { isHistoryTrade(it) }
            .sortedByDescending { maxOf(it.closedAt, it.executionEpoch) }
        lastRenderedRunningCount = running.size
        lastRenderedClosedCount = closed.size
        lastRenderedTradeSignature = tradeListSignature()
        lastRenderedRunningSignature = runningTradeSignature()

        if (closed.isEmpty()) {
            val emptyHist = card()
            emptyHist.addView(text("No completed trades yet.", 13f, muted))
            body.addView(emptyHist)
        } else {
            closed.forEach { p ->
                val hc = card()
                val initStk = if (p.initialStake > 0.0) p.initialStake else p.stake
                val dirTitle = when {
                    p.contractType == "CALL" -> "BULLISH RISE"
                    p.contractType == "PUT" -> "BEARISH FALL"
                    p.direction == "RISE" -> "BULLISH TOUCH"
                    p.direction == "FALL" -> "BEARISH TOUCH"
                    else -> p.direction
                }
                hc.addView(text("${displayIndexName(p.symbol)} · $dirTitle (${p.status})", 14f, if (p.direction == "FALL" || p.contractType == "PUT") red else green, true))
                hc.addView(text("Initial Stake: ${formatMoney(initStk, accountCurrency)} · Last Stake: ${formatMoney(p.stake, accountCurrency)}", 12f, ink, true))
                if (p.status.startsWith("ERROR")) {
                    hc.addView(text("Proposal rejected. No contract was bought.", 13f, red, true))
                } else {
                    hc.addView(text("Final P/L: ${formatSignedMoney(p.profit)}", 13f, if (p.profit >= 0) green else red, true))
                    val finalPercent = if (p.stake > 0.0) (p.profit / p.stake) * 100.0 else 0.0
                    val peakText = if (p.peakProfitRecorded) {
                        val peakPercent = maxOf(p.trailingPeakPercent, finalPercent)
                        val growthLabel = when {
                            peakPercent <= 0.0 -> "NEVER GREW"
                            peakPercent < 10.0 -> "WEAK GROWTH"
                            peakPercent < 20.0 -> "+10% TO +19% GROWTH"
                            peakPercent < 30.0 -> "+20% TO +29% GROWTH"
                            else -> "+30%+ GROWTH"
                        }
                        "Peak reached: ${String.format(Locale.US, "%+.1f%%", peakPercent)} · $growthLabel"
                    } else {
                        "Peak reached: NOT RECORDED"
                    }
                    hc.addView(text(peakText, 12f, yellow, true))
                }
                hc.addView(text("Executed: ${formatDateTime(p.executionEpoch)}", 11f, cyan))
                hc.addView(text("Exited: ${formatDateTime(maxOf(p.closedAt, p.executionEpoch))}${if (p.exitPrice > 0.0) " @ ${formatPrice(p.symbol, p.exitPrice)}" else ""}", 11f, cyan))
                val auditLines = listOf(p.auditStage1Text, p.auditStage2Text, p.auditStage3Text, p.auditStage4Text, p.auditStage5Text, p.auditStage6Text).filter { it.isNotBlank() }
                if (auditLines.isNotEmpty()) {
                    hc.addView(divider())
                    val newAudit = p.auditStage6Text.contains("POI TRIGGER") || p.auditStage6Text.contains("15M CHoCH") || p.auditStage6Text.contains("15M OB TOUCH")
                    hc.addView(text(if (newAudit) "6-STAGE EXECUTION AUDIT:" else "EXECUTION AUDIT:", 11f, green, true))
                    auditLines.forEach { line ->
                        hc.addView(text(line, 10.5f, muted))
                    }
                    if (!newAudit) {
                        hc.addView(text("${if (p.direction == "RISE") "BULLISH" else "BEARISH"} EXECUTION @ ${formatDateTime(p.executionEpoch)}", 10.5f, muted))
                    }
                }
                body.addView(hc)
            }
        }
        updateTradeTabLive()
    }

    private val tradeTimeViews = HashMap<String, TextView>()
    private val countdownHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val countdownRunnable = object : Runnable {
        override fun run() {
            if (isActivityVisible && selectedTab == "Trade" && tradeTimeViews.isNotEmpty()) {
                updateTradeTabLive()
            }
            countdownHandler.postDelayed(this, 1000L)
        }
    }

    private fun updateTradeTabLive() {
        val utcFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val ck = tradingDayKey.ifBlank { utcFmt.format(Date()) }
        val openBal = try { tradePrefs.getString("cycle_open_$ck", null)?.toDoubleOrNull() } catch (_: ClassCastException) { null } ?: tradePrefs.getFloat("cycle_open_$ck", dailyCapital.toFloat()).toDouble()
        val cycleClosedPl = positions.values.filter { it.status == "CLOSED" && it.closedAt > 0L && utcFmt.format(Date(it.closedAt * 1000L)) == ck }.sumOf { it.profit }
        val cycleOpenPl = positions.values.filter { isRunningTrade(it) }.sumOf { it.profit }
        tradeLedgerView?.text = buildString {
            appendLine("TRADING DATE: $ck")
            appendLine("DAILY STARTING CAPITAL: ${formatMoney(openBal, accountCurrency)}")
            appendLine("DAILY CLOSED P/L: ${formatSignedMoney(cycleClosedPl)}")
            appendLine("DAILY OPEN P/L: ${formatSignedMoney(cycleOpenPl)}")
            append("CURRENT BALANCE: ${formatMoney(availableBalance, accountCurrency)}")
        }

        val nowSec = System.currentTimeMillis() / 1000L
        positions.values.forEach { p ->
            val execEp = p.executionEpoch.takeIf { it > 0L } ?: p.openedAtEpoch
            val expEp = p.expiryEpoch.takeIf { it > 0L } ?: if (execEp > 0L) execEp + (p.durationSeconds.takeIf { it > 0L } ?: 21600L) else 0L

            val remSec = (expEp - nowSec).coerceAtLeast(0L)
            val countdownStr = if (expEp > 0L) {
                String.format(Locale.US, "%02d:%02d:%02d", remSec / 3600L, (remSec % 3600L) / 60L, remSec % 60L)
            } else {
                "Syncing..."
            }
            val durationSec = if (execEp > 0L && expEp > execEp) expEp - execEp else p.durationSeconds
            val durationStr = if (durationSec > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", durationSec / 3600L, (durationSec % 3600L) / 60L, durationSec % 60L)
            } else {
                "Syncing..."
            }
            tradeTimeViews[p.localId]?.text = buildString {
                appendLine("Contract Type: ${p.contractType.ifBlank { "ONETOUCH" }}")
                appendLine("Duration: $durationStr")
                appendLine("Execution Time: ${if (execEp > 0L) formatDateTime(execEp) else "Syncing..."}")
                appendLine("Expiry Time: ${if (expEp > 0L) formatDateTime(expEp) else "Syncing..."}")
                append("Countdown: $countdownStr")
            }

            val pct = if (p.stake > 0.0) (p.profit / p.stake) * 100.0 else 0.0
            val peakPercent = if (p.peakProfitRecorded) maxOf(p.trailingPeakPercent, pct) else null
            val liveText = "Live P/L: ${formatSignedMoney(p.profit)} (${String.format(Locale.US, "%+.1f%%", pct)})"
            val peakText = "Peak reached: ${if (peakPercent != null) String.format(Locale.US, "%+.1f%%", peakPercent) else "NOT RECORDED"}"
            val liveColor = when {
                p.profit < 0.0 -> red
                p.profit > 0.0 -> green
                else -> muted
            }
            val peakColor = when {
                peakPercent == null || peakPercent == 0.0 -> muted
                peakPercent > 0.0 -> green
                else -> red
            }
            val plText = android.text.SpannableStringBuilder()
            plText.append(liveText)
            plText.setSpan(
                android.text.style.ForegroundColorSpan(liveColor),
                0,
                liveText.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val separatorStart = plText.length
            plText.append(" · ")
            plText.setSpan(
                android.text.style.ForegroundColorSpan(muted),
                separatorStart,
                plText.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val peakStart = plText.length
            plText.append(peakText)
            plText.setSpan(
                android.text.style.ForegroundColorSpan(peakColor),
                peakStart,
                plText.length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            tradePlViews[p.localId]?.text = plText
            tradeTrailViews[p.localId]?.apply {
                visibility = View.VISIBLE
            val basketOriginal = if (p.role == "ORIGINAL") p else positions.values.firstOrNull { candidate ->
                    candidate.role == "ORIGINAL" &&
                        candidate.originalId.ifBlank { candidate.localId } == p.originalId
                }
            val triggerLabel = "+5.0%"
                if (p.basketClosePending && p.basketCloseAtMarket) {
                    setTextColor(red)
                    text = if (!p.canSell) {
                        "Basket Exit: BLOCKED · Deriv NOT VALID TO SELL" + if (p.lastSellError.isNotBlank()) " · ${p.lastSellError}" else ""
                    } else {
                        "Basket Exit: PENDING · Closing with original" + if (p.trailingCloseAttempts > 0) " · Sell attempts ${p.trailingCloseAttempts}" else ""
                    }
                } else if (p.basketClosePending) {
                    setTextColor(red)
                    text = "Profit Protection: EXIT TRIGGERED" + (if (!p.canSell) " · BLOCKED NOT VALID TO SELL" else "") + " · Peak ${String.format(Locale.US, "+%.1f%%", p.trailingPeakPercent)} · Floor ${String.format(Locale.US, "+%.1f%%", p.trailingStopPercent)}" + if (p.lastSellError.isNotBlank()) " · ${p.lastSellError}" else if (p.trailingCloseAttempts > 0) " · Sell attempts ${p.trailingCloseAttempts}" else ""
                } else if (basketOriginal != null && basketOriginal.combinedProtectionActive) {
                    setTextColor(green)
                    text = "Combined Protection: ON · Original+Second+Third Net ${String.format(Locale.US, "%+.1f%%", basketOriginal.basketNetPercent)} · Peak ${String.format(Locale.US, "+%.1f%%", basketOriginal.basketPeakPercent)} · Floor ${String.format(Locale.US, "+%.1f%%", basketOriginal.basketStopPercent)} · Inherited ${String.format(Locale.US, "+%.1f%%", basketOriginal.inheritedFloorPercent)}"
                } else if (p.trailingActivated) {
                    setTextColor(green)
                    text = "Profit Protection: ON (Triggered @ $triggerLabel · Peak ${String.format(Locale.US, "+%.1f%%", p.trailingPeakPercent)} · Locked Floor ${String.format(Locale.US, "+%.1f%%", p.trailingStopPercent)})"
                } else {
                    setTextColor(yellow)
                    text = when {
                        p.role == "ORIGINAL" && p.basketAdditionsMissed ->
                            "Original Protection: ON · Second+Third missed · Floor peak-5 cap +30.0% until peak +50.0%, then +30.0% +10.0% per completed +10.0% peak"
                        p.role == "ORIGINAL" ->
                            "Original Protection: ON · Waiting peak $triggerLabel · Floor peak-5 cap +30.0% until peak +50.0%, then +30.0% +10.0% per completed +10.0% peak · Second+Third wait inducement sweep + second 15M CHoCH"
                        else ->
                            "Combined Protection: ON · No individual floor · Closes with original on combined floor"
                    }
                }
            }
        }
    }
        private fun showSettings(body: LinearLayout) {
        body.addView(text("SETTINGS", 21f, cyan, true))
        body.addView(text("Application preferences.", 12f, if (darkInterface) Color.WHITE else muted))
        body.addView(space(10))

        val sCard = card()
        sCard.addView(text("APPLICATION", 12f, cyan, true))
        sCard.addView(space(6))

        sCard.addView(settingRow("Interface", if (darkInterface) "Dark" else "Light") {
            darkInterface = !darkInterface
            settingsPrefs.edit().putBoolean("dark_interface", darkInterface).apply()
            render()
        })
        sCard.addView(settingRow("Auto trading", if (autoTradingEnabled) "ON" else "OFF") {
            toggleAutoTrading()
        })
sCard.addView(settingRow("Strategy Engine", "Dual-sided reversal + OB-to-OB · H1 sweep → CHoCH → 1H OB+FVG, or opposite OB+FVG mitigated → delivery to target OB+FVG → FVG mitigation → pink 15M OB → first candle tap pink + close beyond it → ORIGINAL only · Second Touch + third Rise/Fall together only after inducement sweep + second 15M CHoCH") {})
sCard.addView(settingRow("Profit Protection", "ON · Original 1% · 6H · No stop loss · Original floor: peak +5% arms peak-5 capped +30% until peak +50%; from +50% floor +30% then +10% per completed +10% peak · Second Touch 1% + third Rise/Fall 1% together after inducement sweep + second 15M CHoCH · Expire with original · No individual second/third floor · Combined net on one original stake · Inherited original floor remains minimum · Combined peak +100% floor +80%, then +20% per completed +10% combined peak · Combined floor closes all three · Re-entry before initial execution +60M · Same-direction lock 3H after basket close · Opposite direction allowed") {})
sCard.addView(settingRow("Market feed", if (marketFeedConnected) "Live" else "Connecting") {})
sCard.addView(settingRow("Trading account", "$executionMode · $accountLabel") {
showAccountModeDialog()
})
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
val pm = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
sCard.addView(settingRow("Background battery", if (unrestricted) "Unrestricted (24/7)" else "Tap to allow 24/7") {
try {
val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
data = Uri.parse("package:$packageName")
}
startActivity(intent)
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Throwable) { }
}
})
}
body.addView(sCard)
        body.addView(space(12))
        addActiveDevicesCard(body)
        }
        private fun showAccounts(body: LinearLayout) {
        body.addView(text("ACCOUNTS", 21f, cyan, true))
        body.addView(text("Account access, currencies (USD, Bitcoin, ZAR) and connection settings.", 12f, if (darkInterface) Color.WHITE else muted))
        body.addView(space(10))

        val derivCard = card()
        derivCard.addView(text("ACTIVE DERIV ACCOUNT", 12f, cyan, true))
        val isReal = executionMode.equals("REAL", true)
        derivCard.addView(text("Account mode: $executionMode", 13f, if (isReal) green else yellow, true))
        derivCard.addView(text("Connection: ${if (accountConnected) accountLabel else "Disconnected"}", 13f, if (darkInterface) Color.WHITE else ink))
        val acctBalView = text("Currency: $accountCurrency · $balanceLabel", 13f, blue, true)
        accountsBalanceView = acctBalView
        derivCard.addView(acctBalView)
        val openPl = positions.values.filter { it.status == "OPEN" || it.status == "CLOSING" }.sumOf { it.profit }
        val closedPl = positions.values.filter { it.status == "CLOSED" }.sumOf { it.profit }
        derivCard.addView(text("OPEN TRADE P/L: ${formatSignedMoney(openPl)}", 13f, if (openPl >= 0) green else red, true))
        derivCard.addView(text("CLOSED TRADE P/L: ${formatSignedMoney(closedPl)}", 13f, if (closedPl >= 0) green else red, true))
        derivCard.addView(text("TOTAL TRADE P/L: ${formatSignedMoney(openPl + closedPl)}", 13f, if ((openPl + closedPl) >= 0) green else red, true))

        val mergedWallets = linkedMapOf<String, Triple<String, String, String>>()
        val currentModeKey = if (executionMode.equals("REAL", true)) "real_token" else "demo_token"
        val currentTok = oauthPrefs.getString(currentModeKey, "").orEmpty()
        connectionService?.availableDerivAccounts.orEmpty().forEach { acct ->
            mergedWallets[acct.accountId] = Triple(acct.accountType, acct.currency, currentTok)
        }
        getSavedDerivAccounts().forEach { obj ->
            val id = obj.optString("account_id")
            if (id.isNotBlank() && !mergedWallets.containsKey(id)) {
                mergedWallets[id] = Triple(
                    obj.optString("account_type", "REAL"),
                    obj.optString("currency", "USD"),
                    obj.optString("token", "")
                )
            }
        }

        if (mergedWallets.isNotEmpty()) {
            derivCard.addView(divider())
            derivCard.addView(text("SWITCH LINKED WALLET / CURRENCY (USD · BITCOIN · ZAR)", 11.5f, green, true))
            derivCard.addView(space(6))
            mergedWallets.forEach { (acctId, info) ->
                val (acctType, curr, tok) = info
                val isCurrent = acctId.equals(connectionService?.activeAccountId, ignoreCase = true)
                val btnLabel = "$acctId · $curr ($acctType)${if (isCurrent) " ✓ ACTIVE" else ""}"
                derivCard.addView(actionButton(btnLabel, isCurrent) {
                    if (!isCurrent) {
                        val targetModeKey = if (acctType.equals("REAL", true)) "real_token" else "demo_token"
                        val editor = oauthPrefs.edit()
                            .putString("oauth_mode", acctType)
                            .putString("selected_deriv_account_id", acctId)
                            .putBoolean("deriv_manual_disconnect", false)
                        if (tok.isNotBlank()) editor.putString(targetModeKey, tok)
                        editor.apply()
                        connectionService?.switchExecutionMode(acctType, forceReload = true, targetAccountId = acctId)
                        if (tok.isNotBlank()) {
                            connectionService?.client?.connectWithAccessToken(tok, acctType, acctId)
                        } else {
                            connectionService?.client?.switchAccount(acctType, acctId)
                        }
                        toast("Switching to $curr ($acctId)...")
                    }
                })
                derivCard.addView(space(6))
            }
        }

        derivCard.addView(space(8))
        derivCard.addView(actionButton("SWITCH / RECONNECT DERIV", true) { showAccountModeDialog() })
        derivCard.addView(space(8))
        derivCard.addView(actionButton("+ ADD ANOTHER ACCOUNT (BTC / ZAR / USD)", true) {
            showAddAccountDialog()
        })
        derivCard.addView(space(8))
        derivCard.addView(actionButton("DISCONNECT DERIV", false) {
            oauthPrefs.edit().putBoolean("deriv_manual_disconnect", true).apply()
            connectionService?.client?.disconnectAccount()
            accountConnected = false
            accountLabel = "Disconnected"
            render()
            toast("Deriv account disconnected.")
        })
        body.addView(derivCard)

        body.addView(space(12))
        val platCard = card()
        platCard.addView(text(if (platformUserRole == "admin") "PLATFORM ADMINISTRATION" else "PLATFORM ACCOUNT", 12f, cyan, true))
        platCard.addView(text("Signed in as $platformUserName (${platformUserRole.uppercase(Locale.US)})", 13f, green, true))
        platCard.addView(space(10))
        if (platformUserRole == "admin") {
            platCard.addView(actionButton("USER ACCOUNT", false) { openUserProfile() })
            platCard.addView(space(8))
            platCard.addView(actionButton("ADMIN ACCOUNT", true) { openAdminDashboard() })
            platCard.addView(space(8))
        } else if (platformUserRole == "user") {
            platCard.addView(actionButton("MY USER & INVESTMENT PROFILE", true) { openUserProfile() })
            platCard.addView(space(8))
        }
        platCard.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        body.addView(platCard)
    }

                private fun showInvestorProfile(body: LinearLayout) {
        if (!platformAuthenticated) {
            showPlatformAuthScreen(false, "Sign in to view your profile.")
            return
        }
        platformRequest("profile") { result ->
            val user = result.optJSONObject("user") ?: platformUser
            platformUser = user
            platformUserName = user.optString("full_name", platformUserName)
            platformUserRole = user.optString("role", platformUserRole).lowercase(Locale.US)
            if (platformUserRole != "investor" && platformUserRole != "trader") {
                selectedTab = "Trade"
                render()
                return@platformRequest
            }
            body.removeAllViews()
            val isTrader = platformUserRole == "trader"
            body.addView(text(if (isTrader) "TRADER PROFILE" else "INVESTOR PROFILE", 21f, cyan, true))
            body.addView(text(if (isTrader) "Your Volatilities Indicator trader account." else "Your Volatilities Indicator investor account.", 12f, if (darkInterface) Color.WHITE else muted))
            body.addView(space(10))

            val panel = card()
            panel.addView(text(user.optString("full_name", platformUserName), 18f, green, true))
            panel.addView(space(8))
            addProfileField(panel, "Account type", if (isTrader) "TRADER" else "INVESTOR")
            addProfileField(panel, "Account status", user.optString("status", "unknown").uppercase(Locale.US))
            addProfileField(panel, "Email address", user.optString("email"))
            addProfileField(panel, "Contact number", user.optString("phone"))
            addProfileField(panel, "Registration date", user.optString("created_at"))
            addProfileField(panel, "Subscription proof", if (user.optString("subscription_proof_name", user.optString("payment_proof_name")).isNotBlank()) "Uploaded" else "Not uploaded")
            addProfileField(panel, "Subscription", "R500 · ${user.optString("subscription_status", "pending").uppercase(Locale.US)}")
            addProfileField(panel, "Subscription inception", user.optString("subscription_inception_date", "Not approved"))
            addProfileField(panel, "Subscription expiry", user.optString("subscription_expiry_date", "Not approved"))

            if (isTrader) {
                addProfileField(panel, "Trading duration", "UNLIMITED DAYS")
                addProfileField(panel, "Trade volume limit", "UNLIMITED TRADES")
                addProfileField(panel, "Monthly profit ceiling", "UNLIMITED PROFIT PER MONTH")
            } else {
                addProfileField(panel, "Investment proof", if (user.optString("investment_proof_name").isNotBlank()) "Uploaded" else "Not uploaded")
                addProfileField(panel, "Selected trading plan", when (user.optString("investor_plan")) {
                    "A" -> "Plan A · 50% target · 15 days"
                    "B" -> "Plan B · 100% target · 30 days"
                    "U" -> "UNLIMITED INVESTOR · No plan expiry or capital-growth ceiling"
                    else -> "Not selected"
                })
                addProfileField(panel, "Plan approval", user.optString("investor_plan_status", "not_selected").replace('_', ' ').uppercase(Locale.US))
                val planStartDate = user.optString("investor_plan_start_date").takeUnless { it.isBlank() || it == "null" } ?: "Not approved"
                val planExpiryDate = if (user.optString("investor_plan") == "U" && user.optString("investor_plan_status") == "approved") "NO EXPIRY" else user.optString("investor_plan_expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Not approved"
                addProfileField(panel, "Investor plan start date", planStartDate)
                addProfileField(panel, "Investor plan expiry date", planExpiryDate)
            }
            body.addView(panel)
            body.addView(space(12))
            body.addView(actionButton("UPLOAD SUBSCRIPTION PROOF OF PAYMENT", true) { openPaymentProofPicker("subscription") })
            if (!isTrader) {
                body.addView(space(8))
                body.addView(actionButton("UPLOAD INVESTMENT PROOF OF PAYMENT", false) { openPaymentProofPicker("investment") })
                body.addView(space(8))
                body.addView(actionButton("SELECT INVESTOR TRADING PLAN", true) { showInvestorPlanSelection() })
            }
            body.addView(space(8))
            addActiveDevicesCard(body)
            body.addView(space(8))
            body.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        }
    }

                    private fun showInvestorPlanSelection() {
        val options = arrayOf("Plan A · 50% target · 15 days", "Plan B · 100% target · 30 days")
        AlertDialog.Builder(this)
            .setTitle("Select Investor Trading Plan")
            .setItems(options) { _, which ->
                val planCode = if (which == 0) "A" else "B"
                platformRequest("investor_select_plan", mapOf("plan" to planCode)) { res ->
                    toast(res.optString("message", "Investor plan selected."))
                    render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openUserProfile() {
        platformRequest("profile") { result ->
            val user = result.optJSONObject("user") ?: platformUser
            platformUser = user
            platformUserName = user.optString("full_name", platformUserName)
            platformUserRole = user.optString("role", platformUserRole).lowercase(Locale.US)
            if (platformUserRole == "investor" || platformUserRole == "trader") {
                selectedTab = "Profile"
                render()
                return@platformRequest
            }
            val body = accountSubPage("USER ACCOUNT", "Your Volatilities Indicator profile and investment plans.")
            val panel = card()
            panel.addView(text(user.optString("full_name", platformUserName), 18f, green, true))
            panel.addView(space(8))
            addProfileField(panel, "Account type", platformUserRole.uppercase(Locale.US))
            addProfileField(panel, "Account status", user.optString("status", "unknown").uppercase(Locale.US))
            addProfileField(panel, "Email address", user.optString("email"))
            addProfileField(panel, "Contact number", user.optString("phone"))
            addProfileField(panel, "Subscription", "R500 · ${user.optString("subscription_status", "pending").uppercase(Locale.US)}")
            addProfileField(panel, "Subscription proof", if (user.optString("subscription_proof_name", user.optString("payment_proof_name")).isNotBlank()) "Uploaded" else "Not uploaded")
            body.addView(panel)
            body.addView(space(12))
            body.addView(actionButton("UPLOAD SUBSCRIPTION PROOF OF PAYMENT", true) { openPaymentProofPicker("subscription") })
            body.addView(space(8))
            body.addView(actionButton("VIEW INVESTMENT PLANS", true) { showInvestmentPlans() })
            body.addView(space(8))
            body.addView(actionButton("MY INVESTMENT PROFILE", false) { loadMyInvestments() })
            body.addView(space(8))
            addActiveDevicesCard(body)
            body.addView(space(8))
            body.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        }
    }

    private fun showInvestmentPlans() {
        investmentRequest("plans") { result ->
            val plans = result.optJSONArray("plans") ?: JSONArray()
            val body = accountSubPage("INVESTMENT PLANS", "Select a structured investment plan (R1,000 – R5,000).")
            for (i in 0 until plans.length()) {
                val p = plans.optJSONObject(i) ?: continue
                val pct = listOf(
                    p.optDouble("return_percent", Double.NaN),
                    p.optDouble("roi_percent", Double.NaN),
                    p.optDouble("return_percentage", Double.NaN)
                ).firstOrNull { it.isFinite() && it > 0.0 } ?: 0.0

                val item = card()
                item.addView(text(p.optString("name"), 17f, green, true))
                addProfileField(item, "Investment range", "R1,000.00 – R5,000.00")
                addProfileField(item, "Duration", "${p.optInt("duration_days")} days")
                addProfileField(item, "Projected return", "${pct.toInt()}% return on invested capital")
                item.addView(space(8))
                item.addView(actionButton("SELECT THIS PLAN", true) {
                    val amtIn = EditText(this).apply {
                        hint = "Amount (R1,000 – R5,000)"
                        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                        setText("1000")
                    }
                    AlertDialog.Builder(this)
                        .setTitle(p.optString("name"))
                        .setMessage("Enter amount between R1,000.00 and R5,000.00:")
                        .setView(amtIn)
                        .setPositiveButton("Confirm") { _, _ ->
                            investmentRequest("select_plan", mapOf(
                                "plan_id" to p.optString("id"),
                                "amount" to amtIn.text.toString().trim()
                            )) { res ->
                                toast(res.optString("message", "Investment plan selected."))
                                loadMyInvestments()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                })
                body.addView(item)
                body.addView(space(10))
            }
        }
    }

        private fun loadMyInvestments() {
        investmentRequest("my_investments") { result ->
            showMyInvestments(result.optJSONArray("investments") ?: JSONArray())
        }
    }

    private fun showMyInvestments(investments: JSONArray) {
        val body = accountSubPage("MY INVESTMENTS", "Your investment plans, growth schedule and withdrawal status.")
        body.addView(actionButton("SELECT NEW INVESTMENT PLAN", true) { showInvestmentPlans() })
        body.addView(space(10))
        if (investments.length() == 0) {
            body.addView(text("You have not selected an investment plan yet.", 14f, muted))
            return
        }
        for (i in 0 until investments.length()) {
            val inv = investments.optJSONObject(i) ?: continue
            val item = card()
            item.addView(text(inv.optString("plan_name"), 17f, green, true))
            addProfileField(item, "Invested amount", "R${moneyText(inv.optDouble("invested_amount"))}")
            addProfileField(item, "Plan duration", "${inv.optInt("duration_days")} days (Elapsed: ${inv.optInt("elapsed_days")}d · Remaining: ${inv.optInt("remaining_days")}d)")
            addProfileField(item, "Investment date", inv.optString("investment_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Expiry date", inv.optString("expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Daily projected growth", "R${moneyText(inv.optDouble("daily_growth_amount"))}")
            addProfileField(item, "Projected growth to date", "R${moneyText(inv.optDouble("accrued_projected_growth"))}")
            addProfileField(item, "Current total value", "R${moneyText(inv.optDouble("current_total_value", inv.optDouble("potential_return")))}")
            addProfileField(item, "Potential projected return", "R${moneyText(inv.optDouble("potential_return"))}")
            addProfileField(item, "Status", friendlyInvestmentStatus(inv.optString("status")))

            val wStatus = inv.optString("withdrawal_status").trim()
            if (wStatus.isNotEmpty() && wStatus != "null") {
                addProfileField(item, "Withdrawal status", friendlyInvestmentStatus(wStatus))
            }
            if (inv.optBoolean("withdrawal_available") && (wStatus.isEmpty() || wStatus == "null" || wStatus == "WITHDRAWAL_REJECTED" || wStatus == "DEMO_REJECTED")) {
                item.addView(space(8))
                item.addView(actionButton("REQUEST WITHDRAWAL", true) { showWithdrawalRequestDialog(inv) })
            }
            body.addView(item)
            body.addView(space(10))
        }
    }

    private fun friendlyInvestmentStatus(status: String): String = when (status.uppercase(Locale.US)) {
        "PENDING_DEPOSIT", "PENDING_DEMO_DEPOSIT" -> "PENDING DEPOSIT REVIEW"
        "ACTIVE", "APPROVED", "DEMO_APPROVED" -> "APPROVED · GROWTH ACTIVE"
        "EXPIRED", "MATURED" -> "EXPIRED · GROWTH COMPLETED"
        "PENDING_WITHDRAWAL", "PENDING_DEMO_REVIEW" -> "PENDING WITHDRAWAL REVIEW"
        "WITHDRAWAL_APPROVED", "DEMO_APPROVED_NOT_PAID" -> "WITHDRAWAL APPROVED"
        "WITHDRAWAL_REJECTED", "DEMO_REJECTED" -> "WITHDRAWAL REJECTED"
        else -> status.replace('_', ' ').uppercase(Locale.US)
    }

    private fun showWithdrawalRequestDialog(inv: JSONObject) {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val available = inv.optDouble("available_withdrawal_amount", inv.optDouble("potential_return"))
        val amountIn = EditText(this).apply {
            hint = "Amount (Max R${moneyText(available)})"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(String.format(Locale.US, "%.2f", available))
        }
        val bankIn = EditText(this).apply { hint = "Bank name" }
        val holderIn = EditText(this).apply { hint = "Account holder name" }
        val acctIn = EditText(this).apply { hint = "Account number"; inputType = InputType.TYPE_CLASS_NUMBER }
        layout.addView(amountIn); layout.addView(bankIn); layout.addView(holderIn); layout.addView(acctIn)

        AlertDialog.Builder(this)
            .setTitle("Request Withdrawal")
            .setView(layout)
            .setPositiveButton("Submit Request") { _, _ ->
                investmentRequest("request_demo_withdrawal", mapOf(
                    "investment_id" to inv.optString("investment_id"),
                    "withdrawal_amount" to amountIn.text.toString().trim(),
                    "bank_name" to bankIn.text.toString().trim(),
                    "account_holder" to holderIn.text.toString().trim(),
                    "account_number" to acctIn.text.toString().trim()
                )) { res ->
                    toast(res.optString("message", "Withdrawal request submitted."))
                    loadMyInvestments()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openPaymentProofPicker(proofType: String, targetUserId: String = "") {
        pendingProofType = proofType
        pendingProofUserId = targetUserId
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/jpeg", "image/png"))
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(intent, "Select Proof of Payment"), 9102)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 9102 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            uploadPaymentProof(uri)
        }
    }

    private fun uploadPaymentProof(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            var fileName = "proof_of_payment.pdf"
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) fileName = cursor.getString(idx)
            }
            val mime = contentResolver.getType(uri) ?: "application/octet-stream"
            val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("action", "upload_payment_proof")
                .addFormDataPart("proof_type", pendingProofType)
                .addFormDataPart("proof", fileName, bytes.toRequestBody(mime.toMediaType()))
            if (pendingProofUserId.isNotBlank()) bodyBuilder.addFormDataPart("user_id", pendingProofUserId)

            val req = Request.Builder()
                .url(platformAuthUrl)
                .header("Authorization", "Bearer $platformToken")
                .post(bodyBuilder.build())
                .build()
            toast("Uploading proof of payment...")
            httpClient.newCall(req).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    runOnUiThread { toast("Upload failed. Check your connection.") }
                }
                override fun onResponse(call: Call, response: Response) {
                    val raw = response.body?.string().orEmpty()
                    runOnUiThread {
                        val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                        toast(json.optString("message", "Proof upload completed."))
                        if (platformUserRole == "investor" || platformUserRole == "trader") {
                            render()
                        } else {
                            openUserProfile()
                        }
                    }
                }
            })
        } catch (_: Exception) {
            toast("Unable to read selected file.")
        }
    }

        // =========================================================================
    // ADMIN DASHBOARD, INVESTMENTS, PROOF VIEWER & NOTIFICATIONS
    // =========================================================================
    private fun openAdminDashboard() {
        platformRequest("admin_users") { result ->
            val users = result.optJSONArray("users") ?: JSONArray()
            val body = accountSubPage("ADMIN DASHBOARD", "Manage users, approvals, roles and investments.")
            body.addView(actionButton("VIEW INVESTMENT REQUESTS & GROWTH", true) { loadAdminInvestments() })
            body.addView(space(10))

            for (i in 0 until users.length()) {
                val u = users.optJSONObject(i) ?: continue
                val item = card()
                val roleStr = u.optString("role", "user").uppercase(Locale.US)
                val statusStr = u.optString("status", "pending").uppercase(Locale.US)
                item.addView(text("${u.optString("full_name")} ($roleStr)", 16f, green, true))
                item.addView(text("${u.optString("email")} · $statusStr", 12f, if (statusStr == "APPROVED") cyan else yellow))
                item.addView(space(6))
                item.addView(actionButton("MANAGE ACCOUNT", false) { showAdminUserProfile(u) })
                body.addView(item)
                body.addView(space(8))
            }
        }
    }

    private fun showAdminUserProfile(user: JSONObject) {
        val userId = user.optString("id")
        val body = accountSubPage("MANAGE USER", user.optString("full_name"))
        val panel = card()
        addProfileField(panel, "Full name", user.optString("full_name"))
        addProfileField(panel, "Email", user.optString("email"))
        addProfileField(panel, "Phone", user.optString("phone"))
        addProfileField(panel, "Role", user.optString("role", "user").uppercase(Locale.US))
        addProfileField(panel, "Status", user.optString("status", "pending").uppercase(Locale.US))
        addProfileField(panel, "Subscription", "R500 · ${user.optString("subscription_status", "pending").uppercase(Locale.US)}")
        if (user.optString("role").equals("investor", true)) {
            addProfileField(panel, "Investor plan", user.optString("investor_plan", "Not selected"))
            addProfileField(panel, "Plan status", user.optString("investor_plan_status", "not_selected").uppercase(Locale.US))
        }
        body.addView(panel)
        body.addView(space(10))

        if (user.optString("status") == "pending") {
            body.addView(actionButton("APPROVE USER ACCOUNT", true) {
                platformRequest("admin_approve_user", mapOf("user_id" to userId)) {
                    toast(it.optString("message", "User approved."))
                    openAdminDashboard()
                }
            })
            body.addView(space(8))
        }

        body.addView(actionButton("CHANGE ACCOUNT TYPE", false) {
            val roleOptions = arrayOf("USER", "INVESTOR", "TRADER")
            val roleValues = arrayOf("user", "investor", "trader")
            val currentRole = user.optString("role", "user").lowercase(Locale.US)
            val currentIndex = roleValues.indexOf(currentRole).coerceAtLeast(0)
            AlertDialog.Builder(this)
                .setTitle("Change account type")
                .setSingleChoiceItems(roleOptions, currentIndex, null)
                .setNegativeButton("CANCEL", null)
                .setPositiveButton("SAVE") { dialog, _ ->
                    val picked = (dialog as AlertDialog).listView.checkedItemPosition.coerceIn(0, 2)
                    val nextRole = roleValues[picked]
                    if (nextRole == currentRole) return@setPositiveButton
                    platformRequest("admin_change_role", mapOf("user_id" to userId, "role" to nextRole)) {
                        toast(it.optString("message", "Account type updated."))
                        openAdminDashboard()
                    }
                }.show()
        })
        body.addView(space(8))

        body.addView(actionButton("VIEW SUBSCRIPTION PROOF", false) { viewPaymentProof(userId, "subscription") })
        body.addView(space(8))
        body.addView(actionButton("APPROVE SUBSCRIPTION (90 DAYS)", true) {
            platformRequest("admin_subscription_decision", mapOf("user_id" to userId, "decision" to "approve")) {
                toast(it.optString("message", "Subscription approved."))
                openAdminDashboard()
            }
        })
        body.addView(space(8))

        if (user.optString("role").equals("investor", true)) {
            body.addView(actionButton("VIEW INVESTMENT PROOF", false) { viewPaymentProof(userId, "investment") })
            body.addView(space(8))
            if (user.optString("investor_plan_status") == "pending") {
                body.addView(actionButton("APPROVE INVESTOR PLAN", true) {
                    platformRequest("admin_investor_plan_decision", mapOf("user_id" to userId, "decision" to "approve")) {
                        toast(it.optString("message", "Investor plan approved."))
                        openAdminDashboard()
                    }
                })
                body.addView(space(8))
            }
        }

        if (user.optString("status") == "approved") {
            body.addView(actionButton("SUSPEND ACCOUNT", false) {
                platformRequest("admin_suspend_user", mapOf("user_id" to userId)) {
                    toast(it.optString("message", "User suspended."))
                    openAdminDashboard()
                }
            })
        } else if (user.optString("status") == "suspended") {
            body.addView(actionButton("REACTIVATE ACCOUNT", true) {
                platformRequest("admin_reactivate_user", mapOf("user_id" to userId)) {
                    toast(it.optString("message", "User reactivated."))
                    openAdminDashboard()
                }
            })
        }

        val targetEmail = user.optString("email").trim().lowercase(Locale.US)
        val userInvContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(space(14))
        body.addView(text("USER INVESTMENTS & GROWTH", 16f, cyan, true))
        body.addView(space(6))
        body.addView(userInvContainer)

        investmentRequest("admin_investments") { res ->
            userInvContainer.removeAllViews()
            val all = res.optJSONArray("investments") ?: JSONArray()
            var count = 0
            for (i in 0 until all.length()) {
                val inv = all.optJSONObject(i) ?: continue
                if (inv.optString("user_id") != userId && inv.optString("user_email").trim().lowercase(Locale.US) != targetEmail) continue
                count++
                val item = card()
                item.addView(text(inv.optString("plan_name"), 16f, green, true))
                addProfileField(item, "Invested amount", "R${moneyText(inv.optDouble("invested_amount"))}")
                addProfileField(item, "Duration", "${inv.optInt("duration_days")} days (Elapsed: ${inv.optInt("elapsed_days")}d · Remaining: ${inv.optInt("remaining_days")}d)")
                addProfileField(item, "Investment date", inv.optString("investment_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
                addProfileField(item, "Expiry date", inv.optString("expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
                addProfileField(item, "Daily projected growth", "R${moneyText(inv.optDouble("daily_growth_amount"))}")
                addProfileField(item, "Projected growth to date", "R${moneyText(inv.optDouble("accrued_projected_growth"))}")
                addProfileField(item, "Current total value", "R${moneyText(inv.optDouble("current_total_value", inv.optDouble("potential_return")))}")
                addProfileField(item, "Potential projected return", "R${moneyText(inv.optDouble("potential_return"))}")
                addProfileField(item, "Status", friendlyInvestmentStatus(inv.optString("status")))

                val wStatus = inv.optString("withdrawal_status").trim()
                if (wStatus.isNotEmpty() && wStatus != "null") {
                    addProfileField(item, "Withdrawal status", friendlyInvestmentStatus(wStatus))
                    val wAmt = inv.optDouble("withdrawal_amount", 0.0)
                    if (wAmt > 0.0) addProfileField(item, "Requested withdrawal", "R${moneyText(wAmt)}")
                }
                if (inv.optString("status") in listOf("PENDING_DEPOSIT", "PENDING_DEMO_DEPOSIT")) {
                    item.addView(space(6))
                    item.addView(actionButton("APPROVE DEPOSIT", true) {
                        investmentRequest("admin_demo_approve_deposit", mapOf("investment_id" to inv.optString("investment_id"))) {
                            toast(it.optString("message", "Deposit approved."))
                            showAdminUserProfile(user)
                        }
                    })
                }
                if (wStatus in listOf("PENDING_WITHDRAWAL", "PENDING_DEMO_REVIEW")) {
                    item.addView(space(6))
                    item.addView(actionButton("APPROVE WITHDRAWAL", true) {
                        investmentRequest("admin_demo_withdrawal_decision", mapOf("investment_id" to inv.optString("investment_id"), "decision" to "approve")) {
                            toast(it.optString("message", "Withdrawal approved."))
                            showAdminUserProfile(user)
                        }
                    })
                                        item.addView(space(6))
                    item.addView(actionButton("REJECT WITHDRAWAL", false) {
                        investmentRequest("admin_demo_withdrawal_decision", mapOf("investment_id" to inv.optString("investment_id"), "decision" to "reject")) {
                            toast(it.optString("message", "Withdrawal rejected."))
                            showAdminUserProfile(user)
                        }
                    })
                }
                userInvContainer.addView(item)
                userInvContainer.addView(space(8))
            }
            if (count == 0) {
                userInvContainer.addView(text("No investments recorded for this user yet.", 13f, muted))
            }
        }
    }

    private fun viewPaymentProof(userId: String, proofType: String) {
        platformRequest("admin_get_payment_proof", mapOf("user_id" to userId, "proof_type" to proofType)) { res ->
            if (!res.optBoolean("ok")) {
                toast(res.optString("message", "No proof uploaded."))
                return@platformRequest
            }
            val mime = res.optString("mime", "")
            val b64 = res.optString("content", "")
            val fileName = res.optString("file_name", "proof")
            if (mime.startsWith("image/") && b64.isNotBlank()) {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                val iv = ImageView(this).apply {
                    setImageBitmap(bmp)
                    adjustViewBounds = true
                }
                AlertDialog.Builder(this)
                    .setTitle(fileName)
                    .setView(iv)
                    .setPositiveButton("Close", null)
                    .show()
            } else {
                toast("Proof file on server: $fileName ($mime)")
            }
        }
    }

    private fun loadAdminInvestments() {
        investmentRequest("admin_investments") { result ->
            showAdminInvestments(result.optJSONArray("investments") ?: JSONArray())
        }
    }

    private fun showAdminInvestments(investments: JSONArray) {
        val body = accountSubPage("INVESTMENT REQUESTS", "Administrator review of selected plans, growth and withdrawals.")
        if (investments.length() == 0) body.addView(text("No investment requests found.", 14f, muted))
        for (i in 0 until investments.length()) {
            val inv = investments.optJSONObject(i) ?: continue
            val item = card()
            item.addView(text(inv.optString("plan_name"), 17f, green, true))
            addProfileField(item, "User", inv.optString("user_email"))
            addProfileField(item, "Invested amount", "R${moneyText(inv.optDouble("invested_amount"))}")
            addProfileField(item, "Plan duration", "${inv.optInt("duration_days")} days (Elapsed: ${inv.optInt("elapsed_days")}d · Remaining: ${inv.optInt("remaining_days")}d)")
            addProfileField(item, "Investment date", inv.optString("investment_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Expiry date", inv.optString("expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Daily projected growth", "R${moneyText(inv.optDouble("daily_growth_amount"))}")
            addProfileField(item, "Projected growth to date", "R${moneyText(inv.optDouble("accrued_projected_growth"))}")
            addProfileField(item, "Current total value", "R${moneyText(inv.optDouble("current_total_value", inv.optDouble("potential_return")))}")
            addProfileField(item, "Potential projected return", "R${moneyText(inv.optDouble("potential_return"))}")
            addProfileField(item, "Status", friendlyInvestmentStatus(inv.optString("status")))
            val wStatus = inv.optString("withdrawal_status").trim()
            if (wStatus.isNotEmpty() && wStatus != "null") {
                addProfileField(item, "Withdrawal status", friendlyInvestmentStatus(wStatus))
                val wAmt = inv.optDouble("withdrawal_amount", 0.0)
                if (wAmt > 0.0) addProfileField(item, "Requested withdrawal", "R${moneyText(wAmt)}")
            }
            if (inv.optString("status") in listOf("PENDING_DEPOSIT", "PENDING_DEMO_DEPOSIT")) {
                item.addView(space(6))
                item.addView(actionButton("APPROVE DEPOSIT", true) {
                    investmentRequest("admin_demo_approve_deposit", mapOf("investment_id" to inv.optString("investment_id"))) {
                        toast(it.optString("message", "Deposit approved."))
                        loadAdminInvestments()
                    }
                })
            }
            if (wStatus in listOf("PENDING_WITHDRAWAL", "PENDING_DEMO_REVIEW")) {
                item.addView(space(6))
                item.addView(actionButton("APPROVE WITHDRAWAL", true) { decideInvestmentWithdrawal(inv, "approve") })
                item.addView(space(6))
                item.addView(actionButton("REJECT WITHDRAWAL", false) { decideInvestmentWithdrawal(inv, "reject") })
            }
            body.addView(item)
            body.addView(space(10))
        }
    }

    private fun decideInvestmentWithdrawal(inv: JSONObject, decision: String) {
        investmentRequest("admin_demo_withdrawal_decision", mapOf(
            "investment_id" to inv.optString("investment_id"),
            "decision" to decision
        )) {
            toast(it.optString("message", "Withdrawal decision saved."))
            loadAdminInvestments()
        }
    }
                    
    // =========================================================================
    // NOTIFICATIONS & HTTP RETRY HELPERS
    // =========================================================================
    private fun loadNotifications() {
        notifications.clear()
        val raw = notifPrefs.getString("items", "").orEmpty()
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                notifications.add(arr.getJSONObject(i))
            }
        } catch (_: Exception) {}
    }

    private fun saveNotifications() {
        val arr = JSONArray()
        notifications.take(150).forEach { arr.put(it) }
        notifPrefs.edit().putString("items", arr.toString()).apply()
    }

    private fun addNotification(page: String, title: String, message: String) {
        loadNotifications()
        val obj = JSONObject()
            .put("page", page)
            .put("title", title)
            .put("message", message)
            .put("time", System.currentTimeMillis() / 1000L)
            .put("read", false)
        notifications.add(0, obj)
        saveNotifications()
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val page = intent?.getStringExtra("open_tab").orEmpty()
        if (page.isNotBlank()) {
            inAccountSubPage = false
            selectedTab = page
            activeScrollView = null
            loadNotifications()
            render()
        }
    }

    private fun notificationCategoryColor(title: String, message: String): Int {
        val combined = "$title $message".uppercase(Locale.US)
        return when {
            combined.contains("EXECUTED") || combined.contains("EXECUTION") -> green
            combined.contains("CLOSED") || combined.contains("CLOSING") -> {
                if (combined.contains("FINAL P/L: +")) green else red
            }
            combined.contains("INVALIDATED") || combined.contains("INVALIDATION") -> red
            combined.contains("DISCONNECT") -> Color.rgb(255, 152, 0)
            combined.contains("CONNECT") -> blue
            else -> yellow
        }
    }

    private fun showNotificationsDialog() {
        loadNotifications()
        val unreadList = notifications.filter { !it.optBoolean("read", false) }
        val displayList = if (unreadList.isNotEmpty()) unreadList else notifications.take(50)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(16), dp(16), dp(16), dp(14))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        headerRow.addView(TextView(this).apply {
            text = if (unreadList.isNotEmpty()) "NOTIFICATIONS (${unreadList.size} UNREAD)" else "NOTIFICATIONS"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(yellow)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(headerRow)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val listCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        if (displayList.isEmpty()) {
            listCol.addView(TextView(this).apply {
                text = "No notifications yet."
                textSize = 14f
                setTextColor(yellow)
                setPadding(0, dp(16), 0, dp(16))
            })
        } else {
            displayList.forEach { n ->
                val title = n.optString("title")
                val body = n.optString("message").ifBlank { n.optString("body") }
                val timeStr = formatDateTime(n.optLong("time"))
                val itemColor = notificationCategoryColor(title, body)
                val isUnread = !n.optBoolean("read", false)

                val itemBox = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.BLACK)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = rounded(Color.BLACK, itemColor, 8)
                }
                itemBox.addView(TextView(this).apply {
                    text = "${if (isUnread) "● " else ""}$title · $timeStr"
                    textSize = 12.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(itemColor)
                })
                if (body.isNotBlank()) {
                    itemBox.addView(TextView(this).apply {
                        text = body
                        textSize = 12f
                        setTextColor(itemColor)
                        setPadding(0, dp(3), 0, 0)
                    })
                }
                listCol.addView(itemBox)
                listCol.addView(space(8))
            }
        }
        scroll.addView(listCol)
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(360)))
        root.addView(space(10))

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        lateinit var dialog: AlertDialog

        val btnRead = Button(this).apply {
            text = "READ"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            background = rounded(green, green, 8)
            setOnClickListener {
                notifications.forEach { it.put("read", true) }
                saveNotifications()
                connectionService?.clearAlertNotifications()
                dialog.dismiss()
                render()
            }
        }

        val btnClear = Button(this).apply {
            text = "CLEAR"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = rounded(red, red, 8)
            setOnClickListener {
                notifications.clear()
                saveNotifications()
                connectionService?.clearAlertNotifications()
                dialog.dismiss()
                render()
            }
        }

        val btnClose = Button(this).apply {
            text = "CLOSE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(yellow)
            background = rounded(Color.BLACK, yellow, 8)
            setOnClickListener {
                dialog.dismiss()
                render()
            }
        }

        btnRow.addView(btnRead, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(spaceWidth(8))
        btnRow.addView(btnClear, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(spaceWidth(8))
        btnRow.addView(btnClose, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(btnRow)

        dialog = AlertDialog.Builder(this)
            .setView(root)
            .create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
        dialog.show()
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

    private fun currentDeviceFields(): Map<String, String> = mapOf(
        "device_id" to currentDeviceId(),
        "device_name" to currentDeviceName(),
        "device_type" to "Android app",
        "platform" to "Android ${Build.VERSION.RELEASE.orEmpty()}".trim(),
        "timezone" to TimeZone.getDefault().id,
        "locale" to Locale.getDefault().toLanguageTag()
    )

    private fun engineRequest(
        action: String,
        params: Map<String, String> = emptyMap(),
        onResult: (JSONObject) -> Unit
    ) {
        postForm(engineApiUrl, action, params, onResult)
    }

    private fun fetchActiveDevices(force: Boolean = false) {
        if (!platformAuthenticated || platformToken.isBlank() || activeDevicesInFlight) return
        val now = System.currentTimeMillis()
        if (!force && now - activeDevicesLastFetchMs < 30_000L) return
        activeDevicesLastFetchMs = now
        activeDevicesInFlight = true
        engineRequest("list_devices", currentDeviceFields()) { result ->
            activeDevicesInFlight = false
            if (result.optBoolean("ok")) {
                activeDevices = result.optJSONArray("active_devices") ?: JSONArray()
                recentDevices = result.optJSONArray("recent_devices") ?: JSONArray()
                activeDevicesStatus = "${activeDevices.length()} active now · ${recentDevices.length()} recently active"
            } else {
                activeDevicesStatus = result.optString(
                    "message",
                    "Active devices could not be loaded."
                )
            }
            activeDevicesCardView?.let { populateActiveDevicesCard(it) }
        }
    }

    private fun deviceAgeText(ageSeconds: Long): String = when {
        ageSeconds < 60L -> "just now"
        ageSeconds < 3600L -> "${ageSeconds / 60L} min ago"
        ageSeconds < 86400L -> "${ageSeconds / 3600L} hr ago"
        else -> "${ageSeconds / 86400L} day(s) ago"
    }

    private fun addActiveDevicesCard(body: LinearLayout) {
        val deviceCard = card()
        activeDevicesCardView = deviceCard
        body.addView(deviceCard)
        populateActiveDevicesCard(deviceCard)
        fetchActiveDevices(false)
    }

    private fun populateActiveDevicesCard(deviceCard: LinearLayout) {
        deviceCard.removeAllViews()
        deviceCard.addView(text("ACTIVE DEVICES ON THIS ACCOUNT", 13f, cyan, true))
        deviceCard.addView(space(4))
        deviceCard.addView(text(
            "Devices active in the last 5 minutes, with device name, time and place where available.",
            12f,
            if (darkInterface) Color.WHITE else muted
        ))
        deviceCard.addView(space(4))
        deviceCard.addView(text(activeDevicesStatus, 12f, yellow, true))
        deviceCard.addView(space(8))

        fun addDevice(device: JSONObject) {
            val active = device.optBoolean("active")
            val current = device.optBoolean("is_current")
            val name = device.optString("device_name", "Unknown device").ifBlank { "Unknown device" }
            val lastSeen = device.optLong("last_seen_at", 0L)
            val age = device.optLong("age_seconds", -1L)
            val place = device.optString("place", "Place unavailable").ifBlank { "Place unavailable" }
            val platform = listOf(
                device.optString("device_type"),
                device.optString("platform")
            ).filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val ip = device.optString("ip_masked")
            deviceCard.addView(text(
                "$name${if (current) " · THIS DEVICE" else ""}",
                15f,
                if (active) green else ink,
                true
            ))
            deviceCard.addView(text(
                if (active) "ACTIVE NOW" else "LAST ACTIVE ${if (age >= 0L) deviceAgeText(age) else ""}".trim(),
                11f,
                if (active) green else yellow,
                true
            ))
            deviceCard.addView(text("Time: ${formatDateTime(lastSeen)}", 13f, ink))
            deviceCard.addView(text("Place: $place", 13f, ink))
            if (platform.isNotBlank()) deviceCard.addView(text(platform, 12f, muted))
            if (ip.isNotBlank()) deviceCard.addView(text("Network IP: $ip", 12f, muted))
            deviceCard.addView(divider())
        }

        if (activeDevices.length() == 0 && recentDevices.length() == 0) {
            deviceCard.addView(text(
                if (activeDevicesInFlight) "Loading devices..." else "No active devices returned yet. Tap refresh.",
                13f,
                muted
            ))
        } else {
            for (i in 0 until activeDevices.length()) {
                activeDevices.optJSONObject(i)?.let { addDevice(it) }
            }
            if (recentDevices.length() > 0) {
                deviceCard.addView(text("RECENTLY ACTIVE DEVICES", 12f, cyan, true))
                deviceCard.addView(space(6))
                for (i in 0 until recentDevices.length()) {
                    recentDevices.optJSONObject(i)?.let { addDevice(it) }
                }
            }
        }
        deviceCard.addView(actionButton("REFRESH ACTIVE DEVICES", false) {
            activeDevicesStatus = "Refreshing active devices..."
            populateActiveDevicesCard(deviceCard)
            fetchActiveDevices(true)
        })
    }

    private fun platformRequest(action: String, params: Map<String, String> = emptyMap(), onResult: (JSONObject) -> Unit) {
        postForm(platformAuthUrl, action, params, onResult)
    }

    private fun investmentRequest(action: String, params: Map<String, String> = emptyMap(), onResult: (JSONObject) -> Unit) {
        postForm(investmentApiUrl, action, params) { json ->
            if (!json.optBoolean("ok")) {
                toast(json.optString("message", "Investment request could not be completed."))
            } else {
                onResult(json)
            }
        }
    }

    private fun postForm(url: String, action: String, params: Map<String, String>, onResult: (JSONObject) -> Unit) {
        postFormWithRetry(url, action, params, 1, onResult)
    }

    private fun postFormWithRetry(url: String, action: String, params: Map<String, String>, attempt: Int, onResult: (JSONObject) -> Unit) {
        val form = FormBody.Builder().add("action", action)
        params.forEach { (k, v) -> form.add(k, v) }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Connection", "close")
            .post(form.build())
        if (platformToken.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $platformToken")
        }
        httpClient.newCall(reqBuilder.build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val readOnly = action == "profile" || action.startsWith("get") || action.startsWith("list") || action.startsWith("my") || action.startsWith("fetch") || action.startsWith("view") || action.startsWith("check")
                if (readOnly && attempt < 3) {
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        postFormWithRetry(url, action, params, attempt + 1, onResult)
                    }, 1200L * attempt)
                    return
                }
                runOnUiThread {
                    val msg = "Unable to contact the account server (${e.javaClass.simpleName}). Check your connection and try again."
                    toast(msg)
                    onResult(JSONObject().put("ok", false).put("message", msg))
                }
            }
            override fun onResponse(call: Call, response: Response) {
                val raw = response.use { it.body?.string().orEmpty() }
                runOnUiThread {
                    val parsed = try {
                        JSONObject(raw)
                    } catch (_: Exception) {
                        JSONObject().put("ok", false).put("message", "Server error (HTTP ${response.code}). Please try again.")
                    }
                    onResult(parsed)
                }
            }
        })
    }
        // =========================================================================
    // UI & FORMATTING HELPERS
    // =========================================================================
    private fun accountSubPage(title: String, subtitle: String): LinearLayout {
        inAccountSubPage = true
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageColor)
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        body.addView(text(title, 20f, cyan, true))
        body.addView(text(subtitle, 12f, if (darkInterface) Color.WHITE else muted))
        body.addView(space(10))
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val backBar = LinearLayout(this).apply {
            setPadding(dp(16), dp(8), dp(16), dp(12))
            setBackgroundColor(pageColor)
        }
        backBar.addView(actionButton("BACK TO ACCOUNTS", false) {
            inAccountSubPage = false
            selectedTab = "Accounts"
            activeScrollView = null
            render()
        })
        root.addView(backBar)
        setContentView(root)
        return body
    }

    private fun toggleAutoTrading() {
        if (!autoTradingEnabled && executionMode.equals("REAL", true)) {
            AlertDialog.Builder(this)
                .setTitle("Enable auto trading on REAL?")
                .setMessage("The engine will place real-money trades automatically on your connected REAL account.")
                .setPositiveButton("Enable") { _, _ ->
                    autoTradingEnabled = true
                    connectionService?.setAutoTrading(true)
                    render()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            autoTradingEnabled = !autoTradingEnabled
            connectionService?.setAutoTrading(autoTradingEnabled)
            render()
        }
    }

    private fun autoTradeButton(): Button {
        return Button(this).apply {
            text = if (autoTradingEnabled) "AUTO TRADING: ON" else "AUTO TRADING: OFF"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            background = rounded(if (autoTradingEnabled) green else red, if (autoTradingEnabled) green else red, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { toggleAutoTrading() }
        }
    }

    private fun settingRow(label: String, value: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            setPadding(0, dp(10), 0, dp(10))
            if (value.length > 28) {
                orientation = LinearLayout.VERTICAL
                addView(text(label, 14f, green, true))
                addView(space(3))
                addView(text(value, 13f, ink))
            } else {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    text(label, 14f, green, true),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(12) }
                )
                addView(text(value, 13f, ink).apply { gravity = Gravity.END })
            }
            setOnClickListener { onClick() }
        }
    }

    private fun addProfileField(parent: LinearLayout, label: String, value: String) {
        parent.addView(text(label.uppercase(Locale.US), 10.5f, green, true))
        parent.addView(text(value.ifBlank { "Not provided" }, 14f, ink))
        parent.addView(space(6))
    }

    private fun authInput(hintText: String, type: Int): EditText {
        return EditText(this).apply {
            hint = hintText
            inputType = type
            textSize = 15f
            setTextColor(if (darkInterface) Color.WHITE else Color.BLACK)
            setHintTextColor(muted)
            background = rounded(if (darkInterface) Color.rgb(2, 13, 8) else Color.WHITE, lineColor, 10)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
    }

    private fun actionButton(label: String, primary: Boolean = true, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            setTextColor(if (primary) Color.WHITE else green)
            background = rounded(
                if (primary) green else if (darkInterface) Color.rgb(8, 42, 28) else Color.rgb(235, 247, 241),
                if (primary) green else if (darkInterface) lineColor else Color.rgb(210, 235, 222),
                10
            )
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnClickListener { action() }
        }
    }

    private fun card(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardColor, lineColor, 14)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
    }

    private fun pill(label: String, live: Boolean): TextView {
        return TextView(this).apply {
            text = label
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (live) Color.BLACK else cyan)
            background = rounded(if (live) green else Color.WHITE, if (live) green else cyan, 18)
            setPadding(dp(12), dp(5), dp(12), dp(5))
        }
    }

    private fun text(value: String, sizeSp: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = value
            textSize = sizeSp
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(lineColor)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        }
    }

    private fun space(dpHeight: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(-1, dp(dpHeight))
    }

    private fun spaceWidth(dpWidth: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(dpWidth), 1)
    }

    private fun rounded(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    
private fun toast(message: String) {
Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
    private fun displayIndexName(symbol: String): String = when (symbol) {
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

    private fun indexColor(symbol: String): Int = when (symbol) {
        "R_10", "1HZ10V", "1HZ15V" -> blue
        "R_25", "1HZ25V", "1HZ30V" -> green
        "R_50", "1HZ50V" -> cyan
        "R_75", "1HZ75V", "1HZ90V" -> red
        "R_100", "1HZ100V" -> purple
        else -> yellow
    }
private fun formatPrice(symbol: String, value: Double): String {
val decimals = when (symbol) {
"R_10", "R_25" -> 3
"R_50" -> 4
else -> 2
}
return String.format(Locale.US, "%,.${decimals}f", value)
}
private fun formatMoney(amount: Double, currency: String): String {
val scale = if (currency.equals("BTC", true)) 8 else 2
return "${String.format(Locale.US, "%.${scale}f", amount)} $currency"
}
private fun formatSignedMoney(amount: Double): String {
val sign = if (amount > 0.0) "+" else ""
val scale = if (accountCurrency.equals("BTC", true)) 8 else 2
return "$sign${String.format(Locale.US, "%.${scale}f", amount)} $accountCurrency"
}
private fun formatStake(amount: Double): String = formatMoney(amount, accountCurrency)
private fun moneyText(amount: Double): String = String.format(Locale.US, "%,.2f", amount)
private fun formatDateTime(epochSeconds: Long): String {
if (epochSeconds <= 0L) return "TIME NOT RECORDED"
val fmt = SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
return fmt.format(Date(epochSeconds * 1000L))
}
                                 }
                                 

