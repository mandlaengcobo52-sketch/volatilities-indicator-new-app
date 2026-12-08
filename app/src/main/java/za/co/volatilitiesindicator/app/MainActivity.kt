package za.co.volatilitiesindicator.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

private typealias OrderBlockState = DerivConnectionService.OrderBlockState
private typealias Position = DerivConnectionService.Position

class MainActivity : Activity(), DerivApiClient.Callback {
    
    private var darkInterface = true
    private val brightYellow = Color.rgb(255, 214, 0)
    private val ink: Int get() = if (darkInterface) brightYellow else Color.rgb(28, 39, 51)
    private val muted: Int get() = if (darkInterface) brightYellow else Color.rgb(28, 39, 51)
    private val whiteText: Int get() = if (darkInterface) brightYellow else red
    private val green = Color.rgb(0, 200, 83)
    private val red = Color.rgb(244, 67, 54)
    private val amber: Int get() = if (darkInterface) Color.rgb(77, 208, 225) else Color.rgb(106, 27, 154)
    private val gold: Int get() = if (darkInterface) Color.rgb(77, 208, 225) else Color.rgb(106, 27, 154)
    private val blue = Color.rgb(33, 150, 243)
    private val pageColor: Int get() = if (darkInterface) Color.rgb(0, 7, 5) else Color.rgb(245, 247, 250)
    private val cardColor: Int get() = if (darkInterface) Color.rgb(5, 25, 18) else Color.WHITE
    private val lineColor: Int get() = green
    private lateinit var content: LinearLayout
    private var selectedTab = "Home"
    private var renderedTab = ""
    private var pageScrollView: ScrollView? = null
    private val scrollPositions = mutableMapOf<String, Int>()
    private val settingsPrefs by lazy { getSharedPreferences("vi_settings", MODE_PRIVATE) }
    private var autoTradingEnabled = true
    private val indexes = listOf("R_10", "R_25", "R_50", "R_75", "R_100")

    private val latestPrices: Map<String, Double> get() = derivService?.latestPrices ?: emptyMap()
    private val candlesByIndex: Map<String, List<DerivApiClient.Candle>> get() = derivService?.candlesByIndex ?: emptyMap()
    private val m15CandlesByIndex: Map<String, List<DerivApiClient.Candle>> get() = derivService?.m15CandlesByIndex ?: emptyMap()
    private val dailyLevels: Map<String, Pair<Double, Double>> get() = derivService?.dailyLevels ?: emptyMap()
    private val positions: MutableMap<String, Position> get() = derivService?.positions ?: mutableMapOf()
    private val orderBlocks: Map<String, OrderBlockState> get() = derivService?.orderBlocks ?: emptyMap()

    private val h1MarketStructure: Map<String, String> get() = derivService?.h1MarketStructure ?: emptyMap()
    private val h1SweepLevel: Map<String, Double> get() = derivService?.h1SweepLevel ?: emptyMap()
    private val h1SweepTime: Map<String, Long> get() = derivService?.h1SweepTime ?: emptyMap()
    private val h1ChochLevel: Map<String, Double> get() = derivService?.h1ChochLevel ?: emptyMap()
    private val h1ChochTime: Map<String, Long> get() = derivService?.h1ChochTime ?: emptyMap()
    private val h1BosLevel: Map<String, Double> get() = derivService?.h1BosLevel ?: emptyMap()
    private val h1BosTime: Map<String, Long> get() = derivService?.h1BosTime ?: emptyMap()
    private val touchedOrderBlockEpochs: Map<String, Long> get() = derivService?.touchedOrderBlockEpochs ?: emptyMap()

    private val priceViews = mutableMapOf<String, TextView>()
    private val h1ChartAuditViews = mutableMapOf<String, TextView>()
    private val indexStatusViews = mutableMapOf<String, TextView>()
    private val marketStatusViews = mutableMapOf<String, TextView>()
    private val qualifiedStagesViews = mutableMapOf<String, TextView>()
    private val masterDecisionViews = mutableMapOf<String, TextView>()
    private val levelStatusViews = mutableMapOf<String, TextView>()
    private val highLevelViews = mutableMapOf<String, TextView>()
    private val lowLevelViews = mutableMapOf<String, TextView>()
    private val recoveryStatusViews = mutableMapOf<String, LinearLayout>()
    private val tradeRecoveryStatusViews = mutableMapOf<String, LinearLayout>()
    private val mssStatusViews = mutableMapOf<String, TextView>()
    private val chochStatusViews = mutableMapOf<String, TextView>()

    private data class AppNotification(
        val id: Long,
        val page: String,
        val title: String,
        val message: String,
        val timestamp: Long,
        var read: Boolean = false
    )

    private val appNotifications = mutableListOf<AppNotification>()
    private val notificationPrefs by lazy { getSharedPreferences("vi_notifications", MODE_PRIVATE) }
    private val notificationChannelId = "vi_app_alerts"
    private val notificationPermissionRequest = 9001
    private val paymentProofPickerRequest = 9107

    private var marketFeedConnected = false
    private var accountConnected = false
    private var accountLabel = "Not connected"
    private var accountBalanceLabel = "Balance unavailable"
    private var availableBalance = 0.0
    private var executionMode = "DEMO"
    private var accountStatusView: TextView? = null
    private var accountOpenPlView: TextView? = null
    private var accountClosedPlView: TextView? = null
    private var accountTotalPlView: TextView? = null
    private var accountBalanceView: TextView? = null
    private var accountIdView: TextView? = null
    private var accountActionButton: Button? = null
    
    private val prefs by lazy { SecureTokenStore.oauthPrefs(this) }
        
        
        
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val platformPrefs by lazy { SecureTokenStore.platformPrefs(this) }   
    private val platformHost = "www.volatilitiesindicator.org.za"
    private val platformAuthUrl = "https://$platformHost/" + "mobile-auth.php"
    private val investmentApiUrl = "https://$platformHost/" + "investment-api.php"
    
    
    private var platformAuthToken = ""
    private var platformAuthenticated = false
    private var platformAuthBusy = false
    private var platformUserName = ""
    private var platformUserRole = "user"
    private var platformUser = JSONObject()
    private var oauthState = ""
    private var codeVerifier = ""
    private var feedPillView: TextView? = null
    private var notificationBellView: TextView? = null
    private var derivService: DerivConnectionService? = null
    private var serviceBound = false

    private var dailyCapital = 0.0
    private var accountCurrency = "USD"
    private var tradingDayKey = ""
    private var tradeStatusView: TextView? = null
    private val tradeStatusViews = mutableMapOf<String, TextView>()
    private val tradeProfitViews = mutableMapOf<String, TextView>()
    private val tradeTrailingViews = mutableMapOf<String, TextView>()
    private val tradeCountdownViews = mutableMapOf<String, TextView>()
    private val countdownHandler = Handler(Looper.getMainLooper())
    private val countdownTask = object : Runnable {
        override fun run() {
            updateRunningTradeCountdowns()
            countdownHandler.postDelayed(this, 1_000L)
        }
    }

    private val tradePrefs get() = getSharedPreferences(
        "vi_trade_engine_${executionMode.lowercase(Locale.US)}", MODE_PRIVATE
    )

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? DerivConnectionService.LocalBinder)?.getService() ?: return
            derivService = service
            service.attachActivity(this@MainActivity)

            executionMode = if (prefs.getString("oauth_mode", executionMode).equals("REAL", true)) "REAL" else "DEMO"
            service.switchExecutionMode(executionMode)
            service.setAutoTrading(autoTradingEnabled)

            marketFeedConnected = service.marketFeedConnected
            accountConnected = service.accountConnected
            if (service.dailyCapital > 0.0) dailyCapital = service.dailyCapital
            if (service.availableBalance > 0.0) {
                availableBalance = service.availableBalance
                accountCurrency = service.accountCurrency
                accountBalanceLabel = String.format(Locale.US, "%.2f %s", availableBalance, accountCurrency)
            }

            val tokenKey = if (executionMode == "REAL") "real_token" else "demo_token"
            val savedToken = prefs.getString(tokenKey, "").orEmpty()

            if (service.client.isConnected()) {
                val activeAccountId = service.client.getAccountId()
                val activeMode = service.client.getAccountType()
                                if (!activeAccountId.isNullOrBlank()) {
                    val normalizedActiveMode = if (activeMode.equals("REAL", true)) "REAL" else "DEMO"
                    if (executionMode != normalizedActiveMode) {
                        executionMode = normalizedActiveMode
                        prefs.edit().putString("oauth_mode", executionMode).apply()
                        service.switchExecutionMode(executionMode)
                    }
                    accountConnected = true
                    accountLabel = "$activeAccountId ($executionMode)"
                                    
                    service.client.requestBalance()
                    service.client.requestOpenTrades()
                    runOnUiThread {
                        accountStatusView?.text = "CONNECTED"
                        accountStatusView?.setTextColor(green)
                        accountIdView?.text = accountLabel
                        accountActionButton?.text = "ACCOUNT OPTIONS"
                        
                        if (::content.isInitialized) render()
                    }
                } else {
                    accountConnected = false
                    try { service.client.disconnectAccount() } catch (_: Exception) {}
                    if (savedToken.isNotBlank()) {
                        service.client.ensureConnectedOnResume(savedToken, executionMode)
                    }
                }
            } else if (savedToken.isNotBlank()) {
                service.client.ensureConnectedOnResume(savedToken, executionMode)
            }
            runOnUiThread { updateConnectionLabels("Connected to background engine") }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            derivService?.detachActivity(this@MainActivity)
            derivService = null
            serviceBound = false
            marketFeedConnected = false
            runOnUiThread { updateConnectionLabels("Market feed disconnected") }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkInterface = settingsPrefs.getBoolean("dark_interface", true)
        autoTradingEnabled = settingsPrefs.getBoolean("auto_trading_enabled", true)
        executionMode = if (prefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
        window.statusBarColor = pageColor
        window.navigationBarColor = if (darkInterface) Color.rgb(19, 25, 33) else Color.WHITE
        window.decorView.systemUiVisibility = if (darkInterface) 0 else
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        tradingDayKey = ""
        activateAccountMode(executionMode)
        loadNotifications()
        createNotificationChannel()
        requestNotificationPermissionIfNeeded()
        handleNotificationIntent(intent, false)
        platformAuthToken = platformPrefs.getString("token", "").orEmpty()
        if (platformAuthToken.isNotBlank()) {
            verifyPlatformSession()
        } else {
            showPlatformAuthScreen(false)
        }
        handleOAuthCallback(intent)
    }

    private fun verifyPlatformSession() {
        platformAuthBusy = true

        fun attemptVerify(attempt: Int) {
            val request = Request.Builder()
                .url(platformAuthUrl)
                .header("Authorization", "Bearer $platformAuthToken")
                .post(FormBody.Builder().add("action", "profile").build())
                .build()
            httpClient.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (attempt < 4) {
                        Handler(Looper.getMainLooper()).postDelayed({ attemptVerify(attempt + 1) }, 1000L)
                        return
                    }
                    runOnUiThread {
                        platformAuthBusy = false
                        showPlatformAuthScreen(false, "Unable to verify your account. Check your internet connection and try again.")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val raw = response.body?.string().orEmpty()
                    val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                    runOnUiThread {
                        platformAuthBusy = false
                        if (response.isSuccessful && json.optBoolean("ok")) {
                            platformAuthenticated = true
                            platformUser = json.optJSONObject("user") ?: JSONObject()
                            platformUserName = platformUser.optString("full_name")
                            platformUserRole = platformUser.optString("role", "user").lowercase(Locale.US)
                            val savedMode = if (prefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
                            val savedTokenKey = if (savedMode == "REAL") "real_token" else "demo_token"
                            val hasSavedDerivToken = prefs.getString(savedTokenKey, "").orEmpty().isNotBlank()
                            if (hasSavedDerivToken) {
                                executionMode = savedMode
                                startMarketFeedService()
                            }

                          when (platformUserRole) {
                                "admin" -> {
                                    if (hasSavedDerivToken) showDerivRestoringScreen()
                                    else showDerivRequiredScreen()
                                }
                                "investor", "trader" -> {
                                    if (hasSavedDerivToken) showDerivRestoringScreen()
                                    else showInvestorDerivScreen()
                                }
                                else -> openUserProfile()
                            }
                        } else {
                            platformPrefs.edit().remove("token").apply()
                            platformAuthToken = ""
                            platformAuthenticated = false
                            showPlatformAuthScreen(false, json.optString("message", "Please sign in again."))
                        }
                        response.close()
                    }
                }
            })
        }

        attemptVerify(1)
    }

    private fun submitPlatformAuth(isRegister: Boolean, fields: List<EditText>, status: TextView, submit: Button, selectedRole: String = "user") {
        if (platformAuthBusy) return
        val values = fields.map { it.text.toString().trim() }
        val bodyBuilder = FormBody.Builder().add("action", if (isRegister) "register" else "login")
        if (isRegister) {
            if (values.size != 6 || values.any { it.isBlank() }) { status.text = "Please complete every field."; return }
            bodyBuilder.add("first_name", values[0]).add("surname", values[1]).add("email", values[2])
                .add("phone", values[3]).add("password", values[4]).add("password_confirm", values[5])
                .add("role", selectedRole)
        } else {
            if (values.size != 2 || values.any { it.isBlank() }) { status.text = "Enter your email and password."; return }
            bodyBuilder.add("email", values[0]).add("password", values[1])
        }
        val formBody = bodyBuilder.build()
        platformAuthBusy = true
        submit.isEnabled = false
        status.text = if (isRegister) "Submitting registration…" else "Signing in…"

        fun attemptAuth(attempt: Int) {
            val request = Request.Builder().url(platformAuthUrl).post(formBody).build()
            httpClient.newCall(request).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (attempt < 4) {
                        runOnUiThread { status.text = "Reconnecting (attempt ${attempt + 1}/4)…" }
                        Handler(Looper.getMainLooper()).postDelayed({ attemptAuth(attempt + 1) }, 1000L)
                        return
                    }
                    runOnUiThread {
                        platformAuthBusy = false
                        submit.isEnabled = true
                        status.text = "Connection failed. Please check your signal and try again."
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val raw = response.body?.string().orEmpty()
                    val json = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                    runOnUiThread {
                        platformAuthBusy = false
                        submit.isEnabled = true
                        val message = json.optString("message", "The request could not be completed.")
                        if (response.isSuccessful && json.optBoolean("ok")) {
                            
if (isRegister) {
status.text = message
fields.forEach { it.text.clear() }
} else {
platformAuthToken = json.optString("token")
platformPrefs.edit().putString("token", platformAuthToken).apply()
platformAuthenticated = platformAuthToken.isNotBlank()
platformUser = json.optJSONObject("user") ?: JSONObject()
platformUserName = platformUser.optString("full_name")
platformUserRole = platformUser.optString("role", "user").lowercase(Locale.US)
if (platformAuthenticated) {
when (platformUserRole) {
"admin" -> showDerivRequiredScreen()
"investor", "trader" -> showInvestorDerivScreen()

else -> openUserProfile()
}
} else status.text = "Login did not return a valid session."
}
} else status.text = message
response.close()
}
}
})
}
attemptAuth(1)
}
    private fun showPlatformAuthScreen(register: Boolean, message: String = "") {
        platformAuthenticated = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(20))
            setBackgroundColor(Color.rgb(0, 7, 5))
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }

        page.addView(ImageView(this).apply {
            setImageResource(R.drawable.volatilities_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            contentDescription = "Volatilities Indicator logo"
        }, LinearLayout.LayoutParams(dp(154), dp(154)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(8)
        })

        page.addView(TextView(this).apply {
            text = "VOLATILITIES INDICATOR"
            textSize = 25f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(22))
        })

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.rgb(3, 22, 14))
                setCornerRadius(dp(22).toFloat())
                setStroke(dp(2), green)
            }
        }
        panel.addView(TextView(this).apply {
            text = if (register) "CREATE YOUR PROFILE" else "ACCOUNT LOGIN"
            textSize = 21f
            setTextColor(green)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        })
        val status = TextView(this).apply {
            text = message
            textSize = 13f
            setTextColor(amber)
            setPadding(0, dp(4), 0, dp(10))
        }
        panel.addView(status)

        fun field(hint: String, password: Boolean = false): EditText {
            val edit = EditText(this).apply {
                this.hint = hint
                textSize = 16f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.rgb(170, 190, 180))
                setSingleLine(true)
                if (password) {
                    inputType = android.text.InputType.TYPE_CLASS_TEXT
                    transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                }
                backgroundTintList = android.content.res.ColorStateList.valueOf(green)
            }
            val fieldParams = LinearLayout.LayoutParams(-1, dp(58)).apply {
                bottomMargin = dp(7)
            }
            if (password) {
                val passwordRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                passwordRow.addView(edit, LinearLayout.LayoutParams(0, dp(58), 1f))
                var passwordVisible = false
                val eye = TextView(this).apply {
                    text = "SHOW"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setTextColor(green)
                    setPadding(dp(10), 0, dp(4), 0)
                    contentDescription = "Show password"
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        val selection = edit.selectionStart.coerceAtLeast(0)
                        passwordVisible = !passwordVisible
                        edit.transformationMethod = if (passwordVisible) {
                            android.text.method.HideReturnsTransformationMethod.getInstance()
                        } else {
                            android.text.method.PasswordTransformationMethod.getInstance()
                        }
                        edit.setSelection(selection.coerceAtMost(edit.text.length))
                        text = if (passwordVisible) "HIDE" else "SHOW"
                        contentDescription = if (passwordVisible) "Hide password" else "Show password"
                    }
                }
                passwordRow.addView(eye, LinearLayout.LayoutParams(dp(58), dp(58)))
                panel.addView(passwordRow, fieldParams)
            } else {
                panel.addView(edit, fieldParams)
            }
            return edit
        }

        var selectedRegistrationRole = "user"
        if (register) {
            panel.addView(TextView(this).apply {
                text = "SELECT ACCOUNT TYPE"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setPadding(0, dp(8), 0, dp(6))
            })
            val roleChoices = RadioGroup(this).apply {
                orientation = RadioGroup.VERTICAL
                setPadding(dp(4), 0, 0, dp(10))
            }
            val userChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "USER — Standard platform account"
                textSize = 14f
                setTextColor(Color.WHITE)
                isChecked = true
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
            }
            val investorChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "INVESTOR — Deriv trading account"
                textSize = 14f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
            }
            val traderChoice = RadioButton(this).apply {
                id = View.generateViewId()
                text = "TRADER — Deriv account (Unlimited days, trades & profit)"
                textSize = 14f
                setTextColor(Color.WHITE)
                buttonTintList = android.content.res.ColorStateList.valueOf(green)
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
        }

        val fields = if (register) listOf(
            field("First name"),
            field("Surname"),
            field("Email address").apply { inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS },
            field("Contact number").apply { inputType = android.text.InputType.TYPE_CLASS_PHONE },
            field("Password", true),
            field("Confirm password", true)
        ) else listOf(
            field("Email address").apply { inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS },
            field("Password", true)
        )

        val submit = Button(this).apply {
            text = if (register) "CREATE ACCOUNT" else "LOGIN"
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.BLACK)
            background = rounded(green, green, 10)
            setOnClickListener { submitPlatformAuth(register, fields, status, this, selectedRegistrationRole) }
        }
        panel.addView(submit, LinearLayout.LayoutParams(-1, dp(54)).apply {
            topMargin = dp(10)
        })

        panel.addView(TextView(this).apply {
            text = if (register) "Already registered? Login" else "New user? Register here"
            gravity = Gravity.CENTER
            setTextColor(green)
            setPadding(0, dp(20), 0, dp(8))
            textSize = 16f
            setOnClickListener { showPlatformAuthScreen(!register) }
        })

        page.addView(panel, LinearLayout.LayoutParams(-1, -2))
        scroll.addView(page)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)
    }

    private fun showDerivRestoringScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(pageColor)
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            background = GradientDrawable().apply {
                setColor(cardColor)
                setCornerRadius(dp(16).toFloat())
                setStroke(dp(1), lineColor)
            }
        }
        panel.addView(TextView(this).apply {
            text = "RESTORING DERIV CONNECTION"
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(green)
        })
        panel.addView(TextView(this).apply {
            text = "Your saved Deriv session is being restored. Please wait; you do not need to connect again."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ink)
            setPadding(0, dp(16), 0, dp(8))
        })
        root.addView(panel, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }

    private fun showDerivRequiredScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(24), dp(24), dp(24), dp(24)); setBackgroundColor(pageColor) }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(24)); background = GradientDrawable().apply { setColor(cardColor); setCornerRadius(dp(16).toFloat()); setStroke(dp(1), lineColor) } }

