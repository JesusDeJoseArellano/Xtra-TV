package com.github.andreyasadchy.xtra.model.drops

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Reads Twitch's Drops responses (see the Drops queries in GraphQLRepository). Field names
 * follow Twitch's website / TwitchDropsMiner. Anything missing is treated as empty, so a
 * changed response shows no drops instead of crashing.
 */
object TwitchDrops {

    data class Drop(
        val id: String,
        val name: String,
        val rewards: String,
        val currentMinutes: Int,
        val requiredMinutes: Int,
        /** Twitch's ID for claiming; only set once the drop is earned. */
        val instanceId: String?,
        val claimed: Boolean,
    ) {
        val earned: Boolean get() = requiredMinutes > 0 && currentMinutes >= requiredMinutes
        val claimable: Boolean get() = !claimed && earned
    }

    data class Campaign(
        val id: String,
        val name: String,
        val game: String,
        /** The game account is linked to Twitch, which most campaigns need before drops count. */
        val linked: Boolean,
        val drops: List<Drop>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun JsonElement?.obj(key: String): JsonObject? = (this as? JsonObject)?.get(key) as? JsonObject
    private fun JsonElement?.arr(key: String): JsonArray? = (this as? JsonObject)?.get(key) as? JsonArray
    private fun JsonElement?.str(key: String): String? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.takeUnless { it is JsonNull }?.contentOrNull
    private fun JsonElement?.int(key: String): Int? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.bool(key: String): Boolean? = ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun parse(response: String): JsonElement? = try {
        json.parseToJsonElement(response)
    } catch (e: Exception) {
        null
    }

    /** How many drop campaigns this channel's stream counts for now, or null if the response isn't readable. */
    fun parseAvailableCampaignCount(response: String): Int? {
        val channel = parse(response).obj("data").obj("channel") ?: return null
        return channel.arr("viewerDropCampaigns")?.size ?: 0
    }

    /** Campaigns in progress, or null if the response isn't readable (for example, not logged in). */
    fun parseInventory(response: String): List<Campaign>? {
        val inventory = parse(response).obj("data").obj("currentUser").obj("inventory") ?: return null
        val campaigns = inventory.arr("dropCampaignsInProgress") ?: return emptyList()
        return campaigns.mapNotNull { campaign ->
            val id = campaign.str("id") ?: return@mapNotNull null
            val game = campaign.obj("game")
            Campaign(
                id = id,
                name = campaign.str("name").orEmpty(),
                game = game.str("displayName") ?: game.str("name").orEmpty(),
                linked = campaign.obj("self").bool("isAccountConnected") ?: true,
                drops = campaign.arr("timeBasedDrops")?.mapNotNull { drop ->
                    val dropId = drop.str("id") ?: return@mapNotNull null
                    val required = drop.int("requiredMinutesWatched") ?: 0
                    val self = drop.obj("self")
                    val claimed = self.bool("isClaimed") ?: false
                    Drop(
                        id = dropId,
                        name = drop.str("name").orEmpty(),
                        rewards = drop.arr("benefitEdges")?.mapNotNull { it.obj("benefit").str("name") }?.joinToString(", ").orEmpty(),
                        // Claimed drops can report less time than they needed
                        currentMinutes = if (claimed) required else self.int("currentMinutesWatched") ?: 0,
                        requiredMinutes = required,
                        instanceId = self.str("dropInstanceID")?.takeIf { it.isNotBlank() },
                        claimed = claimed,
                    )
                } ?: emptyList(),
            )
        }
    }

    /**
     * The ID to claim [drop] with: Twitch's, or else built from other IDs the way Twitch builds
     * it (user ID#campaign ID#drop ID), like TwitchDropsMiner does.
     */
    fun claimId(drop: Drop, campaign: Campaign, userId: String?): String? {
        return drop.instanceId ?: userId?.takeIf { it.isNotBlank() }?.let { "$it#${campaign.id}#${drop.id}" }
    }

    /** Whether a claim response means the drop is (now) claimed. */
    fun isClaimSuccessful(response: String): Boolean {
        val status = parse(response).obj("data").obj("claimDropRewards").str("status") ?: return false
        return status == "ELIGIBLE_FOR_ALL" || status == "DROP_INSTANCE_ALREADY_CLAIMED"
    }
}
