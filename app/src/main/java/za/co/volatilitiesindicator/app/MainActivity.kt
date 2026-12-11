// START MainActivity.kt — PART 1 OF 7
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
import java.util.UUID
import java.util.concurrent.TimeUnit

typealias OrderBlockState = DerivConnectionService.OrderBlockState
typealias Position = DerivConnectionService.Position

class MainActivity : Activity() {

    private var connectionService: DerivConnectionService? = null
    private var isBound = false

    private val indexes = listOf("R_10", "R_25", "R_50", "R_75", "R_100")
    private val latestPrices = HashMap(mapOf("R_10" to 0.0)).apply { clear() }
    private val candlesByIndex = HashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    private val m15CandlesByIndex = HashMap(mapOf("R_10" to listOf(DerivApiClient.Candle(0L, 0.0, 0.0, 0.0, 0.0)))).apply { clear() }
    private val dailyLevels = HashMap(mapOf("R_10" to (0.0 to 0.0))).apply { clear() }
    private val positions = HashMap(mapOf("init" to Position("init", "R_10", "RISE", "ORIGINAL", 0.0))).apply { clear() }
    private val orderBlocks = HashMap(mapOf("init" to OrderBlockState("RISE", 0.0, 0.0, 0L))).apply { clear() }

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

    private val tradePlViews = HashMap(mapOf("init" to null as TextView?)).apply { clear() }
    private val tradeTrailViews = HashMap(mapOf("init" to null as TextView?)).apply { clear() }
    private var tradeLedgerView: TextView? = null
    private var homeBalanceView: TextView? = null
    private var homePlSummaryView: TextView? = null

    private var marketFeedConnected = false
    private var accountConnected = false
    private var accountLabel = "Not connected"
    private var balanceLabel = "Balance unavailable"
    private var executionMode = "DEMO"
    private var availableBalance = 0.0
    private var dailyCapital = 0.0
    private var accountCurrency = "USD"
    private var tradingDayKey = ""
    private var autoTradingEnabled = true
    private var darkInterface = true

    private var selectedTab = "Home"
    private var renderedTab = ""
    private var activeScrollView: ScrollView? = null
    private var pendingProofType = "subscription"
    private var pendingProofUserId = ""

    private var platformAuthenticated = false
    private var platformToken = ""
    private var platformUser = JSONObject()
    private var platformUserName = ""
    private var platformUserRole = "user"
    private var selectedRegistrationRole = "user"

    private val notifications = ArrayList(listOf(JSONObject())).apply { clear() }

    private val settingsPrefs by lazy { getSharedPreferences("vi_settings", MODE_PRIVATE) }
    private val oauthPrefs by lazy { SecureTokenStore.oauthPrefs(this) }
    private val platformPrefs by lazy { SecureTokenStore.platformPrefs(this) }
    private val notifPrefs by lazy { getSharedPreferences("vi_notifications", MODE_PRIVATE) }
    private val tradePrefs get() = getSharedPreferences(
        "vi_trade_engine_${executionMode.lowercase(Locale.US)}_${(connectionService?.activeAccountId ?: "").ifBlank { "default" }}",
        MODE_PRIVATE
    )

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val platformAuthUrl = "https://" + "volatilitiesindicator.org.za/mobile-auth.php"
    private val investmentApiUrl = "https://" + "volatilitiesindicator.org.za/investment-api.php"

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
        darkInterface = settingsPrefs.getBoolean("dark_interface", true)
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", true)
        executionMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        platformToken = platformPrefs.getString("token", "").orEmpty()
        loadNotifications()

