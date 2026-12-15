package digital.vmstudio.code.core.common.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import digital.vmstudio.code.core.common.log.LogCategory
import digital.vmstudio.code.core.common.log.VmLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.preferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vmstudio_preferences",
)

/**
 * Reads and writes app-wide settings.
 *
 * Active secrets are referenced by credential id and live in the Keystore-backed
 * credential store. The legacy Hub key is exposed only for one-time migration.
 */
@Singleton
class UserPreferencesRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) : UserPreferencesSource {

    private val store = context.preferencesDataStore

    override val preferences: Flow<UserPreferences> = store.data
        .catch { throwable ->
            // A corrupt preferences file must not crash the app on launch; fall
            // back to defaults and surface it in diagnostics instead.
            if (throwable is IOException) {
                VmLog.w(LogCategory.DATABASE, TAG, "Preferences unreadable; using defaults", throwable)
                emit(emptyPreferences())
            } else {
                throw throwable
            }
        }
        .map { it.toUserPreferences() }
        .distinctUntilChanged()

    /** Keeps saved gateway settings and repairs URLs cleared by older versions. */
    suspend fun migrateLegacyAiDefaults() = store.edit { prefs ->
        if (prefs[Keys.AI_BASE_URL]?.isBlank() == true) {
            prefs[Keys.AI_BASE_URL] = UserPreferences.DEFAULT_AI_BASE_URL
        }
    }

    suspend fun setThemePreference(value: ThemePreference) = edit {
        it[Keys.THEME] = value.name
    }

    suspend fun setEditorFontSize(sp: Float) = edit {
        it[Keys.EDITOR_FONT_SIZE] = sp.coerceIn(8f, 32f)
    }

    suspend fun setTerminalFontSize(sp: Float) = edit {
        it[Keys.TERMINAL_FONT_SIZE] = sp.coerceIn(8f, 32f)
    }

    suspend fun setAgentAutonomyLevel(level: AgentAutonomyLevel) = edit {
        it[Keys.AGENT_AUTONOMY] = level.name
    }

    /**
     * Sets the context budget the CLI auto-compacts at.
     *
     * Clamped to the range the CLI accepts; a value it would reject fails the whole
     * run, so it is corrected here rather than at the command line.
     */
    suspend fun setConfirmDestructiveCommands(enabled: Boolean) = edit {
        it[Keys.CONFIRM_DESTRUCTIVE] = enabled
    }

    suspend fun setAgentMaxIterations(iterations: Int) = edit {
        it[Keys.AGENT_MAX_ITERATIONS] = iterations.coerceIn(5, 100)
    }

    suspend fun setCompletedOnboarding(completed: Boolean = true) = edit {
        it[Keys.HAS_COMPLETED_ONBOARDING] = completed
    }

    suspend fun setHasSignedIn(signedIn: Boolean = true) = edit {
        it[Keys.HAS_SIGNED_IN] = signedIn
    }

    suspend fun setHubApiKeyCredentialId(credentialId: String?) = edit {
        if (credentialId.isNullOrBlank()) {
            it.remove(Keys.HUB_API_KEY_CREDENTIAL)
        } else {
            it[Keys.HUB_API_KEY_CREDENTIAL] = credentialId
        }
    }

    suspend fun clearLegacyHubApiKey() = edit {
        it.remove(Keys.HUB_API_KEY)
    }

    suspend fun setHubUserTokenCredential(credentialId: String?) = edit {
        if (credentialId.isNullOrBlank()) {
            it.remove(Keys.HUB_USER_TOKEN_CREDENTIAL)
        } else {
            it[Keys.HUB_USER_TOKEN_CREDENTIAL] = credentialId
        }
    }

    suspend fun setHubBaseUrl(url: String) = edit {
        val trimmed = url.trim().removeSuffix("/")
        if (trimmed.isNotBlank()) {
            it[Keys.HUB_BASE_URL] = trimmed
        } else {
            it.remove(Keys.HUB_BASE_URL)
        }
    }

    suspend fun setBiometricLockEnabled(enabled: Boolean) = edit {
        it[Keys.BIOMETRIC_LOCK_ENABLED] = enabled
    }

    suspend fun setAiApiKeyCredentialId(credentialId: String?) = edit {
        if (credentialId == null) {
            it.remove(Keys.AI_API_KEY_CREDENTIAL)
        } else {
            it[Keys.AI_API_KEY_CREDENTIAL] = credentialId
        }
    }

