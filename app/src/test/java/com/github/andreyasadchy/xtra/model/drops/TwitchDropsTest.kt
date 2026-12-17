package com.github.andreyasadchy.xtra.model.drops

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitchDropsTest {

    private val inventory = """
        {"data":{"currentUser":{"id":"123","inventory":{
          "dropCampaignsInProgress":[{
            "id":"camp1","name":"Winter Event","status":"ACTIVE",
            "game":{"id":"9","displayName":"Some Game","name":"some game"},
            "self":{"isAccountConnected":false},
            "timeBasedDrops":[
              {"id":"d1","name":"Hat","requiredMinutesWatched":60,
               "benefitEdges":[{"benefit":{"id":"b1","name":"Fancy Hat"}}],
               "self":{"currentMinutesWatched":60,"dropInstanceID":"123#camp1#d1","isClaimed":false}},
              {"id":"d2","name":"Coat","requiredMinutesWatched":120,
               "benefitEdges":[{"benefit":{"id":"b2","name":"Warm Coat"}},{"benefit":{"id":"b3","name":"Scarf"}}],
               "self":{"currentMinutesWatched":75,"dropInstanceID":null,"isClaimed":false}},
              {"id":"d3","name":"Boots","requiredMinutesWatched":30,"benefitEdges":[],
               "self":{"currentMinutesWatched":12,"dropInstanceID":null,"isClaimed":true}}
            ]}],
          "gameEventDrops":[]}}},"extensions":{}}
    """.trimIndent()

    @Test
    fun parsesCampaignsAndProgress() {
        val campaigns = TwitchDrops.parseInventory(inventory)!!
        assertEquals(1, campaigns.size)
        val campaign = campaigns[0]
        assertEquals("Some Game", campaign.game)
        assertEquals("Winter Event", campaign.name)
        assertFalse(campaign.linked)
        val (hat, coat, boots) = campaign.drops
        assertTrue(hat.claimable)
        assertEquals("Fancy Hat", hat.rewards)
        assertFalse(coat.claimable)
        assertEquals(75, coat.currentMinutes)
        assertEquals("Warm Coat, Scarf", coat.rewards)
        // Claimed drops show as complete even if Twitch reports less time
        assertTrue(boots.claimed)
        assertFalse(boots.claimable)
        assertEquals(30, boots.currentMinutes)
    }

    @Test
    fun claimIdUsesTwitchsOrBuildsOne() {
        val campaign = TwitchDrops.parseInventory(inventory)!![0]
        assertEquals("123#camp1#d1", TwitchDrops.claimId(campaign.drops[0], campaign, "999"))
        assertEquals("999#camp1#d2", TwitchDrops.claimId(campaign.drops[1], campaign, "999"))
        assertNull(TwitchDrops.claimId(campaign.drops[1], campaign, null))
    }

    @Test
    fun emptyAndUnreadableInventory() {
        assertEquals(emptyList<TwitchDrops.Campaign>(), TwitchDrops.parseInventory("""{"data":{"currentUser":{"inventory":{"dropCampaignsInProgress":null}}}}"""))
        // Not logged in: no currentUser
        assertNull(TwitchDrops.parseInventory("""{"data":{"currentUser":null}}"""))
        assertNull(TwitchDrops.parseInventory("""[{"errors":[{"message":"PersistedQueryNotFound"}]}]"""))
        assertNull(TwitchDrops.parseInventory("not json"))
    }

    @Test
    fun availableCampaigns() {
        assertEquals(2, TwitchDrops.parseAvailableCampaignCount("""{"data":{"channel":{"id":"1","viewerDropCampaigns":[{"id":"a"},{"id":"b"}]}}}"""))
        assertEquals(0, TwitchDrops.parseAvailableCampaignCount("""{"data":{"channel":{"id":"1","viewerDropCampaigns":null}}}"""))
        assertNull(TwitchDrops.parseAvailableCampaignCount("""{"errors":[{"message":"service error"}]}"""))
    }

    @Test
    fun claimStatus() {
        assertTrue(TwitchDrops.isClaimSuccessful("""{"data":{"claimDropRewards":{"status":"ELIGIBLE_FOR_ALL"}}}"""))
        assertTrue(TwitchDrops.isClaimSuccessful("""{"data":{"claimDropRewards":{"status":"DROP_INSTANCE_ALREADY_CLAIMED"}}}"""))
        assertFalse(TwitchDrops.isClaimSuccessful("""{"data":{"claimDropRewards":null},"errors":[{"message":"failed"}]}"""))
        assertFalse(TwitchDrops.isClaimSuccessful("""{"data":{"claimDropRewards":{"status":"DROP_INSTANCE_NOT_FOUND"}}}"""))
    }
}
