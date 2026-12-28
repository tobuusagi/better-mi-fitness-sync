package com.mifitness.miclient.api

import com.mifitness.miclient.auth.MiCredentials
import com.mifitness.miclient.createPlatformHttpClient
import com.mifitness.miclient.crypto.MiCloudSigner
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Encrypted HTTP client for Mi Fitness data endpoints.
 *
 * Each request is signed + RC4-encrypted per Mi's protocol (see [MiCloudSigner]),
 * and the response is decrypted transparently. Callers work with plaintext JSON.
 *
 * Single responsibility: transport. No business logic or data parsing.
 */
class MiDataClient(
    private val credentials: MiCredentials,
    private val httpClient: HttpClient = createPlatformHttpClient(),
    private val userAgent: String = DEFAULT_USER_AGENT,
) {
    private val cnSleepHttp = lazy { createPlatformHttpClient(strict = true) }
    val accountId: String get() = credentials.userId

    private val json = Json { ignoreUnknownKeys = true }

    /** The regional data host for this user (e.g. "sg.hlth.io.mi.com"). */
    val healthHost: String = buildHealthHost(credentials.region)

    /** Device-scoped phone identifier for fitness data uploads (APK `phoneId`). */
    val phoneId: String get() = credentials.deviceId.ifBlank { "xiaomiwear_app_manually" }

    /**
     * Sends an encrypted POST request and returns the decrypted JSON response.
     *
     * @param host the backend host (e.g. [healthHost])
     * @param path the URL path for signing (e.g. "/app/v1/data/get_latest_fitness_data")
     * @param signPath optional separate signing path (for endpoints with a pathPrefix like "/healthapp/...")
     * @param payload the plaintext JSON payload to encrypt and send
     * @return parsed JSON element of the decrypted response
     */
    suspend fun encryptedPost(
        host: String = healthHost,
        path: String,
        signPath: String = path,
        payload: String,
    ): JsonElement {
        val encrypted = MiCloudSigner.buildEncryptedRequest(
            path = signPath,
            ssecurity = credentials.ssecurity,
            plaintext = payload,
        )

        val formBody = listOf(
            "_nonce" to encrypted.nonce,
            "data" to encrypted.data,
            "rc4_hash__" to encrypted.rc4Hash,
            "signature" to encrypted.signature,
        ).formUrlEncode()

        val response = try {
            httpClient.post("https://$host$path") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("User-Agent", userAgent)
                header("Cookie", buildCookieHeader())
                setBody(formBody)
            }
        } catch (e: Exception) {
            throw mapTransportException(e)
        }

        val status = response.status.value
        val responseBase64 = response.bodyAsText().trim()

        when {
            status == 401 || status == 403 ->
                throw MiApiException.AuthExpired("Mi cloud rejected session (HTTP $status)")
            status == 429 ->
                throw MiApiException.RateLimited("Mi cloud rate limited (HTTP 429)")
            status !in 200..299 ->
                throw MiApiException.Server(
                    httpOrBusinessCode = status,
                    message = "Mi cloud HTTP $status: ${responseBase64.take(160)}",
                )
        }

        val decrypted = try {
            MiCloudSigner.decryptResponse(encrypted.signedNonce, responseBase64)
        } catch (e: Exception) {
            // Expired sessions often return non-RC4 garbage or HTML login pages.
            if (responseBase64.startsWith("<") || responseBase64.contains("login", ignoreCase = true)) {
                throw MiApiException.AuthExpired("Mi cloud returned undecryptable body (session may be expired)", e)
            }
            throw MiApiException.Unexpected("Failed to decrypt Mi response", e)
        }

        val element = try {
            json.parseToJsonElement(decrypted.decodeToString())
        } catch (e: Exception) {
            throw MiApiException.Unexpected("Invalid JSON from Mi cloud", e)
        }

        throwIfBusinessAuthFailure(element)
        return element
    }

    private fun throwIfBusinessAuthFailure(element: JsonElement) {
        val obj = try {
            element.jsonObject
        } catch (_: Exception) {
            return
        }
        val code = obj["code"]?.jsonPrimitive?.content?.toIntOrNull()
        val message = obj["message"]?.jsonPrimitive?.content
            ?: obj["msg"]?.jsonPrimitive?.content
            ?: obj["description"]?.jsonPrimitive?.content
        if (code != null && code != 0) {
            if (MiApiException.isAuthBusinessCode(code) || MiApiException.looksLikeAuthMessage(message)) {
                throw MiApiException.AuthExpired(
                    message = message?.takeIf { it.isNotBlank() } ?: "Mi auth error (code $code)",
                )
            }
        } else if (message != null && MiApiException.looksLikeAuthMessage(message)) {
            throw MiApiException.AuthExpired(message)
        }
    }

    private fun mapTransportException(e: Exception): MiApiException {
        if (e is MiApiException) return e
        val name = e::class.simpleName.orEmpty()
        val msg = e.message.orEmpty()
        val looksNetwork =
            name.contains("Timeout", ignoreCase = true) ||
                name.contains("UnknownHost", ignoreCase = true) ||
                name.contains("Socket", ignoreCase = true) ||
                name.contains("Unresolved", ignoreCase = true) ||
                name.contains("Connect", ignoreCase = true) ||
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("failed to connect", ignoreCase = true) ||
                msg.contains("timed out", ignoreCase = true) ||
                msg.contains("timeout", ignoreCase = true)
        return if (looksNetwork) {
            MiApiException.Network(msg.ifBlank { "Network error" }, e)
        } else {
            MiApiException.Unexpected(msg.ifBlank { name.ifBlank { "Request failed" } }, e)
        }
    }

    /**
     * Convenience: POST with a Map payload (auto-serialized to JSON).
     * @param host override regional host (defaults to [healthHost])
     */
    suspend fun post(
        path: String,
        signPath: String = path,
        payload: Map<String, Any?>,
        host: String = healthHost,
    ): JsonElement {
        val jsonPayload = json.encodeToString(
            kotlinx.serialization.json.JsonElement.serializer(),
            mapToJsonElement(payload),
        )
        return encryptedPost(host = host, path = path, signPath = signPath, payload = jsonPayload)
    }

    /** Isolated from legacy sleep reads and weight writes. Only the user's active CN session. */
    suspend fun requestCnSleep(path: String, payload: JsonElement): JsonElement {
        check(healthHost == "hlth.io.mi.com")
        val method = when (path) {
            "/app/v1/data/get_aggregated_fitness_data_by_time" -> "GET"
            "/app/v1/data/get_fitness_data_by_time",
            "/app/v1/data/up_fitness_data",
            "/app/v1/data/up_aggregated_fitness_data" -> "POST"
            else -> error("Unsupported sleep route")
        }
        val bodyFields = payload as? JsonObject ?: error("Invalid sleep request")
        if (path.substringAfterLast('/').startsWith("up_")) {
            val rows = bodyFields["data_list"] as? JsonArray ?: error("Missing sleep data")
            val phone = (bodyFields["phone_id"] as? JsonPrimitive)?.content
            require(!credentials.deviceId.isBlank() && phone == credentials.deviceId)
            require(rows.isNotEmpty() && rows.all { row ->
                ((row as? JsonObject)?.get("key") as? JsonPrimitive)?.content in setOf("sleep", "heart_rate")
            })
        } else {
            require((bodyFields["key"] as? JsonPrimitive)?.content in setOf("sleep", "heart_rate"))
        }
        val request = MiCloudSigner.buildCnHealthForm(method, path, credentials.ssecurity, payload.toString())
        val fields = listOf(
            "data" to request.data,
            "rc4_hash__" to request.rc4Hash,
            "signature" to request.signature,
            "_nonce" to request.nonce,
        )
        val response = try {
            if (method == "GET") {
                cnSleepHttp.value.get("https://$healthHost$path") {
                    header("User-Agent", userAgent)
                    header("Cookie", buildCookieHeader())
                    header("region_tag", "cn")
                    header("handleparams", "true")
                    fields.forEach { (key, value) -> parameter(key, value) }
                }
            } else {
                cnSleepHttp.value.post("https://$healthHost$path") {
                    header("User-Agent", userAgent)
                    header("Cookie", buildCookieHeader())
                    header("region_tag", "cn")
                    header("handleparams", "true")
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody(fields.formUrlEncode())
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw MiApiException.Network("Mi sleep request could not be confirmed", e)
        }
        val status = response.status.value
        when {
            status == 401 || status == 403 -> throw MiApiException.AuthExpired("Mi sleep session expired")
            status == 429 -> throw MiApiException.RateLimited()
            status !in 200..299 -> throw MiApiException.Server(status, "Mi sleep request failed (HTTP $status)")
        }
        val body = response.bodyAsText().trim()
        val parsed = try {
            json.parseToJsonElement(MiCloudSigner.decryptResponse(request.signedNonce, body).decodeToString())
        } catch (e: Exception) {
            throw MiApiException.Unexpected("Invalid Mi sleep response", e)
        }
        throwIfBusinessAuthFailure(parsed)
        return parsed
    }

    private fun buildCookieHeader(): String {
        // APK plantHealthCookie uses cUserId for .hlth.io.mi.com; fall back to userId for legacy sessions.
        // Official traffic also carries PassportDeviceId on health calls (Reqable record 2213).
        val identityCookie = if (credentials.cUserId.isNotBlank()) {
            "cUserId=${credentials.cUserId}"
        } else {
            "userId=${credentials.userId}"
        }
        return listOf(
            "serviceToken=${credentials.serviceToken}",
            identityCookie,
            "PassportDeviceId=${credentials.deviceId}",
            "locale=en",
            "auth_key=$AUTH_KEY",
        ).joinToString("; ")
    }

    private fun mapToJsonElement(map: Map<String, Any?>): JsonElement {
        val content = map.mapValues { (_, v) -> anyToJsonElement(v) }
        return kotlinx.serialization.json.JsonObject(content)
    }

    private fun anyToJsonElement(value: Any?): JsonElement = when (value) {
        null -> kotlinx.serialization.json.JsonNull
        is String -> kotlinx.serialization.json.JsonPrimitive(value)
        is Number -> kotlinx.serialization.json.JsonPrimitive(value)
        is Boolean -> kotlinx.serialization.json.JsonPrimitive(value)
        is Map<*, *> -> mapToJsonElement(value.mapKeys { it.key.toString() }.mapValues { it.value })
        is List<*> -> kotlinx.serialization.json.JsonArray(value.map { anyToJsonElement(it) })
        else -> kotlinx.serialization.json.JsonPrimitive(value.toString())
    }

    fun close() {
        if (cnSleepHttp.isInitialized()) cnSleepHttp.value.close()
        httpClient.close()
    }

    companion object {
        private const val AUTH_KEY = "rwelJuWBFJxmbMKD"
        private const val DEFAULT_USER_AGENT = "APP/com.xiaomi.miwatch.pro APPV/3.49.1 " +
            "iosPassportSDK/4.2.64 iOS/18.7.8 MK/aVBob25lMTQsMw== " +
            "DEVT/aVBob25l DEVS/aU9T BRA/QXBwbGU= L/en_US miHSTS"

        private fun buildHealthHost(region: String): String =
            com.mifitness.miclient.auth.MiRegion.healthHost(region)
    }
}
