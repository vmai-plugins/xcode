package digital.vmstudio.code.navigation

import digital.vmstudio.code.background.RunTimelineTarget

/**
 * Every screen the app can navigate to.
 *
 * Routes are declared centrally in the app module rather than inside features, so
 * feature modules stay independent of one another: a feature exposes composables,
 * and only this graph knows how they connect.
 */
sealed class VmDestination(val route: String) {

    /** Start screen: resolves to a fresh chat on the most recently used server. */
    data object Auth : VmDestination("auth")

    data object NewChat : VmDestination("new")

    /** A chat with no project: gateway models, no server or folder needed. */
    data object GeneralChat : VmDestination("chat")

    data object Servers : VmDestination("servers")

    data object MyPc : VmDestination("my-pc")

    data object Projects : VmDestination("projects")

    /**
     * The drawer's file browser. No server in the route: it opens on the most
     * recently used one and switches between servers itself, unlike [ServerFiles],
     * which is pinned to the server (and folder) it was opened from.
     */
    data object Files : VmDestination("files")
    data object DeviceFiles : VmDestination("files/device")
    data object PersonalDrive : VmDestination("files/personal/{collection}") {
        fun open(collection: String) = "files/personal/$collection"
    }

    data object Settings : VmDestination("settings")

    /** Settings sub-pages: a lean list at [Settings] plus one focused screen each. */
    data object SettingsAi : VmDestination("settings/ai")

    data object SettingsAgent : VmDestination("settings/agent")

    data object SettingsAppearance : VmDestination("settings/appearance")

    data object SettingsEditor : VmDestination("settings/editor")

    data object SettingsSecurity : VmDestination("settings/security")

    data object SettingsAbout : VmDestination("settings/about")

    data object GitHubSettings : VmDestination("settings/github")

    /** Every stored conversation, with delete; the drawer only shows the latest few. */
    data object Chats : VmDestination("chats")

    // Secondary destinations, reached from within a section.
    data object ServerAdd : VmDestination("servers/new")

    data object ProjectAdd : VmDestination("projects/new") {
        const val ARG_MODE = "mode"
        const val ARG_GITHUB_URL = "githubUrl"
        const val ARG_GITHUB_BRANCH = "githubBranch"
        const val MODE_LINK = "link"
        const val ROUTE_PATTERN = "projects/new?mode={mode}&githubUrl={githubUrl}&githubBranch={githubBranch}"
        fun routeFor(
            mode: String? = null,
            githubUrl: String? = null,
            githubBranch: String? = null,
        ): String {
            val query = mutableListOf<String>()
            if (!mode.isNullOrBlank()) query += "mode=${android.net.Uri.encode(mode)}"
            if (!githubUrl.isNullOrBlank()) query += "githubUrl=${android.net.Uri.encode(githubUrl)}"
            if (!githubBranch.isNullOrBlank()) query += "githubBranch=${android.net.Uri.encode(githubBranch)}"
            return if (query.isEmpty()) "projects/new" else "projects/new?${query.joinToString("&")}"
        }
    }

    /** Reopens a stored conversation, transcript and resume id intact. */
    data class AgentConversation(val conversationId: String) :
        VmDestination(routeFor(conversationId)) {
        companion object {
            const val ARG_CONVERSATION_ID = "conversationId"
            const val ARG_SHOW_RUN = "showRun"
            const val ROUTE_PATTERN = "agent/conversations/{$ARG_CONVERSATION_ID}?$ARG_SHOW_RUN={$ARG_SHOW_RUN}&recover={recover}"
            fun routeFor(conversationId: String, showRun: Boolean = false, recover: Boolean = false) =
                "agent/conversations/$conversationId" + when {
                    recover -> "?recover=true"
                    showRun -> "?$ARG_SHOW_RUN=true"
                    else -> ""
                }
        }
    }