panel.addView(TextView(this).apply { text = "PLATFORM ACCOUNT APPROVED"; textSize = 19f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setTextColor(gold) })
panel.addView(TextView(this).apply { text = "Welcome${if (platformUserName.isNotBlank()) ", $platformUserName" else ""}. Connect your Deriv account to unlock the application."; textSize = 14f; gravity = Gravity.CENTER; setTextColor(ink); setPadding(0, dp(16), 0, dp(16)) })
panel.addView(Button(this).apply { text = "CONNECT DERIV ACCOUNT"; setTextColor(Color.BLACK); backgroundTintList = android.content.res.ColorStateList.valueOf(green); setOnClickListener { startMarketFeedService(); showAccountModeDialog() } }, LinearLayout.LayoutParams(-1, dp(52)))
panel.addView(TextView(this).apply { text = "Sign out"; gravity = Gravity.CENTER; setTextColor(red); setPadding(0, dp(18), 0, dp(8)); setOnClickListener { signOutPlatform() } })
root.addView(panel, LinearLayout.LayoutParams(-1, -2))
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
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            background = GradientDrawable().apply {
                setColor(cardColor)
                setCornerRadius(dp(16).toFloat())
                setStroke(dp(1), lineColor)
            }
        }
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
            setPadding(0, dp(16), 0, dp(16))
        })
        panel.addView(Button(this).apply {
            text = "REGISTER / LOGIN WITH DERIV"
            setOnClickListener { showAccountModeDialog() }
        }, LinearLayout.LayoutParams(-1, dp(52)))
        panel.addView(TextView(this).apply {
            text = "Sign out"
            gravity = Gravity.CENTER
            setTextColor(red)
            setPadding(0, dp(18), 0, dp(8))
            setOnClickListener { signOutPlatform() }
        })
        root.addView(panel, LinearLayout.LayoutParams(-1, -2))
        setContentView(root)
    }
    
private fun signOutPlatform() {
val request = Request.Builder().url(platformAuthUrl).header("Authorization", "Bearer $platformAuthToken")
.post(FormBody.Builder().add("action", "logout").build()).build()
httpClient.newCall(request).enqueue(object : Callback {
override fun onFailure(call: Call, e: IOException) { }
override fun onResponse(call: Call, response: Response) { response.close() }
})
platformPrefs.edit().clear().apply()
platformAuthToken = ""; platformAuthenticated = false
platformUser = JSONObject(); platformUserName = ""; platformUserRole = "user"
derivService?.client?.disconnectAccount()
accountConnected = false
prefs.edit().remove("demo_token").remove("real_token").apply()
showPlatformAuthScreen(false, "You have signed out.")
}
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
        handleOAuthCallback(intent)
    }

    override fun onPause() {
        pageScrollView?.let { scrollPositions[selectedTab] = it.scrollY }
        saveNotifications()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!platformAuthenticated) return
        val selectedMode = if (prefs.getString("oauth_mode", executionMode).equals("REAL", true)) "REAL" else "DEMO"
        if (selectedMode != executionMode) {
            activateAccountMode(selectedMode)
            accountConnected = false
            if (::content.isInitialized) render()
        }
        val tokenKey = if (executionMode == "REAL") "real_token" else "demo_token"
        val savedToken = prefs.getString(tokenKey, "").orEmpty()
        if (savedToken.isNotBlank()) {
            if (derivService == null) {
                startMarketFeedService()
            } else if (derivService?.client?.isConnected() != true &&
                derivService?.client?.isConnecting() != true
            ) {
                derivService?.client?.ensureConnectedOnResume(savedToken, executionMode)
            }
        }
    }

    private fun startMarketFeedService() {
        if (serviceBound) return
        val intent = Intent(this, DerivConnectionService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            serviceBound = bindService(intent, serviceConnection, BIND_AUTO_CREATE)
            if (!serviceBound) updateConnectionLabels("Unable to bind market feed service")
        } catch (e: Exception) {
            updateConnectionLabels("Market feed unavailable: ${e.message ?: "service error"}")
        }
    }

    override fun onDestroy() {
        countdownHandler.removeCallbacks(countdownTask)
        derivService?.detachActivity(this)
        if (serviceBound) {
            try { unbindService(serviceConnection) } catch (_: Exception) {}
            serviceBound = false
        }
        super.onDestroy()
    }

    override fun onConnecting(message: String) {
        runOnUiThread {
            accountConnected = false
            accountStatusView?.text = message
            accountStatusView?.setTextColor(amber)
            if (selectedTab == "Accounts") render()
        }
    }

    override fun onConnected(accountId: String, accountType: String) {
        if (!platformAuthenticated) {
            derivService?.client?.disconnect()
            accountConnected = false
            runOnUiThread { showPlatformAuthScreen(false, "Please sign in to your Volatilities Indicator account first.") }
            return
        }
             val connectedMode = if (accountType.equals("REAL", true)) "REAL" else "DEMO"
     if (connectedMode != executionMode) {
         activateAccountMode(connectedMode)
         prefs.edit().putString("oauth_mode", connectedMode).apply()
     }
     
             val wasAlreadyConnected = accountConnected && accountLabel == "$accountId ($accountType)"
        accountConnected = true
        accountLabel = "$accountId ($accountType)"
        if (!wasAlreadyConnected) {
            addNotification("Accounts", "Deriv account connected", "$accountLabel is connected.")
        }
        
        runOnUiThread {
            if (platformUserRole == "investor" || platformUserRole == "trader") selectedTab = "Trade"
            accountIdView?.text = accountLabel
            accountStatusView?.text = "CONNECTED"
            accountStatusView?.setTextColor(green)
            accountActionButton?.text = "ACCOUNT OPTIONS"
            
            toast("Deriv $executionMode account connected.")
            render()
        }
    }

    override fun onBalance(balance: Double, currency: String) {
        availableBalance = balance
        accountBalanceLabel = String.format(Locale.US, "%.2f %s", balance, currency)
        accountCurrency = currency
        dailyCapital = derivService?.dailyCapital ?: balance
        tradingDayKey = derivService?.tradingDayKey.orEmpty()
        runOnUiThread {
            accountBalanceView?.text = accountBalanceLabel
            if (selectedTab == "Home" && renderedTab != "Home") render()
        }
    }

    override fun onTick(symbol: String, quote: Double, epoch: Long) {
        if (symbol !in indexes || !quote.isFinite()) return
        marketFeedConnected = true
        runOnUiThread {
            val formattedQuote = formatPrice(symbol, quote)
            priceViews[symbol]?.apply {
                if (text.toString() != formattedQuote) text = formattedQuote
            }
            if (feedPillView?.text?.toString() != "LIVE") {
                feedPillView?.apply {
                    text = "LIVE"
                    setTextColor(Color.BLACK)
                    background = rounded(green, green, 20)
                }
            }
            if (indexStatusViews[symbol]?.text?.toString() != "LIVE") {
                indexStatusViews[symbol]?.apply {
                    text = "LIVE"
                    setTextColor(Color.BLACK)
                    background = rounded(green, green, 20)
                }
            }
            updateMasterDecisionViews(symbol)
            updateRecoveryStatusView(symbol)
        }
    }

    override fun onCandles(symbol: String, candles: List<DerivApiClient.Candle>) {
        if (symbol !in indexes || candles.isEmpty()) return
        marketFeedConnected = true
        runOnUiThread {
            if (feedPillView?.text?.toString() != "LIVE") {
                feedPillView?.apply {
                    text = "LIVE"
                    setTextColor(Color.BLACK)
                    background = rounded(green, green, 20)
                }
            }
            if (indexStatusViews[symbol]?.text?.toString() != "LIVE") {
                indexStatusViews[symbol]?.apply {
                    text = "LIVE"
                    setTextColor(Color.BLACK)
                    background = rounded(green, green, 20)
                }
            }
            updateMasterDecisionViews(symbol)
            val auditStr = h1ChartAuditText(symbol)
            h1ChartAuditViews[symbol]?.apply { if (text.toString() != auditStr) text = auditStr }
            updateRecoveryStatusView(symbol)
        }
    }

    override fun onM15Candles(symbol: String, candles: List<DerivApiClient.Candle>) {
        if (symbol !in indexes || candles.isEmpty()) return
        runOnUiThread {
            updateRecoveryStatusView(symbol)
            updateMasterDecisionViews(symbol)
        }
    }

    override fun onMarketDataError(symbol: String, message: String) {
        val lower = message.lowercase(Locale.US)
        if (lower.contains("internal server error") || lower.contains("already subscribed")) return
        runOnUiThread {
            indexStatusViews[symbol]?.apply {
                text = "FEED ERROR"
                setTextColor(Color.BLACK)
                background = rounded(red, red, 20)
            }
            updateConnectionLabels("Market data error: $symbol")
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            val lowerMessage = message.lowercase(Locale.US)
            val ignorableDerivError =
                lowerMessage.contains("internal server error") ||
                lowerMessage.contains("already subscribed") ||
                lowerMessage.contains("underlying market has moved too much since you priced the contract") ||
                lowerMessage.contains("contract sell price has changed")
            if (ignorableDerivError) return@runOnUiThread

            addNotification("Accounts", "Deriv connection issue", message)
            if (accountConnected) {
                toast(message)
            } else {
                accountLabel = "Connection failed"
                accountBalanceLabel = message
                accountStatusView?.text = "CONNECTION FAILED"
                accountStatusView?.setTextColor(red)
                accountIdView?.text = accountLabel
                accountBalanceView?.text = message
                if (selectedTab == "Accounts") render()
            }
        }
    }

    override fun onTradeData(json: JSONObject) {
        val error = json.optJSONObject("error")
        if (error != null) {
            val errorMessage = error.optString("message", "Deriv request failed")
            addNotification("Trade", "Deriv trade notice", errorMessage)
        }
        runOnUiThread {
            updateAccountProfitLossViews()
            indexes.forEach { symbol ->
                updateMasterDecisionViews(symbol)
                updateRecoveryStatusView(symbol)
            }
            positions.values.filter { it.status != "CLOSED" }.forEach {
                updateTradePositionViews(it)
            }
            if (selectedTab == "Trade") render()
        }
    }

    override fun onDisconnected() {
        val wasConnected = accountConnected
        accountConnected = false
        if (wasConnected) addNotification("Accounts", "Deriv account disconnected", "The authenticated Deriv account connection was lost.")
        accountLabel = "Not connected"
        accountBalanceLabel = "Balance unavailable"
        runOnUiThread {
            accountStatusView?.text = "ACCOUNT NOT CONNECTED"
            accountStatusView?.setTextColor(red)
            accountActionButton?.text = "CONNECT DERIV ACCOUNT"
            
            renderIfHome()
        }
    }

    private fun activateAccountMode(mode: String) {
        val normalized = if (mode.equals("REAL", true)) "REAL" else "DEMO"
        executionMode = normalized
        derivService?.switchExecutionMode(normalized)
        tradingDayKey = derivService?.tradingDayKey.orEmpty()
        dailyCapital = derivService?.dailyCapital ?: 0.0
    }

    private fun closeRunningPosition(position: Position) {
        if (!accountConnected) {
            toast("Connect the Deriv trading account before closing this contract.")
            return
        }
        val sent = derivService?.closeRunningPosition(position.localId) == true
        if (!sent) {

toast("Deriv has not made this contract available for sale yet. Please wait for the next contract update.")
} else {
toast("Close request sent to Deriv.")
}
if (selectedTab == "Trade") render()
}
private fun toggleAutoTrading() {
autoTradingEnabled = !autoTradingEnabled
derivService?.setAutoTrading(autoTradingEnabled)
addNotification(
"Settings",
"Auto trading ${if (autoTradingEnabled) "enabled" else "disabled"}",
if (autoTradingEnabled) "Automatic 7-stage entries are active 24/7."
else "New automatic entries are paused. Existing contracts remain managed by the background service."
)
render()
}
    private fun handleNotificationIntent(intent: Intent?, shouldRender: Boolean = true) {
        if (intent == null) return
        val page = intent.getStringExtra("notification_page")
        val notificationId = intent.getLongExtra("notification_id", -1L)
        if (!page.isNullOrBlank() && page in listOf("Home", "Trade", "Accounts", "Settings")) {
            selectedTab = if ((platformUserRole == "investor" || platformUserRole == "trader") && page !in listOf("Trade", "Accounts", "Profile")) "Trade" else page
        }
        if (notificationId > 0L) {
            appNotifications.firstOrNull { it.id == notificationId }?.let { item ->
                item.read = true
                cancelAndroidNotification(item)
            }
            saveNotifications()
            updateNotificationBadge()
        }
        intent.removeExtra("notification_page")
        intent.removeExtra("notification_id")
        if (shouldRender && !page.isNullOrBlank()) render()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                notificationPermissionRequest
            )
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                notificationChannelId,
                "Volatilities Indicator Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Market, trading, recovery and account notifications"
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun addNotification(page: String, title: String, message: String) {
        runOnUiThread {
            val duplicate = appNotifications.any {
                it.page == page && it.title == title && it.message == message && !it.read
            }
            if (duplicate) return@runOnUiThread

            val now = System.currentTimeMillis()
            val item = AppNotification(now, page, title, message, now)
            appNotifications.add(0, item)
            while (appNotifications.size > 250) appNotifications.removeAt(appNotifications.lastIndex)
            saveNotifications()
            showAndroidNotification(item)
            updateNotificationBadge()
        }
    }

    private fun showAndroidNotification(item: AppNotification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return

        val tapIntent = Intent(this, MainActivity::class.java).apply {
            putExtra("notification_page", item.page)
            putExtra("notification_id", item.id)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            item.id.hashCode(),
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, notificationChannelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).setPriority(Notification.PRIORITY_DEFAULT)
        }
        builder.setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(item.title)
            .setContentText(item.message)
            .setStyle(Notification.BigTextStyle().bigText(item.message))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)

        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(item.id.hashCode(), builder.build())
    }

    private fun saveNotifications() {
        val array = JSONArray()
        appNotifications.forEach { item ->
            array.put(JSONObject()
                .put("id", item.id)
                .put("page", item.page)
                .put("title", item.title)
                .put("message", item.message)
                .put("timestamp", item.timestamp)
                .put("read", item.read))
        }
        notificationPrefs.edit().putString("items", array.toString()).commit()
    }

    private fun loadNotifications() {
        appNotifications.clear()
        val raw = notificationPrefs.getString("items", "") ?: return
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                appNotifications.add(AppNotification(
                    obj.optLong("id"),
                    obj.optString("page", "Home"),
                    obj.optString("title"),
                    obj.optString("message"),
                    obj.optLong("timestamp"),
                    obj.optBoolean("read", false)
                ))
            }
        } catch (_: Exception) {
            appNotifications.clear()
        }
    }

        private fun notificationBar(): View {
        val row = horizontal()
        row.addView(text(selectedTab.uppercase(Locale.US), 13f, gold, true),
            LinearLayout.LayoutParams(0, -2, 1f))

        val refreshBtn = TextView(this).apply {
            text = "↻ REFRESH"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(green)
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rounded(
                if (darkInterface) Color.rgb(5, 25, 18) else Color.WHITE,
                lineColor,
                22
            )
            contentDescription = "Refresh market data and UI"
            setOnClickListener { refreshNow() }
        }
        val refreshParams = LinearLayout.LayoutParams(-2, -2).apply {
            rightMargin = dp(8)
        }
        row.addView(refreshBtn, refreshParams)

        val unread = appNotifications.count { !it.read }
        val bell = TextView(this).apply {
            text = if (unread > 0) "🔔 $unread" else "🔔"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(gold)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            background = rounded(if (darkInterface) Color.BLACK else Color.WHITE, if (darkInterface) lineColor else gold, 22)
            contentDescription = "$unread unread notifications"
            setOnClickListener { showNotificationsDialog() }
        }
        notificationBellView = bell
        row.addView(bell)
        return row
        }
        

    private fun updateNotificationBadge() {
        val unread = appNotifications.count { !it.read }
        notificationBellView?.text = if (unread > 0) "🔔 $unread" else "🔔"
        notificationBellView?.setTextColor(gold)
        notificationBellView?.background = rounded(if (darkInterface) Color.BLACK else Color.WHITE, if (darkInterface) lineColor else gold, 22)
        notificationBellView?.contentDescription = "$unread unread notifications"
    }

    private fun showNotificationsDialog() {
        if (appNotifications.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("ALL NOTIFICATIONS")
                .setMessage("There are no notifications.")
                .setPositiveButton("CLOSE", null)
                .show()
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setBackgroundColor(Color.BLACK)
        }
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        appNotifications.forEach { item ->
            val entry = TextView(this).apply {
                val state = if (item.read) "READ" else "UNREAD"
                val time = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(item.timestamp))
                text = "$state · ${item.page.uppercase(Locale.US)} · ${item.title}\n${item.message}\n$time"
                textSize = 14f
                setTextColor(gold)
                setPadding(dp(8), dp(12), dp(8), dp(12))
                setBackgroundColor(Color.BLACK)
                setOnClickListener {
                    item.read = true
                    cancelAndroidNotification(item)
                    saveNotifications()
                    updateNotificationBadge()
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle(item.title)
                        .setMessage("${item.page}\n\n${item.message}")
                        .setPositiveButton("CLOSE", null)
                        .show()
                }
            }
            list.addView(entry)
            val separator = View(this).apply { setBackgroundColor(lineColor) }
            list.addView(separator, LinearLayout.LayoutParams(-1, dp(1)))
        }
        scroll.addView(list)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, dp(360)))
        val unread = appNotifications.count { !it.read }
        AlertDialog.Builder(this)
            .setTitle("ALL NOTIFICATIONS ($unread UNREAD)")
            .setView(panel)
            .setNeutralButton("MARK ALL READ") { _, _ ->
                appNotifications.forEach {
                    it.read = true
                    cancelAndroidNotification(it)
                }
                saveNotifications()
                updateNotificationBadge()
            }
            .setPositiveButton("CLEAR ALL") { _, _ ->
                AlertDialog.Builder(this)
                    .setTitle("CLEAR ALL NOTIFICATIONS")
                    .setMessage("Are you sure you want to delete all saved notifications?")
                    .setNegativeButton("CANCEL", null)
                    .setPositiveButton("CLEAR") { _, _ ->
                        appNotifications.toList().forEach {
                            cancelAndroidNotification(it)
                        }
                        appNotifications.clear()
                        saveNotifications()
                        updateNotificationBadge()
                    }
                    .show()
            }
            .setNegativeButton("CLOSE", null)
            .show()
    }