    suspend fun setAiGateway(baseUrl: String, credentialId: String) = edit {
        it[Keys.AI_BASE_URL] = baseUrl
        it[Keys.AI_API_KEY_CREDENTIAL] = credentialId
    }

    suspend fun setAiBaseUrl(baseUrl: String) = edit {
        val trimmed = baseUrl.trim().removeSuffix("/")
        if (trimmed.isBlank()) {
            it.remove(Keys.AI_BASE_URL)
        } else {
            it[Keys.AI_BASE_URL] = trimmed
        }
    }

    suspend fun setGithubConnection(credentialId: String?, username: String?) = edit {
        if (credentialId == null) {
            it.remove(Keys.GITHUB_TOKEN_CREDENTIAL)
            it.remove(Keys.GITHUB_USERNAME)
        } else {
            it[Keys.GITHUB_TOKEN_CREDENTIAL] = credentialId
            if (username != null) it[Keys.GITHUB_USERNAME] = username else it.remove(Keys.GITHUB_USERNAME)
        }
    }

    suspend fun setLastChatModel(model: String) = edit { it[Keys.LAST_CHAT_MODEL] = model }

    suspend fun setProjectModel(projectKey: String, model: String) = edit {
        if (projectKey.isBlank()) return@edit
        val models = parseFolders(it[Keys.PROJECT_MODELS]) + (projectKey to model)
        it[Keys.PROJECT_MODELS] = formatFolders(models)
    }

    suspend fun setLastChatGeneral(general: Boolean) = edit { it[Keys.LAST_CHAT_GENERAL] = general }

    suspend fun rememberChatWorkspace(serverId: String, path: String) = edit {
        it[Keys.LAST_CHAT_GENERAL] = false
        it[Keys.LAST_CHAT_SERVER] = serverId
        if (path.isNotBlank()) {
            it[Keys.LAST_FOLDERS] = formatFolders(parseFolders(it[Keys.LAST_FOLDERS]) + (serverId to path))
        }
    }

    suspend fun togglePinnedWorkspaceRoute(route: String) = edit {
        val pinned = it[Keys.PINNED_WORKSPACE_ROUTES].orEmpty()
        it[Keys.PINNED_WORKSPACE_ROUTES] = if (route in pinned) pinned - route else pinned + route
    }

    suspend fun setProjectVerificationCommands(projectId: String, commands: List<String>) = edit { prefs ->
        val prefix = "$projectId\t"
        val entries = prefs[Keys.PROJECT_VERIFICATION_COMMANDS].orEmpty()
            .filterNot { it.startsWith(prefix) }.toMutableSet()
        commands.asSequence().map(String::trim).filter(String::isNotBlank).distinct().take(50)
            .forEach { command -> entries.add(prefix + command) }
        if (entries.isEmpty()) prefs.remove(Keys.PROJECT_VERIFICATION_COMMANDS)
        else prefs[Keys.PROJECT_VERIFICATION_COMMANDS] = entries
    }

    suspend fun setLastFolder(serverId: String, path: String) = edit {
        val folders = parseFolders(it[Keys.LAST_FOLDERS]) + (serverId to path)
        it[Keys.LAST_FOLDERS] = formatFolders(folders)
    }

    suspend fun setAiModel(modelId: String?, preset: String) = edit {
        if (modelId == null) it.remove(Keys.AI_MODEL) else it[Keys.AI_MODEL] = modelId
        it[Keys.AI_MODEL_PRESET] = preset
    }

    /**
     * Persists the model ids the gateway reported, newline-packed. Sanitised so a
     * misbehaving gateway can neither inject separators into an id nor grow the
     * preferences file without bound.
     */
    suspend fun setAiModels(models: List<String>, freeIds: Collection<String>? = null) = edit {
        val sanitised = sanitizeModelIds(models)
        if (sanitised.isEmpty()) {
            it.remove(Keys.AI_MODELS)
        } else {
            it[Keys.AI_MODELS] = sanitised.joinToString(MODEL_ID_SEPARATOR)
            it[Keys.AI_MODELS_SYNCED_AT] = System.currentTimeMillis()
        }
        // Only a sync that read the gateway's pricing replaces the free set; a bare
        // id list (from the connection test) leaves it as it was.
        if (freeIds != null) {
            val listed = sanitised.toSet()
            it[Keys.AI_FREE_MODELS] = freeIds.filter { id -> id in listed }.joinToString(MODEL_ID_SEPARATOR)
        }
    }

