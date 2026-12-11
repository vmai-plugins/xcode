package digital.vmstudio.code.core.ai.omniroute

import digital.vmstudio.code.core.network.json.VmLenientJson
import digital.vmstudio.code.core.network.json.jsonLong
import digital.vmstudio.code.core.network.json.jsonString
import digital.vmstudio.code.core.security.model.Secret
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Request

/**
 * Which wire format a gateway speaks.
 *
 * A gateway that fronts several model vendors is usually one or the other, and there
 * is no reliable way to tell from its name. Rather than guessing and shipping a
 * client that fails against half of them, both are implemented and the dialect is
 * detected once during the health check.
 */
enum class OmniRouteDialect {
    /** `POST /v1/messages`, `x-api-key`, `anthropic-version` header. */
    ANTHROPIC_MESSAGES,

    /** `POST /v1/chat/completions`, `Authorization: Bearer`. */
    OPENAI_CHAT,

    UNKNOWN,
    ;

    val chatPath: String
        get() = when (this) {
            ANTHROPIC_MESSAGES -> "v1/messages"
            OPENAI_CHAT, UNKNOWN -> "v1/chat/completions"
        }

    val displayName: String
        get() = when (this) {
            ANTHROPIC_MESSAGES -> "Anthropic Messages"
            OPENAI_CHAT -> "OpenAI Chat Completions"
            UNKNOWN -> "Unknown"
        }
}

/**
 * Extracts assistant text from a streamed chunk of either dialect.
 *
 * Pure and dialect-aware so the difference between the two APIs is confined to this
 * one function rather than spreading through the provider.
 */
object ChatStreamDecoder {

    private val json = VmLenientJson

    data class DecodedChunk(
        val textDelta: String? = null,
        val reasoningDelta: String? = null,
        val usage: Pair<Long, Long>? = null,
        val hasError: Boolean = false,
    )

    /**
     * Decodes an SSE stream chunk in a single JSON parsing pass, avoiding multiple
     * repetitive parseToJsonElement allocations per chunk on high-throughput streams.
     */
    fun decodeChunk(dialect: OmniRouteDialect, payload: String): DecodedChunk {
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
            ?: return DecodedChunk()

        val text = when (dialect) {
            OmniRouteDialect.ANTHROPIC_MESSAGES -> anthropicDelta(root)
            OmniRouteDialect.OPENAI_CHAT, OmniRouteDialect.UNKNOWN ->
                openAiDelta(root) ?: anthropicDelta(root)
        }

        val reasoning = when (dialect) {
            OmniRouteDialect.ANTHROPIC_MESSAGES -> anthropicReasoning(root)
            OmniRouteDialect.OPENAI_CHAT, OmniRouteDialect.UNKNOWN ->
                openAiReasoning(root) ?: anthropicReasoning(root)
        }

        val usage = run {
            val u = (root["usage"] as? JsonObject)
                ?: ((root["message"] as? JsonObject)?.get("usage") as? JsonObject)
            if (u != null) {
                val input = u.jsonLong("input_tokens") ?: u.jsonLong("prompt_tokens")
                val output = u.jsonLong("output_tokens") ?: u.jsonLong("completion_tokens")
                if (input != null || output != null) {
                    (input ?: 0L) to (output ?: 0L)
                } else null
            } else null
        }

        val hasError = root.containsKey("error")

        return DecodedChunk(
            textDelta = text?.takeIf { it.isNotEmpty() },
            reasoningDelta = reasoning?.takeIf { it.isNotEmpty() },
            usage = usage,
            hasError = hasError,
        )
    }

    /** Text delta carried by [payload], or null when the chunk carries none. */
    fun textDelta(dialect: OmniRouteDialect, payload: String): String? {
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
            ?: return null

        return when (dialect) {
            OmniRouteDialect.ANTHROPIC_MESSAGES -> anthropicDelta(root)
            OmniRouteDialect.OPENAI_CHAT, OmniRouteDialect.UNKNOWN ->
                // An unknown dialect tries both, so a gateway that turns out to be
                // the other kind still renders rather than showing nothing.
                openAiDelta(root) ?: anthropicDelta(root)
        }
    }

    /** Reasoning delta carried by [payload], or null when none is present. */
    fun reasoningDelta(dialect: OmniRouteDialect, payload: String): String? {
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
            ?: return null

        return when (dialect) {
            OmniRouteDialect.ANTHROPIC_MESSAGES -> anthropicReasoning(root)
            OmniRouteDialect.OPENAI_CHAT, OmniRouteDialect.UNKNOWN ->
                openAiReasoning(root) ?: anthropicReasoning(root)
        }
    }

