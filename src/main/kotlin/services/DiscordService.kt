package nb.api.services

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class DiscordService internal constructor(
    private val channelId: String?,
    private val botToken: String?,
    private val apiBaseUrl: String,
) {
    constructor() : this(
        System.getenv("DISCORD_CHANNEL_ID"),
        System.getenv("DISCORD_BOT_TOKEN"),
        "https://discord.com/api/v10",
    )

    internal val isConfigured: Boolean
        get() = !channelId.isNullOrBlank() && !botToken.isNullOrBlank()

    /** Posts text and/or rich embeds. Message text may contain Discord Markdown and links. */
    suspend fun sendMessage(message: String? = null, embeds: List<JsonObject> = emptyList()) {
        require(!message.isNullOrBlank() || embeds.isNotEmpty()) { "Provide message text or at least one embed" }
        postMessage(messagePayload(message, embeds))
    }

    internal suspend fun trySendJsonMessage(result: JsonObject): Boolean {
        if (result.keys.any { it != "content" && it != "embeds" }) return false
        val content = result["content"]?.let {
            if (it !is JsonPrimitive || !it.isString || it.content.length > MAX_MESSAGE_LENGTH) return false
            it.content
        }
        val embeds = result["embeds"]?.let {
            if (it !is JsonArray || it.size > MAX_EMBEDS) return false
            it.map { embed -> embed as? JsonObject ?: return false }
        }.orEmpty()
        if (content.isNullOrBlank() && embeds.isEmpty()) return false

        return try {
            sendMessage(content, embeds)
            true
        } catch (error: DiscordRequestException) {
            if (error.status != 400) throw error
            false
        }
    }

    private fun messagePayload(message: String?, embeds: List<JsonObject>) = buildJsonObject {
        if (!message.isNullOrBlank()) put("content", message)
        if (embeds.isNotEmpty()) put("embeds", JsonArray(embeds))
        put("allowed_mentions", buildJsonObject { put("parse", JsonArray(emptyList())) })
    }

    private suspend fun postMessage(body: JsonObject) {
        val channel = checkNotNull(channelId?.trim()?.takeIf(CHANNEL_ID::matches)) {
            "Set DISCORD_CHANNEL_ID to the numeric Discord channel ID"
        }
        val token = checkNotNull(botToken?.trim()?.takeIf { it.isNotEmpty() && it.all { char -> char in '!'..'~' } }) {
            "Set DISCORD_BOT_TOKEN to the Discord bot token"
        }

        val request = HttpRequest.newBuilder(URI.create("$apiBaseUrl/channels/$channel/messages"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bot $token")
            .header("User-Agent", "DiscordBot (https://github.com/Nirmanas/codocker, 1.0)")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build()
        val status = client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode()
        if (status !in 200..299) throw DiscordRequestException(status)
    }

    private class DiscordRequestException(val status: Int) : IOException("Discord rejected the message (HTTP $status)")

    private companion object {
        const val MAX_MESSAGE_LENGTH = 2_000
        const val MAX_EMBEDS = 10
        val CHANNEL_ID = Regex("[1-9][0-9]{0,19}")
        val client by lazy {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        }
    }
}
