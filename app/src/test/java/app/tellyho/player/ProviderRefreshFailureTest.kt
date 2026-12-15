package app.tellyho.player

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLHandshakeException

class ProviderRefreshFailureTest {
    @Test fun rawNetworkAndCertificateMessagesNeverExposePrivateProviderAddresses() {
        val privateAddress = "https://private.example/player_api.php?username=secret-user&password=secret-password"
        for (failure in listOf(IOException(privateAddress), SSLHandshakeException(privateAddress))) {
            val message = refreshIssueMessage(listOf("Provider login" to failure), emptyList())

            assertFalse(message.contains("private.example"))
            assertFalse(message.contains("secret-user"))
            assertFalse(message.contains("secret-password"))
            assertTrue(message.contains("Provider login:"))
            assertTrue(message.contains("have been kept"))
        }
    }

    @Test fun transientFailuresRetryButAccountAndLongServerCooldownsDoNotImmediatelyRestartTheWorker() {
        assertTrue(providerRefreshCanRetry(ProviderRequestException("Temporary server problem", retryable = true, httpStatus = 503)))
        assertFalse(providerRefreshCanRetry(ProviderRequestException("Login refused", httpStatus = 401)))
        assertFalse(providerRefreshCanRetry(ProviderRequestException("Wait before retrying", retryable = true, httpStatus = 429, retryAfterMillis = 120_000)))
        assertFalse(providerRefreshCanRetry(InsufficientImportSpace()))
        assertFalse(providerRefreshCanRetry(SSLHandshakeException("Private certificate detail")))
    }

    @Test fun partialSuccessNamesTheUpdatedAndFailedSections() {
        val message = refreshIssueMessage(listOf("Movies" to ProviderRequestException("Server problem (HTTP 503).", retryable = true)), listOf("Live TV", "Series", "guide"))

        assertTrue(message.startsWith("Updated Live TV, Series, guide."))
        assertTrue(message.contains("Movies: Server problem (HTTP 503)."))
        assertTrue(message.contains("Previous content for failed sections"))
    }
}
