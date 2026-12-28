package za.co.volatilitiesindicator.app

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity(), DerivConnectionService.Listener {

    private lateinit var tokenInput: EditText
    private lateinit var balanceText: TextView
    private lateinit var tradesText: TextView
    private lateinit var logText: TextView
    private lateinit var logScroll: ScrollView

    private var service: DerivConnectionService? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? DerivConnectionService.LocalBinder ?: return
            service = localBinder.service()
            service?.listener = this@MainActivity
            bound = true
            appendLog("Screen connected to execution service")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.listener = null
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadToken()
        bindExecutionService()
    }

    override fun onDestroy() {
        service?.listener = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onLog(line: String) {
        runOnUiThread { appendLog(line) }
    }

    override fun onState(balance: Double, currency: String, openTrades: String, status: String) {
        runOnUiThread {
            balanceText.text = "$status\nBalance: $currency ${String.format("%.2f", balance)}"
            tradesText.text = openTrades
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            setBackgroundColor(Color.rgb(17, 17, 17))
        }

        val title = TextView(this).apply {
            text = "Rise / Fall Execution"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(title)

        val subtitle = TextView(this).apply {
            text = "1H OB, 15min OB, 15min CHoCH, 3 stakes of 1%"
            textSize = 14f
            setTextColor(Color.rgb(200, 200, 200))
            setPadding(0, 8, 0, 24)
        }
        root.addView(subtitle)

        tokenInput = EditText(this).apply {
            hint = "Deriv API token"
            setHintTextColor(Color.GRAY)
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        root.addView(
            tokenInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 16, 0, 16)
        }

        val connectButton = Button(this).apply {
            text = "Connect"
            setOnClickListener { connect() }
        }
        val disconnectButton = Button(this).apply {
            text = "Disconnect"
            setOnClickListener { disconnect() }
        }

        buttons.addView(
            connectButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        buttons.addView(
            disconnectButton,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(buttons)

        balanceText = TextView(this).apply {
            text = "Disconnected\nBalance: USD 0.00"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 8, 0, 16)
        }
        root.addView(balanceText)

        val tradesTitle = TextView(this).apply {
            text = "Open trades"
            textSize = 16f
            setTextColor(Color.rgb(255, 105, 180))
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(tradesTitle)

        tradesText = TextView(this).apply {
            text = "No open trades"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 8, 0, 16)
        }
        root.addView(tradesText)

        val logTitle = TextView(this).apply {
            text = "Execution log"
            textSize = 16f
            setTextColor(Color.rgb(255, 105, 180))
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(logTitle)

        logText = TextView(this).apply {
            text = ""
            textSize = 13f
            setTextColor(Color.rgb(220, 220, 220))
            setPadding(0, 8, 0, 8)
        }
        logScroll = ScrollView(this).apply {
            addView(logText)
        }
        root.addView(
            logScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        setContentView(root)
    }

    private fun connect() {
        val token = tokenInput.text.toString().trim()
        if (token.isEmpty()) {
            Toast.makeText(this, "Paste Deriv API token", Toast.LENGTH_SHORT).show()
            return
        }

        getSharedPreferences("rise_fall", Context.MODE_PRIVATE)
            .edit()
            .putString("token", token)
            .apply()

        val intent = Intent(this, DerivConnectionService::class.java).apply {
            action = DerivConnectionService.ACTION_CONNECT
            putExtra(DerivConnectionService.EXTRA_TOKEN, token)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindExecutionService()
    }

    private fun disconnect() {
        service?.stopTrading()
        appendLog("Disconnected")
        balanceText.text = "Disconnected\nBalance: USD 0.00"
        tradesText.text = "No open trades"
    }

    private fun bindExecutionService() {
        if (bound) return
        val intent = Intent(this, DerivConnectionService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun loadToken() {
        val token = getSharedPreferences("rise_fall", Context.MODE_PRIVATE)
            .getString("token", "")
            .orEmpty()
        tokenInput.setText(token)
    }

    private fun appendLog(line: String) {
        val updated = (logText.text.toString() + line + "\n").takeLast(20_000)
        logText.text = updated
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
