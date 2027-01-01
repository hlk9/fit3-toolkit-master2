package dev.fit3.koreader

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object KoReaderClient {
    data class Response(val ok: Boolean, val code: Int, val message: String, val url: String)

    fun sendGet(urlString: String, timeoutMs: Int = 2500): Response {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Connection", "close")
            }
            val code = conn.responseCode
            val msg = conn.responseMessage ?: ""
            // Drain stream briefly so the server closes cleanly.
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            stream?.use { it.readBytes() }
            Response(ok = code in 200..299, code = code, message = if (msg.isNotBlank()) "HTTP $code $msg" else "HTTP $code", url = urlString)
        } catch (e: IOException) {
            Response(ok = false, code = -1, message = e.message ?: e.javaClass.simpleName, url = urlString)
        } catch (e: IllegalArgumentException) {
            Response(ok = false, code = -1, message = "URL không hợp lệ", url = urlString)
        } finally {
            conn?.disconnect()
        }
    }
}
