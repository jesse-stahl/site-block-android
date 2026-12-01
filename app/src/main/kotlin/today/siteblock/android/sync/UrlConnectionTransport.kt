package today.siteblock.android.sync

import java.net.HttpURLConnection
import java.net.URL
import today.siteblock.core.sync.HttpRequest
import today.siteblock.core.sync.HttpResponse
import today.siteblock.core.sync.HttpTransport

/** Blocking HTTPS with HttpURLConnection. Throws IOException when offline. Call on Dispatchers.IO. */
class UrlConnectionTransport(private val timeoutMs: Int = 15_000) : HttpTransport {
    override fun send(request: HttpRequest): HttpResponse {
        val connection = URL(request.url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = request.method
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body.isNotEmpty()) {
                connection.doOutput = true
                connection.outputStream.use { it.write(request.body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val headers = connection.headerFields.orEmpty().entries
                .mapNotNull { (name, values) -> name?.let { it.lowercase() to values.firstOrNull().orEmpty() } }
                .toMap()
            return HttpResponse(status, body, headers)
        } finally {
            connection.disconnect()
        }
    }
}
