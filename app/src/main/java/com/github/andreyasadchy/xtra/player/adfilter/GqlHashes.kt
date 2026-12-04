package com.github.andreyasadchy.xtra.player.adfilter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Twitch's GraphQL "persisted queries" are identified by a SHA-256 hash of the query, built into
 * the app. When Twitch changes a query, its old hash stops working (for the access token query,
 * no stream loads at all). The settings file can give a new hash per operation name
 * (`gqlHashes` in [AdFilterConfig]); [apply] puts it into a request before it's sent.
 */
object GqlHashes {

    private val json = Json { ignoreUnknownKeys = true }

    /** [body] with the hash of every operation listed in [overrides] replaced; unchanged otherwise. */
    fun apply(body: String, overrides: Map<String, String>): String {
        if (overrides.isEmpty() || !overrides.keys.any { body.contains(it) }) return body
        return try {
            val element = json.parseToJsonElement(body)
            val replaced = when (element) {
                is JsonObject -> replace(element, overrides)
                is JsonArray -> JsonArray(element.map { if (it is JsonObject) replace(it, overrides) else it })
                else -> return body
            }
            if (replaced == element) body else replaced.toString()
        } catch (e: Exception) {
            body
        }
    }

    private fun replace(request: JsonObject, overrides: Map<String, String>): JsonElement {
        val operation = (request["operationName"] as? JsonPrimitive)?.contentOrNull ?: return request
        val hash = overrides[operation] ?: return request
        val extensions = request["extensions"] as? JsonObject ?: return request
        val persistedQuery = extensions["persistedQuery"] as? JsonObject ?: return request
        if (persistedQuery["sha256Hash"]?.jsonPrimitive?.contentOrNull == hash) return request
        return JsonObject(request + ("extensions" to JsonObject(extensions + ("persistedQuery" to JsonObject(persistedQuery + ("sha256Hash" to JsonPrimitive(hash)))))))
    }
}
