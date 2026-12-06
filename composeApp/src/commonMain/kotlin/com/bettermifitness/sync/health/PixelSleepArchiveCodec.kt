package com.bettermifitness.sync.health

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** Versioned archive format; do not substitute an empty archive on decode failure. */
internal object PixelSleepArchiveCodec {
    fun encode(records: List<PixelSleepSession>): String = buildJsonObject {
        put("version", 1)
        put("sessions", buildJsonArray {
            records.forEach { r ->
                add(buildJsonObject {
                    put("source", r.sourcePackage)
                    put("start", r.startMs)
                    put("end", r.endMs)
                    put("startOffset", r.startOffsetSeconds)
                    put("endOffset", r.endOffsetSeconds)
                    put("modified", r.modifiedMs)
                    put("recordId", r.recordId)
                    put("stages", buildJsonArray {
                        r.stages.forEach { stage ->
                            add(buildJsonObject {
                                put("start", stage.startMs)
                                put("end", stage.endMs)
                                put("type", stage.type)
                            })
                        }
                    })
                })
            }
        })
    }.toString()

    fun decode(encoded: String): List<PixelSleepSession> {
        val data = Json.parseToJsonElement(encoded).jsonObject
        require(data.getValue("version").jsonPrimitive.int == 1) { "Unsupported sleep archive version" }
        return data.getValue("sessions").jsonArray.map {
            val r = it.jsonObject
            PixelSleepSession(
                sourcePackage = r.getValue("source").jsonPrimitive.content,
                startMs = r.getValue("start").jsonPrimitive.long,
                endMs = r.getValue("end").jsonPrimitive.long,
                startOffsetSeconds = r.getValue("startOffset").takeUnless { value -> value == JsonNull }?.jsonPrimitive?.int,
                endOffsetSeconds = r.getValue("endOffset").takeUnless { value -> value == JsonNull }?.jsonPrimitive?.int,
                stages = r.getValue("stages").jsonArray.map { value ->
                    val stage = value.jsonObject
                    PixelSleepStage(stage.getValue("start").jsonPrimitive.long, stage.getValue("end").jsonPrimitive.long,
                        stage.getValue("type").jsonPrimitive.int)
                },
                modifiedMs = r.getValue("modified").jsonPrimitive.long,
                recordId = r["recordId"]?.takeUnless { value -> value == JsonNull }?.jsonPrimitive?.content,
            )
        }
    }
}

internal fun mergePixelSleepArchive(
    saved: List<PixelSleepSession>,
    incoming: List<PixelSleepSession>,
): List<PixelSleepSession> = preparePixelSleepPreview(incoming + saved)
