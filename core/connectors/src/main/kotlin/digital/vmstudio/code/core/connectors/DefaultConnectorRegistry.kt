package digital.vmstudio.code.core.connectors

import javax.inject.Inject
import javax.inject.Singleton

/**
 * Default in-memory connector registry.
 *
 * Connectors are registered at construction time. This keeps connector discovery
 * explicit and avoids classpath scanning or reflection.
 */
@Singleton
class DefaultConnectorRegistry @Inject constructor(
    private val connectors: List<Connector>,
) : ConnectorRegistry {

    override val connectors: List<Connector> = connectors.toList()

    override fun find(id: String): Connector? =
        connectors.firstOrNull { it.info.id == id }

    override fun byCategory(category: ConnectorCategory): List<Connector> =
        connectors.filter { it.info.category == category }
}