    /** Forgets the synced model list, e.g. when the gateway it came from changes. */
    suspend fun clearAiModels() = edit {
        it.remove(Keys.AI_MODELS)
        it.remove(Keys.AI_FREE_MODELS)
        it.remove(Keys.AI_MODELS_SYNCED_AT)
    }

    suspend fun setAiContextSize(size: String) = edit {
        it[Keys.AI_CONTEXT_SIZE] = size
    }

    suspend fun setAiToolsEnabled(enabled: Boolean) = edit {
        it[Keys.AI_TOOLS_ENABLED] = enabled
    }

    suspend fun setAiWebAccessEnabled(enabled: Boolean) = edit {
        it[Keys.AI_WEB_ACCESS_ENABLED] = enabled
    }

    suspend fun setReleaseChannel(channel: ReleaseChannel) = edit {
        it[Keys.RELEASE_CHANNEL] = channel.name
    }

    suspend fun setChatBubbleColor(hex: String?) = edit {
        if (hex.isNullOrBlank()) it.remove(Keys.CHAT_BUBBLE_COLOR) else it[Keys.CHAT_BUBBLE_COLOR] = hex.trim()
    }

    suspend fun setDefaultProjectColor(hex: String?) = edit {
        if (hex.isNullOrBlank()) it.remove(Keys.DEFAULT_PROJECT_COLOR) else it[Keys.DEFAULT_PROJECT_COLOR] = hex.trim()
    }

    suspend fun setChatColor(chatId: String, hex: String?) = edit {
        val current = parseFolders(it[Keys.CHAT_COLORS])
        val updated = if (hex.isNullOrBlank()) current - chatId else current + (chatId to hex.trim())
        if (updated.isEmpty()) it.remove(Keys.CHAT_COLORS) else it[Keys.CHAT_COLORS] = formatFolders(updated)
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        store.edit(block)
    }

