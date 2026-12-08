package digital.vmstudio.code.core.connectors

import digital.vmstudio.code.core.common.result.VmResult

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

/** Static descriptor for a connector, independent of any runtime session. */
data class ConnectorInfo(
    val id: String,
    val name: String,
    val category: ConnectorCategory,
    val description: String,
    val capabilities: Set<ConnectorCapability> = emptySet(),
    val requiresConfiguration: Boolean = true,
)

/** Outcome of testing or configuring a connector. */
data class ConnectorResult(
    val success: Boolean,
    val message: String? = null,
    val error: String? = null,
)

/**
 * Common interface every connector implements.
 *
 * This lets the connectors screen list, test, and configure any connector
 * without knowing its concrete type or API shape.
 */
interface Connector {

    val info: ConnectorInfo

    /** Current status, refreshed by [status]. */
    val status: ConnectorStatus

    /** Returns the latest status without side effects where possible. */
    suspend fun status(): ConnectorStatus

    /** Tests the connector's credentials and endpoint. */
    suspend fun testConnection(): ConnectorResult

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