private fun cancelAndroidNotification(item: AppNotification) {
val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
manager.cancel(item.id.hashCode())
}
private fun runningDirectionText(symbol: String): String? {
val running = positions.values.filter {
it.symbol == symbol && it.contractId > 0L &&
it.status !in setOf("CLOSED") && !it.status.startsWith("ERROR") &&
it.status !in setOf("BUY FAILED", "PROPOSAL FAILED")
}
if (running.isEmpty()) return null
val directions = running.map { it.direction }.distinct()
return "TRADE RUNNING · " + directions.joinToString(" + ")
}
private fun formatAuditTimestamp(epochSeconds: Long): String {
if (epochSeconds <= 0L) return "TIME NOT RECORDED"
val formatter = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
formatter.timeZone = TimeZone.getDefault()
return formatter.format(java.util.Date(epochSeconds * 1000L))
}
private fun masterDecisionText(symbol: String): String {
val running = runningDirectionText(symbol)
if (running != null) return "TRADE RUNNING · $running. Contract is active on Deriv."
val ob = orderBlocks[symbol]?.takeIf { !it.invalidated }
val h1SweepOk = (h1SweepTime[symbol] ?: ob?.h1SweepEpoch ?: 0L) > 0L
val h1ChochOk = (h1ChochTime[symbol] ?: ob?.h1ChochEpoch ?: 0L) > 0L
val h1BosOk = (h1BosTime[symbol] ?: ob?.h1BosEpoch ?: 0L) > 0L
val obTypeLabel = when (ob?.direction) {
"RISE" -> "BULLISH 1H OB"
"FALL" -> "BEARISH 1H OB"
else -> "1H OB"
}
return when {
ob == null -> when {
h1BosOk -> "STAGE 1–3 SWEEP + H1 CHoCH + BOS CONFIRMED · SCANNING FOR 1H OB"
h1ChochOk -> "STAGE 1–2 SWEEP + H1 CHoCH CONFIRMED · WAITING FOR STAGE 3 H1 BOS"
h1SweepOk -> "STAGE 1 H1 LIQUIDITY SWEEP CONFIRMED · WAITING FOR STAGE 2 H1 CHoCH"
else -> "WAITING FOR STAGE 1 H1 LIQUIDITY SWEEP"
}
ob.consumed -> "$obTypeLabel EXECUTED · WAITING FOR NEXT H1 SETUP"
ob.chochEpoch > 0L -> "STAGE 6 15M CHoCH CONFIRMED · EXECUTING ${ob.direction}"
ob.touched -> "STAGE 5 $obTypeLabel TOUCHED · WAITING FOR STAGE 6 15M CHoCH"
else -> "STAGE 4 $obTypeLabel IDENTIFIED (${formatPrice(symbol, ob.low)}–${formatPrice(symbol, ob.high)}) · WAITING FOR STAGE 5 TOUCH"
}
}
private fun recoveryStatusText(symbol: String): String {
val ob = orderBlocks[symbol]?.takeIf { !it.invalidated }
val structure = when (ob?.direction) {
            "FALL" -> "BEARISH (RECENT SWEEP → BEARISH CHoCH)"
            "RISE" -> "BULLISH (RECENT SWEEP → BULLISH CHoCH)"
            else -> h1MarketStructure[symbol]?.takeIf { it.isNotBlank() }.orEmpty()
        }
        
val sweepLvl = ob?.h1SweepPrice?.takeIf { it > 0.0 } ?: h1SweepLevel[symbol] ?: 0.0
val sweepEp = ob?.h1SweepEpoch?.takeIf { it > 0L } ?: h1SweepTime[symbol] ?: 0L
val chochLvl = ob?.h1ChochPrice?.takeIf { it > 0.0 } ?: h1ChochLevel[symbol] ?: 0.0
val chochEp = ob?.h1ChochEpoch?.takeIf { it > 0L } ?: h1ChochTime[symbol] ?: 0L
val bosLvl = ob?.h1BosPrice?.takeIf { it > 0.0 } ?: h1BosLevel[symbol] ?: 0.0
val bosEp = ob?.h1BosEpoch?.takeIf { it > 0L } ?: h1BosTime[symbol] ?: 0L
val s1 = sweepEp > 0L && sweepLvl > 0.0
val s2 = s1 && chochEp > 0L && chochLvl > 0.0
val s3 = s2 && bosEp > 0L && bosLvl > 0.0
val s4 = s3 && ob != null && ob.low.isFinite() && ob.high.isFinite() && ob.high > ob.low
val lockedTouchEpoch = ob?.let { touchedOrderBlockEpochs["$symbol|${it.identifiedEpoch}"] } ?: 0L
val s5 = s4 && (ob?.touched == true || lockedTouchEpoch > 0L)
val s6 = s5 && (ob?.chochEpoch ?: 0L) > 0L
val s7 = s6 && (ob?.consumed == true || runningDirectionText(symbol) != null)
val obTypeLabel = when (ob?.direction) {
"RISE" -> "BULLISH 1H OB"
"FALL" -> "BEARISH 1H OB"
else -> "1H OB"
}
val s1Detail = if (s1) "SWEPT LEVEL ${formatPrice(symbol, sweepLvl)} @ ${formatAuditTimestamp(sweepEp)}" else "WAITING"
val s2Detail = if (s2) "$structure · BROKEN LEVEL ${formatPrice(symbol, chochLvl)} @ ${formatAuditTimestamp(chochEp)}" else "WAITING"
val s3Detail = if (s3) "1H BOS LEVEL ${formatPrice(symbol, bosLvl)} @ ${formatAuditTimestamp(bosEp)}" else "WAITING"
val s4Detail = if (s4) "$obTypeLabel ${formatPrice(symbol, ob!!.low)}–${formatPrice(symbol, ob.high)} · ORIGIN ${formatAuditTimestamp(ob.originEpoch)}" else "WAITING"
val s5Detail = if (s5) {
val touchTime = formatAuditTimestamp(if ((ob?.touchedEpoch ?: 0L) > 0L) ob!!.touchedEpoch else lockedTouchEpoch)
"$obTypeLabel TOUCHED · HIGH ${formatPrice(symbol, ob!!.touchedCandleHigh)} / LOW ${formatPrice(symbol, ob.touchedCandleLow)} · $touchTime"
} else "WAITING"
val s6Detail = if (s6) "15M CHoCH LEVEL ${formatPrice(symbol, ob!!.chochPrice)} · CLOSE ${formatPrice(symbol, ob.chochClosePrice)} @ ${formatAuditTimestamp(ob.chochEpoch)}" else "WAITING"
val s7Detail = when {
runningDirectionText(symbol) != null -> "EXECUTED & RUNNING (${runningDirectionText(symbol)})"
ob?.consumed == true -> "EXECUTED AT ${formatPrice(symbol, ob.entryPrice)} @ ${formatAuditTimestamp(ob.entryEpoch)}"
s6 -> "READY TO EXECUTE ${ob?.direction.orEmpty()}"
else -> "WAITING"
}
return listOf(
"1. LIQUIDITY SWEEP H1 ${if (s1) "[✓]" else "[ ]"} $s1Detail",
"2. H1 CHoCH ${if (s2) "[✓]" else "[ ]"} $s2Detail",
"3. H1 BREAK OF STRUCTURE ${if (s3) "[✓]" else "[ ]"} $s3Detail",
"4. IDENTIFY 1H OB ${if (s4) "[✓]" else "[ ]"} $s4Detail",
"5. TOUCH 1H OB ${if (s5) "[✓]" else "[ ]"} $s5Detail",
"6. CHoCH ON 15M ${if (s6) "[✓]" else "[ ]"} $s6Detail",
"7. EXECUTION ${if (s7) "[✓]" else "[ ]"} $s7Detail"
).joinToString("\n")
}

    private fun updateMasterDecisionViews(symbol: String) {
        val decisionText = masterDecisionText(symbol)
        masterDecisionViews[symbol]?.apply {
            if (text.toString() != decisionText) text = decisionText
            setTextColor(
                if (runningDirectionText(symbol) != null || !decisionText.startsWith("WAITING")) green else amber
            )
        }
        val qualifiedText = qualifiedStagesSummaryText(symbol)
        qualifiedStagesViews[symbol]?.apply {
            if (text.toString() != qualifiedText) text = qualifiedText
            val targetVisibility = if (qualifiedText.isBlank()) View.GONE else View.VISIBLE
            if (visibility != targetVisibility) visibility = targetVisibility
        }
        val levels = dailyLevels[symbol]
        val highStr = "PREVIOUS DAY HIGH: ${levels?.first?.let { formatPrice(symbol, it) } ?: "--"}"
        val lowStr = "PREVIOUS DAY LOW: ${levels?.second?.let { formatPrice(symbol, it) } ?: "--"}"
        highLevelViews[symbol]?.apply { if (text.toString() != highStr) text = highStr }
        lowLevelViews[symbol]?.apply { if (text.toString() != lowStr) text = lowStr }
    }

    private fun qualifiedStagesSummaryText(symbol: String): String {
        val ob = orderBlocks[symbol]?.takeIf { !it.invalidated }
        val structure = when (ob?.direction) {
            "FALL" -> "BEARISH (RECENT SWEEP → BEARISH CHoCH)"
            "RISE" -> "BULLISH (RECENT SWEEP → BULLISH CHoCH)"
            else -> h1MarketStructure[symbol]?.takeIf { it.isNotBlank() }.orEmpty()
                }
                
        val sweepLvl = ob?.h1SweepPrice?.takeIf { it > 0.0 } ?: h1SweepLevel[symbol] ?: 0.0
        val sweepEp = ob?.h1SweepEpoch?.takeIf { it > 0L } ?: h1SweepTime[symbol] ?: 0L
        val chochLvl = ob?.h1ChochPrice?.takeIf { it > 0.0 } ?: h1ChochLevel[symbol] ?: 0.0
        val chochEp = ob?.h1ChochEpoch?.takeIf { it > 0L } ?: h1ChochTime[symbol] ?: 0L
        val bosLvl = ob?.h1BosPrice?.takeIf { it > 0.0 } ?: h1BosLevel[symbol] ?: 0.0
        val bosEp = ob?.h1BosEpoch?.takeIf { it > 0L } ?: h1BosTime[symbol] ?: 0L

        val s1 = sweepEp > 0L && sweepLvl > 0.0
        val s2 = s1 && chochEp > 0L && chochLvl > 0.0
        val s3 = s2 && bosEp > 0L && bosLvl > 0.0
        val s4 = s3 && ob != null && ob.low.isFinite() && ob.high.isFinite() && ob.high > ob.low
        val lockedTouchEpoch = ob?.let { touchedOrderBlockEpochs["$symbol|${it.identifiedEpoch}"] } ?: 0L
        val s5 = s4 && (ob?.touched == true || lockedTouchEpoch > 0L)
        val s6 = s5 && (ob?.chochEpoch ?: 0L) > 0L
        val s7 = s6 && (ob?.consumed == true || runningDirectionText(symbol) != null)

        val obTypeLabel = when (ob?.direction) {
            "RISE" -> "BULLISH 1H OB"
            "FALL" -> "BEARISH 1H OB"
            else -> "1H OB"
        }

        val confirmed = mutableListOf<String>()
        if (s1) confirmed.add("✓ STAGE 1: H1 LIQUIDITY SWEEP (${formatPrice(symbol, sweepLvl)})")
        if (s2) confirmed.add("✓ STAGE 2: H1 CHoCH ($structure @ ${formatPrice(symbol, chochLvl)})")
        if (s3) confirmed.add("✓ STAGE 3: H1 BOS (${formatPrice(symbol, bosLvl)})")
        if (s4) confirmed.add("✓ STAGE 4: $obTypeLabel (${formatPrice(symbol, ob!!.low)}–${formatPrice(symbol, ob.high)})")
        if (s5) confirmed.add("✓ STAGE 5: $obTypeLabel TOUCHED")
        if (s6) confirmed.add("✓ STAGE 6: 15M CHoCH (${formatPrice(symbol, ob!!.chochPrice)})")
        if (s7) confirmed.add("✓ STAGE 7: EXECUTED ${ob?.direction.orEmpty()}")

        return confirmed.joinToString("\n")
    }

    private fun renderChecklistRows(container: LinearLayout?, raw: String, fontSize: Float, bold: Boolean = false) {
        if (container == null) return
        if (container.tag == raw) return
        container.tag = raw
        val lines = raw.split("\n")
        if (container.childCount != lines.size) {
            container.removeAllViews()
            lines.forEach { line ->
                val qualified = line.contains("[✓]")
                container.addView(text(line, fontSize, if (qualified) green else amber, bold || qualified))
            }
        } else {
            lines.forEachIndexed { index, line ->
                val qualified = line.contains("[✓]")
                val tv = container.getChildAt(index) as? TextView ?: return@forEachIndexed
                if (tv.text.toString() != line) tv.text = line
                tv.setTextColor(if (qualified) green else amber)
            }
        }
    }

    private fun updateRecoveryStatusView(symbol: String) {
        val raw = recoveryStatusText(symbol)
        renderChecklistRows(recoveryStatusViews[symbol], raw, 11f, false)
        renderChecklistRows(tradeRecoveryStatusViews[symbol], raw, 12f, true)
    }

    private fun formatAuditDateTime(epochSeconds: Long): String {
        if (epochSeconds <= 0L) return "NOT RECORDED"
        val formatter = java.text.SimpleDateFormat("dd MMM yyyy, HH:mm:ss", Locale.US)
        formatter.timeZone = TimeZone.getDefault()
        return formatter.format(java.util.Date(epochSeconds * 1000L))
    }

    private fun entrySignalAuditText(position: Position): String {
        val hasSnapshot = position.entryChochCloseEpoch > 0L
        if (!hasSnapshot) {
            return "ENTRY SIGNAL AUDIT\nH1 ORDER BLOCK: DATE NOT RECORDED\nM15 CHOCH: DATE NOT RECORDED\nLAST CANDLE CLOSE: DATE NOT RECORDED\nEXECUTION: ${formatAuditDateTime(position.executionEpoch)}"
        }
        return "ENTRY SIGNAL AUDIT\n" +
            "M15 CHOCH (${position.entryChochDirection}): ${formatAuditDateTime(position.entryChochCloseEpoch)} · LEVEL ${formatPrice(position.symbol, position.entryChochPrice)}\n" +
            "H1 ORDER BLOCK ORIGIN: ${formatAuditDateTime(position.entryMssCloseEpoch)} · LOWER BOUNDARY ${formatPrice(position.symbol, position.entryMssPrice)}\n" +
            "LAST CANDLE CLOSE: ${formatAuditDateTime(position.entryLastCandleCloseEpoch)} · PRICE ${formatPrice(position.symbol, position.entryLastCandleClosePrice)}\n" +
            "EXECUTION: ${formatAuditDateTime(position.executionEpoch)}"
    }

    private fun formatMoney(value: Double): String =
        String.format(Locale.US, "%.2f %s", value, accountCurrency)

    private fun roundStake(value: Double): Double =
        BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).toDouble()

    private fun threeDayCycleLedgerText(): String {
        val nowEpoch = System.currentTimeMillis() / 1000L
        val currentCycle = nowEpoch / (3L * 86400L)
        val closedTrades = positions.values.filter { it.status == "CLOSED" && it.closedAt > 0L }
        val groupedByCycle = closedTrades.groupBy { it.closedAt / (3L * 86400L) }
        val allCycles = (groupedByCycle.keys + currentCycle).toSortedSet(compareByDescending<Long> { it })

        val fmt = java.text.SimpleDateFormat("dd MMM yyyy", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val lines = mutableListOf<String>()
        for (cycle in allCycles.take(6)) {
            val startEpoch = cycle * 3L * 86400L
            val endEpoch = startEpoch + (2L * 86400L)
            val rangeLabel = "${fmt.format(java.util.Date(startEpoch * 1000L))} – ${fmt.format(java.util.Date(endEpoch * 1000L))}"
            val cycleKey = "CYCLE_$cycle"
            val cycleTrades = groupedByCycle[cycle].orEmpty()
            val cycleProfit = cycleTrades.sumOf { it.profit }

            val storedOpen = tradePrefs.getFloat("cycle_open_$cycleKey", -1f).toDouble()
            val openingAmount = when {
                storedOpen > 0.0 -> storedOpen
                cycle == currentCycle && dailyCapital > 0.0 -> dailyCapital
                else -> 0.0
            }
            val closingTotal = openingAmount + cycleProfit
            val profitPrefix = if (cycleProfit >= 0.0) "+" else ""

            lines.add(
                "$rangeLabel${if (cycle == currentCycle) " (ACTIVE)" else ""}\n" +
                    "Opening: ${formatMoney(openingAmount)} · Profit: $profitPrefix${formatMoney(cycleProfit)} · Total: ${formatMoney(closingTotal)}"
            )
        }
        return if (lines.isEmpty()) "No 3-day cycles recorded yet." else lines.joinToString("\n\n")
    }

    private fun trailingProtectionPercent(peakPercent: Double): Double {
        if (!peakPercent.isFinite() || peakPercent < 20.0) return 0.0
        val completedSteps = kotlin.math.floor((peakPercent - 20.0) / 10.0)
            .toInt().coerceAtLeast(0)
        return (completedSteps * 10.0) + 10.0
    }

    private fun trailingStopDisplayText(position: Position): String {
        val currentPercent = if (position.stake > 0.0 && position.stake.isFinite())
            (position.profit / position.stake) * 100.0 else 0.0
        val currentText = String.format(Locale.US, "%+.2f%%", currentPercent)
        if (!position.trailingActivated) {
            return "TRAILING STOP: WAITING · ACTIVATES AT +20.00% · CURRENT P/L: $currentText"
        }
        val peakText = String.format(Locale.US, "%+.2f%%", position.trailingPeakPercent)
        val protectedPercent = trailingProtectionPercent(position.trailingPeakPercent)
        val protectedText = String.format(Locale.US, "+%.2f%%", protectedPercent)
        return "TRAILING STOP: ${if (position.trailingClosePending) "CLOSING" else "ACTIVE"} · CURRENT: $currentText · PEAK: $peakText · PROTECTED: $protectedText"
    }

    private fun accountProfitLoss(): Triple<Double, Double, Double> {
        val open = positions.values.filter { it.status != "CLOSED" && it.contractId > 0L }.sumOf { it.profit }
        val closed = positions.values.filter { it.status == "CLOSED" }.sumOf { it.profit }
        return Triple(open, closed, open + closed)
    }

    private fun updateAccountProfitLossViews() {
        val pl = accountProfitLoss()
        accountOpenPlView?.apply {
            text = "OPEN TRADE P/L: ${formatMoney(pl.first)}"
            setTextColor(if (pl.first >= 0.0) green else red)
        }
        accountClosedPlView?.apply {
text = "CLOSED TRADE P/L: ${formatMoney(pl.second)}"
setTextColor(if (pl.second >= 0.0) green else red)
}
accountTotalPlView?.apply {
text = "TOTAL TRADE P/L: ${formatMoney(pl.third)}"
setTextColor(if (pl.third >= 0.0) green else red)
}
}
    private fun showAccountModeDialog() {
        val modes: Array<String> = arrayOf("DEMO ACCOUNT", "REAL ACCOUNT")
        val modeAdapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, modes) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val item = super.getView(position, convertView, parent) as TextView
                item.setTextColor(if (position == 0) brightYellow else green)
                item.textSize = 16f
                item.setPadding(dp(24), dp(14), dp(24), dp(14))
                return item
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Connect Deriv account")
            .setAdapter(modeAdapter) { dialogInterface, which ->
                val selectedMode = if (which == 1) "REAL" else "DEMO"
                if (selectedMode != executionMode) {
                    accountConnected = false
                    try { derivService?.client?.disconnectAccount() } catch (ignored: Exception) {}
                    activateAccountMode(selectedMode)
                }
                prefs.edit().putString("oauth_mode", executionMode).apply()
                accountConnected = false
                accountLabel = "Connecting…"
                accountBalanceLabel = "Balance loading…"
                render()
                beginDerivConnection()
            }
            .setNegativeButton("CANCEL", null)
            .create()
        dialog.setOnShowListener {
            dialog.listView.setBackgroundColor(cardColor)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(green)
        }
        dialog.show()
    }
    
