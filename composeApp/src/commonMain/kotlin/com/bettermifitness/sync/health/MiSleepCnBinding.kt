package com.bettermifitness.sync.health

import com.mifitness.miclient.api.MiDataClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun cnSleepProtocol(client: MiDataClient, readOnly: Boolean = false): MiSleepPilotProtocol =
    MiSleepPilotProtocol(client.phoneId) { request ->
        if (readOnly) check(
            (request.path == "/app/v1/data/get_fitness_data_by_time" && request.method == MiSleepRequest.Method.POST) ||
                (request.path == "/app/v1/data/get_aggregated_fitness_data_by_time" && request.method == MiSleepRequest.Method.GET),
        ) { "Sleep report preview only permits reads" }
        val fields = JsonObject(request.payload.mapValues { (_, value) ->
            when (value) {
                is List<*> -> JsonArray(value.map { it as JsonObject })
                is String -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is Boolean -> JsonPrimitive(value)
                else -> error("Unsupported sleep request field")
            }
        })
        client.requestCnSleep(request.path, fields)
    }
