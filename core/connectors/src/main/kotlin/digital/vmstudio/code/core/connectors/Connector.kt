package digital.vmstudio.code.core.connectors

/** Categories used to group connectors in the UI and filter lists. */
enum class ConnectorCategory {
    STORAGE,
    COMMUNICATION,
    AI,
    DEV_TOOLS,
    OTHER,
}

/** What a connector is able to do. */
enum class ConnectorCapability {
    LIST_FILES,
    READ_FILE,
    WRITE_FILE,
    SEND_MESSAGE,
    TEST_CONNECTION,
    BACKUP,
    SYNC,
}

/** Lifecycle state reported by a connector. */
enum class ConnectorStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
    NOT_CONFIGURED,
}

/** User-facing configuration field specification declared by a connector. */
data class ConnectorFieldSpec(
    val key: String,
    val label: String,
    val placeholder: String = "",
    val isSecret: Boolean = false,
    val defaultValue: String = "",
    val required: Boolean = true,
)

/** Static descriptor for a connector, independent of any runtime session. */
data class ConnectorInfo(
    val id: String,
    val name: String,
    val category: ConnectorCategory,
    val description: String,
    val capabilities: Set<ConnectorCapability> = emptySet(),
    val requiresConfiguration: Boolean = true,
    val configFields: List<ConnectorFieldSpec> = emptyList(),
    val primaryOAuthLabel: String? = null,
)

/** Outcome of testing or configuring a connector. */
data class ConnectorResult(
    val success: Boolean,
    val message: String? = null,
    val error: String? = null,
)

/**
 * A connector's own action beyond connect/configure/test.
 *
 * Declared as an enum rather than a map of lambdas so the UI can render a button
 * per action without knowing which connector it belongs to, and so a connector that
 * supports nothing extra simply returns an empty list.
 */
enum class ConnectorAction {
    /** Send a real message through the connector's channel, to prove delivery works. */
    SEND_TEST_MESSAGE,
}

/**
 * Common interface every connector implements.
 *
 * This lets the connectors screen list, test, and configure any connector
 * without knowing its concrete type or API shape.
 */
interface Connector {

    val info: ConnectorInfo

    /** Last known status snapshot; call suspend [status] to refresh from storage/network. */
    val status: ConnectorStatus

    /** Returns the latest status without side effects where possible. */
    suspend fun status(): ConnectorStatus

    /** Returns non-secret default/current field values to pre-fill the configuration form. */
    suspend fun currentFieldValues(): Map<String, String> = emptyMap()

    /** Optional 1-click browser OAuth entry point; returns null if not applicable. */
    suspend fun startOneClickOAuth(openUrl: (String) -> Unit): ConnectorResult? = null

    /** Tests the connector's credentials and endpoint. */
    suspend fun testConnection(): ConnectorResult

    /** Extra actions this connector offers, e.g. sending a real test message. */
    fun supportedActions(): List<ConnectorAction> = emptyList()

    /**
     * Runs [action]. [ConnectorResult] reports success or the reason it failed.
     *
     * The default returns a failure rather than throwing or silently doing nothing:
     * a caller that reaches here asked for something the connector never advertised,
     * which is a programming error worth surfacing.
     */
    suspend fun performAction(action: ConnectorAction): ConnectorResult =
        ConnectorResult(false, null, "$action is not supported by this connector")

    /** Configures the connector from user-supplied key-value settings. */
    suspend fun configure(settings: Map<String, String>): ConnectorResult

    /** Clears stored configuration and credentials. */
    suspend fun disconnect(): ConnectorResult
}

/** Registry of available connectors. */
interface ConnectorRegistry {

    /** All registered connectors. */
    val connectors: List<Connector>

    /** Finds a connector by id, or null. */
    fun find(id: String): Connector?

    /** Connectors filtered by category. */
    fun byCategory(category: ConnectorCategory): List<Connector>
}