    private fun Preferences.toUserPreferences(): UserPreferences {
        val defaults = UserPreferences()
        return UserPreferences(
            themePreference = this[Keys.THEME].toEnum(defaults.themePreference),
            editorFontSizeSp = this[Keys.EDITOR_FONT_SIZE] ?: defaults.editorFontSizeSp,
            terminalFontSizeSp = this[Keys.TERMINAL_FONT_SIZE] ?: defaults.terminalFontSizeSp,
            terminalScrollbackLines = this[Keys.TERMINAL_SCROLLBACK] ?: defaults.terminalScrollbackLines,
            agentAutonomyLevel = this[Keys.AGENT_AUTONOMY].toEnum(defaults.agentAutonomyLevel),
            agentMaxContextTokens = this[Keys.AGENT_MAX_CONTEXT_TOKENS] ?: defaults.agentMaxContextTokens,
            agentMaxIterations = this[Keys.AGENT_MAX_ITERATIONS] ?: defaults.agentMaxIterations,
            agentMaxCommandsPerRun = this[Keys.AGENT_MAX_COMMANDS_PER_RUN] ?: defaults.agentMaxCommandsPerRun,
            hasCompletedOnboarding = this[Keys.HAS_COMPLETED_ONBOARDING] ?: defaults.hasCompletedOnboarding,
            hasSignedIn = this[Keys.HAS_SIGNED_IN] ?: defaults.hasSignedIn,
            confirmDestructiveCommands = this[Keys.CONFIRM_DESTRUCTIVE] ?: defaults.confirmDestructiveCommands,
            aiProviderId = UserPreferences.PROVIDER_OMNIROUTE,
            aiBaseUrl = this[Keys.AI_BASE_URL]?.takeIf { it.isNotBlank() } ?: defaults.aiBaseUrl,
            aiApiKeyCredentialId = this[Keys.AI_API_KEY_CREDENTIAL],
            aiSelectedModelId = this[Keys.AI_MODEL] ?: defaults.aiSelectedModelId,
            aiAvailableModelIds = parseModelIds(this[Keys.AI_MODELS]).ifEmpty { defaults.aiAvailableModelIds },
            aiFreeModelIds = parseModelIds(this[Keys.AI_FREE_MODELS]).toSet(),
            aiModelsSyncedAtMillis = this[Keys.AI_MODELS_SYNCED_AT] ?: defaults.aiModelsSyncedAtMillis,
            aiModelPreset = this[Keys.AI_MODEL_PRESET] ?: defaults.aiModelPreset,
            aiToolsEnabled = this[Keys.AI_TOOLS_ENABLED] ?: defaults.aiToolsEnabled,
            aiWebAccessEnabled = this[Keys.AI_WEB_ACCESS_ENABLED] ?: defaults.aiWebAccessEnabled,
            aiContextSize = this[Keys.AI_CONTEXT_SIZE] ?: defaults.aiContextSize,
            lastChatModel = this[Keys.LAST_CHAT_MODEL],
            projectModels = parseFolders(this[Keys.PROJECT_MODELS]),
            pinnedWorkspaceRoutes = this[Keys.PINNED_WORKSPACE_ROUTES].orEmpty(),
            lastChatServerId = this[Keys.LAST_CHAT_SERVER],
            projectVerificationCommands = this[Keys.PROJECT_VERIFICATION_COMMANDS].orEmpty()
                .mapNotNull { entry ->
                    val separator = entry.indexOf('\t')
                    if (separator <= 0 || separator == entry.lastIndex) null
                    else entry.substring(0, separator) to entry.substring(separator + 1)
                }.groupBy({ it.first }, { it.second }),
            lastChatGeneral = this[Keys.LAST_CHAT_GENERAL] ?: false,
            lastFolders = parseFolders(this[Keys.LAST_FOLDERS]),
            githubTokenCredentialId = this[Keys.GITHUB_TOKEN_CREDENTIAL],
            githubUsername = this[Keys.GITHUB_USERNAME],
            userEmail = this[Keys.USER_EMAIL],
            userName = this[Keys.USER_NAME],
            userAvatarUrl = this[Keys.USER_AVATAR_URL],
            googleIdToken = this[Keys.GOOGLE_ID_TOKEN],
            googleDriveTokenCredentialId = this[Keys.GOOGLE_DRIVE_TOKEN_CREDENTIAL],
            googleDriveRefreshTokenCredentialId = this[Keys.GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL],
            googleWorkspaceEmail = this[Keys.GOOGLE_WORKSPACE_EMAIL],
            googleSheetsTokenCredentialId = this[Keys.GOOGLE_SHEETS_TOKEN_CREDENTIAL],
            googleSheetsSpreadsheetId = this[Keys.GOOGLE_SHEETS_SPREADSHEET_ID],
            hubApiKeyCredentialId = this[Keys.HUB_API_KEY_CREDENTIAL],
            legacyHubApiKey = this[Keys.HUB_API_KEY],
            hubUserTokenCredentialId = this[Keys.HUB_USER_TOKEN_CREDENTIAL],
            hubBaseUrl = this[Keys.HUB_BASE_URL] ?: defaults.hubBaseUrl,
            biometricLockEnabled = this[Keys.BIOMETRIC_LOCK_ENABLED] ?: defaults.biometricLockEnabled,
            autoConnectServerId = this[Keys.AUTO_CONNECT_SERVER_ID],
            vpsAutoConnectEnabled = this[Keys.VPS_AUTO_CONNECT_ENABLED] ?: defaults.vpsAutoConnectEnabled,
            evolutionApiBaseUrl = this[Keys.EVOLUTION_API_BASE_URL] ?: defaults.evolutionApiBaseUrl,
            evolutionApiKeyCredentialId = this[Keys.EVOLUTION_API_KEY_CREDENTIAL],
            evolutionApiInstance = this[Keys.EVOLUTION_API_INSTANCE],
            evolutionApiRecipientNumber = this[Keys.EVOLUTION_API_RECIPIENT_NUMBER],
            evolutionApiNotificationsEnabled = this[Keys.EVOLUTION_API_NOTIFICATIONS_ENABLED] ?: defaults.evolutionApiNotificationsEnabled,
            releaseChannel = this[Keys.RELEASE_CHANNEL].toEnum(defaults.releaseChannel),
            chatBubbleColorHex = this[Keys.CHAT_BUBBLE_COLOR],
            defaultProjectColorHex = this[Keys.DEFAULT_PROJECT_COLOR],
            chatColors = parseFolders(this[Keys.CHAT_COLORS]),
            mcpServersJson = this[Keys.MCP_SERVERS_JSON] ?: defaults.mcpServersJson,
            xServerHost = this[Keys.XSERVER_HOST].orEmpty(),
            xServerPairingCredentialId = this[Keys.XSERVER_PAIRING_CREDENTIAL],
        )
    }

