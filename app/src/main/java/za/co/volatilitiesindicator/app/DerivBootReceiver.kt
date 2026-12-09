package za.co.volatilitiesindicator.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class DerivBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val bootAction = intent?.action
        if (bootAction != Intent.ACTION_BOOT_COMPLETED && bootAction != "android.intent.action.QUICKBOOT_POWERON") {
            return
        }

        val authPrefs = SecureTokenStore.platformPrefs(context)
        val derivPrefs = SecureTokenStore.oauthPrefs(context)

        val executionMode = if (derivPrefs.getString("oauth_mode", "DEMO").equals("REAL", true)) {
            "REAL"
        } else {
            "DEMO"
        }

        val platformToken = authPrefs.getString("token", "").orEmpty()
        val derivToken = derivPrefs.getString(
            if (executionMode == "REAL") "real_token" else "demo_token",
            ""
        ).orEmpty()

        if (platformToken.isBlank() || derivToken.isBlank()) {
            return
        }

        val serviceIntent = Intent(
            context,
            DerivConnectionService::class.java
        ).apply {
            action = DerivConnectionService.ACTION_BOOT_RECONNECT
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (ignored: Exception) {
            // Android may restrict background service starts on some OEMs.
        }
    }
}
