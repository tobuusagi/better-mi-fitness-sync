package com.bettermifitness.sync.data.api

import com.mifitness.miclient.api.MiApiException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Do not treat a rejected or malformed read as a successful empty sync.
 * Messages are safe to put in the UI: no response payload or credentials.
 */
internal fun requireMiReadResult(response: JsonElement): JsonObject? {
    val envelope = response as? JsonObject
        ?: throw MiApiException.Unexpected("Mi cloud read response is not an object")
    val rawCode = envelope["code"]
    val code = (rawCode as? JsonPrimitive)?.intOrNull
    if (rawCode != null && rawCode != JsonNull && code == null) {
        throw MiApiException.Unexpected("Mi cloud read response has an invalid status code")
    }
    if (code != null && code != 0) {
        // MiDataClient handles auth failures before this parser. Keep rate limiting distinct.
        if (code == 429) throw MiApiException.RateLimited()
        throw MiApiException.Server(code, "Mi cloud read failed (business code $code)")
    }
    return when (val result = envelope["result"]) {
        null, JsonNull -> null
        is JsonObject -> result
        else -> throw MiApiException.Unexpected("Mi cloud read response has an invalid result")
    }
}
