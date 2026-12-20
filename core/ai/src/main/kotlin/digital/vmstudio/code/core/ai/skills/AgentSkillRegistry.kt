package digital.vmstudio.code.core.ai.skills

/**
 * Curated, high-quality agent skills available inside X-Codes.
 * Each skill encodes a battle-tested workflow and tool orchestration playbook.
 */
data class AgentSkill(
    val id: String,
    val title: String,
    val summary: String,
    val tools: List<String>,
    val instructions: String,
)

object AgentSkillRegistry {

    private val builtInSkills: List<AgentSkill> = listOf(
        AgentSkill(
            id = "computer-use",
            title = "Android Computer Use (X-Server)",
            summary = "Inspect live Android UI tree & screenshots, launch apps, and perform tap/swipe/type/key automation via X-Server.",
            tools = listOf(
                "device_screen_tree",
                "device_screenshot",
                "device_apps",
                "device_launch_app",
                "device_tap",
                "device_type",
                "device_swipe",
                "device_key",
            ),
            instructions = """
                # Computer Use Playbook (Android via X-Server)
                1. Always inspect first: call `device_screen_tree` (or `device_screenshot` for visual verification) BEFORE tapping or typing.
                2. Prefer exact `centerX` / `centerY` coordinates from `device_screen_tree` nodes rather than guessing pixel positions.
                3. After every `device_tap`, `device_type`, `device_swipe`, or `device_launch_app`, call `device_screen_tree` again to verify the UI actually transitioned.
                4. Use `device_apps` to discover exact package names before calling `device_launch_app`.
                5. Never enter sensitive passwords without explicit `ask_user` confirmation.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "browser-qa",
            title = "Live Web QA, Conversion Tracking & SEO Audit",
            summary = "Audit live URLs for HTTP status, redirects, GTM/GA4/Google Ads tags, Fluent/WP forms, LiteSpeed script delays, and SEO metadata.",
            tools = listOf("browser_qa_audit", "web_fetch", "wordpress_file_read", "wordpress_file_write"),
            instructions = """
                # Browser QA & Conversion Audit Playbook
                1. Run `browser_qa_audit(url)` on the target page (homepage, /contact-us/, /pricing/, /thank-you/).
                2. Check `tracking`: verify GTM (`GTM-*`), Google Ads (`AW-*`), GA4 (`G-*`) are present and NOT blocked by `litespeed/javascript` delay.
                3. Check `forms`: verify form plugin (`fluentform`, `wpcf7`, `wpforms`, `elementor-form`) and confirm whether a `generate_lead` / `dataLayer.push` event is wired on submit.
                4. Check `seo`: verify non-empty `<title>`, `<meta description>`, canonical URL, single `<h1>`, and zero mixed-content `http://` assets.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "github-ci-release",
            title = "GitHub CI/CD, Workflows & Release Diagnostics",
            summary = "List GitHub Actions workflows/runs, inspect failing job logs, dispatch builds, and sync local repository changes.",
            tools = listOf(
                "github_list_workflows",
                "github_list_runs",
                "github_get_run_jobs",
                "github_get_job_logs",
                "github_dispatch_action",
                "github_create_workflow",
                "github_sync_local",
            ),
            instructions = """
                # GitHub CI/CD & Release Playbook
                1. Call `github_list_workflows` and `github_list_runs` to check recent CI status.
                2. For any failed run, call `github_get_run_jobs` -> `github_get_job_logs` to pinpoint the exact compiler/test error.
                3. Fix the root cause with `edit_file`, verify locally (`run_build` / `run_command`), then push via `github_sync_local` and re-dispatch with `github_dispatch_action`.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "play-store-release",
            title = "Google Play Console Release & Track Audit",
            summary = "Inspect Google Play Console Internal/Alpha/Beta/Production tracks, version codes, and rollout health via X-Brain.",
            tools = listOf("play_store_status", "hub_system_status", "list_apks"),
            instructions = """
                # Google Play Console Playbook
                1. Call `play_store_status(package_name)` to inspect live track statuses and version codes.
                2. Cross-check local/CI `versionCode` and `versionName` before building release bundles.
                3. If API returns permission errors, verify the connected OAuth Google account has release permissions in Play Console -> Users and permissions.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "wordpress-growth",
            title = "WordPress, X-Brain & Performance Engineering",
            summary = "Safely inspect and edit WordPress themes, plugins, mu-plugins, and X-Brain integrations via HTTPS REST + WP-CLI.",
            tools = listOf("wordpress_file_list", "wordpress_file_read", "wordpress_file_write", "hub_system_status", "browser_qa_audit"),
            instructions = """
                # WordPress & X-Brain Playbook
                1. Always `wordpress_file_read` before `wordpress_file_write` so existing hooks and formatting are preserved.
                2. Never print or hardcode API keys, OAuth secrets, or wp-config credentials.
                3. After deploying PHP/JS/CSS changes, run `browser_qa_audit` on the live URL to verify there are no 500 errors or broken assets.
            """.trimIndent(),
        ),
        AgentSkill(
            id = "project-memory",
            title = "Persistent Project Brain (.xcodes/memory.md)",
            summary = "Read and record architectural decisions, server topologies, known issues, and verified commands across sessions.",
            tools = listOf("memory_read", "memory_write"),
            instructions = """
                # Project Memory Playbook
                1. Call `memory_read` at the start of complex tasks to recall project-specific conventions, server hosts, and past decisions.
                2. Call `memory_write` after completing major milestones, bug fixes, or deployments to keep `.xcodes/memory.md` accurate and concise.
                3. Never store secrets, passwords, or OAuth tokens in `.xcodes/memory.md`.
            """.trimIndent(),
        ),
    )

    fun listSkills(): List<AgentSkill> = builtInSkills

    fun getSkill(id: String): AgentSkill? =
        builtInSkills.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }
}
