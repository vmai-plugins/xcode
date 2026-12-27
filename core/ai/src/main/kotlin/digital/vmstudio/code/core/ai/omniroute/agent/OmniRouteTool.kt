package digital.vmstudio.code.core.ai.omniroute.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The tools the OmniRoute agent loop offers a model, independent of which wire
 * dialect eventually carries them.
 *
 * Deliberately small: four tools cover "audit and edit a project" (read, list,
 * write, run a command) without trying to match Claude Code CLI's much larger
 * toolset. `run_command` alone reaches everything a shell can do, the same way
 * it does for a human at a terminal.
 */
enum class OmniRouteTool(val toolName: String, val description: String) {
    READ_FILE(
        "read_file",
        "Read a text file's contents from the project. Fails if the file is too " +
            "large or does not exist.",
    ),
    LIST_DIRECTORY(
        "list_directory",
        "List the files and subdirectories at a path in the project.",
    ),
    WRITE_FILE(
        "write_file",
        "Create or overwrite a text file with the given content. Always writes the " +
            "complete file.",
    ),
    EDIT_FILE(
        "edit_file",
        "Perform a targeted search-and-replace edit on an existing file. " +
            "Replaces target_content with replacement_content.",
    ),
    GREP_SEARCH(
        "grep_search",
        "Search for a pattern or regular expression across files in the project. " +
            "Returns matching files and lines.",
    ),
    WEB_FETCH(
        "web_fetch",
        "Fetch a public web page or text URL (http or https) and return its readable " +
            "text, up to about 20,000 characters. Use it for documentation, changelogs " +
            "and API references.",
    ),
    RUN_COMMAND(
        "run_command",
        "Run a shell command on the server and return its output. Subject to the " +
            "same safety review as a command a person types.",
    ),
    RUN_BUILD(
        "run_build",
        "Build the project (run ./gradlew assembleRelease) from the " +
            "working directory and return the artifact path plus build output.",
    ),
    LIST_APKS(
        "list_apks",
        "List APK files under a directory (defaults to the working directory).",
    ),
    GOOGLE_SHEET_READ(
        "google_sheet_read",
        "Read rows and cells from a Google Spreadsheet by spreadsheet_id and range (e.g. Sheet1!A1:D10).",
    ),
    GOOGLE_SHEET_APPEND(
        "google_sheet_append",
        "Append a row of comma-separated or tab-separated values to a Google Spreadsheet by spreadsheet_id and range.",
    ),
    GOOGLE_DRIVE_LIST(
        "google_drive_list",
        "Search and list files and folders in Google Drive. Optionally provide folder_id (e.g. 'root' or specific ID) or query (e.g. name contains 'plan').",
    ),
    GOOGLE_DRIVE_READ(
        "google_drive_read",
        "Read contents of a Google Drive file, code file, or export a Google Doc/Sheet to text/markdown/CSV. Requires file_id.",
    ),
    GMAIL_SEARCH(
        "gmail_search",
        "Search the connected Google account's Gmail messages with a query (e.g. from:me in:inbox subject:report).",
    ),
    GMAIL_READ_MESSAGE(
        "gmail_read_message",
        "Read a single Gmail message by message_id, including decoded subject, sender, recipients and body.",
    ),
    GMAIL_READ_THREAD(
        "gmail_read_thread",
        "Read every message in a Gmail thread by thread_id, including decoded bodies.",
    ),
    GMAIL_SEND_MESSAGE(
        "gmail_send_message",
        "Send an email from the connected Google account via Gmail. Requires to, subject and body; sending requires policy approval.",
    ),
    INVOKE_SUBAGENT(
        "invoke_subagent",
        "Launch an autonomous specialized subagent in the background or parallel loop (e.g. role='research', 'architect', 'coder', 'auditor', 'tester'). The subagent performs the given prompt and returns its findings and execution report.",
    ),
    WORDPRESS_FILE_LIST(
        "wordpress_file_list",
        "List files and folders inside a remote WordPress site (themes, plugins, wp-content) via HTTPS REST API without VPS or SSH root access.",
    ),
    WORDPRESS_FILE_READ(
        "wordpress_file_read",
        "Read contents of a PHP, CSS, JS, HTML, or JSON file on a remote WordPress site via HTTPS REST API.",
    ),
    WORDPRESS_FILE_WRITE(
        "wordpress_file_write",
        "Create or overwrite a file on a remote WordPress site (themes, plugins, templates) via HTTPS REST API.",
    ),
    MCP_CALL(
        "mcp_call",
        "Execute an action/tool on a connected Model Context Protocol (MCP) server (e.g. WordPress, external API, custom app, database). Requires tool_name and arguments.",
    ),
    MCP_LIST_TOOLS(
        "mcp_list_tools",
        "List all tools and capabilities advertised by connected Model Context Protocol (MCP) servers.",
    ),
    MCP_RESOURCE_READ(
        "mcp_resource_read",
        "Read content from a Model Context Protocol (MCP) resource URI (e.g. database schema, project spec, API docs). Requires uri.",
    ),
    PLAY_STORE_STATUS(
        "play_store_status",
        "Check Google Play Console release tracks (Internal, Alpha, Beta, Production), active rollout status, and version codes for Android apps.",
    ),
    KAGGLE_STATUS(
        "kaggle_status",
        "Check Kaggle Cloud compute connection, GPU/TPU compute quota, and account status.",
    ),
    KAGGLE_DISPATCH(
        "kaggle_dispatch",
        "Dispatch a batch AI training or compute script/notebook to Kaggle Cloud GPU/TPU.",
    ),
    HUB_SYSTEM_STATUS(
        "hub_system_status",
        "Query VM Project Hub companion server diagnostics, connected microservices, and active cloud infrastructure.",
    ),
    GITHUB_DISPATCH_ACTION(
        "github_dispatch_action",
        "Trigger a GitHub Actions workflow (CI/CD build, deployment, or tests) on a repository via workflow_dispatch. Requires repo (owner/repo), workflow_id (e.g. 'deploy.yml' or 'build.yml'), and optionally ref (branch name, defaults to 'main').",
    ),
    GITHUB_LIST_WORKFLOWS(
        "github_list_workflows",
        "List all GitHub Actions CI/CD workflows configured for a repository. Requires repo (owner/repo).",
    ),
    GITHUB_LIST_RUNS(
        "github_list_runs",
        "List recent workflow execution runs with conclusion statuses (success, failure, in_progress, queued). Requires repo (owner/repo) and optional workflow_id.",
    ),
    GITHUB_GET_RUN_JOBS(
        "github_get_run_jobs",
        "Inspect individual job steps, execution statuses, and failure details for a specific GitHub Actions workflow run. Requires repo (owner/repo) and run_id.",
    ),
    GITHUB_GET_JOB_LOGS(
        "github_get_job_logs",
        "Fetch the build and execution logs for a specific GitHub Actions job to diagnose test failures, compilation errors, or build issues. Requires repo (owner/repo) and job_id.",
    ),
    GITHUB_CREATE_WORKFLOW(
        "github_create_workflow",
        "Create or update a GitHub Actions CI/CD workflow YAML file under .github/workflows/. Requires repo (owner/repo), file_name (e.g. 'android.yml'), and yaml_content.",
    ),
    GITHUB_SYNC_LOCAL(
        "github_sync_local",
        "Scan local file modifications in a phone-cloned GitHub repository and commit + push them directly to GitHub without requiring a VPS or Git CLI.",
    ),
    ASK_USER(
        "ask_user",
        "Ask the user a question, prompt for setup credentials (e.g. WordPress Application Password, MCP server configuration, API keys), or request explicit user decisions during execution.",
    ),
    DEVICE_SCREEN_TREE(
        "device_screen_tree",
        "Inspect the active Android device UI accessibility tree (interactive elements, text, bounds, centerX/centerY, foregroundPackage) via X-Server Computer Use.",
    ),
    DEVICE_SCREENSHOT(
        "device_screenshot",
        "Capture a live JPEG screenshot from the connected Android device via X-Server Computer Use (Android 11+).",
    ),
    DEVICE_APPS(
        "device_apps",
        "List installed launchable Android apps (packageName and label) on the X-Server device.",
    ),
    DEVICE_TAP(
        "device_tap",
        "Tap at screen coordinates (x, y) on the connected Android device via X-Server Computer Use.",
    ),
    DEVICE_SWIPE(
        "device_swipe",
        "Swipe from (start_x, start_y) to (end_x, end_y) on the connected Android device via X-Server Computer Use.",
    ),
    DEVICE_TYPE(
        "device_type",
        "Type text into the focused input field (or tap optional x, y first) on the connected Android device via X-Server.",
    ),
    DEVICE_KEY(
        "device_key",
        "Perform a global Android navigation key action (back, home, recents, notifications, quick_settings) via X-Server.",
    ),
    DEVICE_LAUNCH_APP(
        "device_launch_app",
        "Launch an Android app by package_name on the connected X-Server device.",
    ),
    SKILL_LIST(
        "skill_list",
        "List all available high-quality X-Codes agent skills and playbooks (computer-use, browser-qa, github-ci-release, play-store-release, wordpress-growth, project-memory).",
    ),
    SKILL_READ(
        "skill_read",
        "Read the full workflow instructions and checklist for a specific X-Codes skill by skill_id.",
    ),
    BROWSER_QA_AUDIT(
        "browser_qa_audit",
        "Perform a live HTTP, SEO, form-plugin, and Google Tag Manager / Google Ads / GA4 conversion tracking audit on a public URL.",
    ),
    MEMORY_READ(
        "memory_read",
        "Read persistent project brain notes from .xcodes/memory.md in the current workspace.",
    ),
    MEMORY_WRITE(
        "memory_write",
        "Append a concise architectural decision, deployment note, or verified fix to .xcodes/memory.md in the current workspace.",
    ),
    ;

