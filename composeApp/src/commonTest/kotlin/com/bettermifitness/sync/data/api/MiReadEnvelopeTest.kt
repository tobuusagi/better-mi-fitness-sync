package com.bettermifitness.sync.data.api

import com.mifitness.miclient.api.MiApiException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MiReadEnvelopeTest {
    @Test
    fun allowsSuccessfulEmptyAndLegacyResponses() {
        assertNotNull(requireMiReadResult(Json.parseToJsonElement("""{"code":0,"result":{"data_list":[]}}""")))
        assertNull(requireMiReadResult(Json.parseToJsonElement("""{"code":0,"result":null}""")))
        assertNotNull(requireMiReadResult(Json.parseToJsonElement("""{"result":{"data_list":[]}}""")))
    }

    @Test
    fun rejectsNonzeroCodeEvenIfResultLooksSuccessful() {
        val e = assertFailsWith<MiApiException.Server> {
            requireMiReadResult(Json.parseToJsonElement("""{"code":"20001","message":"secret","result":{"data_list":[]}}"""))
        }
        assertEquals(20001, e.httpOrBusinessCode)
        assertEquals("Mi cloud read failed (business code 20001)", e.message)
    }

    @Test
    fun separatesRateLimitsAndMalformedResponses() {
        assertFailsWith<MiApiException.RateLimited> {
            requireMiReadResult(Json.parseToJsonElement("""{"code":429}"""))
        }
        for (body in listOf("[]", """{"code":{}}""", """{"code":"invalid"}""", """{"code":0,"result":[]}""")) {
            assertFailsWith<MiApiException.Unexpected> {
                requireMiReadResult(Json.parseToJsonElement(body))
            }
        }
    }
}