    data class RunTimeline(val target: RunTimelineTarget) : VmDestination(routeFor(target)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_RUN_ID = "runId"
            const val ROUTE_PATTERN = "runs/{$ARG_SERVER_ID}/{$ARG_RUN_ID}"
            fun routeFor(target: RunTimelineTarget) = "runs/${target.serverId}/${target.runId}"
        }
    }

    data class ServerEdit(val serverId: String) : VmDestination(routeFor(serverId)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ROUTE_PATTERN = "servers/{$ARG_SERVER_ID}/edit"
            fun routeFor(serverId: String) = "servers/$serverId/edit"
        }
    }

    data class ServerDetail(val serverId: String) : VmDestination(routeFor(serverId)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ROUTE_PATTERN = "servers/{$ARG_SERVER_ID}"
            fun routeFor(serverId: String) = "servers/$serverId"
        }
    }

    data class ServerTerminal(val serverId: String) : VmDestination(routeFor(serverId)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_PATH = "path"
            const val ROUTE_PATTERN = "servers/{$ARG_SERVER_ID}/terminal?$ARG_PATH={$ARG_PATH}"

            /** [path] makes the shell start in that folder (a project's). */
            fun routeFor(serverId: String, path: String? = null) =
                "servers/$serverId/terminal" +
                    (path?.takeIf { it.isNotBlank() }?.let { "?path=${android.net.Uri.encode(it)}" } ?: "")
        }
    }

    data class ServerFiles(val serverId: String) : VmDestination(routeFor(serverId)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_PATH = "path"
            const val ROUTE_PATTERN = "servers/{$ARG_SERVER_ID}/files?$ARG_PATH={$ARG_PATH}"

            /** [path] opens that folder (a project's, a chat's) instead of the login home. */
            fun routeFor(serverId: String, path: String? = null) =
                "servers/$serverId/files" +
                    (path?.takeIf { it.isNotBlank() }?.let { "?path=${android.net.Uri.encode(it)}" } ?: "")
        }
    }

    data class ServerAgent(val serverId: String) : VmDestination(routeFor(serverId)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_PATH = "path"
            const val ROUTE_PATTERN =
                "servers/{$ARG_SERVER_ID}/agent?$ARG_PATH={$ARG_PATH}"

            fun routeFor(serverId: String, path: String? = null): String {
                val encoded = path?.let { android.net.Uri.encode(it) }
                return "servers/$serverId/agent" + (encoded?.let { "?path=$it" } ?: "")
            }
        }
    }

    data class ServerEditor(val serverId: String, val filePath: String) : VmDestination(routeFor(serverId, filePath)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_FILE_PATH = "filePath"
            const val ROUTE_PATTERN =
                "servers/{$ARG_SERVER_ID}/editor?$ARG_FILE_PATH={$ARG_FILE_PATH}"

            fun routeFor(serverId: String, filePath: String): String {
                val encoded = android.net.Uri.encode(filePath)
                return "servers/$serverId/editor?filePath=$encoded"
            }
        }
    }

    data class ServerDiff(val serverId: String, val filePath: String) : VmDestination(routeFor(serverId, filePath)) {
        companion object {
            const val ARG_SERVER_ID = "serverId"
            const val ARG_FILE_PATH = "filePath"
            const val ROUTE_PATTERN =
                "servers/{$ARG_SERVER_ID}/diff?$ARG_FILE_PATH={$ARG_FILE_PATH}"

            fun routeFor(serverId: String, filePath: String): String {
                val encoded = android.net.Uri.encode(filePath)
                return "servers/$serverId/diff?filePath=$encoded"
            }
        }
    }

    data class ProjectDetail(val projectId: String) : VmDestination(routeFor(projectId)) {
        companion object {
            const val ARG_PROJECT_ID = "projectId"
            const val ROUTE_PATTERN = "projects/{$ARG_PROJECT_ID}"
            fun routeFor(projectId: String) = "projects/$projectId"
        }
    }

    data object Tasks : VmDestination("tasks")

    data object RunInbox : VmDestination("runs")

    data object Connectors : VmDestination("connectors")

    data class ConnectorDetail(val connectorId: String) : VmDestination(routeFor(connectorId)) {
        companion object {
            const val ARG_CONNECTOR_ID = "connectorId"
            const val ROUTE_PATTERN = "connectors/{$ARG_CONNECTOR_ID}"
            fun routeFor(connectorId: String) = "connectors/$connectorId"
        }
    }

    data object Onboarding : VmDestination("onboarding")

    data object ActivityTimeline : VmDestination("activity")

    data class Browser(val url: String) : VmDestination(routeFor(url)) {
        companion object {
            const val ARG_URL = "url"
            const val ROUTE_PATTERN = "browser?$ARG_URL={$ARG_URL}"
            fun routeFor(url: String): String {
                val encoded = android.net.Uri.encode(url)
                return "browser?$ARG_URL=$encoded"
            }
        }
    }

    companion object {
        fun isChatRoute(route: String?): Boolean = route != null && (
            route == GeneralChat.route ||
                route == AgentConversation.ROUTE_PATTERN ||
                route.startsWith("agent/conversations") ||
                route == ServerAgent.ROUTE_PATTERN ||
                (route.startsWith("servers/") && route.contains("/agent"))
            )

        // A destination can be the first class loaded, before its singleton exists.
        val DRAWER_ROUTES: Set<String> by lazy {
            setOf(
                NewChat.route,
                GeneralChat.route,
                AgentConversation.ROUTE_PATTERN,
                ServerAgent.ROUTE_PATTERN,
                Projects.route,
                Files.route,
                Servers.route,
                Tasks.route,
                Connectors.route,
                ActivityTimeline.route,
                Settings.route,
                Chats.route,
            )
        }
    }
}

