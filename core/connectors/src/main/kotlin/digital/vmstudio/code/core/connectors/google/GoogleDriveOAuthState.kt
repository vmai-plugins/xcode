package digital.vmstudio.code.core.connectors.google

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

sealed interface GoogleDriveAuthorization {
    data object Idle : GoogleDriveAuthorization
    data class InBrowser(val url: String) : GoogleDriveAuthorization
    data object Completing : GoogleDriveAuthorization
    data class Failed(val message: String) : GoogleDriveAuthorization
}

@Singleton
class GoogleDriveOAuthState @Inject constructor() {
    private val current = MutableStateFlow<GoogleDriveAuthorization>(GoogleDriveAuthorization.Idle)
    val state = current.asStateFlow()

    fun update(value: GoogleDriveAuthorization) {
        current.value = value
    }
}
