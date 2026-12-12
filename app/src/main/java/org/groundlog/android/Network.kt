package org.groundlog.android

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal fun InputStream.readBounded(max: Int): ByteArray {
    require(max in 0 until Int.MAX_VALUE)
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val remaining = max - result.size()
        val n = read(buffer, 0, minOf(buffer.size, remaining + 1))
        if (n == -1) return result.toByteArray()
        if (n > remaining) throw IOException("The file or response is too large.")
        result.write(buffer, 0, n)
    }
}

internal object Http {
    private const val ERROR_LIMIT = 4096

    suspend fun bytes(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        max: Int = 1_048_576,
        groundlogErrors: Boolean = false,
        readTimeout: Int = 35_000,
        open: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
    ): ByteArray =
        withContext(Dispatchers.IO) {
            val connection = open(URI(url).toURL())
            suspendCancellableCoroutine { result ->
                // Abort an in-flight connect, write or read even when the caller leaves the screen.
                result.invokeOnCancellation { connection.disconnect() }
                if (!result.isActive) return@suspendCancellableCoroutine
                try {
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.connectTimeout = 12_000
                    connection.readTimeout = readTimeout
                    connection.requestMethod = method
                    connection.setRequestProperty("Accept", "application/json, image/jpeg")
                    for ((k, v) in headers) connection.setRequestProperty(k, v)
                    if (body != null) {
                        val data = body.toString().toByteArray(Charsets.UTF_8)
                        connection.doOutput = true
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.setFixedLengthStreamingMode(data.size)
                        connection.outputStream.use { it.write(data) }
                    }
                    val code = connection.responseCode
                    if (code !in 200..299) throw responseError(connection, code, groundlogErrors)
                    // Closing a fully consumed stream lets the platform reuse this TLS connection.
                    val data =
                        connection.inputStream.use { input ->
                            if (code == 204 || code == 205) ByteArray(0) else input.readBounded(max)
                        }
                    result.resume(data)
                } catch (e: Exception) {
                    connection.disconnect()
                    result.resumeWithException(e)
                }
            }
        }

    private fun responseError(c: HttpsURLConnection, code: Int, groundlog: Boolean): IOException {
        // Redirect responses may expose their body on the normal input stream.
        val stream = c.errorStream ?: if (code in 300..399) c.inputStream else null
        val data =
            try {
                stream?.use { it.readBounded(ERROR_LIMIT) }
            } catch (_: IOException) {
                null
            }
        val isJSON = c.contentType?.substringBefore(';')?.trim().equals("application/json", true)
        val message =
            if (groundlog && code in 400..599 && isJSON && data != null) {
                serverMessage(data)
            } else null
        return IOException(
            message
                ?: when (code) {
                    400 -> "Request rejected (HTTP 400). Check the form, or the API key, base URL and model."
                    401,
                    403 -> "Access denied. Check the username and key in Settings."
                    404 -> "Entry or endpoint unavailable."
                    413 -> "The selected photo is too large."
                    429 -> "The service is busy. Try again shortly."
                    in 300..399 ->
                        "The endpoint redirected. Enter its final HTTPS address in Settings."
                    else -> "Service returned HTTP $code."
                }
        )
    }

    private fun serverMessage(data: ByteArray): String? {
        val text =
            try {
                JSONObject(data.toString(Charsets.UTF_8)).opt("error") as? String
            } catch (_: org.json.JSONException) {
                null
            }
        return text?.takeIf { value ->
            value.isNotBlank() &&
                value.length <= 240 &&
                value.none {
                    it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
                }
        }
    }
}

internal class Journal(private val settings: Settings, private val storage: Storage) {
    private val base
        get() = httpsBase(settings.server)

    private suspend fun auth(required: Boolean = false): Map<String, String> =
        withContext(Dispatchers.IO) {
            val token = storage.token(settings)
            if (token.isEmpty() || settings.username.isEmpty()) {
                require(!required) { "Connect a username and device token in Settings." }
                return@withContext emptyMap()
            }
            val value =
                Base64.encodeToString(
                    (settings.username + ":" + token).toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP,
                )
            mapOf("Authorization" to "Basic $value")
        }

    private suspend fun request(
        path: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
        max: Int = 1_048_576,
    ) = Http.bytes(base + path, method, headers, body, max, groundlogErrors = true)

    suspend fun me(): String =
        withContext(Dispatchers.IO) {
            JSONObject(request("/v1/me", headers = auth(true)).toString(Charsets.UTF_8))
                .getString("username")
        }

    suspend fun list(photos: Boolean, mine: Boolean, before: Long?): List<Find> =
        withContext(Dispatchers.IO) {
            val query =
                "?photos=${if (photos) 1 else 0}&mine=${if (mine) 1 else 0}" +
                    (before?.let { "&before=$it" } ?: "")
            val rows =
                JSONArray(request("/v1/finds$query", headers = auth(mine)).toString(Charsets.UTF_8))
            List(rows.length()) { Find.from(rows.getJSONObject(it)) }
        }

    suspend fun located(): List<Find> =
        withContext(Dispatchers.IO) {
            val rows =
                JSONArray(
                    request("/v1/map", headers = auth(), max = 8 * 1024 * 1024)
                        .toString(Charsets.UTF_8)
                )
            List(rows.length()) { Find.from(rows.getJSONObject(it)) }
        }

    suspend fun detail(id: Long): Find =
        withContext(Dispatchers.IO) {
            Find.from(
                JSONObject(request("/v1/finds/$id", headers = auth()).toString(Charsets.UTF_8))
            )
        }

    suspend fun image(id: Long) =
        request("/v1/finds/$id/photo", headers = auth(), max = 4 * 1024 * 1024)

    suspend fun suggestions(query: String): List<String> =
        withContext(Dispatchers.IO) {
            val params = "?q=${encode(query)}&source=${encode(anodyneBase(settings.source))}"
            val rows = JSONArray(request("/v1/substances$params").toString(Charsets.UTF_8))
            List(rows.length()) { rows.getString(it) }
        }

    suspend fun submit(d: Draft): Long =
        withContext(Dispatchers.IO) {
            requirePrintableFindFields(d)
            val payload =
                JSONObject()
                    .put("substance", d.substance.trim())
                    .put("dose", d.dose.trim())
                    .put("brand", d.brand.trim())
                    .put("location", d.location.trim())
                    .put("source", if (d.source.isEmpty()) "" else anodyneBase(d.source))
                    .put("requestId", d.requestId)
            if (d.latitude != null && d.longitude != null)
                payload.put("latitude", d.latitude).put("longitude", d.longitude)
            if (d.file.isNotEmpty())
                payload.put(
                    "photo",
                    Base64.encodeToString(storage.loadPhoto(d.file), Base64.NO_WRAP),
                )
            else if (d.removePhoto) payload.put("photo", "")
            val existing = d.id != 0L
            val path = "/v1/finds" + if (existing) "/${d.id}" else ""
            val out = request(path, if (existing) "PATCH" else "POST", auth(true), payload)
            JSONObject(out.toString(Charsets.UTF_8)).getLong("id")
        }

    suspend fun delete(id: Long) {
        request("/v1/finds/$id", "DELETE", auth(true))
    }

    suspend fun report(id: Long) {
        request("/v1/finds/$id/report", "POST", auth(true))
    }

    suspend fun block(user: String) {
        request("/v1/blocks", "POST", auth(true), JSONObject().put("username", user))
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
}
