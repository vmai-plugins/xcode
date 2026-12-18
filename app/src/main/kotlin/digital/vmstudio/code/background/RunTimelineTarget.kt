package digital.vmstudio.code.background

/** A run ID is scoped to a saved VPS connection. */
class RunTimelineTarget private constructor(val serverId: String, val runId: String) {
    val uri: String get() = "$PREFIX$serverId/$runId"

    companion object {
        const val ACTION = "digital.vmstudio.code.action.OPEN_RUN_TIMELINE"
        private const val PREFIX = "xcodes://notification/run/"
        private val identifier = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")

        fun create(serverId: String, runId: String): RunTimelineTarget? =
            if (identifier.matches(serverId) && identifier.matches(runId)) RunTimelineTarget(serverId, runId) else null

        fun parse(uri: String?): RunTimelineTarget? {
            if (uri == null || !uri.startsWith(PREFIX)) return null
            val (serverId, runId) = uri.removePrefix(PREFIX).split('/', limit = 2).takeIf { it.size == 2 }
                ?: return null
            return create(serverId, runId)
        }
    }
}
