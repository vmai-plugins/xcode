package digital.vmstudio.code.core.network.browser

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/** App-owned browser sessions expose commands through this boundary. */
object BrowserAutomation {
    data class Result(val output: String, val isError: Boolean = false)

    @Volatile
    private var handler: (suspend (JsonObject) -> Result)? = null

    fun register(handler: suspend (JsonObject) -> Result) {
        this.handler = handler
    }

    suspend fun execute(arguments: JsonObject): Result {
        val current = handler ?: return Result("Open X-Codes Browser to initialize browser sessions.", true)
        return withTimeoutOrNull(30_000) { current(arguments) }
            ?: Result("Browser command timed out. Read the tab again before retrying an action.", true)
    }
}
