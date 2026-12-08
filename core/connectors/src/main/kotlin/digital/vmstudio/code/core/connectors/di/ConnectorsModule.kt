package digital.vmstudio.code.core.connectors.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.DefaultConnectorRegistry
import digital.vmstudio.code.core.connectors.EvolutionApiConnector
import digital.vmstudio.code.core.connectors.GitHubConnector
import digital.vmstudio.code.core.connectors.GoogleDriveConnector
import digital.vmstudio.code.core.connectors.HubConnector
import digital.vmstudio.code.core.connectors.McpConnector
import digital.vmstudio.code.core.connectors.OmniRouteConnector
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ConnectorsModule {

    @Provides
    @Singleton
    fun provideConnectors(
        omniRoute: OmniRouteConnector,
        github: GitHubConnector,
        googleDrive: GoogleDriveConnector,
        hub: HubConnector,
        mcp: McpConnector,
        evolution: EvolutionApiConnector,
    ): List<@JvmSuppressWildcards Connector> = listOf(
        omniRoute,
        github,
        googleDrive,
        hub,
        mcp,
        evolution,
    )

    @Provides
    @Singleton
    fun provideConnectorRegistry(
        connectors: List<@JvmSuppressWildcards Connector>,
    ): ConnectorRegistry = DefaultConnectorRegistry(connectors)
}
