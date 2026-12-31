package nb.api.data.requests

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal class DiscordMessageRequest private constructor(
    val content: String? = null,
    val embeds: List<JsonObject> = emptyList(),
    @SerialName("allowed_mentions") val allowedMentions: AllowedMentions,
) {
    @Serializable
    class AllowedMentions(val parse: List<String>)

    fun toJson(): String = Json.encodeToString(this)

    companion object {
        private const val MAX_MESSAGE_LENGTH = 2_000
        private const val MAX_EMBEDS = 10

        fun create(content: String?, embeds: List<JsonObject>): DiscordMessageRequest {
            require(!content.isNullOrBlank() || embeds.isNotEmpty()) { "Provide message text or at least one embed" }
            require((content?.length ?: 0) <= MAX_MESSAGE_LENGTH) { "Discord content exceeds $MAX_MESSAGE_LENGTH characters" }
            require(embeds.size <= MAX_EMBEDS) { "Discord allows at most $MAX_EMBEDS embeds" }
            return DiscordMessageRequest(content?.takeIf { it.isNotBlank() }, embeds, AllowedMentions(emptyList()))
        }

        fun fromResult(result: JsonObject): DiscordMessageRequest? {
            if (result.keys.any { it != "content" && it != "embeds" }) return null
            val content = result["content"]?.let {
                if (it !is JsonPrimitive || !it.isString) return null
                it.content
            }
            val embeds = result["embeds"]?.let {
                if (it !is JsonArray || it.size > MAX_EMBEDS) return null
                it.map { embed -> embed as? JsonObject ?: return null }
            }.orEmpty()
            return try {
                create(content, embeds)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