    suspend fun setUserProfile(
        email: String?,
        name: String?,
        avatarUrl: String? = null,
        idToken: String? = null,
    ) = edit {
        if (email != null) it[Keys.USER_EMAIL] = email else it.remove(Keys.USER_EMAIL)
        if (name != null) it[Keys.USER_NAME] = name else it.remove(Keys.USER_NAME)
        if (avatarUrl != null) it[Keys.USER_AVATAR_URL] = avatarUrl else it.remove(Keys.USER_AVATAR_URL)
        if (idToken != null) it[Keys.GOOGLE_ID_TOKEN] = idToken else it.remove(Keys.GOOGLE_ID_TOKEN)
    }

    suspend fun signOutUser() = edit {
        it[Keys.HAS_SIGNED_IN] = false
        it.remove(Keys.USER_EMAIL)
        it.remove(Keys.USER_NAME)
        it.remove(Keys.USER_AVATAR_URL)
        it.remove(Keys.GOOGLE_ID_TOKEN)
    }

    suspend fun setGoogleWorkspaceConnection(accessId: String?, refreshId: String?, email: String?) = edit {
        if (accessId == null) it.remove(Keys.GOOGLE_DRIVE_TOKEN_CREDENTIAL)
        else it[Keys.GOOGLE_DRIVE_TOKEN_CREDENTIAL] = accessId
        if (refreshId == null) it.remove(Keys.GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL)
        else it[Keys.GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL] = refreshId
        if (email.isNullOrBlank()) it.remove(Keys.GOOGLE_WORKSPACE_EMAIL)
        else it[Keys.GOOGLE_WORKSPACE_EMAIL] = email
    }

    suspend fun setGoogleDriveTokenCredential(id: String?) = edit {
        if (id != null) it[Keys.GOOGLE_DRIVE_TOKEN_CREDENTIAL] = id else it.remove(Keys.GOOGLE_DRIVE_TOKEN_CREDENTIAL)
    }

    suspend fun setGoogleDriveRefreshTokenCredential(id: String?) = edit {
        if (id != null) {
            it[Keys.GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL] = id
        } else {
            it.remove(Keys.GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL)
        }
    }

    suspend fun setGoogleSheetsSettings(credentialId: String?, spreadsheetId: String?) = edit {
        if (credentialId != null) it[Keys.GOOGLE_SHEETS_TOKEN_CREDENTIAL] = credentialId else it.remove(Keys.GOOGLE_SHEETS_TOKEN_CREDENTIAL)
        if (spreadsheetId != null) it[Keys.GOOGLE_SHEETS_SPREADSHEET_ID] = spreadsheetId else it.remove(Keys.GOOGLE_SHEETS_SPREADSHEET_ID)
    }

    suspend fun setAutoConnectServerId(serverId: String?) = edit {
        if (serverId != null) it[Keys.AUTO_CONNECT_SERVER_ID] = serverId else it.remove(Keys.AUTO_CONNECT_SERVER_ID)
    }

    suspend fun setVpsAutoConnectEnabled(enabled: Boolean) = edit {
        it[Keys.VPS_AUTO_CONNECT_ENABLED] = enabled
    }

    suspend fun setEvolutionApiSettings(
        baseUrl: String,
        instance: String?,
        recipientNumber: String?,
        notificationsEnabled: Boolean,
    ) = edit {
        it[Keys.EVOLUTION_API_BASE_URL] = baseUrl.trim()
        if (!instance.isNullOrBlank()) it[Keys.EVOLUTION_API_INSTANCE] = instance.trim() else it.remove(Keys.EVOLUTION_API_INSTANCE)
        if (!recipientNumber.isNullOrBlank()) it[Keys.EVOLUTION_API_RECIPIENT_NUMBER] = recipientNumber.trim() else it.remove(Keys.EVOLUTION_API_RECIPIENT_NUMBER)
        it[Keys.EVOLUTION_API_NOTIFICATIONS_ENABLED] = notificationsEnabled
    }

