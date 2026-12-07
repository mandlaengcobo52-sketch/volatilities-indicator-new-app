package za.co.volatilitiesindicator.app

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

object SecureTokenStore {

    fun oauthPrefs(context: Context): SharedPreferences {
        return createEncryptedPrefs(context, "deriv_oauth_secure", "deriv_oauth")
    }

    fun platformPrefs(context: Context): SharedPreferences {
        return createEncryptedPrefs(context, "vi_platform_auth_secure", "vi_platform_auth")
    }

    private fun createEncryptedPrefs(
        context: Context,
        secureName: String,
        legacyName: String
    ): SharedPreferences {
        val appContext = context.applicationContext
        val securePrefs = try {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                appContext,
                secureName,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (ignored: Exception) {
            return appContext.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
        }

        val legacyPrefs = appContext.getSharedPreferences(legacyName, Context.MODE_PRIVATE)
        if (legacyPrefs.all.isNotEmpty()) {
            val editor = securePrefs.edit()
            legacyPrefs.all.forEach { (key, value) ->
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                }
            }
            editor.commit()
            legacyPrefs.edit().clear().commit()
        }
        return securePrefs
    }
}

