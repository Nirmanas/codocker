package nb.api.services

import kotlinx.coroutines.future.await
import kotlinx.serialization.json.JsonObject
import nb.api.data.requests.DiscordMessageRequest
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
        postMessage(DiscordMessageRequest.create(message, embeds))
    }

    internal suspend fun trySendJsonMessage(result: JsonObject): Boolean {
        val message = DiscordMessageRequest.fromResult(result) ?: return false
        return try {
            postMessage(message)
            true
        } catch (error: DiscordRequestException) {
            if (error.statusCode != 400) throw error
            false
        }
    }

    private suspend fun postMessage(body: DiscordMessageRequest) {
        val validatedChannelId = checkNotNull(channelId?.trim()?.takeIf(CHANNEL_ID::matches)) {
            "Set DISCORD_CHANNEL_ID to the numeric Discord channel ID"
        }
        val validatedToken = checkNotNull(botToken?.trim()?.takeIf { it.isNotEmpty() && it.all { char -> char in '!'..'~' } }) {
            "Set DISCORD_BOT_TOKEN to the Discord bot token"
        }

        val request = HttpRequest.newBuilder(URI.create("$apiBaseUrl/channels/$validatedChannelId/messages"))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "Bot $validatedToken")
            .header("User-Agent", "DiscordBot (https://github.com/Nirmanas/codocker, 1.0)")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toJson()))
            .build()
        val statusCode = client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).await().statusCode()
        if (statusCode !in 200..299) throw DiscordRequestException(statusCode)
    }

    private class DiscordRequestException(val statusCode: Int) : IOException("Discord rejected the message (HTTP $statusCode)")

    private companion object {
        val CHANNEL_ID = Regex("[1-9][0-9]{0,19}")
        val client by lazy {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        }
    }
}
