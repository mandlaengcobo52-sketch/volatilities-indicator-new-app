Reviewing DerivConnectionService.kt and AndroidManifest.xml shows four things to add so your connection stays alive permanently until you explicitly tap Disconnect: [1]
1. Missing onM15Candles Forwarder in DerivConnectionService.kt:
	• Notice DerivConnectionService forwards onCandles, onTick, and onTradeData to activityCallback, but override fun onM15Candles(...) is missing in the DerivApiClient.Callback wrapper! Adding override fun onM15Candles ensures M15 candle updates always pass through cleanly. [1]
2. Screen-Off CPU Lock (PowerManager.PARTIAL_WAKE_LOCK):
	• Keeps the CPU awake while the service is running so Android Doze mode never freezes your WebSocket heartbeat or trailing stop when your screen turns off.
3. Automatic Network-Switch Recovery (ConnectivityManager.NetworkCallback):
	• Listens for Wi-Fi / mobile-data changes and immediately runs ensureConnectedOnResume(...) whenever connectivity returns (unless manuallyDisconnected is true).
4. Live Foreground Notification Status:
	• Updates the persistent notification text dynamically between "Connected · Maintaining Deriv connection" and "Reconnecting to Deriv..." so Android treats the foreground service as actively working.

Step 1: Add Permissions to AndroidManifest.xml

In AndroidManifest.xml, add these two lines right below <uses-permission android:name="android.permission.POST_NOTIFICATIONS" /> (line 7):
xml
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
Use code with caution.

Step 2: Replace DerivConnectionService.kt With This Hardened Version

Copy and paste this complete replacement into DerivConnectionService.kt: [1]
kotlin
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
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject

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

    fun getPlatformUserId(): String = activePlatformUserId

    fun setPlatformUser(userId: String) {
        val normalized = userId.trim()
        if (normalized == activePlatformUserId) return
        if (activePlatformUserId.isNotBlank() || client.isConnected() || client.isConnecting()) {
            client.disconnectAccount()
        }
        activePlatformUserId = normalized
    }

    val client: DerivApiClient by lazy {
        DerivApiClient(object : DerivApiClient.Callback {

            override fun onConnecting(message: String) {
                updateNotificationText("Reconnecting to Deriv...")
                activityCallback?.onConnecting(message)
            }

            override fun onConnected(
                accountId: String,
                accountType: String
            ) {
                updateNotificationText("Connected ($accountType) · Maintaining Deriv connection")
                activityCallback?.onConnected(accountId, accountType)
            }

            override fun onBalance(
                balance: Double,
                currency: String
            ) {
                activityCallback?.onBalance(balance, currency)
            }

            override fun onTick(
                symbol: String,
                quote: Double,
                epoch: Long
            ) {
                activityCallback?.onTick(symbol, quote, epoch)
            }

            override fun onCandles(
                symbol: String,
                candles: List<DerivApiClient.Candle>
            ) {
                activityCallback?.onCandles(symbol, candles)
            }

            override fun onM15Candles(
                symbol: String,
                candles: List<DerivApiClient.Candle>
            ) {
                activityCallback?.onM15Candles(symbol, candles)
            }

            override fun onMarketDataError(
                symbol: String,
                message: String
            ) {
                activityCallback?.onMarketDataError(symbol, message)
            }

            override fun onError(message: String) {
                activityCallback?.onError(message)
            }

            override fun onTradeData(json: JSONObject) {
                activityCallback?.onTradeData(json)
            }

            override fun onDisconnected() {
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

        val notification = buildNotification("Maintaining Deriv connection")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(
                NOTIFICATION_ID,
                notification
            )
        }
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        if (intent == null || intent.action == ACTION_BOOT_RECONNECT) {
            reconnectStoredSessionIfAllowed()
        } else {
            val requestedOwner = intent.getStringExtra(EXTRA_PLATFORM_USER_ID).orEmpty()
            if (requestedOwner.isNotBlank()) setPlatformUser(requestedOwner)
        }

        return START_STICKY
    }

    private fun reconnectStoredSessionIfAllowed() {
        val authPrefs = getSharedPreferences("vi_platform_auth", MODE_PRIVATE)
        val derivPrefs = getSharedPreferences("deriv_oauth", MODE_PRIVATE)

        val platformToken = authPrefs.getString("token", "").orEmpty()
        val ownerId = authPrefs.getString("active_user_id", "").orEmpty()
        val executionMode = if (ownerId.isNotBlank()) {
            derivPrefs.getString("user_${ownerId}_oauth_mode", "DEMO") ?: "DEMO"
        } else "DEMO"
        val tokenKey = "user_${ownerId}_${if (executionMode.equals("REAL", true)) "real" else "demo"}_token"
        val derivToken = if (ownerId.isNotBlank()) derivPrefs.getString(tokenKey, "").orEmpty() else ""
        val manuallyDisconnected = if (ownerId.isNotBlank()) {
            derivPrefs.getBoolean("user_${ownerId}_manually_disconnected", false)
        } else true

        if (platformToken.isNotBlank() && ownerId.isNotBlank()) {
            setPlatformUser(ownerId)
            if (!manuallyDisconnected && derivToken.isNotBlank()) {
                client.ensureConnectedOnResume(derivToken, executionMode)
            }
        } else {
            setPlatformUser("")
        }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "VolatilitiesIndicator::DerivWebSocketWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    reconnectStoredSessionIfAllowed()
                }
            }
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        } finally {
            networkCallback = null
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        releaseWakeLock()
        activityCallback = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Deriv connection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Maintains the Deriv market and account connection."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun updateNotificationText(statusText: String) {
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification(statusText))
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = Intent(
            this,
            MainActivity::class.java
        ).apply {
            flags =
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setSmallIcon(R.drawable.volatilities_indicator_logo)
            .setContentTitle("Volatilities Indicator")
            .setContentText(statusText)
Use code with caution.
.setContentIntent(pendingIntent)
.setCategory(Notification.CATEGORY_SERVICE)
.setOngoing(true)
.setOnlyAlertOnce(true)
.build()
}
companion object {
const val EXTRA_PLATFORM_USER_ID = "za.co.volatilitiesindicator.app.EXTRA_PLATFORM_USER_ID"
const val CHANNEL_ID = "deriv_connection_service"
const val NOTIFICATION_ID = 7401
const val ACTION_BOOT_RECONNECT = "za.co.volatilitiesindicator.app.ACTION_BOOT_RECONNECT"
}
}