private fun beginDerivConnection() {
val tokenKey = if (executionMode == "REAL") "real_token" else "demo_token"
val savedToken = prefs.getString(tokenKey, "").orEmpty()
if (savedToken.isNotBlank()) {
connectWithToken(savedToken)
} else {
startDerivOAuth()
}
}
private fun startDerivOAuth() {
oauthState = "android-" + UUID.randomUUID().toString()
codeVerifier = generateCodeVerifier()
prefs.edit()
.putString("oauth_state", oauthState)
.putString("code_verifier", codeVerifier)
.putString("oauth_mode", executionMode)
.apply()
val challenge = generateCodeChallenge(codeVerifier)
val authorizationUrl = Uri.parse(DerivApiClient.OAUTH_AUTH_URL).buildUpon()
.appendQueryParameter("response_type", "code")
.appendQueryParameter("client_id", DerivApiClient.clientId(executionMode))
.appendQueryParameter("redirect_uri", DerivApiClient.OAUTH_REDIRECT_URI)
.appendQueryParameter("scope", DerivApiClient.OAUTH_SCOPE)
.appendQueryParameter("state", oauthState)
.appendQueryParameter("code_challenge", challenge)
.appendQueryParameter("code_challenge_method", "S256")
.build()
try {
startActivity(Intent(Intent.ACTION_VIEW, authorizationUrl))
} catch (e: Exception) {
toast("Unable to open Deriv login: ${e.message ?: "browser unavailable"}")
}
}
private fun handleOAuthCallback(callbackIntent: Intent?) {
val data = callbackIntent?.data ?: return
if (data.scheme != "volatilitiesindicator" || data.host != "oauth-callback") return
setIntent(Intent(callbackIntent).apply { setData(null) })
val error = data.getQueryParameter("error")
if (!error.isNullOrBlank()) {
toast("Deriv authorization failed: $error")
return
}
val code = data.getQueryParameter("code")
val returnedState = data.getQueryParameter("state")
val expectedState = prefs.getString("oauth_state", "").orEmpty()
if (code.isNullOrBlank() || expectedState.isBlank() || returnedState != expectedState) {
toast("Deriv sign-in failed: authorization code or security state is invalid.")
return
}
executionMode = if (prefs.getString("oauth_mode", "DEMO").equals("REAL", true)) "REAL" else "DEMO"
exchangeOAuthCode(code)
}
private fun exchangeOAuthCode(code: String) {
val verifier = prefs.getString("code_verifier", "").orEmpty()
if (verifier.isBlank()) {
toast("Deriv sign-in failed: PKCE verifier is missing.")
return
}
val body = FormBody.Builder()
.add("grant_type", "authorization_code")
.add("code", code)
.add("client_id", DerivApiClient.clientId(executionMode))
.add("redirect_uri", DerivApiClient.OAUTH_REDIRECT_URI)
.add("code_verifier", verifier)
.build()
val request = Request.Builder()
.url(DerivApiClient.OAUTH_TOKEN_URL)
.post(body)
.build()
httpClient.newCall(request).enqueue(object : Callback {
override fun onFailure(call: Call, e: IOException) {
runOnUiThread { toast("Deriv sign-in failed: ${e.message ?: "network error"}") }
}
override fun onResponse(call: Call, response: Response) {
val responseText = response.body?.string().orEmpty()
if (!response.isSuccessful) {
runOnUiThread { toast("Deriv token exchange failed (HTTP ${response.code}).") }
return
}
val token = try {
JSONObject(responseText).optString("access_token", "")
} catch (_: Exception) { "" }
if (token.isBlank()) {
runOnUiThread { toast("Deriv did not return an access token.") }
return
}
val tokenKey = if (executionMode == "REAL") "real_token" else "demo_token"
prefs.edit()
.putString(tokenKey, token)
.remove("oauth_state")
.remove("code_verifier")
.apply()
runOnUiThread { connectWithToken(token) }
}
})
}
private fun connectWithToken(token: String) {
if (token.isBlank()) {
toast("Deriv access token is empty.")
return
}
val service = derivService
if (service == null) {
toast("Deriv service is starting. Please try Connect again.")
startMarketFeedService()
return
}
accountConnected = false
accountLabel = "Connecting…"
accountBalanceLabel = "Balance loading…"
render()
service.client.connectWithAccessToken(token, executionMode)
}
private fun disconnectDerivAccount() {
val tokenKey = if (executionMode == "REAL") "real_token" else "demo_token"
prefs.edit().remove(tokenKey).apply()
try { derivService?.client?.disconnectAccount() } catch (_: Exception) {}
accountConnected = false
accountLabel = "Not connected"
accountBalanceLabel = "Balance unavailable"
addNotification("Accounts", "Deriv account disconnected", "The Deriv account was disconnected from the application.")
render()
toast("Deriv account disconnected.")
}
private fun generateCodeVerifier(): String {
val bytes = ByteArray(32)
SecureRandom().nextBytes(bytes)
return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
private fun generateCodeChallenge(verifier: String): String {
val digest = MessageDigest.getInstance("SHA-256")
val hash = digest.digest(verifier.toByteArray(Charsets.US_ASCII))
return Base64.encodeToString(hash, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}

    private fun render() {
        if (selectedTab == "Home" && renderedTab == "Home" && recoveryStatusViews.isNotEmpty()) {
            feedPillView?.text = if (marketFeedConnected) "LIVE" else "OFFLINE"
            accountStatusView?.text = if (accountConnected) "CONNECTED" else "DISCONNECTED"
            accountStatusView?.setTextColor(if (accountConnected) green else red)
            updateAccountProfitLossViews()
            indexes.forEach { sym ->
                updateMasterDecisionViews(sym)
                updateRecoveryStatusView(sym)
            }
            return
        }

        if ((platformUserRole == "investor" || platformUserRole == "trader") && selectedTab !in listOf("Trade", "Accounts", "Profile")) selectedTab = "Trade"
        pageScrollView?.let { oldScroll ->
            if (renderedTab.isNotBlank()) scrollPositions[renderedTab] = oldScroll.scrollY
        }
        priceViews.clear()
        h1ChartAuditViews.clear()
        indexStatusViews.clear()
        marketStatusViews.clear()
        masterDecisionViews.clear()
        levelStatusViews.clear()
        highLevelViews.clear()
        lowLevelViews.clear()
        recoveryStatusViews.clear()
        mssStatusViews.clear()
        chochStatusViews.clear()
        tradeStatusViews.clear()
        tradeProfitViews.clear()
        tradeTrailingViews.clear()
        tradeCountdownViews.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageColor)
        }
        val restoreScrollY = scrollPositions[selectedTab] ?: 0
        root.addView(notificationBar())
        root.addView(space(8))
        val tabForThisScrollView = selectedTab
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnScrollChangeListener { _, _, scrollY, _, _ ->
                scrollPositions[tabForThisScrollView] = scrollY
            }
        }
        pageScrollView = scroll
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(22))
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        if (platformUserRole == "admin" || platformUserRole == "investor") root.addView(bottomNavigation())
        setContentView(root)
        renderedTab = selectedTab

        content.addView(space(8))

        when (selectedTab) {
            "Home" -> showHome()
            "Trade" -> showTrade()
            "Accounts" -> showAccounts()
            "Profile" -> showInvestorProfile()
            "Settings" -> showSettings()
        }
        val restoreListener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (scroll.viewTreeObserver.isAlive) {
                    scroll.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
                val maxScroll = (content.height - scroll.height).coerceAtLeast(0)
                scroll.scrollTo(0, restoreScrollY.coerceAtMost(maxScroll))
            }
        }
        scroll.viewTreeObserver.addOnGlobalLayoutListener(restoreListener)
    }

    private fun showHome() {
        val brand = horizontal()
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.volatilities_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Volatilities Indicator logo"
        }
        brand.addView(logo, LinearLayout.LayoutParams(dp(58), dp(58)))
        val brandText = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        brandText.addView(text("VOLATILITIES", 19f, green, true))
        brandText.addView(text("INDICATOR", 19f, green, true))
        brand.addView(brandText)
        content.addView(brand)
        content.addView(space(3))
        content.addView(text("Market monitor", 13f, green))
        content.addView(space(18))
        val status = horizontal()
        status.addView(text("DERIV MARKET FEED", 12f, green, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        val feedPill = pill(if (marketFeedConnected) "LIVE" else "CONNECTING", if (marketFeedConnected) green else amber)
        feedPillView = feedPill
        status.addView(feedPill)
        content.addView(status)
        content.addView(space(10))
        content.addView(autoTradingButton())
        content.addView(space(12))
        val account = card()
        account.addView(text("TRADING ACCOUNT", 12f, green, true))
        account.addView(space(8))
        val accountName = text(if (accountConnected) accountLabel else "Not connected", 17f, whiteText, true)
        accountIdView = accountName
        account.addView(accountName)
        account.addView(text("Account mode: $executionMode", 12f, if (executionMode == "REAL") green else brightYellow, true))
        val balanceText = text(accountBalanceLabel, 13f, blue)
        accountBalanceView = balanceText
        account.addView(balanceText)
        val homePl = accountProfitLoss()
        accountOpenPlView = text("OPEN TRADE P/L: ${formatMoney(homePl.first)}", 12f, if (homePl.first >= 0) green else red, true)
        accountClosedPlView = text("CLOSED TRADE P/L: ${formatMoney(homePl.second)}", 12f, if (homePl.second >= 0) green else red, true)
        accountTotalPlView = text("TOTAL TRADE P/L: ${formatMoney(homePl.third)}", 12f, if (homePl.third >= 0) green else red, true)
        account.addView(accountOpenPlView)
        account.addView(accountClosedPlView)
        account.addView(accountTotalPlView)
        val statusText = text(if (accountConnected) "CONNECTED" else "ACCOUNT NOT CONNECTED", 12f,
            if (accountConnected) green else red, true)
        accountStatusView = statusText
        account.addView(statusText)
        account.addView(space(12))
             val acctBtn = actionButton(if (accountConnected) "ACCOUNT OPTIONS" else "CONNECT DERIV ACCOUNT") {
         if (accountConnected) openTab("Accounts") else showAccountModeDialog()
     }.apply {
         setTextColor(Color.BLACK)
     }
     accountActionButton = acctBtn
     account.addView(acctBtn)
     
        content.addView(account)
        content.addView(space(18))

        content.addView(text("INDEX MONITOR", 16f, green, true))
        content.addView(text("Live Deriv prices for all five synthetic indices.", 12f, whiteText))
        content.addView(space(10))

        indexes.forEach { symbol ->
            val indexCard = card(indexNameColor(symbol))
            val row = horizontal()
            row.addView(text(displayIndexName(symbol), 15f, indexNameColor(symbol), true),
                LinearLayout.LayoutParams(0, -2, 1f))
            val statusView = pill(
                if (latestPrices.containsKey(symbol)) "LIVE" else "CONNECTING",
                if (latestPrices.containsKey(symbol)) green else amber
            )
            indexStatusViews[symbol] = statusView
            row.addView(statusView)
            indexCard.addView(row)
            indexCard.addView(space(10))

            val priceRow = horizontal()
            priceRow.addView(text("LIVE PRICE", 11f, whiteText),
                LinearLayout.LayoutParams(0, -2, 1f))
            val priceView = text(latestPrices[symbol]?.let { formatPrice(symbol, it) } ?: "--", 17f, blue, true)
            priceViews[symbol] = priceView
            priceRow.addView(priceView)
            indexCard.addView(priceRow)
            val chartAudit = text(h1ChartAuditText(symbol), 10f, amber)
            h1ChartAuditViews[symbol] = chartAudit
            indexCard.addView(chartAudit)
            indexCard.addView(space(8))
            indexCard.addView(divider())
            indexCard.addView(space(8))
            val currentLevels = dailyLevels[symbol]
            val highView = text("PREVIOUS DAY HIGH: ${currentLevels?.first?.let { formatPrice(symbol, it) } ?: "--"}", 11f, green, bold = true)
            val lowView = text("PREVIOUS DAY LOW: ${currentLevels?.second?.let { formatPrice(symbol, it) } ?: "--"}", 11f, red, bold = true)
            highLevelViews[symbol] = highView
            lowLevelViews[symbol] = lowView
            indexCard.addView(highView)
            indexCard.addView(lowView)
            indexCard.addView(space(8))
            indexCard.addView(divider())
            indexCard.addView(space(8))

            indexCard.addView(text("MASTER DECISION", 11f, muted, bold = true))
            val decisionText = masterDecisionText(symbol)
            val decisionView = text(
                decisionText,
                12f,
                if (runningDirectionText(symbol) != null || !decisionText.startsWith("WAITING")) green else amber,
                bold = true
            )
            masterDecisionViews[symbol] = decisionView
            indexCard.addView(decisionView)

            val initialQualified = qualifiedStagesSummaryText(symbol)
            val qualifiedView = text(initialQualified, 11f, green, bold = true).apply {
                visibility = if (initialQualified.isBlank()) View.GONE else View.VISIBLE
                setPadding(0, dp(4), 0, 0)
            }
            qualifiedStagesViews[symbol] = qualifiedView
            indexCard.addView(qualifiedView)
            indexCard.addView(space(8))
            indexCard.addView(divider())
            indexCard.addView(space(8))
            indexCard.addView(text("7-STAGE STRATEGY CHECKLIST", 11f, whiteText, true))
            val recoveryBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            renderChecklistRows(recoveryBox, recoveryStatusText(symbol), 11f, false)
            recoveryStatusViews[symbol] = recoveryBox
            indexCard.addView(recoveryBox)

            content.addView(indexCard)
            content.addView(space(9))
        }
    }

private fun showTrade() {
countdownHandler.removeCallbacks(countdownTask)
countdownHandler.post(countdownTask)
pageHeading("RUNNING TRADES", "Seven-stage H1/M15 strategy executions.")
content.addView(autoTradingButton())
content.addView(space(10))
val summary = card()
summary.addView(text("3-DAY STARTING CAPITAL", 12f, gold, true))
summary.addView(text(String.format(Locale.US, "%.2f %s", dailyCapital, accountCurrency), 18f, blue, true))
summary.addView(text("ACCOUNT MODE: $executionMode", 12f, if (executionMode == "REAL") green else brightYellow, true))
summary.addView(text("ORIGINAL TRADE STAKE: 25% OF FIXED 3-DAY STARTING CAPITAL", 12f, gold))
content.addView(summary)
content.addView(space(12))
val cycleLedger = card()
cycleLedger.addView(text("3-DAY CYCLE PROFIT LEDGER", 13f, gold, true))
cycleLedger.addView(space(6))
cycleLedger.addView(text(threeDayCycleLedgerText(), 12f, whiteText, true))
content.addView(cycleLedger)
content.addView(space(16))
val activePositions = positions.values.filter { it.status != "CLOSED" }
val closedPositions = positions.values.filter { it.status == "CLOSED" }.sortedByDescending { it.closedAt }
content.addView(text("RUNNING TRADES", 17f, gold, true))
content.addView(space(8))
if (activePositions.isEmpty()) {
val empty = card()
empty.addView(text("NO RUNNING TRADES", 15f, ink, true))
empty.addView(text("No trade is currently open.", 13f, muted))
content.addView(empty)
} else {
activePositions.groupBy { it.symbol }.forEach { (symbol, indexPositions) ->
val c = card(indexNameColor(symbol))
val header = text("${displayIndexName(symbol)} · RUNNING POSITIONS   +", 14f,
indexNameColor(symbol), true)
c.addView(header)
c.addView(space(6))
val collapsedSummary = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
val detailsContainer = LinearLayout(this).apply {
orientation = LinearLayout.VERTICAL
visibility = View.GONE
}
indexPositions.forEachIndexed { index, p ->
if (index > 0) {
collapsedSummary.addView(space(6))
collapsedSummary.addView(divider())
collapsedSummary.addView(space(6))
detailsContainer.addView(space(8))
detailsContainer.addView(divider())
detailsContainer.addView(space(8))
}
if (p.status == "OPEN") {
val countdownView = text("TIME REMAINING: ${formatContractCountdown(p.expiryEpoch)}", 13f, blue, true)
tradeCountdownViews[p.localId] = countdownView
collapsedSummary.addView(countdownView)
}
val engineLabel = p.engineType.ifBlank { if (p.role == "EXISTING") "EXISTING CONTRACT" else "ENGINE NOT RECORDED" }
collapsedSummary.addView(text(engineLabel, 11f, gold, true))
val profitView = text("Profit / Loss: ${formatMoney(p.profit)}", 14f,
if (p.profit >= 0.0) green else red, true)
tradeProfitViews[p.localId] = profitView
collapsedSummary.addView(profitView)
val trailingView = text(trailingStopDisplayText(p), 12f,
if (p.trailingActivated) green else blue, true)
tradeTrailingViews[p.localId] = trailingView
collapsedSummary.addView(trailingView)
val stopLossLimit = roundStake(p.stake * 0.50)
collapsedSummary.addView(text(
"STOP LOSS: -50.00% (-${formatMoney(stopLossLimit)}) · ${if (p.stopLossClosePending) "CLOSING" else "ACTIVE"}",
12f,
red,
true
))
detailsContainer.addView(text("${p.engineType.ifBlank { p.role }} · ${p.direction}", 14f,
if (p.direction == "RISE") green else red, true))
detailsContainer.addView(text("Contract: ${if (p.contractId > 0L) p.contractId.toString() else "Pending"}", 12f, Color.WHITE))
detailsContainer.addView(text("Stake: ${formatMoney(p.stake)}", 13f, gold))
detailsContainer.addView(space(5))
detailsContainer.addView(text(entrySignalAuditText(p), 11.5f, Color.WHITE, true))
val statusView = text("Status: ${p.status}", 13f,
if (p.status == "OPEN") green else amber, true)
tradeStatusViews[p.localId] = statusView
detailsContainer.addView(statusView)
if (p.contractId > 0L && p.status == "OPEN") {
detailsContainer.addView(space(6))
detailsContainer.addView(actionButton("CLOSE THIS ${p.direction} TRADE", primary = false) {
AlertDialog.Builder(this@MainActivity)
.setTitle("CONFIRM TRADE CLOSURE")
.setMessage("Are you sure you want to close this ${p.direction} contract on ${displayIndexName(p.symbol)}?")
.setNegativeButton("CANCEL", null)
.setPositiveButton("CONFIRM CLOSE") { _, _ -> closeRunningPosition(p) }
.show()
})
}
}
val recoveryTradeView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
renderChecklistRows(recoveryTradeView, recoveryStatusText(symbol), 12f, true)
tradeRecoveryStatusViews[symbol] = recoveryTradeView
detailsContainer.addView(space(8))
detailsContainer.addView(text("TRADE LIFECYCLE", 12f, gold, true))
detailsContainer.addView(recoveryTradeView)
c.addView(collapsedSummary)
c.addView(detailsContainer)
header.setOnClickListener {
val expanding = detailsContainer.visibility != View.VISIBLE
detailsContainer.visibility = if (expanding) View.VISIBLE else View.GONE
header.text = "${displayIndexName(symbol)} · RUNNING POSITIONS   ${if (expanding) "−" else "+"}"
}
content.addView(c)
content.addView(space(8))
}
}
content.addView(space(10))
content.addView(divider())
content.addView(space(14))
content.addView(text("TRADE HISTORY", 17f, gold, true))
content.addView(text("Completed original contracts.", 12f, whiteText))
content.addView(space(8))
content.addView(actionButton("CLEAR TRADING HISTORY", primary = false) {
AlertDialog.Builder(this)
.setTitle("CLEAR TRADING HISTORY")
.setMessage("Are you sure you want to delete all completed trades? Running trades will not be affected.")
.setNegativeButton("CANCEL", null)
.setPositiveButton("CLEAR") { _, _ ->
val completedIds = positions.values
.filter { it.status == "CLOSED" }
.map { it.localId }
completedIds.forEach { positions.remove(it) }
derivService?.savePositions()
render()
}
.show()
})
content.addView(space(8))
if (closedPositions.isEmpty()) {
content.addView(text("No completed trades yet.", 12f, muted))
} else {
closedPositions.forEach { p ->
val c = card(indexNameColor(p.symbol))
c.addView(text("${displayIndexName(p.symbol)} · ${p.role}", 14f, indexNameColor(p.symbol), true))
c.addView(text("DIRECTION: ${p.direction}", 14f, if (p.direction == "RISE") green else red, true))
c.addView(text("Stake: ${formatMoney(p.stake)}", 13f, gold))
c.addView(space(5))
c.addView(text(entrySignalAuditText(p), 11.5f, gold, true))
c.addView(text("FINAL P/L: ${formatMoney(p.profit)}", 14f, if (p.profit >= 0.0) green else red, true))
val closedText = if (p.closedAt > 0L) java.text.DateFormat.getDateTimeInstance().format(java.util.Date(p.closedAt * 1000L)) else "Time unavailable"
c.addView(text("Closed: $closedText", 11f, gold))
content.addView(c)
content.addView(space(8))
}
}
tradeStatusView = text(if (accountConnected) "EXECUTION CONNECTED" else "CONNECT A DERIV ACCOUNT TO ENABLE EXECUTION", 12f, if (accountConnected) green else amber, true)
content.addView(tradeStatusView)
}
private fun formatContractCountdown(expiryEpoch: Long): String {
if (expiryEpoch <= 0L) return "Waiting for Deriv expiry time"
val nowEpochSeconds: Long = System.currentTimeMillis() / 1000L
val remainingSeconds: Long = (expiryEpoch - nowEpochSeconds).coerceAtLeast(0L)
val totalHours: Long = remainingSeconds / 3600L
val remainingDays: Long = totalHours / 24L
val hoursWithinDay: Long = totalHours - (remainingDays * 24L)
val totalMinutes: Long = remainingSeconds / 60L
val minutesWithinHour: Long = totalMinutes - (totalHours * 60L)
val secondsWithinMinute: Long = remainingSeconds - (totalMinutes * 60L)
return if (remainingDays > 0L) {
String.format(Locale.US, "%dd %02d:%02d:%02d", remainingDays, hoursWithinDay, minutesWithinHour, secondsWithinMinute)
} else {
String.format(Locale.US, "%02d:%02d:%02d", totalHours, minutesWithinHour, secondsWithinMinute)
}
}
private fun updateRunningTradeCountdowns() {
if (selectedTab != "Trade") return
tradeCountdownViews.forEach { (localId, view) ->
val position = positions[localId]
if (position == null || position.status != "OPEN") {
view.text = "TIME REMAINING: --"
} else {
view.text = "TIME REMAINING: ${formatContractCountdown(position.expiryEpoch)}"
}
}
}
private fun updateTradePositionViews(position: Position) {
tradeStatusViews[position.localId]?.apply {
text = "Status: ${position.status}"
setTextColor(if (position.status == "OPEN") green else amber)
}
tradeProfitViews[position.localId]?.apply {
text = "Profit / Loss: ${formatMoney(position.profit)}"
setTextColor(if (position.profit >= 0.0) green else red)
}
tradeTrailingViews[position.localId]?.apply {
text = trailingStopDisplayText(position)
setTextColor(if (position.trailingActivated) green else blue)
}
}

    private fun showAccounts() {
        pageHeading("ACCOUNTS", "Account access and connection settings.")
        val deriv = card()
        deriv.addView(text("DERIV ACCOUNT", 15f, gold, true))
        deriv.addView(space(6))
        deriv.addView(text("Account mode: $executionMode", 13f, if (executionMode == "REAL") green else brightYellow, true))
        deriv.addView(text(if (accountConnected) accountLabel else "Connection: Disconnected", 13f, Color.WHITE))
        deriv.addView(text(accountBalanceLabel, 13f, blue))
        val pl = accountProfitLoss()
        accountOpenPlView = text("OPEN TRADE P/L: ${formatMoney(pl.first)}", 13f, if (pl.first >= 0) green else red, true)
        accountClosedPlView = text("CLOSED TRADE P/L: ${formatMoney(pl.second)}", 13f, if (pl.second >= 0) green else red, true)
        accountTotalPlView = text("TOTAL TRADE P/L: ${formatMoney(pl.third)}", 13f, if (pl.third >= 0) green else red, true)
        deriv.addView(accountOpenPlView)
        deriv.addView(accountClosedPlView)
        deriv.addView(accountTotalPlView)
        deriv.addView(space(12))
        deriv.addView(actionButton(if (accountConnected) "SWITCH / CONNECT ACCOUNT" else "CONNECT DERIV") {
            showAccountModeDialog()
        }.apply {
            setTextColor(Color.BLACK)
        })
        deriv.addView(space(8))
        deriv.addView(actionButton("DISCONNECT DERIV", false) {
            disconnectDerivAccount()
        })
        content.addView(deriv)
        content.addView(space(12))

        if (platformUserRole != "investor" && platformUserRole != "trader") {
            val users = card()
            users.addView(text("USER ACCOUNT", 15f, green, true))
            users.addView(text(if (platformAuthenticated) platformUserName.ifBlank { "Signed-in account" } else "Sign in to view your profile", 13f, muted))
            users.addView(space(10))
            users.addView(actionButton("USER ACCOUNT", false) { openUserProfile() })
            content.addView(users)
            content.addView(space(12))

            val admin = card()
            admin.addView(text("ADMIN ACCOUNT", 15f, green, true))
            admin.addView(text(if (platformUserRole == "admin") "Administrator dashboard and registered-user management." else "Administrator access only.", 13f, muted))
            admin.addView(space(10))
            admin.addView(actionButton("ADMIN ACCOUNT", false) { openAdminDashboard() })
            content.addView(admin)
        }
    }

    private fun platformRequest(action: String, values: Map<String, String> = emptyMap(), onResult: (JSONObject) -> Unit) {
        if (!platformAuthenticated || platformAuthToken.isBlank()) {
            toast("Please sign in to your Volatilities Indicator account first.")
            showPlatformAuthScreen(false, "Please sign in to continue.")
            return
        }
        val form = FormBody.Builder().add("action", action)
        values.forEach { (key, value) -> form.add(key, value) }
        val request = Request.Builder().url(platformAuthUrl)
            .header("Authorization", "Bearer $platformAuthToken")
            .post(form.build()).build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { toast("Unable to contact the account server. Check your connection.") }
            }
            override fun onResponse(call: Call, response: Response) {
                val raw = response.body?.string().orEmpty()
                val result = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                response.close()
                runOnUiThread {
                    if (!result.optBoolean("ok")) {
                        val message = result.optString("message", "The account request could not be completed.")
                        toast(message)
                        if (response.code == 401) signOutPlatform()
                    } else onResult(result)
                }
            }
        })
    }

    private fun accountSubPage(title: String, subtitle: String): LinearLayout {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(pageColor) }
        val heading = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(12)) }
        heading.addView(text(title, 21f, gold, true))
        heading.addView(text(subtitle, 13f, Color.WHITE))
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(20)) }
        scroll.addView(body)
        root.addView(heading)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(actionButton("BACK TO ACCOUNTS", false) { selectedTab = "Accounts"; render() },
            LinearLayout.LayoutParams(-1, dp(52)).apply { setMargins(dp(18), dp(8), dp(18), dp(12)) })
        setContentView(root)
        return body
    }

    private fun addProfileField(target: LinearLayout, label: String, value: String) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(9), 0, dp(9)) }
        row.addView(text(label.uppercase(Locale.US), 11f, green, true))
        row.addView(text(value.ifBlank { "Not provided" }, 15f, ink))
        target.addView(row)
        target.addView(divider())
    }

    private fun openUserProfile() {
        if (!platformAuthenticated) {
            showPlatformAuthScreen(false, "Sign in to view your user profile.")
            return
        }
        platformRequest("profile") { result ->
            platformUser = result.optJSONObject("user") ?: platformUser
            platformUserName = platformUser.optString("full_name", platformUserName)
            platformUserRole = platformUser.optString("role", platformUserRole).lowercase(Locale.US)
            if (platformUserRole == "investor") showInvestorDerivScreen() else showUserProfile(platformUser)
        }
    }

    private fun showUserProfile(user: JSONObject) {
        val body = accountSubPage("USER PROFILE", "Your personal Volatilities Indicator account.")
        val panel = card()
        panel.addView(text(user.optString("full_name", platformUserName), 18f, green, true))
        panel.addView(space(8))
        addProfileField(panel, "Account role", user.optString("role", "user").uppercase(Locale.US))
        addProfileField(panel, "Account status", user.optString("status", "unknown").uppercase(Locale.US))
        addProfileField(panel, "Email address", user.optString("email"))
        addProfileField(panel, "Contact number", user.optString("phone"))
        addProfileField(panel, "Registration date", user.optString("created_at"))
        addProfileField(panel, "Subscription", "R500 · ${if (user.optString("subscription_status") == "approved" && user.optString("subscription_expiry_date") < java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())) "EXPIRED" else user.optString("subscription_status", "pending").uppercase(Locale.US)}")
        addProfileField(panel, "Subscription inception", user.optString("subscription_inception_date", "Not approved"))
        addProfileField(panel, "Subscription expiry", user.optString("subscription_expiry_date", "Not approved"))
        addProfileField(panel, "Proof of payment", if (user.optString("payment_proof_name").isNotBlank()) "Uploaded: ${user.optString("payment_proof_name")}" else "Not uploaded")
        body.addView(panel)
        body.addView(space(12))
        body.addView(actionButton("UPLOAD SUBSCRIPTION PROOF OF PAYMENT", true) { openPaymentProofPicker("subscription") })
        body.addView(space(8))
        body.addView(actionButton("UPLOAD INVESTMENT PROOF OF PAYMENT", false) { openPaymentProofPicker("investment") })
        body.addView(space(8))
        body.addView(actionButton("VIEW INVESTMENT PLANS", true) { loadInvestmentPlans(false) })
        body.addView(space(8))
        body.addView(actionButton("MY INVESTMENT PROFILE", false) { loadMyInvestments() })
        body.addView(space(8))
        body.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
    }

        private fun showInvestorProfile() {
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
            val isTrader = platformUserRole == "trader"
            val body = accountSubPage(
                if (isTrader) "TRADER PROFILE" else "INVESTOR PROFILE",
                if (isTrader) "Your Volatilities Indicator trader account." else "Your Volatilities Indicator investor account."
            )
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
            body.addView(actionButton("SIGN OUT", false) { signOutPlatform() })
        }
        }
