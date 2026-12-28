package za.co.volatilitiesindicator.app

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class DerivApiClient(
    private val listener: Listener
) {

    interface Listener {
        fun onOpen()
        fun onMessage(root: JSONObject)
        fun onFailure(message: String)
        fun onClosed()
    }

    companion object {
        // Change only this line if you use your own Deriv app id.
        private const val APP_ID = 1089
    }

    private val lock = Any()
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var token: String = ""
    private var reqId = 0
    private var connectionGeneration = 0

    fun connect(token: String) {
        this.token = token.trim()
        if (this.token.isEmpty()) {
            listener.onFailure("Token is empty")
            return
        }

        val generation = ++connectionGeneration
        val request = Request.Builder()
            .url("wss://ws.derivws.com/websockets/v3?app_id=$APP_ID")
            .build()

        webSocket?.close(1000, "reconnect")
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != connectionGeneration) return
                send(JSONObject().put("authorize", this@DerivApiClient.token))
                listener.onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (generation != connectionGeneration) return
                val root = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    Log.d("DerivApi", "Bad Deriv message: ${e.message}")
                    return
                }
                listener.onMessage(root)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (generation != connectionGeneration) return
                listener.onFailure(t.message ?: "Connection failed")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (generation != connectionGeneration) return
                listener.onClosed()
            }
        })
    }

    fun disconnect() {
        connectionGeneration++
        webSocket?.close(1000, "disconnect")
        webSocket = null
    }

    fun ping() {
        send(JSONObject().put("ping", 1))
    }

    fun subscribeBalance() {
        send(
            JSONObject()
                .put("balance", 1)
                .put("subscribe", 1)
        )
    }

    fun requestPortfolio() {
        send(JSONObject().put("portfolio", 1))
    }

    fun subscribeTicks(symbol: String) {
        send(
            JSONObject()
                .put("ticks", symbol)
                .put("subscribe", 1)
        )
    }

    fun subscribeCandles(symbol: String, granularity: Int) {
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

    fun buyRiseFall(
        symbol: String,
        contractType: String,
        stake: Double,
        currency: String,
        durationHours: Int
    ): Int {
        val parameters = JSONObject()
            .put("amount", stake)
            .put("basis", "stake")
            .put("contract_type", contractType)
            .put("currency", currency)
            .put("duration", durationHours)
            .put("duration_unit", "h")
            .put("symbol", symbol)

        val request = JSONObject()
            .put("buy", 1)
            .put("price", stake)
            .put("parameters", parameters)

        return send(request)
    }

    fun sell(contractId: Long) {
        send(
            JSONObject()
                .put("sell", contractId)
                .put("price", 0)
        )
    }

    fun subscribeOpenContract(contractId: Long) {
        send(
            JSONObject()
                .put("proposal_open_contract", 1)
                .put("contract_id", contractId)
                .put("subscribe", 1)
        )
    }

    private fun send(obj: JSONObject): Int {
        val id = synchronized(lock) { ++reqId }
        obj.put("req_id", id)
        val sent = webSocket?.send(obj.toString()) ?: false
        if (!sent) {
            Log.d("DerivApi", "Message not sent, socket is not open")
        }
        return id
    }
}