        if (platformToken.isNotBlank()) {
            verifyPlatformSession()
        } else {
            showPlatformAuthScreen(false, "")
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOAuthCallback(intent?.data)
        handleNotificationIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (platformAuthenticated && !isBound) {
            bindDerivService()
        }
        syncFromService()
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
            syncFromService()
            val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
            val tokenKey = if (savedMode == "REAL") "real_token" else "demo_token"
            val savedToken = oauthPrefs.getString(tokenKey, "").orEmpty()
            if (savedToken.isNotBlank() && connectionService?.accountConnected != true) {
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
// END MainActivity.kt — PART 1 OF 7
// START MainActivity.kt — PART 2 OF 7
    private val serviceCallback = object : DerivApiClient.Callback {
        override fun onConnecting(message: String) {
            runOnUiThread {
                accountConnected = false
                accountLabel = message
                if (platformAuthenticated) {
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
                if (!wasAlreadyConnected) {
                    addNotification("Accounts", "Deriv account connected", "$accountLabel is connected.")
                }
                if (platformUserRole == "investor" || platformUserRole == "trader") {
                    selectedTab = "Trade"
                }
                toast("Deriv $executionMode account connected.")
                activeScrollView = null
                render()
            }
        }

        override fun onBalance(balance: Double, currency: String) {
            runOnUiThread {
                availableBalance = balance
                accountCurrency = currency
                balanceLabel = formatMoney(balance, currency)
                syncFromService()
                homeBalanceView?.text = balanceLabel
                if (selectedTab == "Trade") {
                    updateTradeTabLive()
                }
            }
        }

        override fun onTick(symbol: String, quote: Double, epoch: Long) {
            runOnUiThread {
                latestPrices[symbol] = quote
                marketFeedConnected = true
                connectionService?.orderBlocks?.get(symbol)?.let { orderBlocks[symbol] = it }
                if (selectedTab == "Home") {
                    updateIndexCardLive(symbol)
                }
            }
        }

        override fun onCandles(symbol: String, candles: List<DerivApiClient.Candle>) {
            runOnUiThread {
                candlesByIndex[symbol] = candles
                syncFromService()
                if (selectedTab == "Home") {
                    updateIndexCardLive(symbol)
                }
            }
        }

        override fun onM15Candles(symbol: String, candles: List<DerivApiClient.Candle>) {
            runOnUiThread {
                m15CandlesByIndex[symbol] = candles
                syncFromService()
                if (selectedTab == "Home") {
                    updateIndexCardLive(symbol)
                }
            }
        }

        override fun onMarketDataError(symbol: String, message: String) {
            runOnUiThread {
                toast("${displayIndexName(symbol)}: $message")
            }
        }

        override fun onError(message: String) {
            runOnUiThread {
                toast(message)
            }
        }

        override fun onTradeData(json: JSONObject) {
            runOnUiThread {
                val prevOpenCount = positions.values.count { it.status != "CLOSED" && !it.status.startsWith("ERROR") }
                syncFromService()
                val newOpenCount = positions.values.count { it.status != "CLOSED" && !it.status.startsWith("ERROR") }
                if (selectedTab == "Trade") {
                    if (prevOpenCount != newOpenCount) {
                        render()
                    } else {
                        updateTradeTabLive()
                    }
                } else if (selectedTab == "Home") {
                    if (prevOpenCount != newOpenCount) {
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
                if (platformAuthenticated) {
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
                bindDerivService()
                val savedMode = if (oauthPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
                val tokenKey = if (savedMode == "REAL") "real_token" else "demo_token"
                val hasSavedDerivToken = oauthPrefs.getString(tokenKey, "").orEmpty().isNotBlank()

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
                platformToken = ""
                platformPrefs.edit().remove("token").apply()
                showPlatformAuthScreen(false, result.optString("message", "Please sign in."))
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
bindDerivService()
when (platformUserRole) {
"admin" -> showDerivRequiredScreen()
"investor", "trader" -> showInvestorDerivScreen()
else -> openUserProfile()
}
}
}
private fun signOutPlatform() {
platformRequest("logout") { }
platformAuthenticated = false
platformToken = ""
platformUser = JSONObject()
platformUserName = ""
platformUserRole = "user"
platformPrefs.edit().remove("token").apply()
oauthPrefs.edit().remove("real_token").remove("demo_token").remove("pkce_verifier").remove("oauth_state").apply()
accountConnected = false
accountLabel = "Not connected"
balanceLabel = "Balance unavailable"
availableBalance = 0.0
dailyCapital = 0.0
tradingDayKey = ""
positions.clear()
orderBlocks.clear()
activeScrollView = null
connectionService?.let { svc ->
svc.client.disconnectAccount()
svc.accountConnected = false
svc.activeAccountId = ""
svc.availableBalance = 0.0
svc.dailyCapital = 0.0
svc.tradingDayKey = ""
svc.positions.clear()
svc.orderBlocks.clear()
svc.setPlatformUser("")
}
showPlatformAuthScreen(false, "Signed out.")
}
// END MainActivity.kt — PART 2 OF 7
// START MainActivity.kt — PART 3 OF 7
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
            text = "Connect your Deriv DEMO or REAL account to monitor live ticks, 6-stage setups, and automated trades."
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

        oauthPrefs.edit()
            .putString("oauth_mode", normalizedMode)
            .putString("pkce_verifier", verifier)
            .putString("oauth_state", state)
            .apply()
        svc.switchExecutionMode(normalizedMode)

        val uri = Uri.parse(DerivApiClient.OAUTH_AUTH_URL).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", DerivApiClient.clientId(normalizedMode))
            .appendQueryParameter("redirect_uri", DerivApiClient.OAUTH_REDIRECT_URI)
            .appendQueryParameter("scope", DerivApiClient.OAUTH_SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
        startActivity(Intent(Intent.ACTION_VIEW, uri))
    }

    private fun handleOAuthCallback(uri: Uri?) {
        if (uri == null || uri.scheme != "volatilitiesindicator" || uri.host != "oauth-callback") return
        val svc = connectionService ?: return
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
                val raw = response.body?.string().orEmpty()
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
                        .apply()
                    svc.switchExecutionMode(mode, forceReload = true)
                    svc.client.connectWithAccessToken(accessToken, mode)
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
                toast("Market candles & setups refreshed.")
            }
        }
        topBar.addView(refreshBtn)
        topBar.addView(spaceWidth(8))

        val unreadCount = notifications.count { !it.optBoolean("read", false) }
        val bellBtn = TextView(this).apply {
            text = if (unreadCount > 0) "🔔 $unreadCount" else "🔔"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(cyan)
            background = rounded(if (darkInterface) Color.BLACK else Color.WHITE, lineColor, 20)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { showNotificationsDialog() }
}
topBar.addView(bellBtn)
root.addView(topBar)
val prevScrollY = activeScrollView?.scrollY ?: 0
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
// END MainActivity.kt — PART 3 OF 7

