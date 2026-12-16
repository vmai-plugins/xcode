package digital.vmstudio.code.core.connectors.google

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val DEVICE_GOOGLE = "Google Workspace on Android"

internal sealed interface DeviceGrant {
    data class Consent(val intent: PendingIntent) : DeviceGrant
    class Authorized(val token: String) : DeviceGrant
}

private suspend fun <T> Task<T>.resultAsync(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    addOnCanceledListener { continuation.cancel() }
}

private val scopes = listOf(
    "https://www.googleapis.com/auth/drive",
    "https://www.googleapis.com/auth/spreadsheets",
)

private fun AuthorizationResult.grant(): DeviceGrant {
    pendingIntent?.let { return DeviceGrant.Consent(it) }
    check(grantedScopes.containsAll(scopes)) { "Allow Drive and Sheets access to continue." }
    return DeviceGrant.Authorized(requireNotNull(accessToken?.takeIf { it.isNotBlank() }))
}

internal suspend fun deviceGrant(context: Context, email: String?, expired: String? = null): DeviceGrant {
    val client = Identity.getAuthorizationClient(context)
    if (expired != null) {
        client.clearToken(ClearTokenRequest.builder().setToken(expired).build()).resultAsync()
    }
    val request = AuthorizationRequest.builder().setRequestedScopes(scopes.map { Scope(it) })
    if (email != null) request.setAccount(Account(email, "com.google"))
    return client.authorize(request.build()).resultAsync().grant()
}

internal fun consentGrant(context: Context, intent: Intent): DeviceGrant =
    Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(intent).grant()

internal fun deviceGrantError(error: Exception): String = when ((error as? ApiException)?.statusCode) {
    7 -> "Google could not reach the network. Check your connection and retry."
    10 -> "Google rejected this Android build. Check its package and signing SHA-1 in Google Cloud."
    16, 12501 -> "Google sign-in cancelled."
    else -> if (error is IllegalStateException && error.message == "Allow Drive and Sheets access to continue.") {
        "Allow Drive and Sheets access to continue."
    } else "Google Play services could not authorize Drive. Retry or use browser sign-in."
}