    suspend fun setEvolutionApiKeyCredential(id: String?) = edit {
        if (id != null) it[Keys.EVOLUTION_API_KEY_CREDENTIAL] = id else it.remove(Keys.EVOLUTION_API_KEY_CREDENTIAL)
    }

    suspend fun setXServerHost(host: String) = edit {
        val trimmed = host.trim()
        if (trimmed.isBlank()) it.remove(Keys.XSERVER_HOST)
        else it[Keys.XSERVER_HOST] = trimmed
    }

    suspend fun setXServerPairingCredentialId(credentialId: String?) = edit {
        if (credentialId.isNullOrBlank()) it.remove(Keys.XSERVER_PAIRING_CREDENTIAL)
        else it[Keys.XSERVER_PAIRING_CREDENTIAL] = credentialId
    }

    suspend fun setMcpServersJson(json: String) = edit {
        it[Keys.MCP_SERVERS_JSON] = json
    }

    /** Unknown stored names fall back to the default rather than throwing. */
    private inline fun <reified E : Enum<E>> String?.toEnum(default: E): E =
        this?.let { name -> enumValues<E>().firstOrNull { it.name == name } } ?: default

    private object Keys {
        val LAST_CHAT_SERVER = stringPreferencesKey("last_chat_server")
        val PINNED_WORKSPACE_ROUTES = stringSetPreferencesKey("pinned_workspace_routes")
        val PROJECT_VERIFICATION_COMMANDS = stringSetPreferencesKey("project_verification_commands")
        val THEME = stringPreferencesKey("theme")
        val EDITOR_FONT_SIZE = floatPreferencesKey("editor_font_size")
        val TERMINAL_FONT_SIZE = floatPreferencesKey("terminal_font_size")
        val TERMINAL_SCROLLBACK = intPreferencesKey("terminal_scrollback")
        val AGENT_AUTONOMY = stringPreferencesKey("agent_autonomy")
        val AGENT_MAX_CONTEXT_TOKENS = intPreferencesKey("agent_max_context_tokens")
        val AGENT_MAX_ITERATIONS = intPreferencesKey("agent_max_iterations")
        val AGENT_MAX_COMMANDS_PER_RUN = intPreferencesKey("agent_max_commands_per_run")
        val HAS_COMPLETED_ONBOARDING = booleanPreferencesKey("has_completed_onboarding")
        val HAS_SIGNED_IN = booleanPreferencesKey("has_signed_in")
        val CONFIRM_DESTRUCTIVE = booleanPreferencesKey("confirm_destructive")
        val AI_PROVIDER = stringPreferencesKey("ai_provider")
        val AI_BASE_URL = stringPreferencesKey("ai_base_url")
        val AI_API_KEY_CREDENTIAL = stringPreferencesKey("ai_api_key_credential")
        val AI_MODEL = stringPreferencesKey("ai_model")
        val AI_MODELS = stringPreferencesKey("ai_models")
        val AI_FREE_MODELS = stringPreferencesKey("ai_free_models")
        val AI_MODELS_SYNCED_AT = longPreferencesKey("ai_models_synced_at")
        val AI_MODEL_PRESET = stringPreferencesKey("ai_model_preset")
        val AI_TOOLS_ENABLED = booleanPreferencesKey("ai_tools_enabled")
        val AI_WEB_ACCESS_ENABLED = booleanPreferencesKey("ai_web_access_enabled")
        val AI_CONTEXT_SIZE = stringPreferencesKey("ai_context_size")
        val LAST_CHAT_MODEL = stringPreferencesKey("last_chat_model")
        val PROJECT_MODELS = stringPreferencesKey("project_models")
        val LAST_CHAT_GENERAL = booleanPreferencesKey("last_chat_general")
        val LAST_FOLDERS = stringPreferencesKey("last_folders")
        val GITHUB_TOKEN_CREDENTIAL = stringPreferencesKey("github_token_credential")
        val GITHUB_USERNAME = stringPreferencesKey("github_username")
        val USER_EMAIL = stringPreferencesKey("user_email")
        val USER_NAME = stringPreferencesKey("user_name")
        val USER_AVATAR_URL = stringPreferencesKey("user_avatar_url")
        val GOOGLE_ID_TOKEN = stringPreferencesKey("google_id_token")
        val HUB_API_KEY = stringPreferencesKey("hub_api_key")
        val HUB_API_KEY_CREDENTIAL = stringPreferencesKey("hub_api_key_credential")
        val HUB_USER_TOKEN_CREDENTIAL = stringPreferencesKey("hub_user_token_credential")
        val HUB_BASE_URL = stringPreferencesKey("hub_base_url")
        val BIOMETRIC_LOCK_ENABLED = booleanPreferencesKey("biometric_lock_enabled")
        val GOOGLE_DRIVE_TOKEN_CREDENTIAL = stringPreferencesKey("google_drive_token_credential")
        val GOOGLE_WORKSPACE_EMAIL = stringPreferencesKey("google_workspace_email")
        val GOOGLE_DRIVE_REFRESH_TOKEN_CREDENTIAL = stringPreferencesKey("google_drive_refresh_token_credential")
        val GOOGLE_SHEETS_TOKEN_CREDENTIAL = stringPreferencesKey("google_sheets_token_credential")
        val GOOGLE_SHEETS_SPREADSHEET_ID = stringPreferencesKey("google_sheets_spreadsheet_id")
        val AUTO_CONNECT_SERVER_ID = stringPreferencesKey("auto_connect_server_id")
        val VPS_AUTO_CONNECT_ENABLED = booleanPreferencesKey("vps_auto_connect_enabled")
        val EVOLUTION_API_BASE_URL = stringPreferencesKey("evolution_api_base_url")
        val EVOLUTION_API_KEY_CREDENTIAL = stringPreferencesKey("evolution_api_key_credential")
        val EVOLUTION_API_INSTANCE = stringPreferencesKey("evolution_api_instance")
        val EVOLUTION_API_RECIPIENT_NUMBER = stringPreferencesKey("evolution_api_recipient_number")
        val EVOLUTION_API_NOTIFICATIONS_ENABLED = booleanPreferencesKey("evolution_api_notifications_enabled")
        val RELEASE_CHANNEL = stringPreferencesKey("release_channel")
        val CHAT_BUBBLE_COLOR = stringPreferencesKey("chat_bubble_color")
        val DEFAULT_PROJECT_COLOR = stringPreferencesKey("default_project_color")
        val CHAT_COLORS = stringPreferencesKey("chat_colors")
        val MCP_SERVERS_JSON = stringPreferencesKey("mcp_servers_json")
        val XSERVER_HOST = stringPreferencesKey("xserver_host")
        val XSERVER_PAIRING_CREDENTIAL = stringPreferencesKey("xserver_pairing_credential")
    }

