package digital.vmstudio.code.core.ai.policy

import javax.inject.Inject
import javax.inject.Singleton

enum class ActionPolicy {
    ALWAYS_ALLOW,
    REQUIRE_APPROVAL,
    NEVER_ALLOW
}

interface PolicyManager {
    fun getPolicy(toolName: String): ActionPolicy
}

@Singleton
class DefaultPolicyManager @Inject constructor() : PolicyManager {
    private val policyRegistry = mapOf(
        "edit_file" to ActionPolicy.REQUIRE_APPROVAL,
        "write_file" to ActionPolicy.REQUIRE_APPROVAL,
        "run_command" to ActionPolicy.REQUIRE_APPROVAL,
        "bash" to ActionPolicy.REQUIRE_APPROVAL,
        "multiedit" to ActionPolicy.REQUIRE_APPROVAL,
        "notebookedit" to ActionPolicy.REQUIRE_APPROVAL,
        "device_tap" to ActionPolicy.REQUIRE_APPROVAL,
        "device_swipe" to ActionPolicy.REQUIRE_APPROVAL,
        "device_type" to ActionPolicy.REQUIRE_APPROVAL,
        "device_key" to ActionPolicy.REQUIRE_APPROVAL,
        "device_launch_app" to ActionPolicy.REQUIRE_APPROVAL,
        "gmail_send_message" to ActionPolicy.REQUIRE_APPROVAL,
    )

    override fun getPolicy(toolName: String): ActionPolicy {
        return policyRegistry[toolName.lowercase()] ?: ActionPolicy.ALWAYS_ALLOW
    }
}