private fun showInvestorPlanSelection() {
val current = platformUser.optString("investor_plan")
val options = arrayOf(
"Plan A — 50% in 15 days",
"Plan B — 100% in 30 days",
"UNLIMITED INVESTOR — No plan expiry or capital-growth ceiling"
)
val selected = when (current) {
"B" -> 1
"U" -> 2
else -> 0
}
AlertDialog.Builder(this).setTitle("Choose Investor Trading Plan")
.setSingleChoiceItems(options, selected, null)
.setNegativeButton("CANCEL", null)
.setPositiveButton("SUBMIT SELECTION") { dialog, _ ->
val index = (dialog as AlertDialog).listView.checkedItemPosition
val plan = when (index) {
1 -> "B"
2 -> "U"
else -> "A"
}
platformRequest("investor_select_plan", mapOf("plan" to plan)) {
toast(it.optString("message", "Investor plan selection submitted."))
showInvestorProfile()
}
}.show()
}
private var selectedProofType: String = "subscription"
private fun openPaymentProofPicker(proofType: String) {
selectedProofType = if (proofType == "investment") "investment" else "subscription"
if (!platformAuthenticated || platformAuthToken.isBlank()) {
toast("Please sign in before uploading proof of payment.")
return
}
val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
addCategory(Intent.CATEGORY_OPENABLE)
type = "*/*"
putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/jpeg", "image/png"))
}
@Suppress("DEPRECATION")
startActivityForResult(picker, paymentProofPickerRequest)
}
@Suppress("DEPRECATION")
override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
super.onActivityResult(requestCode, resultCode, data)
if (requestCode != paymentProofPickerRequest || resultCode != RESULT_OK) return
val uri = data?.data ?: return
val mimeType = contentResolver.getType(uri)?.lowercase(Locale.US).orEmpty()
if (mimeType !in listOf("application/pdf", "image/jpeg", "image/png")) {
toast("Please select a PDF, JPG or PNG proof of payment.")
return
}
try {
val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
if (bytes == null || bytes.isEmpty()) {
toast("The selected file could not be read.")
return
}
if (bytes.size > 5 * 1024 * 1024) {
toast("The proof of payment must not exceed 5 MB.")
return
}
val extension = when (mimeType) {
"application/pdf" -> "pdf"
"image/jpeg" -> "jpg"
else -> "png"
}
uploadPaymentProof(bytes, mimeType, "proof_of_payment.$extension", selectedProofType)
} catch (_: Exception) {
toast("Unable to read the selected proof of payment.")
}
}
private fun uploadPaymentProof(bytes: ByteArray, mimeType: String, fileName: String, proofType: String) {
if (!platformAuthenticated || platformAuthToken.isBlank()) {
toast("Please sign in before uploading proof of payment.")
return
}
val body = okhttp3.MultipartBody.Builder()
.setType(okhttp3.MultipartBody.FORM)
.addFormDataPart("action", "upload_payment_proof")
.addFormDataPart("proof_type", proofType)
.addFormDataPart("proof", fileName, bytes.toRequestBody(mimeType.toMediaType()))
.build()
val request = Request.Builder().url(platformAuthUrl)
.header("Authorization", "Bearer $platformAuthToken")
.post(body).build()
httpClient.newCall(request).enqueue(object : Callback {
override fun onFailure(call: Call, e: IOException) {
runOnUiThread { toast("Proof of payment could not be uploaded. Check your connection.") }
}
override fun onResponse(call: Call, response: Response) {
val code = response.code
val raw = response.body?.string().orEmpty()
response.close()
val result = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
runOnUiThread {
if (result.optBoolean("ok")) {
toast(result.optString("message", "Proof of payment uploaded successfully."))
if (platformUserRole == "investor") showInvestorProfile() else openUserProfile()
} else {
val message = result.optString("message").ifBlank { "Upload failed (HTTP $code)." }
toast(message)
if (code == 401) signOutPlatform()
}
}
}
})
}

    private fun openAdminDashboard() {
        if (!platformAuthenticated) {
            showPlatformAuthScreen(false, "Sign in with an administrator account to continue.")
            return
        }
        if (platformUserRole != "admin") {
            toast("Administrator access is required.")
            return
        }
        platformRequest("admin_users") { result -> showAdminDashboard(result.optJSONArray("users") ?: JSONArray()) }
    }

    private fun showAdminDashboard(users: JSONArray) {
        val body = accountSubPage("ADMIN DASHBOARD", "Administrator profile and registered-user management.")
        val adminCard = card()
        adminCard.addView(text("ADMINISTRATOR PROFILE", 15f, green, true))
        adminCard.addView(space(6))
        addProfileField(adminCard, "Name", platformUser.optString("full_name", platformUserName))
        addProfileField(adminCard, "Email", platformUser.optString("email"))
        addProfileField(adminCard, "Role", "ADMIN")
        body.addView(adminCard)
        body.addView(space(14))
        body.addView(text("PENDING APPROVALS", 17f, gold, true))
        body.addView(space(8))
        var pendingCount = 0
        for (i in 0 until users.length()) {
            val pendingUser = users.optJSONObject(i) ?: continue
            val uid = pendingUser.optString("id")
            val name = pendingUser.optString("full_name", "User")
            val subProof = pendingUser.optString("subscription_proof_name", pendingUser.optString("payment_proof_name"))
            val invProof = pendingUser.optString("investment_proof_name")
            if (subProof.isNotBlank() && pendingUser.optString("subscription_status", "pending") != "approved") {
                pendingCount++
                body.addView(text("$name · SUBSCRIPTION PAYMENT", 14f, ink, true))
                body.addView(actionButton("VIEW SUBSCRIPTION PROOF", false) { adminViewPaymentProof(uid, "subscription") })
                body.addView(actionButton("APPROVE SUBSCRIPTION", true) { adminDecision("admin_subscription_decision", uid, "approve") })
                body.addView(actionButton("REJECT SUBSCRIPTION", false) { adminDecision("admin_subscription_decision", uid, "reject") })
                body.addView(space(8))
            }
            if (invProof.isNotBlank() && pendingUser.optString("investment_payment_status", "pending") == "pending") {
                pendingCount++
                body.addView(text("$name · INVESTMENT PAYMENT", 14f, ink, true))
                body.addView(actionButton("VIEW INVESTMENT PROOF", false) { adminViewPaymentProof(uid, "investment") })
                body.addView(actionButton("APPROVE INVESTMENT PAYMENT", true) { adminDecision("admin_investment_payment_decision", uid, "approve") })
                body.addView(actionButton("REJECT INVESTMENT PAYMENT", false) { adminDecision("admin_investment_payment_decision", uid, "reject") })
                body.addView(space(8))
            }
            if (pendingUser.optString("role").equals("investor", true) && pendingUser.optString("investor_plan_status") == "pending" && pendingUser.optString("investor_plan").isNotBlank()) {
                pendingCount++
                body.addView(text("$name · INVESTOR PLAN ${pendingUser.optString("investor_plan")}", 14f, ink, true))
                body.addView(actionButton("APPROVE INVESTOR PLAN", true) { adminDecision("admin_investor_plan_decision", uid, "approve") })
                body.addView(actionButton("REJECT INVESTOR PLAN", false) { adminDecision("admin_investor_plan_decision", uid, "reject") })
                body.addView(space(8))
            }
        }
        if (pendingCount == 0) body.addView(text("No pending subscription, investment payment or investor plan approvals.", 13f, muted))
        body.addView(space(14))
        body.addView(text("INVESTMENT ADMINISTRATION", 17f, gold, true))
        body.addView(space(8))
        body.addView(actionButton("MANAGE SUBSCRIPTIONS", true) { loadAdminSubscriptions() })
        body.addView(space(8))
        body.addView(actionButton("MANAGE INVESTMENT PLANS", true) { loadInvestmentPlans(true) })
        body.addView(space(8))
        body.addView(actionButton("VIEW INVESTMENT REQUESTS", false) { loadAdminInvestments() })
        body.addView(space(18))
        val heading = horizontal()
        val registeredUserCount = (0 until users.length()).count { index ->
            users.optJSONObject(index)?.optString("role", "user")?.equals("admin", true) != true
        }
        heading.addView(text("REGISTERED USERS", 17f, gold, true), LinearLayout.LayoutParams(0, -2, 1f))
        heading.addView(text("$registeredUserCount total", 12f, ink))
        body.addView(heading)
        body.addView(space(8))
        if (registeredUserCount == 0) {
            body.addView(text("No registered users were returned by the server.", 14f, muted))
        }
        for (i in 0 until users.length()) {
            val user = users.optJSONObject(i) ?: continue
            if (user.optString("role", "user").equals("admin", true)) continue
            val item = card()
            item.addView(text(user.optString("full_name", "Unnamed user"), 15f, green, true))
            item.addView(text(user.optString("email"), 13f, ink))
            item.addView(space(4))
            val statusRow = horizontal()
            statusRow.addView(text("Status: ${user.optString("status", "unknown").uppercase(Locale.US)}", 12f,
                if (user.optString("status") == "approved") green else amber, true), LinearLayout.LayoutParams(0, -2, 1f))
            statusRow.addView(text("ACCOUNT TYPE: ${user.optString("role", "user").uppercase(Locale.US)}", 11f, muted))
            item.addView(statusRow)
            item.addView(space(8))
            item.addView(actionButton("OPEN USER PROFILE", false) { showAdminUserProfile(user) })
            body.addView(item)
            body.addView(space(9))
        }
        body.addView(actionButton("REFRESH REGISTERED USERS", true) { openAdminDashboard() })
    }

    private fun investmentRequest(action: String, values: Map<String, String> = emptyMap(), onResult: (JSONObject) -> Unit) {
        if (!platformAuthenticated || platformAuthToken.isBlank()) {
            toast("Please sign in to your Volatilities Indicator account first.")
            showPlatformAuthScreen(false, "Please sign in to continue.")
            return
        }
        val form = FormBody.Builder().add("action", action)
        values.forEach { (key, value) -> form.add(key, value) }
        val request = Request.Builder().url(investmentApiUrl)
            .header("Authorization", "Bearer $platformAuthToken")
            .post(form.build()).build()
        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                runOnUiThread { toast("Unable to contact the investment server. Check your connection.") }
            }
            override fun onResponse(call: Call, response: Response) {
                val statusCode = response.code
                val raw = response.body?.string().orEmpty()
                val result = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                response.close()
                runOnUiThread {
                    if (!result.optBoolean("ok")) {
                        toast(result.optString("message", "Investment request could not be completed."))
                        if (statusCode == 401) signOutPlatform()
                    } else onResult(result)
                }
            }
        })
    }

    private fun loadInvestmentPlans(admin: Boolean) {
        investmentRequest(if (admin) "admin_plans" else "plans") { result ->
            showInvestmentPlans(result.optJSONArray("plans") ?: JSONArray(), admin)
        }
    }

    private fun showInvestmentPlans(plans: JSONArray, admin: Boolean) {
        val body = accountSubPage(if (admin) "MANAGE INVESTMENT PLANS" else "INVESTMENT PLANS",
            if (admin) "Administrator controls for plan terms and availability." else "Choose an available plan and enter an amount between R1,000 and R5,000.")
        if (plans.length() == 0) body.addView(text("No plans are currently available.", 14f, muted))
        for (i in 0 until plans.length()) {
            val plan = plans.optJSONObject(i) ?: continue
            val item = card()
            item.addView(text(plan.optString("name"), 17f, green, true))
            item.addView(space(6))
            addProfileField(item, "Plan duration", "${plan.optInt("duration_days")} days")
            addProfileField(item, "Total projected growth", "${plan.optDouble("total_growth_percent").toInt()}% simple growth")
            addProfileField(item, "Investment range", "R${moneyText(plan.optDouble("min_amount"))} – R${moneyText(plan.optDouble("max_amount"))}")
            if (admin) {
                addProfileField(item, "Availability", if (plan.optBoolean("enabled", true)) "ENABLED" else "DISABLED")
                item.addView(actionButton("EDIT PLAN", true) { showEditInvestmentPlanDialog(plan) })
            } else {
                item.addView(actionButton("SELECT PLAN", true) { showSelectInvestmentPlanDialog(plan) })
            }
            body.addView(item)
            body.addView(space(10))
        }
        if (admin) body.addView(actionButton("ADD NEW PLAN", false) { showEditInvestmentPlanDialog(JSONObject()) })
    }

    private fun moneyText(value: Double): String = String.format(Locale.US, "%,.2f", value)

    private fun showSelectInvestmentPlanDialog(plan: JSONObject) {
        val amountInput = EditText(this).apply {
            hint = "Investment amount (R1,000 – R5,000)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(ink)
        }
val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
wrap.addView(text("${plan.optString("name")} · ${plan.optInt("duration_days")} days", 14f, green, true))
wrap.addView(space(8)); wrap.addView(amountInput)
AlertDialog.Builder(this).setTitle("Select investment plan").setView(wrap)
.setNegativeButton("CANCEL", null)
.setPositiveButton("CONTINUE") { _, _ ->
val amount = amountInput.text.toString().trim().toDoubleOrNull()
if (amount == null) { toast("Enter a valid investment amount."); return@setPositiveButton }
investmentRequest("select_plan", mapOf("plan_id" to plan.optString("plan_id"), "amount" to amount.toString())) {
toast(it.optString("message", "Plan selected.")); loadMyInvestments()
}
}.show()
}
private fun loadMyInvestments() {
investmentRequest("profile") { result -> showMyInvestments(result.optJSONArray("investments") ?: JSONArray()) }
}
private fun showMyInvestments(investments: JSONArray) {
val body = accountSubPage("MY INVESTMENTS", "Your selected plans and projected progress.")
if (investments.length() == 0) body.addView(text("You have not selected an investment plan yet.", 14f, muted))
for (i in 0 until investments.length()) {
val inv = investments.optJSONObject(i) ?: continue
val item = card()
item.addView(text(inv.optString("plan_name"), 17f, green, true))
addProfileField(item, "Status", friendlyInvestmentStatus(inv.optString("status")))
addProfileField(item, "Invested amount", "R${moneyText(inv.optDouble("invested_amount"))}")
addProfileField(item, "Plan duration", "${inv.optInt("duration_days")} days")
addProfileField(item, "Investment date", inv.optString("investment_date", "Pending approval"))
addProfileField(item, "Expiry date", inv.optString("expiry_date", "Pending approval"))
addProfileField(item, "Daily projected growth", "R${moneyText(inv.optDouble("daily_growth_amount"))}")
addProfileField(item, "Projected growth to date", "R${moneyText(inv.optDouble("accrued_projected_growth"))}")
addProfileField(item, "Potential projected return", "R${moneyText(inv.optDouble("potential_return"))}")
val wStatus = inv.optString("withdrawal_status").trim()
if (wStatus.isNotEmpty() && wStatus != "null") {
    addProfileField(item, "Withdrawal status", friendlyInvestmentStatus(wStatus))
}
if (inv.optBoolean("withdrawal_available") && (wStatus.isEmpty() || wStatus == "null" || wStatus == "WITHDRAWAL_REJECTED" || wStatus == "DEMO_REJECTED")) {
    item.addView(actionButton("REQUEST WITHDRAWAL", true) { showWithdrawalRequestDialog(inv) })
}
body.addView(item); body.addView(space(10))
}
}
    private fun friendlyInvestmentStatus(status: String): String = when (status.uppercase(Locale.US)) {
        "PENDING_DEPOSIT", "PENDING_DEMO_DEPOSIT" -> "PENDING DEPOSIT REVIEW"
        "ACTIVE", "APPROVED", "DEMO_APPROVED" -> "APPROVED · GROWTH ACTIVE"
        "EXPIRED", "MATURED" -> "EXPIRED · READY FOR WITHDRAWAL"
        "PENDING_WITHDRAWAL", "PENDING_DEMO_REVIEW" -> "PENDING WITHDRAWAL REVIEW"
        "WITHDRAWAL_APPROVED", "DEMO_APPROVED_NOT_PAID" -> "WITHDRAWAL APPROVED"
        "WITHDRAWAL_REJECTED", "DEMO_REJECTED" -> "WITHDRAWAL REJECTED"
        else -> status.replace('_', ' ').uppercase(Locale.US)
    }
 