    private companion object {
        const val TAG = "UserPreferencesRepository"
    }
}

/** Model ids are joined with this separator when persisted. */
internal const val MODEL_ID_SEPARATOR = "\n"

/**
 * Upper bound so a runaway answer cannot bloat the store. It was 200, which cut
 * real gateways off: OmniRoute serves far more, and everything past the 200th id
 * silently vanished from the picker. 5000 ids of ~40 characters is ~200 KB.
 */
internal const val MAX_SYNCED_MODEL_IDS = 5_000

/** A model id longer than this is not a model id; it is garbage. */
internal const val MAX_MODEL_ID_LENGTH = 128

internal fun sanitizeModelIds(raw: List<String>): List<String> = raw
    .map { it.trim() }
    .filter { it.isNotEmpty() && it.length <= MAX_MODEL_ID_LENGTH }
    .distinct()
    .take(MAX_SYNCED_MODEL_IDS)

internal fun parseModelIds(raw: String?): List<String> =
    raw?.split(MODEL_ID_SEPARATOR)?.let(::sanitizeModelIds).orEmpty()

/** `serverId<TAB>path` per line; entries that cannot be stored that way are skipped. */
internal fun formatFolders(folders: Map<String, String>): String =
    folders.filter { (id, path) -> id.none { it == '\t' || it == '\n' } && path.none { it == '\n' } }
        .entries.joinToString("\n") { (id, path) -> "$id\t$path" }

internal fun parseFolders(raw: String?): Map<String, String> =
    raw.orEmpty().lineSequence()
        .mapNotNull { line -> line.split('\t', limit = 2).takeIf { it.size == 2 && it[1].isNotBlank() } }
        .associate { (id, path) -> id to path }
