package app.tellyho.player

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLException

internal class ProviderRequestException(
    message: String,
    val retryable: Boolean = false,
    val httpStatus: Int? = null,
    val retryAfterMillis: Long = 0,
    internal val rejectedOrigin: String? = null,
) : IOException(message)

internal class ProviderHttp(
    userAgent: String = "",
    private val checkActive: () -> Unit = {},
    private val sleep: (Long) -> Unit = Thread::sleep,
    private val openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private val customAgent = try { validatedProviderUserAgent(userAgent) } catch (_: IllegalArgumentException) {
        throw ProviderRequestException("The provider user agent is invalid. Use one line of plain text, up to 256 characters.")
    }
    private val preferredAgents = mutableMapOf<String, String>()

    fun open(url: String): HttpURLConnection = attempt(url, false) { it }
    fun openPosterInfo(url: String): HttpURLConnection = openOnce(url, emptySet(), background = true)
    fun <T> read(url: String, consume: (HttpURLConnection) -> T): T = attempt(url, true, consume)

    private fun <T> attempt(url: String, disconnect: Boolean, consume: (HttpURLConnection) -> T): T {
        val compatibilityOrigins = mutableSetOf<String>()
        var compatibilityRetried = false
        for (attempt in 0..2) {
            active()
            var request: HttpURLConnection? = null
            try {
                request = openOnce(url, compatibilityOrigins)
                return consume(request)
            } catch (error: ProviderRequestException) {
                request?.disconnect()
                request = null
                if (error.retryAfterMillis > MaximumRetryDelay) throw error
                val origin = error.rejectedOrigin
                if (attempt < 2 && customAgent.isBlank() && !compatibilityRetried && origin != null &&
                    error.httpStatus in listOf(403, 406) && preferred(origin) != CompatibilityAgent) {
                    compatibilityOrigins.add(origin)
                    compatibilityRetried = true
                    if (error.retryAfterMillis > 0) waitBeforeRetry(error.retryAfterMillis)
                    continue
                }
                if (!error.retryable || attempt == 2) throw error
                val delay = maxOf(error.retryAfterMillis, if (attempt == 0) 400L else 1200L)
                waitBeforeRetry(delay)
            } finally {
                if (disconnect) request?.disconnect()
            }
        }
        throw ProviderRequestException("The provider could not be reached. Try refreshing again shortly.", retryable = true)
    }

    private fun openOnce(address: String, compatibilityOrigins: Set<String>, background: Boolean = false): HttpURLConnection {
        var location = address
        repeat(6) { redirects ->
            active()
            val url = try { URL(httpUrl(location)) } catch (_: Exception) {
                throw ProviderRequestException("The provider address or redirect is invalid. Check the saved address.")
            }
            val origin = "${url.protocol.lowercase()}://${url.host.lowercase()}:${if (url.port >= 0) url.port else url.defaultPort}"
            val agent = customAgent.ifBlank { if (origin in compatibilityOrigins) CompatibilityAgent else preferred(origin) }
            var request: HttpURLConnection? = null
            try {
                request = openConnection(url)
                request.connectTimeout = if (background) 4000 else 15_000
                request.readTimeout = if (background) 6000 else 120_000
                request.instanceFollowRedirects = false
                request.useCaches = false
                request.setRequestProperty("User-Agent", agent)
                request.setRequestProperty("Accept-Encoding", "gzip")
                request.setRequestProperty("Accept", "application/json, application/xml, text/plain, */*")
                val status = request.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    val target = request.getHeaderField("Location")
                    if (redirects == 5 || target.isNullOrBlank()) throw ProviderRequestException("The provider redirected too many times or returned an invalid redirect. Check its address.")
                    location = URL(url, target).toString()
                    request.disconnect()
                } else {
                    if (status != HttpURLConnection.HTTP_OK) throw responseFailure(status, request.getHeaderField("Retry-After"), origin)
                    if (customAgent.isBlank() && agent == CompatibilityAgent) synchronized(preferredAgents) { preferredAgents[origin] = agent }
                    return request
                }
            } catch (error: Exception) {
                request?.disconnect()
                throw networkFailure(error)
            }
        }
        throw ProviderRequestException("The provider returned too many redirects. Check its address.")
    }

    fun active() {
        checkActive()
        if (Thread.currentThread().isInterrupted) throw ProviderRequestException("The refresh was interrupted.")
    }

    private fun preferred(origin: String): String = synchronized(preferredAgents) { preferredAgents[origin] } ?: "TellyHo/${BuildConfig.VERSION_NAME} Android"
    private fun waitBeforeRetry(milliseconds: Long) {
        var remaining = milliseconds
        while (remaining > 0) {
            active()
            val step = minOf(remaining, 200)
            try { sleep(step) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ProviderRequestException("The refresh was interrupted.")
            }
            remaining -= step
        }
        active()
    }

    private fun responseFailure(status: Int, retryAfter: String?, origin: String): ProviderRequestException {
        val message = when (status) {
            206 -> "The provider returned only part of the file (HTTP 206). The previous library has been kept; try refreshing again later."
            401 -> "The provider rejected the login (HTTP 401). Check the saved username and password."
            403 -> "The provider refused this request (HTTP 403). Check the account or the provider’s required user agent."
            404, 410 -> "The provider address or requested catalogue is unavailable (HTTP $status). Check the server address."
            406 -> "The provider rejected this app’s request format (HTTP 406). Try the provider’s required user agent."
            408 -> "The provider timed out (HTTP 408). Try refreshing again shortly."
            429 -> "The provider is limiting requests (HTTP 429). Wait a little before refreshing again."
            in 500..599 -> "The provider has a temporary server problem (HTTP $status). Try again shortly."
            else -> "The provider returned HTTP $status. Check its address and try again later."
        }
        val delay = retryAfter?.trim()?.toLongOrNull()?.coerceIn(0, 86_400)?.times(1000)
            ?: runCatching { ZonedDateTime.parse(retryAfter, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - System.currentTimeMillis() }
                .getOrDefault(0).coerceIn(0, 86_400_000)
        val retryMessage = if (delay > MaximumRetryDelay) {
            val minutes = (delay + 59_999) / 60_000
            "$message The server asked to wait $minutes ${if (minutes == 1L) "minute" else "minutes"} before retrying."
        } else message
        return ProviderRequestException(retryMessage, status in listOf(408, 429) || status in 500..599, status, delay, origin)
    }

    companion object {
        const val CompatibilityAgent = "Mozilla/5.0"
        private const val MaximumRetryDelay = 10_000L
        fun networkFailure(error: Exception): Exception = when (error) {
            is ProviderRequestException -> error
            is SocketTimeoutException -> ProviderRequestException("The provider stopped responding. Try again, or try another network if this continues.", retryable = true)
            is UnknownHostException -> ProviderRequestException("The provider’s server name could not be found. Check the address or your DNS/network settings.", retryable = true)
            is SSLException -> ProviderRequestException("A secure connection to the provider could not be verified. Check the device date and the provider’s HTTPS address.")
            is MalformedURLException -> ProviderRequestException("The provider address or redirect is invalid. Check the saved address.")
            is ConnectException -> ProviderRequestException("The provider server could not be reached. Check its address or try another network.", retryable = true)
            is InterruptedIOException -> ProviderRequestException("The refresh was interrupted.")
            is IOException -> ProviderRequestException("The connection to the provider was interrupted. Try refreshing again.", retryable = true)
            else -> error
        }
    }
}

internal class ProviderWireInput(input: InputStream, private val declaredLength: Long, private val maximumBytes: Long,
                                 private val checkActive: () -> Unit) : FilterInputStream(input) {
    var bytesRead = 0L
        private set
    private fun readNetwork(read: () -> Int): Int {
        checkActive()
        val count = try { read() } catch (error: IOException) { throw ProviderHttp.networkFailure(error) }
        if (count < 0) verifyComplete()
        else if (count > 0) {
            bytesRead += count
            if (bytesRead > maximumBytes) throw ProviderRequestException("The provider file exceeds the allowed size. The previous library has been kept.")
        }
        return count
    }
    override fun read(): Int {
        var value = -1
        readNetwork { value = `in`.read(); if (value < 0) -1 else 1 }
        return value
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = readNetwork { `in`.read(buffer, offset, length) }
    fun verifyComplete() {
        if (declaredLength >= 0 && bytesRead != declaredLength) throw ProviderRequestException("The provider connection ended before the file finished downloading. Try again.", retryable = true)
    }
}
