package digital.vmstudio.code.core.ui.component

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Opens an external OAuth/verification URL inside Chrome Custom Tabs so users stay
 * inside the app flow, falling back to `ACTION_VIEW` if no Custom Tabs provider exists.
 */
fun openOAuthBrowser(
    context: Context,
    url: String,
    onError: ((String) -> Unit)? = null,
) {
    val uri = runCatching { Uri.parse(url) }.getOrNull()
    if (uri == null || url.isBlank()) {
        val message = "Invalid authentication URL."
        onError?.invoke(message) ?: Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val customTabs = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        if (context !is Activity) {
            customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        customTabs.launchUrl(context, uri)
    } catch (_: Exception) {
        try {
            val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(fallback)
        } catch (_: Exception) {
            val message = "No web browser found to complete sign-in."
            onError?.invoke(message) ?: Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }
}