private fun showWithdrawalRequestDialog(inv: JSONObject) {
val amount = EditText(this).apply { hint = "Requested amount"; inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL; setTextColor(ink) }
AlertDialog.Builder(this).setTitle("Request withdrawal review").setMessage("This submits a request for administrator review; it does not transfer money.")
.setView(amount).setNegativeButton("CANCEL", null).setPositiveButton("SUBMIT") { _, _ ->
val value = amount.text.toString().trim().toDoubleOrNull()
if (value == null || value <= 0) { toast("Enter a valid amount."); return@setPositiveButton }
investmentRequest("request_demo_withdrawal", mapOf("investment_id" to inv.optString("investment_id"), "amount" to value.toString())) {
toast(it.optString("message", "Request submitted.")); loadMyInvestments()
}
}.show()
}
private fun showEditInvestmentPlanDialog(plan: JSONObject) {
val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
fun field(hint: String, value: String): EditText = EditText(this).apply { this.hint = hint; setText(value); setTextColor(ink); setSingleLine(true) }.also { fields.addView(it) }
val id = field("Plan ID", plan.optString("plan_id"))
val name = field("Plan name", plan.optString("name"))
val days = field("Duration in days", plan.optString("duration_days"))
val growth = field("Total projected growth (%)", plan.optString("total_growth_percent"))
val min = field("Minimum amount", plan.optString("min_amount", "1000"))
val max = field("Maximum amount", plan.optString("max_amount", "5000"))
val enabled = android.widget.CheckBox(this).apply { text = "Plan enabled"; setTextColor(ink); isChecked = plan.optBoolean("enabled", true) }
fields.addView(enabled)
AlertDialog.Builder(this).setTitle(if (plan.optString("plan_id").isBlank()) "Add investment plan" else "Edit investment plan")
.setView(fields).setNegativeButton("CANCEL", null).setPositiveButton("SAVE") { _, _ ->
val values = mapOf("plan_id" to id.text.toString().trim(), "name" to name.text.toString().trim(),
"duration_days" to days.text.toString().trim(), "total_growth_percent" to growth.text.toString().trim(),
"min_amount" to min.text.toString().trim(), "max_amount" to max.text.toString().trim(), "enabled" to if (enabled.isChecked) "1" else "0")
investmentRequest("admin_save_plan", values) { toast(it.optString("message", "Plan saved.")); loadInvestmentPlans(true) }
}.show()
}
private fun loadAdminSubscriptions() {
platformRequest("admin_users") { result ->
val users = result.optJSONArray("users") ?: JSONArray()
val body = accountSubPage("MANAGE SUBSCRIPTIONS", "Review subscription payments and subscription status.")
var count = 0
for (i in 0 until users.length()) {
val user = users.optJSONObject(i) ?: continue
val uid = user.optString("id")
val proofName = user.optString("subscription_proof_name", user.optString("payment_proof_name"))
val status = user.optString("subscription_status", "pending")
val item = card()
item.addView(text(user.optString("full_name", "User"), 16f, green, true))
addProfileField(item, "Email", user.optString("email"))
addProfileField(item, "Subscription", "R500")
addProfileField(item, "Status", status.replace('_', ' ').uppercase(Locale.US))
addProfileField(item, "Proof of payment", if (proofName.isBlank()) "Not uploaded" else proofName)
if (proofName.isNotBlank()) {
item.addView(actionButton("VIEW SUBSCRIPTION PROOF", false) { adminViewPaymentProof(uid, "subscription") })
if (status != "approved") {
item.addView(actionButton("APPROVE SUBSCRIPTION", true) {
adminDecision("admin_subscription_decision", uid, "approve")
})
item.addView(actionButton("REJECT SUBSCRIPTION", false) {
adminDecision("admin_subscription_decision", uid, "reject")
})
}
}
body.addView(item)
body.addView(space(8))
count++
}
if (count == 0) body.addView(text("No registered accounts found.", 14f, muted))
}
}
private fun loadAdminInvestments() {
investmentRequest("admin_investments") { result -> showAdminInvestments(result.optJSONArray("investments") ?: JSONArray()) }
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
            addProfileField(item, "Plan duration", "${inv.optInt("duration_days")} days")
            addProfileField(item, "Investment date", inv.optString("investment_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Expiry date", inv.optString("expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Pending approval")
            addProfileField(item, "Daily projected growth", "R${moneyText(inv.optDouble("daily_growth_amount"))}")
            addProfileField(item, "Projected growth to date", "R${moneyText(inv.optDouble("accrued_projected_growth"))}")
            addProfileField(item, "Potential projected return", "R${moneyText(inv.optDouble("potential_return"))}")
            addProfileField(item, "Status", friendlyInvestmentStatus(inv.optString("status")))
            val wStatus = inv.optString("withdrawal_status").trim()
            if (wStatus.isNotEmpty() && wStatus != "null") {
                addProfileField(item, "Withdrawal status", friendlyInvestmentStatus(wStatus))
                val wAmt = inv.optDouble("withdrawal_amount", 0.0)
                if (wAmt > 0.0) addProfileField(item, "Requested withdrawal", "R${moneyText(wAmt)}")
            }
            if (inv.optString("status") in listOf("PENDING_DEPOSIT", "PENDING_DEMO_DEPOSIT")) {
                item.addView(actionButton("APPROVE DEPOSIT", true) {
                    investmentRequest("admin_demo_approve_deposit", mapOf("investment_id" to inv.optString("investment_id"))) {
                        toast(it.optString("message", "Deposit approved."))
                        loadAdminInvestments()
                    }
                })
            }
            if (wStatus in listOf("PENDING_WITHDRAWAL", "PENDING_DEMO_REVIEW")) {
                item.addView(actionButton("APPROVE WITHDRAWAL", true) { decideInvestmentWithdrawal(inv, "approve") })
                item.addView(space(6))
                item.addView(actionButton("REJECT WITHDRAWAL", false) { decideInvestmentWithdrawal(inv, "reject") })
            }
            body.addView(item)
            body.addView(space(10))
        }
        }
private fun decideInvestmentWithdrawal(inv: JSONObject, decision: String) {
investmentRequest("admin_demo_withdrawal_decision", mapOf("investment_id" to inv.optString("investment_id"), "decision" to decision)) {
toast(it.optString("message", "Withdrawal review updated.")); loadAdminInvestments()
}
}
private fun showAdminUserProfile(user: JSONObject) {
val userId = user.optString("id")
val body = accountSubPage("USER PROFILE", "Administrator controls for this registered user.")
val panel = card()
panel.addView(text(user.optString("full_name"), 17f, green, true))
panel.addView(space(8))
addProfileField(panel, "Email", user.optString("email"))
addProfileField(panel, "Contact number", user.optString("phone"))
addProfileField(panel, "Role", user.optString("role", "user").uppercase(Locale.US))
addProfileField(panel, "Status", user.optString("status", "unknown").uppercase(Locale.US))
addProfileField(panel, "Registered", user.optString("created_at"))
addProfileField(panel, "Subscription proof", if (user.optString("subscription_proof_name", user.optString("payment_proof_name")).isNotBlank()) "Uploaded" else "Not uploaded")
addProfileField(panel, "Investment proof", if (user.optString("investment_proof_name").isNotBlank()) "Uploaded" else "Not uploaded")
addProfileField(panel, "Investment payment", user.optString("investment_payment_status", "pending").uppercase(Locale.US))
addProfileField(panel, "Subscription", user.optString("subscription_status", "pending").uppercase(Locale.US))
addProfileField(panel, "Subscription expiry", user.optString("subscription_expiry_date", "Not approved"))
addProfileField(panel, "Investor plan", when (user.optString("investor_plan")) { "A" -> "Plan A · 15 days"; "B" -> "Plan B · 30 days"; else -> "Not selected" })
addProfileField(panel, "Investor plan status", user.optString("investor_plan_status", "not_selected").replace('_', ' ').uppercase(Locale.US))
val planStartDate = user.optString("investor_plan_start_date").takeUnless { it.isBlank() || it == "null" } ?: "Not approved"
val planExpiryDate = user.optString("investor_plan_expiry_date").takeUnless { it.isBlank() || it == "null" } ?: "Not approved"
addProfileField(panel, "Investor plan start date", planStartDate)
addProfileField(panel, "Investor plan expiry date", planExpiryDate)
body.addView(panel)
if (user.optString("subscription_proof_name", user.optString("payment_proof_name")).isNotBlank()) {
body.addView(actionButton("VIEW SUBSCRIPTION PROOF", true) { adminViewPaymentProof(userId, "subscription") })
body.addView(space(8))
body.addView(actionButton("APPROVE SUBSCRIPTION", true) { adminDecision("admin_subscription_decision", userId, "approve") })
body.addView(space(8))
body.addView(actionButton("REJECT SUBSCRIPTION", false) { adminDecision("admin_subscription_decision", userId, "reject") })
}
if (user.optString("investment_proof_name").isNotBlank()) {
body.addView(space(8))
body.addView(actionButton("VIEW INVESTMENT PROOF", true) { adminViewPaymentProof(userId, "investment") })
body.addView(space(8))
body.addView(actionButton("APPROVE INVESTMENT PAYMENT", true) { adminDecision("admin_investment_payment_decision", userId, "approve") })
body.addView(space(8))
body.addView(actionButton("REJECT INVESTMENT PAYMENT", false) { adminDecision("admin_investment_payment_decision", userId, "reject") })
}
if (user.optString("role").equals("investor", true) && user.optString("investor_plan_status") == "pending") {
body.addView(space(8))
body.addView(actionButton("APPROVE INVESTOR PLAN", true) { adminDecision("admin_investor_plan_decision", userId, "approve") })
body.addView(space(8))
body.addView(actionButton("REJECT INVESTOR PLAN", false) { adminDecision("admin_investor_plan_decision", userId, "reject") })
}
body.addView(space(12))
body.addView(actionButton("EDIT USER PROFILE", true) { showEditUserDialog(user) })
body.addView(space(8))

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
when (user.optString("status", "pending").lowercase(Locale.US)) {
"pending" -> body.addView(actionButton("APPROVE USER", true) { adminUserAction("admin_approve_user", userId) })
"suspended" -> body.addView(actionButton("REACTIVATE USER", true) { adminUserAction("admin_reactivate_user", userId) })
else -> body.addView(actionButton("SUSPEND USER", false) {
AlertDialog.Builder(this).setTitle("Suspend user?")
.setMessage("This user will no longer be able to sign in.")
.setNegativeButton("CANCEL", null)
.setPositiveButton("SUSPEND") { _, _ -> adminUserAction("admin_suspend_user", userId) }.show()
})
}
body.addView(space(8))
body.addView(actionButton("DELETE USER", false) {
AlertDialog.Builder(this).setTitle("Delete user?")
.setMessage("This permanently deletes this user account. This action cannot be undone.")
.setNegativeButton("CANCEL", null)
.setPositiveButton("DELETE") { _, _ -> adminUserAction("admin_delete_user", userId) }.show()
})
}
private fun adminDecision(action: String, userId: String, decision: String) {
platformRequest(action, mapOf("user_id" to userId, "decision" to decision)) {
toast(it.optString("message", "Decision saved."))
openAdminDashboard()
}
}
private fun adminViewPaymentProof(userId: String, proofType: String) {
platformRequest("admin_get_payment_proof", mapOf("user_id" to userId, "proof_type" to proofType)) { result ->
try {
val bytes = android.util.Base64.decode(result.optString("content"), android.util.Base64.DEFAULT)
val mime = result.optString("mime", "application/octet-stream")
val extension = when (mime) { "application/pdf" -> "pdf"; "image/jpeg" -> "jpg"; "image/png" -> "png"; else -> "bin" }
val file = java.io.File(cacheDir, "payment-proof-$userId.$extension")
file.writeBytes(bytes)
val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
startActivity(Intent.createChooser(view, "View proof of payment"))
} catch (_: Exception) { toast("No application is available to open this proof of payment.") }
}
}
private fun adminUserAction(action: String, userId: String) {
platformRequest(action, mapOf("user_id" to userId)) {
toast(it.optString("message", "User account updated."))
openAdminDashboard()
}
}
private fun showEditUserDialog(user: JSONObject) {
val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
fun edit(hint: String, value: String): EditText = EditText(this).apply {
this.hint = hint; setText(value); setTextColor(ink); setSingleLine(true)
}.also { fields.addView(it) }
val first = edit("First name", user.optString("first_name"))
val surname = edit("Surname", user.optString("surname"))
val email = edit("Email address", user.optString("email"))
val phone = edit("Contact number", user.optString("phone"))
val password = edit("New password (leave blank to keep current)", "")
password.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
AlertDialog.Builder(this).setTitle("Edit user profile").setView(fields)
.setNegativeButton("CANCEL", null)
.setPositiveButton("SAVE") { _, _ ->
val values = mapOf(
"user_id" to user.optString("id"), "first_name" to first.text.toString().trim(),
"surname" to surname.text.toString().trim(), "email" to email.text.toString().trim(),
"phone" to phone.text.toString().trim(), "password" to password.text.toString()
)
platformRequest("admin_edit_user", values) {
toast(it.optString("message", "User details updated."))
openAdminDashboard()
}
}.show()
}
private fun autoTradingButton(): View {
val button = actionButton(
if (autoTradingEnabled) "AUTO TRADING: ON" else "AUTO TRADING: OFF",
primary = autoTradingEnabled
) { toggleAutoTrading() }
button.setTextColor(Color.BLACK)
button.background = rounded(
if (autoTradingEnabled) green else red,
if (autoTradingEnabled) green else red,
10
)
return button
}
private fun showSettings() {
pageHeading("SETTINGS", "Application preferences.")
val c = card()
c.addView(text("APPLICATION", 15f, gold, true))
c.addView(space(8))
c.addView(settingRow("Interface", if (darkInterface) "Dark" else "Light") {
showInterfaceDialog()
})
c.addView(divider())
c.addView(settingRow("Auto trading", if (autoTradingEnabled) "ON" else "OFF") {
toggleAutoTrading()
})
c.addView(divider())
c.addView(marketIndexSettingRow())
c.addView(divider())
c.addView(settingRow("Market feed", if (marketFeedConnected) "Connected" else "Connecting"))
c.addView(divider())
c.addView(settingRow("Trading account", "$executionMode · " + if (accountConnected) "Connected" else "Not connected"))
content.addView(c)
}
private fun marketIndexSettingRow(): View {
val wrapper = LinearLayout(this).apply {
orientation = LinearLayout.VERTICAL
setPadding(0, dp(12), 0, dp(12))
}
wrapper.addView(text("Market indexes", 14f, green, true))
val indexRow = horizontal().apply { gravity = Gravity.CENTER_VERTICAL }
indexes.forEach { symbol ->
val item = text(displayIndexName(symbol), 10f, indexNameColor(symbol), true).apply {
gravity = Gravity.CENTER
setPadding(dp(2), dp(7), dp(2), dp(7))
}
indexRow.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
}
wrapper.addView(indexRow)
return wrapper
}
private fun updateConnectionLabels(message: String) {
if (selectedTab == "Home") {
val isLive = marketFeedConnected
feedPillView?.apply {
text = if (isLive) "LIVE" else "CONNECTING"
setTextColor(if (isLive) Color.BLACK else amber)
background = rounded(
if (isLive) green else Color.WHITE,
if (isLive) green else amber,
20
)
}
}
}
private fun renderIfHome() {
if (selectedTab == "Home") render()
}
private fun pageHeading(title: String, subtitle: String) {
content.addView(text(title, 21f, gold, true))
content.addView(text(subtitle, 13f, whiteText))
content.addView(space(18))
}
private fun settingRow(label: String, value: String, action: (() -> Unit)? = null): View {
val row = horizontal()
row.gravity = Gravity.CENTER_VERTICAL
row.setPadding(0, dp(12), 0, dp(12))
row.addView(text(label, 14f, green, true), LinearLayout.LayoutParams(0, -2, 1f))
val valueColor = if (label == "Trading account") {
    if (executionMode == "REAL") green else brightYellow
} else whiteText
row.addView(text(value, 13f, valueColor))
if (action != null) {
row.isClickable = true
row.setOnClickListener { action() }
val selectable = android.util.TypedValue()
theme.resolveAttribute(android.R.attr.selectableItemBackground, selectable, true)
if (selectable.resourceId != 0) {
row.setBackgroundResource(selectable.resourceId)
}
}
return row
}
private fun showInterfaceDialog() {
val options = arrayOf("Light", "Dark")
AlertDialog.Builder(this)
.setTitle("Choose interface")
.setSingleChoiceItems(options, if (darkInterface) 1 else 0) { dialog, which ->
darkInterface = which == 1
settingsPrefs.edit().putBoolean("dark_interface", darkInterface).apply()
dialog.dismiss()
window.statusBarColor = pageColor
window.navigationBarColor = if (darkInterface) pageColor else Color.WHITE
window.decorView.systemUiVisibility = if (darkInterface) 0 else
View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
render()
}
.setNegativeButton("CANCEL", null)
.show()
}
private fun bottomNavigation(): View {
val nav = LinearLayout(this).apply {
orientation = LinearLayout.HORIZONTAL
gravity = Gravity.CENTER
setBackgroundColor(if (darkInterface) Color.rgb(0, 7, 5) else Color.WHITE)
setPadding(dp(6), dp(8), dp(6), dp(8))
elevation = dp(8).toFloat()
}
val tabs = if (platformUserRole == "investor" || platformUserRole == "trader") listOf("Trade", "Accounts", "Profile") else listOf("Home", "Trade", "Accounts", "Settings")
tabs.forEach { tab ->
val item = TextView(this).apply {
text = tab
textSize = 12f
gravity = Gravity.CENTER
setTypeface(null, if (selectedTab == tab) Typeface.BOLD else Typeface.NORMAL)
setTextColor(if (selectedTab == tab) green else gold)
setPadding(dp(4), dp(8), dp(4), dp(8))
setOnClickListener { openTab(tab) }
}
nav.addView(item, LinearLayout.LayoutParams(0, -2, 1f))
}
return nav
}
private fun openTab(tab: String) {
if ((platformUserRole == "investor" || platformUserRole == "trader") && tab !in listOf("Trade", "Accounts", "Profile")) {
    toast("Access is limited to Trade, Accounts and Profile.")
    return
}
selectedTab = tab
render()
}
    private fun refreshNow() {
        val service = derivService
        if (service != null) {
            service.client.requestHistoricalCandles()
            if (accountConnected) {
                service.client.requestBalance()
                service.client.requestOpenTrades()
            }
            indexes.forEach { sym ->
                service.m15CandlesByIndex[sym]?.let { service.onManualRefreshM15(sym) }
            }
        } else {
            startMarketFeedService()
        }
        renderedTab = ""
        render()
        toast("Refreshing market data & positions…")
    }
    
private fun card(accent: Int? = null): LinearLayout {
val fill = if (darkInterface && accent != null) {
val r = Color.red(accent) / 10
val g = Color.green(accent) / 10
val b = Color.blue(accent) / 10
Color.rgb(5 + r, 12 + g, 12 + b)
} else cardColor
val stroke = accent ?: lineColor
return LinearLayout(this).apply {
orientation = LinearLayout.VERTICAL
setPadding(dp(14), dp(14), dp(14), dp(14))
background = rounded(fill, stroke, 14)
elevation = dp(1).toFloat()
}
}
private fun actionButton(label: String, primary: Boolean = true, action: () -> Unit): Button {
return Button(this).apply {
text = label
textSize = 12f
isAllCaps = false
setTextColor(if (primary) Color.WHITE else green)
background = rounded(if (primary) green else if (darkInterface) Color.rgb(8, 42, 28) else Color.rgb(235, 247, 241),
if (primary) green else if (darkInterface) lineColor else Color.rgb(210, 235, 222), 10)
setPadding(dp(12), dp(8), dp(12), dp(8))
setOnClickListener { action() }
}
}
private fun pill(label: String, color: Int): TextView {
val isLive = color == green
return TextView(this).apply {
text = label
textSize = 10f
setTypeface(null, Typeface.BOLD)
setTextColor(if (isLive) Color.BLACK else color)
setPadding(dp(9), dp(5), dp(9), dp(5))
background = rounded(
if (isLive) green else Color.WHITE,
if (isLive) green else color,
20
)
}
}
private fun text(value: CharSequence, size: Float, color: Int, bold: Boolean = false): TextView {
return TextView(this).apply {
text = value
textSize = size
setTextColor(color)
if (bold) setTypeface(null, Typeface.BOLD)
}
}
private fun horizontal() = LinearLayout(this).apply {
orientation = LinearLayout.HORIZONTAL
gravity = Gravity.CENTER_VERTICAL
}
private fun divider() = View(this).apply {
setBackgroundColor(lineColor)
layoutParams = LinearLayout.LayoutParams(-1, dp(1))
}
private fun space(height: Int) = View(this).apply {
layoutParams = LinearLayout.LayoutParams(1, dp(height))
}
private fun rounded(fill: Int, stroke: Int, radius: Int): GradientDrawable {
return GradientDrawable().apply {
setColor(fill)
setCornerRadius(dp(radius).toFloat())
setStroke(dp(1), stroke)
}
}
private fun indexNameColor(symbol: String): Int = when (symbol) {
"R_10" -> blue
"R_25" -> green
"R_50" -> gold
"R_75" -> red
"R_100" -> Color.rgb(156, 39, 176)
else -> ink
}
private fun displayIndexName(symbol: String): String {
return when (symbol) {
"R_10" -> "VIX 10"
"R_25" -> "VIX 25"
"R_50" -> "VIX 50"
"R_75" -> "VIX 75"
"R_100" -> "VIX 100"
else -> symbol
}
}
private fun priceDecimals(symbol: String): Int = when (symbol) {
"R_10", "R_25" -> 3
"R_50" -> 4
"R_75", "R_100" -> 2
else -> 2
}
private fun formatPrice(symbol: String, value: Double): String =
String.format(Locale.US, "%,.${priceDecimals(symbol)}f", value)
private fun h1ChartAuditText(symbol: String): String {
val candle = candlesByIndex[symbol]?.lastOrNull()
?: return "H1 CHART DATA: WAITING FOR DERIV CANDLES"
val live = latestPrices[symbol]
val delta = live?.minus(candle.close)
val liveStr = live?.let { formatPrice(symbol, it) } ?: "--"
return "H1 CANDLE · OPENED ${formatAuditDateTime(candle.epoch)}\n" +
"O ${formatPrice(symbol, candle.open)}  H ${formatPrice(symbol, candle.high)}  " +
"L ${formatPrice(symbol, candle.low)}  C ${formatPrice(symbol, candle.close)}\n" +
"LIVE vs H1 CLOSE: $liveStr vs ${formatPrice(symbol, candle.close)}" +
(delta?.let { " · Δ ${formatPrice(symbol, it)}" } ?: "")
}
private fun dp(value: Int): Int =
(value * resources.displayMetrics.density).toInt()
private fun toast(message: String) {
android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
}
}