    /** Token usage from a terminal or start chunk, as `input to output`, when reported. */
    fun usage(payload: String): Pair<Long, Long>? {
        val root = runCatching { json.parseToJsonElement(payload) }.getOrNull() as? JsonObject
            ?: return null
        val usage = (root["usage"] as? JsonObject)
            ?: ((root["message"] as? JsonObject)?.get("usage") as? JsonObject)
            ?: return null

        // Anthropic names them input/output; OpenAI names them prompt/completion.
        val input = usage.jsonLong("input_tokens") ?: usage.jsonLong("prompt_tokens")
        val output = usage.jsonLong("output_tokens") ?: usage.jsonLong("completion_tokens")
        if (input == null && output == null) return null
        return (input ?: 0L) to (output ?: 0L)
    }

    /**
     * The cursor for the next page of a paged model list (Anthropic style:
     * `has_more` with `last_id`), or null when this page is the last.
     */
    /** Chat model ids from a `GET /v1/models` body. */
    fun parseModels(body: String): List<String> = parseModelPage(body)?.chatIds.orEmpty()

    internal data class ModelPage(
        val chatIds: List<String>,
        val freeIds: Set<String>,
        val nextCursor: String?,
        val specialtyModels: Map<String, Set<String>>,
    )

    internal fun parseModelPage(body: String): ModelPage? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null

        val array = when (root) {
            is JsonObject -> root["data"] as? JsonArray ?: root["models"] as? JsonArray
            is JsonArray -> root
            else -> null
        } ?: return null

        val ids = array.mapNotNull { element ->
            when (element) {
                is JsonObject -> (element.jsonString("id") ?: element.jsonString("name"))
                    ?.takeUnless { isNonChatModel(it, element) }
                is JsonPrimitive -> element.takeIf { it.isString }?.content
                    ?.takeUnless { isNonChatModel(it, null) }
                else -> null
            }
        }.filter(String::isNotBlank)
        val cursor = (root as? JsonObject)?.takeIf {
            (it["has_more"] as? JsonPrimitive)?.content == "true"
        }?.let { it.jsonString("last_id")?.takeIf(String::isNotBlank) ?: return null }
        val specialtyModels = mutableMapOf<String, MutableSet<String>>()
        array.filterIsInstance<JsonObject>().forEach { entry ->
            val id = (entry.jsonString("id") ?: entry.jsonString("name"))?.takeIf(String::isNotBlank)
                ?: return@forEach
            val type = modelType(entry)
            val subtype = entry.jsonString("subtype")
            val specificType = if (type == "audio") when (subtype) {
                "speech" -> "audio-speech"
                "transcription" -> "audio-transcriptions"
                else -> type
            } else type
            val categories = (modelEndpoints(entry) + listOfNotNull(specificType)).mapNotNull(::specialtyCategory)
            if (categories.isNotEmpty()) specialtyModels.getOrPut(id) { mutableSetOf() }.addAll(categories)
        }
        return ModelPage(ids, GatewayModelPricing.parseFreeModels(body), cursor, specialtyModels)
    }

    private fun modelEndpoints(entry: JsonObject?): List<String> =
        (entry?.get("supported_endpoints") as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.trim()?.lowercase() }

    private fun modelType(entry: JsonObject?): String? =
        (entry?.jsonString("type") ?: entry?.jsonString("object_type") ?: entry?.jsonString("mode"))?.trim()?.lowercase()

    private fun specialtyCategory(value: String): String? = when (value) {
        "image", "images", "image_generation", "images-generations" -> "Image generation"
        "video", "videos", "video_generation" -> "Video generation"
        "tts", "audio-speech" -> "Speech generation"
        "transcription", "audio-transcriptions" -> "Transcription"
        "audio" -> "Audio"
        "music" -> "Music generation"
        "embeddings", "embedding" -> "Embeddings"
        "responses" -> "Responses API"
        "ocr" -> "OCR"
        "rerank" -> "Reranking"
        "moderation", "moderations" -> "Moderation"
        "decisions" -> "Structured decisions"
        else -> null
    }

    /**
     * Embedding, speech, image, rerank and moderation models cannot answer a chat;
     * listed alongside chat models they filled the picker and could become the
     * default. Uses the entry's own type when the gateway gives one.
     */
    private fun isNonChatModel(id: String, entry: JsonObject?): Boolean {
        val endpoints = modelEndpoints(entry)
        if (endpoints.any { it in CHAT_ENDPOINTS }) return false
        if (endpoints.any { it in NON_CHAT_ENDPOINTS }) return true
        when (modelType(entry)) {
            "chat" -> return false
            in NON_CHAT_TYPES -> return true
        }
        return NON_CHAT_ID.containsMatchIn(id.lowercase())
    }

    private val CHAT_ENDPOINTS = setOf("chat", "chat/completions", "messages")
    private val NON_CHAT_ENDPOINTS = setOf(
        "responses", "embeddings", "rerank", "images", "images-generations", "videos", "video",
        "audio", "audio-speech", "audio-transcriptions", "music", "ocr", "decisions", "moderations",
    )
    private val NON_CHAT_TYPES = setOf(
        "embedding", "embeddings", "image", "image_generation", "audio", "tts", "transcription",
        "rerank", "moderation", "video", "video_generation", "music", "ocr", "decisions", "responses",
    )
    private val NON_CHAT_ID = Regex(
        listOf(
            "embed", "(^|[-/_])tts([-_]|$)", "whisper", "dall-e", "stable-diffusion", "imagen",
            "flux", "rerank", "moderation", "text-search", "safeguard", "prompt-guard", "orpheus",
            "kokoro", "melotts", "chatterbox", "cosyvoice", "vibevoice", "realesrgan", "rmbg",
            "demucs", "triposr", "bge-m3", ":batch$",
        ).joinToString("|"),
    )

    private fun anthropicDelta(root: JsonObject): String? {
        // content_block_delta carries {"delta":{"type":"text_delta","text":"..."}}
        val delta = root["delta"] as? JsonObject ?: return null
        return delta.jsonString("text")
    }

    private fun anthropicReasoning(root: JsonObject): String? {
        val delta = root["delta"] as? JsonObject ?: return null
        return if (delta.jsonString("type") == "thinking_delta") delta.jsonString("thinking") else null
    }

    private fun openAiDelta(root: JsonObject): String? {
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        // Streaming uses `delta`; a non-streamed response uses `message`.
        val holder = first["delta"] as? JsonObject ?: first["message"] as? JsonObject
        return holder?.jsonString("content")
    }

    private fun openAiReasoning(root: JsonObject): String? {
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val holder = first["delta"] as? JsonObject ?: first["message"] as? JsonObject
        return holder?.jsonString("reasoning_content")
            ?: holder?.jsonString("reasoning")
            ?: holder?.jsonString("thought")
            ?: holder?.jsonString("thinking")
    }

}

