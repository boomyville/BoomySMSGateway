package au.com.boomy.smsgateway

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The answer to a POST: [status] 0 means the request never reached the server ([error] says why). */
data class PostResult(val status: Int, val json: JSONObject?, val error: String?)

sealed class FetchResult {
    data class Ok(val appointments: List<ApiAppointment>, val total: Int) : FetchResult()
    data class Failed(val message: String) : FetchResult()
}

/**
 * Calls the website's gateway_api.php. Each request carries a fresh token signed by the Keystore key.
 * Blocking: call from a background thread.
 */
object GatewayClient {
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000
    private const val MAX_BODY_BYTES = 2_000_000
    private const val PAGE_LIMIT = 500

    private fun prefs(context: Context) = context.getSharedPreferences("gateway", Context.MODE_PRIVATE)

    /** Turns what the user typed into the API address, or null if it is not an https address. */
    fun endpointFor(input: String): String? {
        var url = input.trim()
        if (url.isEmpty()) return null
        if (!url.contains("://")) url = "https://$url"
        if (!url.startsWith("https://", ignoreCase = true)) return null
        url = url.trimEnd('/')
        return if (url.substringBefore('?').endsWith(".php", ignoreCase = true)) url else "$url/gateway_api.php"
    }

    /**
     * Appointments from [fromDate] to [toDate] (inclusive, yyyy-MM-dd, the practice's days).
     * [mobile], when not blank, asks the server for that one customer only.
     */
    fun fetch(context: Context, serverUrl: String, fromDate: String, toDate: String, mobile: String?): FetchResult {
        val app = context.applicationContext
        val endpoint = endpointFor(serverUrl)
            ?: return FetchResult.Failed("Server address must be an https:// address (Android blocks plain http)")
        val query = StringBuilder("action=appointments&from=$fromDate&to=$toDate&limit=$PAGE_LIMIT")
        if (!mobile.isNullOrBlank()) query.append("&mobile=").append(URLEncoder.encode(mobile.trim(), "UTF-8"))
        val url = endpoint + (if (endpoint.contains('?')) "&" else "?") + query

        var triedClockFix = false
        while (true) {
            val offset = prefs(app).getLong("api_clock_offset", 0L)
            val token = try {
                GatewayKeys.newToken(System.currentTimeMillis() / 1000 + offset)
            } catch (e: Exception) {
                return FetchResult.Failed("Could not sign the request with this phone's key: ${e.javaClass.simpleName}: ${e.message}")
            }
            val (status, body) = try {
                get(url, token)
            } catch (e: java.net.UnknownHostException) {
                return FetchResult.Failed("Cannot find the server (no internet, or wrong address)")
            } catch (e: java.net.SocketTimeoutException) {
                return FetchResult.Failed("Server did not answer in time")
            } catch (e: javax.net.ssl.SSLException) {
                return FetchResult.Failed("Secure connection failed: ${e.message}")
            } catch (e: Exception) {
                return FetchResult.Failed("${e.javaClass.simpleName}: ${e.message}")
            }
            val json = try { JSONObject(body) } catch (_: Exception) { null }

            when (status) {
                200 -> return parse(json)
                401 -> {
                    // The server includes its own clock. If ours is off, correct for it once and try again.
                    val serverTime = json?.optLong("server_time", 0L) ?: 0L
                    if (!triedClockFix && serverTime > 0L) {
                        val newOffset = serverTime - System.currentTimeMillis() / 1000
                        if (kotlin.math.abs(newOffset - offset) > 5) {
                            triedClockFix = true
                            prefs(app).edit().putLong("api_clock_offset", newOffset).apply()
                            GatewayLog.append(app, "Phone clock differs from the server by ${newOffset}s; correcting and retrying")
                            continue
                        }
                    }
                    return FetchResult.Failed("Server refused this phone (401). Is the public key registered and enabled under Settings > SMS gateway?")
                }
                403 -> return FetchResult.Failed("Server refused the request (403): ${json?.optString("error") ?: "forbidden"}")
                422 -> return FetchResult.Failed("Server rejected the request: ${json?.optString("message") ?: "invalid parameters"}")
                429 -> return FetchResult.Failed("Server is rate limiting this phone (429). Wait ten minutes.")
                else -> return FetchResult.Failed("Unexpected response: HTTP $status")
            }
        }
    }

    /**
     * Sends [body] as JSON to the gateway API's [action] (heartbeat, reminder_status). Signed like [fetch],
     * with the same one-time clock correction. Blocking: call from a background thread.
     */
    fun post(context: Context, serverUrl: String, action: String, body: JSONObject): PostResult {
        val app = context.applicationContext
        val endpoint = endpointFor(serverUrl) ?: return PostResult(0, null, "Server address must be an https:// address")
        val url = endpoint + (if (endpoint.contains('?')) "&" else "?") + "action=" + action
        var triedClockFix = false
        while (true) {
            val offset = prefs(app).getLong("api_clock_offset", 0L)
            val token = try {
                GatewayKeys.newToken(System.currentTimeMillis() / 1000 + offset)
            } catch (e: Exception) {
                return PostResult(0, null, "Could not sign the request: ${e.javaClass.simpleName}")
            }
            val (status, text) = try {
                http("POST", url, token, body.toString())
            } catch (e: java.net.UnknownHostException) {
                return PostResult(0, null, "Cannot find the server")
            } catch (e: java.net.SocketTimeoutException) {
                return PostResult(0, null, "Server did not answer in time")
            } catch (e: Exception) {
                return PostResult(0, null, "${e.javaClass.simpleName}: ${e.message}")
            }
            val json = try { JSONObject(text) } catch (_: Exception) { null }
            if (status == 401 && !triedClockFix) {
                val serverTime = json?.optLong("server_time", 0L) ?: 0L
                val newOffset = serverTime - System.currentTimeMillis() / 1000
                if (serverTime > 0L && kotlin.math.abs(newOffset - offset) > 5) {
                    triedClockFix = true
                    prefs(app).edit().putLong("api_clock_offset", newOffset).apply()
                    continue
                }
            }
            return PostResult(status, json, null)
        }
    }

    private fun get(url: String, token: String): Pair<Int, String> = http("GET", url, token, null)

    private fun http(method: String, url: String, token: String, body: String?): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false // a redirect would drop the https guarantee or leak the token
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val status = conn.responseCode
            val stream = if (status >= 400) conn.errorStream else conn.inputStream
            val out = ByteArrayOutputStream()
            if (stream != null) {
                val buffer = ByteArray(8192)
                stream.use {
                    while (true) {
                        val n = it.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > MAX_BODY_BYTES) throw java.io.IOException("Response too large")
                    }
                }
            }
            return status to out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(json: JSONObject?): FetchResult {
        if (json == null || !json.optBoolean("ok")) return FetchResult.Failed("Server answered 200 but not in the expected format")
        return try {
            val array = json.getJSONArray("appointments")
            val list = ArrayList<ApiAppointment>(array.length())
            for (i in 0 until array.length()) {
                val a = array.getJSONObject(i)
                val c = a.optJSONObject("customer")
                list.add(
                    ApiAppointment(
                        id = a.getLong("id"),
                        start = a.getString("start_time"),
                        status = a.optString("status"),
                        type = a.optString("type"),
                        provider = a.optString("provider"),
                        customerName = c?.optString("name").orEmpty(),
                        mobile = c?.optString("mobile").orEmpty()
                    )
                )
            }
            FetchResult.Ok(list, json.optInt("total", list.size))
        } catch (e: Exception) {
            FetchResult.Failed("Could not read the server's answer: ${e.message}")
        }
    }
}