    companion object {
        fun fromToolName(name: String): OmniRouteTool? = entries.firstOrNull { it.toolName == name }
    }
}

/** JSON Schema for each tool's arguments, shared by both wire dialects. */
private fun OmniRouteTool.parametersSchema(): JsonObject = when (this) {
    OmniRouteTool.READ_FILE, OmniRouteTool.LIST_DIRECTORY -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Absolute or working-directory-relative path.")
            }
        }
        putJsonArray("required") { add("path") }
    }

    OmniRouteTool.WRITE_FILE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Absolute or working-directory-relative path.")
            }
            putJsonObject("content") {
                put("type", "string")
                put("description", "The complete new contents of the file.")
            }
        }
        putJsonArray("required") {
            add("path")
            add("content")
        }
    }

    OmniRouteTool.EDIT_FILE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Absolute or working-directory-relative path.")
            }
            putJsonObject("target_content") {
                put("type", "string")
                put(
                    "description",
                    "The exact lines or block of code to find and replace. " +
                        "Must match existing file content exactly.",
                )
            }
            putJsonObject("replacement_content") {
                put("type", "string")
                put("description", "The replacement content to substitute.")
            }
        }
        putJsonArray("required") {
            add("path")
            add("target_content")
            add("replacement_content")
        }
    }

    OmniRouteTool.GREP_SEARCH -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("query") {
                put("type", "string")
                put("description", "Search string or regular expression.")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "Directory or file to search within. Defaults to the working directory.")
            }
            putJsonObject("case_sensitive") {
                put("type", "boolean")
                put("description", "Whether the search is case-sensitive. Defaults to false.")
            }
        }
        putJsonArray("required") { add("query") }
    }

    OmniRouteTool.WEB_FETCH -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") {
                put("type", "string")
                put("description", "The full http or https URL to fetch.")
            }
        }
        putJsonArray("required") { add("url") }
    }

    OmniRouteTool.RUN_COMMAND -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("command") {
                put("type", "string")
                put("description", "A shell command, run from the project's working directory.")
            }
            putJsonObject("target") {
                put("type", "string")
                put("description", "Optional execution target machine: 'laptop' (MSI Orchestrator) or 'vps' (Sovereign Cloud VPS). Defaults to active server.")
            }
        }
        putJsonArray("required") { add("command") }
    }
    OmniRouteTool.RUN_BUILD -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("directory") {
                put("type", "string")
                put("description", "Working directory to run the build from (defaults to the project's working directory).")
            }
            putJsonObject("tasks") {
                put("type", "string")
                put("description", "Gradle tasks to run. Defaults to assembleRelease.")
            }
        }
        putJsonArray("required") { }
    }
    OmniRouteTool.LIST_APKS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("directory") {
                put("type", "string")
                put("description", "Directory to scan for APKs (defaults to the working directory).")
            }
        }
        putJsonArray("required") { }
    }
    OmniRouteTool.GOOGLE_SHEET_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("spreadsheet_id") {
                put("type", "string")
                put("description", "The Google Sheets spreadsheet ID.")
            }
            putJsonObject("range") {
                put("type", "string")
                put("description", "The A1 notation range to read (e.g. Sheet1!A1:D25).")
            }
        }
        putJsonArray("required") {
            add("spreadsheet_id")
            add("range")
        }
    }
    OmniRouteTool.GOOGLE_SHEET_APPEND -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("spreadsheet_id") {
                put("type", "string")
                put("description", "The Google Sheets spreadsheet ID.")
            }
            putJsonObject("range") {
                put("type", "string")
                put("description", "The table or sheet range to append to (e.g. Sheet1!A1).")
            }
            putJsonObject("values") {
                put("type", "string")
                put("description", "Comma-separated or newline-separated values for the new row(s).")
            }
        }
        putJsonArray("required") {
            add("spreadsheet_id")
            add("range")
            add("values")
        }
    }
    OmniRouteTool.GOOGLE_DRIVE_LIST -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("folder_id") {
                put("type", "string")
                put("description", "The folder ID to list files from. Defaults to 'root'.")
            }
            putJsonObject("query") {
                put("type", "string")
                put("description", "Optional Drive query filter, e.g. name contains 'specs'.")
            }
        }
        putJsonArray("required") { }
    }
    OmniRouteTool.GOOGLE_DRIVE_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("file_id") {
                put("type", "string")
                put("description", "The Google Drive file ID to read.")
            }
            putJsonObject("mime_type") {
                put("type", "string")
                put("description", "Optional MIME type (e.g. application/vnd.google-apps.document).")
            }
        }
        putJsonArray("required") {
            add("file_id")
        }
    }
    OmniRouteTool.GMAIL_SEARCH -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("query") {
                put("type", "string")
                put("description", "Gmail search query, e.g. 'from:me in:inbox subject:report'.")
            }
            putJsonObject("max_results") {
                put("type", "integer")
                put("description", "Maximum number of messages to return (1-25).")
            }
        }
        putJsonArray("required") { add("query") }
    }
    OmniRouteTool.GMAIL_READ_MESSAGE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("message_id") {
                put("type", "string")
                put("description", "Gmail message id (digits).")
            }
        }
        putJsonArray("required") { add("message_id") }
    }
    OmniRouteTool.GMAIL_READ_THREAD -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("thread_id") {
                put("type", "string")
                put("description", "Gmail thread id.")
            }
        }
        putJsonArray("required") { add("thread_id") }
    }
    OmniRouteTool.GMAIL_SEND_MESSAGE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("to") {
                put("type", "string")
                put("description", "Recipient email address (comma-separated for multiple recipients).")
            }
            putJsonObject("subject") {
                put("type", "string")
                put("description", "Email subject line.")
            }
            putJsonObject("body") {
                put("type", "string")
                put("description", "Email body text.")
            }
            putJsonObject("cc") {
                put("type", "string")
                put("description", "Optional Cc recipient(s).")
            }
            putJsonObject("bcc") {
                put("type", "string")
                put("description", "Optional Bcc recipient(s).")
            }
            putJsonObject("thread_id") {
                put("type", "string")
                put("description", "Optional thread id; replies are added to the thread.")
            }
        }
        putJsonArray("required") {
            add("to")
            add("subject")
            add("body")
        }
    }
    OmniRouteTool.INVOKE_SUBAGENT -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("role") {
                put("type", "string")
                put("description", "Specialist role: 'research', 'architect', 'coder', 'auditor', or 'tester'.")
            }
            putJsonObject("prompt") {
                put("type", "string")
                put("description", "Clear, actionable task description with specific requirements for what to return or perform.")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "Optional target directory or file path for the subagent to focus on.")
            }
        }
        putJsonArray("required") {
            add("role")
            add("prompt")
        }
    }
    OmniRouteTool.WORDPRESS_FILE_LIST -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Relative directory path inside WordPress (e.g. 'wp-content/themes', 'wp-content/plugins'). Defaults to 'wp-content'.")
            }
        }
    }
    OmniRouteTool.WORDPRESS_FILE_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Relative file path inside WordPress (e.g. 'wp-content/themes/my-theme/style.css').")
            }
        }
        putJsonArray("required") {
            add("path")
        }
    }
    OmniRouteTool.WORDPRESS_FILE_WRITE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "Relative file path inside WordPress (e.g. 'wp-content/themes/my-theme/functions.php').")
            }
            putJsonObject("content") {
                put("type", "string")
                put("description", "The complete new contents of the file.")
            }
        }
        putJsonArray("required") {
            add("path")
            add("content")
        }
    }
    OmniRouteTool.MCP_CALL -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("tool_name") {
                put("type", "string")
                put("description", "The name of the MCP tool to execute on the MCP server.")
            }
            putJsonObject("server_name") {
                put("type", "string")
                put("description", "Optional name or ID of the target MCP server if multiple are configured.")
            }
            putJsonObject("arguments") {
                put("type", "object")
                put("description", "JSON object containing parameters expected by the MCP tool.")
            }
        }
        putJsonArray("required") { add("tool_name") }
    }
    OmniRouteTool.MCP_LIST_TOOLS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("server_name") {
                put("type", "string")
                put("description", "Optional MCP server name to query.")
            }
        }
        putJsonArray("required") { }
    }
    OmniRouteTool.MCP_RESOURCE_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("uri") {
                put("type", "string")
                put("description", "The resource URI to read from the MCP server.")
            }
            putJsonObject("server_name") {
                put("type", "string")
                put("description", "Optional target MCP server name or ID.")
            }
        }
        putJsonArray("required") { add("uri") }
    }
    OmniRouteTool.PLAY_STORE_STATUS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("package_name") {
                put("type", "string")
                put("description", "Android application package name (e.g. digital.vmstudio.code or live.onlinepuja.astro). Defaults to project package.")
            }
        }
        putJsonArray("required") { }
    }
    OmniRouteTool.KAGGLE_STATUS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { }
        putJsonArray("required") { }
    }
    OmniRouteTool.KAGGLE_DISPATCH -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("title") {
                put("type", "string")
                put("description", "Title or slug for the Kaggle GPU kernel job.")
            }
            putJsonObject("code") {
                put("type", "string")
                put("description", "Python code or notebook commands to execute on Kaggle Cloud GPU.")
            }
            putJsonObject("gpu") {
                put("type", "boolean")
                put("description", "Whether to enable NVIDIA GPU accelerator (defaults to true).")
            }
        }
        putJsonArray("required") {
            add("title")
            add("code")
        }
    }
    OmniRouteTool.HUB_SYSTEM_STATUS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { }
        putJsonArray("required") { }
    }
    OmniRouteTool.GITHUB_DISPATCH_ACTION -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'. Optional if working directory is a GitHub repo.")
            }
            putJsonObject("workflow_id") {
                put("type", "string")
                put("description", "Workflow file name (e.g. 'build.yml', 'deploy.yml') or numerical workflow ID.")
            }
            putJsonObject("ref") {
                put("type", "string")
                put("description", "The git reference (branch or tag), defaults to 'main'.")
            }
        }
        putJsonArray("required") {
            add("workflow_id")
        }
    }
    OmniRouteTool.GITHUB_LIST_WORKFLOWS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'. Optional if working directory is a GitHub repo.")
            }
        }
    }
    OmniRouteTool.GITHUB_LIST_RUNS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'. Optional if working directory is a GitHub repo.")
            }
            putJsonObject("workflow_id") {
                put("type", "string")
                put("description", "Optional workflow ID or filename to filter runs.")
            }
        }
    }
    OmniRouteTool.GITHUB_GET_RUN_JOBS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'. Optional if working directory is a GitHub repo.")
            }
            putJsonObject("run_id") {
                put("type", "integer")
                put("description", "The numerical ID of the workflow run to inspect.")
            }
        }
        putJsonArray("required") {
            add("run_id")
        }
    }
    OmniRouteTool.GITHUB_GET_JOB_LOGS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'. Optional if working directory is a GitHub repo.")
            }
            putJsonObject("job_id") {
                put("type", "integer")
                put("description", "The numerical ID of the job whose build logs should be inspected.")
            }
        }
        putJsonArray("required") {
            add("job_id")
        }
    }
    OmniRouteTool.GITHUB_CREATE_WORKFLOW -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("repo") {
                put("type", "string")
                put("description", "GitHub repository full name, e.g. 'owner/repo'.")
            }
            putJsonObject("file_name") {
                put("type", "string")
                put("description", "Workflow file name, e.g. 'android.yml' or 'ci.yml'.")
            }
            putJsonObject("yaml_content") {
                put("type", "string")
                put("description", "The full YAML content of the workflow file.")
            }
            putJsonObject("branch") {
                put("type", "string")
                put("description", "Branch to commit to, defaults to 'main'.")
            }
        }
        putJsonArray("required") {
            add("file_name")
            add("yaml_content")
        }
    }

    OmniRouteTool.GITHUB_SYNC_LOCAL -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("message") {
                put("type", "string")
                put("description", "Git commit message describing the changes.")
            }
            putJsonObject("path") {
                put("type", "string")
                put("description", "Optional local phone directory path, defaults to the current working directory.")
            }
            putJsonObject("branch") {
                put("type", "string")
                put("description", "Optional branch to push to, defaults to workspace branch or 'main'.")
            }
        }
        putJsonArray("required") {
            add("message")
        }
    }

    OmniRouteTool.ASK_USER -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("question") {
                put("type", "string")
                put("description", "The question, confirmation prompt, or credential request for the user.")
            }
            putJsonObject("setup_type") {
                put("type", "string")
                put("description", "Optional type of setup (e.g. 'wordpress_credentials', 'mcp_config', 'api_key', 'confirmation').")
            }
            putJsonObject("recommended_action") {
                put("type", "string")
                put("description", "Optional recommended answer or next step.")
            }
        }
        putJsonArray("required") {
            add("question")
        }
    }

    OmniRouteTool.DEVICE_SCREEN_TREE,
    OmniRouteTool.DEVICE_SCREENSHOT,
    OmniRouteTool.DEVICE_APPS -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("host") {
                put("type", "string")
                put("description", "Optional X-Server host/IP (defaults to 127.0.0.1 for this phone).")
            }
            putJsonObject("port") {
                put("type", "integer")
                put("description", "Optional X-Server port (defaults to 19091).")
            }
            putJsonObject("token") {
                put("type", "string")
                put("description", "X-Server pairing Bearer token.")
            }
            putJsonObject("tls_fingerprint") {
                put("type", "string")
                put("description", "Optional SHA-256 TLS certificate pin.")
            }
        }
        putJsonArray("required") { }
    }

    OmniRouteTool.DEVICE_TAP -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("x") {
                put("type", "number")
                put("description", "Horizontal screen coordinate in pixels.")
            }
            putJsonObject("y") {
                put("type", "number")
                put("description", "Vertical screen coordinate in pixels.")
            }
            putJsonObject("host") { put("type", "string"); put("description", "Optional X-Server host (default 127.0.0.1).") }
            putJsonObject("port") { put("type", "integer"); put("description", "Optional X-Server port (default 19091).") }
            putJsonObject("token") { put("type", "string"); put("description", "X-Server pairing Bearer token.") }
        }
        putJsonArray("required") {
            add("x")
            add("y")
        }
    }

    OmniRouteTool.DEVICE_SWIPE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("start_x") { put("type", "number"); put("description", "Start X coordinate.") }
            putJsonObject("start_y") { put("type", "number"); put("description", "Start Y coordinate.") }
            putJsonObject("end_x") { put("type", "number"); put("description", "End X coordinate.") }
            putJsonObject("end_y") { put("type", "number"); put("description", "End Y coordinate.") }
            putJsonObject("duration_ms") { put("type", "integer"); put("description", "Swipe duration in ms (default 320).") }
            putJsonObject("host") { put("type", "string"); put("description", "Optional X-Server host (default 127.0.0.1).") }
            putJsonObject("port") { put("type", "integer"); put("description", "Optional X-Server port (default 19091).") }
            putJsonObject("token") { put("type", "string"); put("description", "X-Server pairing Bearer token.") }
        }
        putJsonArray("required") {
            add("start_x")
            add("start_y")
            add("end_x")
            add("end_y")
        }
    }

    OmniRouteTool.DEVICE_TYPE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("text") { put("type", "string"); put("description", "Text to enter into the input field.") }
            putJsonObject("x") { put("type", "number"); put("description", "Optional X coordinate to tap before typing.") }
            putJsonObject("y") { put("type", "number"); put("description", "Optional Y coordinate to tap before typing.") }
            putJsonObject("host") { put("type", "string"); put("description", "Optional X-Server host (default 127.0.0.1).") }
            putJsonObject("port") { put("type", "integer"); put("description", "Optional X-Server port (default 19091).") }
            putJsonObject("token") { put("type", "string"); put("description", "X-Server pairing Bearer token.") }
        }
        putJsonArray("required") {
            add("text")
        }
    }

    OmniRouteTool.DEVICE_KEY -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("action") {
                put("type", "string")
                put("description", "One of: back, home, recents, notifications, quick_settings.")
            }
            putJsonObject("host") { put("type", "string"); put("description", "Optional X-Server host (default 127.0.0.1).") }
            putJsonObject("port") { put("type", "integer"); put("description", "Optional X-Server port (default 19091).") }
            putJsonObject("token") { put("type", "string"); put("description", "X-Server pairing Bearer token.") }
        }
        putJsonArray("required") {
            add("action")
        }
    }

    OmniRouteTool.DEVICE_LAUNCH_APP -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("package_name") {
                put("type", "string")
                put("description", "Android application package name (e.g. 'com.android.chrome').")
            }
            putJsonObject("host") { put("type", "string"); put("description", "Optional X-Server host (default 127.0.0.1).") }
            putJsonObject("port") { put("type", "integer"); put("description", "Optional X-Server port (default 19091).") }
            putJsonObject("token") { put("type", "string"); put("description", "X-Server pairing Bearer token.") }
        }
        putJsonArray("required") {
            add("package_name")
        }
    }

    OmniRouteTool.SKILL_LIST,
    OmniRouteTool.MEMORY_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { }
        putJsonArray("required") { }
    }

    OmniRouteTool.SKILL_READ -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("skill_id") {
                put("type", "string")
                put("description", "Skill ID to load (e.g. 'computer-use', 'browser-qa', 'github-ci-release', 'play-store-release', 'wordpress-growth', 'project-memory').")
            }
        }
        putJsonArray("required") {
            add("skill_id")
        }
    }

    OmniRouteTool.BROWSER_QA_AUDIT -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") {
                put("type", "string")
                put("description", "Public HTTP/HTTPS URL to audit for SEO, forms, and tracking tags.")
            }
        }
        putJsonArray("required") {
            add("url")
        }
    }

    OmniRouteTool.MEMORY_WRITE -> buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("note") {
                put("type", "string")
                put("description", "Concise decision, architecture note, or verified fix to append to .xcodes/memory.md.")
            }
            putJsonObject("category") {
                put("type", "string")
                put("description", "Optional category label (e.g. 'architecture', 'deployment', 'bugfix').")
            }
        }
        putJsonArray("required") {
            add("note")
        }
    }
}

/** OpenAI `tools` array entry: `{type: "function", function: {name, description, parameters}}`. */
fun OmniRouteTool.toOpenAiToolJson(): JsonObject = buildJsonObject {
    put("type", "function")
    putJsonObject("function") {
        put("name", toolName)
        put("description", description)
        put("parameters", parametersSchema())
    }
}

/** Anthropic `tools` array entry: `{name, description, input_schema}`. */
fun OmniRouteTool.toAnthropicToolJson(): JsonObject = buildJsonObject {
    put("name", toolName)
    put("description", description)
    put("input_schema", parametersSchema())
}