/**
 * Shared alias remapping so free/reasoning presets automatically resolve to a
 * tool-capable route when workspace tools are enabled.
 */
internal fun resolveToolCapableModel(
    model: String,
    availableModelIds: Collection<String>,
): String = when {
    model in setOf("auto/best-free", "best-free") && "auto/coding:free" in availableModelIds -> "auto/coding:free"
    model in setOf("auto/best-reasoning", "best-reasoning") && "auto/best-coding" in availableModelIds -> "auto/best-coding"
    else -> model
}

private const val ANTHROPIC_VERSION = "2023-06-01"

/**
 * Applies credentials for [dialect].
 *
 * Both header styles are sent when the dialect is not yet known: gateways ignore
 * the one they do not use, and this avoids a failed probe purely because the wrong
 * header was chosen. The key is read inside the scoped accessor and never held as
 * a String field. Shared by [OmniRouteProvider][digital.vmstudio.code.core.ai.omniroute.OmniRouteProvider]
 * and the tool-calling agent loop, which both need to sign requests the same way.
 */
internal fun Request.Builder.applyOmniRouteAuth(key: Secret, dialect: OmniRouteDialect): Request.Builder =
    key.useAsString { value ->
        when (dialect) {
            OmniRouteDialect.ANTHROPIC_MESSAGES -> this
                .header("x-api-key", value)
                .header("anthropic-version", ANTHROPIC_VERSION)

            OmniRouteDialect.OPENAI_CHAT -> this
                .header("Authorization", "Bearer $value")

            OmniRouteDialect.UNKNOWN -> this
                .header("Authorization", "Bearer $value")
                .header("x-api-key", value)
                .header("anthropic-version", ANTHROPIC_VERSION)
        }.header("Content-Type", "application/json")
    }
