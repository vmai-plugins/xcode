package digital.vmstudio.code.core.connectors.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import digital.vmstudio.code.core.connectors.Connector
import digital.vmstudio.code.core.connectors.DefaultConnectorRegistry
import digital.vmstudio.code.core.connectors.ConnectorRegistry
import digital.vmstudio.code.core.connectors.EvolutionApiConnector
import digital.vmstudio.code.core.connectors.GitHubConnector
import digital.vmstudio.code.core.connectors.GoogleDriveConnector
import digital.vmstudio.code.core.connectors.HubConnector
import digital.vmstudio.code.core.connectors.McpConnector
import java.util.LinkedHashSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object ConnectorsModule {

    @Provides
    @Singleton
    fun provideConnectorRegistry(
        googleDrive: GoogleDriveConnector,
        evolution: EvolutionApiConnector,
        github: GitHubConnector,
        hub: HubConnector,
        mcp: McpConnector,
    ): ConnectorRegistry =
        DefaultConnectorRegistry(
            linkedSetOf(
                googleDrive,
                evolution,
                github,
                hub,
                mcp,
            ),
        )

    @Provides
    @Singleton
    fun provideConnectors(
        googleDrive: GoogleDriveConnector,
        evolution: EvolutionApiConnector,
        github: GitHubConnector,
        hub: HubConnector,
        mcp: McpConnector,
    ): List<Connector> =
        linkedSetOf(
            googleDrive,
            evolution,
            github,
            hub,
            mcp,
        )
}
