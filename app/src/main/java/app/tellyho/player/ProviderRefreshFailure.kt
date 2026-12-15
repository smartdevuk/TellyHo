package app.tellyho.player

import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import org.json.JSONException
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLException

internal fun providerRefreshCanRetry(error: Exception): Boolean = when (error) {
    is ProviderRequestException -> error.retryable && error.retryAfterMillis <= 10_000
    is InsufficientImportSpace, is SSLException, is GeneralSecurityException -> false
    is IOException -> true
    else -> false
}

internal fun refreshIssueMessage(issues: List<Pair<String, Exception>>, updated: List<String>): String {
    val progress = if (updated.isEmpty()) "" else "Updated ${updated.distinct().joinToString(", ")}.\n"
    val failures = issues.take(4).joinToString("\n") { (stage, error) -> "$stage: ${providerRefreshReason(stage, error)}" }
    val retained = if (updated.isEmpty()) "Your saved library, guide and favourites have been kept."
        else "Previous content for failed sections and your favourites have been kept."
    return "$progress$failures\n$retained"
}

private fun providerRefreshReason(stage: String, error: Exception): String = when (error) {
    is ProviderRequestException -> error.message ?: "The provider request failed. Try again later."
    is InsufficientImportSpace, is SQLiteFullException -> "There is not enough free device storage. Free some space and try again."
    is UnknownHostException -> "The provider address could not be found. Check its address and your network’s DNS settings."
    is SocketTimeoutException -> "The provider took too long to respond. Try refreshing again shortly."
    is ConnectException -> "The provider server could not be reached. Try another network or check with your provider."
    is SSLException -> "The provider’s secure connection could not be verified. Check the device date and provider address."
    is GeneralSecurityException -> "The saved provider details could not be opened. Edit this provider and save its details again."
    is SQLiteException -> "The device could not save the update. Check free storage and try again."
    is JSONException -> "The provider returned an invalid response instead of the expected catalogue. Check the provider address or try again later."
    is XmlPullParserException -> "The guide was incomplete or was not a valid TV guide. Previous listings are still available."
    is IllegalArgumentException -> when (stage) {
        "Provider details", "Provider login" -> "Check the provider address, username and password in its settings."
        "Programme guide" -> "The provider returned an empty or invalid guide. Previous listings are still available."
        else -> "The provider returned an empty or incomplete playlist. Try refreshing again later."
    }
    is IOException -> "The connection was interrupted while reading the provider response. Try refreshing again."
    else -> "The update could not be completed. Check the provider settings and try again."
}
