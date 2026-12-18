package digital.vmstudio.code.core.ai.provider

/** Project existing health checks onto safe display values. Never forward response bodies. */
object GatewayStatusMonitor {
    fun summary(health: AiProviderHealth?, checking: Boolean): String = when {
        checking -> "Checking gateway…"
        health == null -> "Gateway not checked"
        !health.isAvailable -> "Gateway unavailable"
        !health.isAuthenticated -> "Gateway authentication required"
        else -> buildString {
            append("Gateway online · ${health.availableModels.size} models")
            health.latencyMillis?.takeIf { it >= 0 }?.let { append(" · $it ms") }
        }
    }
}
